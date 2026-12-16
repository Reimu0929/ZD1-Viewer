package com.hakurei.zd1dvr;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.zip.CRC32;

/**
 * Captures channel logos from the broadcast.
 *
 * <p>The PNG logos are carried in the Common Data Table (CDT, PID 0x0029,
 * table 0xC8, data_type 1). The SDT (PID 0x0011) carries a logo transmission
 * descriptor (0xCF) that associates a service with a logo_id. Broadcasters
 * send the logos infrequently (tens of minutes), so this runs while recording
 * and during EPG scans and fills in over time.</p>
 */
final class LogoStore {
    private static final int PID_SDT = 0x0011;
    private static final int PID_CDT = 0x0029;
    private static final int TABLE_CDT = 0xC8;
    private static final int TABLE_SDT_ACTUAL = 0x42;
    private static final int TABLE_SDT_OTHER = 0x46;
    private static final int DESC_LOGO_TRANSMISSION = 0xCF;

    private final File dir;
    private final File mapFile;
    private final EventLog log;
    private final Map<String, String> serviceLogos = new HashMap<String, String>();
    private final Map<Integer, ByteArrayOutputStream> sections =
            new HashMap<Integer, ByteArrayOutputStream>();
    private final byte[] packet = new byte[188];
    private int packetFill;

    LogoStore(StorageManager storage, EventLog log) {
        this.dir = storage.logosDir();
        this.mapFile = new File(dir, "map.json");
        this.log = log;
        load();
        repairLogos();
    }

    /** Returns the PNG path for a service, or "" when none has been received. */
    synchronized String logoPath(String serviceId) {
        String value = serviceLogos.get(serviceId);
        if (value == null || value.isEmpty()) return "";
        String[] parts = value.split(":");
        if (parts.length < 2) return "";
        int originalNetworkId = Util.parseInt(parts[0], 0);
        int logoId = Util.parseInt(parts[1], 0);
        for (int type = 0; type < 6; type++) {
            File file = new File(dir, originalNetworkId + "_" + logoId + "_" + type + ".png");
            if (file.isFile() && file.length() > 0) {
                return file.getAbsolutePath();
            }
        }
        return "";
    }

    synchronized void feed(byte[] data, int offset, int length) {
        if (data == null || length <= 0) return;
        int index = offset;
        int end = offset + length;
        while (index < end) {
            if (packetFill == 0 && end - index >= 188) {
                processPacket(data, index);
                index += 188;
                continue;
            }
            int need = 188 - packetFill;
            int take = Math.min(need, end - index);
            System.arraycopy(data, index, packet, packetFill, take);
            packetFill += take;
            index += take;
            if (packetFill == 188) {
                processPacket(packet, 0);
                packetFill = 0;
            }
        }
    }

    private void processPacket(byte[] p, int at) {
        if ((p[at] & 0xFF) != 0x47) return;
        int pid = ((p[at + 1] & 0x1F) << 8) | (p[at + 2] & 0xFF);
        if (pid != PID_CDT && pid != PID_SDT) return;
        boolean pusi = (p[at + 1] & 0x40) != 0;
        int afc = (p[at + 3] >> 4) & 0x3;
        int pos = 4;
        if ((afc & 0x2) != 0) {
            pos += 1 + (p[at + pos] & 0xFF);
        }
        if ((afc & 0x1) == 0 || pos >= 188) return;

        ByteArrayOutputStream buffer = sections.get(pid);
        if (pusi) {
            if (buffer != null) buffer.reset();
        } else if (buffer == null) {
            return;
        }
        if (buffer == null) {
            buffer = new ByteArrayOutputStream();
            sections.put(pid, buffer);
        }
        if (pusi) {
            int pointer = p[at + pos] & 0xFF;
            pos++;
            pos += pointer;
            if (pos >= 188) return;
        }
        buffer.write(p, at + pos, 188 - pos);

        while (buffer.size() >= 3) {
            byte[] all = buffer.toByteArray();
            int total = 3 + (((all[1] & 0x0F) << 8) | (all[2] & 0xFF));
            if (total > 4096) {
                buffer.reset();
                break;
            }
            if (all.length < total) break;
            byte[] section = new byte[total];
            System.arraycopy(all, 0, section, 0, total);
            if (all.length > total) {
                buffer.reset();
                buffer.write(all, total, all.length - total);
            } else {
                buffer.reset();
            }
            if (pid == PID_CDT) {
                handleCdt(section);
            } else {
                handleSdt(section);
            }
        }
    }

