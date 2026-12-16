package com.hakurei.zd1dvr;

import java.nio.charset.Charset;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Minimal ARIB STD-B24 8-bit character decoder for EIT text.
 *
 * <p>EIT program names and descriptions carry control codes and character set
 * designations. This decoder keeps the same default sets as the standard
 * (G0=kanji, G1=alphanumeric, G2=hiragana, G3=katakana), follows the escape
 * sequences used by the terrain broadcasts, and maps the JIS X 0208 table
 * through EUC-JP. DRCS glyphs cannot be rendered and are dropped.</p>
 */
final class AribText {
    private static final Charset EUC_JP = Charset.forName("EUC-JP");
    // Each JIS X 0208 cell always decodes the same way. Only populate cells
    // encountered on air, preserving even the charset's replacement strings.
    private static final AtomicReferenceArray<String> KANJI = new AtomicReferenceArray<>(94 * 94);

    private static final int SET_KANJI = 0x42;
    private static final int SET_ASCII = 0x40;
    private static final int SET_ASCII_X = 0x4A;
    private static final int SET_HIRA = 0x30;
    private static final int SET_HIRA_PROP = 0x37;
    private static final int SET_KATA = 0x31;
    private static final int SET_KATA_PROP = 0x38;
    private static final int SET_JIS_KATA = 0x49;
    private static final int SET_JIS0213_1 = 0x39;
    private static final int SET_JIS0213_2 = 0x3A;
    private static final int SET_ADDITIONAL = 0x3B;
    private static final int SET_DRCS = 0xC0;
    private static final int SET_MOSAIC = 0x20;

    private static final char[] KANA_PUNCTUATION =
            {'\u30FD', '\u30FE', '\u30FC', '\u3002', '\u300C', '\u300D', '\u3001', '\u30FB'};

    private AribText() {
    }

    static String decode(byte[] data, int offset, int length) {
        if (data == null || length <= 0) return "";
        int start = Math.max(0, offset);
        int end = Math.min(data.length, start + length);
        if (start >= end) return "";

        int[] g = {SET_KANJI, SET_ASCII, SET_HIRA, SET_KATA};
        int gl = 0;
        int gr = 2;
        int singleShift = -1;
        StringBuilder out = new StringBuilder(length);

        int i = start;
        while (i < end) {
            int c = data[i] & 0xFF;
            if (c == 0x00 || c == 0x7F || c == 0xFF) {
                i++;
                continue;
            }
            if (c == 0x1B) {
                // Escape sequence. All branches advance i by themselves.
                if (i + 1 >= end) break;
                int f = data[i + 1] & 0xFF;
                if (f == 0x6E) {                 // LS2
                    gl = 2;
                    singleShift = -1;
                    i += 2;
                    continue;
                }
                if (f == 0x6F) {                 // LS3
                    gl = 3;
                    singleShift = -1;
                    i += 2;
                    continue;
                }
                if (f == 0x7C) {                 // LS3R
                    gr = 3;
                    singleShift = -1;
                    i += 2;
                    continue;
                }
                if (f == 0x7D) {                 // LS2R
                    gr = 2;
                    singleShift = -1;
                    i += 2;
                    continue;
                }
                if (f == 0x7E) {                 // LS1R
                    gr = 1;
                    singleShift = -1;
                    i += 2;
                    continue;
                }
                if (f == 0x24) {                 // ESC 0x24 ... multi-byte designation
                    if (i + 2 >= end) break;
                    int n = data[i + 2] & 0xFF;
                    if (isTwoByteSet(n)) {
                        g[0] = n;
                        i += 3;
                        continue;
                    }
                    if (n >= 0x28 && n <= 0x2B) {
                        int index = n - 0x28;
                        if (i + 3 >= end) break;
                        int m = data[i + 3] & 0xFF;
                        if (m == 0x20) {
                            g[index] = SET_DRCS;
                            boolean withFinal = i + 4 < end && (data[i + 4] & 0xFF) == 0x40;
                            i += withFinal ? 5 : 4;
                            continue;
                        }
                        if (isTwoByteSet(m)) {
                            g[index] = m;
                        }
                        i += 4;
                        continue;
                    }
                    i += 3;
                    continue;
                }
                if (f >= 0x28 && f <= 0x2B) {    // designate G0..G3, single byte sets
                    int index = f - 0x28;
                    if (i + 2 >= end) break;
                    int m = data[i + 2] & 0xFF;
                    if (m == 0x20) {
                        // DRCS designation: ESC 0x28 0x20 F
                        if (i + 3 < end) {
                            int n = data[i + 3] & 0xFF;
                            if (n == 0x70 || (n >= 0x41 && n <= 0x4F)) {
                                g[index] = SET_DRCS;
                            }
                        }
                        i += 4;
                        continue;
                    }
                    if (isSingleByteSet(m) || isTwoByteSet(m)) {
                        g[index] = m;
                    }
                    i += 3;
                    continue;
                }
                i += 2;
                continue;
            }
            if (c < 0x20 || (c >= 0x80 && c <= 0x9F)) {
                if (c == 0x0E) {                 // LS1
                    gl = 1;
                    singleShift = -1;
                    i++;
                    continue;
                }
                if (c == 0x0F) {                 // LS0
                    gl = 0;
                    singleShift = -1;
                    i++;
                    continue;
                }
                if (c == 0x19) {                 // SS2
                    singleShift = 2;
                    i++;
                    continue;
                }
                if (c == 0x1D) {                 // SS3
                    singleShift = 3;
                    i++;
                    continue;
                }
                if (c == 0x0A) {
                    out.append('\n');
                    g[0] = SET_KANJI;
                    g[1] = SET_ASCII;
                    g[2] = SET_HIRA;
                    g[3] = SET_KATA;
                    gl = 0;
                    gr = 2;
                    i += controlLength(data, i, end);
                    singleShift = -1;
                    continue;
                }
                i += controlLength(data, i, end);
                singleShift = -1;
                continue;
            }
            if (c == 0x20 || c == 0xA0) {
                out.append(' ');
                singleShift = -1;
                i++;
                continue;
            }

            int index;
            if (singleShift >= 0) {
                index = singleShift;
            } else {
                index = c >= 0x80 ? gr : gl;
            }
            singleShift = -1;
            int set = g[index];

            if (isTwoByteSet(set)) {
                if (i + 1 >= end) break;
                int c2 = data[i + 1] & 0xFF;
                if (((c2 ^ c) & 0x80) != 0) {
                    // Mixed width in a two-byte cell; drop the first byte.
                    i++;
                    continue;
                }
                appendTwoByte(out, set, c & 0x7F, c2 & 0x7F);
                i += 2;
                continue;
            }
            appendSingleByte(out, set, c & 0x7F);
            i++;
        }
        return out.toString();
    }

