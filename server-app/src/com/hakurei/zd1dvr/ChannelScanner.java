package com.hakurei.zd1dvr;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

final class ChannelScanner {
    static final class Summary {
        int channels;
        int services;
        String defaultServiceId = "";
        String error = "";
        boolean ok;
    }

    private final DvrDatabase db;
    private final Settings settings;
    private final EventLog log;

    ChannelScanner(DvrDatabase db, Settings settings, EventLog log) {
        this.db = db;
        this.settings = settings;
        this.log = log;
    }

    Summary parse(String json) {
        Summary summary = new Summary();
        try {
            JSONObject root = new JSONObject(json);
            JSONArray results = root.optJSONArray("results");
            if (results == null) {
                throw new Exception("scan JSONにresultsがありません");
            }
            List<Models.Channel> channels = new ArrayList<Models.Channel>();
            List<Models.Service> services = new ArrayList<Models.Service>();
            Set<String> seenChannels = new HashSet<String>();
            Set<String> seenServices = new HashSet<String>();
            long now = Util.now();

            for (int i = 0; i < results.length(); i++) {
                JSONObject result = results.optJSONObject(i);
                if (result == null) continue;
                String status = result.optString("status", "");
                if (status != null && status.length() > 0
                        && !"ok".equalsIgnoreCase(status) && !"locked".equalsIgnoreCase(status)
                        && !"found".equalsIgnoreCase(status)) {
                    continue;
                }
                JSONObject analysis = result.optJSONObject("analysis");
                JSONObject transport = analysis == null ? null : analysis.optJSONObject("transport");
                int networkId = transport == null ? 0 : transport.optInt("network_id", 0);
                int tsId = transport == null ? 0 : transport.optInt("transport_stream_id", 0);
                String channelName = result.optString("channel", "");
                long frequency = frequencyOf(result, analysis, channelName);
                if (channelName.isEmpty()) channelName = String.valueOf(frequency);

                if (seenChannels.add(channelName)) {
                    Models.Channel channel = new Models.Channel();
                    channel.name = channelName;
                    channel.frequencyHz = frequency;
                    channel.networkId = networkId;
                    channel.transportStreamId = tsId;
                    channel.lastScannedAt = now;
                    channels.add(channel);
                }

                List<JSONObject> found = new ArrayList<JSONObject>();
                JSONArray directServices = transport == null ? null : transport.optJSONArray("services");
                if (directServices != null && directServices.length() > 0) {
                    for (int j = 0; j < directServices.length(); j++) {
                        JSONObject service = directServices.optJSONObject(j);
                        if (service != null) found.add(service);
                    }
                } else {
                    collectServiceObjects(analysis, found, new HashSet<JSONObject>());
                }
                for (JSONObject serviceObject : found) {
                    int serviceId = serviceObject.optInt("service_id", -1);
                    if (serviceId < 0) continue;
                    String id = networkId + ":" + tsId + ":" + serviceId;
                    if (!seenServices.add(id)) continue;
                    Models.Service service = new Models.Service();
                    service.id = id;
                    service.channelName = channelName;
                    service.serviceId = serviceId;
                    service.name = serviceObject.optString("name", "");
                    service.provider = serviceObject.optString("provider", "");
                    service.type = serviceObject.optInt("service_type", 0);
                    service.partial = serviceObject.optBoolean("partial_reception", false);
                    service.lastScannedAt = now;
                    service.available = true;
                    services.add(service);
                }
            }

            if (services.isEmpty()) {
                throw new Exception("サービスが見つかりませんでした（ch21/ch22の受信を確認してください）");
            }

            String defaultId = settings.defaultServiceId();
            Models.Service chosen = null;
            for (Models.Service service : services) {
                if (service.id.equals(defaultId)) {
                    chosen = service;
                    break;
                }
            }
            if (chosen == null) {
                for (Models.Service service : services) {
                    if (service.type == 0x01 && !service.partial && !service.name.isEmpty()) {
                        chosen = service;
                        break;
                    }
                }
            }
            if (chosen == null) {
                for (Models.Service service : services) {
                    if (service.type == 0x01 && !service.partial) {
                        chosen = service;
                        break;
                    }
                }
            }
            if (chosen == null) chosen = services.get(0);
            for (Models.Service service : services) {
                service.defaultFlag = service.id.equals(chosen.id);
            }
            db.replaceScan(channels, services, chosen.id);
            settings.setDefaultServiceId(chosen.id);

            summary.ok = true;
            summary.channels = channels.size();
            summary.services = services.size();
            summary.defaultServiceId = chosen.id;
            log.info("スキャン結果: channels=" + channels.size() + " services=" + services.size()
                    + " default=" + chosen.id + " " + chosen.name);
            return summary;
        } catch (Exception e) {
            summary.error = e.getMessage() == null ? e.toString() : e.getMessage();
            log.error("スキャン結果の保存に失敗: " + summary.error);
            return summary;
        }
    }