    private void handleCdt(byte[] section) {
        if (section.length < 12 || (section[0] & 0xFF) != TABLE_CDT) return;
        // Long-form section: table_id, length, table_id_extension, version,
        // section_number, last_section_number.
        int start = 8;
        int end = section.length - 4;
        if (start + 5 > end) return;
        int originalNetworkId = ((section[start] & 0xFF) << 8) | (section[start + 1] & 0xFF);
        int dataType = section[start + 2] & 0xFF;
        int descriptorLength = ((section[start + 3] & 0x0F) << 8) | (section[start + 4] & 0xFF);
        int module = start + 5 + descriptorLength;
        if (dataType != 0x01 || module + 7 > end) return;
        int logoType = section[module] & 0xFF;
        int logoId = ((section[module + 1] & 0x01) << 8) | (section[module + 2] & 0xFF);
        int dataSize = ((section[module + 5] & 0xFF) << 8) | (section[module + 6] & 0xFF);
        int png = module + 7;
        if (logoType > 5 || dataSize <= 8 || png + dataSize > end) return;
        if ((section[png] & 0xFF) != 0x89 || section[png + 1] != 'P'
                || section[png + 2] != 'N' || section[png + 3] != 'G') {
            return;
        }
        File file = new File(dir, originalNetworkId + "_" + logoId + "_" + logoType + ".png");
        try {
            byte[] raw = Arrays.copyOfRange(section, png, png + dataSize);
            byte[] complete = withPalette(raw);
            FileOutputStream out = new FileOutputStream(file);
            try {
                out.write(complete);
            } finally {
                out.close();
            }
            if (log != null) {
                log.info("チャンネルロゴ取得: network=" + originalNetworkId
                        + " logo=" + logoId + " type=" + logoType + " " + dataSize + "B");
            }
        } catch (Exception e) {
            if (log != null) log.warn("ロゴ保存失敗: " + e.getMessage());
        }
    }

    private void handleSdt(byte[] section) {
        if (section.length < 11) return;
        int tableId = section[0] & 0xFF;
        if (tableId != TABLE_SDT_ACTUAL && tableId != TABLE_SDT_OTHER) return;
        int transportStreamId = ((section[3] & 0xFF) << 8) | (section[4] & 0xFF);
        int originalNetworkId = ((section[8] & 0xFF) << 8) | (section[9] & 0xFF);
        int p = 11;
        int end = section.length - 4;
        boolean changed = false;
        while (p + 5 <= end) {
            int serviceId = ((section[p] & 0xFF) << 8) | (section[p + 1] & 0xFF);
            int descLength = ((section[p + 3] & 0x0F) << 8) | (section[p + 4] & 0xFF);
            int d = p + 5;
            int descEnd = d + descLength;
            if (descEnd > end) break;
            while (d + 2 <= descEnd) {
                int tag = section[d] & 0xFF;
                int length = section[d + 1] & 0xFF;
                int body = d + 2;
                if (body + length > descEnd) break;
                if (tag == DESC_LOGO_TRANSMISSION && length >= 3) {
                    int type = section[body] & 0xFF;
                    if (type == 0x01 || type == 0x02) {
                        int logoId = ((section[body + 1] & 0x01) << 8)
                                | (section[body + 2] & 0xFF);
                        String key = originalNetworkId + ":" + transportStreamId + ":" + serviceId;
                        String value = originalNetworkId + ":" + logoId;
                        if (!value.equals(serviceLogos.get(key))) {
                            serviceLogos.put(key, value);
                            changed = true;
                        }
                    }
                }
                d = body + length;
            }
            p = p + 5 + descLength;
        }
        if (changed) save();
    }

