package com.hakurei.zd1dvr;

import java.util.ArrayList;
import java.util.List;

/** Contiguous recording parts for one validated programme. */
final class ReservationPlan {
    private static final int PART_SECONDS = 15 * 60;
    private static final int MIN_SECONDS = 60;

    private ReservationPlan() {
    }

    static List<Models.Reservation> split(String serviceId, long startAt, int durationSec,
                                         String title, long now) {
        if (durationSec < MIN_SECONDS) throw new IllegalArgumentException("durationSec");
        // Leave at least one minute for the last part. A shorter tail belongs
        // to the preceding part and must not create a zero-length reservation.
        int count = 1 + (durationSec - MIN_SECONDS) / PART_SECONDS;
        List<Models.Reservation> parts = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            boolean last = i == count - 1;
            Models.Reservation r = new Models.Reservation();
            r.serviceId = serviceId;
            r.startAtUtc = startAt + i * PART_SECONDS * 1000L;
            r.durationSec = last ? durationSec - i * PART_SECONDS : PART_SECONDS;
            r.marginBeforeSec = 30;
            r.marginAfterSec = last ? 5 : 0;
            r.title = count == 1 ? title : title + " (" + (i + 1) + "/" + count + ")";
            r.createdAt = now;
            r.updatedAt = now;
            parts.add(r);
        }
        return parts;
    }
}
