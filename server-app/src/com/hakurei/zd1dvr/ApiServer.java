package com.hakurei.zd1dvr;

import android.content.res.AssetManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;

final class ApiServer implements HttpServer.Handler {
    interface Host {
        JSONObject statusJson() throws Exception;
        boolean isTls();
        JSONObject epgStatusJson() throws Exception;
        boolean refreshEpg();
        String createReservation(JSONObject body, Models.Reservation out);
        String deleteReservation(String id);
        String finalizeExternal(String id);
        String retryTranscode(String id);
        String updateExternalTranscode(JSONObject body);
        String updatePcMode(JSONObject body);
    }

    private static final long TICKET_TTL_MS = 6L * 60L * 60L * 1000L;
    private static final long MOVE_GRACE_MS = StorageManager.MOVE_GRACE_HOURS * 3600000L;

    private final DvrDatabase db;
    private final Settings settings;
    private final StorageManager storage;
    private final AuthService auth;
    private final EventLog log;
    private final Host host;
    private final LogoStore logos;
    private final AssetManager assets;

    ApiServer(android.content.Context context, DvrDatabase db, Settings settings,
              StorageManager storage, AuthService auth, EventLog log, Host host, LogoStore logos) {
        this.db = db;
        this.settings = settings;
        this.storage = storage;
        this.auth = auth;
        this.log = log;
        this.host = host;
        this.logos = logos;
        this.assets = context.getAssets();
    }

    @Override
    public void handle(HttpServer.Request req, HttpServer.Response res) throws Exception {
        String path = req.path;
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        if ("/healthz".equals(path) || "/api/v1/healthz".equals(path)) {
            JSONObject json = new JSONObject();
            json.put("ok", true);
            res.json(200, json.toString());
            return;
        }

        if (path.startsWith("/api/")) {
            handleApi(req, res, path);
            return;
        }
        serveStatic(req, res, path);
    }

