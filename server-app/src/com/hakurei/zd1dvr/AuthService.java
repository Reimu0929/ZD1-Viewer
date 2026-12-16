package com.hakurei.zd1dvr;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

final class AuthService {
    // 210,000 was about 10-13 seconds on the 1.2 GHz TT01. 30,000 brings
    // login to roughly 1.5 seconds, matching the design's 1-2 second target.
    // Existing stronger hashes are rehashed transparently after the next
    // successful login.
    static final int ITERATIONS = 30000;
    static final int SALT_BYTES = 16;
    static final int HASH_BYTES = 32;
    static final long SESSION_MILLIS = 30L * 24L * 60L * 60L * 1000L;
    private static final int MAX_FAILURES = 5;
    private static final long FAILURE_WINDOW_MS = 60L * 1000L;
    private static final long LOCKOUT_MS = 5L * 60L * 1000L;

    static final class LoginResult {
        boolean ok;
        String code = "";
        String message = "";
        String token = "";
        Models.Session session;
    }

    private static final class Attempt {
        final List<Long> failures = new ArrayList<Long>();
        long lockedUntil;
    }

    private final DvrDatabase db;
    private final EventLog log;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Attempt> attempts = new HashMap<String, Attempt>();

    AuthService(DvrDatabase db, EventLog log) {
        this.db = db;
        this.log = log;
    }

    boolean passwordSet() {
        return db.getAuth() != null;
    }

    String issuePassword(String reason) {
        String plain = Util.randomPassword(16);
        Models.Auth auth = new Models.Auth();
        auth.salt = new byte[SALT_BYTES];
        random.nextBytes(auth.salt);
        auth.iterations = ITERATIONS;
        auth.passwordHash = hash(plain, auth.salt, auth.iterations);
        auth.createdAt = db.getAuth() == null ? Util.now() : db.getAuth().createdAt;
        auth.updatedAt = Util.now();
        auth.lastLoginAt = 0;
        db.saveAuth(auth);
        db.revokeAllSessions();
        log.warn("パスワードを再発行しました: " + (reason == null ? "" : reason) + "（全セッション失効）");
        return plain;
    }

    LoginResult login(String password, String userAgent, String remote) {
        LoginResult result = new LoginResult();
        Models.Auth auth = db.getAuth();
        if (auth == null) {
            result.code = "password_not_set";
            result.message = "初期パスワードが未発行です。TT01の管理メニューで発行してください。";
            return result;
        }
        Attempt attempt = attempts.get(remote == null ? "" : remote);
        if (attempt == null) {
            attempt = new Attempt();
            attempts.put(remote == null ? "" : remote, attempt);
        }
        long now = Util.now();
        synchronized (attempt) {
            if (attempt.lockedUntil > now) {
                result.code = "locked";
                result.message = "ログイン試行が多いため一時ロック中です。";
                return result;
            }
            prune(attempt, now);
            if (password == null || password.isEmpty()) {
                result.code = "invalid";
                result.message = "パスワードが空です。";
                registerFailure(attempt, now);
                return result;
            }
            byte[] candidate = hash(password, auth.salt, auth.iterations);
            if (!constantTimeEquals(candidate, auth.passwordHash)) {
                result.code = "invalid";
                result.message = "パスワードが違います。";
                registerFailure(attempt, now);
                log.warn("ログイン失敗: " + remote);
                return result;
            }
            attempt.failures.clear();
            attempt.lockedUntil = 0;
        }

        if (auth.iterations > ITERATIONS) {
            try {
                Models.Auth updated = new Models.Auth();
                updated.salt = new byte[SALT_BYTES];
                random.nextBytes(updated.salt);
                updated.iterations = ITERATIONS;
                updated.passwordHash = hash(password, updated.salt, updated.iterations);
                updated.createdAt = auth.createdAt;
                updated.updatedAt = now;
                updated.lastLoginAt = now;
                db.saveAuth(updated);
                log.info("PBKDF2回数を" + auth.iterations + "から" + ITERATIONS
                        + "へ再ハッシュしました");
            } catch (Throwable t) {
                log.warn("PBKDF2再ハッシュ失敗: " + t);
            }
        }

        Models.Session session = new Models.Session();
        session.id = Util.randomToken(18);
        String token = Util.randomToken(32);
        session.tokenHash = Util.sha256Hex(token);
        session.csrfToken = Util.randomToken(24);
        session.createdAt = now;
        session.expiresAt = now + SESSION_MILLIS;
        session.lastSeenAt = now;
        session.userAgent = userAgent == null ? "" : userAgent;
        session.revokedAt = 0;
        db.insertSession(session);
        db.updateLastLogin();
        result.ok = true;
        result.token = token;
        result.session = session;
        log.info("ログイン成功: " + remote);
        return result;
    }

