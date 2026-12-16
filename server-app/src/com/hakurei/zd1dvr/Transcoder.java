package com.hakurei.zd1dvr;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Batch transcoder for sanitized 5-minute TS chunks.
 *
 * Video: MPEG-2 decode (ByteBuffer) -> 1280x720 NV12 scale -> H.264 encode.
 * Audio: AAC samples are muxed as-is. PTS are normalized against the first
 * chunk and kept monotonic across chunk boundaries.
 */
final class Transcoder {
    interface Listener {
        void onProgress(int percent, String message);
        boolean isCancelled();
        void checkpoint();
    }

    static final class Result {
        boolean ok;
        String error = "";
        long durationMs;
        long sizeBytes;
        int width = 1280;
        int height = 720;
        double fps = 30.0;
        int bitrate = 2000000;
        String videoCodec = "video/avc";
        String audioCodec = "";
        int encodedFrames;
        int skippedFrames;
        int decodedFrames;
        int audioSamples;
    }

    private static final int OUT_W = 1280;
    private static final int OUT_H = 720;
    private static final int OUT_BITRATE = 2000000;
    private static final int OUT_FPS = 30;
    private static final int MIN_KEEP_GAP_US = 30000;

    private static final boolean NATIVE_SCALER;

    static {
        boolean loaded = false;
        try {
            System.loadLibrary("zd1scaler");
            loaded = true;
        } catch (Throwable ignored) {
        }
        NATIVE_SCALER = loaded;
    }

    private static native boolean nativeScaleNv12Buffer(ByteBuffer src, int srcOffset,
                                                       ByteBuffer dst, int dstOffset,
                                                       int srcW, int srcH,
                                                       int dstW, int dstH,
                                                       boolean swapUv);

    static final class EncSample {
        byte[] data;
        long ptsUs;
        int flags;
    }

    static final class PtsMapper {
        long base;
        long shift;
        long lastVideo = -1;
        long lastAudio = -1;

        long mapVideo(long raw) {
            long mapped = raw - base + shift;
            if (mapped < 0) mapped = 0;
            // Do not force decode-order PTS to increase: B-frames legitimately
            // carry an earlier PTS than the picture before them in the stream.
            if (lastVideo < 0) {
                lastVideo = mapped;
            } else if (mapped > lastVideo) {
                lastVideo = mapped;
            }
            return mapped;
        }

        long mapAudio(long raw) {
            long mapped = raw - base + shift;
            if (mapped < 0) return -1;
            if (mapped <= lastAudio) return -1;
            lastAudio = mapped;
            return mapped;
        }

        void beginChunk(long firstRawVideo) {
            if (lastVideo < 0) {
                shift = 0;
                return;
            }
            long candidate = firstRawVideo - base + shift;
            if (candidate < lastVideo - 500000L) {
                shift += lastVideo + MIN_KEEP_GAP_US - candidate;
            }
        }
    }

    private final EventLog log;
    private final Listener listener;

    private MediaCodec decoder;
    private MediaCodec encoder;
    private MediaMuxer muxer;
    private int videoTrack = -1;
    private int audioTrack = -1;
    private int encoderColor = -1;
    private boolean encoderSemi;
    private boolean encoderPlanar;
    private boolean muxerStarted;
    private boolean encoderEos;
    private boolean decoderEos;
    private MediaFormat videoInputFormat;
    private MediaFormat audioFormat;
    private long firstAudioPts = -1;
    private long firstVideoPts = -1;

    private final PtsMapper pts = new PtsMapper();
    private final List<EncSample> pendingEncoded = new ArrayList<EncSample>();
    private final MediaCodec.BufferInfo decoderInfo = new MediaCodec.BufferInfo();
    private final MediaCodec.BufferInfo encoderInfo = new MediaCodec.BufferInfo();
    private final ByteBuffer sampleBuffer = ByteBuffer.allocateDirect(4 * 1024 * 1024);
    private final ByteBuffer audioBuffer = ByteBuffer.allocateDirect(2 * 1024 * 1024);
    private final ByteBuffer targetBuffer = ByteBuffer.allocateDirect(OUT_W * OUT_H * 3 / 2);
    private byte[] dstBytes = new byte[OUT_W * OUT_H * 3 / 2];
    private byte[] srcBytes = new byte[1440 * 1080 * 3 / 2];
    private int[] xMap;
    private int[] yMap;
    private int[] xMap2;
    private int[] yMap2;
    private int srcW = 1440;
    private int srcH = 1080;
    private int srcStride = 1440;
    private int srcSliceH = 1080;
    private int srcColor = -1;
    private boolean srcSemi;
    private boolean srcPlanar;
    private boolean swapUv;
    private long lastKeptPts = -1;
    private long lastEncodedPts = -1;
    private long lastAudioPts = -1;
    private long durationMs;
    private int decodedFrames;
    private int keptFrames;
    private int encodedFrames;
    private int audioSamples;
    private int totalChunks;
    private int chunkIndex;

