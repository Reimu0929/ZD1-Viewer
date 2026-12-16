package com.hakurei.zd1dvr;

/**
 * Parses ARIB EIT sections (PID 0x12) out of a Transport Stream and reports
 * present/following and schedule events for every service in the multiplex.
 *
 * <p>The EIT is carried in the clear, so no B-CAS card or descrambling is
 * needed to collect the program guide.</p>
 */
final class EitParser {
    interface Sink {
        void onEvent(EitEvent event);
    }

    static final class EitEvent {
        int serviceId;
        int transportStreamId;
        int originalNetworkId;
        int eventId;
        long startAt;
        int durationSec;
        boolean freeCa;
        String title = "";
        String text = "";
        String genre = "";
    }

    private static final int TS_PACKET = 188;
    private static final int EIT_PID = 0x12;
    private static final int MAX_SECTION = 4096;

    private static final String[] GENRES = {
            "\u30CB\u30E5\u30FC\u30B9/\u5831\u9053",          // news/report
            "\u30B9\u30DD\u30FC\u30C4",                       // sports
            "\u60C5\u5831/\u30EF\u30A4\u30C9\u30B7\u30E7\u30FC", // information
            "\u30C9\u30E9\u30DE",                             // drama
            "\u97F3\u697D",                                   // music
            "\u30D0\u30E9\u30A8\u30C6\u30A3",                 // variety
            "\u6620\u753B",                                   // movie
            "\u30A2\u30CB\u30E1/\u7279\u64AE",                // anime
            "\u30C9\u30AD\u30E5\u30E1\u30F3\u30BF\u30EA\u30FC", // documentary
            "\u5287\u5834/\u516C\u6F14",                      // theatre
            "\u8DA3\u5473/\u6559\u80B2",                      // hobby/education
            "\u798F\u7949",                                   // welfare
            "\u4E88\u5099",                                   // reserved
            "\u4E88\u5099",                                   // reserved
            "\u62E1\u5F35",                                   // extended
            "\u305D\u306E\u4ED6",                             // other
    };

