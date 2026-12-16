package com.hakurei.zd1bench;

import android.graphics.PixelFormat;
import android.graphics.SurfaceTexture;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Debug;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicLong;

/**
 * File-based Gate 1 benchmark.
 *
 * Modes:
 *   decode : MPEG-2 decode only, headless (SurfaceTexture -> pbuffer, no display vsync)
 *   enc30  : decode -> GL 720p -> H.264 3Mbps, ~30fps output
 *   enc60  : decode -> GL 720p -> H.264 3Mbps, ~60fps output
 *   mp430  : same as enc30 + MediaMuxer MP4 (video only)
 *
 * Each "run" processes the sample once. The caller warms up once and then
 * measures N runs. The speed is content PTS duration / steady-state wall time.
 */
public class BenchRunner implements Runnable {

    public static final String TAG = "ZD1BENCH";

    private static final boolean nativeScaler;
    static {
        boolean loaded = false;
        try {
            System.loadLibrary("benchscaler");
            loaded = true;
        } catch (Throwable t) {
            Log.w(TAG, "native scaler not available; using Java scaler", t);
        }
        nativeScaler = loaded;
    }

    private static native boolean nativeScaleNv12Buffer(
            ByteBuffer src, int srcOffset, ByteBuffer dst, int dstOffset,
            int srcW, int srcH, int dstW, int dstH);

    private static native boolean nativeRgbaToNv12(
            ByteBuffer rgba, ByteBuffer nv12, int width, int height, boolean flipY);

    private static native boolean nativeRgbaToNv12Strided(
            ByteBuffer rgba, int rgbaOffset, ByteBuffer nv12,
            int width, int height, int stride, boolean flipY);

    public interface Listener {
        void onLog(String line);
        void onProgress(String line);
        void onDone(String report, boolean pass);
    }

    public static class Config {
        public String mode = "decode";
        public int runs = 1;
        public String samplePath;
        public String reportPath;
        public String outDir;
    }

    private static class RunStats {
        String mode = "";
        double contentSec;
        double steadySec;
        double speed;
        long decoded;
        long rendered;
        long skipped;
        long encoded;
        long dropped;
        double glMs;
        double encodeMs;
        double muxMs;
        double tempMaxC = -1;
        double cpuPercent;
        double memMB;
        double totalElapsedSec;
        double inputCapacityFps;
        double outputCapacityFps;
        double outputFpsActual;
        double expectedOutFrames;
        int outputFps;
        int outW;
        int outH;
        boolean paced;
        boolean synthetic;
        boolean byteBuffer;
        boolean hybrid;
        boolean readerHybrid;
        long callbacks;
        long encodeDrops;
        double updateMs;
        double swapMs;
        double releaseMs;
        double scaleMs;
        double readbackMs;
        double convertMs;
        double closeMs;
        String mp4Path;
        String error;
    }

    private final Config cfg;
    private final Listener listener;
    private volatile boolean stop;
    private volatile boolean sampling;
    private Thread thermalThread;
    private final AtomicLong tempMaxMilliC = new AtomicLong(-1);

    public BenchRunner(Config cfg, Listener listener) {
        this.cfg = cfg;
        this.listener = listener;
    }

    public void stop() {
        stop = true;
    }

    @Override
    public void run() {
        String report;
        boolean pass = false;
        try {
            File sample = new File(cfg.samplePath);
            if (!sample.isFile()) {
                throw new IOException("sample not found: " + sample.getAbsolutePath()
                        + "\nPush it with: adb push sample_clear.ts "
                        + sample.getAbsolutePath());
            }
            startThermal();
            listener.onLog("sample: " + sample.getAbsolutePath() + " (" + sample.length() + " bytes)");
            listener.onLog("mode: " + cfg.mode + ", runs: " + cfg.runs);

            RunStats warm;
            if (cfg.mode.startsWith("syn")) {
                // Encoder-only: skip the warm-up so we do not create two
                // hardware encoder instances back to back.
                warm = new RunStats();
                warm.mode = "warmup skipped";
            } else {
                listener.onProgress("warm-up (" + cfg.mode + ")");
                warm = runOne(true);
                if (stop) throw new IOException("stopped");
                // Give the codec service a moment to release the previous instance.
                try { Thread.sleep(500); } catch (InterruptedException ignored) {}
            }

            List<RunStats> measured = new ArrayList<>();
            for (int i = 0; i < cfg.runs; i++) {
                if (stop) throw new IOException("stopped");
                listener.onProgress("run " + (i + 1) + "/" + cfg.runs + " (" + cfg.mode + ")");
                RunStats s = runOne(false);
                measured.add(s);
                try { Thread.sleep(300); } catch (InterruptedException ignored) {}
                listener.onLog(String.format(Locale.US,
                        "run %d: speed=%.3fx content=%.2fs steady=%.2fs decoded=%d rendered=%d skipped=%d encoded=%d dropped=%d",
                        i + 1, s.speed, s.contentSec, s.steadySec,
                        s.decoded, s.rendered, s.skipped, s.encoded, s.dropped));
            }
            stopThermal();
            RunStats aggregate = aggregate(measured);
            report = buildReport(sample, warm, measured, aggregate);
            pass = isPass(aggregate);
            writeReport(report);
        } catch (Throwable t) {
            stopThermal();
            Log.e(TAG, "benchmark failed", t);
            report = "ZD1 Bench failed\n" + t.getClass().getSimpleName() + ": " + t.getMessage()
                    + "\n" + android.util.Log.getStackTraceString(t) + "\nDONE\n";
            try {
                writeReport(report);
            } catch (Throwable ignored) {
            }
        }
        listener.onDone(report, pass);
    }

