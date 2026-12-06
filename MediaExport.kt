package dev.dlx.app.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Moves a finished download out of app-private storage into a place the phone's
 * Files app and every player can see.
 *
 * Why this cannot be skipped: the engine writes to `filesDir`, which is private
 * to the app. A 40 GB movie sitting in `filesDir` is invisible to everyone,
 * including you, and is deleted when the app is uninstalled.
 *
 * Two code paths, and they are genuinely different:
 *
 *   API 29+  MediaStore with RELATIVE_PATH. No storage permission at all. The
 *            file lands in Downloads/dlx and survives uninstall.
 *   API 26-28  Direct write to the public Downloads directory, which needs
 *            WRITE_EXTERNAL_STORAGE. Less pretty, mandatory on old devices.
 *
 * The copy is streamed in 1 MB blocks: a 40 GB file must never be loaded into
 * memory, and the copy must be interruptible.
 */
object MediaExport {

    private const val SUBDIR = "dlx"
    private const val BLOCK = 1 shl 20

    data class Result(val uri: Uri, val displayPath: String)

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "mp4", "m4v" -> "video/mp4"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        "ts" -> "video/mp2t"
        "avi" -> "video/x-msvideo"
        "mov" -> "video/quicktime"
        "mp3" -> "audio/mpeg"
        "m4a" -> "audio/mp4"
        "flac" -> "audio/flac"
        "opus" -> "audio/opus"
        "wav" -> "audio/wav"
        "zip" -> "application/zip"
        "rar" -> "application/x-rar-compressed"
        "7z" -> "application/x-7z-compressed"
        "apk" -> "application/vnd.android.package-archive"
        "pdf" -> "application/pdf"
        "iso" -> "application/octet-stream"
        else -> "application/octet-stream"
    }

    /** True if the file already lives in public storage and needs no export. */
    fun isPublic(path: String): Boolean =
        path.startsWith("/storage/emulated/") || path.startsWith("/sdcard/")

    suspend fun export(ctx: Context, src: File): Result = withContext(Dispatchers.IO) {
        require(src.exists()) { "source missing: ${src.absolutePath}" }
        val name = uniqueName(ctx, src.name)
        val mime = mimeOf(name)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportViaMediaStore(ctx, src, name, mime)
        } else {
            exportLegacy(src, name)
        }
    }

    // ------------------------------------------------------------ API 29+

    private fun exportViaMediaStore(ctx: Context, src: File, name: String, mime: String): Result {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$SUBDIR")
            // IS_PENDING hides the file from other apps until the copy completes,
            // so a half-copied 40 GB movie never shows up in the gallery or a player.
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: error("MediaStore refused the insert (no space or no permission)")

        try {
            resolver.openOutputStream(uri)?.use { out ->
                src.inputStream().use { input ->
                    val buf = ByteArray(BLOCK)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            } ?: error("could not open output stream for $uri")

            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (t: Throwable) {
            // never leave a zero-byte ghost entry behind
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }

        src.delete()
        return Result(uri, "Download/$SUBDIR/$name")
    }

    // --------------------------------------------------------- API 26-28

    @Suppress("DEPRECATION")
    private fun exportLegacy(src: File, name: String): Result {
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            SUBDIR,
        ).apply { mkdirs() }
        val dest = File(dir, name)

        src.inputStream().use { input ->
            dest.outputStream().use { out ->
                val buf = ByteArray(BLOCK)
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
            }
        }
        src.delete()
        return Result(Uri.fromFile(dest), "Download/$SUBDIR/$name")
    }

    // ------------------------------------------------------------ naming

    /**
     * MediaStore silently renames on collision, which makes the notification lie
     * about where the file is. Check first so the reported path is the real one.
     */
    private fun uniqueName(ctx: Context, original: String): String {
        val stem = original.substringBeforeLast('.', original)
        val ext = original.substringAfterLast('.', "")
        var candidate = original
        var i = 1
        while (exists(ctx, candidate)) {
            candidate = if (ext.isEmpty()) "$stem ($i)" else "$stem ($i).$ext"
            i++
            if (i > 500) break
        }
        return candidate
    }

    private fun exists(ctx: Context, name: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            ctx.contentResolver.query(
                collection,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf(name),
                null,
            )?.use { return it.count > 0 }
            return false
        }
        @Suppress("DEPRECATION")
        val dir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            SUBDIR,
        )
        return File(dir, name).exists()
    }

    /** Human-readable free space, for the pre-flight check. */
    fun freeSpace(ctx: Context): Long = runCatching {
        val st = android.os.StatFs(Environment.getExternalStorageDirectory().path)
        st.availableBlocksLong * st.blockSizeLong
    }.getOrDefault(0L)
}
