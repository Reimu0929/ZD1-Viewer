package com.hakurei.zd1dvr;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

final class EventLog {
    private static final String TAG = "ZD1DVR";
    private static final int MAX_LINES = 500;
    private static final long MAX_FILE_BYTES = 2L * 1024L * 1024L;

    static final class Line {
        final long at;
        final String level;
        final String message;

        Line(long at, String level, String message) {
            this.at = at;
            this.level = level;
            this.message = message;
        }

        JSONObject toJson() throws Exception {
            JSONObject object = new JSONObject();
            object.put("at", at);
            object.put("level", level);
            object.put("message", message);
            return object;
        }
    }

    private final ArrayDeque<Line> lines = new ArrayDeque<Line>();
    private final File file;
    private final SimpleDateFormat fileFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.JAPAN);

    EventLog(File directory) {
        if (directory != null && !directory.exists()) {
            //noinspection ResultOfMethodCallIgnored
            directory.mkdirs();
        }
        this.file = directory == null ? null : new File(directory, "dvr.log");
    }

    synchronized void add(String level, String message) {
        String safe = Util.maskSecrets(message == null ? "" : message);
        Line line = new Line(Util.now(), level == null ? "INFO" : level, safe);
        lines.addLast(line);
        while (lines.size() > MAX_LINES) {
            lines.removeFirst();
        }
        if ("ERROR".equals(line.level)) {
            Log.e(TAG, safe);
        } else if ("WARN".equals(line.level)) {
            Log.w(TAG, safe);
        } else {
            Log.i(TAG, safe);
        }
        appendToFile(line);
    }

    void info(String message) {
        add("INFO", message);
    }

    /**
     * Verbose diagnostics that should not fill the in-app log or the log file.
     * Visible only through adb logcat (tag ZD1DVR).
     */
    void debug(String message) {
        String safe = Util.maskSecrets(message == null ? "" : message);
        Log.d(TAG, safe);
    }

    void warn(String message) {
        add("WARN", message);
    }

    void error(String message) {
        add("ERROR", message);
    }

    private void appendToFile(Line line) {
        if (file == null) return;
        try {
            if (file.exists() && file.length() > MAX_FILE_BYTES) {
                File old = new File(file.getParentFile(), "dvr.log.1");
                //noinspection ResultOfMethodCallIgnored
                old.delete();
                //noinspection ResultOfMethodCallIgnored
                file.renameTo(old);
            }
            String text = fileFormat.format(new Date(line.at)) + " [" + line.level + "] " + line.message + "\n";
            FileOutputStream out = new FileOutputStream(file, true);
            try {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            } finally {
                out.close();
            }
        } catch (IOException ignored) {
        }
    }

    synchronized String tailText(int count) {
        int n = Math.max(1, Math.min(count, lines.size()));
        StringBuilder sb = new StringBuilder();
        int skip = lines.size() - n;
        int i = 0;
        for (Line line : lines) {
            if (i++ < skip) continue;
            sb.append(Util.dateTime(line.at)).append(" [").append(line.level).append("] ")
                    .append(line.message).append('\n');
        }
        return sb.toString();
    }

    synchronized JSONArray tailJson(int count) {
        JSONArray array = new JSONArray();
        int n = Math.max(1, Math.min(count, lines.size()));
        int skip = lines.size() - n;
        int i = 0;
        for (Line line : lines) {
            if (i++ < skip) continue;
            try {
                array.put(line.toJson());
            } catch (Exception ignored) {
            }
        }
        return array;
    }

    synchronized void clear() {
        lines.clear();
    }
}
