package com.hakurei.zd1dvr;

import android.hardware.usb.UsbManager;

import org.json.JSONObject;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Collects EIT (program guide) data from each tuned channel and stores it in
 * the programs table.
 *
 * <p>The EIT is transmitted in the clear, so this does not need the B-CAS card
 * or b25. It does need the tuner, so a scan yields to a recording.</p>
 */
final class EpgCollector {
    interface BusyCheck {
        boolean isRecording();
    }

    static final int CAPTURE_SECONDS = 25;

    private final DvrDatabase db;
    private final CoaxController coax;
    private final EventLog log;
    private final UsbManager usbManager;
    private final BusyCheck busy;
    private final Settings settings;
    private final LogoStore logos;

    private volatile boolean running;
    private volatile boolean stopRequested;
    private volatile long lastScanAt;
    private volatile int done;
    private volatile int total;
    private volatile String current = "";
    private volatile String lastError = "";

    private volatile HttpURLConnection connection;
    private volatile InputStream stream;
    private Thread thread;

    EpgCollector(DvrDatabase db, CoaxController coax, EventLog log, UsbManager usbManager,
                 Settings settings, BusyCheck busy, LogoStore logos) {
        this.db = db;
        this.coax = coax;
        this.log = log;
        this.usbManager = usbManager;
        this.settings = settings;
        this.busy = busy;
        this.logos = logos;
        this.lastScanAt = Util.parseLong(settings.getString("epg_last_scan", "0"), 0);
    }

    boolean isRunning() {
        return running;
    }

    long lastScanAt() {
        return lastScanAt;
    }

    synchronized boolean start() {
        if (running) return false;
        if (busy != null && busy.isRecording()) {
            lastError = "\u9332\u753B\u4E2D\u306FEPG\u3092\u53D6\u5F97\u3067\u304D\u307E\u305B\u3093";
            return false;
        }
        running = true;
        stopRequested = false;
        done = 0;
        total = 0;
        current = "";
        lastError = "";
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                scan();
            }
        }, "zd1-epg");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    void stop() {
        stopRequested = true;
        closeNetwork();
        Thread t = thread;
        if (t != null && t.isAlive() && t != Thread.currentThread()) {
            try {
                t.join(3000);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void scan() {
        try {
            coax.ensureReady(usbManager);
            List<Models.Channel> channels = db.listChannels();
            if (channels.isEmpty()) {
                lastError = "\u30C1\u30E3\u30F3\u30CD\u30EB\u304C\u672A\u8A2D\u5B9A\u3067\u3059";
                return;
            }
            total = channels.size();
            int indexed = 0;
            for (Models.Channel channel : channels) {
                indexed++;
                if (stopRequested) break;
                if (busy != null && busy.isRecording()) {
                    lastError = "\u9332\u753B\u958B\u59CB\u306E\u305F\u3081EPG\u53D6\u5F97\u3092\u4E2D\u65AD\u3057\u307E\u3057\u305F";
                    break;
                }
                current = channel.name;
                done = indexed;
                if (channel.frequencyHz <= 0) continue;
                try {
                    int count = capture(channel);
                    log.info("EPG " + channel.name + ": " + count + "\u4EF6\u53D6\u5F97");
                } catch (Exception e) {
                    if (!stopRequested) {
                        String message = e.getMessage() == null ? e.toString() : e.getMessage();
                        lastError = channel.name + ": " + message;
                        log.warn("EPG\u53D6\u5F97\u5931\u6557 " + channel.name + ": " + message);
                    }
                }
            }
            db.deleteProgramsBefore(Util.now() - 24L * 3600L * 1000L);
        } catch (Throwable t) {
            if (!stopRequested) {
                lastError = t.getMessage() == null ? t.toString() : t.getMessage();
                log.warn("EPG\u53D6\u5F97\u306B\u5931\u6557: " + lastError);
            }
        } finally {
            closeNetwork();
            if (!stopRequested) {
                lastScanAt = Util.now();
                settings.putString("epg_last_scan", String.valueOf(lastScanAt));
            }
            current = "";
            done = total;
            running = false;
        }
    }

    private int capture(Models.Channel channel) throws Exception {
        final Map<Integer, String> serviceIds = new LinkedHashMap<Integer, String>();
        for (Models.Service service : db.listServices()) {
            if (channel.name.equals(service.channelName)) {
                serviceIds.put(service.serviceId, service.id);
            }
        }
        final Map<String, Models.Program> programs = new LinkedHashMap<String, Models.Program>();
        EitParser parser = new EitParser(new EitParser.Sink() {
            @Override
            public void onEvent(EitParser.EitEvent event) {
                String serviceId = serviceIds.get(event.serviceId);
                if (serviceId == null) {
                    serviceId = event.originalNetworkId + ":" + event.transportStreamId
                            + ":" + event.serviceId;
                }
                Models.Program p = new Models.Program();
                p.serviceId = serviceId;
                p.eventId = event.eventId;
                p.startAtUtc = event.startAt;
                p.durationSec = event.durationSec;
                p.title = event.title;
                p.description = event.text;
                p.genre = event.genre;
                p.freeCa = event.freeCa;
                p.updatedAt = Util.now();
                String key = serviceId + ":" + event.eventId + ":" + event.startAt;
                Models.Program existing = programs.get(key);
                if (existing == null || existing.title.isEmpty()
                        || p.description.length() > existing.description.length()) {
                    programs.put(key, p);
                }
            }
        });
        try {
            HttpURLConnection conn = coax.openStream(channel.frequencyHz);
            connection = conn;
            InputStream input = conn.getInputStream();
            stream = input;
            long deadline = System.currentTimeMillis() + CAPTURE_SECONDS * 1000L;
            byte[] buffer = new byte[188 * 200];
            while (!stopRequested && System.currentTimeMillis() < deadline) {
                int read;
                try {
                    read = input.read(buffer);
                } catch (Exception e) {
                    break;
                }
                if (read < 0) break;
                if (logos != null) logos.feed(buffer, 0, read);
                parser.feed(buffer, 0, read);
            }
        } finally {
            closeNetwork();
        }
        List<Models.Program> list = new ArrayList<Models.Program>(programs.values());
        db.upsertPrograms(list);
        return list.size();
    }

    private void closeNetwork() {
        InputStream input = stream;
        stream = null;
        if (input != null) {
            try {
                input.close();
            } catch (Exception ignored) {
            }
        }
        HttpURLConnection conn = connection;
        connection = null;
        if (conn != null) {
            try {
                conn.disconnect();
            } catch (Exception ignored) {
            }
        }
    }

    JSONObject statusJson() throws Exception {
        JSONObject json = new JSONObject();
        json.put("scanning", running);
        json.put("lastScanAt", lastScanAt);
        json.put("lastError", lastError);
        json.put("done", done);
        json.put("total", total);
        json.put("channel", current);
        json.put("programs", db.countPrograms());
        json.put("captureSeconds", CAPTURE_SECONDS);
        return json;
    }
}
