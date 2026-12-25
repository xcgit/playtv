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
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * WebSocket 单连接流式上传通道（RFC 6455 服务端，零第三方依赖）。
 * 对标瞬羽/LocalSend 的满速内核：一次握手后单条 TCP 长连接持续发送二进制帧，
 * 服务端按 256KB 缓冲边读边直写磁盘，无每片 HTTP 握手、无 TCP 慢启动反复爬升，
 * 支持字节级断点续传（重连时以服务端已落盘长度为准）。
 */
public class WsUploadServer {
    private static final String TAG = "WsUploadServer";
    public static final int PORT = 8891;
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int BUF_SIZE = 262144; // 256KB 收缓冲
    private static final long MAX_FRAME = 32L * 1024 * 1024;

    private final File uploadDir;
    private final File romDir;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private Thread acceptThread;

    public WsUploadServer(Context context) {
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
            pool = Executors.newFixedThreadPool(8);
            running.set(true);
            acceptThread = new Thread(this::acceptLoop, "ws-upload-accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "WsUploadServer started on " + PORT);
        } catch (IOException e) {
            Log.e(TAG, "Failed to start WsUploadServer", e);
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
                try { s.setReceiveBufferSize(1024 * 1024); } catch (Exception ignore) {}
                s.setSoTimeout(180000); // 3 分钟无数据才判超时，避免慢速链路被误杀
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

            // 1) 解析 HTTP 握手
            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) return;
            String uri = parts[1];

            Map<String, String> headers = new HashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c > 0) headers.put(line.substring(0, c).trim().toLowerCase(), line.substring(c + 1).trim());
            }
            String key = headers.get("sec-websocket-key");
            if (key == null || !"websocket".equalsIgnoreCase(headers.get("upgrade"))) {
                out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                return;
            }
            String accept = wsAccept(key);
            out.write(("HTTP/1.1 101 Switching Protocols\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();

            // 2) 解析目标路径，确定起始 offset（断点续传）
            Map<String, String> q = parseQuery(uri);
            String filename = q.get("filename");
            if (filename == null || filename.isEmpty()) filename = "upload.bin";
            filename = new File(filename.replace("\\", "/")).getName();
            boolean toRom = "rom".equals(q.get("target"));
            File destDir = toRom ? romDir : uploadDir;
            if (!destDir.exists()) destDir.mkdirs();
            File target = new File(destDir, filename);

            boolean first = "1".equals(q.get("first"));
            long expectedSize = -1;
            try { expectedSize = Long.parseLong(q.get("size")); } catch (Exception ignore) {}
            if (expectedSize < 0) expectedSize = -1;

            java.io.RandomAccessFile raf = null;
            long startOffset;
            try {
                Object lock = AssistantServer.uploadLocks.computeIfAbsent(target.getAbsolutePath(), k -> new Object());
                synchronized (lock) {
                    raf = new java.io.RandomAccessFile(target, "rw");
                    long curLen = raf.length();
                    if (first) {
                        // 仅首次上传清空旧文件；重连一律以服务端实际落盘长度为准续写
                        raf.setLength(0);
                        startOffset = 0;
                    } else {
                        startOffset = curLen;
                    }
                    raf.seek(startOffset);
                }
            } catch (Exception e) {
                Log.e(TAG, "open target error", e);
                writeText(out, "{\"ok\":false,\"msg\":\"cannot open file\"}");
                return;
            }

            // 告知客户端实际起始 offset（唯一真相：服务端已落盘长度）
            writeText(out, "{\"ok\":true,\"offset\":" + startOffset + "}");

            // 3) 帧循环：二进制帧直写磁盘，文本帧 {"done":true} 结束
            long written = 0;
            try {
                boolean done = false;
                while (running.get() && !done) {
                    Frame f = readFrame(in);
                    if (f == null || f.opcode == 0x8) break; // EOF / close：中断，不报成功
                    if (f.opcode == 0x9) { writeFrame(out, 0xA, f.payload); continue; } // ping -> pong
                    // opcode 0x2=二进制帧，0x0=续帧(continuation)：Chromium 发送大 ArrayBuffer
                    // 时会把一条消息拆成多帧，后续分片 opcode 为 0x0，必须同样顺序写入，否则大文件被截断
                    if (f.opcode == 0x2 || f.opcode == 0x0) {
                        synchronized (lockOf(target)) {
                            raf.write(f.payload);
                            written += f.payload.length;
                        }
                    } else if (f.opcode == 0x1) {
                        String txt = new String(f.payload, StandardCharsets.UTF_8);
                        if (txt.contains("\"done\"")) {
                            done = true;
                        }
                    }
                }
                // 只有收到 done 且落盘总长与客户端声明一致才算成功；否则让客户端按实际 size 续传
                if (done) {
                    synchronized (lockOf(target)) {
                        long finalLen = startOffset + written;
                        boolean complete = (expectedSize < 0 || finalLen == expectedSize);
                        writeText(out, "{\"ok\":" + complete + ",\"complete\":" + complete
                                + ",\"size\":" + finalLen + ",\"need\":" + expectedSize + "}");
                        Log.i(TAG, "upload done: " + filename + " " + finalLen + " bytes (complete=" + complete + ")");
                    }
                } else {
                    Log.w(TAG, "upload interrupted: " + filename + " at " + (startOffset + written) + " bytes");
                }
            } finally {
                try { raf.close(); } catch (Exception ignore) {}
            }
        } catch (Exception e) {
            Log.e(TAG, "ws upload error", e);
        }
    }

    private static Object lockOf(File f) {
        return AssistantServer.uploadLocks.computeIfAbsent(f.getAbsolutePath(), k -> new Object());
    }

    private static String wsAccept(String key) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-1");
        byte[] digest = md.digest((key + WS_GUID).getBytes(StandardCharsets.US_ASCII));
        return Base64.getEncoder().encodeToString(digest);
    }

    /** 读取一帧；客户端发来的帧必须带掩码 */
    private static Frame readFrame(InputStream in) throws IOException {
        int b0 = in.read();
        if (b0 < 0) return null;
        int opcode = b0 & 0x0F;
        int b1 = in.read();
        if (b1 < 0) return null;
        boolean masked = (b1 & 0x80) != 0;
        long len = b1 & 0x7F;
        if (len == 126) {
            len = ((long) (in.read() & 0xFF) << 8) | (in.read() & 0xFF);
        } else if (len == 127) {
            len = 0;
            for (int i = 0; i < 8; i++) len = (len << 8) | (in.read() & 0xFF);
        }
        if (len < 0 || len > MAX_FRAME) throw new IOException("bad frame length: " + len);
        byte[] mask = null;
        if (masked) {
            mask = new byte[4];
            readFully(in, mask);
        }
        byte[] payload = new byte[(int) len];
        readFully(in, payload);
        if (mask != null) {
            for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];
        }
        return new Frame(opcode, payload);
    }

    private static void writeFrame(OutputStream out, int opcode, byte[] payload) throws IOException {
        out.write(0x80 | opcode);
        int n = payload.length;
        if (n < 126) out.write(n);
        else if (n < 65536) { out.write(126); out.write(n >> 8); out.write(n & 0xFF); }
        else {
            out.write(127);
            for (int i = 7; i >= 0; i--) out.write((int) ((n >>> (i * 8)) & 0xFF));
        }
        out.write(payload);
        out.flush();
    }

    private static void writeText(OutputStream out, String s) throws IOException {
        writeFrame(out, 0x1, s.getBytes(StandardCharsets.UTF_8));
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("unexpected EOF");
            off += n;
        }
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') sb.append((char) b);
        }
        return b == -1 && sb.length() == 0 ? null : sb.toString();
    }

    private static Map<String, String> parseQuery(String uri) {
        Map<String, String> m = new HashMap<>();
        int q = uri.indexOf('?');
        if (q < 0) return m;
        for (String pair : uri.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            try {
                m.put(URLDecoder.decode(pair.substring(0, eq), "UTF-8"),
                        URLDecoder.decode(pair.substring(eq + 1), "UTF-8"));
            } catch (Exception ignore) {}
        }
        return m;
    }

    private static class Frame {
        final int opcode;
        final byte[] payload;
        Frame(int opcode, byte[] payload) { this.opcode = opcode; this.payload = payload; }
    }
}
