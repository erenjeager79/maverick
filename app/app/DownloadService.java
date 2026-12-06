package dev.dlx.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

public class DownloadService extends Service {

    static final String CHAN = "dlx";
    static final int NOTIF = 7;
    static final int STREAM_PORT = 8765;

    static final String ACTION_START = "dev.dlx.app.START";
    static final String ACTION_STREAM = "dev.dlx.app.STREAMSTART";
    static final String ACTION_PAUSE = "dev.dlx.app.PAUSE";

    static final String EXTRA_URLS = "urls";
    static final String EXTRA_CONNS = "conns";
    static final String EXTRA_CONC = "conc";
    static final String EXTRA_LIMIT = "limit";
    static final String EXTRA_REFERER = "referer";
    static final String EXTRA_UA = "ua";
    static final String EXTRA_COOKIE = "cookie";
    static final String EXTRA_MIRRORS = "mirrors";

    private final Object lock = new Object();
    private final List<Process> procs = new ArrayList<Process>();
    private volatile boolean stopping = false;
    private volatile String lastStatus = "starting";
    private StreamServer server;

    private long[] done, total, rate;
    private int finishedCount;

    @Override public IBinder onBind(Intent i) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();

        if (ACTION_PAUSE.equals(action)) {
            stopping = true;
            synchronized (lock) {
                for (int i = 0; i < procs.size(); i++) {
                    try { procs.get(i).destroy(); } catch (Throwable ignored) { }
                }
            }
            if (server != null) server.markFinished();
            return START_NOT_STICKY;
        }

        String[] urls = intent == null ? null : intent.getStringArrayExtra(EXTRA_URLS);
        if (urls == null || urls.length == 0) { stopSelf(); return START_NOT_STICKY; }

        stopping = false;
        finishedCount = 0;
        final boolean streaming = ACTION_STREAM.equals(action);
        final int conns = intent.getIntExtra(EXTRA_CONNS, 16);
        final int conc = intent.getIntExtra(EXTRA_CONC, 2);
        final String limit = intent.getStringExtra(EXTRA_LIMIT);
        final String referer = intent.getStringExtra(EXTRA_REFERER);
        final String ua = intent.getStringExtra(EXTRA_UA);
        final String cookie = intent.getStringExtra(EXTRA_COOKIE);
        final String mirrorsRaw = intent.getStringExtra(EXTRA_MIRRORS);

        createChannel();
        startForegroundCompat(note(streaming ? "preparing stream..." : "connecting...", 0));

