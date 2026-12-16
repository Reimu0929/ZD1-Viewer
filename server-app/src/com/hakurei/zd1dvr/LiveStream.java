package com.hakurei.zd1dvr;

import android.hardware.usb.UsbManager;
import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

/** Makes the selected broadcast available only to the local TV player. */
final class LiveStream {
    private static final int SEGMENT_MS = 2000;
    private static final int BUFFER_SEGMENTS = 6;
    private static final int MAX_SEGMENT_BYTES = 8 * 1024 * 1024;

    private final CoaxController coax;
    private final UsbManager usb;
    private final EventLog log;
    private final File nativeDir;
    private final long frequency;
    private final int serviceId;
    private final String path = "/" + Util.randomToken(18) + "/";
    private final ArrayDeque<Segment> segments = new ArrayDeque<>();
    private final ByteArrayOutputStream segment = new ByteArrayOutputStream();
    private final ServerSocket listener;
    private final Thread capture;
    private final Thread server;
    private volatile Socket client;
    private volatile Process decoder;
    private volatile String endReason;
    private long segmentStart;
    private int nextSegment;

    private static final class Segment {
        final int sequence;
        final long millis;
        final byte[] data;

        Segment(int sequence, long millis, byte[] data) {
            this.sequence = sequence;
            this.millis = millis;
            this.data = data;
        }
    }

