package com.hakurei.zd1dvr;

import android.hardware.usb.UsbManager;
import android.os.SystemClock;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.List;

final class RecordingTask implements Runnable {
    interface Listener {
        void onRecordingFinished(RecordingTask task, Models.Recording recording, boolean success, String message);
    }

    // Keep chunks around 100 MB. The TT01's MediaExtractor fails to open the
    // ~500 MB files produced by 5-minute chunks ("Failed to instantiate
    // extractor"), while 1-minute chunks transcode reliably.
    private static final long CHUNK_MILLIS = 60L * 1000L;
    private static final long SIGNAL_LOSS_MILLIS = 8000L;
    private static final long PSI_TIMEOUT_MILLIS = 20000L;

    private final DvrDatabase db;
    private final StorageManager storage;
    private final CoaxController coax;
    private final EventLog log;
    private final UsbManager usbManager;
    private final Listener listener;
    private final Models.Recording recording;
    private final Models.Service service;
    private final int durationSec;
    private final long tailMs;
    private final String nativeDir;
    private final LogoStore logos;

    private volatile boolean stopRequested;
    private volatile String stopReason = "";
    private volatile String failure = "";
    private volatile long lastHttpReadAt;
    private volatile long startedAt;
    private volatile long inputBytes;
    private volatile long sanitizedBytes;
    private volatile boolean running;

    private Thread thread;
    private Thread feeder;
    private Thread watchdog;
    private Process b25;
    private HttpURLConnection connection;
    private InputStream streamInput;
    private OutputStream b25Input;
    private InputStream b25Output;
    private ChunkWriter chunkWriter;
    private TsSanitizer sanitizer;
    private File errorLog;

    RecordingTask(DvrDatabase db, StorageManager storage, CoaxController coax, EventLog log,
                  UsbManager usbManager, String nativeDir, Models.Recording recording,
                  Models.Service service, int durationSec, long tailMs,
                  Listener listener, LogoStore logos) {
        this.db = db;
        this.storage = storage;
        this.coax = coax;
        this.log = log;
        this.usbManager = usbManager;
        this.nativeDir = nativeDir;
        this.recording = recording;
        this.service = service;
        this.durationSec = Math.max(1, durationSec);
        this.tailMs = Math.max(0, tailMs);
        this.listener = listener;
        this.logos = logos;
    }

    Models.Recording recording() {
        return recording;
    }

    boolean isRunning() {
        return running;
    }

    long inputBytes() {
        return inputBytes;
    }

    long sanitizedBytes() {
        return sanitizedBytes;
    }

    int closedChunks() {
        ChunkWriter writer = chunkWriter;
        return writer == null ? 0 : writer.closedCount();
    }

    long currentChunkBytes() {
        ChunkWriter writer = chunkWriter;
        return writer == null ? 0 : writer.currentBytes();
    }

    long elapsedMs() {
        return running ? System.currentTimeMillis() - startedAt : 0;
    }

    void start() {
        if (running) return;
        running = true;
        startedAt = System.currentTimeMillis();
        thread = new Thread(this, "zd1-recording");
        thread.setDaemon(true);
        thread.start();
    }