    private void handleApi(HttpServer.Request req, HttpServer.Response res, String path) throws Exception {
        String requestId = req.header("x-request-id");
        if (requestId == null) requestId = "";
        if ("/api/v1/auth/login".equals(path)) {
            if (!"POST".equals(req.method)) {
                error(res, 405, "method_not_allowed", "POSTのみ対応しています", requestId);
                return;
            }
            handleLogin(req, res, requestId);
            return;
        }

        Models.Session session = auth.validate(req.cookie(AuthService.cookieName()));
        if (session == null) {
            error(res, 401, "unauthorized", "ログインが必要です", requestId);
            return;
        }
        if (!"GET".equals(req.method) && !"HEAD".equals(req.method)
                && !"OPTIONS".equals(req.method)) {
            String csrf = req.header("x-csrf-token");
            if (!auth.csrfValid(session, csrf)) {
                error(res, 403, "csrf", "CSRFトークンが不正です", requestId);
                return;
            }
        }

        if ("/api/v1/auth/session".equals(path)) {
            JSONObject json = sessionJson(session);
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/auth/logout".equals(path)) {
            auth.logout(session);
            expireCookie(req, res);
            JSONObject json = new JSONObject();
            json.put("ok", true);
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/auth/password".equals(path)) {
            if (!"POST".equals(req.method)) {
                error(res, 405, "method_not_allowed", "POSTのみ対応しています", requestId);
                return;
            }
            JSONObject body = bodyJson(req);
            String current = body.optString("currentPassword", "");
            String next = body.optString("newPassword", "");
            if (next.length() < 12) {
                error(res, 400, "weak_password", "新しいパスワードは12文字以上にしてください", requestId);
                return;
            }
            if (!auth.changePassword(session, current, next, req.remote)) {
                error(res, 401, "invalid_password", "現在のパスワードが違います", requestId);
                return;
            }
            expireCookie(req, res);
            JSONObject json = new JSONObject();
            json.put("ok", true);
            json.put("message", "パスワードを変更しました。再ログインしてください。");
            res.json(200, json.toString());
            return;
        }

        if ("/api/v1/status".equals(path)) {
            res.json(200, host.statusJson().toString());
            return;
        }
        if ("/api/v1/version".equals(path)) {
            JSONObject json = new JSONObject();
            json.put("name", "zd1dvr");
            json.put("version", "0.1");
            json.put("package", "com.hakurei.zd1dvr");
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/channels".equals(path)) {
            JSONArray array = new JSONArray();
            for (Models.Channel channel : db.listChannels()) {
                JSONObject json = new JSONObject();
                json.put("name", channel.name);
                json.put("frequencyHz", channel.frequencyHz);
                json.put("networkId", channel.networkId);
                json.put("transportStreamId", channel.transportStreamId);
                json.put("lastScannedAt", channel.lastScannedAt);
                array.put(json);
            }
            JSONObject json = new JSONObject();
            json.put("channels", array);
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/services".equals(path)) {
            JSONArray array = new JSONArray();
            for (Models.Service service : db.listServices()) {
                array.put(serviceJson(service));
            }
            JSONObject json = new JSONObject();
            json.put("services", array);
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/epg".equals(path)) {
            long now = Util.now();
            long from = Util.parseLong(req.param("from", ""), 0);
            long to = Util.parseLong(req.param("to", ""), 0);
            if (from <= 0) from = now - 2L * 3600L * 1000L;
            if (to <= from) to = from + 26L * 3600L * 1000L;
            JSONArray programs = new JSONArray();
            for (Models.Program program : db.listPrograms(from, to, req.param("serviceId", ""))) {
                programs.put(programJson(program));
            }
            JSONObject json = new JSONObject();
            json.put("from", from);
            json.put("to", to);
            json.put("programs", programs);
            json.put("epg", host.epgStatusJson());
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/epg/status".equals(path)) {
            res.json(200, host.epgStatusJson().toString());
            return;
        }
        if ("/api/v1/epg/refresh".equals(path)) {
            if (!"POST".equals(req.method)) {
                error(res, 405, "method_not_allowed", "POSTのみ対応しています", requestId);
                return;
            }
            boolean started = host.refreshEpg();
            if (!started) {
                JSONObject status = host.epgStatusJson();
                String reason = status.optString("lastError", "");
                if (reason.isEmpty()) {
                    reason = "録画中またはチャンネルスキャン中のためEPGを取得できません";
                }
                error(res, 409, "epg_busy", reason, requestId);
                return;
            }
            JSONObject json = new JSONObject();
            json.put("started", true);
            json.put("status", host.epgStatusJson());
            res.json(202, json.toString());
            return;
        }
        if ("/api/v1/reservations".equals(path)) {
            if ("POST".equals(req.method)) {
                Models.Reservation created = new Models.Reservation();
                String problem = host.createReservation(bodyJson(req), created);
                if (!problem.isEmpty()) {
                    error(res, problem.contains("競合") ? 409 : 400, "reservation", problem, requestId);
                    return;
                }
                res.json(201, reservationJson(created, db.findRecordingByReservation(created.id)).toString());
                return;
            }
            if (!"GET".equals(req.method)) {
                error(res, 405, "method_not_allowed", "GET/POSTのみ対応しています", requestId);
                return;
            }
            JSONArray array = new JSONArray();
            for (DvrDatabase.ReservationRow row : db.listReservationRows()) {
                array.put(reservationJson(row.reservation, row.recording));
            }
            JSONObject json = new JSONObject();
            json.put("reservations", array);
            res.json(200, json.toString());
            return;
        }
        if (path.startsWith("/api/v1/reservations/")) {
            if (!"DELETE".equals(req.method)) {
                error(res, 405, "method_not_allowed", "DELETEのみ対応しています", requestId);
                return;
            }
            String id = Util.urlDecode(path.substring("/api/v1/reservations/".length()));
            String problem = host.deleteReservation(id);
            if (!problem.isEmpty()) {
                error(res, problem.contains("見つかり") ? 404 : 409, "reservation", problem, requestId);
                return;
            }
            JSONObject json = new JSONObject();
            json.put("ok", true);
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/pc-mode".equals(path)) {
            if (!"POST".equals(req.method)) {
                error(res, 405, "method_not_allowed", "POSTのみ対応しています", requestId);
                return;
            }
            String problem = host.updatePcMode(bodyJson(req));
            if (!problem.isEmpty()) {
                error(res, 409, "pc_mode", problem, requestId);
                return;
            }
            JSONObject json = new JSONObject();
            json.put("ok", true);
            res.json(200, json.toString());
            return;
        }
        if (path.startsWith("/api/v1/logos/")) {
            String rest = path.substring("/api/v1/logos/".length());
            if (rest.endsWith(".png")) {
                rest = rest.substring(0, rest.length() - 4);
            }
            String serviceId = Util.urlDecode(rest);
            File logo = logos == null ? null : new File(logos.logoPath(serviceId));
            if (logo == null || !logo.isFile()) {
                error(res, 404, "not_found", "ロゴがありません", requestId);
                return;
            }
            res.header("Cache-Control", "max-age=3600");
            res.file(200, logo, 0, logo.length(), "image/png");
            return;
        }
        if ("/api/v1/recordings".equals(path)) {
            boolean includeDeleted = "1".equals(req.param("includeDeleted", "0"));
            JSONArray array = new JSONArray();
            for (DvrDatabase.RecordingRow row : db.listRecordingRows(includeDeleted)) {
                array.put(recordingJson(row, false));
            }
            JSONObject json = new JSONObject();
            json.put("recordings", array);
            res.json(200, json.toString());
            return;
        }
        if ("/api/v1/logs".equals(path)) {
            int tail = Math.max(1, Math.min(Util.parseInt(req.param("tail", "200"), 200), 500));
            JSONObject json = new JSONObject();
            json.put("lines", log.tailJson(tail));
            res.json(200, json.toString());
            return;
        }

        if (path.startsWith("/api/v1/recordings/")) {
            String rest = path.substring("/api/v1/recordings/".length());
            String[] segments = rest.split("/");
            String id = segments.length > 0 ? Util.urlDecode(segments[0]) : "";
            Models.Recording recording = db.findRecording(id);
            if (recording == null) {
                error(res, 404, "not_found", "録画が見つかりません", requestId);
                return;
            }
            if (segments.length == 1) {
                if ("DELETE".equals(req.method)) {
                    handleDeleteRecording(res, recording, requestId);
                } else {
                    res.json(200, recordingDetailJson(recording).toString());
                }
                return;
            }
            String action = segments[1];
            if ("finalize".equals(action)) {
                String problem = host.finalizeExternal(id);
                if (!problem.isEmpty()) {
                    error(res, 409, "finalize", problem, requestId);
                    return;
                }
                Models.Recording latest = db.findRecording(id);
                res.json(200, recordingDetailJson(latest != null ? latest : recording).toString());
                return;
            }
            if ("external".equals(action)) {
                if (!"POST".equals(req.method)) {
                    error(res, 405, "method_not_allowed", "POSTのみ対応しています", requestId);
                    return;
                }
                String problem = host.updateExternalTranscode(bodyJson(req));
                if (!problem.isEmpty()) {
                    error(res, 409, "external_transcode", problem, requestId);
                    return;
                }
                res.json(200, recordingDetailJson(recording).toString());
                return;
            }
            if ("retry".equals(action)) {
                String problem = host.retryTranscode(id);
                if (!problem.isEmpty()) {
                    error(res, 409, "retry", problem, requestId);
                    return;
                }
                Models.Recording latest = db.findRecording(id);
                res.json(200, recordingDetailJson(latest != null ? latest : recording).toString());
                return;
            }
            if ("stream".equals(action)) {
                serveStream(req, res, recording, requestId, false);
                return;
            }
            if ("ts".equals(action)) {
                serveTs(req, res, recording, requestId);
                return;
            }
            if ("thumbnail".equals(action)) {
                serveThumbnail(res, recording);
                return;
            }
            if ("download-ticket".equals(action)) {
                if (!"POST".equals(req.method)) {
                    error(res, 405, "method_not_allowed", "POSTのみ対応しています", requestId);
                    return;
                }
                issueTicket(req, res, session, recording, requestId);
                return;
            }
            if ("download".equals(action)) {
                serveDownload(req, res, session, recording, requestId);
                return;
            }
            if ("move".equals(action) && segments.length >= 3) {
                if ("confirm".equals(segments[2])) {
                    moveConfirm(res, recording, requestId);
                    return;
                }
                if ("cancel".equals(segments[2])) {
                    moveCancel(res, recording, requestId);
                    return;
                }
            }
            if ("chapters".equals(action)) {
                handleChapters(req, res, recording, segments, requestId);
                return;
            }
            error(res, 404, "not_found", "APIが見つかりません", requestId);
            return;
        }

        error(res, 404, "not_found", "APIが見つかりません", requestId);
    }