    LiveStream(CoaxController coax, UsbManager usb, EventLog log, String nativeDir,
               long frequency, int serviceId) throws IOException {
        this.coax = coax;
        this.usb = usb;
        this.log = log;
        this.nativeDir = new File(nativeDir);
        this.frequency = frequency;
        this.serviceId = serviceId;
        listener = new ServerSocket();
        try {
            listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0));
        } catch (IOException e) {
            Util.closeQuietly(listener);
            throw e;
        }
        capture = new Thread(this::capture, "zd1-live-capture");
        server = new Thread(this::serve, "zd1-live-http");
        capture.setDaemon(true);
        server.setDaemon(true);
        capture.start();
        server.start();
    }

    boolean isRunning() {
        return endReason == null;
    }

    boolean ownsTuner() {
        return capture.isAlive();
    }

    String endReason() {
        return endReason;
    }

    String url() {
        return "http://127.0.0.1:" + listener.getLocalPort() + path + "live.m3u8";
    }

    synchronized boolean playlistReady() {
        return segments.size() >= 3;
    }

    void stop(String reason) {
        finish(reason);
        Process current = decoder;
        if (current != null) current.destroy();
    }

    boolean awaitRelease() {
        try {
            capture.join(5500);
            server.join(500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return !capture.isAlive();
    }

    private synchronized void finish(String reason) {
        if (endReason != null) return;
        endReason = reason;
        Util.closeQuietly(listener);
        Util.closeQuietly(client);
    }

    private void capture() {
        Thread feeder = null;
        HttpURLConnection connection = null;
        try {
            coax.ensureReady(usb);
            if (!isRunning()) return;
            if (!coax.isCardPresent()) coax.refreshCardStatus();
            if (!coax.isCardPresent()) throw new IOException("B-CASカードが認識できません");
            if (!isRunning()) return;
            for (int attempt = 0; ; attempt++) {
                connection = coax.streamConnection(frequency, true);
                try {
                    CoaxController.requireStream(connection);
                    break;
                } catch (IOException e) {
                    if (attempt >= 2 || !CoaxController.isTunerBusy(e)) throw e;
                    try {
                        Thread.sleep(700);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
            try (InputStream input = connection.getInputStream()) {
                if (!isRunning()) return;
                ProcessBuilder builder = new ProcessBuilder(new File(nativeDir, "libb25.so").getPath(),
                        "-m", "1", "-s", "1", "-v", "0");
                builder.environment().put("PCSCLITE_CSOCK_NAME", coax.pcscSocketPath());
                builder.redirectError(ProcessBuilder.Redirect.to(new File("/dev/null")));
                Process process = builder.start();
                decoder = process;
                try {
                    if (!isRunning()) return;
                    feeder = new Thread(() -> feed(input, process), "zd1-live-feed");
                    feeder.setDaemon(true);
                    feeder.start();
                    TsSanitizer sanitizer = new TsSanitizer(this::writeSegment, serviceId, log);
                    log.info("TVview受信開始: service=" + serviceId + " freq=" + frequency);
                    try (InputStream clear = process.getInputStream()) {
                        byte[] buffer = new byte[64 * 1024];
                        int count;
                        while (isRunning() && (count = clear.read(buffer)) != -1) {
                            sanitizer.feed(buffer, 0, count);
                        }
                    }
                    finish("放送ストリームが終了しました");
                } finally {
                    process.destroy();
                    if (feeder != null) feeder.join(5000);
                    if (!process.waitFor(500, TimeUnit.MILLISECONDS)) process.destroyForcibly();
                }
            }
        } catch (Exception e) {
            if (isRunning()) {
                String message = e.getMessage() == null ? e.toString() : e.getMessage();
                log.warn("TVview受信失敗: " + message);
                finish(message);
            }
        } finally {
            if (connection != null) connection.disconnect();
            decoder = null;
            finish("視聴を終了しました");
            log.info("TVview受信終了: service=" + serviceId + " " + endReason);
        }
    }

    private void feed(InputStream input, Process process) {
        try (OutputStream encrypted = process.getOutputStream()) {
            byte[] buffer = new byte[188 * 200];
            int count;
            while (isRunning() && (count = input.read(buffer)) != -1) {
                if (isRunning()) encrypted.write(buffer, 0, count);
            }
        } catch (IOException e) {
            if (isRunning()) finish("放送の読み取りに失敗しました: " + e.getMessage());
        } finally {
            if (!isRunning()) process.destroy();
        }
    }

    private synchronized void writeSegment(byte[] data, int offset, int count) throws IOException {
        long now = SystemClock.elapsedRealtime();
        if (segmentStart == 0) segmentStart = now;
        if (segment.size() + count > MAX_SEGMENT_BYTES) {
            throw new IOException("ライブ再生バッファの上限を超えました");
        }
        segment.write(data, offset, count);
        if (now - segmentStart < SEGMENT_MS) return;
        segments.addLast(new Segment(nextSegment++, now - segmentStart, segment.toByteArray()));
        segment.reset();
        segmentStart = now;
        if (segments.size() > BUFFER_SEGMENTS) segments.removeFirst();
    }

    private synchronized byte[] playlist() {
        Segment first = segments.peekFirst();
        if (first == null) return null;
        StringBuilder result = new StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
                .append("#EXT-X-TARGETDURATION:3\n#EXT-X-MEDIA-SEQUENCE:")
                .append(first.sequence).append('\n');
        for (Segment entry : segments) {
            result.append(String.format(Locale.US, "#EXTINF:%.3f,\n%d.ts\n",
                    entry.millis / 1000.0, entry.sequence));
        }
        return result.toString().getBytes(StandardCharsets.UTF_8);
    }

    private synchronized byte[] segment(String name) {
        for (Segment entry : segments) {
            if ((entry.sequence + ".ts").equals(name)) return entry.data;
        }
        return null;
    }

    private void serve() {
        while (isRunning()) {
            try (Socket socket = listener.accept()) {
                client = socket;
                if (!isRunning()) return;
                socket.setSoTimeout(2000);
                serveRequest(socket);
            } catch (IOException e) {
                if (isRunning()) log.warn("TVview再生接続: " + e.getMessage());
            } finally {
                client = null;
            }
        }
    }

    private void serveRequest(Socket socket) throws IOException {
        BufferedReader input = new BufferedReader(new InputStreamReader(socket.getInputStream(),
                StandardCharsets.US_ASCII));
        StringBuilder line = new StringBuilder();
        while (line.length() < 512) {
            int c = input.read();
            if (c == -1) return;
            if (c == '\n') break;
            if (c != '\r') line.append((char) c);
        }
        if (line.length() == 512) return;
        String request = line.toString();
        String[] parts = request.split(" ", 3);
        if (parts.length != 3) return;
        String name = parts[1].startsWith(path) ? parts[1].substring(path.length()) : "";
        boolean playlistRequest = "live.m3u8".equals(name);
        byte[] body = null;
        if ("GET".equals(parts[0]) || "HEAD".equals(parts[0])) {
            body = playlistRequest ? playlist() : segment(name);
        }
        String status = body != null ? "200 OK" : "404 Not Found";
        String type = playlistRequest ? "application/vnd.apple.mpegurl" : "video/mp2t";
        OutputStream output = socket.getOutputStream();
        output.write(("HTTP/1.1 " + status + "\r\nContent-Type: " + type
                + "\r\nContent-Length: " + (body == null ? 0 : body.length)
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
        if (body != null && "GET".equals(parts[0])) output.write(body);
    }
}
