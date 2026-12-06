package dev.dlx.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs the engine as a child process and reports progress by broadcast.
 *
 * A subprocess rather than JNI on purpose: crash isolation (a panic in the engine
 * cannot take the UI down), free cancellation (destroy() is SIGTERM), and no
 * need to keep the Rust ABI stable across versions.
 *
 * Contract with the engine: `dlx get <url> --json` writes one JSON object per
 * line to stdout and exits 0 on success. Every prompt here is a line from the
 * engine, not a fabricated estimate.
 */
public class DownloadService extends Service {

    static final String CHAN = "dlx";
    static final int NOTIF = 42;

    static volatile String lastStatus = null;
    private static volatile Process current = null;

    private Thread worker;

    static void start(Context c, String url) {
        Intent i = new Intent(c, DownloadService.class);
        i.putExtra("url", url);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    }

    static void cancel(Context c) {
        Process p = current;
        if (p != null) p.destroy();
        c.stopService(new Intent(c, DownloadService.class));
    }

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) { stopSelf(); return START_NOT_STICKY; }
        final String url = intent.getStringExtra("url");

        createChannel();
        startForeground(NOTIF, note("Starting…", 0));

        worker = new Thread(new Runnable() {
            @Override public void run() { download(url == null ? "" : url); }
        });
        worker.setDaemon(true);
        worker.start();

        return START_NOT_STICKY;
    }

    private void download(String url) {
        File dir = new File(getFilesDir(), "downloads");
        if (!dir.exists() && !dir.mkdirs()) {
            fail("cannot create " + dir);
            return;
        }
        // The engine defaults to $HOME/.dlx/history.jsonl; on Android the process
        // HOME is "/" and is not writable, so history must be pointed at the data
        // dir explicitly or it silently never records anything.
        File history = new File(getFilesDir(), "history.jsonl");

        try {
            String bin = installEngine();
            List<String> cmd = new ArrayList<String>();
            cmd.add(bin);
            cmd.add("get");
            cmd.add(url);
            cmd.add("-x");
            cmd.add("16");
            cmd.add("-d");
            cmd.add(dir.getAbsolutePath());
            cmd.add("--json");

            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().put("DLX_HISTORY", history.getAbsolutePath());
            pb.redirectErrorStream(false);
            Process p = pb.start();
            current = p;

            // Drain stderr on its own thread, or a chatty engine fills the pipe
            // buffer and blocks forever.
            final StringBuilder err = new StringBuilder();
            final java.io.InputStream pipe = p.getErrorStream();
            Thread er = new Thread(new Runnable() {
                @Override public void run() {
                    try {
                        BufferedReader r = new BufferedReader(new InputStreamReader(pipe));
                        String l;
                        while ((l = r.readLine()) != null) {
                            if (err.length() < 4096) err.append(l).append('\n');
                        }
                    } catch (Exception ignored) { }
                }
            });
            er.setDaemon(true);
            er.start();

            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            String lastPath = null;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                // Minimal, dependency-free parsing: the only fields that matter for
                // the UI are done/total/rate (progress) and path (done).
                long done = num(line, "\"done\":");
                long total = num(line, "\"total\":");
                long rate = num(line, "\"rate\":");
                if (line.contains("\"event\":\"progress\"") && total > 0) {
                    int pct = (int) (100 * done / total);
                    broadcast(MainActivity.ACTION_PROGRESS,
                            mb(done) + " / " + mb(total) + " MB  " + mb(rate) + "/s");
                    update(pct);
                } else if (line.contains("\"event\":\"done\"")) {
                    lastPath = str(line, "\"path\":\"");
                }
            }
            int code = p.waitFor();
            try { er.join(1000); } catch (InterruptedException ignored) { }
            current = null;

            if (code == 0) {
                String msg = lastPath != null ? lastPath : dir.getAbsolutePath();
                broadcast(MainActivity.ACTION_DONE, msg);
                update(100, "Saved");
                stopSelf();
            } else if (code == 143) {
                broadcast(MainActivity.ACTION_FAILED, "cancelled (resume by downloading again)");
                stopSelf();
            } else {
                fail(friendly(err.toString(), code));
            }
        } catch (Throwable t) {
            fail(String.valueOf(t));
        }
    }

    /** Turn engine stderr into something a person can act on. */
    private static String friendly(String err, int code) {
        if (err.contains("not enough disk space")) return err.trim();
        if (err.contains("up to date")) return "already up to date";
        if (err.contains("403")) return "server refused (403) — link expired or needs a login";
        if (err.contains("404")) return "not found (404)";
        if (err.contains("CHECKSUM MISMATCH")) return "downloaded bytes failed verification";
        String last = "";
        for (String l : err.split("\n")) if (!l.trim().isEmpty()) last = l.trim();
        return last.isEmpty() ? ("engine exit " + code) : last;
    }

    private void fail(String msg) {
        broadcast(MainActivity.ACTION_FAILED, msg);
        update(0, "Failed");
        stopSelf();
    }

    /**
     * Copy the engine out of assets into filesDir and make it executable.
     *
     * Android will not exec straight out of the APK. The copy is stamped with the
     * version name so a reinstall replaces it instead of running a stale binary.
     */
    private String installEngine() throws Exception {
        File out = new File(getFilesDir(), "dlx");
        File stamp = new File(getFilesDir(), "dlx.stamp");
        String want;
        try {
            want = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            want = "0";
        }
        if (want == null) want = "0";
        String have = "";
        if (stamp.exists()) {
            BufferedReader r = new BufferedReader(new java.io.FileReader(stamp));
            have = r.readLine();
            r.close();
        }
        if (!out.exists() || !want.equals(have)) {
            java.io.InputStream in = getAssets().open("dlx");
            java.io.FileOutputStream os = new java.io.FileOutputStream(out);
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            os.close();
            in.close();
            out.setExecutable(true, false);
            java.io.FileWriter w = new java.io.FileWriter(stamp);
            w.write(want);
            w.close();
        }
        if (!out.canExecute()) out.setExecutable(true, false);
        if (!out.canExecute()) throw new Exception("engine is not executable: " + out);
        return out.getAbsolutePath();
    }

    private void broadcast(String action, String text) {
        lastStatus = text;
        Intent i = new Intent(action);
        i.setPackage(getPackageName());
        i.putExtra(MainActivity.EXTRA_TEXT, text);
        sendBroadcast(i);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            NotificationChannel c = new NotificationChannel(
                    CHAN, "Downloads", NotificationManager.IMPORTANCE_LOW);
            c.setDescription("Download progress");
            nm.createNotificationChannel(c);
        }
    }

    private Notification note(String text, int pct) {
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHAN)
                : new Notification.Builder(this);
        b.setContentTitle("dlx")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true);
        if (pct > 0) b.setProgress(100, pct, false);
        return b.build();
    }

    private void update(int pct) { update(pct, null); }

    private void update(int pct, String text) {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        String t = text != null ? text : (lastStatus != null ? lastStatus : "Downloading…");
        nm.notify(NOTIF, note(t, pct));
    }

    // ---- tiny JSON field readers (no dependency, no full parser) -------------
    static long num(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) return 0;
        i += key.length();
        int j = i;
        while (j < s.length() && (Character.isDigit(s.charAt(j)) || s.charAt(j) == '-')) j++;
        try { return Long.parseLong(s.substring(i, j)); } catch (Exception e) { return 0; }
    }

    static String str(String s, String key) {
        int i = s.indexOf(key);
        if (i < 0) return null;
        i += key.length();
        int j = s.indexOf('"', i);
        return j < 0 ? null : s.substring(i, j);
    }

    static String mb(long bytes) {
        return String.format(java.util.Locale.US, "%.1f", bytes / 1048576.0);
    }
}