    /**
     * CDT logos are indexed PNGs without a PLTE chunk; ARIB receivers use the
     * default STD-B24 CLUT. Browsers refuse such a PNG, so add the palette.
     */
    private void repairLogos() {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File file : files) {
            if (!file.isFile() || !file.getName().toLowerCase(java.util.Locale.US).endsWith(".png")) {
                continue;
            }
            try {
                byte[] raw;
                FileInputStream in = new FileInputStream(file);
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int read;
                try {
                    while ((read = in.read(buffer)) > 0) bytes.write(buffer, 0, read);
                    raw = bytes.toByteArray();
                } finally {
                    in.close();
                }
                byte[] fixed = withPalette(raw);
                if (fixed.length != raw.length) {
                    FileOutputStream out = new FileOutputStream(file);
                    try {
                        out.write(fixed);
                    } finally {
                        out.close();
                    }
                    if (log != null) log.info("チャンネルロゴに既定CLUTを付加: " + file.getName());
                }
            } catch (Exception e) {
                if (log != null) log.warn("ロゴ修復失敗: " + file.getName() + " " + e.getMessage());
            }
        }
    }

    static byte[] withPalette(byte[] png) {
        if (png == null || png.length < 33) return png;
        if ((png[0] & 0xFF) != 0x89 || png[1] != 'P' || png[2] != 'N' || png[3] != 'G') return png;
        if (!"IHDR".equals(new String(png, 12, 4, java.nio.charset.StandardCharsets.US_ASCII))) return png;
        if ((png[25] & 0xFF) != 3) return png;
        if (hasChunk(png, 33, "PLTE")) return png;

        byte[] plte = new byte[256 * 3];
        byte[] trns = new byte[256];
        for (int i = 0; i < 256; i++) {
            int[] color = i < 128 ? DEFAULT_CLUT[i] : new int[]{0, 0, 0, 0};
            plte[i * 3] = (byte) color[0];
            plte[i * 3 + 1] = (byte) color[1];
            plte[i * 3 + 2] = (byte) color[2];
            trns[i] = (byte) color[3];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(png.length + 12 + plte.length + 12 + trns.length);
        out.write(png, 0, 33);
        writeChunk(out, "PLTE", plte);
        writeChunk(out, "tRNS", trns);
        out.write(png, 33, png.length - 33);
        return out.toByteArray();
    }

    private static boolean hasChunk(byte[] png, int start, String name) {
        int p = start;
        while (p + 12 <= png.length) {
            int length = ((png[p] & 0xFF) << 24) | ((png[p + 1] & 0xFF) << 16)
                    | ((png[p + 2] & 0xFF) << 8) | (png[p + 3] & 0xFF);
            if (length < 0 || p + 12 + length > png.length) return false;
            String type = new String(png, p + 4, 4, java.nio.charset.StandardCharsets.US_ASCII);
            if (name.equals(type)) return true;
            if ("IDAT".equals(type) || "IEND".equals(type)) return false;
            p += 12 + length;
        }
        return false;
    }

    private static void writeChunk(ByteArrayOutputStream out, String name, byte[] data) {
        int length = data.length;
        out.write((length >>> 24) & 0xFF);
        out.write((length >>> 16) & 0xFF);
        out.write((length >>> 8) & 0xFF);
        out.write(length & 0xFF);
        byte[] nameBytes = name.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        out.write(nameBytes, 0, nameBytes.length);
        out.write(data, 0, data.length);
        CRC32 crc = new CRC32();
        crc.update(nameBytes);
        crc.update(data);
        long value = crc.getValue();
        out.write((int) ((value >>> 24) & 0xFF));
        out.write((int) ((value >>> 16) & 0xFF));
        out.write((int) ((value >>> 8) & 0xFF));
        out.write((int) (value & 0xFF));
    }

    private static final int[][] DEFAULT_CLUT = buildDefaultClut();

    private static int[][] buildDefaultClut() {
        int[][] opaque = {
                {0, 0, 0}, {255, 0, 0}, {0, 255, 0}, {255, 255, 0},
                {0, 0, 255}, {255, 0, 255}, {0, 255, 255}, {255, 255, 255},
                {0, 0, 0}, {170, 0, 0}, {0, 170, 0}, {170, 170, 0},
                {0, 0, 170}, {170, 0, 170}, {0, 170, 170}, {170, 170, 170},
                {0, 0, 85}, {0, 85, 0}, {0, 85, 85}, {0, 85, 170},
                {0, 85, 255}, {0, 170, 85}, {0, 170, 255}, {0, 255, 85},
                {0, 255, 170}, {85, 0, 0}, {85, 0, 85}, {85, 0, 170},
                {85, 0, 255}, {85, 85, 0}, {85, 85, 85}, {85, 85, 170},
                {85, 85, 255}, {85, 170, 0}, {85, 170, 85}, {85, 170, 170},
                {85, 170, 255}, {85, 255, 0}, {85, 255, 85}, {85, 255, 170},
                {85, 255, 255}, {170, 0, 85}, {170, 0, 255}, {170, 85, 0},
                {170, 85, 85}, {170, 85, 170}, {170, 85, 255}, {170, 170, 85},
                {170, 170, 255}, {170, 255, 0}, {170, 255, 85}, {170, 255, 170},
                {170, 255, 255}, {255, 0, 85}, {255, 0, 170}, {255, 85, 0},
                {255, 85, 85}, {255, 85, 170}, {255, 85, 255}, {255, 170, 0},
                {255, 170, 85}, {255, 170, 170}, {255, 170, 255}, {255, 255, 85},
                {255, 255, 170}
        };
        int[][] table = new int[128][4];
        for (int i = 0; i < 65; i++) {
            table[i] = new int[]{opaque[i][0], opaque[i][1], opaque[i][2], i == 8 ? 0 : 255};
        }
        for (int i = 65; i < 128; i++) {
            int from = i < 73 ? i - 65 : i - 64;
            table[i] = new int[]{opaque[from][0], opaque[from][1], opaque[from][2], 128};
        }
        return table;
    }

    private void load() {
        try {
            if (!mapFile.isFile()) return;
            FileInputStream in = new FileInputStream(mapFile);
            String text;
            try {
                text = Util.readAll(in);
            } finally {
                in.close();
            }
            JSONObject json = new JSONObject(text);
            Iterator<String> keys = json.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                serviceLogos.put(key, json.optString(key, ""));
            }
        } catch (Exception ignored) {
        }
    }

    private void save() {
        try {
            JSONObject json = new JSONObject();
            for (Map.Entry<String, String> entry : serviceLogos.entrySet()) {
                json.put(entry.getKey(), entry.getValue());
            }
            FileOutputStream out = new FileOutputStream(mapFile);
            try {
                out.write(json.toString().getBytes("UTF-8"));
            } finally {
                out.close();
            }
        } catch (Exception e) {
            if (log != null) log.warn("ロゴマップ保存失敗: " + e.getMessage());
        }
    }
}
