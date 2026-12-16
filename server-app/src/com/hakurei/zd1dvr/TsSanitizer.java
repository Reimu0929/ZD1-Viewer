package com.hakurei.zd1dvr;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;

/**
 * Streaming ISDB-T TS sanitizer.
 *
 * It keeps one service, rewrites PAT/PMT, removes CA descriptors, recalculates
 * the MPEG-2 CRC32 and drops null/other-service packets. The output is a clear,
 * single-program TS that MediaExtractor can read from the chunk files.
 */
final class TsSanitizer {
    interface Sink {
        // The buffer is reused as soon as write returns.
        void write(byte[] data, int offset, int length) throws IOException;
    }

    private static final int PACKET = 188;
    // Keep the original flush boundary, rounded up to a whole packet.
    private static final int OUTPUT_SIZE = ((65536 + PACKET - 1) / PACKET) * PACKET;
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
    private final int requestedServiceId;
    private final EventLog log;

    private final byte[] packet = new byte[PACKET];
    private int packetFill;
    private final byte[] out = new byte[OUTPUT_SIZE];
    private int outSize;

    private final Map<Integer, Integer> ccOut = new HashMap<Integer, Integer>();
    private final Map<Integer, ByteArrayOutputStream> sections = new HashMap<Integer, ByteArrayOutputStream>();
    private BitSet esPids = new BitSet();
    private byte[] lastPmt;
    private byte[] rewrittenPmt;

    private int selectedServiceId;
    private int pmtPid = -1;
    private int pcrPid = -1;
    private int copyControl = Models.COPY_ONCE;
    private long packets;
    private long dropped;
    private long scrambled;
    private long emittedPackets;
    private boolean patEmitted;
    private boolean pmtEmitted;
    // Once PAT/PMT and elementary streams have been seen, never abort the
    // recording later just because a transient PMT update briefly leaves the
    // PID list empty. Written by the feed thread and read by the watchdog.
    private volatile boolean readyOnce;

    TsSanitizer(Sink sink, int serviceId, EventLog log) {
        this.sink = sink;
        this.requestedServiceId = serviceId;
        this.selectedServiceId = serviceId;
        this.log = log;
    }

    int selectedServiceId() {
        return selectedServiceId;
    }

    int copyControl() {
        return copyControl;
    }

    long packetsRead() {
        return packets;
    }

    long scrambledPackets() {
        return scrambled;
    }

    long emittedPackets() {
        return emittedPackets;
    }

    boolean isReady() {
        return readyOnce;
    }

    private void markReady() {
        if (!readyOnce && patEmitted && pmtEmitted && !esPids.isEmpty()) {
            readyOnce = true;
            if (log != null) {
                log.info("PAT/PMT取得: service=" + selectedServiceId + " ES=" + esPids.cardinality());
            }
        }
    }

    void feed(byte[] data, int offset, int length) throws IOException {
        int index = offset;
        int end = offset + length;
        while (index < end) {
            if (packetFill == 0 && end - index >= PACKET) {
                handlePacket(data, index);
                index += PACKET;
                continue;
            }
            // Only packets split across reads need a temporary copy.
            int need = PACKET - packetFill;
            int take = Math.min(need, end - index);
            System.arraycopy(data, index, packet, packetFill, take);
            packetFill += take;
            index += take;
            if (packetFill == PACKET) {
                handlePacket(packet, 0);
                packetFill = 0;
            }
        }
        if (outSize >= 32768) {
            flushOutput();
        }
    }

    void finish() throws IOException {
        flushOutput();
    }