    private void handleLogin(HttpServer.Request req, HttpServer.Response res, String requestId) throws Exception {
        JSONObject body;
        try {
            body = bodyJson(req);
        } catch (Exception e) {
            error(res, 400, "bad_json", "JSONを解析できません", requestId);
            return;
        }
        String password = body.optString("password", "");
        AuthService.LoginResult result = auth.login(password, req.header("user-agent"), clientIp(req));
        if (!result.ok) {
            int status = "locked".equals(result.code) ? 429 : "password_not_set".equals(result.code) ? 409 : 401;
            error(res, status, result.code, result.message, requestId);
            return;
        }
        StringBuilder cookie = new StringBuilder();
        cookie.append(AuthService.cookieName()).append('=').append(result.token)
                .append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000");
        if (secureContext(req)) cookie.append("; Secure");
        res.header("Set-Cookie", cookie.toString());
        JSONObject json = sessionJson(result.session);
        json.put("ok", true);
        res.json(200, json.toString());
    }

    private JSONObject sessionJson(Models.Session session) throws Exception {
        JSONObject json = new JSONObject();
        json.put("authenticated", true);
        json.put("csrfToken", session.csrfToken);
        json.put("expiresAt", session.expiresAt);
        json.put("createdAt", session.createdAt);
        json.put("userAgent", session.userAgent);
        return json;
    }

    private void issueTicket(HttpServer.Request req, HttpServer.Response res, Models.Session session,
                             Models.Recording recording, String requestId) throws Exception {
        if (!isPlayable(recording) || Models.MOVE_MOVED.equals(recording.moveState)
                || Models.MOVE_DELETED.equals(recording.moveState)) {
            error(res, 410, "gone", "この録画はダウンロードできません", requestId);
            return;
        }
        if (recording.copyControl == Models.COPY_NEVER) {
            error(res, 403, "copy_never", "copy_never の録画はダウンロードできません", requestId);
            return;
        }
        String token = Util.randomToken(32);
        Models.Ticket ticket = new Models.Ticket();
        ticket.id = Util.randomToken(12);
        ticket.recordingId = recording.id;
        ticket.tokenHash = Util.sha256Hex(token);
        ticket.sessionId = session.id;
        ticket.createdAt = Util.now();
        ticket.expiresAt = ticket.createdAt + TICKET_TTL_MS;
        db.insertTicket(ticket);
        Models.Recording latest = db.findRecording(recording.id);
        if (latest != null) {
            latest.moveState = Models.MOVE_TICKET_ISSUED;
            db.saveRecording(latest);
        }
        JSONObject json = new JSONObject();
        json.put("ticket", token);
        json.put("expiresAt", ticket.expiresAt);
        json.put("url", "/api/v1/recordings/" + recording.id + "/download?ticket=" + Util.urlEncode(token));
        res.json(200, json.toString());
    }

