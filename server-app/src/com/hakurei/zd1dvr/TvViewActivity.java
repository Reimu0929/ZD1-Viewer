package com.hakurei.zd1dvr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;

/** Full-screen local television with a D-pad menu, separate from the DVR admin screen. */
public final class TvViewActivity extends Activity implements TextureView.SurfaceTextureListener {
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService tuner = Executors.newSingleThreadExecutor();
    private final List<Models.Service> channels = new ArrayList<>();
    private final List<Models.Service> services = new ArrayList<>();
    private int selected;
    private volatile int generation;
    private boolean foreground;
    private FrameLayout root;
    private TextureView surface;
    private Surface videoOutput;
    private TextView notice;
    private LinearLayout panel;
    private MediaPlayer player;
    private LiveStream stream;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.setFocusableInTouchMode(true);
        surface = new TextureView(this);
        surface.setAlpha(0f);
        surface.setSurfaceTextureListener(this);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        notice = text("", 19);
        notice.setBackgroundColor(0xdd152338);
        notice.setPadding(dp(22), dp(12), dp(22), dp(12));
        FrameLayout.LayoutParams banner = new FrameLayout.LayoutParams(-2, -2,
                Gravity.BOTTOM | Gravity.START);
        banner.setMargins(dp(28), dp(22), dp(28), dp(28));
        root.addView(notice, banner);
        setContentView(root);
        root.requestFocus();
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        DvrService.startServiceAction(this, new Intent(this, DvrService.class));
        waitForService(SystemClock.elapsedRealtime() + 8000);
    }

    private void waitForService(long deadline) {
        if (!foreground) return;
        DvrService dvr = DvrService.getInstance();
        if (dvr == null) {
            showNotice("録画サービスを起動中…");
            if (SystemClock.elapsedRealtime() < deadline) {
                main.postDelayed(() -> waitForService(deadline), 250);
            } else {
                showNotice("録画サービスに接続できません。戻って再度起動してください");
            }
            return;
        }
        loadChannels(dvr);
        if (channels.isEmpty()) {
            showNotice("視聴できるチャンネルがありません。決定 → DVR管理 でスキャンしてください");
        } else if (videoOutput != null && stream == null) {
            tune(selected);
        }
    }

    private void loadChannels(DvrService dvr) {
        services.clear();
        channels.clear();
        for (Models.Service entry : dvr.tvDatabase().listServices()) {
            if (entry.available && !entry.partial && entry.type == 1) {
                services.add(entry);
                boolean sameChannel = false;
                for (Models.Service primary : channels) {
                    if (entry.channelName.equals(primary.channelName)) sameChannel = true;
                }
                if (!sameChannel) channels.add(entry);
            }
        }
        String saved = getPreferences(MODE_PRIVATE).getString("last_service", "");
        Models.Service preferred = saved.isEmpty() ? dvr.tvDatabase().findDefaultService()
                : dvr.tvDatabase().findService(saved);
        selected = 0;
        if (preferred != null) {
            for (int i = 0; i < channels.size(); i++) {
                if (channels.get(i).channelName.equals(preferred.channelName)) selected = i;
            }
            if (!channels.isEmpty() && channels.get(selected).channelName.equals(preferred.channelName)
                    && preferred.available && !preferred.partial && preferred.type == 1) {
                channels.set(selected, preferred);
            }
        }
    }

    @Override
    protected void onStop() {
        foreground = false;
        stopPlayback();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        tuner.shutdown();
        super.onDestroy();
    }

    @Override
    public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        videoOutput = new Surface(texture);
        if (foreground && !channels.isEmpty()) tune(selected);
    }

    @Override
    public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) {
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        stopPlayback();
        videoOutput.release();
        videoOutput = null;
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
    }

    private void tune(int index) {
        if (!foreground || channels.isEmpty() || videoOutput == null) return;
        selected = (index + channels.size()) % channels.size();
        Models.Service entry = channels.get(selected);
        startTune(entry);
    }

    private void startTune(Models.Service entry) {
        stopPlayback();
        int expected = generation;
        showNotice(station(entry) + "  選局中…");
        tuner.execute(() -> {
            if (expected != generation) return;
            try {
                DvrService dvr = DvrService.getInstance();
                if (dvr == null) throw new IOException("録画サービスに接続できません");
                LiveStream newStream = dvr.startLive(entry);
                main.post(() -> {
                    if (!foreground || expected != generation) {
                        newStream.stop("選局を中止しました");
                        return;
                    }
                    stream = newStream;
                    readyToPlay(expected, entry, SystemClock.elapsedRealtime() + 22000);
                });
            } catch (IOException e) {
                main.post(() -> {
                    if (foreground && expected == generation) showNotice(e.getMessage());
                });
            }
        });
    }

    private void readyToPlay(int expected, Models.Service entry, long deadline) {
        if (expected != generation || stream == null) return;
        if (!stream.isRunning()) {
            showNotice(stream.endReason());
            return;
        }
        if (!stream.playlistReady()) {
            if (SystemClock.elapsedRealtime() < deadline) {
                main.postDelayed(() -> readyToPlay(expected, entry, deadline), 200);
            } else {
                stopPlayback();
                showNotice("放送を受信できませんでした。決定 → 再試行");
            }
            return;
        }
        MediaPlayer current = new MediaPlayer();
        player = current;
        current.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build());
        current.setSurface(videoOutput);
        current.setOnPreparedListener(mp -> {
            if (player == mp) mp.start();
        });
        current.setOnVideoSizeChangedListener((mp, width, height) -> {
            if (mp == player && width > 0 && height > 0) fitVideo(width, height);
        });
        current.setOnInfoListener((mp, what, extra) -> {
            if (mp == player && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                surface.setAlpha(1f);
                Log.i("ZD1TV", "映像表示: " + entry.id);
                getPreferences(MODE_PRIVATE).edit().putString("last_service", entry.id).apply();
                showNotice(station(entry) + "   ↑↓ 選局   決定 メニュー");
                main.postDelayed(() -> {
                    if (player == mp && stream != null && stream.isRunning()) {
                        notice.setVisibility(View.GONE);
                    }
                }, 4500);
            }
            return false;
        });
        current.setOnErrorListener((mp, what, extra) -> {
            if (mp == player) {
                String reason = stream != null && !stream.isRunning() ? stream.endReason()
                        : "ライブ再生に失敗しました（" + what + "/" + extra + "）";
                Log.w("ZD1TV", reason);
                stopPlayback();
                showNotice(reason + "　決定 → 再試行");
            }
            return true;
        });
        try {
            current.setDataSource(stream.url());
            current.prepareAsync();
            watchStream(expected);
        } catch (IOException | IllegalStateException e) {
            stopPlayback();
            showNotice("ライブ再生を開始できません: " + e.getMessage());
        }
    }

    private void watchStream(int expected) {
        if (expected != generation || stream == null) return;
        if (!stream.isRunning()) {
            String reason = stream.endReason();
            stopPlayback();
            showNotice(reason + "　決定 → 再試行");
        } else {
            main.postDelayed(() -> watchStream(expected), 750);
        }
    }

    private void fitVideo(int width, int height) {
        int maxWidth = root.getWidth();
        int maxHeight = root.getHeight();
        if (maxWidth == 0 || maxHeight == 0) return;
        // Terrestrial 1440x1080 is anamorphic 16:9 rather than square pixel.
        double ratio = width == 1440 && height == 1080 ? 16.0 / 9 : (double) width / height;
        int w = Math.min(maxWidth, (int) Math.round(maxHeight * ratio));
        int h = Math.min(maxHeight, (int) Math.round(w / ratio));
        surface.setLayoutParams(new FrameLayout.LayoutParams(w, h, Gravity.CENTER));
    }

    private void stopPlayback() {
        generation++;
        LiveStream previous = stream;
        stream = null;
        if (previous != null) previous.stop("視聴を終了しました");
        MediaPlayer previousPlayer = player;
        player = null;
        if (previousPlayer != null) previousPlayer.release();
        surface.setAlpha(0f);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        boolean watching = panel == null;
        boolean always = key == KeyEvent.KEYCODE_GUIDE || key == KeyEvent.KEYCODE_CHANNEL_UP
                || key == KeyEvent.KEYCODE_CHANNEL_DOWN || key == KeyEvent.KEYCODE_CAPTIONS
                || key == KeyEvent.KEYCODE_TV_DATA_SERVICE || key == KeyEvent.KEYCODE_PROG_RED;
        boolean duringVideo = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_DPAD_DOWN
                || key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_MENU;
        if (!always && !(watching && duringVideo)) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
            switch (key) {
                case KeyEvent.KEYCODE_GUIDE:
                    showGuide(selectedService());
                    break;
                case KeyEvent.KEYCODE_CHANNEL_UP:
                case KeyEvent.KEYCODE_DPAD_UP:
                    closePanel();
                    tune(selected + 1);
                    break;
                case KeyEvent.KEYCODE_CHANNEL_DOWN:
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    closePanel();
                    tune(selected - 1);
                    break;
                case KeyEvent.KEYCODE_CAPTIONS:
                    toast("放送字幕は未対応です");
                    break;
                case KeyEvent.KEYCODE_TV_DATA_SERVICE:
                    toast("dデータ放送は未対応です");
                    break;
                case KeyEvent.KEYCODE_PROG_RED:
                    showGuide(selectedService());
                    break;
                default:
                    showMenu();
                    break;
            }
        }
        return true;
    }

    @Override
    public void onBackPressed() {
        if (panel == null) super.onBackPressed();
        else closePanel();
    }

    private Models.Service selectedService() {
        return channels.isEmpty() ? null : channels.get(selected);
    }

    private void showMenu() {
        LinearLayout list = openPanel("TVview");
        Button first = action(list, "番組表・録画予約", () -> showGuide(selectedService()));
        action(list, "チャンネル一覧", this::showChannels);
        action(list, "再試行", () -> {
            closePanel();
            DvrService dvr = DvrService.getInstance();
            if (dvr != null) loadChannels(dvr);
            tune(selected);
        });
        action(list, "DVR管理（USB許可・スキャン）", () -> {
            closePanel();
            startActivity(new Intent(this, MainActivity.class));
        });
        action(list, "閉じる", this::closePanel);
        first.requestFocus();
    }

    private void showChannels() {
        LinearLayout list = openPanel("チャンネル一覧");
        Button first = null;
        for (Models.Service entry : services) {
            Button row = action(list, station(entry), () -> {
                for (int i = 0; i < channels.size(); i++) {
                    if (entry.channelName.equals(channels.get(i).channelName)) {
                        selected = i;
                        channels.set(i, entry);
                        break;
                    }
                }
                closePanel();
                startTune(entry);
            });
            if (first == null) first = row;
        }
        if (first == null) first = action(list, "戻る", this::showMenu);
        first.requestFocus();
    }

    private void showGuide(Models.Service entry) {
        if (entry == null) {
            toast("チャンネルが設定されていません");
            return;
        }
        DvrService dvr = DvrService.getInstance();
        if (dvr == null) return;
        LinearLayout list = openPanel("番組表  " + station(entry));
        Button first = action(list, "別の局の番組表", this::showGuideChannels);
        long now = Util.now();
        List<Models.Program> programs = dvr.tvDatabase().listPrograms(
                now, now + 48L * 3600 * 1000, entry.id);
        List<Models.Reservation> reservations = dvr.tvDatabase().listReservations();
        if (programs.isEmpty()) {
            list.addView(text("番組情報がありません。視聴を終了してから、DVR管理またはWebの番組表で更新してください。", 18));
        }
        Button firstProgram = null;
        for (Models.Program program : programs) {
            String label = (scheduled(reservations, program) == null ? "" : "【予約】 ")
                    + Util.dateTime(program.startAtUtc) + "  " + program.title;
            Button row = action(list, label, () -> showProgram(program));
            if (firstProgram == null) firstProgram = row;
        }
        (firstProgram != null ? firstProgram : first).requestFocus();
    }

    private void showGuideChannels() {
        LinearLayout list = openPanel("番組表の局を選択");
        Button first = null;
        for (Models.Service entry : services) {
            Button row = action(list, station(entry), () -> showGuide(entry));
            if (first == null) first = row;
        }
        if (first != null) first.requestFocus();
    }

    private void showProgram(Models.Program program) {
        AlertDialog.Builder dialog = new AlertDialog.Builder(this)
                .setTitle(program.title)
                .setMessage(Util.dateTime(program.startAtUtc) + "  " + program.durationSec / 60
                        + "分\n\n" + program.description)
                .setNegativeButton("戻る", null);
        DvrService dvr = DvrService.getInstance();
        Models.Reservation reservation = dvr == null ? null
                : scheduled(dvr.tvDatabase().listReservations(), program);
        if (reservation != null) {
            dialog.setPositiveButton("予約を取り消す", (ignored, button) ->
                    new AlertDialog.Builder(this).setTitle("録画予約を取り消しますか？")
                            .setMessage(program.title)
                            .setNegativeButton("戻る", null)
                            .setPositiveButton("取り消す", (confirm, which) -> {
                                String error = dvr.deleteReservation(reservation.id);
                                toast(error.isEmpty() ? "予約を取り消しました" : error);
                                refreshGuide(program.serviceId);
                            }).show());
        } else if (program.startAtUtc > Util.now()) {
            dialog.setPositiveButton("録画予約", (ignored, button) -> reserve(program));
        }
        dialog.show();
    }

    private void reserve(Models.Program program) {
        DvrService dvr = DvrService.getInstance();
        if (dvr == null) {
            toast("録画サービスに接続できません");
            return;
        }
        String result = dvr.createReservation(program.serviceId, program.startAtUtc,
                program.durationSec, program.title, null);
        if (result.isEmpty()) refreshGuide(program.serviceId);
        new AlertDialog.Builder(this).setTitle(result.isEmpty() ? "予約しました" : "予約できません")
                .setMessage(result.isEmpty() ? program.title + "\n" + Util.dateTime(program.startAtUtc)
                        : result)
                .setPositiveButton("閉じる", null).show();
    }

    private Models.Reservation scheduled(List<Models.Reservation> reservations, Models.Program program) {
        for (Models.Reservation reservation : reservations) {
            if ("scheduled".equals(reservation.status) && reservation.serviceId.equals(program.serviceId)
                    && reservation.startAtUtc == program.startAtUtc) return reservation;
        }
        return null;
    }

    private void refreshGuide(String serviceId) {
        for (Models.Service entry : services) {
            if (entry.id.equals(serviceId)) {
                showGuide(entry);
                return;
            }
        }
    }

    private LinearLayout openPanel(String title) {
        closePanel();
        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xf5111c2e);
        panel.setPadding(dp(20), dp(18), dp(20), dp(20));
        FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(
                Math.min(Math.max(root.getWidth() - dp(52), dp(200)), dp(680)), -1, Gravity.START);
        bounds.setMargins(dp(26), dp(20), dp(26), dp(20));
        root.addView(panel, bounds);
        TextView heading = text(title, 25);
        heading.setPadding(0, 0, 0, dp(12));
        panel.addView(heading);
        ScrollView scroll = new ScrollView(this);
        panel.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(list);
        return list;
    }

    private void closePanel() {
        if (panel == null) return;
        root.removeView(panel);
        panel = null;
        root.requestFocus();
    }

    private Button action(LinearLayout list, String label, Runnable onClick) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        button.setPadding(dp(14), dp(6), dp(14), dp(6));
        button.setTextColor(Color.WHITE);
        button.setBackgroundResource(getResources().getIdentifier("tv_focus", "drawable", getPackageName()));
        button.setFocusable(true);
        button.setOnClickListener(view -> onClick.run());
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.bottomMargin = dp(5);
        list.addView(button, layout);
        return button;
    }

    private TextView text(String value, int size) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextColor(Color.WHITE);
        view.setTextSize(size);
        return view;
    }

    private void showNotice(String message) {
        notice.setText(message);
        notice.setVisibility(View.VISIBLE);
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private String station(Models.Service service) {
        String channel = service.channelName.startsWith("CH") ? service.channelName : "CH" + service.channelName;
        return channel + "  " + service.name;
    }

    private int dp(int size) {
        return Math.round(size * getResources().getDisplayMetrics().density);
    }
}
