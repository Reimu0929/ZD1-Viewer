package com.hakurei.zd1dvr;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** Host-side TS sanitizer smoke test. Not part of the APK. */
final class SanTest {
    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: SanTest <input.ts> <output.ts> <serviceId>");
            System.exit(2);
        }
        final FileOutputStream out = new FileOutputStream(args[1]);
        TsSanitizer sanitizer = new TsSanitizer(new TsSanitizer.Sink() {
            @Override
            public void write(byte[] data, int offset, int length) throws IOException {
                out.write(data, offset, length);
            }
        }, Integer.parseInt(args[2]), new EventLog());
        InputStream in = new FileInputStream(args[0]);
        try {
            byte[] buffer = new byte[65536];
            int read;
            long total = 0;
            while ((read = in.read(buffer)) > 0) {
                sanitizer.feed(buffer, 0, read);
                total += read;
            }
            sanitizer.finish();
            System.out.println("input=" + total + " output=" + new File(args[1]).length()
                    + " ready=" + sanitizer.isReady()
                    + " service=" + sanitizer.selectedServiceId()
                    + " copyControl=" + sanitizer.copyControl()
                    + " emittedPackets=" + sanitizer.emittedPackets()
                    + " scrambled=" + sanitizer.scrambledPackets());
        } finally {
            in.close();
            out.close();
        }
    }
}