    private void serveDownload(HttpServer.Request req, HttpServer.Response res, Models.Session session,
                               Models.Recording recording, String requestId) throws Exception {
        String token = req.param("ticket", "");
        long now = Util.now();
        // iOS standalone/PWA downloads lose the user gesture after an async
        // ticket request. An already-authenticated same-origin download is
        // allowed without a ticket; ticket downloads remain supported.
        if (!token.isEmpty()) {
            Models.Ticket ticket = db.findTicketByHash(Util.sha256Hex(token));
            if (ticket == null || ticket.expiresAt <= now || !ticket.recordingId.equals(recording.id)
                    || !ticket.sessionId.equals(session.id)) {
                error(res, 403, "ticket", "ダウンロードチケットが不正または期限切れです", requestId);
                return;
            }
        }
        if (!isPlayable(recording) || Models.MOVE_MOVED.equals(recording.moveState)
                || Models.MOVE_DELETED.equals(recording.moveState)) {
            error(res, 410, "gone", "この録画はダウンロードできません", requestId);
            return;
        }
        if (recording.copyControl == Models.COPY_NEVER) {
            error(res, 403, "copy_never", "copy_never の録画はダウンロードできません", requestId);
            return;
        }
        Models.Recording latest = db.findRecording(recording.id);
        if (latest != null) {
            latest.moveState = Models.MOVE_DOWNLOADING;
            latest.downloadedAt = now;
            db.saveRecording(latest);
        }
        res.header("Content-Disposition", "attachment; filename=\"zd1-" + recording.id + ".mp4\"; filename*=UTF-8''" +
                Util.urlEncode((recording.title == null || recording.title.isEmpty() ? recording.id : recording.title) + ".mp4"));
        res.header("X-Recording-SHA256", recording.sha256 == null ? "" : recording.sha256);
        res.header("Cache-Control", "no-store");
        serveFileRange(req, res, new File(recording.path), requestId);
    }

    private void serveStream(HttpServer.Request req, HttpServer.Response res, Models.Recording recording,
                             String requestId, boolean attachment) throws Exception {
        if (!isPlayable(recording)) {
            error(res, 410, "gone", "この録画は再生できません", requestId);
            return;
        }
        if (Models.MOVE_MOVED.equals(recording.moveState) || Models.MOVE_DELETED.equals(recording.moveState)) {
            error(res, 403, "moved", "ムーブ済みの録画は再生できません", requestId);
            return;
        }
        File file = new File(recording.path);
        if (!file.isFile()) {
            error(res, 410, "missing_file", "MP4ファイルがありません", requestId);
            return;
        }
        res.header("Cache-Control", "no-store");
        serveFileRange(req, res, file, requestId);
    }

    private List<File> tsChunkFiles(Models.Recording recording) {
        List<File> result = new java.util.ArrayList<File>();
        if (recording == null) return result;
        for (File file : storage.chunkFiles(recording.id)) {
            if (file.isFile() && file.length() > 0) result.add(file);
        }
        return result;
    }

