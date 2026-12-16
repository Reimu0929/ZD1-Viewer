package com.hakurei.zd1dvr;

import android.content.Context;
import android.os.StatFs;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

final class StorageManager {
    static final int MOVE_GRACE_HOURS = 24;
    private static final long MIN_FREE_BYTES = 1024L * 1024L * 1024L;
    private static final long RESERVE_BYTES = 1536L * 1024L * 1024L;

    private final File base;
    private final File recordingsDir;
    private final File stagingDir;
    private final File thumbsDir;
    private final File logosDir;
    private final File logsDir;
    private final File tlsDir;
    private final DvrDatabase db;
    private final Settings settings;
    private final EventLog log;

    StorageManager(Context context, DvrDatabase db, Settings settings, EventLog log) {
        this.base = context.getFilesDir();
        this.recordingsDir = new File(base, "recordings");
        this.stagingDir = new File(base, "staging");
        this.thumbsDir = new File(base, "thumbs");
        this.logosDir = new File(base, "logos");
        this.logsDir = new File(base, "logs");
        this.tlsDir = new File(base, "tls");
        this.db = db;
        this.settings = settings;
        this.log = log;
        ensureDir(recordingsDir);
        ensureDir(stagingDir);
        ensureDir(thumbsDir);
        ensureDir(logosDir);
        ensureDir(logsDir);
        ensureDir(tlsDir);
    }

    File recordingsDir() {
        return recordingsDir;
    }

    File stagingRoot() {
        return stagingDir;
    }

    File thumbsDir() {
        return thumbsDir;
    }

    File logosDir() {
        return logosDir;
    }

    File logsDir() {
        return logsDir;
    }

    File tlsDir() {
        return tlsDir;
    }

    File stagingDir(String recordingId) {
        File dir = new File(stagingDir, recordingId);
        ensureDir(dir);
        return dir;
    }

    List<File> chunkFiles(String recordingId) {
        return chunkFiles(recordingId, false);
    }

    List<File> doneChunkFiles(String recordingId) {
        return chunkFiles(recordingId, true);
    }

