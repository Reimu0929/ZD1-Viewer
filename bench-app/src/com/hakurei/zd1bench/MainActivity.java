package com.hakurei.zd1bench;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.method.ScrollingMovementMethod;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

public class MainActivity extends Activity {

    private static final String SAMPLE_NAME = "sample_clear.ts";
    private static final String REPORT_NAME = "bench-report.txt";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status;
    private TextView sampleInfo;
    private TextView log;
    private ScrollView scroll;
    private LinearLayout buttonBox;
    private BenchRunner runner;
    private Thread worker;
    private Button stopButton;
    private boolean autoFinish;
    private final StringBuilder logBuffer = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
        updateSampleInfo();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        if (runner != null) runner.stop();
        super.onDestroy();
    }

    private void buildUi() {
        scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(24), dp(16), dp(24), dp(24));
        scroll.addView(root);

        TextView title = new TextView(this);
        title.setText("ZD1 Bench");
        title.setTextSize(28);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setTextColor(Color.WHITE);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("CECH-ZD1J / TT01 Gate 1 performance benchmark");
        sub.setTextSize(14);
        sub.setTextColor(Color.LTGRAY);
        root.addView(sub);

        sampleInfo = new TextView(this);
        sampleInfo.setTextSize(12);
        sampleInfo.setTextColor(Color.GRAY);
        sampleInfo.setPadding(0, dp(8), 0, dp(8));
        root.addView(sampleInfo);

        status = new TextView(this);
        status.setText("idle");
        status.setTextSize(18);
        status.setTextColor(Color.WHITE);
        status.setPadding(0, dp(8), 0, dp(8));
        root.addView(status);

        buttonBox = new LinearLayout(this);
        buttonBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(buttonBox);

        addButton("Decode only 60s (12 x 5s)", "decode", 12);
        addButton("Decode + GL + Encode 720p30 60s", "enc30", 12);
        addButton("Decode + GL + Encode 720p60 60s", "enc60", 12);
        addButton("Decode + GL + Encode 720p30 + MP4 5s", "mp430", 1);
        addButton("Quick decode 10s (2 x 5s)", "decode", 2);
        addButton("Quick encode30 10s (2 x 5s)", "enc30", 2);
        addButton("Quick encode60 10s (2 x 5s)", "enc60", 2);
        addButton("Real-time decode 60s", "decode_rt", 12);
        addButton("Real-time encode30 60s", "enc30_rt", 12);
        addButton("Real-time encode60 60s", "enc60_rt", 12);
        addButton("Real-time encode30 10s", "enc30_rt", 2);
        addButton("Real-time encode 720p15 10s", "enc15_rt", 2);
        addButton("Real-time encode 540p30 10s", "enc30_540_rt", 2);
        addButton("Encoder-only 720p30 5s", "syn30", 1);
        addButton("Encoder-only 720p15 5s", "syn15", 1);
        addButton("Encoder-only 540p30 5s", "syn30_540", 1);
        addButton("ByteBuffer 720p30 10s (real-time)", "bb30_rt", 2);
        addButton("ByteBuffer 720p30 60s (real-time)", "bb30_rt", 12);
        addButton("ByteBuffer 720p30 capacity 10s", "bb30", 2);
        addButton("ByteBuffer 720p15 10s", "bb15_rt", 2);
        addButton("ByteBuffer 540p30 10s", "bb30_540_rt", 2);
        addButton("Hybrid 720p30 10s (capacity)", "hy30", 2);
        addButton("Hybrid 720p30 10s (real-time)", "hy30_rt", 2);
        addButton("Reader hybrid 720p30 10s (capacity)", "hr30", 2);
        addButton("Reader hybrid 720p30 10s (real-time)", "hr30_rt", 2);
        addButton("ByteBuffer tuned 720p30 capacity", "bb30_tall", 2);
        addButton("ByteBuffer op-rate 60 720p30 capacity", "bb30_t60", 2);
        addButton("ByteBuffer out-timeout 0 720p30 capacity", "bb30_t0", 2);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(8), 0, dp(8));
        buttonBox.addView(row);

        stopButton = new Button(this);
        stopButton.setText("Stop");
        stopButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                if (runner != null) runner.stop();
                status.setText("stopping...");
            }
        });
        row.addView(stopButton, new LinearLayout.LayoutParams(0, dp(56), 1f));

        Button show = new Button(this);
        show.setText("Show report");
        show.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                showReport();
            }
        });
        row.addView(show, new LinearLayout.LayoutParams(0, dp(56), 1f));

        log = new TextView(this);
        log.setTextSize(11);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextColor(Color.LTGRAY);
        log.setBackgroundColor(Color.argb(255, 16, 16, 16));
        log.setPadding(dp(8), dp(8), dp(8), dp(8));
        log.setMovementMethod(new ScrollingMovementMethod());
        log.setTextIsSelectable(true);
        log.setText("Ready.\n\nPush the sample first:\n" +
                "adb push sample_clear.ts " + samplePath() + "\n");
        root.addView(log, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(260)));

        setContentView(scroll);
    }

    private void addButton(String text, final String mode, final int runs) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(16);
        b.setGravity(Gravity.CENTER_VERTICAL);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                startTest(mode, runs);
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56));
        lp.setMargins(0, dp(4), 0, dp(4));
        buttonBox.addView(b, lp);
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        String test = intent.getStringExtra("test");
        if (test == null) return;
        int runs = intent.getIntExtra("runs", 0);
        autoFinish = intent.getBooleanExtra("autoFinish", false);
        String mode = test;
        int defaultRuns = 12;
        if ("decode10".equals(test)) { mode = "decode"; defaultRuns = 2; }
        else if ("enc30_10".equals(test)) { mode = "enc30"; defaultRuns = 2; }
        else if ("enc60_10".equals(test)) { mode = "enc60"; defaultRuns = 2; }
        else if ("mp430".equals(test)) { mode = "mp430"; defaultRuns = 1; }
        else if ("decode".equals(test) || "decode60".equals(test)) { mode = "decode"; defaultRuns = 12; }
        else if ("enc30".equals(test)) { mode = "enc30"; defaultRuns = 12; }
        else if ("enc60".equals(test)) { mode = "enc60"; defaultRuns = 12; }
        else if ("rt_decode".equals(test)) { mode = "decode_rt"; defaultRuns = 12; }
        else if ("rt_enc30".equals(test)) { mode = "enc30_rt"; defaultRuns = 12; }
        else if ("rt_enc60".equals(test)) { mode = "enc60_rt"; defaultRuns = 12; }
        else if ("rt_enc30_10".equals(test)) { mode = "enc30_rt"; defaultRuns = 2; }
        else if ("rt_enc15".equals(test)) { mode = "enc15_rt"; defaultRuns = 2; }
        else if ("rt_enc30_540".equals(test)) { mode = "enc30_540_rt"; defaultRuns = 2; }
        else if ("syn30".equals(test)) { mode = "syn30"; defaultRuns = 1; }
        else if ("syn15".equals(test)) { mode = "syn15"; defaultRuns = 1; }
        else if ("syn30_540".equals(test)) { mode = "syn30_540"; defaultRuns = 1; }
        else if ("bb30".equals(test)) { mode = "bb30"; defaultRuns = 2; }
        else if ("bb30_10".equals(test)) { mode = "bb30_rt"; defaultRuns = 2; }
        else if ("bb30_60".equals(test)) { mode = "bb30_rt"; defaultRuns = 12; }
        else if ("bb15".equals(test)) { mode = "bb15_rt"; defaultRuns = 2; }
        else if ("bb30_540".equals(test)) { mode = "bb30_540_rt"; defaultRuns = 2; }
        else if ("hy30".equals(test)) { mode = "hy30"; defaultRuns = 2; }
        else if ("hy30_10".equals(test)) { mode = "hy30_rt"; defaultRuns = 2; }
        else if ("hy30_60".equals(test)) { mode = "hy30_rt"; defaultRuns = 12; }
        else if ("hr30".equals(test)) { mode = "hr30"; defaultRuns = 2; }
        else if ("hr30_10".equals(test)) { mode = "hr30_rt"; defaultRuns = 2; }
        else if ("hr30_60".equals(test)) { mode = "hr30_rt"; defaultRuns = 12; }
        else if ("bb30_tall".equals(test)) { mode = "bb30_tall"; defaultRuns = 2; }
        else if ("bb30_t60".equals(test)) { mode = "bb30_t60"; defaultRuns = 2; }
        else if ("bb30_t120".equals(test)) { mode = "bb30_t120"; defaultRuns = 2; }
        else if ("bb30_t8".equals(test)) { mode = "bb30_t8"; defaultRuns = 2; }
        else if ("bb30_t0".equals(test)) { mode = "bb30_t0"; defaultRuns = 2; }
        if (runs <= 0) runs = defaultRuns;
        final String fmode = mode;
        final int fruns = runs;
        ui.postDelayed(new Runnable() {
            @Override public void run() {
                startTest(fmode, fruns);
            }
        }, 600);
    }

    private void startTest(String mode, int runs) {
        if (runner != null) return;
        File sample = sampleFile();
        if (sample == null || !sample.isFile()) {
            status.setText("sample missing");
            appendLog("Sample not found: " + samplePath() + "\n" +
                    "Push it with:\n" +
                    "adb push sample_clear.ts " + samplePath() + "\n");
            return;
        }
        final BenchRunner.Config cfg = new BenchRunner.Config();
        cfg.mode = mode;
        cfg.runs = runs;
        cfg.samplePath = sample.getAbsolutePath();
        cfg.reportPath = reportPath();
        cfg.outDir = outDir();
        File parent = new File(cfg.reportPath).getParentFile();
        if (parent != null) parent.mkdirs();

        logBuffer.setLength(0);
        log.setText("");
        status.setText("starting " + mode + " x" + runs + "...");
        setButtonsEnabled(false);

        runner = new BenchRunner(cfg, new BenchRunner.Listener() {
            @Override public void onLog(final String line) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        appendLog(line + "\n");
                    }
                });
            }

            @Override public void onProgress(final String line) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        status.setText(line);
                    }
                });
            }

            @Override public void onDone(final String report, final boolean pass) {
                ui.post(new Runnable() {
                    @Override public void run() {
                        status.setText(pass ? "DONE: PASS (>=1.2x)" : "DONE: see report");
                        appendLog("\n" + report);
                        setButtonsEnabled(true);
                        runner = null;
                        if (autoFinish) {
                            ui.postDelayed(new Runnable() {
                                @Override public void run() {
                                    finish();
                                }
                            }, 1500);
                        }
                    }
                });
            }
        });

        worker = new Thread(runner, "ZD1BenchRunner");
        worker.start();
    }

    private void setButtonsEnabled(boolean enabled) {
        for (int i = 0; i < buttonBox.getChildCount(); i++) {
            View child = buttonBox.getChildAt(i);
            if (child instanceof Button) {
                child.setEnabled(enabled);
            } else if (child instanceof LinearLayout) {
                for (int j = 0; j < ((LinearLayout) child).getChildCount(); j++) {
                    ((LinearLayout) child).getChildAt(j).setEnabled(enabled);
                }
            }
        }
        // Stop must stay usable while a benchmark is running.
        if (!enabled && stopButton != null) stopButton.setEnabled(true);
    }

    private void appendLog(String line) {
        logBuffer.append(line);
        // Keep the view bounded so a long run does not make the UI sluggish.
        if (logBuffer.length() > 40000) {
            logBuffer.delete(0, logBuffer.length() - 30000);
        }
        log.setText(logBuffer.toString());
        scroll.post(new Runnable() {
            @Override public void run() {
                scroll.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private void updateSampleInfo() {
        File sample = sampleFile();
        if (sample != null && sample.isFile()) {
            sampleInfo.setText("sample: " + sample.getAbsolutePath() + " (" + sample.length() + " bytes)");
        } else {
            sampleInfo.setText("sample: " + samplePath() + " (missing)");
        }
    }

    private void showReport() {
        try {
            File f = new File(reportPath());
            if (!f.isFile()) {
                appendLog("No report yet: " + f.getAbsolutePath() + "\n");
                return;
            }
            BufferedReader r = new BufferedReader(new FileReader(f));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            r.close();
            logBuffer.setLength(0);
            appendLog(sb.toString());
        } catch (Throwable t) {
            appendLog("read report failed: " + t + "\n");
        }
    }

    private File sampleFile() {
        File dir = getExternalFilesDir(null);
        if (dir == null) return null;
        File f = new File(dir, SAMPLE_NAME);
        if (f.isFile()) return f;
        File alt = new File(dir, "sample.ts");
        if (alt.isFile()) return alt;
        return f;
    }

    private String samplePath() {
        File dir = getExternalFilesDir(null);
        File f = dir == null ? new File(SAMPLE_NAME) : new File(dir, SAMPLE_NAME);
        return f.getAbsolutePath();
    }

    private String reportPath() {
        File dir = getExternalFilesDir(null);
        File f = dir == null ? new File(REPORT_NAME) : new File(dir, REPORT_NAME);
        return f.getAbsolutePath();
    }

    private String outDir() {
        File dir = getExternalFilesDir(null);
        File f = dir == null ? new File("mp4") : new File(dir, "mp4");
        return f.getAbsolutePath();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }
}
