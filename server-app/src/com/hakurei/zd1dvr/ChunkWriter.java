package com.hakurei.zd1dvr;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

final class ChunkWriter {
    interface Listener {
        void onChunkClosed(String recordingId, File chunk);
    }

    private final StorageManager storage;
    private final EventLog log;
    private final String recordingId;
    private final Listener listener;
    private final long chunkMillis;
    private final List<File> closed = new ArrayList<File>();

    private File dir;
    private File current;
    private FileOutputStream out;
    private long openedAt;
    private int index;
    private long totalBytes;
    private int closedCount;

    ChunkWriter(StorageManager storage, EventLog log, String recordingId, long chunkMillis, Listener listener) {
        this.storage = storage;
        this.log = log;
        this.recordingId = recordingId;
        this.chunkMillis = chunkMillis;
        this.listener = listener;
    }

    synchronized void write(byte[] data, int offset, int length) throws IOException {
        if (length <= 0) return;
        if (out == null) {
            openNext();
        }
        long now = Util.now();
        if (now - openedAt >= chunkMillis) {
            closeCurrent();
            openNext();
        }
        out.write(data, offset, length);
        totalBytes += length;
    }

    synchronized void close() {
        closeCurrent();
    }

    synchronized long totalBytes() {
        return totalBytes;
    }

    synchronized int closedCount() {
        return closedCount;
    }

    synchronized List<File> closedChunks() {
        return new ArrayList<File>(closed);
    }

    synchronized File currentFile() {
        return current;
    }

    synchronized long currentBytes() {
        try {
            return current != null && current.isFile() ? current.length() : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    private void openNext() throws IOException {
        if (dir == null) {
            dir = storage.stagingDir(recordingId);
        }
        index++;
        String name = String.format(java.util.Locale.US, "chunk_%05d.ts", index);
        current = new File(dir, name);
        out = new FileOutputStream(current, false);
        openedAt = Util.now();
    }

    private void closeCurrent() {
        if (out == null || current == null) {
            return;
        }
        try {
            out.flush();
        } catch (Exception ignored) {
        }
        try {
            out.getFD().sync();
        } catch (Exception ignored) {
        }
        Util.closeQuietly(out);
        out = null;
        try {
            File done = new File(current.getParentFile(), current.getName() + ".done");
            FileOutputStream marker = new FileOutputStream(done);
            marker.write(new byte[0]);
            marker.close();
        } catch (Exception e) {
            log.warn("チャンク完了マーカー作成失敗: " + e.getMessage());
        }
        closed.add(current);
        closedCount++;
        log.info("TSチャンク完了: " + current.getName() + " " + Util.formatBytes(current.length()));
        if (listener != null) {
            listener.onChunkClosed(recordingId, current);
        }
        current = null;
    }
}
