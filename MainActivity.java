package dev.dlx.app;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.Locale;

public class MainActivity extends Activity {

    static final String ACTION_PROGRESS = "dev.dlx.app.PROGRESS";
    static final String ACTION_DONE = "dev.dlx.app.DONE";
    static final String ACTION_FAILED = "dev.dlx.app.FAILED";
    static final String ACTION_STREAM_READY = "dev.dlx.app.STREAM";
    static final String EXTRA_TEXT = "text";

    private EditText urlsBox, refererBox, uaBox, cookieBox, limitBox, mirrorsBox, connsBox, concBox;
    private TextView status, logView;
    private Button goBtn, pauseBtn;
    private String streamMime = "application/octet-stream";
    private final StringBuilder history = new StringBuilder();

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent i) {
            String a = i.getAction();
            String t = i.getStringExtra(EXTRA_TEXT);
            if (ACTION_PROGRESS.equals(a)) {
                status.setText(t);
                goBtn.setText("RUNNING");
                pauseBtn.setEnabled(true);
            } else if (ACTION_DONE.equals(a)) {
                status.setText(t);
                append(t);
                goBtn.setText("DOWNLOAD QUEUE");
                pauseBtn.setEnabled(false);
            } else if (ACTION_FAILED.equals(a)) {
                status.setText(t);
                append(t);
                goBtn.setText("DOWNLOAD QUEUE");
                pauseBtn.setEnabled(false);
            } else if (ACTION_STREAM_READY.equals(a)) {
                openPlayer(t);
            }
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        float d = getResources().getDisplayMetrics().density;
        int pad = (int) (16 * d);

        ScrollView outer = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        outer.addView(root);

        TextView title = new TextView(this);
        title.setText("dlx");
        title.setTextSize(24);
        root.addView(title);

        urlsBox = field(root, "URLs - one per line (queue)", 4);
        Intent in = getIntent();
        if (in != null) {
            String shared = in.getStringExtra(Intent.EXTRA_TEXT);
            if (shared == null) shared = in.getDataString();
            if (shared != null) urlsBox.setText(shared);
        }

        refererBox = field(root, "Referer (optional)", 1);
        uaBox = field(root, "User-Agent (optional)", 1);
        cookieBox = field(root, "Cookie (optional)", 1);
        limitBox = field(root, "Speed limit per task, e.g. 2m (optional)", 1);
        mirrorsBox = field(root, "Mirror URLs, comma separated (optional)", 1);

        LinearLayout nums = new LinearLayout(this);
        nums.setOrientation(LinearLayout.HORIZONTAL);
        connsBox = small(nums, "conns", "16");
        concBox = small(nums, "tasks at once", "2");
        root.addView(nums);

        goBtn = button("DOWNLOAD QUEUE");
        goBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { start(false); }
        });
        root.addView(goBtn);

        Button streamBtn = button("STREAM FIRST URL");
        streamBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { start(true); }
        });
        root.addView(streamBtn);

        pauseBtn = button("PAUSE ALL");
        pauseBtn.setEnabled(false);
        pauseBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, DownloadService.class);
                i.setAction(DownloadService.ACTION_PAUSE);
                startService(i);
                status.setText("pausing...");
            }
        });
        root.addView(pauseBtn);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button recent = button("RECENT");
        recent.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showRecent(); }
        });
        Button clear = button("CLEAR");
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                history.setLength(0);
                logView.setText("");
                status.setText("");
            }
        });
        row.addView(recent, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(clear, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(row);

        status = new TextView(this);
        status.setTextSize(15);
        root.addView(status);

        logView = new TextView(this);
        logView.setTextSize(13);
        root.addView(logView);

        setContentView(outer);
        askStorage();
    }

    private EditText field(LinearLayout p, String hint, int lines) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine(lines == 1);
        if (lines > 1) e.setMinLines(lines);
        p.addView(e);
        return e;
    }

    private EditText small(LinearLayout p, String hint, String def) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(def);
        e.setSingleLine(true);
        p.addView(e, new LinearLayout.LayoutParams(0, -2, 1f));
        return e;
    }

    private Button button(String label) {
        Button b = new Button(this);
        b.setText(label);
        return b;
    }

    private void askStorage() {
        if (Build.VERSION.SDK_INT >= 23) {
            if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
            }
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (r.length > 0 && r[0] != PackageManager.PERMISSION_GRANTED) {
            status.setText("storage permission denied - downloads will fail");
        }
    }

    private String[] parseUrls() {
        String[] parts = urlsBox.getText().toString().split("\\s+");
        ArrayList<String> out = new ArrayList<String>();
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.startsWith("http")) out.add(p);
        }
        return out.toArray(new String[out.size()]);
    }

    private void start(boolean stream) {
        String[] urls = parseUrls();
        if (urls.length == 0) { status.setText("paste at least one http URL"); return; }
        int conns = intOf(connsBox, 16);
        int conc = intOf(concBox, 2);
        if (stream) { urls = new String[]{ urls[0] }; conc = 1; }
        streamMime = StreamServer.guessMime(urls[0]);

        Intent i = new Intent(this, DownloadService.class);
        i.setAction(stream ? DownloadService.ACTION_STREAM : DownloadService.ACTION_START);
        i.putExtra(DownloadService.EXTRA_URLS, urls);
        i.putExtra(DownloadService.EXTRA_CONNS, conns);
        i.putExtra(DownloadService.EXTRA_CONC, conc);
        i.putExtra(DownloadService.EXTRA_LIMIT, limitBox.getText().toString().trim());
        i.putExtra(DownloadService.EXTRA_REFERER, refererBox.getText().toString().trim());
        i.putExtra(DownloadService.EXTRA_UA, uaBox.getText().toString().trim());
        i.putExtra(DownloadService.EXTRA_COOKIE, cookieBox.getText().toString().trim());
        i.putExtra(DownloadService.EXTRA_MIRRORS, mirrorsBox.getText().toString().trim());
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);

        goBtn.setText("RUNNING");
        pauseBtn.setEnabled(true);
        status.setText("queued " + urls.length + " - starting...");
    }

    private int intOf(EditText e, int fb) {
        try {
            int v = Integer.parseInt(e.getText().toString().trim());
            if (v < 1) return fb;
            return Math.min(v, 32);
        } catch (Throwable t) { return fb; }
    }

    private void openPlayer(String url) {
        try {
            Intent v = new Intent(Intent.ACTION_VIEW);
            v.setDataAndType(Uri.parse(url), streamMime);
            v.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(v);
            append("streaming: " + url);
            status.setText("playing - VLC recommended");
        } catch (Throwable t) {
            status.setText("no player found - install VLC");
            append("open manually: " + url);
        }
    }

    private void showRecent() {
        File dir = downloadDir();
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) {
            append("nothing yet in " + dir.getAbsolutePath());
            return;
        }
        Arrays.sort(files, new Comparator<File>() {
            public int compare(File a, File b) {
                return Long.compare(b.lastModified(), a.lastModified());
            }
        });
        SimpleDateFormat f = new SimpleDateFormat("dd MMM HH:mm", Locale.US);
        history.setLength(0);
        for (int i = 0; i < files.length && i < 40; i++) {
            File x = files[i];
            if (!x.isFile()) continue;
            history.append(f.format(new Date(x.lastModified())))
                   .append("  ").append(x.getName())
                   .append("  ")
                   .append(String.format(Locale.US, "%.1f MB", x.length() / 1048576.0))
                   .append("\n");
        }
        logView.setText(history.toString());
    }

    static File downloadDir() {
        File base = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        File dir = new File(base, "dlx");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private void append(String s) {
        history.append(s).append("\n");
        logView.setText(history.toString());
    }

    @Override protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_PROGRESS);
        f.addAction(ACTION_DONE);
        f.addAction(ACTION_FAILED);
        f.addAction(ACTION_STREAM_READY);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(rx, f);
    }

    @Override protected void onPause() {
        super.onPause();
        try { unregisterReceiver(rx); } catch (Throwable ignored) { }
    }
}
