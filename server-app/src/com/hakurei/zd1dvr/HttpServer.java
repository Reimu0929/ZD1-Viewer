package com.hakurei.zd1dvr;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLServerSocketFactory;

final class HttpServer {
    static final int MAX_BODY = 16 * 1024 * 1024;

    interface Handler {
        void handle(Request request, Response response) throws Exception;
    }

    static final class Request {
        String method = "GET";
        String target = "/";
        String path = "/";
        String query = "";
        String version = "HTTP/1.1";
        String remote = "";
        final Map<String, String> headers = new HashMap<String, String>();
        final Map<String, String> params = new LinkedHashMap<String, String>();
        byte[] body = new byte[0];

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }

        String param(String name, String fallback) {
            String value = params.get(name);
            return value == null ? fallback : value;
        }

        String cookie(String name) {
            String cookie = header("cookie");
            if (cookie == null) return null;
            for (String part : cookie.split(";")) {
                String trimmed = part.trim();
                int eq = trimmed.indexOf('=');
                if (eq > 0 && trimmed.substring(0, eq).equals(name)) {
                    return trimmed.substring(eq + 1);
                }
            }
            return null;
        }

        String bodyText() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    static final class Response {
        int status = 200;
        final Map<String, String> headers = new LinkedHashMap<String, String>();
        byte[] body = new byte[0];
        File file;
        List<File> fileParts;
        long fileStart;
        long fileLength = -1;
        boolean headOnly;

        void header(String name, String value) {
            headers.put(name, value);
        }

        void text(int code, String text) {
            status = code;
            body = text == null ? new byte[0] : text.getBytes(StandardCharsets.UTF_8);
            headers.put("Content-Type", "text/plain; charset=utf-8");
        }

        void json(int code, String json) {
            status = code;
            body = json == null ? new byte[0] : json.getBytes(StandardCharsets.UTF_8);
            headers.put("Content-Type", "application/json; charset=utf-8");
        }

        void bytes(int code, byte[] data, String mime) {
            status = code;
            body = data == null ? new byte[0] : data;
            headers.put("Content-Type", mime);
        }

        void file(int code, File file, long start, long length, String mime) {
            status = code;
            this.file = file;
            this.fileStart = start;
            this.fileLength = length;
            headers.put("Content-Type", mime);
        }

        /** Serve several files as one contiguous byte range (e.g. TS chunks). */
        void files(int code, List<File> parts, long start, long length, String mime) {
            status = code;
            this.fileParts = parts;
            this.fileStart = start;
            this.fileLength = length;
            headers.put("Content-Type", mime);
        }

        void redirect(String location) {
            status = 302;
            headers.put("Location", location);
            body = new byte[0];
        }
    }

    private final Handler handler;
    private final EventLog log;
    private final ExecutorService workers;
    private volatile boolean running;
    private ServerSocket serverSocket;
    private Thread acceptThread;