    private void handlePacket(byte[] pkt, int at) throws IOException {
        if (pkt[at] != 0x47) {
            return;
        }
        packets++;
        boolean tei = (pkt[at + 1] & 0x80) != 0;
        boolean pusi = (pkt[at + 1] & 0x40) != 0;
        int pid = ((pkt[at + 1] & 0x1F) << 8) | (pkt[at + 2] & 0xFF);
        int afc = (pkt[at + 3] >> 4) & 0x03;
        int scrambling = (pkt[at + 3] >> 6) & 0x03;
        if (tei) {
            dropped++;
            return;
        }
        if (scrambling != 0) {
            scrambled++;
            if (scrambled >= 10) {
                throw new IOException("スクランブルが残っています: " + scrambled + " packets");
            }
            return;
        }
        if (pid == 0x1FFF) {
            dropped++;
            return;
        }
        if (pid == 0 || (pmtPid >= 0 && pid == pmtPid)) {
            handleSectionPacket(pkt, at, pid, pusi, afc);
            return;
        }
        if (pid == pcrPid || esPids.get(pid)) {
            writePacket(pkt, at);
        } else {
            dropped++;
        }
    }

    private void handleSectionPacket(byte[] pkt, int at, int pid, boolean pusi, int afc) throws IOException {
        int index = 4;
        if (afc == 0) {
            return;
        }
        if (afc == 2) {
            return;
        }
        if (afc == 3) {
            int adaptationLength = pkt[at + 4] & 0xFF;
            if (adaptationLength + 5 >= PACKET) {
                return;
            }
            index = 5 + adaptationLength;
        }
        if (index >= PACKET) {
            return;
        }
        if (pusi) {
            int pointer = pkt[at + index] & 0xFF;
            index++;
            index += pointer;
            sections.remove(pid);
            if (index >= PACKET) {
                return;
            }
        } else {
            ByteArrayOutputStream pending = sections.get(pid);
            if (pending == null || pending.size() == 0) {
                return;
            }
        }

        ByteArrayOutputStream buffer = sections.get(pid);
        if (buffer == null) {
            buffer = new ByteArrayOutputStream();
            sections.put(pid, buffer);
        }
        buffer.write(pkt, at + index, PACKET - index);

        while (buffer.size() >= 3) {
            byte[] all = buffer.toByteArray();
            int sectionLength = ((all[1] & 0x0F) << 8) | (all[2] & 0xFF);
            int total = 3 + sectionLength;
            if (all.length < total) {
                break;
            }
            byte[] section = new byte[total];
            System.arraycopy(all, 0, section, 0, total);
            if (all.length > total) {
                buffer.reset();
                buffer.write(all, total, all.length - total);
            } else {
                buffer.reset();
            }
            if (pid == 0) {
                processPat(section);
            } else {
                processPmt(section);
            }
        }
    }

    private void processPat(byte[] section) throws IOException {
        if (section.length < 12 || (section[0] & 0xFF) != 0x00) {
            return;
        }
        int end = section.length - 4;
        int chosenProgram = -1;
        int chosenPmtPid = -1;
        for (int i = 8; i + 4 <= end; i += 4) {
            int programNumber = ((section[i] & 0xFF) << 8) | (section[i + 1] & 0xFF);
            int pid = ((section[i + 2] & 0x1F) << 8) | (section[i + 3] & 0xFF);
            if (programNumber == 0) {
                continue;
            }
            if (requestedServiceId == 0 || programNumber == requestedServiceId) {
                chosenProgram = programNumber;
                chosenPmtPid = pid;
                break;
            }
        }
        if (chosenProgram < 0) {
            return;
        }
        if (chosenProgram != selectedServiceId) {
            selectedServiceId = chosenProgram;
            pmtPid = chosenPmtPid;
            sections.remove(pmtPid);
            pmtEmitted = false;
            if (log != null) {
                log.info("サービス選択: serviceId=" + selectedServiceId + " PMT PID=" + pmtPid);
            }
        }
        pmtPid = chosenPmtPid;

        byte[] pat = new byte[16];
        pat[0] = 0x00;
        int sectionLength = 13;
        pat[1] = (byte) (0xB0 | ((sectionLength >> 8) & 0x0F));
        pat[2] = (byte) sectionLength;
        pat[3] = section[3];
        pat[4] = section[4];
        pat[5] = section[5];
        pat[6] = 0x00;
        pat[7] = 0x00;
        // Use a small, constant program number. The TT01 MediaExtractor
        // rejects service IDs above 0x7FFF (e.g. 39936 for NHK総合岐阜) used
        // as the PAT/PMT program_number ("Failed to instantiate extractor").
        pat[8] = 0x00;
        pat[9] = 0x01;
        pat[10] = (byte) (0xE0 | ((chosenPmtPid >> 8) & 0x1F));
        pat[11] = (byte) (chosenPmtPid & 0xFF);
        writeCrc(pat, 12);
        emitSection(0, pat);
        patEmitted = true;
        markReady();
    }

