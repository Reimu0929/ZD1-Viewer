package com.hakurei.zd1dvr;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

final class DvrDatabase extends SQLiteOpenHelper {
    private static final String DB_NAME = "zd1dvr.db";
    private static final int DB_VERSION = 2;

    DvrDatabase(Context context) {
        super(context.getApplicationContext(), DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE channels (" +
                "name TEXT PRIMARY KEY," +
                "frequency_hz INTEGER NOT NULL DEFAULT 0," +
                "network_id INTEGER NOT NULL DEFAULT 0," +
                "transport_stream_id INTEGER NOT NULL DEFAULT 0," +
                "last_scanned_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE services (" +
                "id TEXT PRIMARY KEY," +
                "channel_name TEXT NOT NULL DEFAULT ''," +
                "service_id INTEGER NOT NULL DEFAULT 0," +
                "name TEXT NOT NULL DEFAULT ''," +
                "provider TEXT NOT NULL DEFAULT ''," +
                "type INTEGER NOT NULL DEFAULT 0," +
                "partial INTEGER NOT NULL DEFAULT 0," +
                "default_flag INTEGER NOT NULL DEFAULT 0," +
                "available INTEGER NOT NULL DEFAULT 1," +
                "last_scanned_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE reservations (" +
                "id TEXT PRIMARY KEY," +
                "service_id TEXT NOT NULL DEFAULT ''," +
                "start_at INTEGER NOT NULL DEFAULT 0," +
                "duration_sec INTEGER NOT NULL DEFAULT 0," +
                "margin_before_sec INTEGER NOT NULL DEFAULT 0," +
                "margin_after_sec INTEGER NOT NULL DEFAULT 0," +
                "title TEXT NOT NULL DEFAULT ''," +
                "status TEXT NOT NULL DEFAULT 'scheduled'," +
                "retry_count INTEGER NOT NULL DEFAULT 0," +
                "last_error TEXT NOT NULL DEFAULT ''," +
                "created_at INTEGER NOT NULL DEFAULT 0," +
                "updated_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE recordings (" +
                "id TEXT PRIMARY KEY," +
                "reservation_id TEXT NOT NULL DEFAULT ''," +
                "service_id TEXT NOT NULL DEFAULT ''," +
                "title TEXT NOT NULL DEFAULT ''," +
                "start_at INTEGER NOT NULL DEFAULT 0," +
                "end_at INTEGER NOT NULL DEFAULT 0," +
                "duration_ms INTEGER NOT NULL DEFAULT 0," +
                "size_bytes INTEGER NOT NULL DEFAULT 0," +
                "path TEXT NOT NULL DEFAULT ''," +
                "sha256 TEXT NOT NULL DEFAULT ''," +
                "status TEXT NOT NULL DEFAULT 'recording'," +
                "move_state TEXT NOT NULL DEFAULT 'available'," +
                "video_codec TEXT NOT NULL DEFAULT ''," +
                "audio_codec TEXT NOT NULL DEFAULT ''," +
                "width INTEGER NOT NULL DEFAULT 0," +
                "height INTEGER NOT NULL DEFAULT 0," +
                "fps REAL NOT NULL DEFAULT 0," +
                "bitrate INTEGER NOT NULL DEFAULT 0," +
                "thumbnail_path TEXT NOT NULL DEFAULT ''," +
                "copy_control INTEGER NOT NULL DEFAULT 2," +
                "created_at INTEGER NOT NULL DEFAULT 0," +
                "completed_at INTEGER NOT NULL DEFAULT 0," +
                "downloaded_at INTEGER NOT NULL DEFAULT 0," +
                "moved_at INTEGER NOT NULL DEFAULT 0," +
                "deleted_at INTEGER NOT NULL DEFAULT 0," +
                "delete_reason TEXT NOT NULL DEFAULT ''," +
                "transcode_progress INTEGER NOT NULL DEFAULT 0," +
                "error TEXT NOT NULL DEFAULT ''," +
                "frequency_hz INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE chapters (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "recording_id TEXT NOT NULL," +
                "start_ms INTEGER NOT NULL DEFAULT 0," +
                "end_ms INTEGER NOT NULL DEFAULT 0," +
                "title TEXT NOT NULL DEFAULT ''," +
                "type TEXT NOT NULL DEFAULT 'manual'," +
                "source TEXT NOT NULL DEFAULT 'manual'," +
                "created_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE auth (" +
                "id INTEGER PRIMARY KEY CHECK (id = 1)," +
                "password_hash TEXT NOT NULL," +
                "salt TEXT NOT NULL," +
                "iterations INTEGER NOT NULL," +
                "created_at INTEGER NOT NULL," +
                "updated_at INTEGER NOT NULL," +
                "last_login_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE TABLE sessions (" +
                "id TEXT PRIMARY KEY," +
                "token_hash TEXT NOT NULL," +
                "csrf_token TEXT NOT NULL," +
                "created_at INTEGER NOT NULL," +
                "expires_at INTEGER NOT NULL," +
                "last_seen_at INTEGER NOT NULL," +
                "user_agent TEXT NOT NULL DEFAULT ''," +
                "revoked_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX idx_sessions_hash ON sessions(token_hash)");
        db.execSQL("CREATE TABLE download_tickets (" +
                "id TEXT PRIMARY KEY," +
                "recording_id TEXT NOT NULL," +
                "token_hash TEXT NOT NULL," +
                "session_id TEXT NOT NULL," +
                "created_at INTEGER NOT NULL," +
                "expires_at INTEGER NOT NULL," +
                "used_at INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX idx_tickets_hash ON download_tickets(token_hash)");
        db.execSQL("CREATE TABLE events (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT," +
                "type TEXT NOT NULL DEFAULT ''," +
                "recording_id TEXT NOT NULL DEFAULT ''," +
                "reservation_id TEXT NOT NULL DEFAULT ''," +
                "message TEXT NOT NULL DEFAULT ''," +
                "created_at INTEGER NOT NULL DEFAULT 0)");
        createProgramsTable(db);
        db.execSQL("CREATE TABLE settings (key TEXT PRIMARY KEY, value TEXT NOT NULL DEFAULT '')");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            createProgramsTable(db);
        }
    }