    HttpServer(Handler handler, EventLog log) {
        this.handler = handler;
        this.log = log;
        this.workers = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable runnable) {
                Thread thread = new Thread(runnable, "zd1-http");
                thread.setDaemon(true);
                return thread;
            }
        });
    }

    int start(int port, String bindAddress, SSLContext sslContext) throws IOException {
        if (sslContext != null) {
            SSLServerSocketFactory factory = sslContext.getServerSocketFactory();
            SSLServerSocket socket = (SSLServerSocket) factory.createServerSocket();
            socket.setReuseAddress(true);
            InetAddress address = bindAddress == null || bindAddress.isEmpty()
                    ? null : InetAddress.getByName(bindAddress);
            socket.bind(new InetSocketAddress(address, port), 50);
            serverSocket = socket;
        } else {
            ServerSocket socket = new ServerSocket();
            socket.setReuseAddress(true);
            InetAddress address = bindAddress == null || bindAddress.isEmpty()
                    ? null : InetAddress.getByName(bindAddress);
            socket.bind(new InetSocketAddress(address, port), 50);
            serverSocket = socket;
        }
        running = true;
        acceptThread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop();
            }
        }, "zd1-http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return serverSocket.getLocalPort();
    }

    void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (Exception ignored) {
            }
        }
        workers.shutdownNow();
    }

    boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    private void acceptLoop() {
        while (running) {
            Socket socket = null;
            try {
                socket = serverSocket.accept();
                socket.setSoTimeout(30000);
                final Socket client = socket;
                workers.submit(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(client);
                    }
                });
            } catch (Exception e) {
                if (running) {
                    log.warn("HTTP accept失敗: " + e);
                }
                Util.closeQuietly(socket);
            }
        }
    }

    private void handleClient(Socket socket) {
        String requestId = Util.randomToken(8);
        try {
            socket.setTcpNoDelay(true);
            InputStream input = new BufferedInputStream(socket.getInputStream(), 16384);
            OutputStream output = new BufferedOutputStream(socket.getOutputStream(), 16384);
            Request request = readRequest(input);
            if (request == null) {
                return;
            }
            request.remote = socket.getInetAddress() == null ? "" : socket.getInetAddress().getHostAddress();
            request.headers.put("x-request-id", requestId);
            Response response = new Response();
            response.header("X-Request-Id", requestId);
            try {
                handler.handle(request, response);
            } catch (Exception e) {
                log.error("HTTP " + request.method + " " + request.path + " 失敗: " + e);
                response = new Response();
                response.header("X-Request-Id", requestId);
                response.json(500, ApiServer.errorJson("internal_error",
                        "サーバー内部エラー: " + e.getClass().getSimpleName(), requestId));
            }
            writeResponse(output, request, response, requestId);
            output.flush();
        } catch (Exception e) {
            String remote = socket.getInetAddress() == null ? "?" : socket.getInetAddress().getHostAddress();
            if (e instanceof javax.net.ssl.SSLException) {
                // Clients (proxies, browsers) often open a speculative TLS
                // connection and abort it. The request itself normally
                // succeeds on another connection, so this is not a warning.
                // Keep it out of the in-app log; adb logcat still shows it.
                log.debug("TLS接続を終了 (" + remote + "): " + e.getMessage());
            } else {
                log.warn("HTTP接続エラー (" + remote + "): " + e);
            }
        } finally {
            Util.closeQuietly(socket);
        }
    }

    private Request readRequest(InputStream input) throws IOException {
        input.mark(4);
        int first = input.read();
        input.reset();
        if (first == 0x16) {
            // TLS ClientHello on the plain-HTTP port. Browsers (notably iOS
            // Safari) do this when the URL is typed as https://host:8080 or
            // when http:// is silently upgraded. Point at the HTTPS URL.
            throw new IOException("TLSハンドシェイク（平文HTTPポートへHTTPS接続）。"
                    + "https://で始まるURLとポートを確認してください");
        }
        String requestLine = readLine(input, 8192);
        if (requestLine == null || requestLine.isEmpty()) {
            return null;
        }
        String[] parts = requestLine.split(" ");
        if (parts.length < 3) {
            throw new IOException("bad request line");
        }
        Request request = new Request();
        request.method = parts[0].toUpperCase(Locale.US);
        request.target = parts[1];
        request.version = parts[2];

        int question = request.target.indexOf('?');
        if (question >= 0) {
            request.path = request.target.substring(0, question);
            request.query = request.target.substring(question + 1);
        } else {
            request.path = request.target;
        }
        request.path = Util.urlDecode(request.path);
        if (request.path.isEmpty() || request.path.charAt(0) != '/') {
            request.path = "/" + request.path;
        }

        String line;
        while ((line = readLine(input, 16384)) != null && !line.isEmpty()) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                String value = line.substring(colon + 1).trim();
                String previous = request.headers.get(name);
                request.headers.put(name, previous == null ? value : previous + ", " + value);
            }
        }

        if (request.query != null && !request.query.isEmpty()) {
            for (String pair : request.query.split("&")) {
                if (pair.isEmpty()) continue;
                int eq = pair.indexOf('=');
                String name = eq >= 0 ? pair.substring(0, eq) : pair;
                String value = eq >= 0 ? pair.substring(eq + 1) : "";
                request.params.put(Util.urlDecode(name), Util.urlDecode(value));
            }
        }

        String transfer = request.header("transfer-encoding");
        if (transfer != null && transfer.toLowerCase(Locale.US).contains("chunked")) {
            throw new IOException("chunked request bodies are not supported");
        }
        int length = Util.parseInt(request.header("content-length"), 0);
        if (length < 0 || length > MAX_BODY) {
            throw new IOException("request body too large: " + length);
        }
        if (length > 0) {
            byte[] body = new byte[length];
            int read = 0;
            while (read < length) {
                int n = input.read(body, read, length - read);
                if (n < 0) break;
                read += n;
            }
            request.body = body;
        }
        return request;
    }

    private void writeResponse(OutputStream output, Request request, Response response, String requestId) throws IOException {
        boolean head = "HEAD".equals(request.method);
        if (response.file != null) {
            if (response.fileLength < 0) {
                response.fileLength = Math.max(0, response.file.length() - response.fileStart);
            }
        } else if (response.fileParts == null) {
            if (!response.headers.containsKey("Content-Type")) {
                response.headers.put("Content-Type", "application/octet-stream");
            }
            response.headers.put("Content-Length", String.valueOf(response.body.length));
        }
        if (response.file != null || response.fileParts != null) {
            response.headers.put("Content-Length", String.valueOf(response.fileLength));
        }
        response.headers.put("Server", "ZD1DVR/0.1");
        response.headers.put("Connection", "close");
        response.headers.put("X-Content-Type-Options", "nosniff");
        response.headers.put("Referrer-Policy", "no-referrer");
        if (request.path.startsWith("/api/")) {
            response.headers.put("Cache-Control", "no-store");
        }
        response.headers.put("Date", httpDate());

        StringBuilder headText = new StringBuilder();
        headText.append(request.version.startsWith("HTTP/") ? request.version : "HTTP/1.1")
                .append(' ').append(response.status).append(' ').append(statusText(response.status)).append("\r\n");
        for (Map.Entry<String, String> entry : response.headers.entrySet()) {
            headText.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        headText.append("\r\n");
        output.write(headText.toString().getBytes(StandardCharsets.ISO_8859_1));

        if (head) {
            return;
        }
        if (response.file != null) {
            FileInputStream fileInput = new FileInputStream(response.file);
            try {
                long skipped = 0;
                while (skipped < response.fileStart) {
                    long n = fileInput.skip(response.fileStart - skipped);
                    if (n <= 0) break;
                    skipped += n;
                }
                byte[] buffer = new byte[64 * 1024];
                long remaining = response.fileLength;
                while (remaining > 0) {
                    int want = (int) Math.min(buffer.length, remaining);
                    int read = fileInput.read(buffer, 0, want);
                    if (read < 0) break;
                    output.write(buffer, 0, read);
                    remaining -= read;
                }
            } finally {
                Util.closeQuietly(fileInput);
            }
        } else if (response.fileParts != null) {
            long skip = response.fileStart;
            long remaining = response.fileLength;
            byte[] buffer = new byte[64 * 1024];
            for (File part : response.fileParts) {
                if (remaining <= 0) break;
                long partLength = part.length();
                if (skip >= partLength) {
                    skip -= partLength;
                    continue;
                }
                long offset = skip;
                skip = 0;
                long want = Math.min(remaining, partLength - offset);
                FileInputStream partInput = new FileInputStream(part);
                try {
                    long skipped = 0;
                    while (skipped < offset) {
                        long n = partInput.skip(offset - skipped);
                        if (n <= 0) break;
                        skipped += n;
                    }
                    long left = want;
                    while (left > 0) {
                        int read = partInput.read(buffer, 0, (int) Math.min(buffer.length, left));
                        if (read < 0) break;
                        output.write(buffer, 0, read);
                        left -= read;
                        remaining -= read;
                    }
                } finally {
                    Util.closeQuietly(partInput);
                }
            }
        } else if (response.body.length > 0) {
            output.write(response.body);
        }
    }

    private static String readLine(InputStream input, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int previous = -1;
        while (true) {
            int b = input.read();
            if (b < 0) {
                return out.size() == 0 ? null : out.toString("ISO-8859-1");
            }
            if (b == '\n' && previous == '\r') {
                byte[] data = out.toByteArray();
                return new String(data, 0, Math.max(0, data.length - 1), StandardCharsets.ISO_8859_1);
            }
            if (b == '\n') {
                return out.toString("ISO-8859-1");
            }
            out.write(b);
            previous = b;
            if (out.size() > max) {
                throw new IOException("header line too long");
            }
        }
    }

    private static String statusText(int status) {
        switch (status) {
            case 200: return "OK";
            case 201: return "Created";
            case 204: return "No Content";
            case 206: return "Partial Content";
            case 302: return "Found";
            case 304: return "Not Modified";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 409: return "Conflict";
            case 410: return "Gone";
            case 413: return "Payload Too Large";
            case 416: return "Range Not Satisfiable";
            case 423: return "Locked";
            case 429: return "Too Many Requests";
            case 500: return "Internal Server Error";
            case 503: return "Service Unavailable";
            default: return "Status";
        }
    }

    private static String httpDate() {
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));
        return format.format(new Date());
    }

    static List<String> splitPath(String path) {
        List<String> parts = new ArrayList<String>();
        for (String part : path.split("/")) {
            if (!part.isEmpty()) parts.add(part);
        }
        return parts;
    }
}