    Transcoder(EventLog log, Listener listener) {
        this.log = log;
        this.listener = listener;
    }

    int encodedFrames() {
        return encodedFrames;
    }

    long encodedDurationMs() {
        return durationMs;
    }

    Result transcode(List<File> chunks, File outputTmp) {
        Result result = new Result();
        if (chunks == null || chunks.isEmpty()) {
            result.error = "TSチャンクがありません";
            return result;
        }
        totalChunks = chunks.size();
        try {
            probeFirstChunk(chunks.get(0));
            decoder = MediaCodec.createDecoderByType(videoInputFormat.getString(MediaFormat.KEY_MIME));
            decoder.configure(videoInputFormat, null, null, 0);
            decoder.start();
            encoder = createEncoder();
            muxer = new MediaMuxer(outputTmp.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (audioFormat != null) {
                try {
                    audioTrack = muxer.addTrack(audioFormat);
                    result.audioCodec = audioFormat.getString(MediaFormat.KEY_MIME);
                } catch (Throwable t) {
                    log.warn("音声トラック追加失敗。映像のみで続行: " + t.getMessage());
                    audioFormat = null;
                    audioTrack = -1;
                }
            }

            for (int i = 0; i < chunks.size(); i++) {
                if (listener.isCancelled()) {
                    throw new IOException("変換がキャンセルされました");
                }
                chunkIndex = i;
                File chunk = chunks.get(i);
                listener.onProgress(i * 95 / Math.max(1, chunks.size()),
                        "変換中 " + (i + 1) + "/" + chunks.size());
                pts.beginChunk(firstVideoPtsOf(chunk));
                processVideoChunk(chunk);
                processAudioChunk(chunk);
                listener.checkpoint();
            }

            feedDecoderEos();
            drainDecoder(true);
            finishEncoder();
            if (!muxerStarted) {
                throw new IOException("H.264エンコーダの出力フォーマットを取得できませんでした");
            }
            if (encodedFrames <= 0) {
                throw new IOException("エンコード済みフレームがありません");
            }
            muxer.stop();
            muxerStarted = false;
            muxer.release();
            muxer = null;

            result.sizeBytes = outputTmp.length();
            result.encodedFrames = encodedFrames;
            result.decodedFrames = decodedFrames;
            result.skippedFrames = Math.max(0, keptFrames - encodedFrames);
            result.audioSamples = audioSamples;
            result.durationMs = durationMs;
            long durationFromFile = readDurationMs(outputTmp);
            if (durationFromFile > 0) {
                result.durationMs = Math.max(result.durationMs, durationFromFile);
            }
            if (result.sizeBytes <= 0) {
                throw new IOException("MP4が空です");
            }
            if (result.durationMs <= 0) {
                throw new IOException("MP4のdurationを検証できませんでした");
            }
            result.ok = true;
            listener.onProgress(100, "変換完了");
            log.info("変換完了: frames=" + encodedFrames + " audio=" + audioSamples
                    + " duration=" + (result.durationMs / 1000) + "s size=" + Util.formatBytes(result.sizeBytes));
            return result;
        } catch (Throwable t) {
            result.error = t.getMessage() == null ? t.toString() : t.getMessage();
            log.error("変換失敗: " + result.error);
            return result;
        } finally {
            release();
            if (!result.ok) {
                //noinspection ResultOfMethodCallIgnored
                outputTmp.delete();
            }
        }
    }

    private void probeFirstChunk(File first) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(first.getAbsolutePath());
            int videoTrack = -1;
            int audioTrackIndex = -1;
            MediaFormat video = null;
            MediaFormat audio = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime == null) continue;
                if (mime.startsWith("video/") && video == null) {
                    videoTrack = i;
                    video = format;
                } else if (mime.startsWith("audio/") && audio == null) {
                    audioTrackIndex = i;
                    audio = format;
                }
            }
            if (videoTrack < 0 || video == null) {
                throw new IOException("TSにMPEG-2映像トラックがありません");
            }
            videoInputFormat = video;
            if (video.containsKey(MediaFormat.KEY_WIDTH)) {
                srcW = video.getInteger(MediaFormat.KEY_WIDTH);
                srcH = video.getInteger(MediaFormat.KEY_HEIGHT);
            }
            ByteBuffer probe = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            extractor.selectTrack(videoTrack);
            extractor.readSampleData(probe, 0);
            firstVideoPts = extractor.getSampleTime();
            extractor.unselectTrack(videoTrack);

            if (audioTrackIndex >= 0 && audio != null) {
                probe.clear();
                extractor.selectTrack(audioTrackIndex);
                extractor.readSampleData(probe, 0);
                firstAudioPts = extractor.getSampleTime();
                if (firstAudioPts >= 0 && firstVideoPts >= 0 && firstAudioPts < firstVideoPts) {
                    pts.base = firstAudioPts;
                } else if (firstVideoPts >= 0) {
                    pts.base = firstVideoPts;
                }
                ensureAacCsd(audio, first);
                audioFormat = firstAudioPts >= 0 ? audio : null;
                log.info("音声トラック: " + audio);
            } else {
                pts.base = Math.max(0, firstVideoPts);
            }
            if (firstVideoPts < 0) {
                throw new IOException("映像サンプルがありません");
            }
            log.info("変換入力: " + video);
        } finally {
            extractor.release();
        }
    }

    private void ensureAacCsd(MediaFormat format, File firstChunk) {
        try {
            if (format.containsKey("csd-0")) {
                return;
            }
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(firstChunk.getAbsolutePath());
                for (int i = 0; i < extractor.getTrackCount(); i++) {
                    MediaFormat f = extractor.getTrackFormat(i);
                    String mime = f.getString(MediaFormat.KEY_MIME);
                    if (mime != null && mime.startsWith("audio/")) {
                        extractor.selectTrack(i);
                        ByteBuffer buffer = ByteBuffer.allocate(8192);
                        int size = extractor.readSampleData(buffer, 0);
                        if (size >= 7) {
                            byte[] data = new byte[size];
                            buffer.position(0);
                            buffer.get(data);
                            byte[] csd = adtsCsd(data);
                            if (csd != null) {
                                format.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
                                log.info("AAC csd-0をADTSから生成しました");
                            }
                        }
                        break;
                    }
                }
            } finally {
                extractor.release();
            }
        } catch (Exception e) {
            log.warn("AAC csd-0生成失敗: " + e.getMessage());
        }
    }

    private static byte[] adtsCsd(byte[] data) {
        if (data.length < 7 || (data[0] & 0xFF) != 0xFF || (data[1] & 0xF0) != 0xF0) {
            return null;
        }
        int profile = (data[2] >> 6) & 0x03;
        int freqIndex = (data[2] >> 2) & 0x0F;
        int channel = ((data[2] & 0x01) << 2) | ((data[3] >> 6) & 0x03);
        int objectType = profile + 1;
        int b0 = (objectType << 3) | (freqIndex >> 1);
        int b1 = ((freqIndex & 1) << 7) | (channel << 3);
        return new byte[]{(byte) b0, (byte) b1};
    }

    private MediaCodec createEncoder() throws IOException {
        int[] colors = new int[]{
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                0x7F420888,
                39,
                20
        };
        Throwable last = null;
        for (int color : colors) {
            MediaCodec codec = null;
            try {
                MediaFormat format = MediaFormat.createVideoFormat("video/avc", OUT_W, OUT_H);
                format.setInteger(MediaFormat.KEY_BIT_RATE, OUT_BITRATE);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, OUT_FPS);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                format.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, color);
                codec = MediaCodec.createEncoderByType("video/avc");
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                encoderColor = color;
                encoderSemi = color == 21 || color == 39 || color == 0x7F420888;
                encoderPlanar = color == 19 || color == 20;
                log.info("H.264エンコーダ: " + codec.getName() + " color=" + color);
                return codec;
            } catch (Throwable t) {
                last = t;
                if (codec != null) {
                    try {
                        codec.release();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        throw new IOException("ByteBuffer H.264エンコーダを構成できません: " + last);
    }

    private void processVideoChunk(File chunk) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(chunk.getAbsolutePath());
            int track = -1;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    track = i;
                    break;
                }
            }
            if (track < 0) {
                log.warn("チャンクに映像トラックなし: " + chunk.getName());
                return;
            }
            extractor.selectTrack(track);
            while (true) {
                if (listener.isCancelled()) throw new IOException("変換がキャンセルされました");
                int inIndex = decoder.dequeueInputBuffer(0);
                if (inIndex < 0) {
                    drainDecoder(false);
                    inIndex = decoder.dequeueInputBuffer(10000);
                    if (inIndex < 0) {
                        continue;
                    }
                }
                sampleBuffer.clear();
                int size = extractor.readSampleData(sampleBuffer, 0);
                if (size < 0) {
                    break;
                }
                long rawPts = extractor.getSampleTime();
                long mapped = pts.mapVideo(rawPts);
                ByteBuffer in = decoder.getInputBuffer(inIndex);
                if (in == null) throw new IOException("decoder input buffer null");
                in.clear();
                sampleBuffer.position(0);
                sampleBuffer.limit(size);
                in.put(sampleBuffer);
                decoder.queueInputBuffer(inIndex, 0, size, mapped, extractor.getSampleFlags());
                extractor.advance();
                drainDecoder(false);
            }
            drainDecoder(true);
        } finally {
            extractor.release();
        }
    }

    private void processAudioChunk(File chunk) {
        if (audioFormat == null || audioTrack < 0 || !muxerStarted) {
            return;
        }
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(chunk.getAbsolutePath());
            int track = -1;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) {
                    track = i;
                    break;
                }
            }
            if (track < 0) return;
            extractor.selectTrack(track);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (true) {
                if (listener.isCancelled()) return;
                audioBuffer.clear();
                int size = extractor.readSampleData(audioBuffer, 0);
                if (size < 0) break;
                long rawPts = extractor.getSampleTime();
                long mapped = pts.mapAudio(rawPts);
                if (mapped >= 0) {
                    int offset = 0;
                    int dataSize = size;
                    // MediaMuxer wants raw AAC access units. ISDB-T audio is
                    // ADTS-framed, and MediaExtractor leaves the header on the
                    // sample, so strip it before muxing.
                    if (size >= 7) {
                        byte b0 = audioBuffer.get(0);
                        byte b1 = audioBuffer.get(1);
                        if ((b0 & 0xFF) == 0xFF && (b1 & 0xF0) == 0xF0) {
                            int protectionAbsent = b1 & 0x01;
                            offset = protectionAbsent == 1 ? 7 : 9;
                            if (offset >= size) offset = 0;
                            dataSize = size - offset;
                        }
                    }
                    info.set(offset, dataSize, mapped, 0);
                    try {
                        muxer.writeSampleData(audioTrack, audioBuffer, info);
                        audioSamples++;
                        lastAudioPts = mapped;
                    } catch (Throwable t) {
                        log.warn("音声サンプル書き込み失敗: " + t.getMessage());
                        audioFormat = null;
                        audioTrack = -1;
                        return;
                    }
                }
                extractor.advance();
            }
        } catch (Exception e) {
            log.warn("音声処理失敗（映像は継続）: " + e.getMessage());
        } finally {
            extractor.release();
        }
    }

    private void drainDecoder(boolean idleWait) throws IOException {
        int idle = 0;
        while (!decoderEos) {
            int outIndex = decoder.dequeueOutputBuffer(decoderInfo, idleWait ? 10000 : 0);
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!idleWait) return;
                idle++;
                if (idle >= 2) return;
                continue;
            }
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                onDecoderFormatChanged(decoder.getOutputFormat());
                continue;
            }
            if (outIndex < 0) {
                if (!idleWait) return;
                continue;
            }
            idle = 0;
            boolean eos = (decoderInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            if (decoderInfo.size > 0 && !eos) {
                decodedFrames++;
                long outputPts = decoderInfo.presentationTimeUs;
                boolean keep = lastKeptPts < 0 || outputPts - lastKeptPts >= MIN_KEEP_GAP_US;
                if (keep) {
                    lastKeptPts = outputPts;
                    keptFrames++;
                    scaleAndEncode(outIndex, decoderInfo);
                } else {
                    decoder.releaseOutputBuffer(outIndex, false);
                }
            } else {
                decoder.releaseOutputBuffer(outIndex, false);
            }
            if (eos) {
                decoderEos = true;
            }
            drainEncoder();
        }
        drainEncoder();
    }

    private void scaleAndEncode(int outIndex, MediaCodec.BufferInfo info) throws IOException {
        ByteBuffer src = decoder.getOutputBuffer(outIndex);
        if (src == null) throw new IOException("decoder output buffer null");
        if (srcColor < 0) {
            onDecoderFormatChanged(decoder.getOutputFormat());
        }
        boolean nativeOk = false;
        if (NATIVE_SCALER && srcSemi && !srcPlanar
                && srcW == 1440 && srcH == 1080 && srcStride == 1440 && srcSliceH == 1080
                && encoderSemi && src.isDirect() && targetBuffer.isDirect()
                && src.capacity() >= info.offset + 1440 * 1080 * 3 / 2) {
            try {
                targetBuffer.clear();
                targetBuffer.limit(OUT_W * OUT_H * 3 / 2);
                nativeOk = nativeScaleNv12Buffer(src, info.offset, targetBuffer, 0,
                        1440, 1080, OUT_W, OUT_H, swapUv);
            } catch (Throwable t) {
                log.warn("NEONスケーラ失敗。Javaスケーラへ: " + t.getMessage());
            }
        }
        if (nativeOk) {
            targetBuffer.position(0);
            targetBuffer.limit(OUT_W * OUT_H * 3 / 2);
        } else {
            if (!srcSemi && !srcPlanar) {
                throw new IOException("未対応のデコーダ色形式: " + srcColor);
            }
            if (srcBytes.length < info.size) {
                srcBytes = new byte[info.size];
            }
            src.position(info.offset);
            src.limit(info.offset + info.size);
            src.get(srcBytes, 0, info.size);
            scaleYuv(srcBytes, srcSemi, srcPlanar, srcW, srcH, srcStride, srcSliceH,
                    dstBytes, encoderSemi, OUT_W, OUT_H);
            targetBuffer.clear();
            targetBuffer.put(dstBytes, 0, OUT_W * OUT_H * 3 / 2);
            targetBuffer.position(0);
            targetBuffer.limit(OUT_W * OUT_H * 3 / 2);
        }
        int encIn = encoder.dequeueInputBuffer(10000);
        if (encIn < 0) {
            drainEncoder();
            encIn = encoder.dequeueInputBuffer(10000);
        }
        if (encIn < 0) {
            decoder.releaseOutputBuffer(outIndex, false);
            throw new IOException("エンコーダ入力バッファを取得できません");
        }
        ByteBuffer encBuffer = encoder.getInputBuffer(encIn);
        if (encBuffer == null) throw new IOException("encoder input buffer null");
        encBuffer.clear();
        encBuffer.put(targetBuffer);
        encoder.queueInputBuffer(encIn, 0, OUT_W * OUT_H * 3 / 2, info.presentationTimeUs, 0);
        decoder.releaseOutputBuffer(outIndex, false);
    }

    private void drainEncoder() throws IOException {
        while (true) {
            int outIndex = encoder.dequeueOutputBuffer(encoderInfo, 0);
            if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                onEncoderFormatChanged(encoder.getOutputFormat());
                continue;
            }
            if (outIndex < 0) {
                return;
            }
            boolean eos = (encoderInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
            boolean config = (encoderInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
            if (encoderInfo.size > 0 && !config) {
                ByteBuffer buffer = encoder.getOutputBuffer(outIndex);
                if (buffer != null) {
                    buffer.position(encoderInfo.offset);
                    buffer.limit(encoderInfo.offset + encoderInfo.size);
                    EncSample sample = new EncSample();
                    sample.data = new byte[encoderInfo.size];
                    buffer.get(sample.data);
                    sample.ptsUs = normalizeVideoPts(encoderInfo.presentationTimeUs);
                    sample.flags = encoderInfo.flags;
                    if (muxerStarted) {
                        writeVideoSample(sample);
                    } else {
                        pendingEncoded.add(sample);
                    }
                    encodedFrames++;
                    if (encodedFrames % 120 == 0) {
                        listener.checkpoint();
                    }
                }
            }
            encoder.releaseOutputBuffer(outIndex, false);
            if (eos) {
                encoderEos = true;
                return;
            }
        }
    }

    private long normalizeVideoPts(long ptsUs) {
        long value = Math.max(0, ptsUs);
        if (value <= lastEncodedPts) value = lastEncodedPts + 1000;
        lastEncodedPts = value;
        durationMs = Math.max(durationMs, value / 1000);
        return value;
    }

    private void writeVideoSample(EncSample sample) {
        if (videoTrack < 0 || !muxerStarted) return;
        ByteBuffer buffer = ByteBuffer.wrap(sample.data);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        info.set(0, sample.data.length, sample.ptsUs, sample.flags);
        try {
            muxer.writeSampleData(videoTrack, buffer, info);
        } catch (Throwable t) {
            log.warn("映像サンプル書き込み失敗: " + t.getMessage());
        }
    }

    private void onEncoderFormatChanged(MediaFormat format) {
        if (muxerStarted) return;
        videoTrack = muxer.addTrack(format);
        if (!muxerStarted) {
            muxer.start();
            muxerStarted = true;
            for (EncSample sample : pendingEncoded) {
                writeVideoSample(sample);
            }
            pendingEncoded.clear();
            log.info("MP4 mux開始: videoTrack=" + videoTrack + " audioTrack=" + audioTrack);
        }
    }

    private void onDecoderFormatChanged(MediaFormat format) {
        srcW = getInt(format, MediaFormat.KEY_WIDTH, srcW);
        srcH = getInt(format, MediaFormat.KEY_HEIGHT, srcH);
        srcStride = getInt(format, "stride", srcW);
        srcSliceH = getInt(format, "slice-height", srcH);
        srcColor = getInt(format, MediaFormat.KEY_COLOR_FORMAT, -1);
        srcSemi = srcColor == 21 || srcColor == 39 || srcColor == 0x7F420888 || srcColor == 18;
        srcPlanar = srcColor == 19 || srcColor == 20;
        // Bench-app treated every semi-planar output as U/V interleaved; do
        // the same rather than guessing from the vendor color constant.
        swapUv = false;
        xMap = new int[OUT_W];
        yMap = new int[OUT_H];
        for (int x = 0; x < OUT_W; x++) xMap[x] = x * srcW / OUT_W;
        for (int y = 0; y < OUT_H; y++) yMap[y] = y * srcH / OUT_H;
        xMap2 = new int[OUT_W / 2];
        yMap2 = new int[OUT_H / 2];
        for (int x = 0; x < OUT_W / 2; x++) xMap2[x] = x * (srcW / 2) / (OUT_W / 2);
        for (int y = 0; y < OUT_H / 2; y++) yMap2[y] = y * (srcH / 2) / (OUT_H / 2);
        int needed = Math.max(srcStride * srcSliceH * 3 / 2, srcW * srcH * 3 / 2);
        if (srcBytes.length < needed) srcBytes = new byte[needed];
        log.info("デコーダ出力: " + srcW + "x" + srcH + " color=" + srcColor
                + " stride=" + srcStride + " slice=" + srcSliceH);
    }

    private void feedDecoderEos() {
        try {
            int inIndex = decoder.dequeueInputBuffer(100000);
            if (inIndex >= 0) {
                decoder.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }
        } catch (Exception ignored) {
        }
    }

    private void finishEncoder() throws IOException, InterruptedException {
        if (!muxerStarted) {
            drainEncoder();
        }
        if (!encoderEos) {
            try {
                int inIndex = encoder.dequeueInputBuffer(100000);
                if (inIndex >= 0) {
                    encoder.queueInputBuffer(inIndex, 0, 0, lastEncodedPts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            } catch (Exception ignored) {
            }
            long deadline = System.currentTimeMillis() + 15000;
            while (!encoderEos && System.currentTimeMillis() < deadline) {
                try {
                    drainEncoder();
                } catch (Exception ignored) {
                }
                if (!encoderEos) Thread.sleep(10);
            }
        }
    }

    private void release() {
        try {
            if (decoder != null) decoder.stop();
        } catch (Throwable ignored) {
        }
        try {
            if (decoder != null) decoder.release();
        } catch (Throwable ignored) {
        }
        try {
            if (encoder != null) encoder.stop();
        } catch (Throwable ignored) {
        }
        try {
            if (encoder != null) encoder.release();
        } catch (Throwable ignored) {
        }
        if (muxer != null) {
            if (muxerStarted) {
                try {
                    muxer.stop();
                } catch (Throwable ignored) {
                }
            }
            try {
                muxer.release();
            } catch (Throwable ignored) {
            }
        }
        decoder = null;
        encoder = null;
        muxer = null;
        muxerStarted = false;
    }

    private long firstVideoPtsOf(File chunk) {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(chunk.getAbsolutePath());
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    extractor.selectTrack(i);
                    ByteBuffer probe = ByteBuffer.allocateDirect(2 * 1024 * 1024);
                    extractor.readSampleData(probe, 0);
                    long time = extractor.getSampleTime();
                    return Math.max(0, time);
                }
            }
        } catch (Exception ignored) {
        } finally {
            extractor.release();
        }
        return 0;
    }

    private static int getInt(MediaFormat format, String key, int fallback) {
        try {
            return format.getInteger(key);
        } catch (Exception e) {
            return fallback;
        }
    }

    private static long readDurationMs(File file) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(file.getAbsolutePath());
            String value = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return Util.parseLong(value, 0);
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    private static void scaleYuv(byte[] src, boolean srcSemi, boolean srcPlanar,
                                 int srcW, int srcH, int srcStride, int srcSliceH,
                                 byte[] dst, boolean dstSemi, int dstW, int dstH) {
        if (srcSemi && !srcPlanar && srcW == 1440 && srcH == 1080
                && srcStride == 1440 && srcSliceH == 1080 && dstSemi
                && dstW == 1280 && dstH == 720) {
            scaleNv12Fast(src, dst, srcW, srcH, dstW, dstH);
            return;
        }
        int[] xMap = new int[dstW];
        int[] yMap = new int[dstH];
        for (int x = 0; x < dstW; x++) xMap[x] = x * srcW / dstW;
        for (int y = 0; y < dstH; y++) yMap[y] = y * srcH / dstH;
        int srcYSize = srcStride * srcSliceH;
        int srcCSize = (srcStride / 2) * (srcSliceH / 2);
        int dstYSize = dstW * dstH;
        int dstUv = dstYSize;
        int dstU = dstYSize;
        int dstV = dstYSize + (dstW / 2) * (dstH / 2);
        for (int y = 0; y < dstH; y++) {
            int sRow = yMap[y] * srcStride;
            int dRow = y * dstW;
            for (int x = 0; x < dstW; x++) {
                dst[dRow + x] = src[sRow + xMap[x]];
            }
        }
        for (int y = 0; y < dstH / 2; y++) {
            int sy = y * 2 * (srcH / 2) / dstH;
            int dRowUv = dstUv + y * dstW;
            int dRowU = dstU + y * (dstW / 2);
            int dRowV = dstV + y * (dstW / 2);
            for (int x = 0; x < dstW / 2; x++) {
                int sx = x * 2 * (srcW / 2) / dstW;
                byte u;
                byte v;
                if (srcSemi) {
                    int idx = srcYSize + sy * srcStride + sx * 2;
                    u = src[idx];
                    v = src[idx + 1];
                } else {
                    int idxU = srcYSize + sy * (srcStride / 2) + sx;
                    int idxV = srcYSize + srcCSize + sy * (srcStride / 2) + sx;
                    u = src[idxU];
                    v = src[idxV];
                }
                if (dstSemi) {
                    dst[dRowUv + x * 2] = u;
                    dst[dRowUv + x * 2 + 1] = v;
                } else {
                    dst[dRowU + x] = u;
                    dst[dRowV + x] = v;
                }
            }
        }
    }

    private static void scaleNv12Fast(byte[] src, byte[] dst, int srcW, int srcH, int dstW, int dstH) {
        for (int y = 0; y < dstH; y++) {
            // One-field deinterlace for 1080i source.
            int sy = ((y * 3) >> 1) & ~1;
            int sRow = sy * srcW;
            int dRow = y * dstW;
            for (int g = 0; g < dstW / 8; g++) {
                System.arraycopy(src, sRow + g * 9, dst, dRow + g * 8, 8);
            }
        }
        int sUv = srcW * srcH;
        int dUv = dstW * dstH;
        for (int y = 0; y < dstH / 2; y++) {
            int sy = (y * 3) >> 1;
            int sRow = sUv + sy * srcW;
            int dRow = dUv + y * dstW;
            for (int g = 0; g < dstW / 16; g++) {
                System.arraycopy(src, sRow + g * 18, dst, dRow + g * 16, 16);
            }
        }
    }
}
