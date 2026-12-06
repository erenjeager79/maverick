package dev.dlx.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import dev.dlx.app.engine.DlxEngine
import dev.dlx.app.engine.DownloadService
import kotlinx.coroutines.launch
import java.io.File

/**
 * Minimal, deliberately plain UI: one URL field, one button, one status line.
 * Everything else (queue, history, sniffer, adblock) layers on top of this later.
 */
class MainActivity : ComponentActivity() {

    private lateinit var urlField: EditText
    private lateinit var status: TextView
    private lateinit var recent: TextView
    private lateinit var engine: DlxEngine
    private var jobId: Int? = null

    private val askNotifications = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* result does not block the download; the service handles a denial */ }

    private val askWrite = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* needed only on API 26-28 for the legacy export path */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        engine = DlxEngine(this)

        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        urlField = EditText(this).apply {
            hint = "paste any direct file or video URL"
            setSingleLine(false)
            setText(intent?.getStringExtra(Intent.EXTRA_TEXT) ?: "")
        }

        val probeBtn = Button(this).apply { text = "Probe" }
        val dlBtn = Button(this).apply { text = "Download" }
        val cancelBtn = Button(this).apply { text = "Cancel" }
        val recentBtn = Button(this).apply { text = "Recent" }
        val clearBtn = Button(this).apply { text = "Clear history" }
        status = TextView(this).apply { text = "idle" }
        recent = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextIsSelectable(true)
        }
        val recentScroll = ScrollView(this).apply {
            addView(recent)
            // Fixed-ish height: a long history must not push the buttons off screen.
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (220 * resources.displayMetrics.density).toInt(),
            )
        }

        root.addView(urlField)
        root.addView(probeBtn)
        root.addView(dlBtn)
        root.addView(cancelBtn)
        root.addView(status)
        root.addView(recentBtn)
        root.addView(recentScroll)
        root.addView(clearBtn)
        setContentView(root)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askWrite.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }

        probeBtn.setOnClickListener {
            val u = urlField.text.toString().trim()
            if (u.isEmpty()) return@setOnClickListener
            status.text = "probing…"
            lifecycleScope.launch {
                engine.probe(u).fold(
                    onSuccess = { p ->
                        val mb = p.total / 1_048_576.0
                        val ranges = if (p.acceptsRanges) "multi-connection OK" else "single stream only"
                        val exp = p.expiresIn?.let { " · link expires in $it" } ?: ""
                        status.text = "${p.filename ?: "?"} · %.1f MB · %s%s".format(mb, ranges, exp)
                    },
                    onFailure = { status.text = "probe failed: ${it.message}" },
                )
            }
        }

        dlBtn.setOnClickListener {
            val u = urlField.text.toString().trim()
            if (u.isEmpty()) return@setOnClickListener
            // download into app storage first; MediaExport moves it to Downloads/dlx
            // once the engine reports done
            val dir = File(filesDir, "downloads").apply { mkdirs() }
            val free = dev.dlx.app.engine.MediaExport.freeSpace(this)
            if (free in 1 until (2L * 1024 * 1024 * 1024)) {
                status.text = "warning: only ${"%.1f".format(free / 1073741824.0)} GB free"
            }
            DownloadService.enqueue(this, u, dir, null, conns = 16, autotune = false, refreshCmd = null)
            status.text = "started — progress in the notification"
        }

        recentBtn.setOnClickListener {
            recent.text = "loading…"
            lifecycleScope.launch {
                val rows = engine.history()
                recent.text = if (rows.isEmpty()) {
                    "no downloads yet"
                } else {
                    rows.joinToString("\n\n") { r ->
                        val when_ = android.text.format.DateUtils.getRelativeTimeSpanString(
                            r.at * 1000L
                        ).toString()
                        val size = "%.1f MB".format(r.bytes / 1_048_576.0)
                        "${r.state.uppercase()} · $size · $when_\n${r.path.ifBlank { r.url }}"
                    }
                }
            }
        }

        clearBtn.setOnClickListener {
            lifecycleScope.launch {
                engine.clearHistory()
                recent.text = "history cleared"
            }
        }

        cancelBtn.setOnClickListener {
            startService(
                Intent(this, DownloadService::class.java)
                    .setAction(DownloadService.A_CANCEL)
            )
            status.text = "cancelled — the journal is kept, downloading again resumes"
        }
    }
}
