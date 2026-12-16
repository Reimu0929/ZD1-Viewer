package com.hakurei.zd1dvr;

import android.content.Context;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.ParcelFileDescriptor;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

final class CoaxController {
    static final int COAXD_PORT = 40772;
    static final int TARGET_VID = 0x054c;
    static final int TARGET_PID = 0x04b2;

    private final Context context;
    private final Settings settings;
    private final EventLog log;
    private final String nativeDir;

    private Process coaxdProcess;
    private Process pcscProcess;
    private String coaxdDirPath;
    private String usbSocketPath;
    private String pcscSocketPath;
    private volatile boolean usbAttached;
    private volatile boolean pcscStartedAfterAttach;
    private volatile String lastError = "";
    private volatile String cardDescription = "";
    private volatile boolean cardPresent;
    private volatile String tunerJson = "";

    CoaxController(Context context, Settings settings, EventLog log) {
        this.context = context.getApplicationContext();
        this.settings = settings;
        this.log = log;
        this.nativeDir = context.getApplicationInfo().nativeLibraryDir;
    }

    synchronized String startCoaxd() throws Exception {
        if (coaxdProcess != null && coaxdProcess.isAlive()) {
            return "coaxd running";
        }
        File dir = new File(context.getFilesDir(), "coaxd");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        coaxdDirPath = dir.getAbsolutePath();
        usbSocketPath = new File(dir, "usb.sock").getAbsolutePath();
        pcscSocketPath = new File(dir, "pcscd.comm").getAbsolutePath();
        File httpSock = new File(dir, "http.sock");
        File logFile = new File(dir, "coaxd.log");
        File exe = new File(nativeDir, "libcoaxd.so");
        if (!exe.exists()) {
            throw new IOException("coaxd binary missing: " + exe.getAbsolutePath());
        }
        exe.setExecutable(true, false);
        //noinspection ResultOfMethodCallIgnored
        new File(usbSocketPath).delete();
        //noinspection ResultOfMethodCallIgnored
        httpSock.delete();

        List<String> command = new ArrayList<String>();
        command.add(exe.getAbsolutePath());
        command.add("--socket-dir=" + coaxdDirPath);
        command.add("--usb-socket=" + usbSocketPath);
        command.add("--socket=" + httpSock.getAbsolutePath());
        command.add("--http=127.0.0.1:" + COAXD_PORT);
        command.add("--idle=0");
        command.add("--tray=false");
        command.add("--quiet");
        command.add("--log=" + logFile.getAbsolutePath());

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir);
        builder.redirectErrorStream(true);
        try {
            coaxdProcess = builder.start();
        } catch (IOException execError) {
            File fallback = new File(dir, "coaxd-bin");
            Util.copy(exe, fallback);
            fallback.setExecutable(true, false);
            command.set(0, fallback.getAbsolutePath());
            builder = new ProcessBuilder(command);
            builder.directory(dir);
            builder.redirectErrorStream(true);
            coaxdProcess = builder.start();
        }
        readProcessOutput(coaxdProcess, "coaxd");
        boolean usbReady = waitForPath(new File(usbSocketPath), 10000, coaxdProcess);
        boolean httpReady = waitForPath(httpSock, 10000, coaxdProcess);
        if (!usbReady || !httpReady) {
            throw new IOException("coaxd sockets not ready (usb=" + usbReady + " http=" + httpReady + ")");
        }
        usbAttached = false;
        log.info("coaxd started: http=127.0.0.1:" + COAXD_PORT + " usb=" + usbSocketPath);
        return "coaxd started";
    }

    synchronized String startPcsc() throws Exception {
        if (pcscProcess != null && pcscProcess.isAlive() && new File(pcscSocketPath).exists()) {
            return "pcsc running";
        }
        File exe = new File(nativeDir, "libcoax.so");
        if (!exe.exists()) {
            throw new IOException("coax client binary missing: " + exe.getAbsolutePath());
        }
        exe.setExecutable(true, false);
        if (coaxdDirPath == null) {
            throw new IOException("coaxd is not started");
        }
        pcscSocketPath = new File(coaxdDirPath, "pcscd.comm").getAbsolutePath();
        File socket = new File(pcscSocketPath);
        //noinspection ResultOfMethodCallIgnored
        socket.delete();
        File pcscLog = new File(coaxdDirPath, "coax-pcsc.log");

        List<String> command = new ArrayList<String>();
        command.add(exe.getAbsolutePath());
        command.add("pcsc");
        command.add("--host");
        command.add("127.0.0.1:" + COAXD_PORT);
        command.add("--socket");
        command.add(pcscSocketPath);
        command.add("--no-start");
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(new File(coaxdDirPath));
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.to(pcscLog));
        pcscProcess = builder.start();
        boolean ready = waitForPath(socket, 8000, pcscProcess);
        if (!ready) {
            throw new IOException("PC/SC socket not ready");
        }
        pcscStartedAfterAttach = usbAttached;
        log.info("PC/SC socket ready: " + pcscSocketPath
                + " (after USB attach=" + pcscStartedAfterAttach + ")");
        return "pcsc started";
    }

    synchronized void restartPcsc() throws Exception {
        if (pcscProcess != null) {
            pcscProcess.destroy();
            pcscProcess = null;
        }
        if (pcscSocketPath != null) {
            //noinspection ResultOfMethodCallIgnored
            new File(pcscSocketPath).delete();
        }
        pcscStartedAfterAttach = false;
        startPcsc();
    }

    synchronized boolean isCoaxdAlive() {
        return coaxdProcess != null && coaxdProcess.isAlive();
    }

    synchronized boolean isPcscAlive() {
        return pcscProcess != null && pcscProcess.isAlive();
    }

    boolean isUsbAttached() {
        return usbAttached;
    }

    boolean isCardPresent() {
        return cardPresent;
    }

    String cardDescription() {
        return cardDescription;
    }

    String pcscSocketPath() {
        return pcscSocketPath;
    }

    String lastError() {
        return lastError;
    }

    String tunerJson() {
        return tunerJson;
    }

    UsbDevice findTarget(UsbManager manager) {
        if (manager == null) return null;
        for (UsbDevice device : manager.getDeviceList().values()) {
            if (device.getVendorId() == TARGET_VID && device.getProductId() == TARGET_PID) {
                return device;
            }
        }
        return null;
    }

    synchronized void ensureReady(UsbManager usbManager) throws Exception {
        startCoaxd();
        if (!usbAttached) {
            UsbDevice device = findTarget(usbManager);
            if (device == null) {
                throw new IOException("CECH-ZD1J (054c:04b2) が見つかりません");
            }
            if (!usbManager.hasPermission(device)) {
                throw new IOException("USB権限がありません。TT01の管理メニューで許可してください。");
            }
            attachUsb(usbManager, device);
        }
        // coax pcsc snapshots the card table when it starts. It must start
        // after the USB fd is attached, otherwise B-CAS init fails (-3).
        if (pcscProcess == null || !pcscProcess.isAlive() || !pcscStartedAfterAttach) {
            restartPcsc();
        }
    }

    synchronized String attachUsb(UsbManager usbManager, UsbDevice device) throws Exception {
        if (usbSocketPath == null) {
            throw new IOException("usb socket path is null");
        }
        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            throw new IOException("openDevice failed");
        }
        ParcelFileDescriptor pfd = null;
        LocalSocket socket = null;
        try {
            pfd = ParcelFileDescriptor.fromFd(connection.getFileDescriptor());
            socket = new LocalSocket();
            socket.connect(new LocalSocketAddress(usbSocketPath, LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(5000);
            socket.setFileDescriptorsForSend(new FileDescriptor[]{pfd.getFileDescriptor()});

            String serial = "";
            try {
                serial = device.getSerialNumber();
            } catch (Exception ignored) {
            }
            JSONObject json = new JSONObject();
            json.put("action", "attach");
            json.put("vendor", TARGET_VID);
            json.put("product", TARGET_PID);
            json.put("location", "android:054c:04b2");
            json.put("serial", serial);
            OutputStream out = socket.getOutputStream();
            out.write((json.toString() + "\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            byte[] buffer = new byte[4096];
            int read = socket.getInputStream().read(buffer);
            if (read <= 0) {
                throw new IOException("attach: no response");
            }
            String response = new String(buffer, 0, read, StandardCharsets.UTF_8).trim();
            JSONObject reply = new JSONObject(response);
            usbAttached = reply.optBoolean("ok", false);
            if (!usbAttached) {
                throw new IOException("attach rejected: " + response);
            }
            log.info("USB fd passed to coaxd: " + response);
            return response;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Exception ignored) {
                }
            }
            try {
                connection.close();
            } catch (Exception ignored) {
            }
        }
    }

    void detachUsb() {
        usbAttached = false;
        pcscStartedAfterAttach = false;
        cardPresent = false;
        log.warn("USBが切断されました");
    }

    String httpGet(String path) throws IOException {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://127.0.0.1:" + COAXD_PORT + path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(30000);
            connection.setRequestProperty("Accept", "application/json");
            int code = connection.getResponseCode();
            InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String body = input != null ? Util.readAll(input) : "";
            if (code >= 400) {
                throw new IOException("coaxd HTTP " + code + ": " + body);
            }
            return body;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    HttpURLConnection openStream(long frequencyHz) throws IOException {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            HttpURLConnection connection = streamConnection(frequencyHz, false);
            try {
                requireStream(connection);
                return connection;
            } catch (IOException e) {
                last = e;
                // EPG refresh/live view can release the single tuner a moment
                // after we ask it to stop. Retry that hand-off briefly.
                if (!isTunerBusy(e) || attempt == 2) throw e;
                try {
                    Thread.sleep(800);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
        throw last == null ? new IOException("チューナーを開けませんでした") : last;
    }

    static boolean isTunerBusy(Throwable error) {
        String message = error == null ? "" : String.valueOf(error.getMessage());
        return message.contains("チューナー使用中") || message.contains("tuner_busy")
                || message.contains("every matching tuner");
    }

    HttpURLConnection streamConnection(long frequencyHz, boolean live) throws IOException {
        URL url = new URL("http://127.0.0.1:" + COAXD_PORT
                + "/stream?system=ISDBT&freq=" + frequencyHz
                + (live ? "&lock_timeout=3s&sync=on" : "&lock_timeout=10s&sync=on"));
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setConnectTimeout(live ? 3000 : 10000);
        connection.setReadTimeout(live ? 4500 : 30000);
        connection.setRequestProperty("Accept", "video/mp2t");
        connection.setRequestProperty("X-Coax-Priority", live ? "0" : "100");
        return connection;
    }

    static void requireStream(HttpURLConnection connection) throws IOException {
        int code = connection.getResponseCode();
        if (code != 200) {
            InputStream error = connection.getErrorStream();
            String body = error != null ? Util.readAll(error) : "";
            connection.disconnect();
            if (code == 503 && (body.contains("tuner_busy")
                    || body.contains("every matching tuner"))) {
                throw new IOException("チューナー使用中です。TV視聴・番組表更新・録画の終了後に再試行してください");
            }
            throw new IOException("stream HTTP " + code + ": " + body);
        }
    }

    void refreshCardStatus() {
        try {
            String json = httpGet("/cards");
            JSONArray cards;
            if (json.trim().startsWith("[")) {
                cards = new JSONArray(json);
            } else {
                JSONObject object = new JSONObject(json.substring(json.indexOf('{')));
                cards = object.optJSONArray("cards");
            }
            cardPresent = false;
            cardDescription = "";
            lastError = "";
            if (cards != null) {
                for (int i = 0; i < cards.length(); i++) {
                    JSONObject card = cards.optJSONObject(i);
                    if (card == null) continue;
                    String id = card.optString("id", card.optString("name", ""));
                    if (id.length() > 0) {
                        cardDescription = id;
                        try {
                            String probe = httpGet("/cards/" + java.net.URLEncoder.encode(id, "UTF-8")
                                    .replace("+", "%20") + "?probe=1");
                            JSONObject probed = new JSONObject(probe.substring(probe.indexOf('{')));
                            cardPresent = probed.optBoolean("present", false);
                        } catch (Exception probeError) {
                            cardPresent = card.optBoolean("present", false);
                        }
                    }
                    if (cardPresent) {
                        break;
                    }
                }
            }
        } catch (Exception e) {
            cardPresent = false;
            lastError = "B-CAS確認失敗: " + e.getMessage();
        }
    }

    void refreshTuners() {
        try {
            tunerJson = httpGet("/tuners?open=1");
            lastError = "";
        } catch (Exception e) {
            tunerJson = "";
            lastError = "チューナー確認失敗: " + e.getMessage();
        }
    }

    String version() {
        try {
            return httpGet("/version").trim();
        } catch (Exception e) {
            return "";
        }
    }

    String scanChannels() throws Exception {
        File exe = new File(nativeDir, "libcoax.so");
        if (!exe.exists()) {
            throw new IOException("coax client binary missing");
        }
        exe.setExecutable(true, false);
        if (coaxdDirPath == null) {
            startCoaxd();
        }
        File channelFile = new File(coaxdDirPath, "scan-13-52.conf");
        StringBuilder conf = new StringBuilder();
        for (int ch = 13; ch <= 52; ch++) {
            conf.append("[CH").append(ch).append("]\n");
            conf.append("\tDELIVERY_SYSTEM = ISDBT\n");
            conf.append("\tFREQUENCY = ").append(473142857L + (ch - 13) * 6000000L).append("\n\n");
        }
        FileOutputStream confOut = new FileOutputStream(channelFile, false);
        try {
            confOut.write(conf.toString().getBytes(StandardCharsets.UTF_8));
        } finally {
            confOut.close();
        }

        List<String> command = new ArrayList<String>();
        command.add(exe.getAbsolutePath());
        command.add("scan");
        command.add("--host");
        command.add("127.0.0.1:" + COAXD_PORT);
        command.add("--output");
        command.add("-");
        command.add("--priority");
        command.add("-100");
        command.add("--no-start");
        command.add(channelFile.getAbsolutePath());
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(new File(coaxdDirPath));
        builder.redirectErrorStream(false);
        builder.environment().put("COAXD_SOCKET_DIR", coaxdDirPath);
        Process process = builder.start();
        final Process scan = process;
        Thread errReader = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    BufferedReader reader = new BufferedReader(new InputStreamReader(scan.getErrorStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        log.info("scan: " + line);
                    }
                } catch (Exception ignored) {
                }
            }
        }, "zd1-scan-err");
        errReader.setDaemon(true);
        errReader.start();
        String output;
        try {
            output = Util.readAll(process.getInputStream());
        } finally {
            process.getInputStream().close();
        }
        boolean finished = process.waitFor(15, java.util.concurrent.TimeUnit.MINUTES);
        if (!finished) {
            process.destroy();
            throw new IOException("チャンネルスキャンがタイムアウトしました");
        }
        if (process.exitValue() != 0) {
            throw new IOException("チャンネルスキャン失敗: exit=" + process.exitValue());
        }
        return output;
    }

    synchronized void shutdown() {
        if (pcscProcess != null) {
            pcscProcess.destroy();
            pcscProcess = null;
        }
        if (coaxdProcess != null) {
            coaxdProcess.destroy();
            coaxdProcess = null;
        }
        usbAttached = false;
        pcscStartedAfterAttach = false;
        cardPresent = false;
    }

    private boolean waitForPath(File path, long timeoutMs, Process process) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (path.exists()) return true;
            if (process != null && !process.isAlive()) return false;
            Thread.sleep(50);
        }
        return path.exists();
    }

    private void readProcessOutput(final Process process, final String name) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedReader reader = null;
                try {
                    reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        log.info(name + ": " + line);
                    }
                } catch (Exception ignored) {
                } finally {
                    Util.closeQuietly(reader);
                }
            }
        }, "zd1-" + name + "-out");
        thread.setDaemon(true);
        thread.start();
    }
}