    void stop(String reason) {
        if (!running) return;
        stopRequested = true;
        if (stopReason.isEmpty()) {
            stopReason = reason == null || reason.isEmpty() ? "stop" : reason;
        }
        closeNetwork();
        Process process = b25;
        if (process != null) {
            try {
                process.destroy();
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    public void run() {
        String finalMessage = "";
        boolean success = false;
        try {
            if (!storage.canStartRecording()) {
                throw new IOException("空き容量が不足しています");
            }
            coax.ensureReady(usbManager);
            coax.refreshCardStatus();
            if (!coax.isCardPresent()) {
                throw new IOException("B-CASカードが認識できません");
            }
            // Give coax pcsc a moment to release its probe session before b25
            // opens the card for the stream.
            try {
                Thread.sleep(800);
            } catch (InterruptedException ignored) {
            }

            recording.status = Models.RECORDING_RECORDING;
            recording.startAtUtc = Util.now();
            recording.endAtUtc = recording.startAtUtc + durationSec * 1000L + tailMs;
            recording.createdAt = recording.startAtUtc;
            db.saveRecording(recording);

            connection = coax.openStream(recording.frequencyHz);
            streamInput = connection.getInputStream();
            lastHttpReadAt = Util.now();

            File b25Exe = new File(nativeDir, "libb25.so");
            if (!b25Exe.exists()) {
                throw new IOException("b25 binary missing: " + b25Exe.getAbsolutePath());
            }
            b25Exe.setExecutable(true, false);
            errorLog = new File(storage.logsDir(), "b25-" + recording.id + ".log");

            List<String> command = new ArrayList<String>();
            command.add(b25Exe.getAbsolutePath());
            command.add("-m");
            command.add("1");
            command.add("-s");
            command.add("1");
            command.add("-v");
            command.add("0");
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.redirectError(ProcessBuilder.Redirect.to(errorLog));
            builder.environment().put("PCSCLITE_CSOCK_NAME", coax.pcscSocketPath());
            log.info("b25起動: PCSCLITE_CSOCK_NAME=" + coax.pcscSocketPath());
            b25 = builder.start();
            b25Input = b25.getOutputStream();
            b25Output = b25.getInputStream();

            chunkWriter = new ChunkWriter(storage, log, recording.id, CHUNK_MILLIS,
                    new ChunkWriter.Listener() {
                        @Override
                        public void onChunkClosed(String recordingId, File chunk) {
                            // The batch worker reads completed chunks from disk.
                        }
                    });
            sanitizer = new TsSanitizer(new TsSanitizer.Sink() {
                @Override
                public void write(byte[] data, int offset, int length) throws IOException {
                    chunkWriter.write(data, offset, length);
                    sanitizedBytes += length;
                }
            }, service != null ? service.serviceId : 0, log);

            final long localStartedAt = startedAt;
            feeder = new Thread(new Runnable() {
                @Override
                public void run() {
                    feedLoop();
                }
            }, "zd1-ts-feed");
            feeder.setDaemon(true);
            feeder.start();

            watchdog = new Thread(new Runnable() {
                @Override
                public void run() {
                    watchdogLoop(localStartedAt);
                }
            }, "zd1-ts-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();

            log.info("録画開始: " + recording.title + " service=" + recording.serviceId
                    + " freq=" + recording.frequencyHz);
            byte[] buffer = new byte[64 * 1024];
            while (true) {
                int read;
                try {
                    read = b25Output.read(buffer);
                } catch (IOException e) {
                    if (!stopRequested && stopReason.isEmpty()) {
                        failure = "b25読み取り失敗: " + e.getMessage();
                    }
                    break;
                }
                if (read < 0) break;
                if (logos != null) logos.feed(buffer, 0, read);
                try {
                    sanitizer.feed(buffer, 0, read);
                } catch (IOException e) {
                    failure = "TSサニタイズ失敗: " + e.getMessage();
                    break;
                }
                if (stopRequested && b25 != null && !b25.isAlive()) {
                    break;
                }
                if (System.currentTimeMillis() - startedAt >= durationSec * 1000L + tailMs) {
                    if (stopReason.isEmpty()) stopReason = "duration";
                    break;
                }
            }

            try {
                sanitizer.finish();
            } catch (Exception e) {
                if (failure.isEmpty()) failure = "TS出力の確定に失敗: " + e.getMessage();
            }
            chunkWriter.close();
            try {
                if (b25 != null && b25.waitFor(1, java.util.concurrent.TimeUnit.SECONDS)
                        && b25.exitValue() != 0 && failure.isEmpty()) {
                    failure = "b25が異常終了しました: exit=" + b25.exitValue();
                }
            } catch (Exception ignored) {
            }

            if (failure.isEmpty() && !stopReason.isEmpty()
                    && !"duration".equals(stopReason) && !"stop".equals(stopReason)
                    && !"reservation_end".equals(stopReason)) {
                failure = stopReason;
            }
            if (sanitizedBytes <= 0) {
                if (failure.isEmpty()) failure = "TSを受信できませんでした";
            }
            long end = Util.now();
            recording.endAtUtc = end;
            recording.durationMs = Math.max(0, end - recording.startAtUtc);
            recording.sizeBytes = chunkWriter.totalBytes();
            recording.copyControl = sanitizer.copyControl();
            recording.transcodeProgress = 0;
            if (!failure.isEmpty()) {
                recording.status = recording.sizeBytes > 0 ? Models.RECORDING_PARTIAL : Models.RECORDING_FAILED;
                recording.error = failure;
                finalMessage = failure;
            } else {
                recording.status = Models.RECORDING_PENDING;
                recording.error = "";
                finalMessage = "録画完了: " + Util.formatBytes(recording.sizeBytes);
                success = true;
            }
            db.saveRecording(recording);
            db.addEvent(success ? "recording_completed" : "recording_failed", recording.id,
                    recording.reservationId, finalMessage);
            log.info("録画終了: " + recording.title + " status=" + recording.status
                    + " bytes=" + recording.sizeBytes + " " + finalMessage);
        } catch (Throwable t) {
            failure = t.getMessage() == null ? t.toString() : t.getMessage();
            recording.status = Models.RECORDING_FAILED;
            recording.error = failure;
            recording.endAtUtc = Util.now();
            recording.durationMs = Math.max(0, recording.endAtUtc - recording.startAtUtc);
            try {
                if (chunkWriter != null) {
                    recording.sizeBytes = chunkWriter.totalBytes();
                    chunkWriter.close();
                }
            } catch (Exception ignored) {
            }
            db.saveRecording(recording);
            db.addEvent("recording_failed", recording.id, recording.reservationId, failure);
            log.error("録画失敗: " + failure);
            finalMessage = failure;
        } finally {
            stopRequested = true;
            closeNetwork();
            Thread cleanupThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        cleanupProcesses();
                    } catch (Throwable t) {
                        log.error("録画後処理で例外: " + t);
                    }
                }
            }, "zd1-cleanup");
            cleanupThread.setDaemon(true);
            cleanupThread.start();
            try {
                cleanupThread.join(6000);
            } catch (InterruptedException ignored) {
            }
            if (cleanupThread.isAlive()) {
                log.warn("録画後処理がタイムアウトしました。プロセスを強制終了します");
                Process process = b25;
                if (process != null) {
                    try {
                        process.destroy();
                    } catch (Exception ignored) {
                    }
                }
            }
            running = false;
            if (listener != null) {
                listener.onRecordingFinished(this, recording, success, finalMessage);
            }
        }
    }