    @Override
    public void onOpen(SQLiteDatabase db) {
        super.onOpen(db);
        if (db.isReadOnly()) return;
        // Additive indexes only. Existing v2 databases can also be reopened
        // by the previous APK without a schema downgrade.
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_recordings_reservation_start "
                + "ON recordings(reservation_id, start_at DESC)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_reservations_status_start "
                + "ON reservations(status, start_at)");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_programs_service_start "
                + "ON programs(service_id, start_at)");
    }

    private static void createProgramsTable(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS programs (" +
                "service_id TEXT NOT NULL," +
                "event_id INTEGER NOT NULL DEFAULT 0," +
                "start_at INTEGER NOT NULL DEFAULT 0," +
                "duration_sec INTEGER NOT NULL DEFAULT 0," +
                "title TEXT NOT NULL DEFAULT ''," +
                "description TEXT NOT NULL DEFAULT ''," +
                "genre TEXT NOT NULL DEFAULT ''," +
                "free_ca INTEGER NOT NULL DEFAULT 0," +
                "updated_at INTEGER NOT NULL DEFAULT 0," +
                "PRIMARY KEY (service_id, event_id, start_at))");
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_programs_start ON programs(start_at)");
    }

    // ---- channels / services ----

    void replaceScan(List<Models.Channel> channels, List<Models.Service> services, String defaultServiceId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            db.delete("channels", null, null);
            db.delete("services", null, null);
            for (Models.Channel channel : channels) {
                ContentValues values = new ContentValues();
                values.put("name", channel.name);
                values.put("frequency_hz", channel.frequencyHz);
                values.put("network_id", channel.networkId);
                values.put("transport_stream_id", channel.transportStreamId);
                values.put("last_scanned_at", channel.lastScannedAt);
                db.insertWithOnConflict("channels", null, values, SQLiteDatabase.CONFLICT_REPLACE);
            }
            for (Models.Service service : services) {
                ContentValues values = new ContentValues();
                values.put("id", service.id);
                values.put("channel_name", service.channelName);
                values.put("service_id", service.serviceId);
                values.put("name", service.name);
                values.put("provider", service.provider);
                values.put("type", service.type);
                values.put("partial", service.partial ? 1 : 0);
                values.put("default_flag", service.defaultFlag ? 1 : 0);
                values.put("available", service.available ? 1 : 0);
                values.put("last_scanned_at", service.lastScannedAt);
                db.insertWithOnConflict("services", null, values, SQLiteDatabase.CONFLICT_REPLACE);
            }
            if (defaultServiceId != null && !defaultServiceId.isEmpty()) {
                ContentValues values = new ContentValues();
                values.put("default_flag", 1);
                db.update("services", values, "id=?", new String[]{defaultServiceId});
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    List<Models.Channel> listChannels() {
        List<Models.Channel> out = new ArrayList<Models.Channel>();
        Cursor cursor = getReadableDatabase().query("channels", null, null, null, null, null, "frequency_hz");
        try {
            while (cursor.moveToNext()) {
                Models.Channel channel = new Models.Channel();
                channel.name = str(cursor, "name");
                channel.frequencyHz = num(cursor, "frequency_hz");
                channel.networkId = (int) num(cursor, "network_id");
                channel.transportStreamId = (int) num(cursor, "transport_stream_id");
                channel.lastScannedAt = num(cursor, "last_scanned_at");
                out.add(channel);
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    List<Models.Service> listServices() {
        List<Models.Service> out = new ArrayList<Models.Service>();
        Cursor cursor = getReadableDatabase().query("services", null, null, null, null, null,
                "default_flag DESC, service_id");
        try {
            while (cursor.moveToNext()) {
                Models.Service service = readService(cursor);
                out.add(service);
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    Models.Service findService(String id) {
        Cursor cursor = getReadableDatabase().query("services", null, "id=?",
                new String[]{id == null ? "" : id}, null, null, null);
        try {
            return cursor.moveToFirst() ? readService(cursor) : null;
        } finally {
            cursor.close();
        }
    }

    Models.Service findDefaultService() {
        Cursor cursor = getReadableDatabase().query("services", null, "default_flag=1",
                null, null, null, "service_id");
        try {
            if (cursor.moveToFirst()) {
                return readService(cursor);
            }
        } finally {
            cursor.close();
        }
        List<Models.Service> services = listServices();
        return services.isEmpty() ? null : services.get(0);
    }

    void setDefaultService(String id) {
        SQLiteDatabase db = getWritableDatabase();
        ContentValues clear = new ContentValues();
        clear.put("default_flag", 0);
        db.update("services", clear, null, null);
        ContentValues set = new ContentValues();
        set.put("default_flag", 1);
        db.update("services", set, "id=?", new String[]{id});
    }

    private Models.Service readService(Cursor cursor) {
        Models.Service service = new Models.Service();
        service.id = str(cursor, "id");
        service.channelName = str(cursor, "channel_name");
        service.serviceId = (int) num(cursor, "service_id");
        service.name = str(cursor, "name");
        service.provider = str(cursor, "provider");
        service.type = (int) num(cursor, "type");
        service.partial = num(cursor, "partial") != 0;
        service.defaultFlag = num(cursor, "default_flag") != 0;
        service.available = num(cursor, "available") != 0;
        service.lastScannedAt = num(cursor, "last_scanned_at");
        return service;
    }

    // ---- recordings ----

    void saveRecording(Models.Recording r) {
        ContentValues v = new ContentValues();
        v.put("id", r.id);
        v.put("reservation_id", r.reservationId);
        v.put("service_id", r.serviceId);
        v.put("title", r.title);
        v.put("start_at", r.startAtUtc);
        v.put("end_at", r.endAtUtc);
        v.put("duration_ms", r.durationMs);
        v.put("size_bytes", r.sizeBytes);
        v.put("path", r.path);
        v.put("sha256", r.sha256);
        v.put("status", r.status);
        v.put("move_state", r.moveState);
        v.put("video_codec", r.videoCodec);
        v.put("audio_codec", r.audioCodec);
        v.put("width", r.width);
        v.put("height", r.height);
        v.put("fps", r.fps);
        v.put("bitrate", r.bitrate);
        v.put("thumbnail_path", r.thumbnailPath);
        v.put("copy_control", r.copyControl);
        v.put("created_at", r.createdAt);
        v.put("completed_at", r.completedAt);
        v.put("downloaded_at", r.downloadedAt);
        v.put("moved_at", r.movedAt);
        v.put("deleted_at", r.deletedAt);
        v.put("delete_reason", r.deleteReason);
        v.put("transcode_progress", r.transcodeProgress);
        v.put("error", r.error);
        v.put("frequency_hz", r.frequencyHz);
        getWritableDatabase().insertWithOnConflict("recordings", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    void updateRecordingFields(String id, ContentValues values) {
        getWritableDatabase().update("recordings", values, "id=?", new String[]{id});
    }

    Models.Recording findRecording(String id) {
        Cursor cursor = getReadableDatabase().query("recordings", null, "id=?",
                new String[]{id == null ? "" : id}, null, null, null);
        try {
            return cursor.moveToFirst() ? readRecording(cursor) : null;
        } finally {
            cursor.close();
        }
    }

    int countRecordings() {
        try (Cursor cursor = getReadableDatabase().rawQuery(
                "SELECT COUNT(*) FROM recordings WHERE status<>'deleted'", null)) {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        }
    }

    // List projections are separate from the mutable rows used by the worker.
    static final class RecordingRow {
        final Models.Recording recording;
        final String serviceName;
        final Long scheduledStart;
        final long scheduledDurationSec;

        RecordingRow(Models.Recording recording, String serviceName, Long scheduledStart,
                     long scheduledDurationSec) {
            this.recording = recording;
            this.serviceName = serviceName;
            this.scheduledStart = scheduledStart;
            this.scheduledDurationSec = scheduledDurationSec;
        }
    }

    List<RecordingRow> listRecordingRows(boolean includeDeleted) {
        String sql = "SELECT r.*, COALESCE(s.name, '') AS service_name,"
                + " v.start_at AS scheduled_start, v.duration_sec AS scheduled_duration"
                + " FROM recordings r LEFT JOIN services s ON s.id=r.service_id"
                + " LEFT JOIN reservations v ON v.id=r.reservation_id AND r.reservation_id<>''"
                + (includeDeleted ? "" : " WHERE r.status<>'deleted'")
                + " ORDER BY r.start_at DESC";
        List<RecordingRow> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, null)) {
            int start = cursor.getColumnIndexOrThrow("scheduled_start");
            while (cursor.moveToNext()) {
                rows.add(new RecordingRow(readRecording(cursor), str(cursor, "service_name"),
                        cursor.isNull(start) ? null : cursor.getLong(start),
                        num(cursor, "scheduled_duration")));
            }
        }
        return rows;
    }

    List<Models.Recording> listRecordings(boolean includeDeleted) {
        List<Models.Recording> out = new ArrayList<Models.Recording>();
        String selection = includeDeleted ? null : "status<>'deleted'";
        Cursor cursor = getReadableDatabase().query("recordings", null, selection, null,
                null, null, "start_at DESC");
        try {
            while (cursor.moveToNext()) {
                out.add(readRecording(cursor));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    List<Models.Recording> listRecordingsByStatus(String status) {
        List<Models.Recording> out = new ArrayList<Models.Recording>();
        Cursor cursor = getReadableDatabase().query("recordings", null, "status=?",
                new String[]{status}, null, null, "start_at");
        try {
            while (cursor.moveToNext()) {
                out.add(readRecording(cursor));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    Models.Recording findLatestRecording() {
        Cursor cursor = getReadableDatabase().query("recordings", null, null, null,
                null, null, "start_at DESC", "1");
        try {
            return cursor.moveToFirst() ? readRecording(cursor) : null;
        } finally {
            cursor.close();
        }
    }

    void deleteRecordingRow(String id) {
        getWritableDatabase().delete("recordings", "id=?", new String[]{id});
        getWritableDatabase().delete("chapters", "recording_id=?", new String[]{id});
        getWritableDatabase().delete("download_tickets", "recording_id=?", new String[]{id});
    }

    private Models.Recording readRecording(Cursor cursor) {
        Models.Recording r = new Models.Recording();
        r.id = str(cursor, "id");
        r.reservationId = str(cursor, "reservation_id");
        r.serviceId = str(cursor, "service_id");
        r.title = str(cursor, "title");
        r.startAtUtc = num(cursor, "start_at");
        r.endAtUtc = num(cursor, "end_at");
        r.durationMs = num(cursor, "duration_ms");
        r.sizeBytes = num(cursor, "size_bytes");
        r.path = str(cursor, "path");
        r.sha256 = str(cursor, "sha256");
        r.status = str(cursor, "status");
        r.moveState = str(cursor, "move_state");
        r.videoCodec = str(cursor, "video_codec");
        r.audioCodec = str(cursor, "audio_codec");
        r.width = (int) num(cursor, "width");
        r.height = (int) num(cursor, "height");
        r.fps = cursor.getDouble(cursor.getColumnIndexOrThrow("fps"));
        r.bitrate = (int) num(cursor, "bitrate");
        r.thumbnailPath = str(cursor, "thumbnail_path");
        r.copyControl = (int) num(cursor, "copy_control");
        r.createdAt = num(cursor, "created_at");
        r.completedAt = num(cursor, "completed_at");
        r.downloadedAt = num(cursor, "downloaded_at");
        r.movedAt = num(cursor, "moved_at");
        r.deletedAt = num(cursor, "deleted_at");
        r.deleteReason = str(cursor, "delete_reason");
        r.transcodeProgress = (int) num(cursor, "transcode_progress");
        r.error = str(cursor, "error");
        r.frequencyHz = num(cursor, "frequency_hz");
        return r;
    }

    // ---- chapters ----

    List<Models.Chapter> listChapters(String recordingId) {
        List<Models.Chapter> out = new ArrayList<Models.Chapter>();
        Cursor cursor = getReadableDatabase().query("chapters", null, "recording_id=?",
                new String[]{recordingId}, null, null, "start_ms");
        try {
            while (cursor.moveToNext()) {
                Models.Chapter c = new Models.Chapter();
                c.id = num(cursor, "id");
                c.recordingId = str(cursor, "recording_id");
                c.startMs = num(cursor, "start_ms");
                c.endMs = num(cursor, "end_ms");
                c.title = str(cursor, "title");
                c.type = str(cursor, "type");
                c.source = str(cursor, "source");
                c.createdAt = num(cursor, "created_at");
                out.add(c);
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    Models.Chapter findChapter(String recordingId, long id) {
        Cursor cursor = getReadableDatabase().query("chapters", null, "recording_id=? AND id=?",
                new String[]{recordingId, String.valueOf(id)}, null, null, null);
        try {
            if (!cursor.moveToFirst()) return null;
            Models.Chapter c = new Models.Chapter();
            c.id = num(cursor, "id");
            c.recordingId = str(cursor, "recording_id");
            c.startMs = num(cursor, "start_ms");
            c.endMs = num(cursor, "end_ms");
            c.title = str(cursor, "title");
            c.type = str(cursor, "type");
            c.source = str(cursor, "source");
            c.createdAt = num(cursor, "created_at");
            return c;
        } finally {
            cursor.close();
        }
    }

    long insertChapter(Models.Chapter c) {
        ContentValues v = new ContentValues();
        v.put("recording_id", c.recordingId);
        v.put("start_ms", c.startMs);
        v.put("end_ms", c.endMs);
        v.put("title", c.title);
        v.put("type", c.type);
        v.put("source", c.source);
        v.put("created_at", c.createdAt);
        return getWritableDatabase().insert("chapters", null, v);
    }

    void updateChapter(Models.Chapter c) {
        ContentValues v = new ContentValues();
        v.put("start_ms", c.startMs);
        v.put("end_ms", c.endMs);
        v.put("title", c.title);
        v.put("type", c.type);
        v.put("source", c.source);
        getWritableDatabase().update("chapters", v, "recording_id=? AND id=?",
                new String[]{c.recordingId, String.valueOf(c.id)});
    }

    void deleteChapter(String recordingId, long id) {
        getWritableDatabase().delete("chapters", "recording_id=? AND id=?",
                new String[]{recordingId, String.valueOf(id)});
    }

    // ---- reservations ----

    // The parts cover one continuous interval on the single tuner. Check it
    // once and publish the whole group together, or leave the DB unchanged.
    Models.Reservation insertReservations(List<Models.Reservation> parts) {
        Models.Reservation first = parts.get(0);
        Models.Reservation last = parts.get(parts.size() - 1);
        long end = last.startAtUtc + last.durationSec * 1000L;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String selection = "status NOT IN ('canceled','failed','missed')"
                    + " AND start_at < CAST(? AS INTEGER)"
                    + " AND start_at + duration_sec * 1000 > CAST(? AS INTEGER)";
            String[] args = {String.valueOf(end), String.valueOf(first.startAtUtc)};
            try (Cursor cursor = db.query("reservations", null, selection, args,
                    null, null, "start_at", "1")) {
                if (cursor.moveToFirst()) return readReservation(cursor);
            }
            for (Models.Reservation part : parts) {
                db.insertOrThrow("reservations", null, reservationValues(part));
            }
            db.setTransactionSuccessful();
            return null;
        } finally {
            db.endTransaction();
        }
    }

    private static ContentValues reservationValues(Models.Reservation r) {
        ContentValues v = new ContentValues();
        v.put("id", r.id);
        v.put("service_id", r.serviceId);
        v.put("start_at", r.startAtUtc);
        v.put("duration_sec", r.durationSec);
        v.put("margin_before_sec", r.marginBeforeSec);
        v.put("margin_after_sec", r.marginAfterSec);
        v.put("title", r.title);
        v.put("status", r.status);
        v.put("retry_count", r.retryCount);
        v.put("last_error", r.lastError);
        v.put("created_at", r.createdAt);
        v.put("updated_at", r.updatedAt);
        return v;
    }

    Models.Reservation findReservation(String id) {
        Cursor cursor = getReadableDatabase().query("reservations", null, "id=?",
                new String[]{id == null ? "" : id}, null, null, null);
        try {
            return cursor.moveToFirst() ? readReservation(cursor) : null;
        } finally {
            cursor.close();
        }
    }

    Models.Recording findRecordingByReservation(String reservationId) {
        if (reservationId == null || reservationId.isEmpty()) return null;
        Cursor cursor = getReadableDatabase().query("recordings", null, "reservation_id=?",
                new String[]{reservationId}, null, null, "start_at DESC", "1");
        try {
            return cursor.moveToFirst() ? readRecording(cursor) : null;
        } finally {
            cursor.close();
        }
    }

    static final class ReservationRow {
        final Models.Reservation reservation;
        final Models.Recording recording;

        ReservationRow(Models.Reservation reservation, Models.Recording recording) {
            this.reservation = reservation;
            this.recording = recording;
        }
    }

    List<ReservationRow> listReservationRows() {
        // Android 8 SQLite predates window functions. The covering index picks
        // one latest recording per reservation, including ties and retries.
        String sql = "SELECT v.*, r.id AS recording_id, r.status AS recording_status,"
                + " r.error, r.size_bytes, r.duration_ms, r.transcode_progress,"
                + " r.completed_at, r.move_state FROM reservations v"
                + " LEFT JOIN recordings r ON r.rowid = ("
                + "SELECT rowid FROM recordings WHERE reservation_id=v.id AND v.id<>''"
                + " ORDER BY start_at DESC LIMIT 1) ORDER BY v.start_at";
        List<ReservationRow> rows = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().rawQuery(sql, null)) {
            int id = cursor.getColumnIndexOrThrow("recording_id");
            while (cursor.moveToNext()) {
                Models.Recording recording = null;
                if (!cursor.isNull(id)) {
                    recording = new Models.Recording();
                    recording.id = cursor.getString(id);
                    recording.status = str(cursor, "recording_status");
                    recording.error = str(cursor, "error");
                    recording.sizeBytes = num(cursor, "size_bytes");
                    recording.durationMs = num(cursor, "duration_ms");
                    recording.transcodeProgress = (int) num(cursor, "transcode_progress");
                    recording.completedAt = num(cursor, "completed_at");
                    recording.moveState = str(cursor, "move_state");
                }
                rows.add(new ReservationRow(readReservation(cursor), recording));
            }
        }
        return rows;
    }

    List<Models.Reservation> listReservations() {
        List<Models.Reservation> out = new ArrayList<Models.Reservation>();
        Cursor cursor = getReadableDatabase().query("reservations", null, null, null,
                null, null, "start_at");
        try {
            while (cursor.moveToNext()) {
                out.add(readReservation(cursor));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    List<Models.Reservation> listDueReservations(long now) {
        List<Models.Reservation> out = new ArrayList<Models.Reservation>();
        String selection = "status='scheduled'"
                + " AND (start_at - margin_before_sec * 1000) <= CAST(? AS INTEGER)";
        Cursor cursor = getReadableDatabase().query("reservations", null, selection,
                new String[]{String.valueOf(now)}, null, null, "start_at");
        try {
            while (cursor.moveToNext()) {
                out.add(readReservation(cursor));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    void updateReservationStatus(String id, String status, String error) {
        ContentValues v = new ContentValues();
        v.put("status", status);
        v.put("last_error", error == null ? "" : error);
        v.put("updated_at", Util.now());
        getWritableDatabase().update("reservations", v, "id=?", new String[]{id});
    }

    void deleteReservation(String id) {
        getWritableDatabase().delete("reservations", "id=?", new String[]{id});
    }

    // ---- programs (EPG) ----

    void upsertPrograms(List<Models.Program> programs) {
        if (programs == null || programs.isEmpty()) return;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (Models.Program p : programs) {
                ContentValues v = new ContentValues();
                v.put("service_id", p.serviceId);
                v.put("event_id", p.eventId);
                v.put("start_at", p.startAtUtc);
                v.put("duration_sec", p.durationSec);
                v.put("title", p.title);
                v.put("description", p.description);
                v.put("genre", p.genre);
                v.put("free_ca", p.freeCa ? 1 : 0);
                v.put("updated_at", p.updatedAt);
                // An event that was rescheduled keeps its event id: drop the
                // previous start time so the guide never shows it twice.
                db.delete("programs", "service_id=? AND event_id=? AND start_at<>?",
                        new String[]{p.serviceId, String.valueOf(p.eventId),
                                String.valueOf(p.startAtUtc)});
                db.insertWithOnConflict("programs", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    List<Models.Program> listPrograms(long from, long to, String serviceId) {
        List<Models.Program> out = new ArrayList<Models.Program>();
        // SQLite binds query args as TEXT. A plain column comparison gets
        // numeric affinity, but an expression has none, so comparing
        // (start_at + duration_sec * 1000) to a TEXT arg is always false.
        // CAST forces a numeric comparison.
        String selection = "start_at < CAST(? AS INTEGER)"
                + " AND (start_at + duration_sec * 1000) > CAST(? AS INTEGER)";
        List<String> args = new ArrayList<String>();
        args.add(String.valueOf(to));
        args.add(String.valueOf(from));
        if (serviceId != null && !serviceId.isEmpty()) {
            selection += " AND service_id=?";
            args.add(serviceId);
        }
        Cursor cursor = getReadableDatabase().query("programs", null, selection,
                args.toArray(new String[args.size()]), null, null, "start_at");
        try {
            while (cursor.moveToNext()) {
                out.add(readProgram(cursor));
            }
        } finally {
            cursor.close();
        }
        return out;
    }

    Models.Program findProgram(String serviceId, int eventId, long startAt) {
        Cursor cursor = getReadableDatabase().query("programs", null,
                "service_id=? AND event_id=? AND start_at=?",
                new String[]{serviceId == null ? "" : serviceId,
                        String.valueOf(eventId), String.valueOf(startAt)},
                null, null, null);
        try {
            return cursor.moveToFirst() ? readProgram(cursor) : null;
        } finally {
            cursor.close();
        }
    }

    void deleteProgramsBefore(long before) {
        getWritableDatabase().delete("programs", "start_at<?", new String[]{String.valueOf(before)});
    }

    int countPrograms() {
        Cursor cursor = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM programs", null);
        try {
            return cursor.moveToFirst() ? cursor.getInt(0) : 0;
        } finally {
            cursor.close();
        }
    }

    private Models.Program readProgram(Cursor cursor) {
        Models.Program p = new Models.Program();
        p.serviceId = str(cursor, "service_id");
        p.eventId = (int) num(cursor, "event_id");
        p.startAtUtc = num(cursor, "start_at");
        p.durationSec = (int) num(cursor, "duration_sec");
        p.title = str(cursor, "title");
        p.description = str(cursor, "description");
        p.genre = str(cursor, "genre");
        p.freeCa = num(cursor, "free_ca") != 0;
        p.updatedAt = num(cursor, "updated_at");
        return p;
    }

    private Models.Reservation readReservation(Cursor cursor) {
        Models.Reservation r = new Models.Reservation();
        r.id = str(cursor, "id");
        r.serviceId = str(cursor, "service_id");
        r.startAtUtc = num(cursor, "start_at");
        r.durationSec = (int) num(cursor, "duration_sec");
        r.marginBeforeSec = (int) num(cursor, "margin_before_sec");
        r.marginAfterSec = (int) num(cursor, "margin_after_sec");
        r.title = str(cursor, "title");
        r.status = str(cursor, "status");
        r.retryCount = (int) num(cursor, "retry_count");
        r.lastError = str(cursor, "last_error");
        r.createdAt = num(cursor, "created_at");
        r.updatedAt = num(cursor, "updated_at");
        return r;
    }

    // ---- auth ----

    Models.Auth getAuth() {
        Cursor cursor = getReadableDatabase().query("auth", null, "id=1", null, null, null, null);
        try {
            if (!cursor.moveToFirst()) return null;
            Models.Auth auth = new Models.Auth();
            auth.passwordHash = Util.unb64(str(cursor, "password_hash"));
            auth.salt = Util.unb64(str(cursor, "salt"));
            auth.iterations = (int) num(cursor, "iterations");
            auth.createdAt = num(cursor, "created_at");
            auth.updatedAt = num(cursor, "updated_at");
            auth.lastLoginAt = num(cursor, "last_login_at");
            return auth;
        } finally {
            cursor.close();
        }
    }

    void saveAuth(Models.Auth auth) {
        ContentValues v = new ContentValues();
        v.put("id", 1);
        v.put("password_hash", Util.b64(auth.passwordHash));
        v.put("salt", Util.b64(auth.salt));
        v.put("iterations", auth.iterations);
        v.put("created_at", auth.createdAt);
        v.put("updated_at", auth.updatedAt);
        v.put("last_login_at", auth.lastLoginAt);
        getWritableDatabase().insertWithOnConflict("auth", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    void updateLastLogin() {
        ContentValues v = new ContentValues();
        v.put("last_login_at", Util.now());
        getWritableDatabase().update("auth", v, "id=1", null);
    }

    // ---- sessions ----

    void insertSession(Models.Session s) {
        ContentValues v = new ContentValues();
        v.put("id", s.id);
        v.put("token_hash", s.tokenHash);
        v.put("csrf_token", s.csrfToken);
        v.put("created_at", s.createdAt);
        v.put("expires_at", s.expiresAt);
        v.put("last_seen_at", s.lastSeenAt);
        v.put("user_agent", s.userAgent);
        v.put("revoked_at", s.revokedAt);
        getWritableDatabase().insertWithOnConflict("sessions", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    Models.Session findSessionByHash(String tokenHash) {
        Cursor cursor = getReadableDatabase().query("sessions", null, "token_hash=?",
                new String[]{tokenHash == null ? "" : tokenHash}, null, null, null);
        try {
            if (!cursor.moveToFirst()) return null;
            Models.Session s = new Models.Session();
            s.id = str(cursor, "id");
            s.tokenHash = str(cursor, "token_hash");
            s.csrfToken = str(cursor, "csrf_token");
            s.createdAt = num(cursor, "created_at");
            s.expiresAt = num(cursor, "expires_at");
            s.lastSeenAt = num(cursor, "last_seen_at");
            s.userAgent = str(cursor, "user_agent");
            s.revokedAt = num(cursor, "revoked_at");
            return s;
        } finally {
            cursor.close();
        }
    }

    void touchSession(String id, long now) {
        ContentValues v = new ContentValues();
        v.put("last_seen_at", now);
        getWritableDatabase().update("sessions", v, "id=?", new String[]{id});
    }

    void revokeSession(String id) {
        ContentValues v = new ContentValues();
        v.put("revoked_at", Util.now());
        getWritableDatabase().update("sessions", v, "id=?", new String[]{id});
    }

    void revokeAllSessions() {
        ContentValues v = new ContentValues();
        v.put("revoked_at", Util.now());
        getWritableDatabase().update("sessions", v, "revoked_at=0", null);
    }

    void deleteExpiredSessions(long now) {
        getWritableDatabase().delete("sessions", "expires_at<? OR (revoked_at>0 AND revoked_at<?)",
                new String[]{String.valueOf(now), String.valueOf(now - 86400000L)});
    }

    // ---- tickets ----

    void insertTicket(Models.Ticket t) {
        ContentValues v = new ContentValues();
        v.put("id", t.id);
        v.put("recording_id", t.recordingId);
        v.put("token_hash", t.tokenHash);
        v.put("session_id", t.sessionId);
        v.put("created_at", t.createdAt);
        v.put("expires_at", t.expiresAt);
        v.put("used_at", t.usedAt);
        getWritableDatabase().insertWithOnConflict("download_tickets", null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    Models.Ticket findTicketByHash(String hash) {
        Cursor cursor = getReadableDatabase().query("download_tickets", null, "token_hash=?",
                new String[]{hash == null ? "" : hash}, null, null, null);
        try {
            if (!cursor.moveToFirst()) return null;
            Models.Ticket t = new Models.Ticket();
            t.id = str(cursor, "id");
            t.recordingId = str(cursor, "recording_id");
            t.tokenHash = str(cursor, "token_hash");
            t.sessionId = str(cursor, "session_id");
            t.createdAt = num(cursor, "created_at");
            t.expiresAt = num(cursor, "expires_at");
            t.usedAt = num(cursor, "used_at");
            return t;
        } finally {
            cursor.close();
        }
    }

    void revokeTicketsForRecording(String recordingId) {
        getWritableDatabase().delete("download_tickets", "recording_id=?", new String[]{recordingId});
    }

    // ---- events ----

    void addEvent(String type, String recordingId, String reservationId, String message) {
        ContentValues v = new ContentValues();
        v.put("type", type == null ? "" : type);
        v.put("recording_id", recordingId == null ? "" : recordingId);
        v.put("reservation_id", reservationId == null ? "" : reservationId);
        v.put("message", message == null ? "" : message);
        v.put("created_at", Util.now());
        getWritableDatabase().insert("events", null, v);
    }

    private static String str(Cursor cursor, String column) {
        int index = cursor.getColumnIndex(column);
        return index < 0 ? "" : cursor.getString(index);
    }

    private static long num(Cursor cursor, String column) {
        int index = cursor.getColumnIndex(column);
        return index < 0 ? 0 : cursor.getLong(index);
    }
}
