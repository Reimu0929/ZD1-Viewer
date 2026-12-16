package com.hakurei.zd1dvr;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

final class TranscodeWorker {
    interface Listener {
        void onTranscodeFinished(Models.Recording recording, boolean success, String message);
    }

    private final DvrDatabase db;
    private final StorageManager storage;
    private final EventLog log;
    private final Listener listener;
    private final LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<String>();
    private final Set<String> queued = new HashSet<String>();

    private volatile boolean running;
    private volatile boolean cancelled;
    private volatile boolean paused;
    private Thread thread;
    private volatile String currentId = "";
    private volatile String currentTitle = "";
    private volatile int progress;
    private volatile String message = "待機中";
    private volatile boolean active;
    private volatile long startedAtMs;
    private volatile int totalChunks;
    private volatile int doneChunks;
    private volatile Transcoder activeTranscoder;

    TranscodeWorker(DvrDatabase db, StorageManager storage, EventLog log, Listener listener) {
        this.db = db;
        this.storage = storage;
        this.log = log;
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        cancelled = false;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "zd1-transcode");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        cancelled = true;
        if (thread != null) {
            thread.interrupt();
        }
    }

    /** While a Windows PC is converting, do not start more device jobs. */
    void setPaused(boolean value) {
        paused = value;
        if (value) {
            log.info("Windows処理中のため装置側変換を停止");
            if (active) {
                // PC conversion takes priority. The current job keeps its TS
                // on failure, so the PC can pick it up.
                cancelled = true;
                log.info("実行中の装置側変換を中断");
            }
        } else {
            log.info("装置側変換を再開");
        }
    }

    boolean isPaused() {
        return paused;
    }

    void enqueue(String recordingId) {
        if (recordingId == null || recordingId.isEmpty()) return;
        synchronized (queued) {
            if (queued.contains(recordingId)) return;
            queued.add(recordingId);
        }
        queue.offer(recordingId);
    }

    /** Remove a recording that has not started transcoding yet. */
    void cancelQueued(String recordingId) {
        if (recordingId == null || recordingId.isEmpty()) return;
        queue.remove(recordingId);
        synchronized (queued) {
            queued.remove(recordingId);
        }
    }

    boolean isWorkingOn(String recordingId) {
        return active && recordingId != null && recordingId.equals(currentId);
    }

    void resumePending() {
        List<Models.Recording> pending = db.listRecordingsByStatus(Models.RECORDING_PENDING);
        for (Models.Recording r : pending) {
            if (!storage.doneChunkFiles(r.id).isEmpty()) {
                enqueue(r.id);
            } else {
                markMissingChunks(r);
            }
        }
        List<Models.Recording> interrupted = db.listRecordingsByStatus(Models.RECORDING_TRANSCODING);
        for (Models.Recording r : interrupted) {
            if (!storage.doneChunkFiles(r.id).isEmpty()) {
                Models.Recording latest = db.findRecording(r.id);
                if (latest != null) {
                    latest.status = Models.RECORDING_PENDING;
                    latest.error = "変換を再開します";
                    db.saveRecording(latest);
                }
                enqueue(r.id);
            } else {
                markMissingChunks(r);
            }
        }
        List<Models.Recording> partial = db.listRecordingsByStatus(Models.RECORDING_PARTIAL);
        for (Models.Recording r : partial) {
            if (r.path != null && !r.path.isEmpty()) {
                continue;
            }
            if (!storage.doneChunkFiles(r.id).isEmpty()) {
                enqueue(r.id);
            } else {
                markMissingChunks(r);
            }
        }
    }

    private static String friendlyTranscodeError(String error) {
        if (error == null) return "";
        if (error.contains("Failed to instantiate extractor")
                || error.contains("MediaExtractor")) {
            return "TT01のメディアサービスが停止しています。TT01を再起動してください（TSは保持されています）";
        }
        return error;
    }

    private void markMissingChunks(Models.Recording recording) {
        Models.Recording latest = db.findRecording(recording.id);
        if (latest == null) return;
        if (latest.path != null && !latest.path.isEmpty()) return;
        latest.status = Models.RECORDING_FAILED;
        latest.error = "TSチャンクが見つかりません（変換を再開できません）";
        db.saveRecording(latest);
        log.warn("変換再開不可: " + latest.id + " TSチャンクなし");
    }

    void retryFailed() {
        List<Models.Recording> failed = db.listRecordingsByStatus(Models.RECORDING_FAILED);
        for (Models.Recording r : failed) {
            if (!storage.doneChunkFiles(r.id).isEmpty()) {
                Models.Recording latest = db.findRecording(r.id);
                if (latest != null) {
                    latest.status = Models.RECORDING_PENDING;
                    latest.error = "手動再試行";
                    db.saveRecording(latest);
                }
                enqueue(r.id);
            }
        }
    }

    boolean isActive() {
        return active;
    }

    String currentId() {
        return currentId;
    }

    String currentTitle() {
        return currentTitle;
    }

    int progress() {
        return progress;
    }

    String message() {
        return message;
    }

    long elapsedMs() {
        return active ? Math.max(0, Util.now() - startedAtMs) : 0;
    }

    int totalChunks() {
        return totalChunks;
    }

    int doneChunks() {
        return doneChunks;
    }

    long inputBytes() {
        String id = currentId;
        return id.isEmpty() ? 0 : storage.chunkBytes(id);
    }

    long outputBytes() {
        String id = currentId;
        return id.isEmpty() ? 0 : storage.newRecordingTempFile(id).length();
    }

    int encodedFrames() {
        Transcoder t = activeTranscoder;
        return t == null ? 0 : t.encodedFrames();
    }

    long encodedDurationMs() {
        Transcoder t = activeTranscoder;
        return t == null ? 0 : t.encodedDurationMs();
    }

    double speed() {
        long elapsed = elapsedMs();
        long encoded = encodedDurationMs();
        return elapsed > 0 ? (double) encoded / (double) elapsed : 0;
    }

    long etaMs() {
        int p = progress;
        long elapsed = elapsedMs();
        return p > 0 ? elapsed * (100 - p) / p : 0;
    }

    private void loop() {
        while (running) {
            if (paused) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    if (!running) return;
                }
                continue;
            }
            String id;
            try {
                id = queue.poll(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                if (!running) return;
                continue;
            }
            if (id == null) {
                continue;
            }
            synchronized (queued) {
                queued.remove(id);
            }
            try {
                process(id);
            } catch (Throwable t) {
                log.error("変換ワーカー例外: " + t);
            } finally {
                active = false;
            }
        }
        active = false;
        currentId = "";
        message = "停止";
    }

    private void process(String id) {
        Models.Recording recording = db.findRecording(id);
        if (recording == null) return;
        if (Models.RECORDING_COMPLETED.equals(recording.status)
                || Models.RECORDING_DELETED.equals(recording.status)) {
            return;
        }
        List<File> chunks = storage.doneChunkFiles(id);
        if (chunks.isEmpty()) {
            recording.status = Models.RECORDING_FAILED;
            recording.error = "TSチャンクがありません";
            db.saveRecording(recording);
            return;
        }
        boolean wasPartial = Models.RECORDING_PARTIAL.equals(recording.status);
        active = true;
        cancelled = false;
        currentId = id;
        currentTitle = recording.title == null ? id : recording.title;
        progress = 0;
        message = "変換準備中";
        startedAtMs = Util.now();
        totalChunks = chunks.size();
        doneChunks = 0;
        recording.status = Models.RECORDING_TRANSCODING;
        recording.transcodeProgress = 0;
        recording.error = "";
        db.saveRecording(recording);
        log.info("バッチ変換開始: " + currentTitle + " chunks=" + chunks.size()
                + " bytes=" + Util.formatBytes(storage.chunkBytes(id)));

        File tmp = storage.newRecordingTempFile(id);
        //noinspection ResultOfMethodCallIgnored
        tmp.delete();
        final long startNs = System.nanoTime();
        Transcoder transcoder = new Transcoder(log, new Transcoder.Listener() {
            private int lastSaved = -1;

            @Override
            public void onProgress(int percent, String text) {
                progress = percent;
                message = text;
                int saved = percent / 5 * 5;
                if (saved != lastSaved) {
                    lastSaved = saved;
                    Models.Recording latest = db.findRecording(id);
                    if (latest != null) {
                        latest.transcodeProgress = percent;
                        db.saveRecording(latest);
                    }
                }
            }

            @Override
            public boolean isCancelled() {
                return cancelled || !running;
            }

            @Override
            public void checkpoint() {
                thermalPause();
            }
        });
        // Transcode one continuous TS. Feeding the per-minute chunk files
        // separately makes the MPEG-2 decoder stop at arbitrary PES/GOP
        // boundaries (the 19:00 recording stalled at 42 MB). Concatenating
        // first, deleting each original as it is copied, keeps disk use flat.
        if (!(chunks.size() == 1 && "chunk_00000_merged.ts".equals(chunks.get(0).getName()))) {
        message = "チャンク結合中";
        progress = 1;
        File merged = new File(storage.stagingDir(id), "chunk_00000_merged.ts");
        File mergedDone = new File(merged.getParentFile(), merged.getName() + ".done");
        //noinspection ResultOfMethodCallIgnored
        merged.delete();
        //noinspection ResultOfMethodCallIgnored
        mergedDone.delete();
        try {
            OutputStream out = new BufferedOutputStream(new FileOutputStream(merged), 1 << 20);
            try {
                byte[] buffer = new byte[1 << 20];
                for (File chunk : chunks) {
                    InputStream in = new BufferedInputStream(new FileInputStream(chunk), 1 << 20);
                    try {
                        int n;
                        while ((n = in.read(buffer)) > 0) {
                            if (cancelled || !running) throw new IOException("変換がキャンセルされました");
                            out.write(buffer, 0, n);
                        }
                    } finally {
                        in.close();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    chunk.delete();
                    //noinspection ResultOfMethodCallIgnored
                    new File(chunk.getParentFile(), chunk.getName() + ".done").delete();
                    doneChunks++;
                    message = "チャンク結合中 " + doneChunks + "/" + totalChunks;
                }
            } finally {
                out.close();
            }
            //noinspection ResultOfMethodCallIgnored
            mergedDone.createNewFile();
            doneChunks = totalChunks;
            chunks = Collections.singletonList(merged);
        } catch (IOException e) {
            Models.Recording latest = db.findRecording(id);
            if (latest == null) latest = recording;
            latest.status = Models.RECORDING_FAILED;
            latest.error = "チャンク結合失敗: " + e.getMessage();
            db.saveRecording(latest);
            log.error(latest.error);
            message = latest.error;
            active = false;
            if (listener != null) listener.onTranscodeFinished(latest, false, latest.error);
            return;
        }
        } else {
            doneChunks = totalChunks;
        }

        activeTranscoder = transcoder;
        Transcoder.Result result;
        try {
            result = transcoder.transcode(chunks, tmp);
        } finally {
            activeTranscoder = null;
        }
        if (!result.ok) {
            Models.Recording latest = db.findRecording(id);
            if (latest == null) latest = recording;
            latest.status = Models.RECORDING_FAILED;
            String friendly = friendlyTranscodeError(result.error);
            latest.error = friendly;
            latest.transcodeProgress = progress;
            db.saveRecording(latest);
            db.addEvent("transcode_failed", id, recording.reservationId, result.error);
            log.error("バッチ変換失敗: " + result.error);
            message = "変換失敗: " + friendly;
            active = false;
            if (listener != null) listener.onTranscodeFinished(latest, false, friendly);
            return;
        }

        File finalFile = storage.newRecordingFile(id);
        //noinspection ResultOfMethodCallIgnored
        finalFile.delete();
        if (!tmp.renameTo(finalFile)) {
            try {
                Util.copy(tmp, finalFile);
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            } catch (Exception e) {
                Models.Recording latest = db.findRecording(id);
                if (latest == null) latest = recording;
                latest.status = Models.RECORDING_FAILED;
                latest.error = "MP4のrenameに失敗: " + e.getMessage();
                db.saveRecording(latest);
                message = latest.error;
                active = false;
                if (listener != null) listener.onTranscodeFinished(latest, false, latest.error);
                return;
            }
        }

        message = "サムネイル/SHA-256作成中";
        progress = 96;
        File thumb = createThumbnail(finalFile, id);
        String sha = "";
        try {
            sha = Util.sha256File(finalFile);
        } catch (Exception e) {
            log.warn("SHA-256計算失敗: " + e.getMessage());
        }
        progress = 99;

        Models.Recording latest = db.findRecording(id);
        if (latest == null) latest = recording;
        latest.path = finalFile.getAbsolutePath();
        latest.sizeBytes = finalFile.length();
        latest.durationMs = result.durationMs;
        latest.sha256 = sha;
        latest.thumbnailPath = thumb != null ? thumb.getAbsolutePath() : "";
        latest.videoCodec = result.videoCodec;
        latest.audioCodec = result.audioCodec;
        latest.width = result.width;
        latest.height = result.height;
        latest.fps = result.fps;
        latest.bitrate = result.bitrate;
        latest.status = wasPartial ? Models.RECORDING_PARTIAL : Models.RECORDING_COMPLETED;
        latest.completedAt = Util.now();
        latest.transcodeProgress = 100;
        latest.error = "";
        latest.moveState = Models.MOVE_AVAILABLE;
        db.saveRecording(latest);
        db.addEvent("transcode_completed", id, recording.reservationId,
                "変換完了: " + Util.formatBytes(latest.sizeBytes));
        Util.deleteRecursive(new File(storage.stagingRoot(), id));
        long elapsedSec = (System.nanoTime() - startNs) / 1000000000L;
        log.info("バッチ変換完了: " + latest.title + " " + Util.formatBytes(latest.sizeBytes)
                + " in " + elapsedSec + "s");
        progress = 100;
        message = "変換完了";
        active = false;
        if (listener != null) listener.onTranscodeFinished(latest, true, "変換完了");
    }

    private void thermalPause() {
        double temp = Util.readCpuTemperatureC();
        if (temp <= 80) {
            return;
        }
        log.warn("温度が高いため変換を一時停止: " + temp + "C");
        message = "熱保護のため一時停止 (" + String.format(java.util.Locale.US, "%.0f", temp) + "C)";
        while (running && !cancelled) {
            try {
                Thread.sleep(30000);
            } catch (InterruptedException ignored) {
            }
            temp = Util.readCpuTemperatureC();
            if (temp > 0 && temp < 70) {
                log.info("温度が下がったため変換を再開: " + temp + "C");
                message = "変換再開";
                return;
            }
        }
    }

    private File createThumbnail(File mp4, String id) {
        return Thumbnails.create(mp4, storage.thumbnailFile(id), log);
    }
}
