package com.ajidou.projectorassistant;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 原生流式分块上传通道，专门绕开 NanoHTTPD 的 parseBody（它会把每个 POST body
 * 先完整落盘到临时文件再 mmap 读出，导致每个分片多一次全量磁盘写+读）。
 * 本服务直接把 socket 输入流按 64KB 边读边写入目标文件，零临时文件中转、零全量内存缓存。
 * 仅处理 /api/upload-chunk，其余请求仍由 8899 的 NanoHTTPD 负责。
 */
public class FastUploadServer {
    private static final String TAG = "FastUploadServer";
    public static final int PORT = 8890;
    private static final int BUF_SIZE = 65536;

    private final Context context;
    private final File uploadDir;
    private final File romDir;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private Thread acceptThread;

    public FastUploadServer(Context context) {
        this.context = context;
        this.uploadDir = new File(context.getExternalFilesDir(null), "uploads");
        if (!uploadDir.exists()) uploadDir.mkdirs();
        this.romDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!romDir.exists()) romDir.mkdirs();
    }

    public boolean isRunning() {
        return running.get();
    }

    public void start() {
        if (running.get()) return;
        try {
            serverSocket = new ServerSocket();
            serverSocket.setReuseAddress(true);
            serverSocket.bind(new InetSocketAddress(PORT));
            pool = Executors.newFixedThreadPool(16);
            running.set(true);
            acceptThread = new Thread(this::acceptLoop, "fast-upload-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "FastUploadServer started on " + PORT);
        } catch (IOException e) {
            Log.e(TAG, "Failed to start FastUploadServer", e);
            running.set(false);
        }
    }

    public void stop() {
        running.set(false);
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignore) {}
        if (pool != null) pool.shutdownNow();
        acceptThread = null;
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket s = serverSocket.accept();
                s.setTcpNoDelay(true);
                s.setSoTimeout(180000);
                pool.execute(() -> handle(s));
            } catch (IOException e) {
                if (running.get()) Log.w(TAG, "accept error", e);
            }
        }
    }

    private void handle(Socket socket) {
        try (Socket s = socket) {
            InputStream in = new BufferedInputStream(s.getInputStream(), BUF_SIZE);
            OutputStream out = s.getOutputStream();

            // 解析请求行
            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            String uri = parts[1];

            // 解析请求头（不触碰 body）
            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim());
            }

            // CORS 预检
            if ("OPTIONS".equalsIgnoreCase(method)) {
                writeResponse(out, "HTTP/1.1 204 No Content", corsHeaders() + "Content-Length: 0\r\n\r\n", null);
                return;
            }
            if (!"POST".equalsIgnoreCase(method) || !uri.startsWith("/api/upload-chunk")) {
                writeResponse(out, "HTTP/1.1 404 Not Found", corsHeaders() + "Content-Length: 0\r\n\r\n", null);
                return;
            }

            Map<String, String> q = parseQuery(uri);
            String filename = q.get("filename");
            if (filename == null || filename.isEmpty()) filename = "upload.bin";
            filename = new File(filename.replace("\\", "/")).getName();
            boolean toRom = "rom".equals(q.get("target"));
            File destDir = toRom ? romDir : uploadDir;
            if (!destDir.exists()) destDir.mkdirs();
            File target = new File(destDir, filename);

            long offset = -1;
            try { offset = Long.parseLong(q.get("offset")); } catch (Exception ignore) {}
            if (offset < 0) offset = 0;
            boolean first = "1".equals(q.get("first")) || offset == 0;

            long contentLength = -1;
            try { contentLength = Long.parseLong(headers.get("content-length")); } catch (Exception ignore) {}

            java.io.RandomAccessFile raf = null;
            long got;
            try {
                Object lock = AssistantServer.uploadLocks.computeIfAbsent(target.getAbsolutePath(), k -> new Object());
                synchronized (lock) {
                    raf = new java.io.RandomAccessFile(target, "rw");
                    if (first) raf.setLength(0);
                    raf.seek(offset);
                    byte[] buf = new byte[BUF_SIZE];
                    got = 0;
                    if (contentLength > 0) {
                        while (got < contentLength) {
                            int want = (int) Math.min(buf.length, contentLength - got);
                            int len = in.read(buf, 0, want);
                            if (len < 0) break;
                            raf.write(buf, 0, len);
                            got += len;
                        }
                    } else {
                        int len;
                        while ((len = in.read(buf)) > 0) { raf.write(buf, 0, len); got += len; }
                    }
                }
                // 严格校验：只有完整收齐 contentLength 才算成功，否则客户端按实际落盘长度重传本块
                boolean complete = contentLength > 0 ? (got == contentLength) : true;
                String body = "{\"ok\":" + complete + ",\"offset\":" + offset
                        + ",\"got\":" + got + ",\"size\":" + (offset + got)
                        + ",\"need\":" + contentLength + "}";
                writeResponse(out, "HTTP/1.1 200 OK",
                        corsHeaders() + "Content-Type: application/json; charset=utf-8\r\n"
                                + "Connection: close\r\n",
                        body);
            } finally {
                if (raf != null) { try { raf.close(); } catch (Exception ignore) {} }
            }
        } catch (Exception e) {
            Log.e(TAG, "upload error", e);
            try {
                writeResponse(socket.getOutputStream(), "HTTP/1.1 500 Internal Server Error",
                        corsHeaders() + "Content-Length: 0\r\n\r\n", null);
            } catch (Exception ignore) {}
        }
    }

    private static String corsHeaders() {
        return "Access-Control-Allow-Origin: *\r\n"
                + "Access-Control-Allow-Methods: POST, OPTIONS\r\n"
                + "Access-Control-Allow-Headers: Content-Type\r\n";
    }

    private static void writeResponse(OutputStream out, String status, String headers, String body) throws IOException {
        byte[] data = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        StringBuilder sb = new StringBuilder(status).append("\r\n").append(headers);
        if (body != null) sb.append("Content-Length: ").append(data.length).append("\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (data.length > 0) out.write(data);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStreamLine line = new ByteArrayOutputStreamLine();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') line.write(b);
        }
        return b == -1 && line.size() == 0 ? null : line.toString();
    }

    private static Map<String, String> parseQuery(String uri) {
        Map<String, String> m = new HashMap<>();
        int q = uri.indexOf('?');
        if (q < 0) return m;
        String query = uri.substring(q + 1);
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            try {
                m.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignore) {}
        }
        return m;
    }

    /** 轻量行缓冲，避免为每行请求头创建大对象 */
    private static class ByteArrayOutputStreamLine {
        private final byte[] buf = new byte[1024];
        private int len = 0;
        void write(int b) { if (len < buf.length) buf[len++] = (byte) b; }
        int size() { return len; }
        @Override public String toString() { return new String(buf, 0, len, StandardCharsets.UTF_8); }
    }
}
