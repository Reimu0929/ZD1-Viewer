package com.hakurei.zd1diag;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Typeface;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.os.StatFs;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {
    private static final String TAG = "ZD1DIAG";
    private static final String ACTION_USB_PERMISSION = "com.hakurei.zd1diag.USB_PERMISSION";
    private static final int TARGET_VID = 0x054c;
    private static final int TARGET_PID = 0x04b2;

    private UsbManager usbManager;
    private TextView output;
    private Button refreshButton;
    private Button permissionButton;
    private Button coaxdButton;
    private Button queryButton;
    private Button b25Button;
    private Button decodeButton;
    private Button encodeButton;
    private Button saveButton;
    private SurfaceView preview;
    private StringBuilder report = new StringBuilder();
    private UsbDevice targetDevice;
    private Process coaxdProcess;
    private String coaxdDir;
    private String usbSockPath;
    private static final int COAXD_PORT = 40772;
    private volatile boolean coaxdTestRunning = false;
    private volatile boolean usbAttachedToCoaxd = false;
    private volatile boolean b25TestRunning = false;
    private Process pcscProcess;

    private final BroadcastReceiver permissionReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_USB_PERMISSION.equals(intent.getAction())) {
                boolean granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false);
                Log.i(TAG, "USB permission result granted=" + granted);
                runDiagnostics();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        usbManager = (UsbManager) getSystemService(Context.USB_SERVICE);
        buildUi();
        registerPermissionReceiver();
        runDiagnostics();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (output != null) {
            runDiagnostics();
        }
    }

    @Override
    protected void onDestroy() {
        try {
            unregisterReceiver(permissionReceiver);
        } catch (IllegalArgumentException ignored) {
        }
        if (pcscProcess != null) {
            try {
                pcscProcess.destroy();
            } catch (Exception ignored) {
            }
            pcscProcess = null;
        }
        if (coaxdProcess != null) {
            try {
                coaxdProcess.destroy();
            } catch (Exception ignored) {
            }
            coaxdProcess = null;
        }
        super.onDestroy();
    }

    private void buildUi() {
        ScrollView scroll = new ScrollView(this);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(20);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(this);
        title.setText("ZD1 Diagnostic");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView desc = new TextView(this);
        desc.setText("CECH-ZD1J USB / codec / storage check. Report is also written to external files dir.");
        desc.setTextSize(12);
        desc.setPadding(0, dp(4), 0, dp(12));
        root.addView(desc);

        preview = new SurfaceView(this);
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(180));
        preview.setLayoutParams(previewParams);
        preview.getHolder().setFixedSize(1280, 720);
        root.addView(preview);

        refreshButton = makeButton("Refresh");
        permissionButton = makeButton("Request USB permission");
        coaxdButton = makeButton("Start coaxd + pass USB");
        queryButton = makeButton("Query coaxd");
        b25Button = makeButton("B25 decrypt capture");
        decodeButton = makeButton("Decode sample_clear.ts");
        encodeButton = makeButton("Run H.264 720p encode test");
        saveButton = makeButton("Save report");

        root.addView(refreshButton);
        root.addView(permissionButton);
        root.addView(coaxdButton);
        root.addView(queryButton);
        root.addView(b25Button);
        root.addView(decodeButton);
        root.addView(encodeButton);
        root.addView(saveButton);

        output = new TextView(this);
        output.setTextSize(11);
        output.setTypeface(Typeface.MONOSPACE);
        output.setTextIsSelectable(true);
        output.setPadding(0, dp(12), 0, 0);
        root.addView(output);

        scroll.addView(root);
        setContentView(scroll);

        refreshButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runDiagnostics();
            }
        });
        permissionButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                requestUsbPermission();
            }
        });
        coaxdButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runCoaxdTest();
            }
        });
        queryButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runCoaxdQueryOnly();
            }
        });
        b25Button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runB25Test();
            }
        });
        decodeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runDecodeTest();
            }
        });
        encodeButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                runEncodeTest();
            }
        });
        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                saveReport();
            }
        });
    }

    private Button makeButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        b.setLayoutParams(lp);
        return b;
    }

    private int dp(int value) {
        return (int) (getResources().getDisplayMetrics().density * value);
    }

    private void registerPermissionReceiver() {
        IntentFilter filter = new IntentFilter(ACTION_USB_PERMISSION);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(permissionReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(permissionReceiver, filter);
        }
    }

    private void runDiagnostics() {
        report = new StringBuilder();
        section("DEVICE");
        appendLine("model=" + Build.MODEL);
        appendLine("manufacturer=" + Build.MANUFACTURER);
        appendLine("device=" + Build.DEVICE);
        appendLine("android=" + Build.VERSION.RELEASE + " sdk=" + Build.VERSION.SDK_INT);
        appendLine("abi=" + Arrays.toString(Build.SUPPORTED_ABIS));
        appendLine("cores=" + Runtime.getRuntime().availableProcessors());
        appendLine("uptime=" + (SystemClock.elapsedRealtime() / 1000L) + "s");
        try {
            ActivityManager am = (ActivityManager) getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                appendLine("ram_total=" + human(mi.totalMem) + " ram_avail=" + human(mi.availMem));
            }
        } catch (Exception e) {
            appendLine("ram=unknown (" + e + ")");
        }

        checkRoot();
        checkUsb();
        checkCodecs();
        checkStorage();
        checkNetwork();

        appendLine("");
        appendLine("=== END ===");
        refreshOutput();
        Log.i(TAG, "diagnostics complete: target=" + (targetDevice == null ? "not-found" : targetDevice.getDeviceName()));
    }

    private void section(String name) {
        appendLine("");
        appendLine("=== " + name + " ===");
    }

    private void appendLine(String line) {
        report.append(line).append('\n');
    }

    private void refreshOutput() {
        if (output != null) {
            output.setText(report.toString());
        }
    }

    private void checkRoot() {
        section("ROOT");
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su"};
        for (String path : paths) {
            appendLine(path + " exists=" + new File(path).exists());
        }
        try {
            Process process = Runtime.getRuntime().exec(new String[]{"su", "-c", "id"});
            boolean finished = process.waitFor(2, TimeUnit.SECONDS);
            if (!finished) {
                process.destroy();
                appendLine("su -c id: timeout");
                return;
            }
            String out = readAll(process.getInputStream()).trim();
            String err = readAll(process.getErrorStream()).trim();
            appendLine("su exit=" + process.exitValue());
            appendLine("su stdout=" + out);
            if (err.length() > 0) {
                appendLine("su stderr=" + err);
            }
        } catch (Exception e) {
            appendLine("su exec failed: " + e);
        }
    }

    private void checkUsb() {
        section("USB");
        if (usbManager == null) {
            appendLine("UsbManager=null");
            permissionButton.setEnabled(false);
            return;
        }

        targetDevice = null;
        List<UsbDevice> devices = new ArrayList<UsbDevice>(usbManager.getDeviceList().values());
        appendLine("device_count=" + devices.size());
        for (UsbDevice device : devices) {
            if (device.getVendorId() == TARGET_VID && device.getProductId() == TARGET_PID) {
                targetDevice = device;
            }
            describeUsbDevice(device);
        }

        if (targetDevice == null) {
            appendLine("TARGET 054c:04b2 NOT FOUND");
            appendLine("Connect CECH-ZD1J to TT01 USB and refresh.");
            permissionButton.setEnabled(false);
            return;
        }

        permissionButton.setEnabled(true);
        boolean granted = usbManager.hasPermission(targetDevice);
        appendLine("TARGET FOUND " + targetDevice.getDeviceName() + " permission=" + granted);
        Log.i(TAG, "target found permission=" + granted);
        if (granted) {
            if (coaxdProcess == null) {
                openAndClaim(targetDevice);
            } else {
                appendLine("claim test skipped: coaxd is running");
            }
        } else {
            appendLine("Tap 'Request USB permission'.");
        }
    }

    private void describeUsbDevice(UsbDevice device) {
        appendLine(String.format(Locale.US,
                "usb %s vid=%04x pid=%04x class=%d/%d/%d ifaces=%d permission=%s",
                device.getDeviceName(),
                device.getVendorId(),
                device.getProductId(),
                device.getDeviceClass(),
                device.getDeviceSubclass(),
                device.getDeviceProtocol(),
                device.getInterfaceCount(),
                usbManager != null && usbManager.hasPermission(device)));

        try {
            String manufacturer = device.getManufacturerName();
            if (manufacturer != null) {
                appendLine("  manufacturer=" + manufacturer);
            }
        } catch (Exception e) {
            appendLine("  manufacturer=unknown");
        }
        try {
            String product = device.getProductName();
            if (product != null) {
                appendLine("  product=" + product);
            }
        } catch (Exception e) {
            appendLine("  product=unknown");
        }
        try {
            String serial = device.getSerialNumber();
            if (serial != null) {
                appendLine("  serial=" + serial);
            }
        } catch (Exception e) {
            appendLine("  serial=unknown");
        }

        for (int i = 0; i < device.getInterfaceCount(); i++) {
            UsbInterface iface = device.getInterface(i);
            appendLine(String.format(Locale.US,
                    "  iface[%d] id=%d alt=%d class=%d/%d/%d endpoints=%d",
                    i,
                    iface.getId(),
                    iface.getAlternateSetting(),
                    iface.getInterfaceClass(),
                    iface.getInterfaceSubclass(),
                    iface.getInterfaceProtocol(),
                    iface.getEndpointCount()));
            for (int j = 0; j < iface.getEndpointCount(); j++) {
                UsbEndpoint ep = iface.getEndpoint(j);
                appendLine(String.format(Locale.US,
                        "    ep[%d] addr=0x%02x dir=%s type=%d maxPacket=%d interval=%d",
                        j,
                        ep.getAddress(),
                        ep.getDirection() == UsbConstants.USB_DIR_IN ? "IN" : "OUT",
                        ep.getType(),
                        ep.getMaxPacketSize(),
                        ep.getInterval()));
            }
        }
    }

    private void openAndClaim(UsbDevice device) {
        UsbDeviceConnection connection = null;
        try {
            connection = usbManager.openDevice(device);
            if (connection == null) {
                appendLine("openDevice FAILED");
                return;
            }
            appendLine("openDevice OK");
            if (device.getInterfaceCount() == 0) {
                appendLine("no interfaces");
                return;
            }
            UsbInterface iface = device.getInterface(0);
            boolean claimed = connection.claimInterface(iface, true);
            appendLine("claimInterface(0, force=true)=" + claimed);
            if (claimed) {
                connection.releaseInterface(iface);
            }
        } catch (Exception e) {
            appendLine("open/claim exception: " + e);
        } finally {
            if (connection != null) {
                connection.close();
            }
        }
    }

    private void requestUsbPermission() {
        if (usbManager == null) {
            return;
        }
        UsbDevice device = findTargetDevice();
        if (device == null) {
            appendLine("TARGET 054c:04b2 NOT FOUND");
            refreshOutput();
            return;
        }
        targetDevice = device;
        if (usbManager.hasPermission(device)) {
            appendLine("USB permission already granted");
            refreshOutput();
            runDiagnostics();
            return;
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 31) {
            flags |= PendingIntent.FLAG_MUTABLE;
        }
        Intent intent = new Intent(ACTION_USB_PERMISSION);
        intent.setPackage(getPackageName());
        PendingIntent pendingIntent = PendingIntent.getBroadcast(this, 0, intent, flags);
        usbManager.requestPermission(device, pendingIntent);
        appendLine("requestPermission sent");
        refreshOutput();
    }

    private UsbDevice findTargetDevice() {
        if (usbManager == null) {
            return null;
        }
        for (UsbDevice device : usbManager.getDeviceList().values()) {
            if (device.getVendorId() == TARGET_VID && device.getProductId() == TARGET_PID) {
                return device;
            }
        }
        return null;
    }

    private void checkCodecs() {
        section("CODECS");
        int mpeg2Decoders = 0;
        int avcEncoders = 0;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo info : list.getCodecInfos()) {
                String[] types = info.getSupportedTypes();
                for (String type : types) {
                    if (!info.isEncoder() && "video/mpeg2".equalsIgnoreCase(type)) {
                        mpeg2Decoders++;
                        appendLine("MPEG2 decoder: " + info.getName());
                        describeCodec(info, type);
                    }
                    if (info.isEncoder() && "video/avc".equalsIgnoreCase(type)) {
                        avcEncoders++;
                        appendLine("AVC encoder: " + info.getName());
                        describeCodec(info, type);
                    }
                }
            }
        } catch (Throwable t) {
            appendLine("codec enumeration failed: " + t);
        }
        appendLine("mpeg2_decoder_count=" + mpeg2Decoders);
        appendLine("avc_encoder_count=" + avcEncoders);
        if (mpeg2Decoders == 0) {
            appendLine("WARNING: no video/mpeg2 decoder");
        }
        if (avcEncoders == 0) {
            appendLine("WARNING: no video/avc encoder");
        }
        appendLine(testMpeg2Decoder());
        Log.i(TAG, "codecs mpeg2=" + mpeg2Decoders + " avcEncoders=" + avcEncoders);
    }

    private void describeCodec(MediaCodecInfo info, String type) {
        try {
            String hardware;
            if (Build.VERSION.SDK_INT >= 29) {
                hardware = "hw=" + info.isHardwareAccelerated() + " softwareOnly=" + info.isSoftwareOnly();
            } else {
                String name = info.getName().toLowerCase(Locale.US);
                boolean software = name.contains("google") || name.contains("android")
                        || name.contains("software") || name.contains("sw.");
                hardware = "hwGuess=" + (!software);
            }
            appendLine("  type=" + type + " " + hardware);

            MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(type);
            MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
            if (video != null) {
                appendLine("  size 1920x1080=" + video.isSizeSupported(1920, 1080)
                        + " 1440x1080=" + video.isSizeSupported(1440, 1080)
                        + " 1280x720=" + video.isSizeSupported(1280, 720));
                appendLine("  widths=" + video.getSupportedWidths());
                appendLine("  heights=" + video.getSupportedHeights());
                appendLine("  bitrate=" + video.getBitrateRange());
                try {
                    appendLine("  fps@720p=" + video.getSupportedFrameRatesFor(1280, 720));
                } catch (Exception e) {
                    appendLine("  fps@720p=unknown");
                }
            }
            if (caps.profileLevels != null) {
                StringBuilder profiles = new StringBuilder();
                int count = Math.min(caps.profileLevels.length, 8);
                for (int i = 0; i < count; i++) {
                    if (i > 0) {
                        profiles.append(", ");
                    }
                    profiles.append(caps.profileLevels[i].profile)
                            .append("/")
                            .append(caps.profileLevels[i].level);
                }
                appendLine("  profiles=" + profiles);
            }
        } catch (Throwable t) {
            appendLine("  codec detail failed: " + t);
        }
    }

    private String testMpeg2Decoder() {
        MediaCodec decoder = null;
        try {
            decoder = MediaCodec.createDecoderByType("video/mpeg2");
            MediaFormat format = MediaFormat.createVideoFormat("video/mpeg2", 1920, 1080);
            decoder.configure(format, null, null, 0);
            decoder.start();
            return "MPEG2 decoder instantiate/configure/start: PASS (" + decoder.getName() + ")";
        } catch (Throwable t) {
            return "MPEG2 decoder instantiate/configure/start: FAIL: " + t;
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception ignored) {
                }
                try {
                    decoder.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void runDecodeTest() {
        decodeButton.setEnabled(false);
        appendLine("");
        appendLine("=== MPEG2 DECODE TEST ===");
        appendLine("starting...");
        refreshOutput();

        new Thread(new Runnable() {
            @Override
            public void run() {
                String text;
                try {
                    text = doDecodeTest();
                } catch (Throwable t) {
                    text = "MPEG2 decode FAIL: " + t;
                }
                final String result = text;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        appendLine(result);
                        decodeButton.setEnabled(true);
                        refreshOutput();
                        Log.i(TAG, result);
                    }
                });
            }
        }, "mpeg2-test").start();
    }

    private String doDecodeTest() {
        File dir = getExternalFilesDir(null);
        if (dir == null) {
            dir = getFilesDir();
        }
        File file = new File(dir, "sample_clear.ts");
        if (!file.exists()) {
            return "MPEG2 decode: sample_clear.ts not found (" + file.getAbsolutePath() + ")";
        }

        StringBuilder sb = new StringBuilder();
        MediaExtractor extractor = null;
        MediaCodec decoder = null;
        try {
            extractor = new MediaExtractor();
            extractor.setDataSource(file.getAbsolutePath());
            int trackIndex = -1;
            MediaFormat format = null;
            for (int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat candidate = extractor.getTrackFormat(i);
                String mime = candidate.getString(MediaFormat.KEY_MIME);
                sb.append("track[").append(i).append("]=").append(mime)
                        .append(" ").append(candidate).append('\n');
                if (mime != null && mime.startsWith("video/")) {
                    if (trackIndex < 0 || "video/mpeg2".equals(mime)) {
                        trackIndex = i;
                        format = candidate;
                        if ("video/mpeg2".equals(mime)) {
                            break;
                        }
                    }
                }
            }
            if (trackIndex < 0 || format == null) {
                return "MPEG2 decode: no video track\n" + sb;
            }
            extractor.selectTrack(trackIndex);
            String mime = format.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);

            Surface surface = null;
            if (preview != null) {
                surface = preview.getHolder().getSurface();
                if (surface != null && !surface.isValid()) {
                    surface = null;
                }
            }
            boolean configured = false;
            if (surface != null) {
                try {
                    decoder.configure(format, surface, null, 0);
                    configured = true;
                } catch (Throwable t) {
                    sb.append("configure(surface) failed: ").append(t).append('\n');
                }
            }
            if (!configured) {
                try {
                    decoder.configure(format, null, null, 0);
                    configured = true;
                } catch (Throwable t) {
                    sb.append("configure(null) failed: ").append(t).append('\n');
                    return "MPEG2 decode: configure failed\n" + sb;
                }
            }

            decoder.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int frames = 0;
            boolean inputDone = false;
            boolean outputDone = false;
            long startNs = System.nanoTime();
            long deadline = System.currentTimeMillis() + 30000L;

            while (!outputDone && System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    int inIndex = decoder.dequeueInputBuffer(10000);
                    if (inIndex >= 0) {
                        ByteBuffer input = decoder.getInputBuffer(inIndex);
                        int sampleSize = input == null ? -1 : extractor.readSampleData(input, 0);
                        if (sampleSize < 0) {
                            decoder.queueInputBuffer(inIndex, 0, 0, 0,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        } else {
                            long pts = extractor.getSampleTime();
                            int flags = extractor.getSampleFlags();
                            decoder.queueInputBuffer(inIndex, 0, sampleSize, pts, flags);
                            extractor.advance();
                        }
                    }
                }

                int outIndex = decoder.dequeueOutputBuffer(info, 10000);
                if (outIndex >= 0) {
                    frames++;
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    decoder.releaseOutputBuffer(outIndex, surface != null);
                    if (eos) {
                        outputDone = true;
                    }
                } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    sb.append("outputFormat=").append(decoder.getOutputFormat()).append('\n');
                }
            }

            long elapsedNs = System.nanoTime() - startNs;
            double fps = frames / (elapsedNs / 1000000000.0);
            sb.append("decodedFrames=").append(frames)
                    .append(" elapsedMs=").append(elapsedNs / 1000000L)
                    .append(" fps=").append(String.format(Locale.US, "%.2f", fps))
                    .append('\n');
            sb.append(frames > 0 ? "PASS" : "FAIL: no frames decoded");
            return sb.toString();
        } catch (Throwable t) {
            return "MPEG2 decode FAIL: " + t + "\n" + sb;
        } finally {
            if (decoder != null) {
                try {
                    decoder.stop();
                } catch (Exception ignored) {
                }
                try {
                    decoder.release();
                } catch (Exception ignored) {
                }
            }
            if (extractor != null) {
                try {
                    extractor.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void runEncodeTest() {
        encodeButton.setEnabled(false);
        appendLine("");
        appendLine("=== H.264 ENCODE TEST ===");
        appendLine("starting...");
        refreshOutput();

        new Thread(new Runnable() {
            @Override
            public void run() {
                String tmp;
                try {
                    tmp = doEncodeTest();
                } catch (Throwable t) {
                    tmp = "H.264 test FAIL: " + t;
                }
                final String result = tmp;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        appendLine(result);
                        encodeButton.setEnabled(true);
                        refreshOutput();
                        Log.i(TAG, result);
                    }
                });
            }
        }, "h264-test").start();
    }

    private String doEncodeTest() {
        StringBuilder sb = new StringBuilder();
        MediaCodec codec = null;
        int chosenColor = 0;
        int[] colors = {
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        };
        StringBuilder errors = new StringBuilder();
        try {
            for (int color : colors) {
                MediaCodec candidate = null;
                try {
                    candidate = MediaCodec.createEncoderByType("video/avc");
                    MediaFormat format = MediaFormat.createVideoFormat("video/avc", 1280, 720);
                    format.setInteger(MediaFormat.KEY_BIT_RATE, 3000000);
                    format.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
                    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, color);
                    candidate.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    codec = candidate;
                    chosenColor = color;
                    break;
                } catch (Throwable t) {
                    errors.append(color).append(":").append(t).append("; ");
                    if (candidate != null) {
                        try {
                            candidate.release();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
            if (codec == null) {
                return "H.264 test FAIL: configure failed: " + errors;
            }

            sb.append("colorFormat=").append(chosenColor).append('\n');
            codec.start();

            int width = 1280;
            int height = 720;
            int ySize = width * height;
            int uvSize = ySize / 4;
            byte[] yuv = new byte[ySize + uvSize * 2];
            Arrays.fill(yuv, ySize, yuv.length, (byte) 128);

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int frames = 90;
            int outputBytes = 0;
            long startNs = System.nanoTime();

            for (int i = 0; i < frames; i++) {
                for (int y = 0; y < height; y++) {
                    int row = y * width;
                    for (int x = 0; x < width; x++) {
                        yuv[row + x] = (byte) ((x + y + i * 4) & 0xff);
                    }
                }
                int inIndex = codec.dequeueInputBuffer(20000);
                if (inIndex >= 0) {
                    ByteBuffer input = codec.getInputBuffer(inIndex);
                    if (input != null) {
                        input.clear();
                        input.put(yuv);
                        codec.queueInputBuffer(inIndex, 0, yuv.length, i * 33333L, 0);
                    }
                }
                outputBytes += drainEncoder(codec, info);
            }

            int eosIndex = codec.dequeueInputBuffer(100000);
            if (eosIndex >= 0) {
                codec.queueInputBuffer(eosIndex, 0, 0, frames * 33333L,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM);
            }

            long drainStart = System.nanoTime();
            while (true) {
                int outIndex = codec.dequeueOutputBuffer(info, 10000);
                if (outIndex >= 0) {
                    outputBytes += info.size;
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    codec.releaseOutputBuffer(outIndex, false);
                    if (eos) {
                        break;
                    }
                } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (System.nanoTime() - drainStart > 5000000000L) {
                        break;
                    }
                }
            }

            long elapsedNs = System.nanoTime() - startNs;
            double seconds = elapsedNs / 1000000000.0;
            double fps = frames / seconds;
            sb.append("frames=").append(frames)
                    .append(" elapsedMs=").append(elapsedNs / 1000000L)
                    .append(" fps=").append(String.format(Locale.US, "%.2f", fps))
                    .append('\n');
            sb.append("outputBytes=").append(outputBytes).append('\n');
            sb.append("PASS (ByteBuffer input; Surface-only encoders may differ)");
            return sb.toString();
        } catch (Throwable t) {
            return "H.264 test FAIL: " + t + "\n" + sb;
        } finally {
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Exception ignored) {
                }
                try {
                    codec.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private int drainEncoder(MediaCodec codec, MediaCodec.BufferInfo info) {
        int bytes = 0;
        while (true) {
            int outIndex = codec.dequeueOutputBuffer(info, 0);
            if (outIndex >= 0) {
                bytes += info.size;
                codec.releaseOutputBuffer(outIndex, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            } else if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break;
            } else if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // ignore
            } else {
                break;
            }
        }
        return bytes;
    }

    private void runCoaxdTest() {
        if (coaxdTestRunning) {
            return;
        }
        if (usbManager == null) {
            appendLine("UsbManager=null");
            refreshOutput();
            return;
        }
        final UsbDevice device = findTargetDevice();
        if (device == null) {
            appendLine("TARGET 054c:04b2 NOT FOUND");
            refreshOutput();
            return;
        }
        if (!usbManager.hasPermission(device)) {
            appendLine("USB permission required. Requesting; allow it, then tap again.");
            refreshOutput();
            requestUsbPermission();
            return;
        }

        coaxdTestRunning = true;
        coaxdButton.setEnabled(false);
        queryButton.setEnabled(false);
        appendLine("");
        appendLine("=== COAXD TEST ===");
        appendLine("starting...");
        refreshOutput();

        new Thread(new Runnable() {
            @Override
            public void run() {
                StringBuilder result = new StringBuilder();
                try {
                    result.append(startCoaxdIfNeeded()).append('\n');
                    result.append(attachUsbToCoaxd(device)).append('\n');
                    result.append(queryCoaxd()).append('\n');
                } catch (Throwable t) {
                    result.append("COAXD test FAIL: ").append(t).append('\n');
                    if (coaxdDir != null) {
                        result.append("--- coaxd.log tail ---\n");
                        result.append(readFileTail(new File(coaxdDir, "coaxd.log"), 120));
                    }
                }
                final String text = result.toString();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        appendLine(text);
                        coaxdTestRunning = false;
                        coaxdButton.setEnabled(true);
                        queryButton.setEnabled(true);
                        refreshOutput();
                        saveReport();
                        Log.i(TAG, text);
                    }
                });
            }
        }, "coaxd-test").start();
    }

    private void runCoaxdQueryOnly() {
        if (coaxdTestRunning) {
            return;
        }
        if (coaxdProcess == null || !coaxdProcess.isAlive()) {
            appendLine("coaxd is not running. Use 'Start coaxd + pass USB' first.");
            refreshOutput();
            return;
        }
        coaxdTestRunning = true;
        coaxdButton.setEnabled(false);
        queryButton.setEnabled(false);
        appendLine("");
        appendLine("=== COAXD QUERY ===");
        refreshOutput();

        new Thread(new Runnable() {
            @Override
            public void run() {
                String text;
                try {
                    text = queryCoaxd();
                } catch (Throwable t) {
                    text = "COAXD query FAIL: " + t;
                }
                final String result = text;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        appendLine(result);
                        coaxdTestRunning = false;
                        coaxdButton.setEnabled(true);
                        queryButton.setEnabled(true);
                        refreshOutput();
                        Log.i(TAG, result);
                    }
                });
            }
        }, "coaxd-query").start();
    }

    private void runB25Test() {
        if (b25TestRunning) {
            return;
        }
        if (coaxdProcess == null || !coaxdProcess.isAlive() || !usbAttachedToCoaxd) {
            appendLine("B25: run 'Start coaxd + pass USB' first.");
            refreshOutput();
            return;
        }
        File externalDir = getExternalFilesDir(null);
        if (externalDir == null) {
            externalDir = getFilesDir();
        }
        final File dir = externalDir;
        final File input = new File(dir, "sample_capture.ts");
        if (!input.exists()) {
            appendLine("B25: sample_capture.ts not found (" + input.getAbsolutePath() + ")");
            refreshOutput();
            return;
        }

        b25TestRunning = true;
        b25Button.setEnabled(false);
        coaxdButton.setEnabled(false);
        queryButton.setEnabled(false);
        decodeButton.setEnabled(false);
        appendLine("");
        appendLine("=== B25 DECRYPT TEST ===");
        appendLine("starting...");
        refreshOutput();

        new Thread(new Runnable() {
            @Override
            public void run() {
                String result;
                try {
                    result = doB25Test(dir, input);
                } catch (Throwable t) {
                    result = "B25 test FAIL: " + t;
                }
                final String text = result;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        appendLine(text);
                        b25TestRunning = false;
                        b25Button.setEnabled(true);
                        coaxdButton.setEnabled(true);
                        queryButton.setEnabled(true);
                        decodeButton.setEnabled(true);
                        refreshOutput();
                        saveReport();
                        Log.i(TAG, text);
                    }
                });
            }
        }, "b25-test").start();
    }

    private String doB25Test(File dir, File input) throws Exception {
        StringBuilder sb = new StringBuilder();
        File output = new File(dir, "sample_clear_b25.ts");
        File errorLog = new File(dir, "b25-error.log");
        File pcscLog = new File(dir, "coax-pcsc.log");
        File pcscSock = new File(getFilesDir(), "coaxd/pcscd.comm");
        File coaxExe = new File(getApplicationInfo().nativeLibraryDir, "libcoax.so");
        File b25Exe = new File(getApplicationInfo().nativeLibraryDir, "libb25.so");

        if (!coaxExe.exists() || !b25Exe.exists()) {
            return "B25: native helper missing (coax=" + coaxExe.exists()
                    + " b25=" + b25Exe.exists() + ")";
        }
        coaxExe.setExecutable(true, false);
        b25Exe.setExecutable(true, false);
        pcscSock.getParentFile().mkdirs();
        pcscSock.delete();

        List<String> pcscCommand = new ArrayList<String>();
        pcscCommand.add(coaxExe.getAbsolutePath());
        pcscCommand.add("pcsc");
        pcscCommand.add("--host");
        pcscCommand.add("127.0.0.1:" + COAXD_PORT);
        pcscCommand.add("--socket");
        pcscCommand.add(pcscSock.getAbsolutePath());
        pcscCommand.add("--no-start");
        ProcessBuilder pcscBuilder = new ProcessBuilder(pcscCommand);
        pcscBuilder.redirectErrorStream(true);
        pcscBuilder.redirectOutput(ProcessBuilder.Redirect.to(pcscLog));
        pcscProcess = pcscBuilder.start();

        boolean ready = false;
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            if (pcscSock.exists()) {
                ready = true;
                break;
            }
            if (!pcscProcess.isAlive()) {
                break;
            }
            Thread.sleep(50);
        }
        if (!ready) {
            if (pcscProcess.isAlive()) {
                pcscProcess.destroy();
            }
            return "B25: PC/SC socket not ready\n" + readFileTail(pcscLog, 80);
        }
        sb.append("PC/SC socket ready\n");

        List<String> b25Command = new ArrayList<String>();
        b25Command.add(b25Exe.getAbsolutePath());
        b25Command.add("-m");
        b25Command.add("1");
        b25Command.add("-v");
        b25Command.add("1");
        ProcessBuilder b25Builder = new ProcessBuilder(b25Command);
        b25Builder.redirectInput(ProcessBuilder.Redirect.from(input));
        b25Builder.redirectOutput(ProcessBuilder.Redirect.to(output));
        b25Builder.redirectError(ProcessBuilder.Redirect.to(errorLog));
        b25Builder.environment().put("PCSCLITE_CSOCK_NAME", pcscSock.getAbsolutePath());
        Process b25 = b25Builder.start();

        boolean finished = b25.waitFor(120, TimeUnit.SECONDS);
        if (!finished) {
            b25.destroy();
            sb.append("B25 timeout\n");
        } else {
            sb.append("B25 exit=").append(b25.exitValue()).append('\n');
        }
        if (pcscProcess != null && pcscProcess.isAlive()) {
            pcscProcess.destroy();
        }

        sb.append("inputBytes=").append(input.length())
                .append(" outputBytes=").append(output.exists() ? output.length() : 0)
                .append('\n');
        sb.append("--- b25 stderr ---\n");
        sb.append(readFileTail(errorLog, 80));
        if (output.exists() && output.length() > 0 && finished && b25.exitValue() == 0) {
            File clear = new File(dir, "sample_clear.ts");
            String cleanResult = sanitizeB25Output(output, clear);
            sb.append(cleanResult).append('\n');
            if (!clear.exists() || clear.length() == 0) {
                copyFile(output, clear);
                sb.append("fallback copied raw B25 output to ").append(clear.getAbsolutePath()).append('\n');
            }
        }
        return sb.toString();
    }

    private static String sanitizeB25Output(File input, File output) throws Exception {
        byte[] data = readFileBytes(input);
        int start = findFirstPatOffset(data);
        int patched = 0;

        for (int i = start; i + 188 <= data.length; i += 188) {
            if (data[i] != 0x47) {
                continue;
            }
            if ((data[i + 1] & 0x40) == 0) {
                continue;
            }
            if ((data[i + 3] & 0x20) != 0) {
                // PMT packets in this stream have no adaptation field.
                continue;
            }
            int pointer = data[i + 4] & 0xff;
            int sectionStart = i + 5 + pointer;
            if (sectionStart + 3 > data.length) {
                continue;
            }
            if ((data[sectionStart] & 0xff) != 0x02) {
                continue;
            }
            int sectionLength = ((data[sectionStart + 1] & 0x0f) << 8)
                    | (data[sectionStart + 2] & 0xff);
            int total = 3 + sectionLength;
            if (1 + pointer + total > 184) {
                continue;
            }
            int end = total - 4;
            if (end < 12) {
                continue;
            }
            int programInfoLength = ((data[sectionStart + 10] & 0x0f) << 8)
                    | (data[sectionStart + 11] & 0xff);
            if (12 + programInfoLength > end) {
                continue;
            }

            byte[] programDescriptors = Arrays.copyOfRange(data,
                    sectionStart + 12, sectionStart + 12 + programInfoLength);
            byte[] cleanProgram = filterCaDescriptors(programDescriptors);
            boolean changed = cleanProgram.length != programDescriptors.length;

            ByteArrayOutputStream esOut = new ByteArrayOutputStream();
            int position = 12 + programInfoLength;
            while (position + 5 <= end) {
                int esInfoLength = ((data[sectionStart + position + 3] & 0x0f) << 8)
                        | (data[sectionStart + position + 4] & 0xff);
                if (position + 5 + esInfoLength > end) {
                    break;
                }
                byte[] esDescriptors = Arrays.copyOfRange(data,
                        sectionStart + position + 5,
                        sectionStart + position + 5 + esInfoLength);
                byte[] cleanEs = filterCaDescriptors(esDescriptors);
                if (cleanEs.length != esDescriptors.length) {
                    changed = true;
                }
                byte[] header = Arrays.copyOfRange(data, sectionStart + position,
                        sectionStart + position + 5);
                header[3] = (byte) ((header[3] & 0xf0) | ((cleanEs.length >> 8) & 0x0f));
                header[4] = (byte) (cleanEs.length & 0xff);
                esOut.write(header);
                esOut.write(cleanEs);
                position += 5 + esInfoLength;
            }
            if (!changed) {
                continue;
            }

            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(data, sectionStart + 3, 7);
            body.write(0xf0 | ((cleanProgram.length >> 8) & 0x0f));
            body.write(cleanProgram.length & 0xff);
            body.write(cleanProgram);
            body.write(esOut.toByteArray());

            int newSectionLength = body.size() + 4;
            ByteArrayOutputStream section = new ByteArrayOutputStream();
            section.write(0x02);
            section.write(0xb0 | ((newSectionLength >> 8) & 0x0f));
            section.write(newSectionLength & 0xff);
            byte[] bodyBytes = body.toByteArray();
            section.write(bodyBytes);
            byte[] sectionBytes = section.toByteArray();
            int crc = crc32Mpeg(sectionBytes, sectionBytes.length);
            section.write((crc >>> 24) & 0xff);
            section.write((crc >>> 16) & 0xff);
            section.write((crc >>> 8) & 0xff);
            section.write(crc & 0xff);
            byte[] newSection = section.toByteArray();
            if (1 + pointer + newSection.length > 184) {
                continue;
            }

            for (int k = 4; k < 188; k++) {
                data[i + k] = (byte) 0xff;
            }
            data[i + 4] = 0;
            System.arraycopy(newSection, 0, data, i + 5, newSection.length);
            patched++;
        }

        FileOutputStream out = new FileOutputStream(output);
        try {
            out.write(data, start, data.length - start);
            out.getFD().sync();
        } finally {
            out.close();
        }
        return "sanitized: startOffset=" + start + " patchedPMTs=" + patched
                + " outputBytes=" + (data.length - start);
    }

    private static int findFirstPatOffset(byte[] data) {
        for (int i = 0; i + 188 <= data.length; i += 188) {
            if (data[i] != 0x47) {
                continue;
            }
            if ((data[i + 1] & 0x40) == 0) {
                continue;
            }
            if ((data[i + 3] & 0x20) != 0) {
                continue;
            }
            int pointer = data[i + 4] & 0xff;
            int sectionStart = i + 5 + pointer;
            if (sectionStart + 3 <= data.length && (data[sectionStart] & 0xff) == 0x00) {
                return i;
            }
        }
        return 0;
    }

    private static byte[] filterCaDescriptors(byte[] descriptors) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int position = 0;
        while (position + 2 <= descriptors.length) {
            int tag = descriptors[position] & 0xff;
            int length = descriptors[position + 1] & 0xff;
            if (position + 2 + length > descriptors.length) {
                break;
            }
            if (tag != 0x09) {
                out.write(descriptors, position, 2 + length);
            }
            position += 2 + length;
        }
        return out.toByteArray();
    }

    private static int crc32Mpeg(byte[] data, int length) {
        int crc = 0xffffffff;
        for (int i = 0; i < length; i++) {
            crc ^= (data[i] & 0xff) << 24;
            for (int bit = 0; bit < 8; bit++) {
                if ((crc & 0x80000000) != 0) {
                    crc = (crc << 1) ^ 0x04c11db7;
                } else {
                    crc <<= 1;
                }
            }
        }
        return crc;
    }

    private static byte[] readFileBytes(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) file.length());
        try {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String startCoaxdIfNeeded() throws Exception {
        if (coaxdProcess != null && coaxdProcess.isAlive()) {
            return "coaxd already running";
        }
        File dir = new File(getFilesDir(), "coaxd");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IOException("cannot create " + dir);
        }
        coaxdDir = dir.getAbsolutePath();
        usbSockPath = new File(dir, "usb.sock").getAbsolutePath();
        File httpSock = new File(dir, "http.sock");
        File logFile = new File(dir, "coaxd.log");
        File exe = new File(getApplicationInfo().nativeLibraryDir, "libcoaxd.so");
        if (!exe.exists()) {
            throw new IOException("coaxd binary missing: " + exe.getAbsolutePath());
        }
        exe.setExecutable(true, false);
        new File(usbSockPath).delete();
        httpSock.delete();

        List<String> command = new ArrayList<String>();
        command.add(exe.getAbsolutePath());
        command.add("--socket-dir=" + coaxdDir);
        command.add("--usb-socket=" + usbSockPath);
        command.add("--socket=" + httpSock.getAbsolutePath());
        command.add("--http=127.0.0.1:" + COAXD_PORT);
        command.add("--idle=0");
        command.add("--tray=false");
        command.add("--quiet");
        command.add("--log=" + logFile.getAbsolutePath());

        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(dir);
        builder.redirectErrorStream(true);
        try {
            coaxdProcess = builder.start();
        } catch (IOException execError) {
            File fallback = new File(dir, "coaxd-bin");
            copyFile(exe, fallback);
            fallback.setExecutable(true, false);
            command.set(0, fallback.getAbsolutePath());
            builder = new ProcessBuilder(command);
            builder.directory(dir);
            builder.redirectErrorStream(true);
            coaxdProcess = builder.start();
        }
        readProcessOutput(coaxdProcess);

        boolean usbReady = waitForPath(new File(usbSockPath), 10000);
        boolean httpReady = waitForPath(httpSock, 10000);
        boolean alive = coaxdProcess.isAlive();
        if (!usbReady || !httpReady) {
            throw new IOException("coaxd sockets not ready (usb=" + usbReady
                    + " http=" + httpReady + " alive=" + alive + ")");
        }
        return "coaxd started; usb=" + usbSockPath + " http=127.0.0.1:" + COAXD_PORT + " alive=" + alive;
    }

    private boolean waitForPath(File path, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (path.exists()) {
                return true;
            }
            if (coaxdProcess != null && !coaxdProcess.isAlive()) {
                return false;
            }
            Thread.sleep(50);
        }
        return path.exists();
    }

    private void readProcessOutput(final Process process) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                BufferedReader reader = null;
                try {
                    reader = new BufferedReader(new InputStreamReader(process.getInputStream()));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        Log.i(TAG, "coaxd: " + line);
                    }
                } catch (Exception ignored) {
                } finally {
                    if (reader != null) {
                        try {
                            reader.close();
                        } catch (Exception ignored) {
                        }
                    }
                }
            }
        }, "coaxd-output");
        thread.setDaemon(true);
        thread.start();
    }

    private String attachUsbToCoaxd(UsbDevice device) throws Exception {
        if (usbSockPath == null) {
            throw new IOException("usb socket path is null");
        }
        UsbDeviceConnection connection = usbManager.openDevice(device);
        if (connection == null) {
            throw new IOException("openDevice failed");
        }
        ParcelFileDescriptor pfd = null;
        LocalSocket socket = null;
        try {
            pfd = ParcelFileDescriptor.fromFd(connection.getFileDescriptor());
            socket = new LocalSocket();
            socket.connect(new LocalSocketAddress(usbSockPath, LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(5000);
            socket.setFileDescriptorsForSend(new FileDescriptor[]{pfd.getFileDescriptor()});

            String serial = "";
            try {
                serial = device.getSerialNumber();
            } catch (Exception ignored) {
            }
            String json = "{\"action\":\"attach\",\"vendor\":1356,\"product\":1202,"
                    + "\"location\":\"android:054c:04b2\",\"serial\":\""
                    + jsonEscape(serial) + "\"}\n";
            OutputStream out = socket.getOutputStream();
            out.write(json.getBytes("UTF-8"));
            out.flush();

            byte[] buffer = new byte[4096];
            int read = socket.getInputStream().read(buffer);
            if (read <= 0) {
                return "attach: no response";
            }
            String response = new String(buffer, 0, read, "UTF-8").trim();
            usbAttachedToCoaxd = response.contains("\"ok\":true");
            return "attach: " + response;
        } finally {
            if (socket != null) {
                try {
                    socket.close();
                } catch (Exception ignored) {
                }
            }
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Exception ignored) {
                }
            }
            try {
                connection.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String queryCoaxd() {
        StringBuilder sb = new StringBuilder();
        sb.append("version: ").append(httpGet("/version")).append('\n');
        sb.append("tuners: ").append(httpGet("/tuners?open=1")).append('\n');
        String cards = httpGet("/cards");
        sb.append("cards: ").append(cards).append('\n');
        sb.append(probeCards(cards)).append('\n');
        try {
            sb.append(streamTest()).append('\n');
        } catch (Throwable t) {
            sb.append("stream test failed: ").append(t).append('\n');
        }
        return sb.toString();
    }

    private String probeCards(String cardsJson) {
        StringBuilder sb = new StringBuilder();
        try {
            String trimmed = cardsJson == null ? "" : cardsJson.trim();
            JSONArray array = null;
            if (trimmed.startsWith("[")) {
                array = new JSONArray(trimmed);
            } else {
                int brace = trimmed.indexOf('{');
                if (brace >= 0) {
                    JSONObject object = new JSONObject(trimmed.substring(brace));
                    array = object.optJSONArray("cards");
                }
            }
            if (array == null) {
                return "card probe: no cards array";
            }
            for (int i = 0; i < array.length(); i++) {
                JSONObject card = array.getJSONObject(i);
                String id = card.optString("id", card.optString("name", ""));
                if (id.length() == 0) {
                    continue;
                }
                String probe = httpGet("/cards/" + urlEncode(id) + "?probe=1");
                sb.append("card ").append(id).append(": ").append(probe).append('\n');
                if (probe.contains("\"present\": true") || probe.contains("\"present\":true")) {
                    String session = httpPostJson("/cards/" + urlEncode(id) + "/session",
                            "{\"apdus\":[\"90 30 00 00 00\"]}");
                    sb.append("card ").append(id).append(" APDU: ").append(session).append('\n');
                }
            }
            if (sb.length() == 0) {
                sb.append("card probe: no card ids\n");
            }
        } catch (Throwable t) {
            sb.append("card probe failed: ").append(t).append('\n');
        }
        return sb.toString();
    }

    private String streamTest() throws Exception {
        File outDir = getExternalFilesDir(null);
        if (outDir == null) {
            outDir = getFilesDir();
        }
        File out = new File(outDir, "sample_capture.ts");
        long[] frequencies = {521142857L, 527142857L, 557142857L};
        StringBuilder results = new StringBuilder();
        for (long frequency : frequencies) {
            String result = streamOne(frequency, out);
            results.append("freq=").append(frequency).append(" ").append(result).append('\n');
            if (result.startsWith("stream bytes=") && !result.contains("bytes=0")) {
                return results.toString();
            }
        }
        return results.toString();
    }

    private String streamOne(long frequency, File out) {
        HttpURLConnection connection = null;
        InputStream in = null;
        FileOutputStream fos = null;
        try {
            URL url = new URL("http://127.0.0.1:" + COAXD_PORT
                    + "/stream?system=ISDBT&freq=" + frequency + "&for=5");
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setRequestProperty("Accept", "video/mp2t");
            connection.setRequestProperty("X-Coax-Priority", "20");
            int code = connection.getResponseCode();
            if (code != 200) {
                InputStream error = connection.getErrorStream();
                String body = error != null ? readAll(error) : "";
                return "stream HTTP " + code + " " + body;
            }
            in = connection.getInputStream();
            fos = new FileOutputStream(out);
            byte[] buffer = new byte[8192];
            int total = 0;
            int sync = 0;
            long deadline = System.currentTimeMillis() + 7000;
            int read;
            while ((read = in.read(buffer)) > 0) {
                fos.write(buffer, 0, read);
                for (int i = 0; i < read; i++) {
                    if (buffer[i] == 0x47) {
                        sync++;
                    }
                }
                total += read;
                if (total > 32 * 1024 * 1024 || System.currentTimeMillis() > deadline) {
                    break;
                }
            }
            return "stream bytes=" + total + " syncBytes=" + sync
                    + " saved=" + out.getAbsolutePath();
        } catch (Exception e) {
            return "stream error: " + e;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (Exception ignored) {
                }
            }
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private String httpGet(String path) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://127.0.0.1:" + COAXD_PORT + path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(30000);
            connection.setRequestProperty("Accept", "application/json");
            int code = connection.getResponseCode();
            InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String body = input != null ? readAll(input) : "";
            if (code >= 400) {
                return "HTTP " + code + " " + body;
            }
            return body;
        } catch (Exception e) {
            return "HTTP error: " + e;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static void copyFile(File source, File target) throws IOException {
        InputStream in = new FileInputStream(source);
        FileOutputStream out = new FileOutputStream(target);
        try {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
            }
            out.getFD().sync();
        } finally {
            try {
                in.close();
            } catch (Exception ignored) {
            }
            try {
                out.close();
            } catch (Exception ignored) {
            }
        }
    }

    private String httpPostJson(String path, String body) {
        HttpURLConnection connection = null;
        try {
            URL url = new URL("http://127.0.0.1:" + COAXD_PORT + path);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(5000);
            connection.setReadTimeout(15000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setRequestProperty("Accept", "application/json");
            OutputStream out = connection.getOutputStream();
            out.write(body.getBytes("UTF-8"));
            out.flush();
            out.close();
            int code = connection.getResponseCode();
            InputStream input = code >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String response = input != null ? readAll(input) : "";
            if (code >= 400) {
                return "HTTP " + code + " " + response;
            }
            return response;
        } catch (Exception e) {
            return "HTTP error: " + e;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String jsonEscape(String value) {
        if (value == null) {
            return "";
        }
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return value;
        }
    }

    private static String readFileTail(File file, int maxLines) {
        if (file == null || !file.exists()) {
            return "(log not found)";
        }
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new FileReader(file));
            LinkedList<String> lines = new LinkedList<String>();
            String line;
            while ((line = reader.readLine()) != null) {
                lines.add(line);
                if (lines.size() > maxLines) {
                    lines.removeFirst();
                }
            }
            StringBuilder sb = new StringBuilder();
            for (String one : lines) {
                sb.append(one).append('\n');
            }
            return sb.toString();
        } catch (Exception e) {
            return "(log read failed: " + e + ")";
        } finally {
            if (reader != null) {
                try {
                    reader.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void checkStorage() {
        section("STORAGE");
        appendLine("externalState=" + Environment.getExternalStorageState());
        try {
            StatFs data = new StatFs("/data");
            appendLine("/data total=" + human(data.getTotalBytes()) + " free=" + human(data.getAvailableBytes()));
        } catch (Exception e) {
            appendLine("/data stat failed: " + e);
        }

        File[] dirs = getExternalFilesDirs(null);
        if (dirs == null) {
            appendLine("externalFilesDirs=null");
        } else {
            for (int i = 0; i < dirs.length; i++) {
                File dir = dirs[i];
                if (dir == null) {
                    appendLine("ext[" + i + "]=null");
                    continue;
                }
                appendLine("ext[" + i + "]=" + dir.getAbsolutePath());
                try {
                    StatFs fs = new StatFs(dir.getAbsolutePath());
                    appendLine("  total=" + human(fs.getTotalBytes()) + " free=" + human(fs.getAvailableBytes()));
                } catch (Exception e) {
                    appendLine("  stat failed: " + e);
                }
                appendLine("  writeTest=" + testWrite(dir));
            }
        }

        File storage = new File("/storage");
        File[] mounts = storage.listFiles();
        if (mounts != null) {
            for (File mount : mounts) {
                appendLine("mount=" + mount.getAbsolutePath()
                        + " read=" + mount.canRead()
                        + " write=" + mount.canWrite());
            }
        }
    }

    private boolean testWrite(File dir) {
        File file = new File(dir, "zd1-write-test.bin");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(file);
            fos.write(new byte[64 * 1024]);
            fos.getFD().sync();
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignored) {
                }
            }
            file.delete();
        }
    }

    private void checkNetwork() {
        section("NETWORK");
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces == null) {
                appendLine("no network interfaces");
                return;
            }
            for (NetworkInterface ni : Collections.list(interfaces)) {
                if (!ni.isUp()) {
                    continue;
                }
                for (InetAddress address : Collections.list(ni.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        appendLine(ni.getName() + " " + address.getHostAddress());
                    }
                }
            }
        } catch (Exception e) {
            appendLine("network error: " + e);
        }
    }

    private void saveReport() {
        File dir = getExternalFilesDir(null);
        if (dir == null) {
            dir = getFilesDir();
        }
        File file = new File(dir, "zd1-diag.txt");
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(file);
            fos.write(report.toString().getBytes("UTF-8"));
            fos.getFD().sync();
            appendLine("report saved: " + file.getAbsolutePath());
            Log.i(TAG, "report saved: " + file.getAbsolutePath());
        } catch (Exception e) {
            appendLine("report save failed: " + e);
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignored) {
                }
            }
        }
        refreshOutput();
    }

    private static String readAll(InputStream input) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(input));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = reader.readLine()) != null) {
            sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static String human(long bytes) {
        if (bytes < 1024L) {
            return bytes + "B";
        }
        double kb = bytes / 1024.0;
        if (kb < 1024.0) {
            return String.format(Locale.US, "%.1fKB", kb);
        }
        double mb = kb / 1024.0;
        if (mb < 1024.0) {
            return String.format(Locale.US, "%.1fMB", mb);
        }
        return String.format(Locale.US, "%.2fGB", mb / 1024.0);
    }
}
