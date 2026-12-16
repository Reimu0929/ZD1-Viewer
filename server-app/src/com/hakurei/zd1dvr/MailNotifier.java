package com.hakurei.zd1dvr;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

final class MailNotifier {
    private final Settings settings;
    private final EventLog log;
    private final ExecutorService executor;

    MailNotifier(Settings settings, EventLog log) {
        this.settings = settings;
        this.log = log;
        this.executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "zd1-mail");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    void sendAsync(final String subject, final String body) {
        if (!settings.smtpEnabled()) {
            return;
        }
        executor.submit(new Runnable() {
            @Override
            public void run() {
                try {
                    send(subject, body);
                    log.info("メール送信: " + subject);
                } catch (Exception e) {
                    log.error("メール送信失敗: " + subject + " / " + e.getMessage());
                }
            }
        });
    }

    void shutdown() {
        executor.shutdownNow();
    }

    private void send(String subject, String body) throws Exception {
        String host = settings.smtpHost().trim();
        int port = settings.smtpPort();
        String from = settings.smtpFrom().trim();
        if (from.isEmpty()) {
            from = settings.smtpUser().trim();
        }
        String to = settings.smtpTo().trim();
        if (host.isEmpty() || to.isEmpty() || from.isEmpty()) {
            return;
        }

        Socket socket;
        if (settings.smtpSsl()) {
            SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            socket = factory.createSocket();
            socket.connect(new InetSocketAddress(host, port), 20000);
        } else {
            socket = new Socket();
            socket.connect(new InetSocketAddress(host, port), 20000);
        }
        socket.setSoTimeout(20000);

        try {
            Smtp smtp = new Smtp(socket);
            smtp.expect(220, "greeting");
            smtp.command("EHLO zd1dvr", 250);
            if (!settings.smtpSsl() && settings.smtpStartTls()) {
                String response = smtp.command("STARTTLS", 220);
                Util.logI("SMTP STARTTLS: " + response);
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(null, null, null);
                SSLSocketFactory factory = context.getSocketFactory();
                SSLSocket secure = (SSLSocket) factory.createSocket(socket, host, port, true);
                secure.setSoTimeout(20000);
                socket = secure;
                smtp = new Smtp(socket);
                smtp.command("EHLO zd1dvr", 250);
            }
            String user = settings.smtpUser();
            if (!user.isEmpty()) {
                smtp.command("AUTH LOGIN", 334);
                smtp.command(Util.b64(user.getBytes(StandardCharsets.UTF_8)), 334);
                smtp.command(Util.b64(settings.smtpPassword().getBytes(StandardCharsets.UTF_8)), 235);
            }
            smtp.command("MAIL FROM:<" + from + ">", 250);
            smtp.command("RCPT TO:<" + to + ">", 250);
            smtp.command("DATA", 354);
            smtp.write(buildMessage(from, to, subject, body));
            smtp.write(".\r\n");
            smtp.expect(250, "message accepted");
            smtp.command("QUIT", 221);
            smtp.close();
        } finally {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static String buildMessage(String from, String to, String subject, String body) {
        StringBuilder sb = new StringBuilder();
        sb.append("From: ").append(from).append("\r\n");
        sb.append("To: ").append(to).append("\r\n");
        sb.append("Subject: =?UTF-8?B?")
                .append(Util.b64((subject == null ? "" : subject).getBytes(StandardCharsets.UTF_8)))
                .append("?=\r\n");
        sb.append("MIME-Version: 1.0\r\n");
        sb.append("Content-Type: text/plain; charset=UTF-8\r\n");
        sb.append("Content-Transfer-Encoding: base64\r\n");
        sb.append("\r\n");
        String encoded = Util.b64((body == null ? "" : body).getBytes(StandardCharsets.UTF_8));
        int index = 0;
        while (index < encoded.length()) {
            int end = Math.min(index + 76, encoded.length());
            sb.append(encoded, index, end).append("\r\n");
            index = end;
        }
        return sb.toString();
    }

    private static final class Smtp {
        private final Socket socket;
        private final BufferedReader reader;
        private final BufferedWriter writer;

        Smtp(Socket socket) throws Exception {
            this.socket = socket;
            this.reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            this.writer = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        }

        String command(String command, int expected) throws Exception {
            write(command + "\r\n");
            return expect(expected, command);
        }

        void write(String text) throws Exception {
            writer.write(text);
            writer.flush();
        }

        String expect(int expected, String context) throws Exception {
            StringBuilder full = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.length() == 0) break;
                full.append(line).append('\n');
                int code = Util.parseInt(line.substring(0, Math.min(3, line.length())), -1);
                if (code == expected) {
                    return full.toString();
                }
                if (line.length() > 3 && line.charAt(3) == '-') {
                    continue;
                }
                throw new IllegalStateException("SMTP " + context + " expected " + expected + ": " + full);
            }
            throw new IllegalStateException("SMTP closed: " + context + ": " + full);
        }

        void close() {
            Util.closeQuietly(reader);
            Util.closeQuietly(writer);
        }
    }
}