    private RunStats runOne(boolean warmup) throws Exception {
        boolean paced = cfg.mode.endsWith("_rt");
        String baseMode = paced ? cfg.mode.substring(0, cfg.mode.length() - 3) : cfg.mode;
        boolean synthetic = baseMode.startsWith("syn");
        boolean byteBuffer = baseMode.startsWith("bb");
        boolean hybrid = baseMode.startsWith("hy");
        boolean readerHybrid = baseMode.startsWith("hr");
        boolean encode = synthetic || byteBuffer || hybrid || readerHybrid
                || baseMode.startsWith("enc") || baseMode.equals("mp430");
        boolean mux = baseMode.equals("mp430");
        int outputFps = (baseMode.startsWith("enc60") || baseMode.startsWith("syn60")
                || baseMode.startsWith("bb60") || baseMode.startsWith("hy60")
                || baseMode.startsWith("hr60")) ? 60
                : (baseMode.startsWith("enc15") || baseMode.startsWith("syn15")
                || baseMode.startsWith("bb15") || baseMode.startsWith("hy15")
                || baseMode.startsWith("hr15")) ? 15
                : (encode ? 30 : 0);
        int outW = baseMode.contains("540") ? 960 : 1280;
        int outH = baseMode.contains("540") ? 540 : 720;
        int bitrate = outW >= 1280 ? 3000000 : 2000000;

        if (synthetic) {
            return runSynthetic(warmup, outputFps, outW, outH, bitrate);
        }
        if (readerHybrid) {
            return runHybridReader(warmup, paced, outputFps, outW, outH, bitrate);
        }
        if (hybrid) {
            return runHybrid(warmup, paced, outputFps, outW, outH, bitrate);
        }
        if (byteBuffer) {
            int bbOperatingRate = 0;
            int bbFeedBatch = 4;
            int bbOutTimeoutUs = 1000;
            if (baseMode.contains("_tall")) {
                bbOperatingRate = 120;
                bbFeedBatch = 8;
                bbOutTimeoutUs = 0;
            } else {
                if (baseMode.contains("_t60")) bbOperatingRate = 60;
                if (baseMode.contains("_t120")) bbOperatingRate = 120;
                if (baseMode.contains("_t8")) bbFeedBatch = 8;
                if (baseMode.contains("_t0")) bbOutTimeoutUs = 0;
            }
            return runByteBuffer(warmup, paced, outputFps, outW, outH, bitrate,
                    bbOperatingRate, bbFeedBatch, bbOutTimeoutUs);
        }

        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        GlPipeline gl = null;
        MediaMuxer muxer = null;
        boolean muxStarted = false;
        int muxTrack = -1;
        File mp4File = null;

        RunStats st = new RunStats();
        st.mode = cfg.mode + (warmup ? " (warmup)" : "");
        st.paced = paced;
        st.outputFps = outputFps;
        st.outW = outW;
        st.outH = outH;

        long cpuStart = Process.getElapsedCpuTime();
        long totalStartNs = System.nanoTime();
        long firstFrameNs = 0;
        long lastDecodedNs = 0;
        long firstEncodedNs = 0;
        long lastEncodedNs = 0;
        long endNs = 0;
        long firstPtsUs = -1;
        long lastPtsUs = -1;
        long glTimeNs = 0;
        long encTimeNs = 0;
        long muxTimeNs = 0;
        long releaseNs = 0;
        long decoded = 0;
        long encoded = 0;

        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(cfg.samplePath);

            int videoTrack = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    inputFormat = f;
                    break;
                }
            }
            if (videoTrack < 0 || inputFormat == null) {
                throw new IOException("no video track in " + cfg.samplePath);
            }
            extractor.selectTrack(videoTrack);

            int srcW = getInt(inputFormat, MediaFormat.KEY_WIDTH, 1440);
            int srcH = getInt(inputFormat, MediaFormat.KEY_HEIGHT, 1080);
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            listener.onLog("video: " + mime + " " + srcW + "x" + srcH
                    + " rotate=" + getInt(inputFormat, "rotation-degrees", 0));

            Surface encoderInput = null;
            if (encode) {
                encoder = MediaCodec.createEncoderByType("video/avc");
                MediaFormat ef = MediaFormat.createVideoFormat("video/avc", outW, outH);
                ef.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                ef.setInteger(MediaFormat.KEY_FRAME_RATE, outputFps);
                ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                ef.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
                ef.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoderInput = encoder.createInputSurface();
                if (encoderInput == null) throw new IOException("encoder.createInputSurface() == null");
                encoder.start();
            }

            gl = new GlPipeline(encoderInput, srcW, srcH, outW, outH, outputFps);
            gl.init();

            decoder = MediaCodec.createDecoderByType(mime == null ? "video/mpeg2" : mime);
            decoder.configure(inputFormat, gl.getDecoderSurface(), null, 0);
            decoder.start();

            if (mux) {
                File dir = new File(cfg.outDir);
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create " + dir);
                String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
                mp4File = new File(dir, "bench_" + ts + ".mp4");
                muxer = new MediaMuxer(mp4File.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                st.mp4Path = mp4File.getAbsolutePath();
            }

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
            ByteBuffer sampleBuffer = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            boolean inputDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            long deadline = System.currentTimeMillis() + 300000L;
            long feedStartNs = System.nanoTime();

            while (!decoderDone && !stop && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    // Keep several decoder inputs in flight. Feeding one sample
                    // and then waiting for one output serializes the decoder and
                    // roughly halves its throughput.
                    for (int k = 0; k < 4; k++) {
                        int inIndex = decoder.dequeueInputBuffer(0);
                        if (inIndex < 0) break;
                        sampleBuffer.clear();
                        int size = extractor.readSampleData(sampleBuffer, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                            break;
                        }
                        long ptsUs = extractor.getSampleTime();
                        if (firstPtsUs < 0) firstPtsUs = ptsUs;
                        lastPtsUs = ptsUs;
                        if (paced) {
                            long targetNs = feedStartNs + Math.max(0, ptsUs - firstPtsUs) * 1000L;
                            paceUntil(targetNs);
                        }
                        ByteBuffer in = decoder.getInputBuffer(inIndex);
                        if (in == null) throw new IOException("decoder input buffer null");
                        in.clear();
                        sampleBuffer.position(0);
                        sampleBuffer.limit(size);
                        in.put(sampleBuffer);
                        decoder.queueInputBuffer(inIndex, 0, size, ptsUs,
                                extractor.getSampleFlags());
                        extractor.advance();
                    }
                }

                int outIndex = decoder.dequeueOutputBuffer(info, 1000);
                if (outIndex >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0 && !eos) {
                        long now = System.nanoTime();
                        if (firstFrameNs == 0) firstFrameNs = now;
                        lastDecodedNs = now;
                        decoded++;
                    }
                    long r0 = System.nanoTime();
                    decoder.releaseOutputBuffer(outIndex, true);
                    releaseNs += System.nanoTime() - r0;
                    if (eos) decoderDone = true;
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = decoder.getOutputFormat();
                    int w = getInt(of, MediaFormat.KEY_WIDTH, srcW);
                    int h = getInt(of, MediaFormat.KEY_HEIGHT, srcH);
                    gl.setDefaultBufferSize(w, h);
                    listener.onLog("decoder output: " + w + "x" + h);
                }

                if (encode) {
                    long t0 = System.nanoTime();
                    while (true) {
                        int eIndex = encoder.dequeueOutputBuffer(encInfo, 0);
                        if (eIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                        if (eIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (mux && !muxStarted) {
                                MediaFormat ef = encoder.getOutputFormat();
                                muxTrack = muxer.addTrack(ef);
                                muxer.start();
                                muxStarted = true;
                            }
                        } else if (eIndex >= 0) {
                            boolean codecConfig =
                                    (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            if (encInfo.size > 0 && !codecConfig) {
                                long now = System.nanoTime();
                                if (firstEncodedNs == 0) firstEncodedNs = now;
                                lastEncodedNs = now;
                                encoded++;
                                if (mux && muxStarted) {
                                    ByteBuffer buf = encoder.getOutputBuffer(eIndex);
                                    if (buf != null) {
                                        buf.position(encInfo.offset);
                                        buf.limit(encInfo.offset + encInfo.size);
                                        long m0 = System.nanoTime();
                                        muxer.writeSampleData(muxTrack, buf, encInfo);
                                        muxTimeNs += System.nanoTime() - m0;
                                    }
                                }
                            }
                            boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                            encoder.releaseOutputBuffer(eIndex, false);
                            if (eos) {
                                encoderDone = true;
                                break;
                            }
                        } else {
                            break;
                        }
                    }
                    encTimeNs += System.nanoTime() - t0;
                }
            }

            if (!inputDone && !stop) {
                int inIndex = decoder.dequeueInputBuffer(100000);
                if (inIndex >= 0) {
                    decoder.queueInputBuffer(inIndex, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            }

            // Let the GL thread drain. This wait is outside the steady-state
            // measurement window; otherwise a 5s timeout would look like slow
            // transcoding.
            gl.waitForIdle(1500);

            if (encode && !stop) {
                try {
                    encoder.signalEndOfInputStream();
                } catch (Throwable t) {
                    Log.w(TAG, "signalEndOfInputStream failed", t);
                }
                long eosDeadline = System.currentTimeMillis() + 15000L;
                while (!encoderDone && System.currentTimeMillis() < eosDeadline) {
                    int eIndex = encoder.dequeueOutputBuffer(encInfo, 10000);
                    if (eIndex == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                    if (eIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (mux && !muxStarted) {
                            muxTrack = muxer.addTrack(encoder.getOutputFormat());
                            muxer.start();
                            muxStarted = true;
                        }
                        continue;
                    }
                    if (eIndex < 0) continue;
                    boolean codecConfig =
                            (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (encInfo.size > 0 && !codecConfig) {
                        long now = System.nanoTime();
                        if (firstEncodedNs == 0) firstEncodedNs = now;
                        lastEncodedNs = now;
                        encoded++;
                        if (mux && muxStarted) {
                            ByteBuffer buf = encoder.getOutputBuffer(eIndex);
                            if (buf != null) {
                                buf.position(encInfo.offset);
                                buf.limit(encInfo.offset + encInfo.size);
                                long m0 = System.nanoTime();
                                muxer.writeSampleData(muxTrack, buf, encInfo);
                                muxTimeNs += System.nanoTime() - m0;
                            }
                        }
                    }
                    boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(eIndex, false);
                    if (eos) encoderDone = true;
                }
            }

            endNs = System.nanoTime();
            st.totalElapsedSec = (endNs - totalStartNs) / 1e9;
            st.contentSec = firstPtsUs >= 0 && lastPtsUs > firstPtsUs
                    ? (lastPtsUs - firstPtsUs) / 1e6 : 0;
            long measureStartNs = encode && firstEncodedNs > 0 ? firstEncodedNs : firstFrameNs;
            long measureEndNs = encode && lastEncodedNs > 0 ? lastEncodedNs : lastDecodedNs;
            st.steadySec = measureStartNs > 0 && measureEndNs > measureStartNs
                    ? (measureEndNs - measureStartNs) / 1e9 : st.totalElapsedSec;
            if (st.contentSec <= 0) {
                long durUs = getLong(inputFormat, MediaFormat.KEY_DURATION, 0);
                if (durUs > 0) st.contentSec = durUs / 1e6;
            }
            st.speed = st.steadySec > 0 ? st.contentSec / st.steadySec : 0;
            st.decoded = decoded;
            st.rendered = gl.getRenderedFrames();
            st.skipped = gl.getSkippedFrames();
            st.encoded = encoded;
            st.dropped = encode
                    ? Math.max(0, decoded - st.skipped - encoded)
                    : Math.max(0, decoded - st.rendered - st.skipped);
            double consumed = st.rendered + st.skipped;
            st.inputCapacityFps = st.steadySec > 0 ? consumed / st.steadySec : 0;
            st.outputCapacityFps = st.steadySec > 0 ? encoded / st.steadySec : 0;
            st.outputFpsActual = st.contentSec > 0 ? encoded / st.contentSec : 0;
            st.expectedOutFrames = st.contentSec * outputFps;
            st.callbacks = gl.getCallbackCount();
            st.updateMs = decoded > 0 ? gl.getUpdateNs() / (double) decoded / 1e6 : 0;
            st.swapMs = decoded > 0 ? gl.getSwapNs() / (double) decoded / 1e6 : 0;
            st.releaseMs = decoded > 0 ? releaseNs / (double) decoded / 1e6 : 0;
            glTimeNs = gl.getGlTimeNs();
            st.glMs = decoded > 0 ? glTimeNs / (double) decoded / 1e6 : 0;
            st.encodeMs = encoded > 0 ? encTimeNs / (double) encoded / 1e6 : 0;
            st.muxMs = encoded > 0 ? muxTimeNs / (double) encoded / 1e6 : 0;
            long cpuEnd = Process.getElapsedCpuTime();
            long wallMs = Math.max(1, (endNs - totalStartNs) / 1000000L);
            st.cpuPercent = (cpuEnd - cpuStart) * 100.0 / wallMs;
            st.memMB = memoryMb();
            long tmax = tempMaxMilliC.get();
            st.tempMaxC = tmax > 0 ? tmax / 1000.0 : -1;

            if (mux && !muxStarted) {
                st.error = "no encoded frames (muxer not started)";
            }
        } finally {
            // Order matters: decoder -> GL -> encoder -> muxer -> extractor.
            try { if (decoder != null) { decoder.stop(); } } catch (Throwable ignored) {}
            try { if (decoder != null) { decoder.release(); } } catch (Throwable ignored) {}
            try { if (gl != null) { gl.release(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.stop(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.release(); } } catch (Throwable ignored) {}
            try {
                if (muxer != null) {
                    if (muxStarted) muxer.stop();
                    muxer.release();
                }
            } catch (Throwable ignored) {}
            try { if (extractor != null) { extractor.release(); } } catch (Throwable ignored) {}
        }
        return st;
    }

    private RunStats runByteBuffer(boolean warmup, boolean paced, int outputFps, int outW, int outH, int bitrate,
                                   int operatingRate, int feedBatch, int outTimeoutUs) throws Exception {
        RunStats st = new RunStats();
        st.mode = cfg.mode + (warmup ? " (warmup)" : "");
        st.paced = paced;
        st.byteBuffer = true;
        st.outputFps = outputFps;
        st.outW = outW;
        st.outH = outH;
        long cpuStart = Process.getElapsedCpuTime();
        long totalStart = System.nanoTime();

        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(cfg.samplePath);
            int videoTrack = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    inputFormat = f;
                    break;
                }
            }
            if (videoTrack < 0 || inputFormat == null) throw new IOException("no video track");
            extractor.selectTrack(videoTrack);
            int inW = getInt(inputFormat, MediaFormat.KEY_WIDTH, 1440);
            int inH = getInt(inputFormat, MediaFormat.KEY_HEIGHT, 1080);
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            listener.onLog("bb video: " + mime + " " + inW + "x" + inH);

            decoder = MediaCodec.createDecoderByType(mime == null ? "video/mpeg2" : mime);
            if (operatingRate > 0) {
                inputFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, operatingRate);
                listener.onLog("bb decoder tune: operating-rate=" + operatingRate
                        + " feed=" + feedBatch + " out-timeout-us=" + outTimeoutUs);
            }
            decoder.configure(inputFormat, null, null, 0);
            decoder.start();

            int[] colors = {21, 19, 0x7F420888, 39, 20};
            int chosenColor = -1;
            for (int color : colors) {
                try {
                    encoder = createByteBufferEncoder(color, outW, outH, outputFps, bitrate);
                    chosenColor = color;
                    break;
                } catch (Throwable t) {
                    listener.onLog("bb encoder color " + color + " failed: " + t);
                    if (encoder != null) {
                        try { encoder.release(); } catch (Throwable ignored) {}
                        encoder = null;
                    }
                }
            }
            if (encoder == null) throw new IOException("no ByteBuffer encoder color format");
            boolean dstSemi = chosenColor == 21 || chosenColor == 39 || chosenColor == 0x7F420888;
            listener.onLog("bb encoder color=" + chosenColor + " semi=" + dstSemi);

            int dstYSize = outW * outH;
            int dstSize = dstYSize * 3 / 2;
            byte[] dst = new byte[dstSize];
            ByteBuffer target = ByteBuffer.allocateDirect(dstSize);
            byte[] srcBytes = new byte[inW * inH * 3 / 2];
            int[] xMap = null, yMap = null, xMap2 = null, yMap2 = null;
            boolean srcSemi = false, srcPlanar = false;
            int srcW = inW, srcH = inH, srcStride = inW, srcSliceH = inH;

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
            ByteBuffer sampleBuffer = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            boolean inputDone = false, decoderDone = false, encoderDone = false;
            long deadline = System.currentTimeMillis() + 300000L;
            long feedStartNs = System.nanoTime();
            long firstPtsUs = -1, lastPtsUs = -1;
            long firstEncodedNs = 0, lastEncodedNs = 0, firstScaledNs = 0;
            long scaleNs = 0, encNs = 0;
            long decoded = 0, scaled = 0, skipped = 0, encoded = 0;
            int divisor = outputFps > 0 ? Math.max(1, Math.round(60f / outputFps)) : 1;

            while (!decoderDone && !stop && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    for (int k = 0; k < feedBatch; k++) {
                        int inIndex = decoder.dequeueInputBuffer(0);
                        if (inIndex < 0) break;
                        sampleBuffer.clear();
                        int size = extractor.readSampleData(sampleBuffer, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                            break;
                        }
                        long ptsUs = extractor.getSampleTime();
                        if (firstPtsUs < 0) firstPtsUs = ptsUs;
                        lastPtsUs = ptsUs;
                        if (paced) {
                            long targetNs = feedStartNs + Math.max(0, ptsUs - firstPtsUs) * 1000L;
                            paceUntil(targetNs);
                        }
                        ByteBuffer in = decoder.getInputBuffer(inIndex);
                        if (in == null) throw new IOException("decoder input buffer null");
                        in.clear();
                        sampleBuffer.position(0);
                        sampleBuffer.limit(size);
                        in.put(sampleBuffer);
                        decoder.queueInputBuffer(inIndex, 0, size, ptsUs, extractor.getSampleFlags());
                        extractor.advance();
                    }
                }

                int outIndex = decoder.dequeueOutputBuffer(info, outTimeoutUs);
                if (outIndex >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0 && !eos) {
                        decoded++;
                        boolean doScale = outputFps <= 0 || ((decoded - 1) % divisor == 0);
                        if (!doScale) {
                            skipped++;
                            decoder.releaseOutputBuffer(outIndex, false);
                        } else {
                            if (xMap == null) throw new IOException("decoder output format not received");
                            ByteBuffer src = decoder.getOutputBuffer(outIndex);
                            if (src == null) throw new IOException("decoder output buffer null");
                            src.position(info.offset);
                            src.limit(info.offset + info.size);
                            long s0 = System.nanoTime();
                            boolean nativeOk = false;
                            if (nativeScaler && srcSemi && !srcPlanar
                                    && srcW == 1440 && srcH == 1080
                                    && srcStride == 1440 && srcSliceH == 1080
                                    && dstSemi && outW == 1280 && outH == 720
                                    && src.isDirect() && target.isDirect()
                                    && src.capacity() >= info.offset + 1440 * 1080 * 3 / 2) {
                                target.clear();
                                target.limit(dstSize);
                                try {
                                    nativeOk = nativeScaleNv12Buffer(src, info.offset, target, 0,
                                            srcW, srcH, outW, outH);
                                } catch (Throwable t) {
                                    Log.w(TAG, "native direct scaler failed; falling back", t);
                                }
                            }
                            if (nativeOk) {
                                target.position(0);
                                target.limit(dstSize);
                            } else {
                                if (srcBytes.length < info.size) srcBytes = new byte[info.size];
                                src.position(info.offset);
                                src.limit(info.offset + info.size);
                                src.get(srcBytes, 0, info.size);
                                scaleYuv(srcBytes, srcSemi, srcPlanar, srcW, srcH, srcStride, srcSliceH,
                                        dst, dstSemi, outW, outH, xMap, yMap, xMap2, yMap2);
                                target.clear();
                                target.put(dst);
                                target.position(0);
                                target.limit(dstSize);
                            }
                            scaleNs += System.nanoTime() - s0;
                            int eIn = encoder.dequeueInputBuffer(10000);
                            if (eIn >= 0) {
                                ByteBuffer eBuf = encoder.getInputBuffer(eIn);
                                if (eBuf == null) throw new IOException("encoder input buffer null");
                                eBuf.clear();
                                eBuf.put(target);
                                encoder.queueInputBuffer(eIn, 0, dstSize, info.presentationTimeUs, 0);
                                scaled++;
                                if (firstScaledNs == 0) firstScaledNs = System.nanoTime();
                            }
                            decoder.releaseOutputBuffer(outIndex, false);
                        }
                    } else {
                        decoder.releaseOutputBuffer(outIndex, false);
                        if (eos) decoderDone = true;
                    }

                    long e0 = System.nanoTime();
                    while (true) {
                        int eIndex = encoder.dequeueOutputBuffer(encInfo, 0);
                        if (eIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                        if (eIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                        if (eIndex < 0) break;
                        boolean codecConfig = (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (encInfo.size > 0 && !codecConfig) {
                            long now = System.nanoTime();
                            if (firstEncodedNs == 0) firstEncodedNs = now;
                            lastEncodedNs = now;
                            encoded++;
                        }
                        boolean encEos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        encoder.releaseOutputBuffer(eIndex, false);
                        if (encEos) encoderDone = true;
                    }
                    encNs += System.nanoTime() - e0;
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = decoder.getOutputFormat();
                    srcW = getInt(of, MediaFormat.KEY_WIDTH, inW);
                    srcH = getInt(of, MediaFormat.KEY_HEIGHT, inH);
                    srcStride = getInt(of, "stride", srcW);
                    srcSliceH = getInt(of, "slice-height", srcH);
                    int color = getInt(of, MediaFormat.KEY_COLOR_FORMAT, -1);
                    srcSemi = color == 21 || color == 39 || color == 0x7F420888;
                    srcPlanar = color == 19 || color == 20;
                    listener.onLog("bb decoder output: " + srcW + "x" + srcH
                            + " color=" + color + " stride=" + srcStride + " slice=" + srcSliceH);
                    Log.i(TAG, "bb decoder output: " + srcW + "x" + srcH
                            + " color=" + color + " stride=" + srcStride + " slice=" + srcSliceH);
                    if (!srcSemi && !srcPlanar) {
                        throw new IOException("unsupported decoder color format: " + color);
                    }
                    xMap = new int[outW];
                    yMap = new int[outH];
                    for (int x = 0; x < outW; x++) xMap[x] = x * srcW / outW;
                    for (int y = 0; y < outH; y++) yMap[y] = y * srcH / outH;
                    xMap2 = new int[outW / 2];
                    yMap2 = new int[outH / 2];
                    for (int x = 0; x < outW / 2; x++) xMap2[x] = x * (srcW / 2) / (outW / 2);
                    for (int y = 0; y < outH / 2; y++) yMap2[y] = y * (srcH / 2) / (outH / 2);
                    int needed = srcStride * srcSliceH * 3 / 2;
                    if (srcBytes.length < needed) srcBytes = new byte[needed];
                }
            }

            if (!inputDone && !stop) {
                int inIndex = decoder.dequeueInputBuffer(100000);
                if (inIndex >= 0) {
                    decoder.queueInputBuffer(inIndex, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            }

            if (!stop) {
                int eosIn = encoder.dequeueInputBuffer(100000);
                if (eosIn >= 0) {
                    encoder.queueInputBuffer(eosIn, 0, 0, lastPtsUs > 0 ? lastPtsUs : 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
                long eosDeadline = System.currentTimeMillis() + 5000L;
                while (!encoderDone && System.currentTimeMillis() < eosDeadline) {
                    int eIndex = encoder.dequeueOutputBuffer(encInfo, 10000);
                    if (eIndex == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                    if (eIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                    if (eIndex < 0) continue;
                    boolean codecConfig = (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (encInfo.size > 0 && !codecConfig) {
                        long now = System.nanoTime();
                        if (firstEncodedNs == 0) firstEncodedNs = now;
                        lastEncodedNs = now;
                        encoded++;
                    }
                    boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(eIndex, false);
                    if (eos) encoderDone = true;
                }
            }

            long totalEnd = System.nanoTime();
            st.contentSec = firstPtsUs >= 0 && lastPtsUs > firstPtsUs
                    ? (lastPtsUs - firstPtsUs) / 1e6 : 0;
            st.totalElapsedSec = (totalEnd - totalStart) / 1e9;
            long measureStart = firstEncodedNs > 0 ? firstEncodedNs : firstScaledNs;
            long measureEnd = lastEncodedNs > 0 ? lastEncodedNs : totalEnd;
            st.steadySec = measureStart > 0 && measureEnd > measureStart
                    ? (measureEnd - measureStart) / 1e9 : st.totalElapsedSec;
            st.speed = st.steadySec > 0 ? st.contentSec / st.steadySec : 0;
            st.decoded = decoded;
            st.rendered = scaled;
            st.skipped = skipped;
            st.encoded = encoded;
            st.dropped = Math.max(0, decoded - skipped - encoded);
            st.scaleMs = scaled > 0 ? scaleNs / (double) scaled / 1e6 : 0;
            st.encodeMs = encoded > 0 ? encNs / (double) encoded / 1e6 : 0;
            st.inputCapacityFps = st.steadySec > 0 ? (scaled + skipped) / st.steadySec : 0;
            st.outputCapacityFps = st.steadySec > 0 ? encoded / st.steadySec : 0;
            st.outputFpsActual = st.contentSec > 0 ? encoded / st.contentSec : 0;
            st.expectedOutFrames = st.contentSec * outputFps;
            st.cpuPercent = (Process.getElapsedCpuTime() - cpuStart) * 100.0
                    / Math.max(1, (totalEnd - totalStart) / 1000000L);
            st.memMB = memoryMb();
            long tmax = tempMaxMilliC.get();
            st.tempMaxC = tmax > 0 ? tmax / 1000.0 : -1;
            return st;
        } finally {
            try { if (decoder != null) { decoder.stop(); } } catch (Throwable ignored) {}
            try { if (decoder != null) { decoder.release(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.stop(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.release(); } } catch (Throwable ignored) {}
            try { if (extractor != null) { extractor.release(); } } catch (Throwable ignored) {}
        }
    }

    private RunStats runHybrid(boolean warmup, boolean paced, int outputFps, int outW, int outH, int bitrate) throws Exception {
        RunStats st = new RunStats();
        st.mode = cfg.mode + (warmup ? " (warmup)" : "");
        st.paced = paced;
        st.hybrid = true;
        st.outputFps = outputFps;
        st.outW = outW;
        st.outH = outH;

        long cpuStart = Process.getElapsedCpuTime();
        long totalStart = System.nanoTime();
        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        HybridPipeline pipeline = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(cfg.samplePath);
            int videoTrack = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    inputFormat = f;
                    break;
                }
            }
            if (videoTrack < 0 || inputFormat == null) throw new IOException("no video track");
            extractor.selectTrack(videoTrack);
            int inW = getInt(inputFormat, MediaFormat.KEY_WIDTH, 1440);
            int inH = getInt(inputFormat, MediaFormat.KEY_HEIGHT, 1080);
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            listener.onLog("hy video: " + mime + " " + inW + "x" + inH);

            int chosenColor = -1;
            for (int color : new int[]{21}) {
                try {
                    encoder = createByteBufferEncoder(color, outW, outH, outputFps, bitrate);
                    chosenColor = color;
                    break;
                } catch (Throwable t) {
                    listener.onLog("hy encoder color " + color + " failed: " + t);
                    if (encoder != null) {
                        try { encoder.release(); } catch (Throwable ignored) {}
                        encoder = null;
                    }
                }
            }
            if (encoder == null) throw new IOException("no NV12 ByteBuffer encoder");
            listener.onLog("hy encoder color=" + chosenColor);

            pipeline = new HybridPipeline(encoder, inW, inH, outW, outH, outputFps);
            pipeline.init();

            decoder = MediaCodec.createDecoderByType(mime == null ? "video/mpeg2" : mime);
            decoder.configure(inputFormat, pipeline.getDecoderSurface(), null, 0);
            decoder.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer sampleBuffer = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            boolean inputDone = false, decoderDone = false;
            long deadline = System.currentTimeMillis() + 300000L;
            long feedStartNs = System.nanoTime();
            long firstPtsUs = -1, lastPtsUs = -1;
            long decoded = 0;

            while (!decoderDone && !stop && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    for (int k = 0; k < 4; k++) {
                        int inIndex = decoder.dequeueInputBuffer(0);
                        if (inIndex < 0) break;
                        sampleBuffer.clear();
                        int size = extractor.readSampleData(sampleBuffer, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                            break;
                        }
                        long ptsUs = extractor.getSampleTime();
                        if (firstPtsUs < 0) firstPtsUs = ptsUs;
                        lastPtsUs = ptsUs;
                        if (paced) {
                            long targetNs = feedStartNs + Math.max(0, ptsUs - firstPtsUs) * 1000L;
                            paceUntil(targetNs);
                        }
                        ByteBuffer in = decoder.getInputBuffer(inIndex);
                        if (in == null) throw new IOException("decoder input buffer null");
                        in.clear();
                        sampleBuffer.position(0);
                        sampleBuffer.limit(size);
                        in.put(sampleBuffer);
                        decoder.queueInputBuffer(inIndex, 0, size, ptsUs, extractor.getSampleFlags());
                        extractor.advance();
                    }
                }

                int outIndex = decoder.dequeueOutputBuffer(info, 1000);
                if (outIndex >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0 && !eos) decoded++;
                    decoder.releaseOutputBuffer(outIndex, true);
                    if (eos) decoderDone = true;
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = decoder.getOutputFormat();
                    int w = getInt(of, MediaFormat.KEY_WIDTH, inW);
                    int h = getInt(of, MediaFormat.KEY_HEIGHT, inH);
                    pipeline.setDefaultBufferSize(w, h);
                    listener.onLog("hy decoder output: " + w + "x" + h);
                }
            }

            if (!inputDone && !stop) {
                int inIndex = decoder.dequeueInputBuffer(100000);
                if (inIndex >= 0) {
                    decoder.queueInputBuffer(inIndex, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            }

            pipeline.waitForIdle(2500);
            if (!stop) pipeline.queueEosAndDrain(8000);

            long totalEnd = System.nanoTime();
            st.contentSec = firstPtsUs >= 0 && lastPtsUs > firstPtsUs
                    ? (lastPtsUs - firstPtsUs) / 1e6 : 0;
            if (st.contentSec <= 0) {
                long durUs = getLong(inputFormat, MediaFormat.KEY_DURATION, 0);
                if (durUs > 0) st.contentSec = durUs / 1e6;
            }
            st.totalElapsedSec = (totalEnd - totalStart) / 1e9;
            long measureStart = pipeline.getFirstEncodedNs();
            long measureEnd = pipeline.getLastEncodedNs();
            st.steadySec = measureStart > 0 && measureEnd > measureStart
                    ? (measureEnd - measureStart) / 1e9 : st.totalElapsedSec;
            st.speed = st.steadySec > 0 ? st.contentSec / st.steadySec : 0;
            st.decoded = decoded;
            st.rendered = pipeline.getRendered();
            st.skipped = pipeline.getSkipped();
            st.encoded = pipeline.getEncoded();
            st.encodeDrops = pipeline.getEncodeDrops();
            st.dropped = Math.max(0, decoded - st.skipped - st.encoded);
            long readbacks = pipeline.getReadbacks();
            st.readbackMs = readbacks > 0 ? pipeline.getReadbackNs() / (double) readbacks / 1e6 : 0;
            st.convertMs = readbacks > 0 ? pipeline.getConvertNs() / (double) readbacks / 1e6 : 0;
            st.encodeMs = st.encoded > 0 ? pipeline.getEncodeNs() / (double) st.encoded / 1e6 : 0;
            st.inputCapacityFps = st.steadySec > 0 ? decoded / st.steadySec : 0;
            st.outputCapacityFps = st.steadySec > 0 ? st.encoded / st.steadySec : 0;
            st.outputFpsActual = st.contentSec > 0 ? st.encoded / st.contentSec : 0;
            st.expectedOutFrames = st.contentSec * outputFps;
            st.callbacks = pipeline.getCallbackCount();
            st.cpuPercent = (Process.getElapsedCpuTime() - cpuStart) * 100.0
                    / Math.max(1, (totalEnd - totalStart) / 1000000L);
            st.memMB = memoryMb();
            long tmax = tempMaxMilliC.get();
            st.tempMaxC = tmax > 0 ? tmax / 1000.0 : -1;
            return st;
        } finally {
            try { if (decoder != null) { decoder.stop(); } } catch (Throwable ignored) {}
            try { if (decoder != null) { decoder.release(); } } catch (Throwable ignored) {}
            try { if (pipeline != null) pipeline.release(); } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.stop(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.release(); } } catch (Throwable ignored) {}
            try { if (extractor != null) { extractor.release(); } } catch (Throwable ignored) {}
        }
    }

    private RunStats runHybridReader(boolean warmup, boolean paced, int outputFps, int outW, int outH, int bitrate) throws Exception {
        RunStats st = new RunStats();
        st.mode = cfg.mode + (warmup ? " (warmup)" : "");
        st.paced = paced;
        st.readerHybrid = true;
        st.outputFps = outputFps;
        st.outW = outW;
        st.outH = outH;

        long cpuStart = Process.getElapsedCpuTime();
        long totalStart = System.nanoTime();
        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        ReaderPipeline pipeline = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(cfg.samplePath);
            int videoTrack = -1;
            MediaFormat inputFormat = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat f = extractor.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("video/")) {
                    videoTrack = i;
                    inputFormat = f;
                    break;
                }
            }
            if (videoTrack < 0 || inputFormat == null) throw new IOException("no video track");
            extractor.selectTrack(videoTrack);
            int inW = getInt(inputFormat, MediaFormat.KEY_WIDTH, 1440);
            int inH = getInt(inputFormat, MediaFormat.KEY_HEIGHT, 1080);
            String mime = inputFormat.getString(MediaFormat.KEY_MIME);
            listener.onLog("hr video: " + mime + " " + inW + "x" + inH);

            int chosenColor = -1;
            for (int color : new int[]{21}) {
                try {
                    encoder = createByteBufferEncoder(color, outW, outH, outputFps, bitrate);
                    chosenColor = color;
                    break;
                } catch (Throwable t) {
                    listener.onLog("hr encoder color " + color + " failed: " + t);
                    if (encoder != null) {
                        try { encoder.release(); } catch (Throwable ignored) {}
                        encoder = null;
                    }
                }
            }
            if (encoder == null) throw new IOException("no NV12 ByteBuffer encoder");
            listener.onLog("hr encoder color=" + chosenColor);

            pipeline = new ReaderPipeline(encoder, inW, inH, outW, outH, outputFps);
            pipeline.init();

            decoder = MediaCodec.createDecoderByType(mime == null ? "video/mpeg2" : mime);
            decoder.configure(inputFormat, pipeline.getDecoderSurface(), null, 0);
            decoder.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            ByteBuffer sampleBuffer = ByteBuffer.allocateDirect(2 * 1024 * 1024);
            boolean inputDone = false, decoderDone = false;
            long deadline = System.currentTimeMillis() + 300000L;
            long feedStartNs = System.nanoTime();
            long firstPtsUs = -1, lastPtsUs = -1;
            long decoded = 0;

            while (!decoderDone && !stop && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    for (int k = 0; k < 4; k++) {
                        int inIndex = decoder.dequeueInputBuffer(0);
                        if (inIndex < 0) break;
                        sampleBuffer.clear();
                        int size = extractor.readSampleData(sampleBuffer, 0);
                        if (size < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                            break;
                        }
                        long ptsUs = extractor.getSampleTime();
                        if (firstPtsUs < 0) firstPtsUs = ptsUs;
                        lastPtsUs = ptsUs;
                        if (paced) {
                            long targetNs = feedStartNs + Math.max(0, ptsUs - firstPtsUs) * 1000L;
                            paceUntil(targetNs);
                        }
                        ByteBuffer in = decoder.getInputBuffer(inIndex);
                        if (in == null) throw new IOException("decoder input buffer null");
                        in.clear();
                        sampleBuffer.position(0);
                        sampleBuffer.limit(size);
                        in.put(sampleBuffer);
                        decoder.queueInputBuffer(inIndex, 0, size, ptsUs, extractor.getSampleFlags());
                        extractor.advance();
                    }
                }

                int outIndex = decoder.dequeueOutputBuffer(info, 1000);
                if (outIndex >= 0) {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0 && !eos) decoded++;
                    decoder.releaseOutputBuffer(outIndex, true);
                    if (eos) decoderDone = true;
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = decoder.getOutputFormat();
                    int w = getInt(of, MediaFormat.KEY_WIDTH, inW);
                    int h = getInt(of, MediaFormat.KEY_HEIGHT, inH);
                    pipeline.setDefaultBufferSize(w, h);
                    listener.onLog("hr decoder output: " + w + "x" + h);
                }
            }

            if (!inputDone && !stop) {
                int inIndex = decoder.dequeueInputBuffer(100000);
                if (inIndex >= 0) {
                    decoder.queueInputBuffer(inIndex, 0, 0, 0,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            }

            pipeline.waitForIdle(3000);
            if (!stop) pipeline.finishAndDrain(12000);

            long totalEnd = System.nanoTime();
            st.contentSec = firstPtsUs >= 0 && lastPtsUs > firstPtsUs
                    ? (lastPtsUs - firstPtsUs) / 1e6 : 0;
            if (st.contentSec <= 0) {
                long durUs = getLong(inputFormat, MediaFormat.KEY_DURATION, 0);
                if (durUs > 0) st.contentSec = durUs / 1e6;
            }
            st.totalElapsedSec = (totalEnd - totalStart) / 1e9;
            long measureStart = pipeline.getFirstEncodedNs();
            long measureEnd = pipeline.getLastEncodedNs();
            st.steadySec = measureStart > 0 && measureEnd > measureStart
                    ? (measureEnd - measureStart) / 1e9 : st.totalElapsedSec;
            st.speed = st.steadySec > 0 ? st.contentSec / st.steadySec : 0;
            st.decoded = decoded;
            st.rendered = pipeline.getRendered();
            st.skipped = pipeline.getSkipped();
            st.encoded = pipeline.getEncoded();
            st.encodeDrops = pipeline.getEncodeDrops();
            st.dropped = Math.max(0, decoded - st.skipped - st.encoded);
            long readbacks = pipeline.getReadbacks();
            st.readbackMs = readbacks > 0 ? pipeline.getAcquireNs() / (double) readbacks / 1e6 : 0;
            st.convertMs = readbacks > 0 ? pipeline.getConvertNs() / (double) readbacks / 1e6 : 0;
            st.closeMs = readbacks > 0 ? pipeline.getCloseNs() / (double) readbacks / 1e6 : 0;
            st.swapMs = st.rendered > 0 ? pipeline.getSwapNs() / (double) st.rendered / 1e6 : 0;
            st.encodeMs = st.encoded > 0 ? pipeline.getEncodeNs() / (double) st.encoded / 1e6 : 0;
            st.inputCapacityFps = st.steadySec > 0 ? decoded / st.steadySec : 0;
            st.outputCapacityFps = st.steadySec > 0 ? st.encoded / st.steadySec : 0;
            st.outputFpsActual = st.contentSec > 0 ? st.encoded / st.contentSec : 0;
            st.expectedOutFrames = st.contentSec * outputFps;
            st.callbacks = pipeline.getCallbackCount();
            st.cpuPercent = (Process.getElapsedCpuTime() - cpuStart) * 100.0
                    / Math.max(1, (totalEnd - totalStart) / 1000000L);
            st.memMB = memoryMb();
            long tmax = tempMaxMilliC.get();
            st.tempMaxC = tmax > 0 ? tmax / 1000.0 : -1;
            return st;
        } finally {
            try { if (decoder != null) { decoder.stop(); } } catch (Throwable ignored) {}
            try { if (decoder != null) { decoder.release(); } } catch (Throwable ignored) {}
            try { if (pipeline != null) pipeline.release(); } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.stop(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.release(); } } catch (Throwable ignored) {}
            try { if (extractor != null) { extractor.release(); } } catch (Throwable ignored) {}
        }
    }

    private static void rgbaToNv12Java(ByteBuffer rgba, ByteBuffer nv12, int w, int h, boolean flipY) {
        int ySize = w * h;
        for (int y = 0; y < h; y++) {
            int sy = flipY ? (h - 1 - y) : y;
            int sRow = sy * w * 4;
            int dRow = y * w;
            for (int x = 0; x < w; x++) {
                int si = sRow + x * 4;
                int r = rgba.get(si) & 0xff;
                int g = rgba.get(si + 1) & 0xff;
                int b = rgba.get(si + 2) & 0xff;
                int yy = ((47 * r + 157 * g + 16 * b + 128) >> 8) + 16;
                nv12.put(dRow + x, (byte) Math.max(0, Math.min(255, yy)));
            }
        }
        for (int y = 0; y < h / 2; y++) {
            int sy = flipY ? (h - 2 - 2 * y) : (2 * y);
            int sRow = sy * w * 4;
            int dRow = ySize + y * w;
            for (int x = 0; x < w / 2; x++) {
                int si = sRow + x * 8;
                int r = rgba.get(si) & 0xff;
                int g = rgba.get(si + 1) & 0xff;
                int b = rgba.get(si + 2) & 0xff;
                int u = ((-26 * r - 86 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 102 * g - 10 * b + 128) >> 8) + 128;
                nv12.put(dRow + x * 2, (byte) Math.max(0, Math.min(255, u)));
                nv12.put(dRow + x * 2 + 1, (byte) Math.max(0, Math.min(255, v)));
            }
        }
    }

    private static void rgbaToNv12JavaStrided(ByteBuffer rgba, int offset, ByteBuffer nv12,
                                              int w, int h, int stride, boolean flipY) {
        int ySize = w * h;
        for (int y = 0; y < h; y++) {
            int sy = flipY ? (h - 1 - y) : y;
            int sRow = offset + sy * stride;
            int dRow = y * w;
            for (int x = 0; x < w; x++) {
                int si = sRow + x * 4;
                int r = rgba.get(si) & 0xff;
                int g = rgba.get(si + 1) & 0xff;
                int b = rgba.get(si + 2) & 0xff;
                int yy = ((47 * r + 157 * g + 16 * b + 128) >> 8) + 16;
                nv12.put(dRow + x, (byte) Math.max(0, Math.min(255, yy)));
            }
        }
        for (int y = 0; y < h / 2; y++) {
            int sy = flipY ? (h - 2 - 2 * y) : (2 * y);
            int sRow = offset + sy * stride;
            int dRow = ySize + y * w;
            for (int x = 0; x < w / 2; x++) {
                int si = sRow + x * 8;
                int r = rgba.get(si) & 0xff;
                int g = rgba.get(si + 1) & 0xff;
                int b = rgba.get(si + 2) & 0xff;
                int u = ((-26 * r - 86 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 102 * g - 10 * b + 128) >> 8) + 128;
                nv12.put(dRow + x * 2, (byte) Math.max(0, Math.min(255, u)));
                nv12.put(dRow + x * 2 + 1, (byte) Math.max(0, Math.min(255, v)));
            }
        }
    }

    private MediaCodec createByteBufferEncoder(int color, int w, int h, int fps, int bitrate) throws IOException {
        MediaCodec e = MediaCodec.createEncoderByType("video/avc");
        MediaFormat f = MediaFormat.createVideoFormat("video/avc", w, h);
        f.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
        f.setInteger(MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, color);
        e.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        e.start();
        Log.i(TAG, "bb encoder=" + e.getName() + " color=" + color + " " + w + "x" + h + "@" + fps);
        return e;
    }

    private static void scaleYuv(byte[] src, boolean srcSemi, boolean srcPlanar,
                                 int srcW, int srcH, int srcStride, int srcSliceH,
                                 byte[] dst, boolean dstSemi, int dstW, int dstH,
                                 int[] xMap, int[] yMap, int[] xMap2, int[] yMap2) {
        // Fast path for the actual broadcast size. 1440x1080 -> 1280x720 is
        // 8-of-9 horizontally and 2-of-3 vertically, so no per-pixel division
        // is needed. The 1280x720 case also has a small C implementation.
        if (srcSemi && !srcPlanar && srcW == 1440 && srcH == 1080
                && srcStride == 1440 && srcSliceH == 1080 && dstSemi) {
            if (dstW == 1280 && dstH == 720) {
                scaleNv12_1440x1080_to_1280x720(src, dst);
                return;
            }
            if (dstW == 960 && dstH == 540) {
                scaleNv12_1440x1080_to_960x540(src, dst);
                return;
            }
        }
        int dstYSize = dstW * dstH;
        for (int y = 0; y < dstH; y++) {
            int sRow = yMap[y] * srcStride;
            int dRow = y * dstW;
            for (int x = 0; x < dstW; x++) {
                dst[dRow + x] = src[sRow + xMap[x]];
            }
        }
        int srcYSize = srcStride * srcSliceH;
        int srcCSize = (srcStride / 2) * (srcSliceH / 2);
        int dstU = dstYSize;
        int dstV = dstSemi ? 0 : dstYSize + (dstW / 2) * (dstH / 2);
        for (int y = 0; y < dstH / 2; y++) {
            int sy = yMap2[y];
            int dRowUv = dstU + y * dstW;
            int dRowU = dstU + y * (dstW / 2);
            int dRowV = dstV + y * (dstW / 2);
            for (int x = 0; x < dstW / 2; x++) {
                int sx = xMap2[x];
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

    private static void scaleNv12_1440x1080_to_1280x720(byte[] src, byte[] dst) {
        final int sw = 1440;
        final int sh = 1080;
        final int dw = 1280;
        final int dh = 720;
        for (int y = 0; y < dh; y++) {
            int sy = (y * 3) >> 1;
            int sRow = sy * sw;
            int dRow = y * dw;
            for (int g = 0; g < 160; g++) {
                int s = sRow + g * 9;
                int d = dRow + g * 8;
                dst[d] = src[s];
                dst[d + 1] = src[s + 1];
                dst[d + 2] = src[s + 2];
                dst[d + 3] = src[s + 3];
                dst[d + 4] = src[s + 4];
                dst[d + 5] = src[s + 5];
                dst[d + 6] = src[s + 6];
                dst[d + 7] = src[s + 7];
            }
        }
        int sUv = sw * sh;
        int dUv = dw * dh;
        for (int y = 0; y < 360; y++) {
            int sy = (y * 3) >> 1;
            int sRow = sUv + sy * sw;
            int dRow = dUv + y * dw;
            for (int g = 0; g < 80; g++) {
                System.arraycopy(src, sRow + g * 18, dst, dRow + g * 16, 16);
            }
        }
    }

    private static void scaleNv12_1440x1080_to_960x540(byte[] src, byte[] dst) {
        final int sw = 1440;
        final int sh = 1080;
        final int dw = 960;
        final int dh = 540;
        for (int y = 0; y < dh; y++) {
            int sy = y * 2;
            int sRow = sy * sw;
            int dRow = y * dw;
            for (int g = 0; g < 480; g++) {
                int s = sRow + g * 3;
                int d = dRow + g * 2;
                dst[d] = src[s];
                dst[d + 1] = src[s + 1];
            }
        }
        int sUv = sw * sh;
        int dUv = dw * dh;
        for (int y = 0; y < 270; y++) {
            int sy = y * 2;
            int sRow = sUv + sy * sw;
            int dRow = dUv + y * dw;
            for (int g = 0; g < 240; g++) {
                System.arraycopy(src, sRow + g * 6, dst, dRow + g * 4, 4);
            }
        }
    }

    private RunStats runSynthetic(boolean warmup, int outputFps, int outW, int outH, int bitrate) throws Exception {
        RunStats st = new RunStats();
        st.mode = cfg.mode + (warmup ? " (warmup)" : "");
        st.paced = false;
        st.synthetic = true;
        st.outputFps = outputFps;
        st.outW = outW;
        st.outH = outH;
        long cpuStart = Process.getElapsedCpuTime();
        long totalStart = System.nanoTime();
        MediaCodec encoder = null;
        GlPipeline gl = null;
        try {
            encoder = MediaCodec.createEncoderByType("video/avc");
            MediaFormat ef = MediaFormat.createVideoFormat("video/avc", outW, outH);
            ef.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            ef.setInteger(MediaFormat.KEY_FRAME_RATE, outputFps);
            ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
            ef.setInteger(MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            ef.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            Log.i(TAG, "synthetic encoder=" + encoder.getName() + " format=" + ef);
            encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface input = encoder.createInputSurface();
            if (input == null) throw new IOException("encoder.createInputSurface() == null");
            try {
                encoder.start();
            } catch (MediaCodec.CodecException e) {
                Log.e(TAG, "synthetic encoder start failed: diag=" + e.getDiagnosticInfo()
                        + " recoverable=" + e.isRecoverable() + " transient=" + e.isTransient(), e);
                throw e;
            }

            gl = new GlPipeline(input, outW, outH, outW, outH, outputFps);
            gl.init();
            long durationMs = 5000;
            gl.startSynthetic(durationMs);
            Thread.sleep(durationMs + 500);
            gl.waitForIdle(1000);

            try { encoder.signalEndOfInputStream(); } catch (Throwable ignored) {}
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long firstEnc = 0, lastEnc = 0;
            int encoded = 0;
            long deadline = System.currentTimeMillis() + 5000L;
            while (System.currentTimeMillis() < deadline) {
                int idx = encoder.dequeueOutputBuffer(info, 10000);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (idx < 0) continue;
                boolean codecConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (info.size > 0 && !codecConfig) {
                    long now = System.nanoTime();
                    if (firstEnc == 0) firstEnc = now;
                    lastEnc = now;
                    encoded++;
                }
                boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                encoder.releaseOutputBuffer(idx, false);
                if (eos) break;
            }
            long totalEnd = System.nanoTime();
            st.contentSec = durationMs / 1000.0;
            st.totalElapsedSec = (totalEnd - totalStart) / 1e9;
            // The synthetic generator ran for durationMs in real time; compare
            // encoded frames against that window, not against the encoder drain.
            st.steadySec = st.contentSec;
            st.speed = 1.0;
            st.rendered = gl.getRenderedFrames();
            st.skipped = 0;
            st.encoded = encoded;
            st.decoded = 0;
            st.dropped = Math.max(0, st.rendered - encoded);
            st.callbacks = st.rendered;
            st.inputCapacityFps = st.contentSec > 0 ? st.rendered / st.contentSec : 0;
            st.outputCapacityFps = st.contentSec > 0 ? encoded / st.contentSec : 0;
            st.outputFpsActual = st.contentSec > 0 ? encoded / st.contentSec : 0;
            st.expectedOutFrames = st.contentSec * outputFps;
            st.cpuPercent = (Process.getElapsedCpuTime() - cpuStart) * 100.0
                    / Math.max(1, (totalEnd - totalStart) / 1000000L);
            st.memMB = memoryMb();
            long tmax = tempMaxMilliC.get();
            st.tempMaxC = tmax > 0 ? tmax / 1000.0 : -1;
            return st;
        } finally {
            try { if (gl != null) gl.release(); } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.stop(); } } catch (Throwable ignored) {}
            try { if (encoder != null) { encoder.release(); } } catch (Throwable ignored) {}
        }
    }

    // ------------------------------------------------------------------
    // Reader hybrid: Surface decode -> GL -> ImageReader -> NV12 -> encoder
    // ------------------------------------------------------------------
    private static class ReaderPipeline {
        private static final int EGL_RECORDABLE_ANDROID = 0x3142;

        private final MediaCodec encoder;
        private final int texW, texH, outW, outH, outputFps;
        private final int renderDivisor;
        private final int nv12Size;
        private final ImageReader reader;
        private final Surface renderSurface;
        private final ByteBuffer nv12Buf;

        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface surface = EGL14.EGL_NO_SURFACE;
        private EGLConfig config;
        private HandlerThread glThread;
        private Handler glHandler;
        private SurfaceTexture texture;
        private Surface decoderSurface;
        private Thread consumerThread;
        private int textureId;
        private int program;
        private int aPosition, aTexCoord, uSTMatrix, sTexture;
        private FloatBuffer quad;
        private final float[] stMatrix = new float[16];
        private volatile boolean running;
        private final AtomicLong callbacks = new AtomicLong();
        private final AtomicLong rendered = new AtomicLong();
        private final AtomicLong skipped = new AtomicLong();
        private final AtomicLong readbacks = new AtomicLong();
        private final AtomicLong encoded = new AtomicLong();
        private final AtomicLong encodeDrops = new AtomicLong();
        private final AtomicLong acquireNs = new AtomicLong();
        private final AtomicLong convertNs = new AtomicLong();
        private final AtomicLong encodeNs = new AtomicLong();
        private final AtomicLong closeNs = new AtomicLong();
        private final AtomicLong swapNs = new AtomicLong();
        private final AtomicLong firstEncodedNs = new AtomicLong();
        private final AtomicLong lastEncodedNs = new AtomicLong();
        private final AtomicLong lastQueuedPtsUs = new AtomicLong();
        private final MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
        private final CountDownLatch consumerDone = new CountDownLatch(1);
        private long decodedFrameIndex;
        private final long frameIntervalNs;

        ReaderPipeline(MediaCodec encoder, int texW, int texH, int outW, int outH, int outputFps) {
            this.encoder = encoder;
            this.texW = texW;
            this.texH = texH;
            this.outW = outW;
            this.outH = outH;
            this.outputFps = outputFps;
            this.frameIntervalNs = outputFps > 0 ? 1000000000L / outputFps : 33333333L;
            this.renderDivisor = outputFps > 0 ? Math.max(1, Math.round(60f / outputFps)) : 1;
            this.nv12Size = outW * outH * 3 / 2;
            this.nv12Buf = ByteBuffer.allocateDirect(nv12Size);
            this.reader = ImageReader.newInstance(outW, outH, PixelFormat.RGBA_8888, 3);
            this.renderSurface = reader.getSurface();
        }

        void init() throws Exception {
            glThread = new HandlerThread("ZD1BenchReaderGL");
            glThread.start();
            glHandler = new Handler(glThread.getLooper());
            final CountDownLatch latch = new CountDownLatch(1);
            final Throwable[] err = new Throwable[1];
            glHandler.post(new Runnable() {
                @Override public void run() {
                    try {
                        initGl();
                    } catch (Throwable t) {
                        err[0] = t;
                    } finally {
                        latch.countDown();
                    }
                }
            });
            latch.await();
            if (err[0] != null) throw new RuntimeException("reader GL init failed: " + err[0], err[0]);

            consumerThread = new Thread(new Runnable() {
                @Override public void run() {
                    consumeLoop();
                }
            }, "ZD1BenchReaderConsumer");
            consumerThread.start();
        }

        Surface getDecoderSurface() {
            return decoderSurface;
        }

        long getCallbackCount() { return callbacks.get(); }
        long getRendered() { return rendered.get(); }
        long getSkipped() { return skipped.get(); }
        long getReadbacks() { return readbacks.get(); }
        long getEncoded() { return encoded.get(); }
        long getEncodeDrops() { return encodeDrops.get(); }
        long getAcquireNs() { return acquireNs.get(); }
        long getConvertNs() { return convertNs.get(); }
        long getEncodeNs() { return encodeNs.get(); }
        long getCloseNs() { return closeNs.get(); }
        long getSwapNs() { return swapNs.get(); }
        long getFirstEncodedNs() { return firstEncodedNs.get(); }
        long getLastEncodedNs() { return lastEncodedNs.get(); }

        void setDefaultBufferSize(final int w, final int h) {
            if (glHandler == null) return;
            glHandler.post(new Runnable() {
                @Override public void run() {
                    if (texture != null) texture.setDefaultBufferSize(w, h);
                }
            });
        }

        void waitForIdle(long timeoutMs) {
            long end = System.currentTimeMillis() + timeoutMs;
            long lastRendered = -1;
            long stableSince = System.currentTimeMillis();
            while (System.currentTimeMillis() < end) {
                long r = rendered.get();
                long now = System.currentTimeMillis();
                if (r != lastRendered) {
                    lastRendered = r;
                    stableSince = now;
                } else if (now - stableSince > 200 && readbacks.get() >= r) {
                    return;
                }
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            }
        }

        void finishAndDrain(long timeoutMs) {
            running = false;
            try { reader.close(); } catch (Throwable ignored) {}
            try { consumerDone.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException ignored) {}
        }

        private void consumeLoop() {
            while (running) {
                Image img = null;
                try {
                    img = reader.acquireNextImage();
                } catch (Throwable t) {
                    break;
                }
                if (img == null) continue;
                try {
                    long t0 = System.nanoTime();
                    Image.Plane plane = img.getPlanes()[0];
                    ByteBuffer buf = plane.getBuffer();
                    int stride = plane.getRowStride();
                    int offset = buf.position();
                    if (plane.getPixelStride() != 4) {
                        throw new IOException("unexpected RGBA pixel stride: " + plane.getPixelStride());
                    }
                    long ptsNs = img.getTimestamp();
                    if (ptsNs <= 0) ptsNs = readbacks.get() * frameIntervalNs;
                    acquireNs.addAndGet(System.nanoTime() - t0);

                    long c0 = System.nanoTime();
                    boolean ok = false;
                    if (nativeScaler) {
                        try {
                            ok = nativeRgbaToNv12Strided(buf, offset, nv12Buf,
                                    outW, outH, stride, false);
                        } catch (Throwable t) {
                            Log.w(TAG, "reader native RGBA->NV12 failed; falling back", t);
                        }
                    }
                    if (!ok) {
                        rgbaToNv12JavaStrided(buf, offset, nv12Buf, outW, outH, stride, false);
                    }
                    convertNs.addAndGet(System.nanoTime() - c0);
                    readbacks.incrementAndGet();

                    long e0 = System.nanoTime();
                    int eIn = encoder.dequeueInputBuffer(0);
                    if (eIn < 0) {
                        drainEncoder();
                        eIn = encoder.dequeueInputBuffer(2000);
                    }
                    if (eIn < 0) {
                        encodeDrops.incrementAndGet();
                    } else {
                        ByteBuffer eBuf = encoder.getInputBuffer(eIn);
                        if (eBuf == null) throw new IOException("encoder input buffer null");
                        eBuf.clear();
                        nv12Buf.position(0);
                        nv12Buf.limit(nv12Size);
                        eBuf.put(nv12Buf);
                        encoder.queueInputBuffer(eIn, 0, nv12Size, ptsNs / 1000, 0);
                        lastQueuedPtsUs.set(ptsNs / 1000);
                    }
                    drainEncoder();
                    encodeNs.addAndGet(System.nanoTime() - e0);
                } catch (Throwable t) {
                    Log.e(TAG, "reader consumer frame failed", t);
                } finally {
                    long cl0 = System.nanoTime();
                    try { img.close(); } catch (Throwable ignored) {}
                    closeNs.addAndGet(System.nanoTime() - cl0);
                }
            }
            eosDrain();
            consumerDone.countDown();
        }

        private void drainEncoder() {
            while (true) {
                int idx = encoder.dequeueOutputBuffer(encInfo, 0);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (idx < 0) break;
                boolean codecConfig =
                        (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (encInfo.size > 0 && !codecConfig) {
                    long now = System.nanoTime();
                    firstEncodedNs.compareAndSet(0, now);
                    lastEncodedNs.set(now);
                    encoded.incrementAndGet();
                }
                boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                encoder.releaseOutputBuffer(idx, false);
                if (eos) break;
            }
        }

        private void eosDrain() {
            try {
                int eIn = encoder.dequeueInputBuffer(100000);
                if (eIn >= 0) {
                    encoder.queueInputBuffer(eIn, 0, 0, lastQueuedPtsUs.get(),
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
                long deadline = System.currentTimeMillis() + 8000L;
                while (System.currentTimeMillis() < deadline) {
                    int idx = encoder.dequeueOutputBuffer(encInfo, 10000);
                    if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                    if (idx < 0) continue;
                    boolean codecConfig =
                            (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    if (encInfo.size > 0 && !codecConfig) {
                        long now = System.nanoTime();
                        firstEncodedNs.compareAndSet(0, now);
                        lastEncodedNs.set(now);
                        encoded.incrementAndGet();
                    }
                    boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    encoder.releaseOutputBuffer(idx, false);
                    if (eos) break;
                }
            } catch (Throwable t) {
                Log.w(TAG, "reader EOS drain failed", t);
            }
        }

        private void initGl() {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay failed");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) {
                throw new RuntimeException("eglInitialize failed");
            }
            config = chooseConfig(true);
            if (config == null) config = chooseConfig(false);
            if (config == null) throw new RuntimeException("no EGL config");

            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");

            int[] sAttribs = {EGL14.EGL_NONE};
            surface = EGL14.eglCreateWindowSurface(display, config, renderSurface, sAttribs, 0);
            if (surface == EGL14.EGL_NO_SURFACE) {
                throw new RuntimeException("eglCreateWindowSurface failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw new RuntimeException("eglMakeCurrent failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            textureId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            program = createProgram();
            aPosition = GLES20.glGetAttribLocation(program, "aPosition");
            aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord");
            uSTMatrix = GLES20.glGetUniformLocation(program, "uSTMatrix");
            sTexture = GLES20.glGetUniformLocation(program, "sTexture");
            if (aPosition < 0 || aTexCoord < 0 || uSTMatrix < 0 || sTexture < 0) {
                throw new RuntimeException("shader locations missing");
            }

            float[] verts = {
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
            };
            ByteBuffer bb = ByteBuffer.allocateDirect(verts.length * 4).order(ByteOrder.nativeOrder());
            quad = bb.asFloatBuffer();
            quad.put(verts);
            quad.position(0);

            texture = new SurfaceTexture(textureId);
            texture.setDefaultBufferSize(texW, texH);
            decoderSurface = new Surface(texture);
            running = true;
            texture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override public void onFrameAvailable(SurfaceTexture st) {
                    if (!running) return;
                    callbacks.incrementAndGet();
                    try {
                        st.updateTexImage();
                        st.getTransformMatrix(stMatrix);
                        long frameNo = decodedFrameIndex++;
                        if (outputFps > 0 && (frameNo % renderDivisor) != 0) {
                            skipped.incrementAndGet();
                            return;
                        }
                        long ptsNs = st.getTimestamp();
                        if (ptsNs <= 0) ptsNs = frameNo * frameIntervalNs;
                        drawFrame();
                        EGLExt.eglPresentationTimeANDROID(display, surface, ptsNs);
                        long s0 = System.nanoTime();
                        EGL14.eglSwapBuffers(display, surface);
                        swapNs.addAndGet(System.nanoTime() - s0);
                        rendered.incrementAndGet();
                    } catch (Throwable t) {
                        Log.e(TAG, "reader GL frame failed", t);
                    }
                }
            }, glHandler);
        }

        private EGLConfig chooseConfig(boolean recordable) {
            List<Integer> a = new ArrayList<>();
            a.add(EGL14.EGL_RENDERABLE_TYPE); a.add(EGL14.EGL_OPENGL_ES2_BIT);
            a.add(EGL14.EGL_SURFACE_TYPE); a.add(EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT);
            a.add(EGL14.EGL_RED_SIZE); a.add(8);
            a.add(EGL14.EGL_GREEN_SIZE); a.add(8);
            a.add(EGL14.EGL_BLUE_SIZE); a.add(8);
            a.add(EGL14.EGL_ALPHA_SIZE); a.add(8);
            if (recordable) {
                a.add(EGL_RECORDABLE_ANDROID); a.add(1);
            }
            a.add(EGL14.EGL_NONE);
            int[] attribs = new int[a.size()];
            for (int i = 0; i < a.size(); i++) attribs[i] = a.get(i);
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
                return null;
            }
            return configs[0];
        }

        private void drawFrame() {
            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glUniform1i(sTexture, 0);
            GLES20.glUniformMatrix4fv(uSTMatrix, 1, false, stMatrix, 0);

            GLES20.glEnableVertexAttribArray(aPosition);
            quad.position(0);
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glEnableVertexAttribArray(aTexCoord);
            quad.position(2);
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosition);
            GLES20.glDisableVertexAttribArray(aTexCoord);
        }

        private int createProgram() {
            int vs = loadShader(GLES20.GL_VERTEX_SHADER,
                    "attribute vec4 aPosition;\n" +
                    "attribute vec4 aTexCoord;\n" +
                    "uniform mat4 uSTMatrix;\n" +
                    "varying vec2 vTexCoord;\n" +
                    "void main() {\n" +
                    "  gl_Position = aPosition;\n" +
                    "  vTexCoord = (uSTMatrix * aTexCoord).xy;\n" +
                    "}\n");
            int fs = loadShader(GLES20.GL_FRAGMENT_SHADER,
                    "#extension GL_OES_EGL_image_external : require\n" +
                    "precision mediump float;\n" +
                    "uniform samplerExternalOES sTexture;\n" +
                    "varying vec2 vTexCoord;\n" +
                    "void main() {\n" +
                    "  gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
                    "}\n");
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            GLES20.glLinkProgram(p);
            int[] status = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0);
            if (status[0] != GLES20.GL_TRUE) {
                String log = GLES20.glGetProgramInfoLog(p);
                GLES20.glDeleteProgram(p);
                throw new RuntimeException("program link failed: " + log);
            }
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            return p;
        }

        private int loadShader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] status = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] != GLES20.GL_TRUE) {
                String log = GLES20.glGetShaderInfoLog(s);
                GLES20.glDeleteShader(s);
                throw new RuntimeException("shader compile failed: " + log);
            }
            return s;
        }

        void release() {
            running = false;
            try { reader.close(); } catch (Throwable ignored) {}
            if (glHandler == null) return;
            final CountDownLatch latch = new CountDownLatch(1);
            glHandler.post(new Runnable() {
                @Override public void run() {
                    try {
                        if (texture != null) texture.release();
                        if (decoderSurface != null) decoderSurface.release();
                        if (textureId != 0) {
                            int[] tex = {textureId};
                            GLES20.glDeleteTextures(1, tex, 0);
                            textureId = 0;
                        }
                        if (program != 0) {
                            GLES20.glDeleteProgram(program);
                            program = 0;
                        }
                        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                                EGL14.EGL_NO_CONTEXT);
                        if (surface != EGL14.EGL_NO_SURFACE) {
                            EGL14.eglDestroySurface(display, surface);
                            surface = EGL14.EGL_NO_SURFACE;
                        }
                        if (context != EGL14.EGL_NO_CONTEXT) {
                            EGL14.eglDestroyContext(display, context);
                            context = EGL14.EGL_NO_CONTEXT;
                        }
                        if (display != EGL14.EGL_NO_DISPLAY) {
                            EGL14.eglTerminate(display);
                            display = EGL14.EGL_NO_DISPLAY;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "reader GL release failed", t);
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            if (glThread != null) {
                glThread.quitSafely();
                try { glThread.join(2000); } catch (InterruptedException ignored) {}
                glThread = null;
            }
            glHandler = null;
            try { consumerDone.await(3000, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException ignored) {}
            if (consumerThread != null) {
                try { consumerThread.join(2000); } catch (InterruptedException ignored) {}
                consumerThread = null;
            }
        }
    }

    // ------------------------------------------------------------------
    // Hybrid: Surface decode -> GL scale -> glReadPixels -> NV12 -> encoder
    // ------------------------------------------------------------------
    private static class HybridPipeline {
        private final MediaCodec encoder;
        private final int texW, texH, outW, outH, outputFps;
        private final int renderDivisor;
        private final int nv12Size;
        private final ByteBuffer rgbaBuf;
        private final ByteBuffer nv12Buf;

        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface surface = EGL14.EGL_NO_SURFACE;
        private EGLConfig config;
        private HandlerThread thread;
        private Handler handler;
        private SurfaceTexture texture;
        private Surface decoderSurface;
        private int textureId;
        private int program;
        private int aPosition, aTexCoord, uSTMatrix, sTexture;
        private FloatBuffer quad;
        private final float[] stMatrix = new float[16];
        private volatile boolean running;
        private final AtomicLong callbacks = new AtomicLong();
        private final AtomicLong readbacks = new AtomicLong();
        private final AtomicLong rendered = new AtomicLong();
        private final AtomicLong skipped = new AtomicLong();
        private final AtomicLong encoded = new AtomicLong();
        private final AtomicLong encodeDrops = new AtomicLong();
        private final AtomicLong readbackNs = new AtomicLong();
        private final AtomicLong convertNs = new AtomicLong();
        private final AtomicLong encodeNs = new AtomicLong();
        private final AtomicLong firstEncodedNs = new AtomicLong();
        private final AtomicLong lastEncodedNs = new AtomicLong();
        private final AtomicLong lastQueuedPtsUs = new AtomicLong();
        private final MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
        private long decodedFrameIndex;
        private final long frameIntervalNs;

        HybridPipeline(MediaCodec encoder, int texW, int texH, int outW, int outH, int outputFps) {
            this.encoder = encoder;
            this.texW = texW;
            this.texH = texH;
            this.outW = outW;
            this.outH = outH;
            this.outputFps = outputFps;
            this.frameIntervalNs = outputFps > 0 ? 1000000000L / outputFps : 33333333L;
            this.renderDivisor = outputFps > 0 ? Math.max(1, Math.round(60f / outputFps)) : 1;
            this.nv12Size = outW * outH * 3 / 2;
            this.rgbaBuf = ByteBuffer.allocateDirect(outW * outH * 4);
            this.nv12Buf = ByteBuffer.allocateDirect(nv12Size);
        }

        void init() throws Exception {
            thread = new HandlerThread("ZD1BenchHybridGL");
            thread.start();
            handler = new Handler(thread.getLooper());
            final CountDownLatch latch = new CountDownLatch(1);
            final Throwable[] err = new Throwable[1];
            handler.post(new Runnable() {
                @Override public void run() {
                    try {
                        initGl();
                    } catch (Throwable t) {
                        err[0] = t;
                    } finally {
                        latch.countDown();
                    }
                }
            });
            latch.await();
            if (err[0] != null) throw new RuntimeException("hybrid GL init failed: " + err[0], err[0]);
        }

        Surface getDecoderSurface() {
            return decoderSurface;
        }

        long getCallbackCount() { return callbacks.get(); }
        long getReadbacks() { return readbacks.get(); }
        long getRendered() { return rendered.get(); }
        long getSkipped() { return skipped.get(); }
        long getEncoded() { return encoded.get(); }
        long getEncodeDrops() { return encodeDrops.get(); }
        long getReadbackNs() { return readbackNs.get(); }
        long getConvertNs() { return convertNs.get(); }
        long getEncodeNs() { return encodeNs.get(); }
        long getFirstEncodedNs() { return firstEncodedNs.get(); }
        long getLastEncodedNs() { return lastEncodedNs.get(); }

        void setDefaultBufferSize(final int w, final int h) {
            if (handler == null) return;
            handler.post(new Runnable() {
                @Override public void run() {
                    if (texture != null) texture.setDefaultBufferSize(w, h);
                }
            });
        }

        void waitForIdle(long timeoutMs) {
            long end = System.currentTimeMillis() + timeoutMs;
            long last = -1;
            long stableSince = System.currentTimeMillis();
            while (System.currentTimeMillis() < end) {
                long done = readbacks.get() + skipped.get();
                long now = System.currentTimeMillis();
                if (done != last) {
                    last = done;
                    stableSince = now;
                } else if (now - stableSince > 300) {
                    return;
                }
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            }
        }

        void queueEosAndDrain(final long timeoutMs) {
            if (handler == null) return;
            final CountDownLatch latch = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override public void run() {
                    try {
                        int eIn = encoder.dequeueInputBuffer(100000);
                        if (eIn >= 0) {
                            encoder.queueInputBuffer(eIn, 0, 0, lastQueuedPtsUs.get(),
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        }
                        long deadline = System.currentTimeMillis() + timeoutMs;
                        while (System.currentTimeMillis() < deadline) {
                            int idx = encoder.dequeueOutputBuffer(encInfo, 10000);
                            if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue;
                            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                            if (idx < 0) continue;
                            boolean codecConfig =
                                    (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            if (encInfo.size > 0 && !codecConfig) {
                                long now = System.nanoTime();
                                firstEncodedNs.compareAndSet(0, now);
                                lastEncodedNs.set(now);
                                encoded.incrementAndGet();
                            }
                            boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                            encoder.releaseOutputBuffer(idx, false);
                            if (eos) break;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "hybrid EOS drain failed", t);
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try { latch.await(timeoutMs + 1000, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException ignored) {}
        }

        private void drainEncoder() {
            while (true) {
                int idx = encoder.dequeueOutputBuffer(encInfo, 0);
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue;
                if (idx < 0) break;
                boolean codecConfig =
                        (encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                if (encInfo.size > 0 && !codecConfig) {
                    long now = System.nanoTime();
                    firstEncodedNs.compareAndSet(0, now);
                    lastEncodedNs.set(now);
                    encoded.incrementAndGet();
                }
                boolean eos = (encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                encoder.releaseOutputBuffer(idx, false);
                if (eos) break;
            }
        }

        private void initGl() {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay failed");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) {
                throw new RuntimeException("eglInitialize failed");
            }
            config = chooseConfig();
            if (config == null) throw new RuntimeException("no EGL config");

            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");

            int[] sAttribs = {
                    EGL14.EGL_WIDTH, outW,
                    EGL14.EGL_HEIGHT, outH,
                    EGL14.EGL_NONE
            };
            surface = EGL14.eglCreatePbufferSurface(display, config, sAttribs, 0);
            if (surface == EGL14.EGL_NO_SURFACE) {
                throw new RuntimeException("eglCreatePbufferSurface failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw new RuntimeException("eglMakeCurrent failed: 0x"
                        + Integer.toHexString(EGL14.eglGetError()));
            }

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            textureId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            program = createProgram();
            aPosition = GLES20.glGetAttribLocation(program, "aPosition");
            aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord");
            uSTMatrix = GLES20.glGetUniformLocation(program, "uSTMatrix");
            sTexture = GLES20.glGetUniformLocation(program, "sTexture");
            if (aPosition < 0 || aTexCoord < 0 || uSTMatrix < 0 || sTexture < 0) {
                throw new RuntimeException("shader locations missing");
            }

            float[] verts = {
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
            };
            ByteBuffer bb = ByteBuffer.allocateDirect(verts.length * 4).order(ByteOrder.nativeOrder());
            quad = bb.asFloatBuffer();
            quad.put(verts);
            quad.position(0);

            texture = new SurfaceTexture(textureId);
            texture.setDefaultBufferSize(texW, texH);
            decoderSurface = new Surface(texture);
            running = true;
            texture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override public void onFrameAvailable(SurfaceTexture st) {
                    if (!running) return;
                    callbacks.incrementAndGet();
                    long t0 = System.nanoTime();
                    try {
                        st.updateTexImage();
                        st.getTransformMatrix(stMatrix);
                        long frameNo = decodedFrameIndex++;
                        boolean doRender = outputFps <= 0 || (frameNo % renderDivisor == 0);
                        if (!doRender) {
                            skipped.incrementAndGet();
                            return;
                        }
                        long ptsNs = st.getTimestamp();
                        if (ptsNs <= 0) ptsNs = frameNo * frameIntervalNs;

                        drawFrame();
                        rgbaBuf.clear();
                        long r0 = System.nanoTime();
                        GLES20.glReadPixels(0, 0, outW, outH,
                                GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, rgbaBuf);
                        readbackNs.addAndGet(System.nanoTime() - r0);

                        long c0 = System.nanoTime();
                        boolean ok = false;
                        if (nativeScaler) {
                            try {
                                ok = nativeRgbaToNv12(rgbaBuf, nv12Buf, outW, outH, true);
                            } catch (Throwable t) {
                                Log.w(TAG, "native RGBA->NV12 failed; falling back", t);
                            }
                        }
                        if (!ok) rgbaToNv12Java(rgbaBuf, nv12Buf, outW, outH, true);
                        convertNs.addAndGet(System.nanoTime() - c0);
                        readbacks.incrementAndGet();

                        long e0 = System.nanoTime();
                        int eIn = encoder.dequeueInputBuffer(0);
                        if (eIn < 0) {
                            drainEncoder();
                            eIn = encoder.dequeueInputBuffer(2000);
                        }
                        if (eIn < 0) {
                            encodeDrops.incrementAndGet();
                        } else {
                            ByteBuffer eBuf = encoder.getInputBuffer(eIn);
                            if (eBuf == null) throw new IOException("encoder input buffer null");
                            eBuf.clear();
                            nv12Buf.position(0);
                            nv12Buf.limit(nv12Size);
                            eBuf.put(nv12Buf);
                            encoder.queueInputBuffer(eIn, 0, nv12Size, ptsNs / 1000, 0);
                            lastQueuedPtsUs.set(ptsNs / 1000);
                            rendered.incrementAndGet();
                        }
                        drainEncoder();
                        encodeNs.addAndGet(System.nanoTime() - e0);
                    } catch (Throwable t) {
                        Log.e(TAG, "hybrid frame failed", t);
                    } finally {
                        // encodeNs covers input copy + drain; callbacks are for diagnostics.
                    }
                }
            }, handler);
        }

        private EGLConfig chooseConfig() {
            List<Integer> a = new ArrayList<>();
            a.add(EGL14.EGL_RENDERABLE_TYPE); a.add(EGL14.EGL_OPENGL_ES2_BIT);
            a.add(EGL14.EGL_SURFACE_TYPE); a.add(EGL14.EGL_PBUFFER_BIT);
            a.add(EGL14.EGL_RED_SIZE); a.add(8);
            a.add(EGL14.EGL_GREEN_SIZE); a.add(8);
            a.add(EGL14.EGL_BLUE_SIZE); a.add(8);
            a.add(EGL14.EGL_ALPHA_SIZE); a.add(8);
            a.add(EGL14.EGL_NONE);
            int[] attribs = new int[a.size()];
            for (int i = 0; i < a.size(); i++) attribs[i] = a.get(i);
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
                return null;
            }
            return configs[0];
        }

        private void drawFrame() {
            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glUniform1i(sTexture, 0);
            GLES20.glUniformMatrix4fv(uSTMatrix, 1, false, stMatrix, 0);

            GLES20.glEnableVertexAttribArray(aPosition);
            quad.position(0);
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glEnableVertexAttribArray(aTexCoord);
            quad.position(2);
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosition);
            GLES20.glDisableVertexAttribArray(aTexCoord);
        }

        private int createProgram() {
            int vs = loadShader(GLES20.GL_VERTEX_SHADER,
                    "attribute vec4 aPosition;\n" +
                    "attribute vec4 aTexCoord;\n" +
                    "uniform mat4 uSTMatrix;\n" +
                    "varying vec2 vTexCoord;\n" +
                    "void main() {\n" +
                    "  gl_Position = aPosition;\n" +
                    "  vTexCoord = (uSTMatrix * aTexCoord).xy;\n" +
                    "}\n");
            int fs = loadShader(GLES20.GL_FRAGMENT_SHADER,
                    "#extension GL_OES_EGL_image_external : require\n" +
                    "precision mediump float;\n" +
                    "uniform samplerExternalOES sTexture;\n" +
                    "varying vec2 vTexCoord;\n" +
                    "void main() {\n" +
                    "  gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
                    "}\n");
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            GLES20.glLinkProgram(p);
            int[] status = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0);
            if (status[0] != GLES20.GL_TRUE) {
                String log = GLES20.glGetProgramInfoLog(p);
                GLES20.glDeleteProgram(p);
                throw new RuntimeException("program link failed: " + log);
            }
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            return p;
        }

        private int loadShader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] status = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] != GLES20.GL_TRUE) {
                String log = GLES20.glGetShaderInfoLog(s);
                GLES20.glDeleteShader(s);
                throw new RuntimeException("shader compile failed: " + log);
            }
            return s;
        }

        void release() {
            running = false;
            if (handler == null) return;
            final CountDownLatch latch = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override public void run() {
                    try {
                        if (texture != null) texture.release();
                        if (decoderSurface != null) decoderSurface.release();
                        if (textureId != 0) {
                            int[] tex = {textureId};
                            GLES20.glDeleteTextures(1, tex, 0);
                            textureId = 0;
                        }
                        if (program != 0) {
                            GLES20.glDeleteProgram(program);
                            program = 0;
                        }
                        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                                EGL14.EGL_NO_CONTEXT);
                        if (surface != EGL14.EGL_NO_SURFACE) {
                            EGL14.eglDestroySurface(display, surface);
                            surface = EGL14.EGL_NO_SURFACE;
                        }
                        if (context != EGL14.EGL_NO_CONTEXT) {
                            EGL14.eglDestroyContext(display, context);
                            context = EGL14.EGL_NO_CONTEXT;
                        }
                        if (display != EGL14.EGL_NO_DISPLAY) {
                            EGL14.eglTerminate(display);
                            display = EGL14.EGL_NO_DISPLAY;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "hybrid GL release failed", t);
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            if (thread != null) {
                thread.quitSafely();
                try { thread.join(2000); } catch (InterruptedException ignored) {}
                thread = null;
            }
            handler = null;
        }
    }

    private RunStats aggregate(List<RunStats> list) {
        RunStats a = new RunStats();
        if (list.isEmpty()) return a;
        double content = 0, steady = 0, gl = 0, enc = 0, mux = 0, cpu = 0, mem = 0, temp = -1;
        double update = 0, swap = 0, release = 0, scale = 0, readback = 0, convert = 0, close = 0;
        long decoded = 0, rendered = 0, skipped = 0, encoded = 0, dropped = 0, callbacks = 0;
        long encodeDrops = 0;
        for (RunStats s : list) {
            content += s.contentSec;
            steady += s.steadySec;
            decoded += s.decoded;
            rendered += s.rendered;
            skipped += s.skipped;
            encoded += s.encoded;
            dropped += s.dropped;
            encodeDrops += s.encodeDrops;
            gl += s.glMs;
            enc += s.encodeMs;
            mux += s.muxMs;
            update += s.updateMs;
            swap += s.swapMs;
            release += s.releaseMs;
            scale += s.scaleMs;
            readback += s.readbackMs;
            convert += s.convertMs;
            close += s.closeMs;
            callbacks += s.callbacks;
            cpu = Math.max(cpu, s.cpuPercent);
            mem = Math.max(mem, s.memMB);
            temp = Math.max(temp, s.tempMaxC);
        }
        a.contentSec = content;
        a.steadySec = steady;
        a.speed = steady > 0 ? content / steady : 0;
        a.decoded = decoded;
        a.rendered = rendered;
        a.skipped = skipped;
        a.encoded = encoded;
        a.dropped = dropped;
        a.glMs = gl / list.size();
        a.encodeMs = enc / list.size();
        a.muxMs = mux / list.size();
        a.updateMs = update / list.size();
        a.swapMs = swap / list.size();
        a.releaseMs = release / list.size();
        a.scaleMs = scale / list.size();
        a.readbackMs = readback / list.size();
        a.convertMs = convert / list.size();
        a.closeMs = close / list.size();
        a.encodeDrops = encodeDrops;
        a.callbacks = callbacks;
        a.cpuPercent = cpu;
        a.memMB = mem;
        a.tempMaxC = temp;
        a.paced = list.get(0).paced;
        a.synthetic = list.get(0).synthetic;
        a.byteBuffer = list.get(0).byteBuffer;
        a.hybrid = list.get(0).hybrid;
        a.readerHybrid = list.get(0).readerHybrid;
        a.outputFps = list.get(0).outputFps;
        a.outW = list.get(0).outW;
        a.outH = list.get(0).outH;
        a.inputCapacityFps = steady > 0
                ? ((a.hybrid || a.readerHybrid) ? decoded / steady : (rendered + skipped) / steady)
                : 0;
        a.outputCapacityFps = steady > 0 ? encoded / steady : 0;
        a.outputFpsActual = content > 0 ? encoded / content : 0;
        a.expectedOutFrames = content * a.outputFps;
        if (a.synthetic) {
            // The synthetic generator ran for the content window; ignore the
            // encoder-drain wall time so the report is not inflated.
            a.steadySec = content;
            a.speed = content > 0 ? 1.0 : 0;
            a.inputCapacityFps = content > 0 ? (rendered + skipped) / content : 0;
            a.outputCapacityFps = content > 0 ? encoded / content : 0;
            a.outputFpsActual = content > 0 ? encoded / content : 0;
        }
        a.mode = list.get(0).mode;
        a.mp4Path = list.get(0).mp4Path;
        return a;
    }

    private boolean isPass(RunStats a) {
        if (a.synthetic) {
            return a.outputFps > 0 && a.outputFpsActual >= a.outputFps * 0.95;
        }
        if (a.decoded <= 0) return false;
        if (a.byteBuffer || a.hybrid || a.readerHybrid) {
            if (a.paced) {
                boolean noDrop = a.dropped <= Math.max(2, a.decoded * 0.001);
                boolean fpsOk = a.outputFps <= 0 || a.outputFpsActual >= a.outputFps * 0.95;
                boolean realTime = a.speed >= 1.0;
                boolean wallFps = a.outputFps <= 0 || a.outputCapacityFps >= a.outputFps * 0.95;
                return noDrop && fpsOk && realTime && wallFps;
            }
            return a.outputFps > 0 && a.outputCapacityFps >= a.outputFps * 1.2;
        }
        if (a.paced) {
            boolean noDrop = a.dropped <= Math.max(2, a.decoded * 0.001);
            boolean fpsOk = a.outputFps <= 0 || a.outputFpsActual >= a.outputFps * 0.95;
            boolean realTime = a.speed >= 1.0;
            boolean wallFps = a.outputFps <= 0 || a.outputCapacityFps >= a.outputFps * 0.95;
            return noDrop && fpsOk && realTime && wallFps;
        }
        if (a.outputFps > 0) return a.outputCapacityFps >= a.outputFps * 1.2;
        return a.inputCapacityFps >= 59.94 * 1.2;
    }

    private String buildReport(File sample, RunStats warm, List<RunStats> measured, RunStats a) {
        StringBuilder sb = new StringBuilder();
        sb.append("ZD1 Bench v1.0\n");
        sb.append("date: ").append(new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date())).append('\n');
        sb.append("device: ").append(Build.MODEL).append(" / Android ").append(Build.VERSION.RELEASE)
                .append(" / SDK ").append(Build.VERSION.SDK_INT)
                .append(" / ").append(Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "?").append('\n');
        sb.append("sample: ").append(sample.getAbsolutePath()).append(" (").append(sample.length()).append(" bytes)\n");
        sb.append("mode: ").append(cfg.mode)
                .append(a.synthetic ? " (encoder-only, synthetic frames)"
                        : a.readerHybrid ? (a.paced ? " (reader hybrid Surface->GL->ImageReader->ByteBuffer, real-time paced)"
                                : " (reader hybrid Surface->GL->ImageReader->ByteBuffer, capacity)")
                        : a.hybrid ? (a.paced ? " (hybrid Surface->GL readback->ByteBuffer, real-time paced)"
                                : " (hybrid Surface->GL readback->ByteBuffer, capacity)")
                        : a.byteBuffer ? (a.paced ? " (ByteBuffer, real-time paced)" : " (ByteBuffer, capacity)")
                        : a.paced ? " (real-time paced)" : " (capacity, unthrottled)").append('\n');
        if (a.outputFps > 0) {
            sb.append("output: ").append(a.outW).append('x').append(a.outH).append(" @ ").append(a.outputFps).append("fps\n");
        }
        sb.append("runs: ").append(measured.size()).append(" (+1 warmup)\n");
        sb.append("warmup: ").append(String.format(Locale.US, "speed=%.3fx content=%.2fs steady=%.2fs decoded=%d",
                warm.speed, warm.contentSec, warm.steadySec, warm.decoded)).append('\n');
        sb.append('\n');
        sb.append("== aggregate ==\n");
        sb.append(String.format(Locale.US, "content: %.2f s\n", a.contentSec));
        sb.append(String.format(Locale.US, "steady elapsed: %.2f s\n", a.steadySec));
        sb.append(String.format(Locale.US, "speed: %.3f x\n", a.speed));
        sb.append("decoded: ").append(a.decoded).append('\n');
        sb.append("rendered: ").append(a.rendered).append('\n');
        sb.append("skipped(intentional): ").append(a.skipped).append('\n');
        sb.append("encoded: ").append(a.encoded).append('\n');
        sb.append("dropped: ").append(a.dropped).append('\n');
        sb.append(String.format(Locale.US, "input capacity: %.2f fps (target %.2f)\n",
                a.inputCapacityFps, a.synthetic ? (double) a.outputFps : 59.94));
        if (a.outputFps > 0) {
            sb.append(String.format(Locale.US, "output capacity (wall): %.2f fps (target %.2f)\n",
                    a.outputCapacityFps, (double) a.outputFps));
            sb.append(String.format(Locale.US, "output fps (content timeline): %.2f fps (expected %.0f frames)\n",
                    a.outputFpsActual, a.expectedOutFrames));
        }
        if (a.readerHybrid) {
            sb.append(String.format(Locale.US, "image acquire avg: %.3f ms/frame\n", a.readbackMs));
            sb.append(String.format(Locale.US, "rgba->nv12 avg: %.3f ms/frame\n", a.convertMs));
            sb.append(String.format(Locale.US, "image close avg: %.3f ms/frame\n", a.closeMs));
            sb.append(String.format(Locale.US, "eglSwapBuffers avg: %.3f ms/frame\n", a.swapMs));
            sb.append("encode input drops: ").append(a.encodeDrops).append('\n');
        } else if (a.hybrid) {
            sb.append(String.format(Locale.US, "glReadPixels avg: %.3f ms/frame\n", a.readbackMs));
            sb.append(String.format(Locale.US, "rgba->nv12 avg: %.3f ms/frame\n", a.convertMs));
            sb.append("encode input drops: ").append(a.encodeDrops).append('\n');
        } else if (a.byteBuffer) {
            sb.append(String.format(Locale.US, "yuv scale avg: %.3f ms/frame\n", a.scaleMs));
        } else {
            sb.append("callbacks: ").append(a.callbacks).append(" / decoded ").append(a.decoded).append('\n');
            sb.append(String.format(Locale.US, "gl avg: %.3f ms/frame\n", a.glMs));
            sb.append(String.format(Locale.US, "  updateTexImage avg: %.3f ms\n", a.updateMs));
            sb.append(String.format(Locale.US, "  eglSwapBuffers avg: %.3f ms\n", a.swapMs));
            sb.append(String.format(Locale.US, "  decoder.releaseOutputBuffer avg: %.3f ms\n", a.releaseMs));
        }
        sb.append(String.format(Locale.US, "encode avg: %.3f ms/frame\n", a.encodeMs));
        sb.append(String.format(Locale.US, "mux avg: %.3f ms/frame\n", a.muxMs));
        sb.append(String.format(Locale.US, "temp max: %.1f C\n", a.tempMaxC));
        sb.append(String.format(Locale.US, "cpu max: %.1f %%\n", a.cpuPercent));
        sb.append(String.format(Locale.US, "mem max: %.1f MB\n", a.memMB));
        if (a.mp4Path != null) sb.append("mp4: ").append(a.mp4Path).append('\n');
        sb.append("result: ").append(isPass(a)
                ? (a.synthetic ? "PASS (encoder-only >=95% target)"
                        : a.readerHybrid ? "PASS (reader hybrid path)"
                        : a.hybrid ? "PASS (hybrid path)"
                        : a.byteBuffer ? "PASS (ByteBuffer path)"
                        : a.paced ? "PASS (real-time, no drops, fps OK)" : "PASS (capacity >=1.2x)")
                : "FAIL").append('\n');
        if (a.synthetic) {
            sb.append("note: encoder-only synthetic frames; no decoder or input stream.\n");
        } else if (a.readerHybrid) {
            sb.append("note: reader hybrid: Surface decode -> GL 720p -> ImageReader -> NV12 -> encoder ByteBuffer.\n");
        } else if (a.hybrid) {
            sb.append("note: hybrid path: Surface decode -> GL 720p -> glReadPixels -> NV12 -> encoder ByteBuffer.\n");
        } else if (a.byteBuffer) {
            sb.append("note: ByteBuffer path: decoder YUV -> CPU scale -> encoder ByteBuffer, no Surface.\n");
        } else if (!a.paced) {
            sb.append("note: capacity mode runs the file unthrottled; dropped frames at the input are expected.\n");
        } else {
            sb.append("note: real-time mode paces input by PTS; dropped frames must be zero.\n");
        }
        sb.append('\n');
        sb.append("== per run ==\n");
        for (int i = 0; i < measured.size(); i++) {
            RunStats s = measured.get(i);
            sb.append(String.format(Locale.US,
                    "%2d: speed=%.3fx content=%.2fs steady=%.2fs decoded=%d rendered=%d skipped=%d encoded=%d dropped=%d gl=%.2fms enc=%.2fms temp=%.1fC\n",
                    i + 1, s.speed, s.contentSec, s.steadySec, s.decoded, s.rendered,
                    s.skipped, s.encoded, s.dropped, s.glMs, s.encodeMs, s.tempMaxC));
            if (s.error != null) sb.append("    error: ").append(s.error).append('\n');
        }
        sb.append("DONE\n");
        return sb.toString();
    }

    private void writeReport(String text) throws IOException {
        File f = new File(cfg.reportPath);
        File parent = f.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create " + parent);
        }
        FileOutputStream fos = new FileOutputStream(f, false);
        OutputStreamWriter w = new OutputStreamWriter(fos, "UTF-8");
        try {
            w.write(text);
        } finally {
            w.close();
        }
    }

    private void startThermal() {
        sampling = true;
        tempMaxMilliC.set(-1);
        thermalThread = new Thread(new Runnable() {
            @Override public void run() {
                while (sampling) {
                    int t = readMaxTempMilliC();
                    if (t > 0) {
                        long cur = tempMaxMilliC.get();
                        if (t > cur) tempMaxMilliC.set(t);
                    }
                    try { Thread.sleep(500); } catch (InterruptedException e) { break; }
                }
            }
        }, "ZD1BenchThermal");
        thermalThread.start();
    }

    private void stopThermal() {
        sampling = false;
        if (thermalThread != null) {
            thermalThread.interrupt();
            try { thermalThread.join(1000); } catch (InterruptedException ignored) {}
            thermalThread = null;
        }
    }

    private static int readMaxTempMilliC() {
        try {
            File dir = new File("/sys/class/thermal");
            File[] zones = dir.listFiles();
            if (zones == null) return -1;
            int max = -1;
            for (File z : zones) {
                if (z == null) continue;
                String name = z.getName();
                if (!name.startsWith("thermal_zone")) continue;
                File temp = new File(z, "temp");
                if (!temp.isFile() || !temp.canRead()) continue;
                try {
                    String s = readText(temp).trim();
                    int v = Integer.parseInt(s);
                    if (v < 1000) v *= 1000; // some kernels report degrees C
                    if (v > max) max = v;
                } catch (Throwable ignored) {
                }
            }
            return max;
        } catch (Throwable t) {
            return -1;
        }
    }

    private static String readText(File f) throws IOException {
        java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
        try {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = r.readLine()) != null) sb.append(line).append('\n');
            return sb.toString();
        } finally {
            r.close();
        }
    }

    private static double memoryMb() {
        long nativeHeap = Debug.getNativeHeapAllocatedSize();
        Runtime rt = Runtime.getRuntime();
        long javaHeap = rt.totalMemory() - rt.freeMemory();
        return (nativeHeap + javaHeap) / (1024.0 * 1024.0);
    }

    private static void paceUntil(long targetNs) {
        while (true) {
            long waitNs = targetNs - System.nanoTime();
            if (waitNs <= 0) return;
            if (waitNs > 3000000L) {
                try {
                    Thread.sleep((waitNs - 2000000L) / 1000000L);
                } catch (InterruptedException ignored) {
                    return;
                }
            } else {
                Thread.yield();
            }
        }
    }

    static int getInt(MediaFormat f, String key, int def) {
        try {
            if (f != null && f.containsKey(key)) return f.getInteger(key);
        } catch (Throwable ignored) {
        }
        return def;
    }

    static long getLong(MediaFormat f, String key, long def) {
        try {
            if (f != null && f.containsKey(key)) return f.getLong(key);
        } catch (Throwable ignored) {
        }
        return def;
    }

    // ------------------------------------------------------------------
    // GL: SurfaceTexture -> EGL surface (encoder input or 1x1 pbuffer)
    // ------------------------------------------------------------------
    private static class GlPipeline {
        private static final int EGL_RECORDABLE_ANDROID = 0x3142;

        private final Surface encoderInput;
        private final int texW, texH, outW, outH, outputFps;
        private final int renderDivisor;

        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface surface = EGL14.EGL_NO_SURFACE;
        private EGLConfig config;
        private HandlerThread thread;
        private Handler handler;
        private SurfaceTexture texture;
        private Surface decoderSurface;
        private int textureId;
        private int program;
        private int aPosition, aTexCoord, uSTMatrix, sTexture;
        private FloatBuffer quad;
        private final float[] stMatrix = new float[16];
        private volatile boolean running;
        private final AtomicLong rendered = new AtomicLong();
        private final AtomicLong skipped = new AtomicLong();
        private final AtomicLong glTimeNs = new AtomicLong();
        private final AtomicLong callbacks = new AtomicLong();
        private final AtomicLong updateNs = new AtomicLong();
        private final AtomicLong swapNs = new AtomicLong();
        private long decodedFrameIndex;
        private long renderedFrameIndex;
        private long frameIntervalNs;

        GlPipeline(Surface encoderInput, int texW, int texH, int outW, int outH, int outputFps) {
            this.encoderInput = encoderInput;
            this.texW = texW;
            this.texH = texH;
            this.outW = outW;
            this.outH = outH;
            this.outputFps = outputFps;
            this.frameIntervalNs = outputFps > 0 ? 1000000000L / outputFps : 33333333L;
            this.renderDivisor = outputFps > 0 ? Math.max(1, Math.round(60f / outputFps)) : 1;
        }

        void init() throws Exception {
            thread = new HandlerThread("ZD1BenchGL");
            thread.start();
            handler = new Handler(thread.getLooper());
            final CountDownLatch latch = new CountDownLatch(1);
            final Throwable[] err = new Throwable[1];
            handler.post(new Runnable() {
                @Override public void run() {
                    try {
                        initGl();
                    } catch (Throwable t) {
                        err[0] = t;
                    } finally {
                        latch.countDown();
                    }
                }
            });
            latch.await();
            if (err[0] != null) throw new RuntimeException("GL init failed: " + err[0], err[0]);
        }

        Surface getDecoderSurface() {
            return decoderSurface;
        }

        long getRenderedFrames() { return rendered.get(); }
        long getSkippedFrames() { return skipped.get(); }
        long getGlTimeNs() { return glTimeNs.get(); }
        long getCallbackCount() { return callbacks.get(); }
        long getUpdateNs() { return updateNs.get(); }
        long getSwapNs() { return swapNs.get(); }

        void setDefaultBufferSize(final int w, final int h) {
            if (handler == null) return;
            handler.post(new Runnable() {
                @Override public void run() {
                    if (texture != null) texture.setDefaultBufferSize(w, h);
                }
            });
        }

        void waitForFrames(final long expected, long timeoutMs) {
            long end = System.currentTimeMillis() + timeoutMs;
            while (System.currentTimeMillis() < end) {
                long done = rendered.get() + skipped.get();
                if (done >= expected) return;
                try { Thread.sleep(10); } catch (InterruptedException e) { return; }
            }
        }

        void waitForIdle(long timeoutMs) {
            long end = System.currentTimeMillis() + timeoutMs;
            long last = -1;
            long stableSince = System.currentTimeMillis();
            while (System.currentTimeMillis() < end) {
                long done = rendered.get() + skipped.get();
                long now = System.currentTimeMillis();
                if (done != last) {
                    last = done;
                    stableSince = now;
                } else if (now - stableSince > 300) {
                    return;
                }
                try { Thread.sleep(20); } catch (InterruptedException e) { return; }
            }
        }

        void startSynthetic(final long durationMs) {
            if (handler == null) return;
            final long startNs = System.nanoTime();
            final long endNs = startNs + durationMs * 1000000L;
            running = true;
            handler.post(new Runnable() {
                long frames = 0;
                long nextNs = startNs;
                @Override public void run() {
                    if (!running || System.nanoTime() >= endNs) return;
                    long t0 = System.nanoTime();
                    GLES20.glViewport(0, 0, outW, outH);
                    GLES20.glClearColor((frames % 2 == 0) ? 0.10f : 0.20f, 0.10f, 0.10f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    EGLExt.eglPresentationTimeANDROID(display, surface, frames * frameIntervalNs);
                    EGL14.eglSwapBuffers(display, surface);
                    rendered.incrementAndGet();
                    glTimeNs.addAndGet(System.nanoTime() - t0);
                    frames++;
                    nextNs += frameIntervalNs;
                    long delayMs = Math.max(0, (nextNs - System.nanoTime()) / 1000000L);
                    handler.postDelayed(this, delayMs);
                }
            });
        }

        private void initGl() {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) throw new RuntimeException("eglGetDisplay failed");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) {
                throw new RuntimeException("eglInitialize failed");
            }
            config = chooseConfig(true);
            if (config == null) config = chooseConfig(false);
            if (config == null) throw new RuntimeException("no EGL config");

            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (context == EGL14.EGL_NO_CONTEXT) throw new RuntimeException("eglCreateContext failed");

            if (encoderInput != null) {
                int[] sAttribs = {EGL14.EGL_NONE};
                surface = EGL14.eglCreateWindowSurface(display, config, encoderInput, sAttribs, 0);
            } else {
                int[] sAttribs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
                surface = EGL14.eglCreatePbufferSurface(display, config, sAttribs, 0);
            }
            if (surface == EGL14.EGL_NO_SURFACE) {
                throw new RuntimeException("eglCreateSurface failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw new RuntimeException("eglMakeCurrent failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
            }

            int[] tex = new int[1];
            GLES20.glGenTextures(1, tex, 0);
            textureId = tex[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameterf(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

            program = createProgram();
            aPosition = GLES20.glGetAttribLocation(program, "aPosition");
            aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord");
            uSTMatrix = GLES20.glGetUniformLocation(program, "uSTMatrix");
            sTexture = GLES20.glGetUniformLocation(program, "sTexture");
            if (aPosition < 0 || aTexCoord < 0 || uSTMatrix < 0 || sTexture < 0) {
                throw new RuntimeException("shader locations missing");
            }

            float[] verts = {
                    -1f, -1f, 0f, 0f,
                     1f, -1f, 1f, 0f,
                    -1f,  1f, 0f, 1f,
                     1f,  1f, 1f, 1f
            };
            ByteBuffer bb = ByteBuffer.allocateDirect(verts.length * 4).order(ByteOrder.nativeOrder());
            quad = bb.asFloatBuffer();
            quad.put(verts);
            quad.position(0);

            texture = new SurfaceTexture(textureId);
            texture.setDefaultBufferSize(texW, texH);
            decoderSurface = new Surface(texture);
            running = true;
            texture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
                @Override public void onFrameAvailable(SurfaceTexture st) {
                    if (!running) return;
                    callbacks.incrementAndGet();
                    long t0 = System.nanoTime();
                    try {
                        long u0 = System.nanoTime();
                        st.updateTexImage();
                        updateNs.addAndGet(System.nanoTime() - u0);
                        st.getTransformMatrix(stMatrix);

                        // Benchmark PTS is synthetic: a clean output timeline lets us
                        // measure whether the encoder can actually sustain 30/60fps.
                        // (The real recorder must use the media PTS for A/V sync.)
                        boolean doRender;
                        if (outputFps <= 0) {
                            doRender = false; // decode-only: consume
                        } else {
                            doRender = (decodedFrameIndex % renderDivisor == 0);
                        }
                        decodedFrameIndex++;
                        long pts = renderedFrameIndex * frameIntervalNs;

                        if (doRender) {
                            drawFrame();
                            EGLExt.eglPresentationTimeANDROID(display, surface, pts);
                            long s0 = System.nanoTime();
                            EGL14.eglSwapBuffers(display, surface);
                            swapNs.addAndGet(System.nanoTime() - s0);
                            renderedFrameIndex++;
                            rendered.incrementAndGet();
                        } else {
                            if (encoderInput == null) {
                                // Decode-only: consume the frame on a pbuffer.
                                GLES20.glViewport(0, 0, 1, 1);
                                GLES20.glClearColor(0f, 0f, 0f, 1f);
                                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                                EGL14.eglSwapBuffers(display, surface);
                                rendered.incrementAndGet();
                            } else {
                                skipped.incrementAndGet();
                            }
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "frame render failed", t);
                    } finally {
                        glTimeNs.addAndGet(System.nanoTime() - t0);
                    }
                }
            }, handler);
        }

        private EGLConfig chooseConfig(boolean recordable) {
            List<Integer> a = new ArrayList<>();
            a.add(EGL14.EGL_RENDERABLE_TYPE); a.add(EGL14.EGL_OPENGL_ES2_BIT);
            a.add(EGL14.EGL_SURFACE_TYPE); a.add(EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT);
            a.add(EGL14.EGL_RED_SIZE); a.add(8);
            a.add(EGL14.EGL_GREEN_SIZE); a.add(8);
            a.add(EGL14.EGL_BLUE_SIZE); a.add(8);
            a.add(EGL14.EGL_ALPHA_SIZE); a.add(8);
            if (recordable) {
                a.add(EGL_RECORDABLE_ANDROID); a.add(1);
            }
            a.add(EGL14.EGL_NONE);
            int[] attribs = new int[a.size()];
            for (int i = 0; i < a.size(); i++) attribs[i] = a.get(i);
            EGLConfig[] configs = new EGLConfig[1];
            int[] num = new int[1];
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
                return null;
            }
            return configs[0];
        }

        private void drawFrame() {
            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glUseProgram(program);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId);
            GLES20.glUniform1i(sTexture, 0);
            GLES20.glUniformMatrix4fv(uSTMatrix, 1, false, stMatrix, 0);

            GLES20.glEnableVertexAttribArray(aPosition);
            quad.position(0);
            GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glEnableVertexAttribArray(aTexCoord);
            quad.position(2);
            GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosition);
            GLES20.glDisableVertexAttribArray(aTexCoord);
        }

        private int createProgram() {
            int vs = loadShader(GLES20.GL_VERTEX_SHADER,
                    "attribute vec4 aPosition;\n" +
                    "attribute vec4 aTexCoord;\n" +
                    "uniform mat4 uSTMatrix;\n" +
                    "varying vec2 vTexCoord;\n" +
                    "void main() {\n" +
                    "  gl_Position = aPosition;\n" +
                    "  vTexCoord = (uSTMatrix * aTexCoord).xy;\n" +
                    "}\n");
            int fs = loadShader(GLES20.GL_FRAGMENT_SHADER,
                    "#extension GL_OES_EGL_image_external : require\n" +
                    "precision mediump float;\n" +
                    "uniform samplerExternalOES sTexture;\n" +
                    "varying vec2 vTexCoord;\n" +
                    "void main() {\n" +
                    "  gl_FragColor = texture2D(sTexture, vTexCoord);\n" +
                    "}\n");
            int p = GLES20.glCreateProgram();
            GLES20.glAttachShader(p, vs);
            GLES20.glAttachShader(p, fs);
            GLES20.glLinkProgram(p);
            int[] status = new int[1];
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, status, 0);
            if (status[0] != GLES20.GL_TRUE) {
                String log = GLES20.glGetProgramInfoLog(p);
                GLES20.glDeleteProgram(p);
                throw new RuntimeException("program link failed: " + log);
            }
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            return p;
        }

        private int loadShader(int type, String src) {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] status = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, status, 0);
            if (status[0] != GLES20.GL_TRUE) {
                String log = GLES20.glGetShaderInfoLog(s);
                GLES20.glDeleteShader(s);
                throw new RuntimeException("shader compile failed: " + log);
            }
            return s;
        }

        void release() {
            running = false;
            if (handler == null) return;
            final CountDownLatch latch = new CountDownLatch(1);
            handler.post(new Runnable() {
                @Override public void run() {
                    try {
                        if (texture != null) texture.release();
                        if (decoderSurface != null) decoderSurface.release();
                        if (textureId != 0) {
                            int[] tex = {textureId};
                            GLES20.glDeleteTextures(1, tex, 0);
                            textureId = 0;
                        }
                        if (program != 0) {
                            GLES20.glDeleteProgram(program);
                            program = 0;
                        }
                        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE,
                                EGL14.EGL_NO_CONTEXT);
                        if (surface != EGL14.EGL_NO_SURFACE) {
                            EGL14.eglDestroySurface(display, surface);
                            surface = EGL14.EGL_NO_SURFACE;
                        }
                        if (context != EGL14.EGL_NO_CONTEXT) {
                            EGL14.eglDestroyContext(display, context);
                            context = EGL14.EGL_NO_CONTEXT;
                        }
                        if (display != EGL14.EGL_NO_DISPLAY) {
                            EGL14.eglTerminate(display);
                            display = EGL14.EGL_NO_DISPLAY;
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "GL release failed", t);
                    } finally {
                        latch.countDown();
                    }
                }
            });
            try { latch.await(3, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            if (thread != null) {
                thread.quitSafely();
                try { thread.join(2000); } catch (InterruptedException ignored) {}
                thread = null;
            }
            handler = null;
        }
    }
}