    private static final int[] CRC_TABLE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            int crc = i << 24;
            for (int bit = 0; bit < 8; bit++) {
                crc = (crc & 0x80000000) != 0 ? (crc << 1) ^ 0x04C11DB7 : crc << 1;
            }
            CRC_TABLE[i] = crc;
        }
    }

    private final Sink sink;
    private final byte[] section = new byte[MAX_SECTION];
    private final byte[] carry = new byte[TS_PACKET];
    private int carryLength;
    private int filled;
    private int needed;

    EitParser(Sink sink) {
        this.sink = sink;
    }

    void feed(byte[] data, int offset, int length) {
        if (data == null || length <= 0) return;
        int end = Math.min(data.length, offset + length);
        int i = Math.max(0, offset);
        while (i < end) {
            if (carryLength == 0) {
                while (i < end && (data[i] & 0xFF) != 0x47) {
                    i++;
                }
                if (i >= end) return;
                if (end - i >= TS_PACKET) {
                    parsePacket(data, i);
                    i += TS_PACKET;
                    continue;
                }
            }
            int copy = Math.min(TS_PACKET - carryLength, end - i);
            System.arraycopy(data, i, carry, carryLength, copy);
            carryLength += copy;
            i += copy;
            if (carryLength == TS_PACKET) {
                if ((carry[0] & 0xFF) == 0x47) {
                    parsePacket(carry, 0);
                }
                carryLength = 0;
            }
        }
    }

    private void parsePacket(byte[] data, int at) {
        int pid = ((data[at + 1] & 0x1F) << 8) | (data[at + 2] & 0xFF);
        if (pid != EIT_PID) return;

        boolean start = (data[at + 1] & 0x40) != 0;
        int afc = (data[at + 3] >> 4) & 0x03;
        int offset = at + 4;
        if ((afc & 0x02) != 0) {
            offset += 1 + (data[offset] & 0xFF);
        }
        if ((afc & 0x01) == 0 || offset >= at + TS_PACKET) return;

        if (start) {
            // A new section starts here. Anything left over was truncated.
            int pointer = data[offset] & 0xFF;
            offset += 1 + pointer;
            filled = 0;
            needed = 0;
            if (offset >= at + TS_PACKET) return;
        }
        append(data, offset, at + TS_PACKET);
    }

    private void append(byte[] data, int from, int to) {
        while (from < to) {
            if (filled < 3) {
                int copy = Math.min(3 - filled, to - from);
                System.arraycopy(data, from, section, filled, copy);
                filled += copy;
                from += copy;
                if (filled < 3) return;
                needed = 3 + (((section[1] & 0x0F) << 8) | (section[2] & 0xFF));
                if (needed < 7 || needed > MAX_SECTION) {
                    filled = 0;
                    needed = 0;
                    return;
                }
            }
            int copy = Math.min(needed - filled, to - from);
            System.arraycopy(data, from, section, filled, copy);
            filled += copy;
            from += copy;
            if (filled == needed) {
                parseSection(section, needed);
                filled = 0;
                needed = 0;
            }
        }
    }

    private void parseSection(byte[] s, int length) {
        int tableId = s[0] & 0xFF;
        if (tableId != 0x4E && (tableId < 0x50 || tableId > 0x6F)) return;
        if (length < 3 + 11 + 4) return;
        if (!crcValid(s, length)) return;

        int serviceId = u16(s, 3);
        int transportStreamId = u16(s, 8);
        int originalNetworkId = u16(s, 10);
        int stop = length - 4;
        int p = 14;
        while (p + 12 <= stop) {
            int eventId = u16(s, p);
            long startAt = mjdToUtc(s, p + 2);
            int duration = bcd(s[p + 7]) * 3600 + bcd(s[p + 8]) * 60 + bcd(s[p + 9]);
            if (startAt <= 0 || duration < 0) {
                p += 12;
                continue;
            }
            boolean freeCa = (s[p + 10] & 0x10) == 0;
            int descriptorLength = ((s[p + 10] & 0x0F) << 8) | (s[p + 11] & 0xFF);
            if (p + 12 + descriptorLength > stop) break;

            EitEvent event = new EitEvent();
            event.serviceId = serviceId;
            event.transportStreamId = transportStreamId;
            event.originalNetworkId = originalNetworkId;
            event.eventId = eventId;
            event.startAt = startAt;
            event.durationSec = duration;
            event.freeCa = freeCa;
            parseDescriptors(s, p + 12, p + 12 + descriptorLength, event);
            if (!event.title.isEmpty() && sink != null) {
                sink.onEvent(event);
            }
            p += 12 + descriptorLength;
        }
    }

    private static void parseDescriptors(byte[] s, int from, int to, EitEvent event) {
        int p = from;
        while (p + 2 <= to) {
            int tag = s[p] & 0xFF;
            int length = s[p + 1] & 0xFF;
            if (p + 2 + length > to) break;
            int body = p + 2;
            if (tag == 0x4D && length >= 5) {
                parseShortEvent(s, body, length, event);
            } else if (tag == 0x4E && length >= 6) {
                parseExtendedEvent(s, body, length, event);
            } else if (tag == 0x54 && length >= 2 && event.genre.isEmpty()) {
                int major = (s[body] >> 4) & 0x0F;
                event.genre = genreName(major);
            }
            p += 2 + length;
        }
    }

    private static void parseShortEvent(byte[] s, int body, int length, EitEvent event) {
        int nameLength = s[body + 3] & 0xFF;
        int nameStart = body + 4;
        if (nameStart + nameLength >= body + length) return;
        int textLength = s[nameStart + nameLength] & 0xFF;
        int textStart = nameStart + nameLength + 1;
        if (textStart + textLength > body + length) return;
        if (event.title.isEmpty()) {
            event.title = AribText.decode(s, nameStart, nameLength);
        }
        if (event.text.isEmpty()) {
            event.text = AribText.decode(s, textStart, textLength);
        }
    }

    private static void parseExtendedEvent(byte[] s, int body, int length, EitEvent event) {
        int itemsLength = s[body + 4] & 0xFF;
        int textAt = body + 5 + itemsLength;
        if (textAt >= body + length) return;
        int textLength = s[textAt] & 0xFF;
        if (textAt + 1 + textLength > body + length) return;
        if (event.text.isEmpty()) {
            event.text = AribText.decode(s, textAt + 1, textLength);
        }
    }

    private static String genreName(int major) {
        if (major >= 0 && major < GENRES.length) return GENRES[major];
        return "\u305D\u306E\u4ED6";
    }

    private static boolean crcValid(byte[] s, int length) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < length; i++) {
            crc = (crc << 8) ^ CRC_TABLE[((crc >>> 24) ^ (s[i] & 0xFF)) & 0xFF];
        }
        return crc == 0;
    }

    private static long mjdToUtc(byte[] s, int at) {
        int mjd = u16(s, at);
        int hh = bcd(s[at + 2]);
        int mm = bcd(s[at + 3]);
        int ss = bcd(s[at + 4]);
        if (hh < 0 || mm < 0 || ss < 0 || hh > 23 || mm > 59 || ss > 59) return 0;
        if (mjd <= 40587) return 0;
        long seconds = (mjd - 40587L) * 86400L + hh * 3600L + mm * 60L + ss - 9L * 3600L;
        return seconds * 1000L;
    }

    private static int bcd(int value) {
        int high = (value >> 4) & 0x0F;
        int low = value & 0x0F;
        if (high > 9 || low > 9) return -1;
        return high * 10 + low;
    }

    private static int u16(byte[] data, int at) {
        return ((data[at] & 0xFF) << 8) | (data[at + 1] & 0xFF);
    }

    static void feedFile(byte[] data, Sink sink) {
        EitParser parser = new EitParser(sink);
        parser.feed(data, 0, data.length);
    }
}
