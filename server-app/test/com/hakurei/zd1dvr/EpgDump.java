package com.hakurei.zd1dvr;

import java.io.File;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

/**
 * Host-side smoke test for the EIT parser.
 *
 * <p>Usage: java com.hakurei.zd1dvr.EpgDump sample_clear_b25.ts [limit]</p>
 */
public final class EpgDump {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("usage: EpgDump <file.ts> [limit]");
            System.exit(2);
        }
        int limit = args.length > 1 ? Integer.parseInt(args[1]) : 25;
        byte[] data = Files.readAllBytes(new File(args[0]).toPath());
        final Map<String, EitParser.EitEvent> events = new LinkedHashMap<String, EitParser.EitEvent>();
        long started = System.currentTimeMillis();
        EitParser.feedFile(data, new EitParser.Sink() {
            @Override
            public void onEvent(EitParser.EitEvent event) {
                String key = event.serviceId + ":" + event.eventId + ":" + event.startAt;
                EitParser.EitEvent previous = events.get(key);
                if (previous == null || previous.title.isEmpty()) {
                    events.put(key, event);
                }
            }
        });
        SimpleDateFormat format = new SimpleDateFormat("MM/dd HH:mm");
        format.setTimeZone(TimeZone.getTimeZone("Asia/Tokyo"));

        int japanese = 0;
        int index = 0;
        System.out.println("events=" + events.size() + " ms=" + (System.currentTimeMillis() - started));
        for (EitParser.EitEvent event : events.values()) {
            for (int i = 0; i < event.title.length(); i++) {
                if (event.title.charAt(i) > 0x7F) {
                    japanese++;
                    break;
                }
            }
            if (index++ < limit) {
                System.out.println(String.format("%04x %5d %s %4dm %-12s %s | %s",
                        event.serviceId, event.eventId,
                        format.format(new Date(event.startAt)), event.durationSec / 60,
                        event.genre, event.title,
                        event.text.length() > 60 ? event.text.substring(0, 60) : event.text));
            }
        }
        if (events.isEmpty()) {
            System.err.println("no EIT events parsed");
            System.exit(1);
        }
        if (japanese == 0) {
            System.err.println("no Japanese titles decoded");
            System.exit(1);
        }
        System.out.println("japanese_titles=" + japanese);
    }
}