    private List<File> chunkFiles(String recordingId, boolean doneOnly) {
        File dir = new File(stagingDir, recordingId);
        File[] files = dir.listFiles();
        List<File> chunks = new ArrayList<File>();
        if (files == null) return chunks;
        for (File file : files) {
            if (!isChunk(file)) continue;
            if (doneOnly && !new File(file.getParentFile(), file.getName() + ".done").isFile()) {
                continue;
            }
            chunks.add(file);
        }
        Collections.sort(chunks, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareTo(b.getName());
            }
        });
        return chunks;
    }

    private static boolean isChunk(File file) {
        String name = file.getName();
        return name.startsWith("chunk_") && name.endsWith(".ts") && file.isFile();
    }

    static final class ChunkSummary {
        long bytes;
        boolean hasDone;
    }

    // Listing metadata needs neither ordered chunks nor two directory scans.
    ChunkSummary chunkSummary(String recordingId, boolean checkDone) {
        File dir = new File(stagingDir, recordingId);
        ChunkSummary summary = new ChunkSummary();
        File[] files = dir.listFiles();
        if (files == null) return summary;
        for (File file : files) {
            if (!isChunk(file)) continue;
            summary.bytes += file.length();
            if (checkDone && !summary.hasDone) {
                summary.hasDone = new File(dir, file.getName() + ".done").isFile();
            }
        }
        return summary;
    }

    long chunkBytes(String recordingId) {
        long total = 0;
        File dir = new File(stagingDir, recordingId);
        File[] files = dir.listFiles();
        if (files != null) {
            for (File file : files) {
                if (file.isFile() && file.getName().endsWith(".ts")) {
                    total += file.length();
                }
            }
        }
        return total;
    }

    void finalizeInterruptedChunks(String recordingId) {
        File dir = new File(stagingDir, recordingId);
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!isChunk(file)) continue;
            File done = new File(file.getParentFile(), file.getName() + ".done");
            if (done.isFile()) continue;
            try {
                long length = file.length();
                long aligned = length - (length % 188L);
                java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "rw");
                try {
                    if (aligned != length) raf.setLength(aligned);
                } finally {
                    raf.close();
                }
                java.io.FileOutputStream marker = new java.io.FileOutputStream(done);
                marker.close();
            } catch (Exception e) {
                log.warn("中断チャンクの確定に失敗: " + file.getName() + " / " + e.getMessage());
            }
        }
    }

    File newRecordingFile(String id) {
        return new File(recordingsDir, id + ".mp4");
    }

    File newRecordingTempFile(String id) {
        return new File(recordingsDir, id + ".mp4.tmp");
    }

    File thumbnailFile(String id) {
        return new File(thumbsDir, id + ".jpg");
    }

    long freeBytes() {
        try {
            StatFs stat = new StatFs(base.getAbsolutePath());
            return stat.getAvailableBytes();
        } catch (Exception e) {
            return 0;
        }
    }

    static final class Usage {
        long totalBytes;
        long freeBytes;
        long recordingsBytes;
        long mp4Bytes;
        long thumbnailBytes;
        long tsBytes;
    }

    Usage usage() {
        Usage usage = new Usage();
        try {
            StatFs stat = new StatFs(base.getAbsolutePath());
            usage.totalBytes = stat.getTotalBytes();
            usage.freeBytes = stat.getAvailableBytes();
        } catch (Exception ignored) {
        }
        File[] recordings = recordingsDir.listFiles();
        if (recordings != null) {
            for (File file : recordings) {
                if (!file.isFile()) continue;
                long length = file.length();
                String name = file.getName().toLowerCase(Locale.US);
                usage.recordingsBytes += length;
                if (name.endsWith(".mp4")) usage.mp4Bytes += length;
                if (isThumbnail(name)) usage.thumbnailBytes += length;
            }
        }
        File[] thumbs = thumbsDir.listFiles();
        if (thumbs != null) {
            for (File file : thumbs) {
                if (isThumbnail(file.getName().toLowerCase(Locale.US)) && file.isFile()) {
                    usage.thumbnailBytes += file.length();
                }
            }
        }
        File[] dirs = stagingDir.listFiles();
        if (dirs != null) {
            for (File dir : dirs) {
                if (!dir.isDirectory()) continue;
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File file : files) {
                        if (file.isFile()) usage.tsBytes += file.length();
                    }
                }
            }
        }
        return usage;
    }

    private static boolean isThumbnail(String name) {
        return name.endsWith(".jpg") || name.endsWith(".jpeg");
    }

    synchronized boolean canStartRecording() {
        long free = freeBytes();
        if (free >= RESERVE_BYTES) return true;
        log.warn("空き容量が少ないため古い録画を削除します: " + Util.formatBytes(free));
        enforceRetention(true);
        return freeBytes() >= MIN_FREE_BYTES;
    }

    synchronized void enforceRetention() {
        enforceRetention(false);
    }

    private synchronized void enforceRetention(boolean aggressive) {
        long now = Util.now();
        List<Models.Recording> recordings = db.listRecordings(false);
        long graceMs = MOVE_GRACE_HOURS * 60L * 60L * 1000L;
        for (Models.Recording r : recordings) {
            if (Models.RECORDING_RECORDING.equals(r.status) || Models.RECORDING_TRANSCODING.equals(r.status)) {
                continue;
            }
            if (Models.MOVE_MOVED.equals(r.moveState) && r.movedAt > 0 && now - r.movedAt > graceMs) {
                deleteFiles(r, "moved_grace_expired");
                continue;
            }
            boolean old = r.startAtUtc > 0 && now - r.startAtUtc > settings.retentionDays() * 86400000L;
            if (old) {
                deleteFiles(r, "retention_days");
            }
        }

        recordings = db.listRecordings(false);
        long limitBytes = aggressive ? 2L * 1024L * 1024L * 1024L : settings.retentionMaxBytes();
        long totalBytes = 0;
        long totalMs = 0;
        for (Models.Recording r : recordings) {
            if (isStored(r)) {
                totalBytes += r.sizeBytes;
                totalMs += Math.max(0, r.durationMs);
            }
        }
        long maxMs = settings.retentionMaxHours() * 3600L * 1000L;
        List<Models.Recording> candidates = new ArrayList<Models.Recording>();
        for (Models.Recording r : recordings) {
            if (isDeletable(r)) candidates.add(r);
        }
        Collections.sort(candidates, new Comparator<Models.Recording>() {
            @Override
            public int compare(Models.Recording a, Models.Recording b) {
                return Long.compare(a.startAtUtc, b.startAtUtc);
            }
        });
        for (Models.Recording r : candidates) {
            boolean overBytes = totalBytes > limitBytes;
            boolean overTime = totalMs > maxMs;
            boolean lowFree = freeBytes() < MIN_FREE_BYTES;
            if (!overBytes && !overTime && !lowFree) break;
            deleteFiles(r, lowFree ? "low_free_space" : overBytes ? "size_limit" : "time_limit");
            totalBytes -= r.sizeBytes;
            totalMs -= Math.max(0, r.durationMs);
        }
    }

    boolean deleteRecording(Models.Recording r, String reason) {
        if (r == null) return false;
        deleteFiles(r, reason);
        return true;
    }

    private synchronized void deleteFiles(Models.Recording r, String reason) {
        File file = new File(r.path);
        if (file.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            file.delete();
        }
        File thumb = new File(r.thumbnailPath);
        if (thumb.isFile()) {
            //noinspection ResultOfMethodCallIgnored
            thumb.delete();
        }
        File staging = new File(stagingDir, r.id);
        Util.deleteRecursive(staging);

        Models.Recording latest = db.findRecording(r.id);
        if (latest == null) return;
        latest.status = "deleted";
        latest.moveState = Models.MOVE_DELETED;
        latest.deletedAt = Util.now();
        latest.deleteReason = reason == null ? "" : reason;
        db.saveRecording(latest);
        db.addEvent("deleted", r.id, r.reservationId, "録画を削除: " + reason);
        // A deleted recording must also disappear from the reservation list.
        String reservationId = latest.reservationId == null ? "" : latest.reservationId;
        if (!reservationId.isEmpty()) {
            Models.Reservation reservation = db.findReservation(reservationId);
            if (reservation != null && !"scheduled".equals(reservation.status)) {
                db.deleteReservation(reservationId);
                log.info("録画削除に伴い予約を削除: " + reservation.title);
            }
        }
        log.warn("録画を削除しました: " + r.title + " (" + reason + ")");
    }

    private static boolean isStored(Models.Recording r) {
        return (Models.RECORDING_COMPLETED.equals(r.status) || Models.RECORDING_PARTIAL.equals(r.status))
                && r.sizeBytes > 0;
    }

    private static boolean isDeletable(Models.Recording r) {
        if (!isStored(r)) return false;
        // Never evict a recording the user is currently downloading.
        return Models.MOVE_AVAILABLE.equals(r.moveState) || Models.MOVE_MOVED.equals(r.moveState);
    }

    void cleanOrphanStaging(List<Models.Recording> recordings) {
        File[] dirs = stagingDir.listFiles();
        if (dirs == null) return;
        for (File dir : dirs) {
            if (!dir.isDirectory()) continue;
            boolean known = false;
            Models.Recording match = null;
            for (Models.Recording r : recordings) {
                if (r.id.equals(dir.getName())) {
                    known = true;
                    match = r;
                    break;
                }
            }
            if (!known) {
                Util.deleteRecursive(dir);
                log.warn("孤立したTSチャンクを削除: " + dir.getName());
            } else if (match != null
                    && (Models.RECORDING_COMPLETED.equals(match.status)
                    || Models.RECORDING_PARTIAL.equals(match.status))
                    && match.path != null && !match.path.isEmpty()) {
                Util.deleteRecursive(dir);
                log.info("変換済みの残存TSチャンクを削除: " + dir.getName());
            }
        }
    }

    private static void ensureDir(File dir) {
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
    }
}
