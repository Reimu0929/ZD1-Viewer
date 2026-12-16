package com.hakurei.zd1dvr;

import android.content.Context;
import android.content.SharedPreferences;

final class Settings {
    private static final String PREFS = "zd1dvr";
    private final SharedPreferences prefs;

    Settings(Context context) {
        this.prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    String getString(String key, String fallback) {
        return prefs.getString(key, fallback);
    }

    void putString(String key, String value) {
        prefs.edit().putString(key, value).apply();
    }

    int getInt(String key, int fallback) {
        return prefs.getInt(key, fallback);
    }

    void putInt(String key, int value) {
        prefs.edit().putInt(key, value).apply();
    }

    boolean getBoolean(String key, boolean fallback) {
        return prefs.getBoolean(key, fallback);
    }

    void putBoolean(String key, boolean value) {
        prefs.edit().putBoolean(key, value).apply();
    }

    int httpPort() {
        return getInt("http_port", 8080);
    }

    String bindAddress() {
        return getString("bind_address", "0.0.0.0");
    }

    boolean tlsEnabled() {
        return getBoolean("tls_enabled", false);
    }

    int tlsPort() {
        // 8443 is taken by Chromecast/Widevine on the TT01.
        return getInt("tls_port", 9443);
    }

    String tlsP12Path() {
        return getString("tls_p12_path", "");
    }

    String tlsPassword() {
        return getString("tls_password", "");
    }

    String publicHost() {
        return getString("public_host", "");
    }

    String publicUrl() {
        String value = getString("public_url", "");
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }

    void setPublicUrl(String value) {
        String normalized = value == null ? "" : value.trim();
        if (!normalized.isEmpty() && !normalized.contains("://")) {
            normalized = "https://" + normalized;
        }
        while (normalized.endsWith("/")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        putString("public_url", normalized);
    }

    boolean behindHttpsProxy() {
        return getBoolean("behind_https_proxy", false);
    }

    void setBehindHttpsProxy(boolean value) {
        putBoolean("behind_https_proxy", value);
    }

    String defaultServiceId() {
        return getString("default_service_id", "");
    }

    void setDefaultServiceId(String id) {
        putString("default_service_id", id == null ? "" : id);
    }

    String smtpHost() {
        return getString("smtp_host", "");
    }

    int smtpPort() {
        return getInt("smtp_port", 587);
    }

    String smtpUser() {
        return getString("smtp_user", "");
    }

    String smtpPassword() {
        return getString("smtp_password", "");
    }

    String smtpFrom() {
        return getString("smtp_from", "");
    }

    String smtpTo() {
        return getString("smtp_to", "");
    }

    boolean smtpStartTls() {
        return getBoolean("smtp_starttls", true);
    }

    boolean smtpSsl() {
        return getBoolean("smtp_ssl", false);
    }

    boolean smtpEnabled() {
        return !smtpHost().isEmpty() && !smtpTo().isEmpty();
    }

    int retentionDays() {
        return getInt("retention_days", 2);
    }

    int retentionMaxHours() {
        return getInt("retention_max_hours", 4);
    }

    long retentionMaxBytes() {
        return getInt("retention_max_gb", 6) * 1024L * 1024L * 1024L;
    }

    int maxProgramMinutes() {
        return getInt("max_program_minutes", 60);
    }

    boolean epgAutoRefresh() {
        return getBoolean("epg_auto_refresh", true);
    }

    void putSmtp(String host, int port, String user, String password, String from, String to,
                 boolean startTls, boolean ssl) {
        prefs.edit()
                .putString("smtp_host", host == null ? "" : host)
                .putInt("smtp_port", port)
                .putString("smtp_user", user == null ? "" : user)
                .putString("smtp_password", password == null ? "" : password)
                .putString("smtp_from", from == null ? "" : from)
                .putString("smtp_to", to == null ? "" : to)
                .putBoolean("smtp_starttls", startTls)
                .putBoolean("smtp_ssl", ssl)
                .apply();
    }
}
