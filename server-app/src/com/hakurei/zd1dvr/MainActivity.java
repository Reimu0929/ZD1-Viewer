package com.hakurei.zd1dvr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public final class MainActivity extends Activity {
    private static final String TAG = "ZD1DVR";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private DvrDatabase db;
    private Settings settings;

    private TextView urlView;
    private TextView passwordView;
    private TextView statusView;
    private TextView logView;
    private Spinner serviceSpinner;
    private Button recordStopButton;

    private List<Models.Service> services = new ArrayList<Models.Service>();
    private String servicesSignature = "";
    private String selectedServiceId = "";
    private long lastDataVersion = -1;
    private boolean populatingSpinner;

    private final Runnable poll = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        db = new DvrDatabase(this);
        settings = new Settings(this);
        buildUi();
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 1);
        }
        DvrService.startAction(this, DvrService.ACTION_ENSURE);
    }

    @Override
    protected void onResume() {
        super.onResume();
        handler.removeCallbacks(poll);
        handler.post(poll);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(poll);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(poll);
        if (db != null) db.close();
        super.onDestroy();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(28), dp(20), dp(28), dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setContentView(scroll);

        TextView title = new TextView(this);
        title.setText("ZD1 DVR 管理メニュー");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("録画・予約・スキャンはTT01本体で行います。PWAは参照・再生・ダウンロード用です。");
        hint.setTextSize(14);
        hint.setAlpha(0.75f);
        hint.setPadding(0, dp(4), 0, dp(12));
        root.addView(hint);

        urlView = new TextView(this);
        urlView.setTextSize(19);
        urlView.setTextIsSelectable(false);
        urlView.setFocusable(false);
        urlView.setPadding(0, 0, 0, dp(8));
        root.addView(urlView);

        passwordView = new TextView(this);
        passwordView.setTextSize(16);
        passwordView.setTextIsSelectable(false);
        passwordView.setFocusable(false);
        passwordView.setPadding(0, 0, 0, dp(12));
        root.addView(passwordView);

        statusView = new TextView(this);
        statusView.setTextSize(14);
        statusView.setTypeface(Typeface.MONOSPACE);
        statusView.setLineSpacing(dp(2), 1f);
        statusView.setTextIsSelectable(false);
        statusView.setFocusable(false);
        root.addView(statusView);

        root.addView(sectionLabel("チューナー / サーバー"));
        LinearLayout row1 = row();
        row1.addView(button("USBを許可", new View.OnClickListener() {
            public void onClick(View v) {
                DvrService.startAction(MainActivity.this, DvrService.ACTION_REQUEST_USB);
                toast("USB権限を要求しました");
            }
        }));
        row1.addView(button("接続確認", new View.OnClickListener() {
            public void onClick(View v) {
                DvrService.startAction(MainActivity.this, DvrService.ACTION_ENSURE);
                toast("接続を確認します");
            }
        }));
        row1.addView(button("パスワード再発行", new View.OnClickListener() {
            public void onClick(View v) {
                confirmPasswordIssue();
            }
        }));
        row1.addView(button("パスワードを設定", new View.OnClickListener() {
            public void onClick(View v) {
                setPasswordDialog();
            }
        }));
        root.addView(row1);

        root.addView(sectionLabel("録画"));
        LinearLayout row2 = row();
        row2.addView(button("今すぐ録画", new View.OnClickListener() {
            public void onClick(View v) {
                recordNowDialog();
            }
        }));
        recordStopButton = button("録画停止", new View.OnClickListener() {
            public void onClick(View v) {
                DvrService.startAction(MainActivity.this, DvrService.ACTION_STOP_RECORDING);
                toast("録画停止を要求しました");
            }
        });
        row2.addView(recordStopButton);
        row2.addView(button("変換を再試行", new View.OnClickListener() {
            public void onClick(View v) {
                DvrService.startAction(MainActivity.this, DvrService.ACTION_RETRY_TRANSCODE);
                toast("変換待ち/失敗を再試行します");
            }
        }));
        root.addView(row2);

        root.addView(sectionLabel("チャンネル / 予約"));
        LinearLayout serviceRow = row();
        serviceSpinner = new Spinner(this);
        serviceSpinner.setMinimumWidth(dp(260));
        serviceRow.addView(serviceSpinner, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        serviceRow.addView(button("主サービスに設定", new View.OnClickListener() {
            public void onClick(View v) {
                if (selectedServiceId.isEmpty()) {
                    toast("サービスがありません。スキャンを実行してください");
                    return;
                }
                android.content.Intent intent = DvrService.intent(MainActivity.this,
                        DvrService.ACTION_SET_DEFAULT_SERVICE);
                intent.putExtra(DvrService.EXTRA_SERVICE_ID, selectedServiceId);
                DvrService.startServiceAction(MainActivity.this, intent);
                toast("主サービスを変更しました");
            }
        }));
        root.addView(serviceRow);

        LinearLayout row3 = row();
        row3.addView(button("チャンネルスキャン", new View.OnClickListener() {
            public void onClick(View v) {
                scanConfirm();
            }
        }));
        row3.addView(button("予約を追加", new View.OnClickListener() {
            public void onClick(View v) {
                addReservationDialog();
            }
        }));
        row3.addView(button("予約を削除", new View.OnClickListener() {
            public void onClick(View v) {
                deleteReservationDialog();
            }
        }));
        root.addView(row3);

        root.addView(sectionLabel("設定"));
        LinearLayout row4 = row();
        row4.addView(button("SMTP通知設定", new View.OnClickListener() {
            public void onClick(View v) {
                smtpDialog();
            }
        }));
        row4.addView(button("HTTPS/TLS設定", new View.OnClickListener() {
            public void onClick(View v) {
                tlsDialog();
            }
        }));
        root.addView(row4);
        LinearLayout row5 = row();
        row5.addView(button("外部アクセス設定", new View.OnClickListener() {
            public void onClick(View v) {
                externalAccessDialog();
            }
        }));
        row5.addView(button("ログをクリア", new View.OnClickListener() {
            public void onClick(View v) {
                DvrService service = DvrService.getInstance();
                if (service != null) service.clearLog();
                logView.setText("");
            }
        }));
        root.addView(row5);

        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setTypeface(Typeface.MONOSPACE);
        logView.setPadding(dp(10), dp(10), dp(10), dp(10));
        logView.setTextIsSelectable(false);
        logView.setFocusable(false);
        logView.setBackgroundColor(0xFF101722);
        logView.setTextColor(0xFFC7D2E3);
        root.addView(logView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(240)));
    }

    private void refresh() {
        DvrService service = DvrService.getInstance();
        if (service == null) {
            urlView.setText("サーバーサービスを起動中...");
            statusView.setText("Foreground Service を起動しています。");
            DvrService.startAction(this, DvrService.ACTION_ENSURE);
            return;
        }
        try {
            JSONObject status = service.statusJson();
            String url = status.optString("serverUrl", "");
            urlView.setText(url.isEmpty() ? "HTTPサーバー停止中" : "Web UI: " + url);
            JSONObject tuner = status.optJSONObject("tuner");
            JSONObject recording = status.optJSONObject("recording");
            JSONObject transcode = status.optJSONObject("transcode");
            JSONObject storage = status.optJSONObject("storage");
            JSONObject scan = status.optJSONObject("scan");
            JSONObject defaultService = status.optJSONObject("defaultService");

            StringBuilder sb = new StringBuilder();
            sb.append("HTTP      : ").append(url.isEmpty() ? "停止" : (status.optBoolean("tls") ? "HTTPS" : "HTTP") + " :" + status.optInt("port")).append('\n');
            sb.append("coaxd     : ").append(tuner != null && tuner.optBoolean("coaxd") ? "稼働" : "停止").append('\n');
            sb.append("USB       : ").append(tuner != null && tuner.optBoolean("usb") ? "接続済み" : "未接続").append('\n');
            sb.append("B-CAS     : ").append(tuner != null && tuner.optBoolean("cardPresent") ? "あり" : "未検出");
            if (tuner != null && !tuner.optString("cardName").isEmpty()) {
                sb.append(" (").append(tuner.optString("cardName")).append(')');
            }
            sb.append('\n');
            sb.append("録画      : ");
            if (recording != null && recording.optBoolean("active")) {
                sb.append(recording.optString("title")).append(" ").append(fmtDuration(recording.optLong("elapsedMs")))
                        .append(" / ").append(recording.optInt("chunks")).append(" chunks");
            } else {
                sb.append("待機中");
            }
            sb.append('\n');
            sb.append("変換      : ");
            if (transcode != null && transcode.optBoolean("active")) {
                sb.append(transcode.optString("title")).append(" ").append(transcode.optInt("progress")).append("% ")
                        .append(transcode.optString("message"));
            } else {
                sb.append(transcode == null ? "待機中" : transcode.optString("message", "待機中"));
            }
            sb.append('\n');
            if (storage != null) {
                sb.append("ストレージ: 空き ").append(Util.formatBytes(storage.optLong("freeBytes")))
                        .append(" / 全 ").append(Util.formatBytes(storage.optLong("totalBytes")))
                        .append(" (録画 ").append(Util.formatBytes(storage.optLong("recordingsBytes"))).append(")\n");
            }
            double temp = status.optDouble("temperatureC", -1);
            sb.append("温度      : ").append(temp > 0 ? String.format(java.util.Locale.US, "%.1f C", temp) : "取得不可").append('\n');
            sb.append("パスワード: ").append(status.optBoolean("passwordSet") ? "設定済み" : "未設定").append('\n');
            if (scan != null) {
                sb.append("スキャン  : ").append(scan.optString("message", "未実行")).append('\n');
            }
            if (defaultService != null) {
                sb.append("主サービス: ").append(defaultService.optString("name", defaultService.optString("id")))
                        .append(" (").append(defaultService.optString("id")).append(")\n");
            }
            sb.append("バージョン: ").append(status.optString("version", "0.1"));
            statusView.setText(sb.toString());

            boolean recordingActive = recording != null && recording.optBoolean("active");
            recordStopButton.setEnabled(recordingActive);

            String issued = DvrService.LAST_ISSUED_PASSWORD;
            if (!issued.isEmpty()) {
                passwordView.setText("初期パスワード: " + issued
                        + "\nこの画面に表示されます。PWAでログイン後、設定から変更してください。");
                passwordView.setTextColor(0xFFFFD166);
            } else if (!status.optBoolean("passwordSet")) {
                passwordView.setText("パスワードが未設定です。「パスワード再発行」で初期パスワードを発行してください。");
                passwordView.setTextColor(0xFFFF8A80);
            } else {
                passwordView.setText("パスワード設定済み（忘れた場合は再発行で全セッション失効）");
                passwordView.setTextColor(0xFF9AA7BA);
            }

            String tail = service.logTail(16);
            logView.setText(tail);
            if (tail.length() == 0) logView.setText("(ログなし)");

            refreshServices(status.optString("defaultServiceId", ""), defaultService);
        } catch (Throwable t) {
            statusView.setText("状態取得失敗: " + t);
        }
    }

    private void refreshServices(String ignored, JSONObject defaultService) {
        long version = DvrService.DATA_VERSION;
        if (version == lastDataVersion && !servicesSignature.isEmpty()) {
            return;
        }
        List<Models.Service> loaded = db.listServices();
        StringBuilder signature = new StringBuilder();
        for (Models.Service service : loaded) {
            signature.append(service.id).append(':').append(service.name).append(':').append(service.defaultFlag).append(';');
        }
        if (signature.toString().equals(servicesSignature) && version == lastDataVersion) {
            return;
        }
        servicesSignature = signature.toString();
        lastDataVersion = version;
        services = loaded;
        List<String> labels = new ArrayList<String>();
        int selectedIndex = 0;
        for (int i = 0; i < services.size(); i++) {
            Models.Service service = services.get(i);
            String name = service.name == null || service.name.isEmpty() ? service.id : service.name;
            labels.add((service.defaultFlag ? "★ " : "") + name + "  (" + service.id + ")");
            if (service.defaultFlag) {
                selectedIndex = i;
                selectedServiceId = service.id;
            }
        }
        if (labels.isEmpty()) {
            labels.add("サービス未設定: チャンネルスキャンを実行してください");
            selectedServiceId = "";
        } else if (selectedServiceId.isEmpty()) {
            selectedServiceId = services.get(0).id;
        }
        populatingSpinner = true;
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, labels);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        serviceSpinner.setAdapter(adapter);
        serviceSpinner.setSelection(selectedIndex);
        populatingSpinner = false;
        serviceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (populatingSpinner || position < 0 || position >= services.size()) return;
                selectedServiceId = services.get(position).id;
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void setPasswordDialog() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(22), dp(10), dp(22), 0);

        final EditText first = field(layout, "新しいパスワード（12文字以上）", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText second = field(layout, "確認のためもう一度入力", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        TextView note = new TextView(this);
        note.setTextSize(12);
        note.setAlpha(0.75f);
        note.setText("本体の管理メニューから設定します。現在のパスワードは不要です。"
                + " 設定すると全セッションが失効します。PWAは新しいパスワードで再ログインしてください。");
        layout.addView(note);

        new AlertDialog.Builder(this)
                .setTitle("パスワードを設定")
                .setView(layout)
                .setPositiveButton("設定", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String a = first.getText().toString();
                        String b = second.getText().toString();
                        if (a.length() < 12) {
                            toast("12文字以上にしてください");
                            return;
                        }
                        if (!a.equals(b)) {
                            toast("確認用パスワードが一致しません");
                            return;
                        }
                        android.content.Intent intent = DvrService.intent(MainActivity.this,
                                DvrService.ACTION_SET_PASSWORD);
                        intent.putExtra(DvrService.EXTRA_PASSWORD, a);
                        DvrService.startServiceAction(MainActivity.this, intent);
                        toast("パスワードを設定しました。PWAは再ログインしてください");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void confirmPasswordIssue() {
        new AlertDialog.Builder(this)
                .setTitle("パスワード再発行")
                .setMessage("新しい初期パスワードを発行します。既存の全セッションは失効します。")
                .setPositiveButton("発行", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        DvrService.startAction(MainActivity.this, DvrService.ACTION_ISSUE_PASSWORD);
                        toast("パスワードを発行しました。数秒後に表示されます");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void recordNowDialog() {
        final int[] minutes = {1, 5, 10, 30, 60};
        String[] labels = {"1分（テスト）", "5分", "10分", "30分", "60分"};
        new AlertDialog.Builder(this)
                .setTitle("今すぐ録画")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        android.content.Intent intent = DvrService.intent(MainActivity.this,
                                DvrService.ACTION_RECORD_NOW);
                        intent.putExtra(DvrService.EXTRA_MINUTES, minutes[which]);
                        DvrService.startServiceAction(MainActivity.this, intent);
                        toast(minutes[which] + "分録画を開始します");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void scanConfirm() {
        new AlertDialog.Builder(this)
                .setTitle("チャンネルスキャン")
                .setMessage("UHF 13〜52chをスキャンします。数分かかることがあります。録画中は実行できません。")
                .setPositiveButton("開始", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        DvrService.startAction(MainActivity.this, DvrService.ACTION_SCAN);
                        toast("スキャンを開始しました");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void addReservationDialog() {
        if (selectedServiceId.isEmpty()) {
            toast("先にチャンネルスキャンでサービスを取得してください");
            return;
        }
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(22), dp(10), dp(22), 0);

        final EditText startIn = field(layout, "開始まで（分後）", "10", InputType.TYPE_CLASS_NUMBER);
        final EditText duration = field(layout, "録画時間（分、最大" + settings.maxProgramMinutes() + "）", "30", InputType.TYPE_CLASS_NUMBER);
        final EditText title = field(layout, "タイトル（任意）", "", InputType.TYPE_CLASS_TEXT);

        new AlertDialog.Builder(this)
                .setTitle("予約を追加")
                .setView(layout)
                .setPositiveButton("追加", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        int startMin = Util.parseInt(startIn.getText().toString(), 10);
                        int durationMin = Util.parseInt(duration.getText().toString(), 30);
                        if (durationMin <= 0 || durationMin > settings.maxProgramMinutes()) {
                            toast("録画時間は1〜" + settings.maxProgramMinutes() + "分です");
                            return;
                        }
                        android.content.Intent intent = DvrService.intent(MainActivity.this,
                                DvrService.ACTION_ADD_RESERVATION);
                        intent.putExtra(DvrService.EXTRA_SERVICE_ID, selectedServiceId);
                        intent.putExtra(DvrService.EXTRA_START_AT, Util.now() + Math.max(0, startMin) * 60000L);
                        intent.putExtra(DvrService.EXTRA_DURATION_MIN, durationMin);
                        intent.putExtra(DvrService.EXTRA_TITLE, title.getText().toString());
                        DvrService.startServiceAction(MainActivity.this, intent);
                        toast("予約を追加しました");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void deleteReservationDialog() {
        final List<Models.Reservation> reservations = new ArrayList<Models.Reservation>();
        for (Models.Reservation r : db.listReservations()) {
            if ("scheduled".equals(r.status) || "recording".equals(r.status)) {
                reservations.add(r);
            }
        }
        if (reservations.isEmpty()) {
            toast("削除できる予約はありません");
            return;
        }
        String[] labels = new String[reservations.size()];
        for (int i = 0; i < reservations.size(); i++) {
            Models.Reservation r = reservations.get(i);
            labels[i] = Util.dateTime(r.startAtUtc) + "  " + r.title;
        }
        new AlertDialog.Builder(this)
                .setTitle("予約を削除")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        Models.Reservation r = reservations.get(which);
                        if ("recording".equals(r.status)) {
                            toast("録画中の予約は削除できません。録画停止してください");
                            return;
                        }
                        android.content.Intent intent = DvrService.intent(MainActivity.this,
                                DvrService.ACTION_DELETE_RESERVATION);
                        intent.putExtra(DvrService.EXTRA_RESERVATION_ID, r.id);
                        DvrService.startServiceAction(MainActivity.this, intent);
                        toast("予約を削除しました");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void smtpDialog() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(22), dp(10), dp(22), 0);

        final EditText host = field(layout, "SMTPホスト", settings.getString("smtp_host", ""), InputType.TYPE_CLASS_TEXT);
        final EditText port = field(layout, "ポート", String.valueOf(settings.smtpPort()), InputType.TYPE_CLASS_NUMBER);
        final EditText user = field(layout, "ユーザー", settings.smtpUser(), InputType.TYPE_CLASS_TEXT);
        final EditText pass = field(layout, "パスワード", settings.smtpPassword(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText from = field(layout, "From", settings.getString("smtp_from", ""), InputType.TYPE_CLASS_TEXT);
        final EditText to = field(layout, "To", settings.getString("smtp_to", ""), InputType.TYPE_CLASS_TEXT);
        final CheckBox startTls = new CheckBox(this);
        startTls.setText("STARTTLS (587)");
        startTls.setChecked(settings.smtpStartTls());
        layout.addView(startTls);
        final CheckBox ssl = new CheckBox(this);
        ssl.setText("暗号化SSL (465)");
        ssl.setChecked(settings.smtpSsl());
        layout.addView(ssl);

        new AlertDialog.Builder(this)
                .setTitle("SMTP通知設定")
                .setView(layout)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        settings.putSmtp(host.getText().toString().trim(),
                                Util.parseInt(port.getText().toString(), 587),
                                user.getText().toString().trim(),
                                pass.getText().toString(),
                                from.getText().toString().trim(),
                                to.getText().toString().trim(),
                                startTls.isChecked(), ssl.isChecked());
                        toast("SMTP設定を保存しました");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void externalAccessDialog() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(22), dp(10), dp(22), 0);

        final EditText publicUrl = field(layout, "外部公開URL（例: https://node.tailcbb149.ts.net:9443）",
                settings.publicUrl(), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        final CheckBox proxy = new CheckBox(this);
        proxy.setText("Cloudflare Tunnel等のHTTPSプロキシの背後（通常はOFF）");
        proxy.setChecked(settings.behindHttpsProxy());
        layout.addView(proxy);

        TextView note = new TextView(this);
        note.setTextSize(12);
        note.setAlpha(0.75f);
        note.setText("通常はTailscale VPN + TT01単体のローカルCA HTTPS"
                + "（https://node.tailcbb149.ts.net:9443）を使います。追加の公開URL・ドメインは不要です。"
                + " ここは、VPNアプリなしの公開URLが必要な場合にCloudflare Tunnel等を使うための設定です。"
                + " TT01を直接インターネットへ公開したり、ルーターのポートを開けたりしないでください。");
        layout.addView(note);

        new AlertDialog.Builder(this)
                .setTitle("外部アクセス設定")
                .setView(layout)
                .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        settings.setPublicUrl(publicUrl.getText().toString());
                        settings.setBehindHttpsProxy(proxy.isChecked());
                        toast("外部アクセス設定を保存しました");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private void tlsDialog() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        layout.setPadding(dp(22), dp(10), dp(22), 0);

        final CheckBox enabled = new CheckBox(this);
        enabled.setText("HTTPSを有効にする");
        enabled.setChecked(settings.tlsEnabled());
        layout.addView(enabled);
        final EditText port = field(layout, "HTTPSポート", String.valueOf(settings.tlsPort()), InputType.TYPE_CLASS_NUMBER);
        final EditText path = field(layout, "PKCS12パス（空なら files/tls/server.p12）",
                settings.tlsP12Path(), InputType.TYPE_CLASS_TEXT);
        final EditText password = field(layout, "PKCS12パスワード", settings.tlsPassword(),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        final EditText publicHost = field(layout, "公開ホスト名（任意。SANに合わせる）",
                settings.publicHost(), InputType.TYPE_CLASS_TEXT);
        TextView note = new TextView(this);
        note.setTextSize(12);
        note.setAlpha(0.75f);
        note.setText("PCで tools\\make-zd1-cert.ps1 を実行し、tools\\enable-zd1-https.ps1 で配布します。"
                + " 8443はChromecastが使用中なので9443など空きポートを使います。"
                + " iPhone/WindowsにはCA証明書を信頼させてください。"
                + " 配布用CA: https://node.tailcbb149.ts.net:9443/zd1-ca.cer");
        layout.addView(note);

        new AlertDialog.Builder(this)
                .setTitle("HTTPS/TLS設定")
                .setView(layout)
                .setPositiveButton("保存して再起動", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        settings.putBoolean("tls_enabled", enabled.isChecked());
                        settings.putInt("tls_port", Util.parseInt(port.getText().toString(), 9443));
                        settings.putString("tls_p12_path", path.getText().toString().trim());
                        settings.putString("tls_password", password.getText().toString());
                        settings.putString("public_host", publicHost.getText().toString().trim());
                        DvrService.startAction(MainActivity.this, DvrService.ACTION_REFRESH_SERVER);
                        toast("TLS設定を保存し、HTTPサーバーを再起動します");
                    }
                })
                .setNegativeButton("キャンセル", null)
                .show();
    }

    private EditText field(LinearLayout parent, String label, String value, int inputType) {
        TextView text = new TextView(this);
        text.setText(label);
        text.setTextSize(13);
        text.setPadding(0, dp(8), 0, dp(2));
        parent.addView(text);
        EditText edit = new EditText(this);
        edit.setText(value);
        edit.setInputType(inputType);
        edit.setSingleLine(true);
        parent.addView(edit, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return edit;
    }

    private TextView sectionLabel(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(16);
        view.setTypeface(Typeface.DEFAULT_BOLD);
        view.setPadding(0, dp(18), 0, dp(6));
        return view;
    }

    private LinearLayout row() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(4));
        return row;
    }

    private Button button(String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setTextSize(15);
        button.setFocusable(true);
        button.setOnClickListener(listener);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.setMargins(0, 0, dp(8), dp(4));
        button.setLayoutParams(params);
        return button;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private String fmtDuration(long ms) {
        long total = Math.max(0, ms / 1000);
        return String.format(java.util.Locale.US, "%d:%02d", total / 60, total % 60);
    }
}