    private void processPmt(byte[] section) throws IOException {
        if (section.length < 16 || (section[0] & 0xFF) != 0x02) {
            return;
        }
        // Identical tables repeat throughout a programme. Re-emit them with
        // fresh continuity counters, without rebuilding descriptors and PIDs.
        if (pmtEmitted && Arrays.equals(section, lastPmt)) {
            emitSection(pmtPid, rewrittenPmt);
            return;
        }
        int programNumber = ((section[3] & 0xFF) << 8) | (section[4] & 0xFF);
        if (selectedServiceId != 0 && programNumber != selectedServiceId) {
            return;
        }
        if (selectedServiceId == 0) {
            selectedServiceId = programNumber;
        }
        int newPcrPid = ((section[8] & 0x1F) << 8) | (section[9] & 0xFF);
        int programInfoLength = ((section[10] & 0x0F) << 8) | (section[11] & 0xFF);
        int programInfoStart = 12;
        if (programInfoStart + programInfoLength > section.length - 4) {
            return;
        }

        BitSet newEsPids = new BitSet();
        int newCopyControl = Models.COPY_ONCE;

        ByteArrayOutputStream programDescriptors = new ByteArrayOutputStream();
        int copy = stripDescriptors(section, programInfoStart, programInfoLength, programDescriptors, true);
        if (copy > 0) {
            newCopyControl = copy;
        }

        ByteArrayOutputStream esOut = new ByteArrayOutputStream();
        int i = programInfoStart + programInfoLength;
        int end = section.length - 4;
        while (i + 5 <= end) {
            int streamType = section[i] & 0xFF;
            int elementaryPid = ((section[i + 1] & 0x1F) << 8) | (section[i + 2] & 0xFF);
            int esInfoLength = ((section[i + 3] & 0x0F) << 8) | (section[i + 4] & 0xFF);
            int descStart = i + 5;
            if (descStart + esInfoLength > end) {
                break;
            }
            if (streamType != 0x02 && streamType != 0x0F && streamType != 0x11) {
                // Keep the PMT in step with the PID filter: subtitles and data
                // are outside this MVP and their packets are dropped below.
                i = descStart + esInfoLength;
                continue;
            }
            ByteArrayOutputStream esDescriptors = new ByteArrayOutputStream();
            stripDescriptors(section, descStart, esInfoLength, esDescriptors, false);
            newEsPids.set(elementaryPid);
            esOut.write(streamType);
            esOut.write((elementaryPid >> 8) & 0x1F);
            esOut.write(elementaryPid & 0xFF);
            int newLength = esDescriptors.size();
            esOut.write(0xE0 | ((newLength >> 8) & 0x0F));
            esOut.write(newLength & 0xFF);
            byte[] descriptors = esDescriptors.toByteArray();
            esOut.write(descriptors, 0, descriptors.length);
            i = descStart + esInfoLength;
        }

        byte[] progDesc = programDescriptors.toByteArray();
        byte[] esData = esOut.toByteArray();
        int sectionLength = 9 + progDesc.length + esData.length + 4;
        byte[] pmt = new byte[3 + sectionLength];
        pmt[0] = 0x02;
        pmt[1] = (byte) (0xB0 | ((sectionLength >> 8) & 0x0F));
        pmt[2] = (byte) sectionLength;
        pmt[3] = 0x00;
        pmt[4] = 0x01;
        pmt[5] = section[5];
        pmt[6] = 0x00;
        pmt[7] = 0x00;
        pmt[8] = (byte) (0xE0 | ((newPcrPid >> 8) & 0x1F));
        pmt[9] = (byte) (newPcrPid & 0xFF);
        pmt[10] = (byte) (0xF0 | ((progDesc.length >> 8) & 0x0F));
        pmt[11] = (byte) (progDesc.length & 0xFF);
        System.arraycopy(progDesc, 0, pmt, 12, progDesc.length);
        System.arraycopy(esData, 0, pmt, 12 + progDesc.length, esData.length);
        writeCrc(pmt, pmt.length - 4);

        boolean changed = !pmtEmitted || pcrPid != newPcrPid
                || !esPids.equals(newEsPids) || copyControl != newCopyControl;
        pcrPid = newPcrPid;
        esPids = newEsPids;
        copyControl = newCopyControl;
        lastPmt = section;
        rewrittenPmt = pmt;
        emitSection(pmtPid, pmt);
        pmtEmitted = true;
        if (log != null && changed) {
            log.info("PMT更新: service=" + selectedServiceId + " PCR=" + pcrPid
                    + " ES=" + esPids.cardinality() + " copyControl=" + copyControl);
        }
        markReady();
    }

