package dev.dlx.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import dev.dlx.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.io.File as JFile

/**
 * Foreground service that owns the engine process.
 *
 * A download running in an Activity dies on rotation, on backgrounding, and in
 * Doze. It must live here.
 *
 * Rules that will bite you if ignored:
 *  - startForeground() within 5 s of startForegroundService(), or ANR
 *  - foregroundServiceType="dataSync" declared in the manifest (API 34+)
 *  - POST_NOTIFICATIONS granted on API 33+, else the notification is dropped and
 *    the service is killed for having nothing visible
 */
class DownloadService : Service() {

    companion object {
        const val CH = "downloads"
        const val NID = 1001
        const val A_START = "start"
        const val A_CANCEL = "cancel"
        const val E_URL = "url"
        const val E_DIR = "dir"
        const val E_NAME = "name"
        const val E_CONNS = "conns"
        const val E_AUTOTUNE = "autotune"
        const val E_REFRESH = "refresh"

        fun enqueue(ctx: Context, url: String, dir: File, name: String?, conns: Int, autotune: Boolean, refreshCmd: String?) {
            val i = Intent(ctx, DownloadService::class.java).apply {
                action = A_START
                putExtra(E_URL, url)
                putExtra(E_DIR, dir.absolutePath)
                putExtra(E_NAME, name)
                putExtra(E_CONNS, conns)
                putExtra(E_AUTOTUNE, autotune)
                putExtra(E_REFRESH, refreshCmd)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var engine: DlxEngine
    private var live = 0

    override fun onCreate() {
        super.onCreate()
        engine = DlxEngine(this)
        channel()
        scope.launch {
            engine.events.collect { ev ->
                when (ev) {
                    is DlxEngine.Event.Progress -> {
                        fg(
                            getString(
                                R.string.download_progress,
                                ev.done / 1_048_576.0, ev.total / 1_048_576.0, ev.bytesPerSec / 1_048_576.0,
                            ),
                            ev.pct.toInt(),
                        )
                    }
                    is DlxEngine.Event.Done -> {
                        // engine wrote into filesDir (invisible to the user); move it
                        // into public Downloads/dlx so players and Files can see it
                        val f = JFile(ev.path)
                        val label = runCatching {
                            if (MediaExport.isPublic(ev.path)) {
                                "Saved: ${ev.path.substringAfterLast('/')}"
                            } else {
                                val r = MediaExport.export(applicationContext, f)
                                "Saved: ${r.displayPath}"
                            }
                        }.getOrElse { "Downloaded, but export failed: ${it.message}" }
                        finish(label)
                    }
                    is DlxEngine.Event.Failed -> finish("Failed: ${ev.message.take(140)}")
                    DlxEngine.Event.Cancelled -> finish("Cancelled — resume anytime")
                    // A 304 is a success: the file on disk is already the current
                    // one. Saying "failed" here would be a lie, and saying nothing
                    // would leave the notification stuck forever.
                    DlxEngine.Event.UpToDate -> finish("Already up to date — nothing downloaded")
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        fg(getString(R.string.download_preparing))

        when (intent?.action) {
            A_CANCEL -> { engine.cancelAll(); stopSelf(); return START_NOT_STICKY }
            A_START -> {
                val url = intent.getStringExtra(E_URL) ?: return START_NOT_STICKY
                live++
                engine.start(
                    scope,
                    DlxEngine.Request(
                        url = url,
                        dir = File(intent.getStringExtra(E_DIR) ?: filesDir.absolutePath),
                        filename = intent.getStringExtra(E_NAME),
                        conns = intent.getIntExtra(E_CONNS, 16),
                        autotune = intent.getBooleanExtra(E_AUTOTUNE, false),
                        refreshCmd = intent.getStringExtra(E_REFRESH),
                        verify = true,
                    ),
                )
            }
        }
        return START_NOT_STICKY
    }

    private fun channel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val c = NotificationChannel(CH, "Downloads", NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
                enableVibration(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(c)
        }
    }

    private fun build(text: String, pct: Int?): Notification {
        val open = PendingIntent.getActivity(
            this, 0, packageManager.getLaunchIntentForPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cancel = PendingIntent.getService(
            this, 1,
            Intent(this, DownloadService::class.java).apply { action = A_CANCEL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Downloading")
            .setContentText(text)
            .setOngoing(pct != null)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .apply {
                if (pct != null) {
                    setProgress(100, pct.coerceIn(0, 100), pct <= 0)
                    addAction(0, "Cancel", cancel)
                }
            }
            .build()
    }

    private fun fg(text: String, pct: Int? = null) {
        val n = build(text, pct)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NID, n)
        }
    }

    private fun finish(text: String) {
        getSystemService(NotificationManager::class.java).notify(NID + 1, build(text, null))
        if (--live <= 0) stopForeground(STOP_FOREGROUND_REMOVE).also { stopSelf() }
    }

    override fun onDestroy() {
        engine.cancelAll()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