    private static boolean isTwoByteSet(int set) {
        return set == SET_KANJI || set == SET_JIS0213_1 || set == SET_JIS0213_2
                || set == SET_ADDITIONAL || set == SET_DRCS;
    }

    private static boolean isSingleByteSet(int set) {
        if (set == SET_ASCII || set == SET_ASCII_X || set == SET_JIS_KATA) return true;
        return set >= SET_HIRA && set <= SET_KATA_PROP;
    }

    private static void appendSingleByte(StringBuilder out, int set, int code) {
        if (code == 0) return;
        switch (set) {
            case SET_ASCII:
            case SET_ASCII_X:
                if (code >= 0x20 && code <= 0x7E) {
                    out.append((char) code);
                }
                return;
            case SET_JIS_KATA:
                if (code >= 0x21 && code <= 0x5F) {
                    out.append((char) (0xFF40 + code));
                }
                return;
            case SET_HIRA:
            case SET_HIRA_PROP:
                if (code >= 0x21 && code <= 0x73) {
                    out.append((char) (0x3020 + code));
                } else if (code == 0x77) {
                    out.append('\u309D');
                } else if (code == 0x78) {
                    out.append('\u309E');
                } else if (code >= 0x79 && code <= 0x7E) {
                    out.append(KANA_PUNCTUATION[code - 0x77]);
                }
                return;
            case SET_KATA:
            case SET_KATA_PROP:
                if (code >= 0x21 && code <= 0x76) {
                    out.append((char) (0x3080 + code));
                } else if (code >= 0x77 && code <= 0x7E) {
                    out.append(KANA_PUNCTUATION[code - 0x77]);
                }
                return;
            default:
                // Mosaic sets and DRCS have no textual rendering.
        }
    }

    private static void appendTwoByte(StringBuilder out, int set, int c1, int c2) {
        if (c1 < 0x21 || c1 > 0x7E || c2 < 0x21 || c2 > 0x7E) return;
        if (set != SET_KANJI) {
            // JIS X 0213 additions, ARIB additional symbols and DRCS are not
            // representable in EUC-JP. Mapping them through it emits unrelated
            // kanji (the "毖橳" garbage seen at the end of EIT titles), so
            // drop them instead.
            return;
        }
        int index = (c1 - 0x21) * 94 + c2 - 0x21;
        String text = KANJI.get(index);
        if (text == null) {
            byte[] bytes = {(byte) (c1 | 0x80), (byte) (c2 | 0x80)};
            text = new String(bytes, EUC_JP);
            KANJI.set(index, text);
        }
        out.append(text);
    }

    private static int controlLength(byte[] data, int i, int end) {
        int rest = end - i;
        int c = data[i] & 0xFF;
        switch (c) {
            case 0x16: // PAPF
            case 0x8B: // SZX
            case 0x91: // FLC
            case 0x93: // POL
            case 0x94: // WMM
            case 0x97: // HLC
            case 0x98: // RPC
                return Math.min(2, rest);
            case 0x1C: // APS
                return Math.min(3, rest);
            case 0x90: // COL
            case 0x92: // CDC
                if (rest > 1 && (data[i + 1] & 0xFF) == 0x20) return Math.min(3, rest);
                return Math.min(2, rest);
            case 0x9B: { // CSI
                int n = 1;
                while (n < rest && (data[i + n] & 0xFF) >= 0x20 && (data[i + n] & 0xFF) <= 0x3F) n++;
                if (n < rest && (data[i + n] & 0xFF) >= 0x40 && (data[i + n] & 0xFF) <= 0x7E) n++;
                return n;
            }
            default:
                return 1;
        }
    }
}
