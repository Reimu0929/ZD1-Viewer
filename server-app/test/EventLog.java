package com.hakurei.zd1dvr;

/** Host-side stub so TsSanitizer can be tested without Android. */
final class EventLog {
    void info(String message) {
        System.out.println("[INFO] " + message);
    }

    void warn(String message) {
        System.out.println("[WARN] " + message);
    }

    void error(String message) {
        System.out.println("[ERROR] " + message);
    }
}