    private static void collectServiceObjects(JSONObject object, List<JSONObject> out, Set<JSONObject> seen) {
        if (object == null || seen.contains(object)) return;
        seen.add(object);
        if (object.has("service_id")) {
            out.add(object);
        }
        JSONArray names = object.names();
        if (names == null) return;
        for (int i = 0; i < names.length(); i++) {
            String name = names.optString(i);
            Object value = object.opt(name);
            if (value instanceof JSONObject) {
                collectServiceObjects((JSONObject) value, out, seen);
            } else if (value instanceof JSONArray) {
                JSONArray array = (JSONArray) value;
                for (int j = 0; j < array.length(); j++) {
                    Object child = array.opt(j);
                    if (child instanceof JSONObject) {
                        collectServiceObjects((JSONObject) child, out, seen);
                    }
                }
            }
        }
    }

    private static long frequencyOf(JSONObject result, JSONObject analysis, String channelName) {
        JSONObject properties = result.optJSONObject("properties");
        if (properties != null) {
            JSONArray names = properties.names();
            if (names != null) {
                for (int i = 0; i < names.length(); i++) {
                    String key = names.optString(i);
                    if (key == null) continue;
                    String upper = key.toUpperCase(java.util.Locale.US);
                    if (upper.contains("FREQ")) {
                        long value = Util.parseLong(properties.optString(key, ""), 0);
                        if (value > 0) {
                            return normalizeHz(value);
                        }
                    }
                }
            }
        }
        long nested = findFrequency(analysis);
        if (nested > 0) return normalizeHz(nested);
        int channel = Util.parseInt(channelName, 0);
        if (channel >= 13 && channel <= 62) {
            return 473142857L + (channel - 13) * 6000000L;
        }
        return 0;
    }

    private static long findFrequency(Object object) {
        if (object instanceof JSONObject) {
            JSONObject json = (JSONObject) object;
            JSONArray names = json.names();
            if (names == null) return 0;
            for (int i = 0; i < names.length(); i++) {
                String key = names.optString(i);
                if (key == null) continue;
                String lower = key.toLowerCase(java.util.Locale.US);
                if (lower.equals("frequency_hz") || lower.equals("frequency")) {
                    long value = Util.parseLong(json.optString(key, ""), 0);
                    if (value > 100000) return value;
                }
                Object child = json.opt(key);
                if (child instanceof JSONObject || child instanceof JSONArray) {
                    long value = findFrequency(child);
                    if (value > 0) return value;
                }
            }
        } else if (object instanceof JSONArray) {
            JSONArray array = (JSONArray) object;
            for (int i = 0; i < array.length(); i++) {
                long value = findFrequency(array.opt(i));
                if (value > 0) return value;
            }
        }
        return 0;
    }

    private static long normalizeHz(long value) {
        if (value > 0 && value < 10000000L) {
            return value * 1000L;
        }
        return value;
    }
}
