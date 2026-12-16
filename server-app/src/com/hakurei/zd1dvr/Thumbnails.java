package com.hakurei.zd1dvr;

import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.media.MediaMetadataRetriever;

import java.io.File;
import java.io.FileOutputStream;

/** Generates a representative JPEG thumbnail from a finished MP4. */
final class Thumbnails {
    private Thumbnails() {
    }

    static File create(File mp4, File out, EventLog log) {
        if (mp4 == null || !mp4.isFile() || mp4.length() <= 0) return null;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(mp4.getAbsolutePath());
            long durationMs = Util.parseLong(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0);
            long[] times = {
                    Math.max(0, durationMs * 25 / 100),
                    Math.max(0, durationMs / 10),
                    Math.max(0, durationMs / 2),
                    10000
            };
            Bitmap bitmap = null;
            for (long at : times) {
                if (durationMs > 0 && at >= durationMs) continue;
                bitmap = retriever.getFrameAtTime(at * 1000L,
                        MediaMetadataRetriever.OPTION_CLOSEST);
                if (bitmap != null) break;
            }
            if (bitmap == null) {
                bitmap = retriever.getFrameAtTime();
            }
            if (bitmap == null) {
                return null;
            }
            int rotation = Util.parseInt(
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0);
            if (rotation == 90 || rotation == 270) {
                Matrix matrix = new Matrix();
                matrix.postRotate(rotation);
                Bitmap rotated = Bitmap.createBitmap(bitmap, 0, 0,
                        bitmap.getWidth(), bitmap.getHeight(), matrix, true);
                if (rotated != bitmap) {
                    bitmap.recycle();
                    bitmap = rotated;
                }
            }
            int width = bitmap.getWidth();
            int height = bitmap.getHeight();
            if (width > 320 && width > 0) {
                int targetHeight = Math.max(1, height * 320 / width);
                Bitmap scaled = Bitmap.createScaledBitmap(bitmap, 320, targetHeight, true);
                if (scaled != bitmap) {
                    bitmap.recycle();
                    bitmap = scaled;
                }
            }
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream stream = new FileOutputStream(out);
            try {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 82, stream);
            } finally {
                stream.close();
                bitmap.recycle();
            }
            return out;
        } catch (Exception e) {
            if (log != null) log.warn("サムネイル生成失敗: " + e.getMessage());
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }
}