    /**
     * Serves the raw TS chunks as one downloadable MPEG-TS file. Browsers
     * cannot decode MPEG-2 video from TS directly, so this is meant for VLC
     * and other external players when conversion failed or is still pending.
     */
    private void serveTs(HttpServer.Request req, HttpServer.Response res, Models.Recording recording,
                         String requestId) throws Exception {
        if (!"GET".equals(req.method) && !"HEAD".equals(req.method)) {
            error(res, 405, "method_not_allowed", "GETのみ対応しています", requestId);
            return;
        }
        if (Models.MOVE_DELETED.equals(recording.moveState) || Models.MOVE_MOVED.equals(recording.moveState)) {
            error(res, 403, "moved", "この録画のTSは保存できません", requestId);
            return;
        }
        if (Models.RECORDING_RECORDING.equals(recording.status)
                || Models.RECORDING_TRANSCODING.equals(recording.status)) {
            error(res, 409, "busy", "録画中・変換中のTSは保存できません", requestId);
            return;
        }
        List<File> parts = tsChunkFiles(recording);
        long length = 0;
        for (File part : parts) length += part.length();
        if (length <= 0) {
            error(res, 410, "missing_ts", "TSファイルがありません", requestId);
            return;
        }
        long start = 0;
        long end = length - 1;
        boolean partial = false;
        String range = req.header("range");
        if (range != null && range.startsWith("bytes=")) {
            try {
                String spec = range.substring(6).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma);
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    if (a.isEmpty()) {
                        long suffix = Util.parseLong(b, 0);
                        if (suffix > 0) {
                            start = Math.max(0, length - suffix);
                            end = length - 1;
                            partial = true;
                        }
                    } else {
                        start = Util.parseLong(a, 0);
                        end = b.isEmpty() ? length - 1 : Util.parseLong(b, length - 1);
                        partial = true;
                    }
                }
            } catch (Exception ignored) {
            }
            if (start < 0) start = 0;
            if (end >= length) end = length - 1;
            if (start > end) {
                res.status = 416;
                res.header("Content-Range", "bytes */" + length);
                res.body = new byte[0];
                return;
            }
        }
        long count = end - start + 1;
        String name = recording.title == null || recording.title.isEmpty() ? recording.id : recording.title;
        res.status = partial ? 206 : 200;
        res.header("Accept-Ranges", "bytes");
        res.header("Cache-Control", "no-store");
        res.header("Content-Disposition", "attachment; filename=\"zd1-" + recording.id + ".ts\"; filename*=UTF-8''"
                + Util.urlEncode(name + ".ts"));
        if (partial) res.header("Content-Range", "bytes " + start + "-" + end + "/" + length);
        res.files(res.status, parts, start, count, "video/mp2t");
    }

    private void serveThumbnail(HttpServer.Response res, Models.Recording recording) throws Exception {
        File file = new File(recording.thumbnailPath);
        if (!file.isFile()
                && isPlayable(recording)
                && recording.path != null && !recording.path.isEmpty()) {
            // Older recordings may not have a thumbnail. Generate it on demand.
            File generated = Thumbnails.create(new File(recording.path),
                    storage.thumbnailFile(recording.id), log);
            if (generated != null && generated.isFile()) {
                file = generated;
                Models.Recording latest = db.findRecording(recording.id);
                if (latest != null) {
                    latest.thumbnailPath = generated.getAbsolutePath();
                    db.saveRecording(latest);
                }
            }
        }
        if (!file.isFile()) {
            res.status = 404;
            res.body = new byte[0];
            return;
        }
        res.header("Cache-Control", "max-age=86400");
        serveFileRange(new HttpServer.Request(), res, file, "");
    }

    private void serveFileRange(HttpServer.Request req, HttpServer.Response res, File file, String requestId) throws Exception {
        long length = file.length();
        if (length <= 0) {
            error(res, 410, "empty", "ファイルが空です", requestId);
            return;
        }
        res.header("Accept-Ranges", "bytes");
        String range = req.header("range");
        long start = 0;
        long end = length - 1;
        boolean partial = false;
        if (range != null && range.startsWith("bytes=")) {
            try {
                String spec = range.substring(6).trim();
                int comma = spec.indexOf(',');
                if (comma >= 0) spec = spec.substring(0, comma);
                int dash = spec.indexOf('-');
                if (dash >= 0) {
                    String a = spec.substring(0, dash).trim();
                    String b = spec.substring(dash + 1).trim();
                    if (a.isEmpty()) {
                        long suffix = Util.parseLong(b, 0);
                        if (suffix > 0) {
                            start = Math.max(0, length - suffix);
                            end = length - 1;
                            partial = true;
                        }
                    } else {
                        start = Util.parseLong(a, 0);
                        end = b.isEmpty() ? length - 1 : Util.parseLong(b, length - 1);
                        partial = true;
                    }
                }
            } catch (Exception ignored) {
            }
            if (start < 0) start = 0;
            if (end >= length) end = length - 1;
            if (start > end) {
                res.status = 416;
                res.header("Content-Range", "bytes */" + length);
                res.body = new byte[0];
                return;
            }
        }
        long count = end - start + 1;
        res.status = partial ? 206 : 200;
        if (partial) {
            res.header("Content-Range", "bytes " + start + "-" + end + "/" + length);
        }
        res.header("Content-Length", String.valueOf(count));
        res.header("Last-Modified", Util.dateTimeUtc(file.lastModified()));
        String mime = Util.mimeType(file.getName());
        res.file(res.status, file, start, count, mime);
    }

    private void moveConfirm(HttpServer.Response res, Models.Recording recording, String requestId) throws Exception {
        if (Models.MOVE_MOVED.equals(recording.moveState)) {
            JSONObject json = new JSONObject();
            json.put("ok", true);
            json.put("moveState", recording.moveState);
            res.json(200, json.toString());
            return;
        }
        if (!Models.MOVE_TICKET_ISSUED.equals(recording.moveState)
                && !Models.MOVE_DOWNLOADING.equals(recording.moveState)) {
            error(res, 409, "state", "ダウンロードチケットが発行されていません", requestId);
            return;
        }
        Models.Recording latest = db.findRecording(recording.id);
        if (latest == null) {
            error(res, 404, "not_found", "録画が見つかりません", requestId);
            return;
        }
        latest.moveState = Models.MOVE_MOVED;
        latest.movedAt = Util.now();
        db.saveRecording(latest);
        db.revokeTicketsForRecording(recording.id);
        db.addEvent("move_confirmed", recording.id, recording.reservationId, "ムーブ確定");
        log.info("ムーブ確定: " + recording.title);
        JSONObject json = new JSONObject();
        json.put("ok", true);
        json.put("moveState", latest.moveState);
        json.put("movedAt", latest.movedAt);
        res.json(200, json.toString());
    }

    private void moveCancel(HttpServer.Response res, Models.Recording recording, String requestId) throws Exception {
        boolean moved = Models.MOVE_MOVED.equals(recording.moveState);
        boolean pending = Models.MOVE_DOWNLOADING.equals(recording.moveState)
                || Models.MOVE_TICKET_ISSUED.equals(recording.moveState);
        if (!moved && !pending) {
            error(res, 409, "state", "取り消せるダウンロードがありません", requestId);
            return;
        }
        if (moved && recording.movedAt > 0 && Util.now() - recording.movedAt > MOVE_GRACE_MS) {
            error(res, 409, "grace_expired", "ムーブ取消の猶予（24時間）を過ぎています", requestId);
            return;
        }
        Models.Recording latest = db.findRecording(recording.id);
        if (latest == null) {
            error(res, 404, "not_found", "録画が見つかりません", requestId);
            return;
        }
        latest.moveState = Models.MOVE_AVAILABLE;
        latest.movedAt = 0;
        latest.downloadedAt = 0;
        latest.deletedAt = 0;
        latest.deleteReason = "";
        db.revokeTicketsForRecording(recording.id);
        if (latest.status == null || latest.status.isEmpty() || "deleted".equals(latest.status)) {
            latest.status = Models.RECORDING_COMPLETED;
        }
        db.saveRecording(latest);
        db.revokeTicketsForRecording(recording.id);
        db.addEvent("move_canceled", recording.id, recording.reservationId, "ムーブ取消");
        JSONObject json = new JSONObject();
        json.put("ok", true);
        json.put("moveState", latest.moveState);
        res.json(200, json.toString());
    }

    private void handleDeleteRecording(HttpServer.Response res, Models.Recording recording, String requestId) throws Exception {
        if (Models.RECORDING_RECORDING.equals(recording.status)
                || Models.RECORDING_TRANSCODING.equals(recording.status)) {
            error(res, 409, "busy", "録画/変換中のため削除できません", requestId);
            return;
        }
        storage.deleteRecording(recording, "manual_delete");
        JSONObject json = new JSONObject();
        json.put("ok", true);
        res.json(200, json.toString());
    }

    private void handleChapters(HttpServer.Request req, HttpServer.Response res, Models.Recording recording,
                                String[] segments, String requestId) throws Exception {
        if (segments.length == 2) {
            if ("GET".equals(req.method)) {
                JSONArray array = new JSONArray();
                for (Models.Chapter chapter : db.listChapters(recording.id)) {
                    array.put(chapterJson(chapter));
                }
                JSONObject json = new JSONObject();
                json.put("chapters", array);
                res.json(200, json.toString());
                return;
            }
            if ("POST".equals(req.method)) {
                JSONObject body = bodyJson(req);
                Models.Chapter chapter = new Models.Chapter();
                chapter.recordingId = recording.id;
                chapter.startMs = body.optLong("startMs", 0);
                chapter.endMs = body.optLong("endMs", chapter.startMs);
                chapter.title = body.optString("title", "チャプター");
                chapter.type = body.optString("type", "manual");
                chapter.source = "manual";
                chapter.createdAt = Util.now();
                if (chapter.startMs < 0 || chapter.endMs < chapter.startMs) {
                    error(res, 400, "chapter", "チャプター範囲が不正です", requestId);
                    return;
                }
                long id = db.insertChapter(chapter);
                chapter.id = id;
                res.json(201, chapterJson(chapter).toString());
                return;
            }
        }
        if (segments.length >= 3) {
            long id = Util.parseLong(segments[2], -1);
            Models.Chapter chapter = db.findChapter(recording.id, id);
            if (chapter == null) {
                error(res, 404, "not_found", "チャプターが見つかりません", requestId);
                return;
            }
            if ("PATCH".equals(req.method)) {
                JSONObject body = bodyJson(req);
                if (body.has("startMs")) chapter.startMs = body.optLong("startMs", chapter.startMs);
                if (body.has("endMs")) chapter.endMs = body.optLong("endMs", chapter.endMs);
                if (body.has("title")) chapter.title = body.optString("title", chapter.title);
                if (body.has("type")) chapter.type = body.optString("type", chapter.type);
                if (chapter.startMs < 0 || chapter.endMs < chapter.startMs) {
                    error(res, 400, "chapter", "チャプター範囲が不正です", requestId);
                    return;
                }
                db.updateChapter(chapter);
                res.json(200, chapterJson(chapter).toString());
                return;
            }
            if ("DELETE".equals(req.method)) {
                db.deleteChapter(recording.id, id);
                JSONObject json = new JSONObject();
                json.put("ok", true);
                res.json(200, json.toString());
                return;
            }
        }
        error(res, 405, "method_not_allowed", "チャプターAPIのメソッドが不正です", requestId);
    }

    private void serveStatic(HttpServer.Request req, HttpServer.Response res, String path) throws Exception {
        if (!"GET".equals(req.method) && !"HEAD".equals(req.method)) {
            res.text(405, "method not allowed");
            return;
        }
        String assetPath = path;
        if (assetPath.isEmpty() || "/".equals(assetPath)) {
            assetPath = "/index.html";
        }
        assetPath = assetPath.replace('\\', '/');
        if (assetPath.contains("..")) {
            res.text(403, "forbidden");
            return;
        }
        while (assetPath.startsWith("/")) {
            assetPath = assetPath.substring(1);
        }
        if (assetPath.isEmpty()) assetPath = "index.html";
        InputStream input;
        try {
            input = assets.open("webui/" + assetPath);
        } catch (IOException e) {
            if (!assetPath.contains(".")) {
                input = assets.open("webui/index.html");
                assetPath = "index.html";
            } else {
                res.text(404, "not found");
                return;
            }
        }
        byte[] data;
        try {
            data = Util.readAllBytes(input);
        } finally {
            input.close();
        }
        String mime = Util.mimeType(assetPath);
        if (assetPath.endsWith(".html")) {
            res.header("Content-Security-Policy",
                    "default-src 'self'; img-src 'self' data:; media-src 'self'; connect-src 'self'; "
                            + "script-src 'self'; style-src 'self' 'unsafe-inline'; font-src 'self'");
            res.header("Cache-Control", "no-cache");
        } else if (assetPath.endsWith(".js") || assetPath.endsWith(".css")
                || assetPath.endsWith(".webmanifest")) {
            res.header("Cache-Control", "no-cache");
        } else {
            res.header("Cache-Control", "max-age=3600");
        }
        res.bytes(200, data, mime);
    }

    private static boolean isPlayable(Models.Recording recording) {
        if (recording == null) return false;
        if (!Models.RECORDING_COMPLETED.equals(recording.status)
                && !Models.RECORDING_PARTIAL.equals(recording.status)) {
            return false;
        }
        return recording.path != null && !recording.path.isEmpty();
    }

    private JSONObject recordingDetailJson(Models.Recording r) throws Exception {
        Models.Service service = db.findService(r.serviceId);
        Models.Reservation scheduled = r.reservationId == null || r.reservationId.isEmpty()
                ? null : db.findReservation(r.reservationId);
        return recordingJson(new DvrDatabase.RecordingRow(r, service == null ? "" : service.name,
                scheduled == null ? null : scheduled.startAtUtc,
                scheduled == null ? 0 : scheduled.durationSec), true);
    }

    private JSONObject recordingJson(DvrDatabase.RecordingRow row, boolean detail) throws Exception {
        Models.Recording r = row.recording;
        JSONObject json = new JSONObject();
        json.put("id", r.id);
        json.put("title", r.title);
        json.put("serviceId", r.serviceId);
        json.put("serviceName", row.serviceName);
        json.put("reservationId", r.reservationId == null ? "" : r.reservationId);
        if (row.scheduledStart != null) {
            json.put("scheduledStartAt", row.scheduledStart);
            json.put("scheduledEndAt", row.scheduledStart + row.scheduledDurationSec * 1000L);
        }
        json.put("startAt", r.startAtUtc);
        json.put("endAt", r.endAtUtc);
        json.put("durationMs", r.durationMs);
        json.put("sizeBytes", r.sizeBytes);
        json.put("status", r.status);
        json.put("moveState", r.moveState);
        json.put("width", r.width);
        json.put("height", r.height);
        json.put("fps", r.fps);
        json.put("bitrate", r.bitrate);
        json.put("videoCodec", r.videoCodec);
        json.put("audioCodec", r.audioCodec);
        json.put("copyControl", r.copyControl);
        json.put("createdAt", r.createdAt);
        json.put("completedAt", r.completedAt);
        json.put("downloadedAt", r.downloadedAt);
        json.put("movedAt", r.movedAt);
        json.put("transcodeProgress", r.transcodeProgress);
        json.put("thumbnailUrl", isPlayable(r) && r.thumbnailPath != null && !r.thumbnailPath.isEmpty()
                ? "/api/v1/recordings/" + r.id + "/thumbnail" : "");
        json.put("playable", isPlayable(r)
                && !Models.MOVE_MOVED.equals(r.moveState)
                && !Models.MOVE_DELETED.equals(r.moveState));
        json.put("downloadable", isPlayable(r)
                && r.copyControl != Models.COPY_NEVER
                && !Models.MOVE_MOVED.equals(r.moveState)
                && !Models.MOVE_DELETED.equals(r.moveState));
        json.put("error", r.error);
        boolean retryableStatus = Models.RECORDING_FAILED.equals(r.status)
                || Models.RECORDING_PARTIAL.equals(r.status)
                || Models.RECORDING_PENDING.equals(r.status);
        StorageManager.ChunkSummary chunks = storage.chunkSummary(r.id, retryableStatus);
        boolean tsAvailable = chunks.bytes > 0
                && !Models.MOVE_DELETED.equals(r.moveState)
                && !Models.MOVE_MOVED.equals(r.moveState)
                && !Models.RECORDING_RECORDING.equals(r.status)
                && !Models.RECORDING_TRANSCODING.equals(r.status);
        json.put("tsAvailable", tsAvailable);
        json.put("tsBytes", chunks.bytes);
        json.put("tsOnly", tsAvailable && !isPlayable(r));
        json.put("canRetry", retryableStatus && chunks.hasDone);
        if (detail) {
            json.put("sha256", r.sha256);
        }
        return json;
    }

    private JSONObject serviceJson(Models.Service service) throws Exception {
        JSONObject json = new JSONObject();
        String logo = logos == null ? "" : logos.logoPath(service.id);
        if (logo.isEmpty()) {
            json.put("logoUrl", "");
        } else {
            File logoFile = new File(logo);
            // Bust the 1-hour browser cache when a logo is repaired/replaced.
            json.put("logoUrl", "/api/v1/logos/" + Util.urlEncode(service.id) + ".png?v="
                    + (logoFile.isFile() ? logoFile.lastModified() : 0));
        }
        json.put("id", service.id);
        json.put("channelName", service.channelName);
        json.put("serviceId", service.serviceId);
        json.put("name", service.name);
        json.put("provider", service.provider);
        json.put("type", service.type);
        json.put("partial", service.partial);
        json.put("default", service.defaultFlag);
        json.put("available", service.available);
        return json;
    }

    private static JSONObject programJson(Models.Program p) throws Exception {
        JSONObject json = new JSONObject();
        json.put("id", p.serviceId + ":" + p.eventId + ":" + p.startAtUtc);
        json.put("serviceId", p.serviceId);
        json.put("eventId", p.eventId);
        json.put("startAt", p.startAtUtc);
        json.put("endAt", p.startAtUtc + p.durationSec * 1000L);
        json.put("durationSec", p.durationSec);
        json.put("title", p.title);
        json.put("description", p.description);
        json.put("genre", p.genre);
        json.put("freeCa", p.freeCa);
        json.put("updatedAt", p.updatedAt);
        return json;
    }

    private static JSONObject reservationJson(Models.Reservation r, Models.Recording recording) throws Exception {
        JSONObject json = new JSONObject();
        json.put("id", r.id);
        json.put("serviceId", r.serviceId);
        json.put("startAt", r.startAtUtc);
        json.put("durationSec", r.durationSec);
        json.put("marginBeforeSec", r.marginBeforeSec);
        json.put("marginAfterSec", r.marginAfterSec);
        json.put("title", r.title);
        json.put("status", r.status);
        json.put("lastError", r.lastError);
        json.put("createdAt", r.createdAt);
        json.put("updatedAt", r.updatedAt);
        if (recording != null) {
            json.put("recordingId", recording.id);
            json.put("recordingStatus", recording.status);
            json.put("recordingError", recording.error == null ? "" : recording.error);
            json.put("recordingSizeBytes", recording.sizeBytes);
            json.put("recordingDurationMs", recording.durationMs);
            json.put("recordingTranscodeProgress", recording.transcodeProgress);
            json.put("recordingCompletedAt", recording.completedAt);
            json.put("recordingMoveState", recording.moveState);
        }
        return json;
    }

    private static JSONObject chapterJson(Models.Chapter c) throws Exception {
        JSONObject json = new JSONObject();
        json.put("id", c.id);
        json.put("recordingId", c.recordingId);
        json.put("startMs", c.startMs);
        json.put("endMs", c.endMs);
        json.put("title", c.title);
        json.put("type", c.type);
        json.put("source", c.source);
        json.put("createdAt", c.createdAt);
        return json;
    }

    private static JSONObject bodyJson(HttpServer.Request req) throws Exception {
        String text = req.bodyText();
        if (text == null || text.trim().isEmpty()) {
            return new JSONObject();
        }
        return new JSONObject(text);
    }

    private void expireCookie(HttpServer.Request req, HttpServer.Response res) {
        res.header("Set-Cookie", AuthService.cookieName()
                + "=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0"
                + (secureContext(req) ? "; Secure" : ""));
    }

    private boolean secureContext(HttpServer.Request req) {
        if (host.isTls()) return true;
        // Tailscale Serve / Cloudflare Tunnel send this header. Using the
        // request header (instead of a global setting) lets direct HTTP on the
        // tailnet and proxied HTTPS coexist.
        String proto = req.header("x-forwarded-proto");
        return proto != null && proto.toLowerCase(Locale.US).contains("https");
    }

    private String clientIp(HttpServer.Request req) {
        if (settings.behindHttpsProxy()) {
            String cf = req.header("cf-connecting-ip");
            if (cf != null && !cf.isEmpty()) return cf.trim();
            String forwarded = req.header("x-forwarded-for");
            if (forwarded != null && !forwarded.isEmpty()) {
                int comma = forwarded.indexOf(',');
                return (comma >= 0 ? forwarded.substring(0, comma) : forwarded).trim();
            }
        }
        return req.remote;
    }

    static String errorJson(String code, String message, String requestId) {
        try {
            JSONObject error = new JSONObject();
            error.put("code", code);
            error.put("message", message);
            error.put("requestId", requestId == null ? "" : requestId);
            JSONObject json = new JSONObject();
            json.put("error", error);
            return json.toString();
        } catch (Exception e) {
            return "{\"error\":{\"code\":\"internal\",\"message\":\"error\"}}";
        }
    }

    private static void error(HttpServer.Response res, int status, String code, String message, String requestId) throws Exception {
        res.json(status, errorJson(code, message, requestId));
    }

    @SuppressWarnings("unused")
    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