    Models.Session validate(String token) {
        if (token == null || token.isEmpty()) return null;
        Models.Session session = db.findSessionByHash(Util.sha256Hex(token));
        if (session == null) return null;
        long now = Util.now();
        if (session.revokedAt != 0 || session.expiresAt <= now) {
            return null;
        }
        if (now - session.lastSeenAt > 60000L) {
            db.touchSession(session.id, now);
        }
        return session;
    }

    boolean csrfValid(Models.Session session, String header) {
        return session != null && header != null && Util.constantTimeEquals(session.csrfToken, header);
    }

    void logout(Models.Session session) {
        if (session != null) {
            db.revokeSession(session.id);
        }
    }

    boolean setPassword(String next, String reason) {
        if (next == null || next.length() < 12) {
            return false;
        }
        Models.Auth auth = db.getAuth();
        Models.Auth updated = new Models.Auth();
        updated.salt = new byte[SALT_BYTES];
        random.nextBytes(updated.salt);
        updated.iterations = ITERATIONS;
        updated.passwordHash = hash(next, updated.salt, updated.iterations);
        updated.createdAt = auth == null ? Util.now() : auth.createdAt;
        updated.updatedAt = Util.now();
        updated.lastLoginAt = auth == null ? 0 : auth.lastLoginAt;
        db.saveAuth(updated);
        db.revokeAllSessions();
        log.warn("パスワードを管理メニューから設定しました"
                + (reason == null ? "" : ": " + reason) + "（全セッション失効）");
        return true;
    }

    boolean changePassword(Models.Session session, String current, String next, String remote) {
        Models.Auth auth = db.getAuth();
        if (auth == null) return false;
        if (current == null || !constantTimeEquals(hash(current, auth.salt, auth.iterations), auth.passwordHash)) {
            log.warn("パスワード変更失敗（現在のパスワード不一致）: " + remote);
            return false;
        }
        if (next == null || next.length() < 12) {
            return false;
        }
        Models.Auth updated = new Models.Auth();
        updated.salt = new byte[SALT_BYTES];
        random.nextBytes(updated.salt);
        updated.iterations = ITERATIONS;
        updated.passwordHash = hash(next, updated.salt, updated.iterations);
        updated.createdAt = auth.createdAt;
        updated.updatedAt = Util.now();
        updated.lastLoginAt = auth.lastLoginAt;
        db.saveAuth(updated);
        db.revokeAllSessions();
        log.warn("パスワードを変更しました。全セッションを失効しました。");
        return true;
    }

    void cleanup() {
        db.deleteExpiredSessions(Util.now());
    }

    private void prune(Attempt attempt, long now) {
        while (!attempt.failures.isEmpty() && now - attempt.failures.get(0) > FAILURE_WINDOW_MS) {
            attempt.failures.remove(0);
        }
    }

    private void registerFailure(Attempt attempt, long now) {
        attempt.failures.add(now);
        if (attempt.failures.size() >= MAX_FAILURES) {
            attempt.lockedUntil = now + LOCKOUT_MS;
            attempt.failures.clear();
            log.warn("ログイン失敗が続いたため5分間ロックします。");
        }
    }

    private static byte[] hash(String password, byte[] salt, int iterations) {
        try {
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, HASH_BYTES * 8);
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return factory.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 unavailable", e);
        }
    }

    private static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null) return false;
        int diff = a.length ^ b.length;
        int length = Math.min(a.length, b.length);
        for (int i = 0; i < length; i++) {
            diff |= a[i] ^ b[i];
        }
        return diff == 0;
    }

    static String passwordHint() {
        return "12文字以上。初期値は16文字のランダム英数字です。";
    }

    static String cookieName() {
        return "zd1_session";
    }

    static byte[] utf8(String text) {
        return text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
    }
}
