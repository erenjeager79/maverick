package dev.dlx.app.engine

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Subprocess bridge to the Rust `dlx` engine.
 *
 * The engine is a static binary in assets/arm64-v8a/dlx. Android will not exec a
 * file straight out of assets, so it is copied into filesDir and chmod'd once.
 *
 * Contract (verified on the host in test/run_all.sh):
 *   stdout : {"event":"progress",...} lines, then {"event":"done","path":"..."}
 *   stderr : human log + the checksum verdict
 *   state  : <dest>.dlx/ — resume is just running the same command again
 *   exit   : 0 ok · 143 cancelled (SIGTERM) · 1 failed
 */
class DlxEngine(private val context: Context) {

    companion object {
        private const val BIN = "dlx"
        private const val ABI = "arm64-v8a"
        private val nextId = AtomicInteger(1)
    }

    private val bin: File by lazy { install() }
    private val running = ConcurrentHashMap<Int, Process>()

    private fun install(): File {
        val out = File(context.filesDir, BIN)
        val stamp = File(context.filesDir, "$BIN.stamp")
        val want = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
        }.getOrDefault("0")
        val have = runCatching { stamp.readText().trim() }.getOrDefault("")

        if (!out.exists() || have != want) {
            context.assets.open("$ABI/$BIN").use { i ->
                out.outputStream().use { o -> i.copyTo(o) }
            }
            out.setExecutable(true, true)
            stamp.writeText(want)
        }
        return out
    }

    data class Probe(
        val filename: String?,
        val total: Long,
        val acceptsRanges: Boolean,
        val contentType: String?,
        val expiresIn: String?,
    )

    /** One Range: bytes=0-0 request. Call before showing a download button. */
    suspend fun probe(url: String): Result<Probe> = withContext(Dispatchers.IO) {
        runCatching {
            val p = ProcessBuilder(bin.absolutePath, "probe", url)
                .redirectErrorStream(true).start()
            val text = p.inputStream.bufferedReader().readText()
            p.waitFor(30, TimeUnit.SECONDS)

            fun f(name: String) = text.lineSequence()
                .firstOrNull { it.trimStart().startsWith(name) }
                ?.substringAfter(name)?.trim()

            Probe(
                filename = f("filename")?.takeIf { it != "?" },
                total = (f("total") ?: "").substringBefore(' ').toLongOrNull() ?: 0L,
                acceptsRanges = f("accepts_ranges") == "true",
                contentType = f("content_type")?.takeIf { it != "?" },
                expiresIn = f("expires_in")?.takeIf { it != "no signed expiry in URL" },
            )
        }
    }

    data class Request(
        val url: String,
        val dir: File,
        val filename: String? = null,
        val conns: Int = 16,
        val autotune: Boolean = false,
        val hedge: Boolean = true,
        val refreshCmd: String? = null,
        val verify: Boolean = true,
        val verifyMd5: String? = null,
        /** Aggregate speed cap, e.g. "2m". Null = unlimited. */
        val limitRate: String? = null,
        /** Pin the connection count (disables the bandwidth-aware scheduler). */
        val fixedConns: Boolean = false,
        /** Extra hosts serving the same bytes. */
        val mirrors: List<String> = emptyList(),
        /** Resume even though the remote file changed since the partial download. */
        val forceResume: Boolean = false,
        /**
         * Skip the transfer when the local file already matches the server
         * (default on: one conditional request instead of the whole file).
         */
        val incremental: Boolean = true,
    )

    /** One row from the engine's history database. */
    data class HistoryRow(
        val at: Long,
        val state: String,
        val bytes: Long,
        val path: String,
        val url: String,
    )

    /**
     * Point the engine's history at a writable per-app location.
     *
     * The engine defaults to $HOME/.dlx/history.jsonl, and on Android the process
     * HOME is "/" — not writable. Passing the path explicitly means history
     * works instead of silently failing to record.
     */
    private fun historyEnv(): Map<String, String> =
        mapOf("DLX_HISTORY" to File(context.filesDir, "history.jsonl").absolutePath)

    sealed interface Event {
        data class Progress(
            val done: Long, val total: Long, val pct: Double,
            val bytesPerSec: Long, val etaSeconds: Long,
        ) : Event
        data class Done(val path: String) : Event
        data class Failed(val message: String) : Event
        data object Cancelled : Event

        /** The server said 304: the local file is already current. */
        data object UpToDate : Event
    }

    private val _events = MutableSharedFlow<Event>(extraBufferCapacity = 128)
    val events: SharedFlow<Event> = _events.asSharedFlow()

    fun start(scope: CoroutineScope, req: Request): Int {
        val id = nextId.getAndIncrement()
        scope.launch(Dispatchers.IO) { run(id, req) }
        return id
    }

    private fun run(id: Int, req: Request) {
        val cmd = buildList {
            add(bin.absolutePath)
            add("get"); add(req.url)
            add("-x"); add(req.conns.toString())
            add("-d"); add(req.dir.absolutePath)
            req.filename?.let { add("-o"); add(it) }
            add("--json")
            if (req.autotune) add("--autotune")
            if (!req.hedge) add("--no-hedge")
            if (req.verify) add("--verify")
            req.verifyMd5?.let { add("--verify-md5"); add(it) }
            req.refreshCmd?.let { add("--refresh-cmd"); add(it) }
            // Newer engine flags. Sent only when set, so an older bundled binary
            // still works rather than dying on an unknown argument.
            req.limitRate?.let { add("--limit-rate"); add(it) }
            if (req.fixedConns) add("--fixed-conns")
            if (req.forceResume) add("--force-resume")
            req.mirrors.forEach { add("--mirror"); add(it) }
            if (!req.incremental) add("--no-incremental")
        }

        val proc = try {
            ProcessBuilder(cmd).also { it.environment().putAll(historyEnv()) }.start()
        } catch (t: Throwable) {
            _events.tryEmit(Event.Failed("cannot start engine: ${t.message}"))
            return
        }
        running[id] = proc

        val errTail = StringBuilder()
        val errThread = Thread {
            runCatching {
                proc.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach { l -> if (errTail.length < 4096) errTail.append(l).append('\n') }
                }
            }
        }.apply { isDaemon = true; start() }

        try {
            BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                for (line in lines) {
                    if (line.isBlank()) continue
                    parse(line)?.let { _events.tryEmit(it) }
                }
            }
            val code = proc.waitFor()
            errThread.join(1000)
            val verdict = errTail.lines().firstOrNull {
                it.contains("verified against") || it.contains("CHECKSUM MISMATCH")
            }
            when {
                // Before `code == 0`: a 304 run exits 0 but prints no `done`
                // event, so a UI waiting for one would wait forever.
                code == 0 && errTail.contains("up to date") ->
                    _events.tryEmit(Event.UpToDate)
                code == 0 -> Unit
                code == 143 -> _events.tryEmit(Event.Cancelled)
                verdict != null -> _events.tryEmit(Event.Failed(verdict))
                else -> _events.tryEmit(
                    Event.Failed(errTail.lines().lastOrNull { it.isNotBlank() } ?: "exit $code")
                )
            }
        } finally {
            running.remove(id)
        }
    }

    /**
     * Read the history database for the UI's "recent" list.
     *
     * JSON-lines, so a half-written last line from a killed process is skipped
     * rather than taking the whole list down. Newest first.
     */
    suspend fun history(limit: Int = 200): List<HistoryRow> = withContext(Dispatchers.IO) {
        val f = File(context.filesDir, "history.jsonl")
        if (!f.exists()) return@withContext emptyList()
        val rows = ArrayList<HistoryRow>()
        runCatching {
            f.useLines { lines ->
                for (l in lines) {
                    if (l.isBlank()) continue
                    val o = runCatching { JSONObject(l) }.getOrNull() ?: continue
                    rows.add(
                        HistoryRow(
                            at = o.optLong("at"),
                            state = o.optString("state", "?"),
                            bytes = o.optLong("bytes"),
                            path = o.optString("path"),
                            url = o.optString("url"),
                        )
                    )
                }
            }
        }
        rows.sortByDescending { it.at }
        rows.take(limit)
    }

    /** Clear the on-device history. Returns the file to nothing, keeping the dir. */
    suspend fun clearHistory(): Boolean = withContext(Dispatchers.IO) {
        runCatching { File(context.filesDir, "history.jsonl").delete() }.getOrDefault(false)
    }

    private fun parse(line: String): Event? = runCatching {
        val o = JSONObject(line)
        when (o.optString("event")) {
            "progress" -> Event.Progress(
                o.optLong("done"), o.optLong("total"),
                o.optDouble("pct", 0.0), o.optLong("rate"), o.optLong("eta"),
            )
            "done" -> Event.Done(o.optString("path"))
            else -> null
        }
    }.getOrNull()

    /** SIGTERM. The journal survives, so start() again resumes. */
    fun cancel(id: Int) {
        running.remove(id)?.let { p ->
            runCatching { p.destroy() }
            runCatching { p.waitFor(5, TimeUnit.SECONDS) }
            runCatching { p.destroyForcibly() }
        }
    }

    fun cancelAll() = running.keys.toList().forEach(::cancel)
}