    private void feedLoop() {
        byte[] buffer = new byte[64 * 1024];
        try {
            InputStream input = streamInput;
            OutputStream output = b25Input;
            if (input == null || output == null) return;
            while (!stopRequested) {
                int read = input.read(buffer);
                if (read < 0) break;
                lastHttpReadAt = Util.now();
                inputBytes += read;
                output.write(buffer, 0, read);
                output.flush();
            }
        } catch (Exception e) {
            if (!stopRequested && !stopReason.equals("duration")) {
                if (failure.isEmpty()) {
                    failure = "TS受信失敗: " + e.getMessage();
                }
            }
        } finally {
            if (!stopRequested && stopReason.isEmpty() && failure.isEmpty()) {
                failure = "TSストリームが終了しました";
            }
            try {
                if (b25Input != null) b25Input.close();
            } catch (Exception ignored) {
            }
            closeNetwork();
        }
    }

    private void watchdogLoop(long localStartedAt) {
        while (running) {
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                return;
            }
            long now = System.currentTimeMillis();
            if (stopReason.isEmpty() && now - localStartedAt >= durationSec * 1000L + tailMs) {
                stopReason = "duration";
                closeNetwork();
            }
            if (stopReason.isEmpty() && now - lastHttpReadAt > SIGNAL_LOSS_MILLIS) {
                if (failure.isEmpty()) {
                    failure = "信号断を検知しました（" + SIGNAL_LOSS_MILLIS + "ms）";
                }
                closeNetwork();
            }
            if (stopReason.isEmpty() && sanitizer != null && !sanitizer.isReady()
                    && now - localStartedAt > PSI_TIMEOUT_MILLIS) {
                if (failure.isEmpty()) {
                    failure = "PAT/PMTを取得できませんでした（サービスID " + (service == null ? "?" : service.serviceId) + "）";
                }
                closeNetwork();
            }
            if (stopReason.isEmpty() && now % 5000 < 600) {
                long free = storage.freeBytes();
                if (free > 0 && free < 500L * 1024L * 1024L) {
                    if (failure.isEmpty()) {
                        failure = "空き容量不足のため録画を停止しました: " + Util.formatBytes(free);
                    }
                    closeNetwork();
                }
            }
            if (b25 != null && !b25.isAlive()) {
                closeNetwork();
            }
        }
    }

    private void closeNetwork() {
        try {
            if (streamInput != null) streamInput.close();
        } catch (Exception ignored) {
        }
        try {
            if (connection != null) connection.disconnect();
        } catch (Exception ignored) {
        }
    }

    private void cleanupProcesses() {
        stopRequested = true;
        closeNetwork();
        log.info("録画後処理: b25停止");
        Process process = b25;
        if (process != null) {
            // Do not block on the stdin pipe while b25 is still alive. At the
            // end of a normal recording b25 is usually already gone; if not,
            // terminate it first and close the pipes afterwards.
            try {
                if (process.isAlive()) {
                    process.destroy();
                }
            } catch (Exception ignored) {
            }
            try {
                process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception ignored) {
            }
        }
        try {
            if (b25Input != null) b25Input.close();
        } catch (Exception ignored) {
        }
        log.info("録画後処理: b25終了");
        try {
            if (b25Output != null) b25Output.close();
        } catch (Exception ignored) {
        }
        try {
            if (feeder != null) feeder.join(3000);
        } catch (Exception ignored) {
        }
        log.info("録画後処理: feeder終了");
        try {
            if (chunkWriter != null) chunkWriter.close();
        } catch (Exception ignored) {
        }
        if (errorLog != null && errorLog.isFile()) {
            try {
                String tail = readTail(errorLog, 30);
                if (!tail.isEmpty()) {
                    log.info("b25 stderr: " + tail);
                }
            } catch (Exception ignored) {
            }
        }
        log.info("録画後処理: 完了");
    }

    private static String readTail(File file, int lines) throws IOException {
        java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                new java.io.FileInputStream(file), "UTF-8"));
        java.util.ArrayDeque<String> tail = new java.util.ArrayDeque<String>();
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                tail.addLast(line);
                if (tail.size() > lines) tail.removeFirst();
            }
        } finally {
            reader.close();
        }
        StringBuilder sb = new StringBuilder();
        for (String line : tail) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }
}
