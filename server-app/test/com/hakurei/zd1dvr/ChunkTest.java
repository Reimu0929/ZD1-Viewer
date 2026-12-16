package com.hakurei.zd1dvr;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

public final class ChunkTest {
    public static void main(String[] args) throws Exception {
        byte[] data = Files.readAllBytes(Paths.get(args[0]));
        final Map<String, Integer> seen = new LinkedHashMap<String, Integer>();
        EitParser parser = new EitParser(new EitParser.Sink() {
            @Override
            public void onEvent(EitParser.EitEvent event) {
                String key = event.serviceId + ":" + event.eventId + ":" + event.startAt;
                seen.put(key, 1);
            }
        });
        int step = args.length > 1 ? Integer.parseInt(args[1]) : 1000;
        for (int i = 0; i < data.length; i += step) {
            parser.feed(data, i, Math.min(step, data.length - i));
        }
        System.out.println("step=" + step + " events=" + seen.size());
        if (seen.isEmpty()) System.exit(1);
    }
}