    private int stripDescriptors(byte[] data, int start, int length,
                                 ByteArrayOutputStream out, boolean programLevel) {
        int copy = 0;
        int i = start;
        int end = start + length;
        while (i + 2 <= end) {
            int tag = data[i] & 0xFF;
            int descLength = data[i + 1] & 0xFF;
            int descEnd = i + 2 + descLength;
            if (descEnd > end) {
                break;
            }
            if (tag == 0x09) {
                i = descEnd;
                continue;
            }
            if (tag == 0xC1 && descLength >= 1) {
                // ARIB STD-B10 digital copy control descriptor: top two bits.
                int value = (data[i + 2] >> 6) & 0x03;
                if (value == 0) {
                    copy = Models.COPY_FREE;
                } else if (value == 3) {
                    copy = Models.COPY_NEVER;
                } else {
                    // 1 is operator-defined; 2 is one-generation. Both are
                    // treated as move-once (copy_once) for our policy.
                    copy = Models.COPY_ONCE;
                }
            }
            out.write(data, i, descEnd - i);
            i = descEnd;
        }
        return copy;
    }

    private void emitSection(int pid, byte[] section) throws IOException {
        int offset = 0;
        boolean first = true;
        while (offset < section.length) {
            int at = outSize;
            out[at] = 0x47;
            out[at + 1] = (byte) ((first ? 0x40 : 0x00) | ((pid >> 8) & 0x1F));
            out[at + 2] = (byte) (pid & 0xFF);
            int cc = nextCc(pid);
            out[at + 3] = (byte) (0x10 | cc);
            int payload = 184;
            int start = 4;
            if (first) {
                out[at + 4] = 0x00;
                start = 5;
                payload = 183;
            }
            int take = Math.min(payload, section.length - offset);
            System.arraycopy(section, offset, out, at + start, take);
            Arrays.fill(out, at + start + take, at + PACKET, (byte) 0xFF);
            offset += take;
            first = false;
            commitPacket();
        }
    }

    private int nextCc(int pid) {
        Integer value = ccOut.get(pid);
        int cc = value == null ? 0 : (value + 1) & 0x0F;
        ccOut.put(pid, cc);
        return cc;
    }

    private void writePacket(byte[] pkt, int at) throws IOException {
        System.arraycopy(pkt, at, out, outSize, PACKET);
        commitPacket();
    }

    private void commitPacket() throws IOException {
        outSize += PACKET;
        emittedPackets++;
        if (outSize == out.length) {
            flushOutput();
        }
    }

    private void flushOutput() throws IOException {
        if (outSize == 0) return;
        int length = outSize;
        outSize = 0;
        sink.write(out, 0, length);
    }

    private static void writeCrc(byte[] data, int offset) {
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < offset; i++) {
            crc = (crc << 8) ^ CRC_TABLE[((crc >>> 24) ^ (data[i] & 0xFF)) & 0xFF];
        }
        data[offset] = (byte) (crc >>> 24);
        data[offset + 1] = (byte) (crc >>> 16);
        data[offset + 2] = (byte) (crc >>> 8);
        data[offset + 3] = (byte) crc;
    }
}