        final String[] fu = urls;
        Thread t = new Thread(new Runnable() {
            public void run() {
                runQueue(fu, streaming, conns, conc, limit, referer, ua, cookie, mirrorsRaw);
            }
        });
        t.setDaemon(true);
        t.start();
        return START_NOT_STICKY;
    }

    private void runQueue(String[] urls, boolean streaming, int conns, int conc,
                          String limit, String referer, String ua, String cookie, String mirrorsRaw) {
        File dir = MainActivity.downloadDir();
        dir.mkdirs();

        String bin;
        try {
            bin = enginePath();
        } catch (Throwable t) {
            finishWith("cannot start engine: " + t.getMessage());
            return;
        }

        int n = urls.length;
        done = new long[n];
        total = new long[n];
        rate = new long[n];
        final String[] paths = new String[n];
        final int[] codes = new int[n];
        for (int i = 0; i < n; i++) codes[i] = -1;

        if (streaming) {
            try {
                server = new StreamServer(STREAM_PORT);
                server.start();
                watch(dir, urls[0]);
            } catch (Throwable t) {
                server = null;
            }
        }

        final String fbin = bin;
        final File fdir = dir;
        final int fconns = streaming ? 1 : conns;
        final String flimit = limit, fref = referer, fua = ua, fcookie = cookie;
        final String[] fmirrors = splitMirrors(mirrorsRaw);
        final String[] furls = urls;
        final String[] fpaths = paths;
        final int[] fcodes = codes;

        AtomicInteger next = new AtomicInteger(0);
        int workers = Math.max(1, Math.min(conc, n));
        Thread[] ts = new Thread[workers];
        for (int w = 0; w < workers; w++) {
            ts[w] = new Thread(new Runnable() {
                public void run() {
                    while (!stopping) {
                        int i = next.getAndIncrement();
                        if (i >= furls.length) return;
                        fcodes[i] = runOne(fbin, furls[i], fdir, fconns, flimit,
                                fref, fua, fcookie, fmirrors, i, fpaths, furls.length);
                    }
                }
            });
            ts[w].setDaemon(true);
            ts[w].start();
        }

        for (int w = 0; w < workers; w++) {
            try { ts[w].join(); } catch (Throwable ignored) { }
        }
        if (server != null) server.markFinished();

        int ok = 0, bad = 0, paused = 0;
        for (int i = 0; i < n; i++) {
            if (codes[i] == 0) ok++;
            else if (codes[i] == 143 || codes[i] == 137) paused++;
            else bad++;
        }

        if (stopping && paused > 0) {
            broadcast(MainActivity.ACTION_FAILED, "paused - " + ok + " done, " + paused + " resumable");
        } else if (ok == n) {
            String msg = (n == 1 && paths[0] != null) ? "saved: " + paths[0]
                    : "saved " + ok + " file(s) to " + dir.getAbsolutePath();
            broadcast(MainActivity.ACTION_DONE, msg);
        } else {
            broadcast(MainActivity.ACTION_FAILED, ok + " done, " + bad + " failed, " + paused + " paused");
        }
        stopEverything();
    }

    private int runOne(String bin, String url, File dir, int conns, String limit,
                       String referer, String ua, String cookie, String[] mirrors,
                       int idx, String[] paths, int n) {
        List<String> cmd = new ArrayList<String>();
        cmd.add(bin);
        cmd.add("get");
        cmd.add(url);
        cmd.add("-x");
        cmd.add(String.valueOf(conns));
        cmd.add("-d");
        cmd.add(dir.getAbsolutePath());
        cmd.add("--verify");
        cmd.add("--json");
        if (limit != null && limit.length() > 0) { cmd.add("--limit-rate"); cmd.add(limit); }
        if (referer != null && referer.length() > 0) { cmd.add("--header"); cmd.add("Referer: " + referer); }
        if (ua != null && ua.length() > 0) { cmd.add("--header"); cmd.add("User-Agent: " + ua); }
        if (cookie != null && cookie.length() > 0) { cmd.add("--header"); cmd.add("Cookie: " + cookie); }
        for (int m = 0; m < mirrors.length; m++) {
            if (mirrors[m].length() > 0) { cmd.add("--mirror"); cmd.add(mirrors[m]); }
        }

        Process proc;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.environment().put("HOME", getFilesDir().getAbsolutePath());
            pb.environment().put("DLX_HISTORY", new File(getFilesDir(), "history.jsonl").getAbsolutePath());
            proc = pb.start();
        } catch (Throwable t) {
            return 1;
        }
        synchronized (lock) { procs.add(proc); }

        final Process p = proc;
        final StringBuilder tail = new StringBuilder();
        Thread et = new Thread(new Runnable() {
            public void run() {
                try {
                    BufferedReader r = new BufferedReader(new InputStreamReader(p.getErrorStream()));
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (tail.length() < 4000) tail.append(line).append('\n');
                    }
                } catch (Throwable ignored) { }
            }
        });
        et.setDaemon(true);
        et.start();

        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.trim().length() == 0) continue;
                if (line.indexOf("\"event\":\"progress\"") >= 0) {
                    synchronized (lock) {
                        done[idx] = num(line, "\"done\":");
                        total[idx] = num(line, "\"total\":");
                        rate[idx] = num(line, "\"rate\":");
                    }
                    pushProgress(n);
                } else if (line.indexOf("\"event\":\"done\"") >= 0) {
                    paths[idx] = str(line, "\"path\":\"");
                    synchronized (lock) {
                        if (total[idx] > 0) done[idx] = total[idx];
                    }
                    pushProgress(n);
                }
            }
        } catch (Throwable ignored) { }

        int code = 1;
        try { code = proc.waitFor(); } catch (Throwable ignored) { }
        try { et.join(1200); } catch (Throwable ignored) { }
        synchronized (lock) {
            procs.remove(proc);
            finishedCount++;
        }
        if (code != 0 && code != 143 && code != 137) {
            broadcast(MainActivity.ACTION_FAILED, "stopped: " + friendly(tail.toString(), code));
        }
        pushProgress(n);
        return code;
    }

    private void pushProgress(int n) {
        long dsum = 0, tsum = 0, rsum = 0;
        int fin;
        synchronized (lock) {
            for (int i = 0; i < n; i++) {
                dsum += done[i];
                tsum += total[i];
                rsum += rate[i];
            }
            fin = finishedCount;
        }
        String head = n > 1 ? (fin + "/" + n + "  ") : "";
        String text = head + mb(dsum) + " / " + mb(tsum) + " MB   " + mb(rsum) + " MB/s";
        int pct = tsum > 0 ? (int) (100L * dsum / tsum) : 0;
        if (pct > 100) pct = 100;
        broadcast(MainActivity.ACTION_PROGRESS, text);
        update(pct, text);
    }

    private void watch(final File dir, final String url) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                long deadline = System.currentTimeMillis() + 120000L;
                while (System.currentTimeMillis() < deadline && server != null) {
                    File[] fs = dir.listFiles();
                    File best = null;
                    if (fs != null) {
                        for (int i = 0; i < fs.length; i++) {
                            File f = fs[i];
                            if (!f.isFile()) continue;
                            String nm = f.getName();
                            if (nm.endsWith(".jsonl") || nm.endsWith(".crcs")) continue;
                            if (f.length() < 262144) continue;
                            if (best == null || f.length() > best.length()) best = f;
                        }
                    }
                    if (best != null) {
                        server.setFile(best, StreamServer.guessMime(url));
                        broadcast(MainActivity.ACTION_STREAM_READY,
                                "http://127.0.0.1:" + STREAM_PORT + "/stream");
                        return;
                    }
                    try { Thread.sleep(400); } catch (InterruptedException ignored) { }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    private static String[] splitMirrors(String raw) {
        if (raw == null || raw.trim().length() == 0) return new String[0];
        String[] parts = raw.split(",");
        List<String> out = new ArrayList<String>();
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.length() > 0) out.add(p);
        }
        return out.toArray(new String[out.size()]);
    }

    private String enginePath() throws Exception {
        File f = new File(getApplicationInfo().nativeLibraryDir, "libdlx.so");
        if (!f.exists()) throw new Exception("engine not in APK: " + f);
        if (!f.canExecute()) throw new Exception("engine not executable: " + f);
        return f.getAbsolutePath();
    }

    private static String friendly(String e, int code) {
        if (e.indexOf("not enough disk space") >= 0) return "not enough free space";
        if (e.indexOf("up to date") >= 0) return "already up to date";
        if (e.indexOf("403") >= 0) return "server refused (403) - link expired";
        if (e.indexOf("404") >= 0) return "not found (404)";
        if (e.indexOf("CHECKSUM MISMATCH") >= 0) return "bytes failed verification";
        String last = "";
        String[] parts = e.split("\n");
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].trim().length() > 0) last = parts[i].trim();
        }
        return last.length() == 0 ? ("engine exit " + code) : last;
    }

    private void finishWith(String msg) {
        broadcast(MainActivity.ACTION_FAILED, msg);
        stopEverything();
    }

    private void stopEverything() {
        try { stopForeground(true); } catch (Throwable ignored) { }
        if (server != null) { server.stop(); server = null; }
        stopSelf();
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
            NotificationChannel c = new NotificationChannel(CHAN, "Downloads", NotificationManager.IMPORTANCE_LOW);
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

        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        int fl = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        b.setContentIntent(PendingIntent.getActivity(this, 0, open, fl));

        Intent pause = new Intent(this, DownloadService.class);
        pause.setAction(ACTION_PAUSE);
        b.addAction(new Notification.Action.Builder(
                null, "Pause", PendingIntent.getService(this, 1, pause, fl)).build());

        if (pct > 0) b.setProgress(100, pct, false);
        return b.build();
    }

    private void update(int pct, String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            String t = text != null ? text : lastStatus;
            nm.notify(NOTIF, note(t, pct));
        } catch (Throwable ignored) { }
    }

    private void startForegroundCompat(Notification n) {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF, n);
            }
        } catch (Throwable t) {
            startForeground(NOTIF, n);
        }
    }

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
        return String.format(Locale.US, "%.1f", bytes / 1048576.0);
    }
}
