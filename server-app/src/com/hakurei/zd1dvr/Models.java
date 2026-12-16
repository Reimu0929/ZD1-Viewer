package com.hakurei.zd1dvr;

final class Models {
    static final String RECORDING_RECORDING = "recording";
    static final String RECORDING_PENDING = "pending";
    static final String RECORDING_TRANSCODING = "transcoding";
    static final String RECORDING_COMPLETED = "completed";
    static final String RECORDING_PARTIAL = "partial";
    static final String RECORDING_CORRUPT = "corrupt";
    static final String RECORDING_FAILED = "failed";
    static final String RECORDING_DELETED = "deleted";

    static final String MOVE_AVAILABLE = "available";
    static final String MOVE_TICKET_ISSUED = "ticket_issued";
    static final String MOVE_DOWNLOADING = "downloading";
    static final String MOVE_MOVED = "moved";
    static final String MOVE_DELETED = "deleted";

    static final int COPY_NEVER = 1;
    static final int COPY_ONCE = 2;
    static final int COPY_NO_MORE = 3;
    static final int COPY_FREE = 4;

    private Models() {
    }

    static final class Channel {
        String name = "";
        long frequencyHz;
        int networkId;
        int transportStreamId;
        long lastScannedAt;
    }

    static final class Service {
        String id = "";
        String channelName = "";
        int serviceId;
        String name = "";
        String provider = "";
        int type;
        boolean partial;
        boolean defaultFlag;
        boolean available = true;
        long lastScannedAt;
    }

    static final class Reservation {
        String id = "";
        String serviceId = "";
        long startAtUtc;
        int durationSec;
        int marginBeforeSec;
        int marginAfterSec;
        String title = "";
        String status = "scheduled";
        int retryCount;
        String lastError = "";
        long createdAt;
        long updatedAt;
    }

    static final class Recording {
        String id = "";
        String reservationId = "";
        String serviceId = "";
        String title = "";
        long startAtUtc;
        long endAtUtc;
        long durationMs;
        long sizeBytes;
        String path = "";
        String sha256 = "";
        String status = RECORDING_RECORDING;
        String moveState = MOVE_AVAILABLE;
        String videoCodec = "";
        String audioCodec = "";
        int width;
        int height;
        double fps;
        int bitrate;
        String thumbnailPath = "";
        int copyControl = COPY_ONCE;
        long createdAt;
        long completedAt;
        long downloadedAt;
        long movedAt;
        long deletedAt;
        String deleteReason = "";
        int transcodeProgress;
        String error = "";
        long frequencyHz;
    }

    static final class Chapter {
        long id;
        String recordingId = "";
        long startMs;
        long endMs;
        String title = "";
        String type = "manual";
        String source = "manual";
        long createdAt;
    }

    static final class Program {
        String serviceId = "";
        int eventId;
        long startAtUtc;
        int durationSec;
        String title = "";
        String description = "";
        String genre = "";
        boolean freeCa;
        long updatedAt;
    }

    static final class Auth {
        byte[] passwordHash;
        byte[] salt;
        int iterations;
        long createdAt;
        long updatedAt;
        long lastLoginAt;
    }

    static final class Session {
        String id = "";
        String tokenHash = "";
        String csrfToken = "";
        long createdAt;
        long expiresAt;
        long lastSeenAt;
        String userAgent = "";
        long revokedAt;
    }

    static final class Ticket {
        String id = "";
        String recordingId = "";
        String tokenHash = "";
        String sessionId = "";
        long createdAt;
        long expiresAt;
        long usedAt;
    }
}
