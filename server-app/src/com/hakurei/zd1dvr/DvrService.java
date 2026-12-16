package com.hakurei.zd1dvr;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.media.MediaMetadataRetriever;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.security.KeyStore;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;

public final class DvrService extends Service implements ApiServer.Host,
        RecordingTask.Listener, TranscodeWorker.Listener {
    static final String ACTION_ENSURE = "com.hakurei.zd1dvr.ENSURE";
    static final String ACTION_REQUEST_USB = "com.hakurei.zd1dvr.REQUEST_USB";
    static final String ACTION_USB_PERMISSION = "com.hakurei.zd1dvr.USB_PERMISSION";
    static final String ACTION_USB_ATTACHED = "com.hakurei.zd1dvr.USB_ATTACHED";
    static final String ACTION_USB_DETACHED = "com.hakurei.zd1dvr.USB_DETACHED";
    static final String ACTION_SCAN = "com.hakurei.zd1dvr.SCAN";
    static final String ACTION_RECORD_NOW = "com.hakurei.zd1dvr.RECORD_NOW";
    static final String ACTION_STOP_RECORDING = "com.hakurei.zd1dvr.STOP_RECORDING";
    static final String ACTION_ISSUE_PASSWORD = "com.hakurei.zd1dvr.ISSUE_PASSWORD";
    static final String ACTION_SET_PASSWORD = "com.hakurei.zd1dvr.SET_PASSWORD";
    static final String ACTION_RETRY_TRANSCODE = "com.hakurei.zd1dvr.RETRY_TRANSCODE";
    static final String ACTION_SET_DEFAULT_SERVICE = "com.hakurei.zd1dvr.SET_DEFAULT_SERVICE";
    static final String ACTION_ADD_RESERVATION = "com.hakurei.zd1dvr.ADD_RESERVATION";
    static final String ACTION_DELETE_RESERVATION = "com.hakurei.zd1dvr.DELETE_RESERVATION";
    static final String ACTION_REFRESH_SERVER = "com.hakurei.zd1dvr.REFRESH_SERVER";

    static final String EXTRA_MINUTES = "minutes";
    static final String EXTRA_PASSWORD = "password";
    static final String EXTRA_SERVICE_ID = "serviceId";
    static final String EXTRA_START_AT = "startAt";
    static final String EXTRA_DURATION_MIN = "durationMin";
    static final String EXTRA_TITLE = "title";
    static final String EXTRA_RESERVATION_ID = "reservationId";

    static final String CHANNEL_ID = "zd1dvr";
    private static final int NOTIFICATION_ID = 1001;
    private static final long START_RETRY_MS = 60000L;
    private static final long EPG_REFRESH_MS = 60L * 60L * 1000L;
    private static final long EPG_RETRY_MS = 10L * 60L * 1000L;

    static volatile String LAST_ISSUED_PASSWORD = "";
    static volatile long DATA_VERSION = 0;
    private static volatile DvrService instance;

    private EventLog log;
    private DvrDatabase db;
    private Settings settings;
    private AuthService auth;
    private StorageManager storage;
    private LogoStore logos;
    private CoaxController coax;
    private TranscodeWorker transcode;
    private ChannelScanner scanner;
    private EpgCollector epg;
    private MailNotifier mail;
    private ApiServer api;
    private HttpServer httpServer;
    private UsbManager usbManager;

    private ScheduledExecutorService scheduler;
    private ExecutorService background;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private final Object recordingLock = new Object();
    private volatile LiveStream liveStream;

    private volatile RecordingTask activeTask;
    private volatile String activeReservationId = "";
    private volatile String externalTranscodeId = "";
    private volatile String externalTranscodeTitle = "";
    private volatile String externalTranscodePhase = "";
    private volatile String externalTranscodeMessage = "";
    private volatile String externalTranscodeEncoder = "";
    private volatile int externalTranscodeProgress;
    private volatile long externalTranscodeStartedAt;
    private volatile long externalTranscodeUpdatedAt;
    private static final long EXTERNAL_TRANSCODE_STALE_MS = 10L * 60L * 1000L;
    private static final long PC_MODE_STALE_MS = 3L * 60L * 1000L;
    private volatile boolean pcModeActive;
    private volatile long pcModeUpdatedAt;
    private volatile String pcModeClient = "";
    private volatile boolean tlsActive;
    private volatile int listenPort;
    private volatile String serverUrl = "";
    private volatile long startedAt;
    private volatile double temperatureC = -1;
    private volatile boolean scanRunning;
    private volatile String scanMessage = "未実行";
    private volatile long lastStartAttempt;
    private volatile long lastCoaxAttempt;
    private volatile long lastCardRefresh;
    private volatile long lastLiveSave;
    private volatile long lastEpgAttempt;
    private volatile boolean serverStarted;
    private BroadcastReceiver usbPermissionReceiver;

    static DvrService getInstance() {
        return instance;
    }

    static Intent intent(Context context, String action) {
        return new Intent(context, DvrService.class).setAction(action);
    }

    static void startAction(Context context, String action) {
        startServiceAction(context, intent(context, action));
    }

    static void startServiceAction(Context context, Intent intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent);
        } else {
            context.startService(intent);
        }
    }

    public String logTail(int lines) {
        return log == null ? "" : log.tailText(lines);
    }

    public void clearLog() {
        if (log != null) log.clear();
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        startedAt = Util.now();
        log = new EventLog(new File(getFilesDir(), "logs"));
        db = new DvrDatabase(this);
        settings = new Settings(this);
        auth = new AuthService(db, log);
        storage = new StorageManager(this, db, settings, log);
        logos = new LogoStore(storage, log);
        coax = new CoaxController(this, settings, log);
        mail = new MailNotifier(settings, log);
        transcode = new TranscodeWorker(db, storage, log, this);
        scanner = new ChannelScanner(db, settings, log);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        epg = new EpgCollector(db, coax, log, usbManager, settings,
                new EpgCollector.BusyCheck() {
                    @Override
                    public boolean isRecording() {
                        RecordingTask task = activeTask;
                        return task != null && task.isRunning();
                    }
                }, logos);
        api = new ApiServer(this, db, settings, storage, auth, log, this, logos);
        httpServer = new HttpServer(api, log);

        background = Executors.newFixedThreadPool(3, namedThreads("zd1-bg"));
        scheduler = Executors.newScheduledThreadPool(4, namedThreads("zd1-sched"));

        createNotificationChannel();
        startForeground(NOTIFICATION_ID, buildNotification("起動中"));
        acquireLocks();
        registerUsbPermissionReceiver();

        recoverInterruptedRecordings();
        cleanupOrphanReservations();
        storage.cleanOrphanStaging(db.listRecordings(true));
        storage.enforceRetention();

        scheduler.execute(new Runnable() {
            @Override
            public void run() {
                startHttpServer();
            }
        });
        transcode.start();
        transcode.resumePending();

        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                tick();
            }
        }, 2, 5, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    storage.enforceRetention();
                } catch (Throwable t) {
                    log.warn("保持ポリシー適用失敗: " + t);
                }
            }
        }, 1, 60, TimeUnit.MINUTES);
        scheduler.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    auth.cleanup();
                } catch (Throwable ignored) {
                }
            }
        }, 10, 60, TimeUnit.MINUTES);

        log.info("ZD1 DVR service started");
        background.execute(new Runnable() {
            @Override
            public void run() {
                ensureCoaxQuietly();
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null) {
            String action = intent.getAction();
            if (ACTION_REQUEST_USB.equals(action)) {
                requestUsbPermission();
            } else if (ACTION_USB_ATTACHED.equals(action)) {
                background.execute(new Runnable() {
                    @Override
                    public void run() {
                        requestUsbPermission();
                    }
                });
            } else if (ACTION_USB_DETACHED.equals(action)) {
                LiveStream live = liveStream;
                if (live != null) live.stop("USBチューナーが切断されました");
                coax.detachUsb();
                RecordingTask task = activeTask;
                if (task != null) task.stop("usb_detached");
                DATA_VERSION++;
            } else if (ACTION_ENSURE.equals(action)) {
                background.execute(new Runnable() {
                    @Override
                    public void run() {
                        ensureCoaxQuietly();
                    }
                });
            } else if (ACTION_SCAN.equals(action)) {
                runScan();
            } else if (ACTION_RECORD_NOW.equals(action)) {
                final int minutes = Math.max(1, Math.min(intent.getIntExtra(EXTRA_MINUTES, 10),
                        settings.maxProgramMinutes()));
                background.execute(new Runnable() {
                    @Override
                    public void run() {
                        String error = startRecording(null, "今すぐ録画", minutes * 60, "");
                        if (!error.isEmpty()) log.warn("今すぐ録画を開始できません: " + error);
                    }
                });
            } else if (ACTION_STOP_RECORDING.equals(action)) {
                stopRecording("manual");
            } else if (ACTION_ISSUE_PASSWORD.equals(action)) {
                background.execute(new Runnable() {
                    @Override
                    public void run() {
                        String password = auth.issuePassword("管理メニュー");
                        LAST_ISSUED_PASSWORD = password;
                        DATA_VERSION++;
                        updateNotification("パスワードを再発行しました");
                    }
                });
            } else if (ACTION_SET_PASSWORD.equals(action)) {
                final String password = intent.getStringExtra(EXTRA_PASSWORD);
                background.execute(new Runnable() {
                    @Override
                    public void run() {
                        boolean ok = auth.setPassword(password, "管理メニュー");
                        LAST_ISSUED_PASSWORD = "";
                        DATA_VERSION++;
                        if (ok) {
                            updateNotification("パスワードを設定しました");
                            log.info("パスワードを管理メニューから設定しました");
                        } else {
                            log.warn("パスワード設定を拒否: 12文字未満");
                        }
                    }
                });
            } else if (ACTION_RETRY_TRANSCODE.equals(action)) {
                transcode.retryFailed();
                transcode.resumePending();
                DATA_VERSION++;
            } else if (ACTION_SET_DEFAULT_SERVICE.equals(action)) {
                String id = intent.getStringExtra(EXTRA_SERVICE_ID);
                if (id != null && !id.isEmpty()) {
                    db.setDefaultService(id);
                    settings.setDefaultServiceId(id);
                    DATA_VERSION++;
                    log.info("主サービスを変更: " + id);
                }
            } else if (ACTION_ADD_RESERVATION.equals(action)) {
                addReservation(intent);
            } else if (ACTION_DELETE_RESERVATION.equals(action)) {
                String id = intent.getStringExtra(EXTRA_RESERVATION_ID);
                if (id != null) {
                    db.deleteReservation(id);
                    DATA_VERSION++;
                }
            } else if (ACTION_REFRESH_SERVER.equals(action)) {
                restartHttpServer();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        log.info("ZD1 DVR service stopping");
        LiveStream live = liveStream;
        if (live != null) live.stop("録画サービスを終了しました");
        if (scheduler != null) scheduler.shutdownNow();
        if (background != null) background.shutdownNow();
        RecordingTask task = activeTask;
        if (task != null) task.stop("service_stop");
        if (transcode != null) transcode.stop();
        if (mail != null) mail.shutdown();
        if (httpServer != null) httpServer.stop();
        if (coax != null) coax.shutdown();
        if (usbPermissionReceiver != null) {
            try {
                unregisterReceiver(usbPermissionReceiver);
            } catch (Exception ignored) {
            }
        }
        releaseLocks();
        if (db != null) db.close();
        instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---- status / API ----

    @Override
    public JSONObject statusJson() throws Exception {
        JSONObject root = new JSONObject();
        root.put("ok", true);
        root.put("name", "ZD1 DVR");
        root.put("version", "0.1");
        root.put("uptimeMs", Math.max(0, Util.now() - startedAt));
        root.put("time", Util.now());
        if (!settings.publicUrl().isEmpty()) {
            serverUrl = settings.publicUrl();
        } else if (listenPort > 0) {
            String bind = settings.bindAddress();
            String host = (bind == null || bind.isEmpty() || "0.0.0.0".equals(bind))
                    ? Util.getLocalIpv4() : bind;
            if (!settings.publicHost().isEmpty()) {
                host = settings.publicHost();
            }
            serverUrl = (tlsActive ? "https://" : "http://") + host + ":" + listenPort;
        }
        root.put("serverUrl", serverUrl);
        root.put("publicUrl", settings.publicUrl());
        root.put("tls", tlsActive);
        root.put("behindHttpsProxy", settings.behindHttpsProxy());
        root.put("secureContext", tlsActive);
        root.put("port", listenPort);
        root.put("passwordSet", auth.passwordSet());

        JSONObject tuner = new JSONObject();
        tuner.put("coaxd", coax.isCoaxdAlive());
        tuner.put("pcsc", coax.isPcscAlive());
        tuner.put("usb", coax.isUsbAttached());
        tuner.put("cardPresent", coax.isCardPresent());
        tuner.put("cardName", coax.cardDescription());
        tuner.put("error", coax.lastError());
        try {
            String tuners = coax.tunerJson();
            if (tuners != null && tuners.trim().startsWith("{")) {
                JSONObject parsed = new JSONObject(tuners);
                JSONArray array = parsed.optJSONArray("tuners");
                if (array != null) tuner.put("tuners", array);
            }
        } catch (Exception ignored) {
        }
        root.put("tuner", tuner);

        RecordingTask task = activeTask;
        JSONObject recording = new JSONObject();
        if (task != null && task.isRunning()) {
            Models.Recording r = task.recording();
            recording.put("active", true);
            recording.put("id", r.id);
            recording.put("title", r.title);
            recording.put("serviceId", r.serviceId);
            recording.put("elapsedMs", task.elapsedMs());
            recording.put("inputBytes", task.inputBytes());
            recording.put("sanitizedBytes", task.sanitizedBytes());
            recording.put("chunks", task.closedChunks());
            recording.put("currentChunkBytes", task.currentChunkBytes());
        } else {
            recording.put("active", false);
        }
        root.put("recording", recording);

        JSONObject t = new JSONObject();
        t.put("active", transcode.isActive());
        t.put("id", transcode.currentId());
        t.put("title", transcode.currentTitle());
        t.put("progress", transcode.progress());
        t.put("message", transcode.message());
        t.put("elapsedMs", transcode.elapsedMs());
        t.put("inputBytes", transcode.inputBytes());
        t.put("outputBytes", transcode.outputBytes());
        t.put("chunks", transcode.totalChunks());
        t.put("doneChunks", transcode.doneChunks());
        t.put("frames", transcode.encodedFrames());
        t.put("encodedMs", transcode.encodedDurationMs());
        t.put("speed", transcode.speed());
        t.put("etaMs", transcode.etaMs());
        root.put("transcode", t);

        JSONObject storageJson = new JSONObject();
        StorageManager.Usage usage = storage.usage();
        storageJson.put("totalBytes", usage.totalBytes);
        storageJson.put("freeBytes", usage.freeBytes);
        storageJson.put("recordingsBytes", usage.recordingsBytes);
        storageJson.put("mp4Bytes", usage.mp4Bytes);
        storageJson.put("thumbnailBytes", usage.thumbnailBytes);
        storageJson.put("tsBytes", usage.tsBytes);
        storageJson.put("otherBytes", Math.max(0, usage.totalBytes - usage.freeBytes
                - usage.mp4Bytes - usage.thumbnailBytes - usage.tsBytes));
        storageJson.put("recordingsCount", db.countRecordings());
        root.put("storage", storageJson);

        JSONObject externalJson = new JSONObject();
        String externalId = externalTranscodeId;
        long externalUpdated = externalTranscodeUpdatedAt;
        boolean externalActive = !externalId.isEmpty()
                && Util.now() - externalUpdated < EXTERNAL_TRANSCODE_STALE_MS;
        externalJson.put("active", externalActive);
        externalJson.put("id", externalId);
        externalJson.put("title", externalTranscodeTitle);
        externalJson.put("phase", externalTranscodePhase);
        externalJson.put("progress", externalTranscodeProgress);
        externalJson.put("message", externalTranscodeMessage);
        externalJson.put("encoder", externalTranscodeEncoder);
        externalJson.put("startedAt", externalTranscodeStartedAt);
        externalJson.put("updatedAt", externalUpdated);
        externalJson.put("stale", !externalId.isEmpty() && !externalActive);
        root.put("externalTranscode", externalJson);

        JSONObject pcMode = new JSONObject();
        pcMode.put("active", pcModeActive);
        pcMode.put("client", pcModeClient);
        pcMode.put("updatedAt", pcModeUpdatedAt);
        root.put("pcMode", pcMode);

        root.put("temperatureC", temperatureC);
        Models.Service defaultService = db.findDefaultService();
        if (defaultService != null) {
            JSONObject service = new JSONObject();
            service.put("id", defaultService.id);
            service.put("name", defaultService.name);
            service.put("provider", defaultService.provider);
            service.put("serviceId", defaultService.serviceId);
            service.put("channelName", defaultService.channelName);
            root.put("defaultService", service);
        } else {
            root.put("defaultService", JSONObject.NULL);
        }
        JSONObject scan = new JSONObject();
        scan.put("running", scanRunning);
        scan.put("message", scanMessage);
        root.put("scan", scan);
        if (epg != null) {
            root.put("epg", epg.statusJson());
        }
        root.put("activeReservationId", activeReservationId);
        return root;
    }

    @Override
    public boolean isTls() {
        return tlsActive;
    }

    // ---- HTTP server ----

    private synchronized void startHttpServer() {
        if (httpServer != null && httpServer.isRunning()) {
            // A retry or a duplicate request arrived after the server came
            // up. Keep serving instead of binding the port a second time.
            serverStarted = true;
            return;
        }
        serverStarted = false;
        int port = settings.httpPort();
        SSLContext ssl = null;
        boolean tls = settings.tlsEnabled();
        if (tls) {
            try {
                ssl = createSslContext();
                port = settings.tlsPort();
            } catch (Exception e) {
                log.error("TLS設定を読み込めません。HTTPで起動します: " + e.getMessage());
                tls = false;
                port = settings.httpPort();
            }
        }
        try {
            int actual = httpServer.start(port, settings.bindAddress(), ssl);
            listenPort = actual;
            tlsActive = tls;
            if (!settings.publicUrl().isEmpty()) {
                serverUrl = settings.publicUrl();
            } else {
                String bind = settings.bindAddress();
                String host = (bind == null || bind.isEmpty() || "0.0.0.0".equals(bind))
                        ? Util.getLocalIpv4() : bind;
                if (!settings.publicHost().isEmpty()) {
                    host = settings.publicHost();
                }
                serverUrl = (tls ? "https://" : "http://") + host + ":" + actual;
            }
            serverStarted = true;
            log.info("HTTPサーバー起動: " + serverUrl);
            updateNotification("待機中");
        } catch (Exception e) {
            serverUrl = "";
            listenPort = 0;
            tlsActive = false;
            log.error("HTTPサーバー起動失敗: " + e.getMessage());
            updateNotification("HTTP起動失敗");
        }
    }

    private SSLContext createSslContext() throws Exception {
        String path = settings.tlsP12Path();
        File p12;
        if (path == null || path.isEmpty()) {
            p12 = new File(storage.tlsDir(), "server.p12");
        } else {
            p12 = new File(path);
            if (!p12.isAbsolute()) {
                p12 = new File(getFilesDir(), path);
            }
        }
        if (!p12.isFile()) {
            throw new Exception("PKCS12が見つかりません: " + p12.getAbsolutePath());
        }
        String password = settings.tlsPassword();
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        FileInputStream in = new FileInputStream(p12);
        try {
            keyStore.load(in, password == null ? new char[0] : password.toCharArray());
        } finally {
            in.close();
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keyStore, password == null ? new char[0] : password.toCharArray());
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);
        return context;
    }

    private void restartHttpServer() {
        if (httpServer != null) {
            httpServer.stop();
        }
        httpServer = new HttpServer(api, log);
        serverStarted = false;
        if (scheduler != null && !scheduler.isShutdown()) {
            scheduler.execute(new Runnable() {
                @Override
                public void run() {
                    startHttpServer();
                }
            });
        }
    }

    // ---- coax / USB ----

    private void ensureCoaxQuietly() {
        if (coax.isCoaxdAlive() && coax.isUsbAttached()) {
            coax.refreshCardStatus();
            coax.refreshTuners();
            return;
        }
        long now = Util.now();
        if (now - lastCoaxAttempt < START_RETRY_MS) return;
        lastCoaxAttempt = now;
        try {
            UsbDevice device = coax.findTarget(usbManager);
            if (device == null) {
                log.warn("CECH-ZD1Jが見つかりません（USB接続を確認）");
                updateNotification("チューナー未接続");
                return;
            }
            if (!usbManager.hasPermission(device)) {
                log.warn("USB権限がありません。管理メニューで許可してください。");
                updateNotification("USB権限が必要です");
                return;
            }
            coax.ensureReady(usbManager);
            coax.refreshCardStatus();
            coax.refreshTuners();
            DATA_VERSION++;
            updateNotification("待機中");
        } catch (Exception e) {
            log.warn("coax初期化失敗: " + e.getMessage());
            updateNotification("チューナー初期化失敗");
        }
    }

    private void requestUsbPermission() {
        UsbDevice device = coax.findTarget(usbManager);
        if (device == null) {
            log.warn("USB権限要求: CECH-ZD1Jが見つかりません");
            return;
        }
        if (usbManager.hasPermission(device)) {
            background.execute(new Runnable() {
                @Override
                public void run() {
                    ensureCoaxQuietly();
                }
            });
            return;
        }
        Intent intent = new Intent(ACTION_USB_PERMISSION).setPackage(getPackageName());
        PendingIntent pending = PendingIntent.getBroadcast(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        usbManager.requestPermission(device, pending);
        log.info("USB権限ダイアログを表示しました");
    }

    private void registerUsbPermissionReceiver() {
        usbPermissionReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!ACTION_USB_PERMISSION.equals(intent.getAction())) return;
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                log.info("USB権限結果: " + granted);
                if (granted) {
                    background.execute(new Runnable() {
                        @Override
                        public void run() {
                            ensureCoaxQuietly();
                        }
                    });
                }
            }
        };
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(usbPermissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(usbPermissionReceiver, filter);
        }
    }

    // ---- recording ----

    LiveStream startLive(Models.Service service) throws java.io.IOException {
        synchronized (recordingLock) {
            if (activeTask != null) throw new java.io.IOException("録画中はライブ視聴できません");
            if (scanRunning) throw new java.io.IOException("チャンネルスキャン中です");
            long frequency = frequencyFor(service);
            if (frequency <= 0) throw new java.io.IOException("周波数が不明です。再スキャンしてください");
            if (!releaseLive("チャンネルを切り替えました")) {
                throw new java.io.IOException("前の視聴の終了を待ってからやり直してください");
            }
            if (epg != null) {
                epg.stop();
                if (epg.isRunning()) throw new java.io.IOException("番組表更新の終了を待ってください");
            }
            liveStream = new LiveStream(coax, usbManager, log,
                    getApplicationInfo().nativeLibraryDir, frequency, service.serviceId);
            return liveStream;
        }
    }

    private boolean releaseLive(String reason) {
        LiveStream live = liveStream;
        if (live == null) return true;
        live.stop(reason);
        if (!live.awaitRelease()) return false;
        liveStream = null;
        return true;
    }

    private boolean hasLive() {
        LiveStream live = liveStream;
        return live != null && live.ownsTuner();
    }

    DvrDatabase tvDatabase() {
        return db;
    }

    String startRecording(Models.Service requestedService, String title, int durationSec, String reservationId) {
        return startRecording(requestedService, title, durationSec, reservationId, 5);
    }

    String startRecording(Models.Service requestedService, String title, int durationSec,
                          String reservationId, int tailSec) {
        synchronized (recordingLock) {
            if (activeTask != null) {
                return "録画中です";
            }
            Models.Service service = requestedService;
            if (service == null) {
                service = db.findDefaultService();
            }
            if (service == null) {
                return "サービスが未設定です。チャンネルスキャンと主サービス選択を行ってください。";
            }
            int maxSeconds = settings.maxProgramMinutes() * 60;
            if (durationSec <= 0 || durationSec > maxSeconds) {
                durationSec = Math.min(Math.max(1, durationSec), maxSeconds);
            }
            long frequency = frequencyFor(service);
            if (frequency <= 0) {
                return "周波数が不明です。再スキャンしてください。";
            }
            if (!storage.canStartRecording()) {
                return "空き容量が不足しています";
            }
            if (scanRunning) return "チャンネルスキャン中です";
            if (!releaseLive("録画を優先するため視聴を終了しました")) {
                return "ライブ視聴のチューナー解放に失敗しました";
            }
            if (epg != null) {
                epg.stop();
                if (epg.isRunning()) return "番組表更新のチューナー解放に失敗しました";
            }
            String id = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date())
                    + "_" + service.serviceId + "_" + Util.randomToken(3);
            Models.Recording recording = new Models.Recording();
            recording.id = id;
            recording.reservationId = reservationId == null ? "" : reservationId;
            recording.serviceId = service.id;
            recording.title = (title == null || title.trim().isEmpty())
                    ? (service.name == null || service.name.isEmpty() ? service.id : service.name)
                    + " " + Util.dateTime(Util.now())
                    : title;
            recording.startAtUtc = Util.now();
            recording.endAtUtc = recording.startAtUtc + durationSec * 1000L;
            recording.frequencyHz = frequency;
            recording.createdAt = Util.now();
            recording.status = Models.RECORDING_RECORDING;
            recording.moveState = Models.MOVE_AVAILABLE;
            recording.copyControl = Models.COPY_ONCE;
            db.saveRecording(recording);
            activeReservationId = reservationId == null ? "" : reservationId;
            if (reservationId != null && !reservationId.isEmpty()) {
                db.updateReservationStatus(reservationId, "recording", "");
            }
            RecordingTask task = new RecordingTask(db, storage, coax, log, usbManager,
                    getApplicationInfo().nativeLibraryDir, recording, service, durationSec,
                    Math.max(0, tailSec) * 1000L, this, logos);
            activeTask = task;
            DATA_VERSION++;
            updateNotification("録画開始");
            task.start();
            log.info("録画タスク開始: " + recording.title);
            return "";
        }
    }

    private void stopRecording(String reason) {
        RecordingTask task = activeTask;
        if (task != null) {
            task.stop(reason);
            log.info("録画停止要求: " + reason);
        }
    }

    @Override
    public void onRecordingFinished(RecordingTask task, Models.Recording recording, boolean success, String message) {
        synchronized (recordingLock) {
            if (activeTask == task) {
                activeTask = null;
            }
        }
        if (recording.reservationId != null && !recording.reservationId.isEmpty()) {
            db.updateReservationStatus(recording.reservationId,
                    success ? "completed" : "failed", success ? "" : message);
            activeReservationId = "";
        }
        if (recording.sizeBytes > 0 && (Models.RECORDING_PENDING.equals(recording.status)
                || Models.RECORDING_PARTIAL.equals(recording.status))) {
            transcode.enqueue(recording.id);
        }
        if (settings.smtpEnabled()) {
            String subject = success ? "ZD1 録画完了: " + recording.title : "ZD1 録画失敗: " + recording.title;
            String body = "状態: " + recording.status + "\n"
                    + "サイズ: " + Util.formatBytes(recording.sizeBytes) + "\n"
                    + "時間: " + Util.dateTime(recording.startAtUtc) + "\n"
                    + (message == null ? "" : message);
            mail.sendAsync(subject, body);
        }
        DATA_VERSION++;
        updateNotification(success ? "変換待ち" : "録画失敗");
    }

    @Override
    public void onTranscodeFinished(Models.Recording recording, boolean success, String message) {
        if (settings.smtpEnabled()) {
            String subject = success ? "ZD1 変換完了: " + recording.title : "ZD1 変換失敗: " + recording.title;
            String body = success
                    ? "MP4: " + Util.formatBytes(recording.sizeBytes) + "\n"
                    + "長さ: " + (recording.durationMs / 1000) + "秒\n"
                    : "エラー: " + message + "\nTSチャンクは保持しています。\n";
            mail.sendAsync(subject, body);
        }
        DATA_VERSION++;
        updateNotification(success ? "待機中" : "変換失敗");
    }

    // ---- reservations ----

    private void addReservation(Intent intent) {
        String serviceId = intent.getStringExtra(EXTRA_SERVICE_ID);
        long startAt = intent.getLongExtra(EXTRA_START_AT, 0);
        int minutes = intent.getIntExtra(EXTRA_DURATION_MIN, 0);
        String title = intent.getStringExtra(EXTRA_TITLE);
        String error = createReservation(serviceId, startAt, minutes * 60, title, null);
        if (!error.isEmpty()) {
            log.warn("予約作成失敗: " + error);
        }
    }

    @Override
    public String createReservation(JSONObject body, Models.Reservation out) {
        if (body == null) return "リクエストが不正です";
        return createReservation(body.optString("serviceId", ""),
                body.optLong("startAt", 0), body.optInt("durationSec", 0),
                body.optString("title", ""), out);
    }

    synchronized String createReservation(String serviceId, long startAt, int durationSec,
                                     String title, Models.Reservation out) {
        Models.Service service = serviceId == null || serviceId.isEmpty()
                ? db.findDefaultService() : db.findService(serviceId);
        if (service == null) return "サービスが見つかりません。スキャンと主サービス選択を行ってください";
        int maxSeconds = settings.maxProgramMinutes() * 60;
        // Long programmes are split into short parts. A single continuous MP4
        // can stall the TT01 MediaMuxer around 650 MB, and the internal storage
        // cannot hold a multi-hour TS at once. 15-minute parts also let the
        // transcoder delete each source before the next part fills the disk.
        int maxTotalSeconds = Math.max(maxSeconds, 180 * 60);
        if (durationSec < 60 || durationSec > maxTotalSeconds) {
            return "録画時間は1〜" + (maxTotalSeconds / 60) + "分です";
        }
        long now = Util.now();
        long requestedEnd = startAt + durationSec * 1000L;
        if (requestedEnd <= now) return "番組はすでに終了しています";
        if (startAt < now) {
            // A programme that is already on air: record from now to its end.
            durationSec = (int) ((requestedEnd - now) / 1000L);
            startAt = now + 1000L;
            if (durationSec < 60) return "残り時間が1分未満のため録画できません";
        }
        if (startAt > now + 9L * 24L * 3600L * 1000L) return "9日より先の予約はできません";

        String baseTitle = (title == null || title.trim().isEmpty())
                ? (service.name == null || service.name.isEmpty() ? service.id : service.name)
                : title.trim();
        List<Models.Reservation> parts = ReservationPlan.split(
                service.id, startAt, durationSec, baseTitle, now);
        for (Models.Reservation part : parts) part.id = Util.randomToken(10);

        Models.Reservation conflict;
        try {
            conflict = db.insertReservations(parts);
        } catch (android.database.SQLException e) {
            log.warn("予約の保存に失敗: " + e.getMessage());
            return "予約を保存できませんでした";
        }
        if (conflict != null) {
            int index = 1;
            while (index < parts.size() && parts.get(index).startAtUtc <= conflict.startAtUtc) {
                index++;
            }
            String suffix = parts.size() > 1 ? " (" + index + "/" + parts.size() + ")" : "";
            return "予約が競合しています" + suffix + ": " + conflict.title + " " + Util.dateTime(conflict.startAtUtc);
        }

        DATA_VERSION++;
        for (Models.Reservation part : parts) {
            log.info("予約を作成: " + part.title + " " + Util.dateTime(part.startAtUtc)
                    + " " + (part.durationSec / 60) + "分");
        }
        Models.Reservation r = parts.get(0);
        if (out != null) {
            out.id = r.id;
            out.serviceId = r.serviceId;
            out.startAtUtc = r.startAtUtc;
            out.durationSec = r.durationSec;
            out.marginBeforeSec = r.marginBeforeSec;
            out.marginAfterSec = r.marginAfterSec;
            out.title = r.title;
            out.status = r.status;
            out.createdAt = r.createdAt;
            out.updatedAt = r.updatedAt;
        }
        return "";
    }

    /**
     * Finalize an MP4 produced on the Windows helper. The helper has already
     * copied it to files/recordings/&lt;id&gt;.mp4; this adds metadata, a
     * thumbnail, SHA-256 and removes the staging TS.
     */
    @Override
    public String finalizeExternal(String id) {
        Models.Recording r = db.findRecording(id);
        if (r == null) return "録画が見つかりません";
        File mp4 = storage.newRecordingFile(id);
        if (!mp4.isFile() || mp4.length() <= 0) return "MP4がありません";
        long durationMs = r.durationMs;
        int width = r.width;
        int height = r.height;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(mp4.getAbsolutePath());
            durationMs = Util.parseLong(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), durationMs);
            width = Util.parseInt(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), width);
            height = Util.parseInt(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), height);
        } catch (Exception e) {
            log.warn("PC変換MP4のメタデータ取得失敗: " + e.getMessage());
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
        File thumb = Thumbnails.create(mp4, storage.thumbnailFile(id), log);
        String sha = "";
        try {
            sha = Util.sha256File(mp4);
        } catch (Exception e) {
            log.warn("SHA-256計算失敗: " + e.getMessage());
        }
        r.path = mp4.getAbsolutePath();
        r.sizeBytes = mp4.length();
        r.durationMs = durationMs;
        r.sha256 = sha;
        r.thumbnailPath = thumb != null ? thumb.getAbsolutePath() : "";
        r.status = Models.RECORDING_COMPLETED;
        r.completedAt = Util.now();
        r.transcodeProgress = 100;
        r.videoCodec = "H.264";
        r.audioCodec = "AAC";
        r.width = width;
        r.height = height;
        r.error = "";
        r.moveState = Models.MOVE_AVAILABLE;
        db.saveRecording(r);
        db.addEvent("transcode_completed", id, r.reservationId,
                "PC変換完了: " + Util.formatBytes(r.sizeBytes));
        Util.deleteRecursive(new File(storage.stagingRoot(), id));
        if (id.equals(externalTranscodeId)) clearExternalTranscode();
        DATA_VERSION++;
        log.info("PC変換完了: " + r.title + " " + Util.formatBytes(r.sizeBytes));
        return "";
    }

    @Override
    public synchronized String updatePcMode(JSONObject body) {
        if (body == null) return "リクエストが不正です";
        boolean active = body.optBoolean("active", true);
        pcModeClient = active ? body.optString("client", "Windows") : "";
        pcModeActive = active;
        pcModeUpdatedAt = active ? Util.now() : 0;
        if (transcode != null) transcode.setPaused(active);
        DATA_VERSION++;
        return "";
    }

    @Override
    public synchronized String updateExternalTranscode(JSONObject body) {
        if (body == null) return "リクエストが不正です";
        String id = body.optString("id", "");
        String action = body.optString("action", "progress");
        if ("stop".equals(action)) {
            if (id.isEmpty() || id.equals(externalTranscodeId)) clearExternalTranscode();
            return "";
        }
        Models.Recording recording = db.findRecording(id);
        if (recording == null) return "録画が見つかりません";
        if ("start".equals(action)) {
            if (transcode.isWorkingOn(id)) {
                return "TT01で変換中です。完了後に再実行してください";
            }
            if (!externalTranscodeId.isEmpty() && !id.equals(externalTranscodeId)) {
                return "別の録画をWindowsで変換中です";
            }
            // Remove this recording from the device queue so both encoders do
            // not write the same output at once.
            transcode.cancelQueued(id);
            externalTranscodeId = id;
            externalTranscodeTitle = recording.title == null ? id : recording.title;
            externalTranscodeStartedAt = Util.now();
            externalTranscodeProgress = 0;
            externalTranscodePhase = body.optString("phase", "preparing");
            log.info("PC変換開始: " + externalTranscodeTitle);
        } else if (!id.equals(externalTranscodeId)) {
            if (!externalTranscodeId.isEmpty()) return "別の録画をWindowsで変換中です";
            // The app may have been restarted while the PC kept working.
            // Resume the display from the next progress heartbeat.
            externalTranscodeId = id;
            externalTranscodeTitle = recording.title == null ? id : recording.title;
            externalTranscodeStartedAt = Util.now();
        }
        externalTranscodePhase = body.optString("phase", externalTranscodePhase);
        externalTranscodeProgress = Math.max(0, Math.min(100, body.optInt("progress", externalTranscodeProgress)));
        externalTranscodeMessage = body.optString("message", externalTranscodeMessage);
        String encoder = body.optString("encoder", "");
        if (!encoder.isEmpty()) externalTranscodeEncoder = encoder;
        externalTranscodeUpdatedAt = Util.now();
        DATA_VERSION++;
        return "";
    }

    private synchronized void clearExternalTranscode() {
        if (externalTranscodeId.isEmpty()) return;
        log.info("PC変換状態を解除: " + externalTranscodeTitle);
        externalTranscodeId = "";
        externalTranscodeTitle = "";
        externalTranscodePhase = "";
        externalTranscodeMessage = "";
        externalTranscodeEncoder = "";
        externalTranscodeProgress = 0;
        externalTranscodeStartedAt = 0;
        externalTranscodeUpdatedAt = 0;
        DATA_VERSION++;
    }

    @Override
    public String retryTranscode(String id) {
        Models.Recording r = db.findRecording(id);
        if (r == null) return "録画が見つかりません";
        if (!Models.RECORDING_FAILED.equals(r.status)
                && !Models.RECORDING_PARTIAL.equals(r.status)
                && !Models.RECORDING_PENDING.equals(r.status)) {
            return "変換できる状態ではありません";
        }
        if (storage.doneChunkFiles(id).isEmpty()) return "TSチャンクがありません";
        r.status = Models.RECORDING_PENDING;
        r.error = "";
        r.transcodeProgress = 0;
        db.saveRecording(r);
        DATA_VERSION++;
        transcode.enqueue(id);
        return "";
    }

    @Override
    public String deleteReservation(String id) {
        Models.Reservation r = db.findReservation(id);
        if (r == null) return "予約が見つかりません";
        if ("recording".equals(r.status)) return "録画中の予約は削除できません";
        db.deleteReservation(id);
        DATA_VERSION++;
        log.info("予約を削除: " + r.title + " " + Util.dateTime(r.startAtUtc));
        return "";
    }

    @Override
    public boolean refreshEpg() {
        synchronized (recordingLock) {
            if (epg == null || scanRunning || hasLive() || activeTask != null) return false;
            lastEpgAttempt = Util.now();
            return epg.start();
        }
    }

    @Override
    public JSONObject epgStatusJson() throws Exception {
        return epg == null ? new JSONObject() : epg.statusJson();
    }

    private void maybeRefreshEpg() {
        if (epg == null || !settings.epgAutoRefresh()) return;
        if (scanRunning || hasLive()) return;
        RecordingTask task = activeTask;
        if (task != null && task.isRunning()) return;
        long now = Util.now();
        long last = epg.lastScanAt();
        if (last > 0 && now - last < EPG_REFRESH_MS) return;
        if (now - lastEpgAttempt < EPG_RETRY_MS) return;
        if (db.listChannels().isEmpty()) return;
        refreshEpg();
    }

    private void tick() {
        try {
            temperatureC = Util.readCpuTemperatureC();
            long now = Util.now();
            if (pcModeActive && now - pcModeUpdatedAt > PC_MODE_STALE_MS) {
                log.info("Windows処理のハートビートが切れたため装置側変換を再開");
                updatePcMode(new JSONObject().put("active", false));
            }
            if (coax.isCoaxdAlive() && coax.isUsbAttached()) {
                // Do not probe the B-CAS card while b25 is using it for a recording.
                if (activeTask == null && !hasLive() && now - lastCardRefresh > 30000L) {
                    lastCardRefresh = now;
                    coax.refreshCardStatus();
                }
            } else if (activeTask == null && !hasLive()) {
                background.execute(new Runnable() {
                    @Override
                    public void run() {
                        ensureCoaxQuietly();
                    }
                });
            }
            RecordingTask liveTask = activeTask;
            if (liveTask != null && liveTask.isRunning() && now - lastLiveSave >= 5000L) {
                lastLiveSave = now;
                Models.Recording live = liveTask.recording();
                live.durationMs = Math.max(0, now - live.startAtUtc);
                live.sizeBytes = Math.max(0, liveTask.sanitizedBytes());
                db.saveRecording(live);
            }
            scheduleReservations();
            maybeRefreshEpg();
            updateNotification(null);
            if (!serverStarted || httpServer == null || !httpServer.isRunning()) {
                // Retry a failed bind or a server that stopped unexpectedly.
                if (Util.now() - lastStartAttempt > START_RETRY_MS) {
                    lastStartAttempt = Util.now();
                    scheduler.execute(new Runnable() {
                        @Override
                        public void run() {
                            startHttpServer();
                        }
                    });
                }
            }
        } catch (Throwable t) {
            log.warn("定期処理エラー: " + t);
        }
    }

    private void scheduleReservations() {
        if (activeTask != null && activeTask.isRunning()) {
            return;
        }
        long now = Util.now();
        for (Models.Reservation r : db.listDueReservations(now)) {
            long programEnd = r.startAtUtc + r.durationSec * 1000L;
            if (now >= programEnd) {
                db.updateReservationStatus(r.id, "missed", "録画時刻を過ぎました");
                continue;
            }
            Models.Service service = db.findService(r.serviceId);
            if (service == null) {
                db.updateReservationStatus(r.id, "failed", "サービスが見つかりません");
                continue;
            }
            // Start up to marginBefore early, but never run past the
            // programme end. This keeps consecutive reservations gap-free
            // even if the next one is created while the first is recording.
            int duration = (int) Math.max(1L, Math.min((long) settings.maxProgramMinutes() * 60L,
                    (programEnd - now) / 1000L));
            String error = startRecording(service, r.title, duration, r.id, r.marginAfterSec);
            if (!error.isEmpty()) {
                db.updateReservationStatus(r.id, "failed", error);
                log.warn("予約開始失敗: " + r.title + " / " + error);
            } else {
                db.updateReservationStatus(r.id, "recording", "");
            }
            return;
        }
    }

    private long frequencyFor(Models.Service service) {
        for (Models.Channel channel : db.listChannels()) {
            if (channel.name.equals(service.channelName)) {
                return channel.frequencyHz;
            }
        }
        int ch = Util.parseInt(service.channelName, 0);
        if (ch >= 13 && ch <= 62) {
            return 473142857L + (ch - 13) * 6000000L;
        }
        Models.Service current = db.findService(service.id);
        if (current != null) {
            ch = Util.parseInt(current.channelName, 0);
            if (ch >= 13 && ch <= 62) {
                return 473142857L + (ch - 13) * 6000000L;
            }
        }
        return 0;
    }

    // ---- scan ----

    private void runScan() {
        background.execute(new Runnable() {
            @Override
            public void run() {
                synchronized (recordingLock) {
                    if (activeTask != null || hasLive()) {
                        scanMessage = "録画・視聴中はスキャンできません";
                        log.warn(scanMessage);
                        return;
                    }
                    if (scanRunning) return;
                    if (epg != null) {
                        epg.stop();
                        if (epg.isRunning()) {
                            scanMessage = "番組表更新中です。時間をおいて再試行してください";
                            return;
                        }
                    }
                    scanRunning = true;
                }
                scanMessage = "スキャン中";
                updateNotification("スキャン中");
                try {
                    coax.ensureReady(usbManager);
                    String json = coax.scanChannels();
                    ChannelScanner.Summary summary = scanner.parse(json);
                    if (summary.ok) {
                        scanMessage = "完了: " + summary.channels + "ch / " + summary.services + "サービス";
                        DATA_VERSION++;
                    } else {
                        scanMessage = "失敗: " + summary.error;
                    }
                } catch (Throwable t) {
                    scanMessage = "失敗: " + t.getMessage();
                    log.error("チャンネルスキャン失敗: " + t);
                } finally {
                    scanRunning = false;
                    updateNotification("待機中");
                    DATA_VERSION++;
                }
            }
        });
    }

    /** Remove old reservations whose recording was deleted before this feature. */
    private void cleanupOrphanReservations() {
        java.util.Set<String> live = new java.util.HashSet<String>();
        for (Models.Recording r : db.listRecordings(false)) {
            if (r.reservationId != null && !r.reservationId.isEmpty()) live.add(r.reservationId);
        }
        for (Models.Reservation r : db.listReservations()) {
            if ("scheduled".equals(r.status)) continue;
            if (!live.contains(r.id)) {
                db.deleteReservation(r.id);
                log.info("録画のない予約を削除: " + r.title);
            }
        }
    }

    // ---- recovery ----

    private void recoverInterruptedRecordings() {
        for (Models.Recording r : db.listRecordings(false)) {
            if (Models.RECORDING_RECORDING.equals(r.status)) {
                storage.finalizeInterruptedChunks(r.id);
                long chunkBytes = storage.chunkBytes(r.id);
                r.status = chunkBytes > 0 ? Models.RECORDING_PARTIAL : Models.RECORDING_FAILED;
                r.error = "アプリ/端末の再起動により録画が中断しました";
                r.endAtUtc = Util.now();
                r.sizeBytes = chunkBytes;
                db.saveRecording(r);
                db.updateReservationStatus(r.reservationId, "failed", r.error);
                log.warn("中断録画を " + r.status + " として記録: " + r.id);
            }
        }
        File[] tmp = storage.recordingsDir().listFiles();
        if (tmp != null) {
            for (File file : tmp) {
                if (file.isFile() && file.getName().endsWith(".mp4.tmp")) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            }
        }
    }

    // ---- notifications ----

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "ZD1 DVR",
                        NotificationManager.IMPORTANCE_LOW);
                channel.setDescription("録画・変換状況");
                channel.setShowBadge(false);
                manager.createNotificationChannel(channel);
            }
        }
    }

    private Notification buildNotification(String text) {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pending = PendingIntent.getActivity(this, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("ZD1 DVR")
                .setContentText(text == null ? "" : text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pending);
        return builder.build();
    }

    private void updateNotification(String text) {
        String message = text;
        if (message == null) {
            RecordingTask task = activeTask;
            if (task != null && task.isRunning()) {
                message = "録画中: " + task.recording().title;
            } else if (transcode.isActive()) {
                message = "変換中 " + transcode.progress() + "%";
            } else {
                message = "待機中";
            }
        }
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            try {
                manager.notify(NOTIFICATION_ID, buildNotification(message));
            } catch (Exception ignored) {
            }
        }
    }

    // ---- locks ----

    private void acquireLocks() {
        try {
            PowerManager power = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (power != null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zd1dvr:wake");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception ignored) {
        }
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wifi != null) {
                wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "zd1dvr:wifi");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Exception ignored) {
        }
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Exception ignored) {
        }
    }

    private static ThreadFactory namedThreads(final String prefix) {
        return new ThreadFactory() {
            private int index;

            @Override
            public synchronized Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, prefix + "-" + (++index));
                thread.setDaemon(true);
                return thread;
            }
        };
    }
}
