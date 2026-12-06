package dev.dlx.app;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import android.text.method.ScrollingMovementMethod;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

/**
 * One screen: URL field, Download, Cancel, Recent, Clear.
 *
 * Deliberately plain android.* APIs only - no AndroidX, no Kotlin, no
 * data-binding. The APK is assembled by hand (aapt2 + d8 + apksigner) because
 * this build environment has no Gradle, and every extra dependency is another
 * way for that assembly to fail on a machine nobody can debug interactively.
 */
public class MainActivity extends Activity {

    static final String ACTION_PROGRESS = "dev.dlx.app.PROGRESS";
    static final String ACTION_DONE = "dev.dlx.app.DONE";
    static final String ACTION_FAILED = "dev.dlx.app.FAILED";
    static final String EXTRA_TEXT = "text";

    private EditText urlField;
    private TextView status;
    private TextView log;
    private final StringBuilder history = new StringBuilder();

    private final BroadcastReceiver rx = new BroadcastReceiver() {
        @Override public void onReceive(Context ctx, Intent i) {
            String action = i.getAction();
            String text = i.getStringExtra(EXTRA_TEXT);
            if (ACTION_PROGRESS.equals(action)) {
                status.setText(text);
            } else if (ACTION_DONE.equals(action)) {
                status.setText("saved");
                append("saved: " + text);
            } else if (ACTION_FAILED.equals(action)) {
                status.setText("failed: " + text);
                append("error: " + text);
            }
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);

        int pad = (int) (16 * getResources().getDisplayMetrics().density);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("dlx");
        title.setTextSize(22);
        root.addView(title);

        urlField = new EditText(this);
        urlField.setHint("paste a direct file URL (https://...)");
        urlField.setSingleLine(false);
        urlField.setMinLines(2);
        String shared = null;
        if (getIntent() != null) {
            shared = getIntent().getStringExtra(Intent.EXTRA_TEXT);
            if (shared == null && Intent.ACTION_SEND.equals(getIntent().getAction())) {
                shared = getIntent().getStringExtra(Intent.EXTRA_TEXT);
            }
        }
        if (shared != null) urlField.setText(shared);
        root.addView(urlField);

        Button dl = new Button(this);
        dl.setText("Download");
        root.addView(dl);

        Button cancel = new Button(this);
        cancel.setText("Cancel");
        root.addView(cancel);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        Button recent = new Button(this);
        recent.setText("Recent");
        Button clear = new Button(this);
        clear.setText("Clear");
        row.addView(recent, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(clear, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(row);

        status = new TextView(this);
        status.setText("idle");
        status.setTextSize(14);
        root.addView(status);

        log = new TextView(this);
        log.setTextSize(11);
        log.setMovementMethod(new ScrollingMovementMethod());
        log.setTextIsSelectable(true);
        root.addView(log, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);

        dl.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                String u = urlField.getText().toString().trim();
                if (u.isEmpty()) { status.setText("paste a URL first"); return; }
                if (!u.startsWith("http://") && !u.startsWith("https://")) {
                    status.setText("only http(s) URLs");
                    return;
                }
                status.setText("starting...");
                DownloadService.start(MainActivity.this, u);
            }
        });

        cancel.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                DownloadService.cancel(MainActivity.this);
                status.setText("cancelled - downloading again resumes");
            }
        });

        recent.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { showHistory(); }
        });

        clear.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                File f = new File(getFilesDir(), "history.jsonl");
                boolean ok = !f.exists() || f.delete();
                history.setLength(0);
                log.setText(ok ? "history cleared" : "could not clear history");
            }
        });

        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    private void showHistory() {
        history.setLength(0);
        File f = new File(getFilesDir(), "history.jsonl");
        if (!f.exists()) { log.setText("no downloads yet"); return; }
        try {
            BufferedReader r = new BufferedReader(new FileReader(f));
            String line;
            int n = 0;
            while ((line = r.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                // The engine writes one JSON object per line. Show it verbatim
                // rather than parsing: no dependency, and no chance of a parse
                // bug hiding a real record.
                append(line);
                n++;
            }
            r.close();
            if (n == 0) log.setText("no downloads yet");
        } catch (Exception e) {
            log.setText("cannot read history: " + e);
        }
    }

    @Override protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter();
        f.addAction(ACTION_PROGRESS);
        f.addAction(ACTION_DONE);
        f.addAction(ACTION_FAILED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(rx, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
                    if (Build.VERSION.SDK_INT >= 33) registerReceiver(rx, f, 4); else registerReceiver(rx, f);
        }
        String s = DownloadService.lastStatus;
        if (s != null) status.setText(s);
    }

    @Override protected void onPause() {
        super.onPause();
        try { unregisterReceiver(rx); } catch (Exception ignored) { }
    }

    private void append(String s) {
        history.append(s).append('\n');
        log.setText(history.toString());
    }
}
