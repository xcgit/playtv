package com.ajidou.projectorassistant;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.hardware.input.InputManager;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.StatFs;
import android.util.Log;
import android.view.InputDevice;

import androidx.core.content.FileProvider;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import fi.iki.elonen.NanoHTTPD;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.RandomAccessFile;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class AssistantServer extends NanoHTTPD {

    private static final String TAG = "AssistantServer";
    private static final String MYBOY_PKG = "com.fastemulator.gba";
    private static final String PREFS_GAMES = "games_meta";
    private final Context context;
    private final File uploadDir;
    private final File romDir;
    private final String deviceName;

    /** 游戏条目：供 Web 端 / 手机端 / App 主界面共用 */
    public static class GameInfo {
        public String name;      // 文件名
        public String title;     // 去掉扩展名
        public String path;      // 绝对路径
        public long size;
        public long mtime;
        public long played;      // 最近游玩时间戳，0 表示没玩过
        public String cover;     // 封面图绝对路径，null 表示无
        public String platform;  // 平台：gba/psp/ps1/n64（.zip 按包内 ROM 识别）
    }

    /** 记录一次游玩（最近游玩排序用） */
    public static void markPlayed(Context ctx, String romName) {
        ctx.getSharedPreferences(PREFS_GAMES, 0).edit()
                .putLong("played_" + romName, System.currentTimeMillis()).apply();
    }

    /** 扫描 ROM：公共 Download + 助手上传目录，两处都扫、同名去重、按最近游玩优先排序。
     *  romDir/uploadDir 为 null 时自动按 context 构造，方便 App 主界面复用。 */
    public static List<GameInfo> scanGames(Context ctx, File romDirArg, File uploadDirArg) {
        File downloads = romDirArg != null ? romDirArg : android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS);
        File uploads = uploadDirArg != null ? uploadDirArg : new File(ctx.getExternalFilesDir(null), "uploads");
        SharedPreferences sp = ctx.getSharedPreferences(PREFS_GAMES, 0);
        List<GameInfo> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        File[] dirs = new File[]{downloads, uploads};
        for (File dir : dirs) {
            File[] list = dir.listFiles();
            if (list == null) continue;
            for (File f : list) {
                if (!f.isFile()) continue;
                String n = f.getName();
                String e = n.contains(".") ? n.substring(n.lastIndexOf('.') + 1).toLowerCase() : "";
                if (!isRomExt(e)) continue;
                if (!seen.add(n)) continue;
                GameInfo g = new GameInfo();
                g.name = n;
                g.title = n.substring(0, n.lastIndexOf('.'));
                g.path = f.getAbsolutePath();
                g.size = f.length();
                g.mtime = f.lastModified();
                g.played = sp.getLong("played_" + n, 0);
                g.cover = findCover(f);
                g.platform = platformOfFile(f, e);
                out.add(g);
            }
        }
        java.util.Collections.sort(out, (a, b) -> {
            long pa = a.played > 0 ? a.played : a.mtime;
            long pb = b.played > 0 ? b.played : b.mtime;
            return Long.compare(pb, pa);
        });
        return out;
    }

    private static boolean isRomExt(String e) {
        return isInStatic(e, "gba", "gb", "gbc", "zip", "7z",
                "iso", "cso", "zso", "pbp", "elf", "prx",
                "bin", "cue", "chd", "ccd", "img", "toc", "m3u",
                "n64", "z64", "v64");
    }

    public static String platformOfExt(String e) {
        if (isInStatic(e, "n64", "z64", "v64")) return "n64";
        if (isInStatic(e, "iso", "cso", "zso", "pbp", "elf", "prx")) return "psp";
        if (isInStatic(e, "bin", "cue", "chd", "ccd", "img", "toc", "m3u")) return "ps1";
        return "gba";
    }

    /** 按文件识别平台：.zip 打开看包内 ROM 扩展名（N64/PSP/PS1/GBA），其余按扩展名 */
    public static String platformOfFile(File f, String ext) {
        if ("zip".equals(ext)) {
            String p = RomZip.platformOfZip(f);
            if (p != null) return p;
        }
        return platformOfExt(ext);
    }

    /** 按文件识别平台（自行取扩展名） */
    public static String platformOfFile(File f) {
        if (f == null) return "gba";
        String n = f.getName();
        String e = n.contains(".") ? n.substring(n.lastIndexOf('.') + 1).toLowerCase() : "";
        return platformOfFile(f, e);
    }

    private static boolean isInStatic(String v, String... arr) {
        for (String s : arr) if (s.equals(v)) return true;
        return false;
    }

    /** 在 ROM 同目录找同名封面图（title.png/jpg/jpeg/webp） */
    private static String findCover(File rom) {
        File dir = rom.getParentFile();
        if (dir == null) return null;
        String n = rom.getName();
        String base = n.substring(0, n.lastIndexOf('.'));
        String[] exts = {"png", "jpg", "jpeg", "webp"};
        for (String e : exts) {
            File c = new File(dir, base + "." + e);
            if (c.isFile()) return c.getAbsolutePath();
            File c2 = new File(dir, base + "." + e.toUpperCase());
            if (c2.isFile()) return c2.getAbsolutePath();
        }
        return null;
    }

    public AssistantServer(int port, Context context) throws IOException {
        super(port);
        this.context = context;
        this.uploadDir = new File(context.getExternalFilesDir(null), "uploads");
        if (!uploadDir.exists() && !uploadDir.mkdirs()) {
            Log.w(TAG, "mkdirs failed for " + uploadDir);
        }
        // ROM 直接存到公共 Download 根目录；用户也可自行把 ROM 放进 Download，助手自动扫描加载
        this.romDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOWNLOADS);
        if (!romDir.exists() && !romDir.mkdirs()) {
            Log.w(TAG, "mkdirs failed for " + romDir);
        }
        this.deviceName = android.os.Build.MODEL;
    }

    public boolean isRunning() {
        return isAlive();
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        if (uri == null) uri = "/";
        // 容错：重复斜杠、末尾斜杠，以及手动在地址栏把 /api/... 拼在 /index.html 后面
        uri = uri.replaceAll("/{2,}", "/");
        int idxHtml = uri.indexOf("/index.html/");
        if (idxHtml >= 0) uri = uri.substring(idxHtml + "/index.html".length());
        if (uri.length() > 1 && uri.endsWith("/")) uri = uri.substring(0, uri.length() - 1);
        Method method = session.getMethod();
        try {
            if (uri.equals("/") || uri.equals("/index.html")) {
                return serveIndex();
            }
            if (uri.equals("/api/info")) {
                return json(infoJson());
            }
            if (uri.equals("/api/files") && method == Method.GET) {
                return json(filesJson());
            }
            if (uri.equals("/api/apps") && method == Method.GET) {
                return json(appsJson());
            }
            if (uri.equals("/api/games") && method == Method.GET) {
                return json(gamesJson());
            }
            if (uri.equals("/api/cover") && method == Method.GET) {
                return handleCover(session);
            }
            if (uri.equals("/api/clipboard") && method == Method.GET) {
                return handleClipboardGet();
            }
            if (uri.equals("/api/clipboard") && method == Method.POST) {
                return handleClipboardSet(session);
            }
            if (uri.equals("/api/gamepad") && method == Method.GET) {
                return json(gamepadJson());
            }
            if (uri.equals("/api/pad") && method == Method.POST) {
                return handlePad(session);
            }
            if (uri.equals("/api/emulator/status") && method == Method.GET) {
                return json(emulatorStatusJson());
            }
            if (uri.equals("/api/emulator/running") && method == Method.GET) {
                return json("{\"running\":" + FrameCache.isRunning() + "}");
            }
            if (uri.equals("/api/frame.jpg") && method == Method.GET) {
                return handleFrame();
            }
            if (uri.equals("/api/stream") && method == Method.GET) {
                return handleStream();
            }
            if (uri.equals("/api/emulator/settings") && method == Method.POST) {
                return handleOpenSettings(session);
            }
            if (uri.equals("/api/emulator/speed") && method == Method.POST) {
                return handleSpeed(session);
            }
            if (uri.equals("/api/emulator/speed") && method == Method.GET) {
                return json("{\"speed\":" + EmuRenderer.getSpeedGlobal() + "}");
            }
            if (uri.equals("/api/emulator/fps") && method == Method.POST) {
                return handleFps(session);
            }
            if (uri.equals("/api/emulator/fps") && method == Method.GET) {
                return json("{\"fps\":" + FrameCache.getTargetFps() + "}");
            }
            if (uri.equals("/api/emulator/sharp") && method == Method.POST) {
                return handleSharp(session);
            }
            if (uri.equals("/api/emulator/sharp") && method == Method.GET) {
                return json("{\"sharp\":" + EmuRenderer.getSharpGlobal() + "}");
            }
            if (uri.equals("/api/emulator/perf") && method == Method.POST) {
                return handlePerf(session);
            }
            if (uri.equals("/api/emulator/perf") && method == Method.GET) {
                return json("{\"perf\":" + MgbaCore.nativeGetPerfMode() + "}");
            }
            if (uri.equals("/api/emulator/hw") && method == Method.POST) {
                return handleHwRender(session);
            }
            if (uri.equals("/api/emulator/hw") && method == Method.GET) {
                return json("{\"hw\":" + MgbaCore.nativeGetHwRender()
                        + ",\"renderer\":" + quote(MgbaCore.nativeHwRenderer()) + "}");
            }
            if (uri.equals("/api/emulator/filter") && method == Method.POST) {
                return handleFilter(session);
            }
            if (uri.equals("/api/emulator/filter") && method == Method.GET) {
                return json("{\"filter\":" + EmuRenderer.getFilterGlobal() + "}");
            }
            if (uri.equals("/api/emulator/crt") && method == Method.POST) {
                return handleCrt(session);
            }
            if (uri.equals("/api/emulator/crt") && method == Method.GET) {
                return json("{\"crt\":" + EmuRenderer.getCrtGlobal() + "}");
            }
            if (uri.equals("/api/emulator/rotate") && method == Method.POST) {
                return handleRotate(session);
            }
            if (uri.equals("/api/emulator/rotate") && method == Method.GET) {
                return json("{\"rotation\":" + EmuRenderer.getRotationGlobal() + "}");
            }
            if (uri.equals("/api/emulator/n64opt")) {
                return handleN64Opt(session);
            }
            if (uri.equals("/api/emulator/save") && method == Method.POST) {
                return handleSaveLoad(session, true);
            }
            if (uri.equals("/api/emulator/load") && method == Method.POST) {
                return handleSaveLoad(session, false);
            }
            if (uri.equals("/api/emulator/slots") && method == Method.GET) {
                return handleSlots();
            }
            if (uri.startsWith("/api/play/") && method == Method.POST) {
                return handlePlay(uri);
            }
            if (uri.startsWith("/api/play-native/") && method == Method.POST) {
                return handlePlayNative(uri);
            }
            if (uri.startsWith("/api/games/") && method == Method.DELETE) {
                return handleDeleteGame(uri);
            }
            if (uri.startsWith("/api/game-saves/") && method == Method.DELETE) {
                return handleDeleteGameSaves(uri);
            }
            if (uri.equals("/api/browse") && method == Method.GET) {
                String path = session.getParms().get("path");
                return json(browseJson(path));
            }
            if (uri.equals("/api/install-path") && method == Method.POST) {
                return handleInstallPath(session);
            }
            if (uri.equals("/api/upload") && method == Method.POST) {
                return handleUpload(session);
            }
            if (uri.equals("/api/upload-raw") && method == Method.POST) {
                return handleUploadRaw(session);
            }
            if (uri.equals("/api/upload-chunk") && method == Method.POST) {
                return handleUploadChunk(session);
            }
            if (uri.startsWith("/api/download/") && method == Method.GET) {
                return handleDownload(uri);
            }
            if (uri.startsWith("/api/files/") && method == Method.DELETE) {
                return handleDelete(uri);
            }
            if (uri.startsWith("/api/install/") && method == Method.POST) {
                return handleInstall(uri);
            }
            if (uri.startsWith("/api/uninstall/") && method == Method.POST) {
                return handleUninstall(uri);
            }
            if (uri.equals("/api/remote/status") && method == Method.GET) {
                return json("{\"ok\":true,\"enabled\":" + RemoteService.isEnabled(context) + "}");
            }
            if (uri.equals("/api/remote/enable") && method == Method.POST) {
                RemoteService.openAccessibilitySettings(context);
                return json("{\"ok\":true}");
            }
            if (uri.equals("/api/remote/volume") && method == Method.GET) {
                return json(RemoteService.volumeInfo(context));
            }
            if (uri.startsWith("/api/remote/") && method == Method.POST) {
                return handleRemote(uri, session);
            }
            return json("{\"ok\":false,\"msg\":\"not found\"}", Response.Status.NOT_FOUND);
        } catch (Exception e) {
            Log.e(TAG, "serve error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}",
                    Response.Status.INTERNAL_ERROR);
        }
    }

    private Response serveIndex() {
        try {
            InputStream in = context.getAssets().open("index.html");
            String html = readAll(in);
            Response resp = newFixedLengthResponse(Response.Status.OK, "text/html; charset=UTF-8", html);
            resp.addHeader("Cache-Control", "no-store, no-cache, must-revalidate");
            return resp;
        } catch (Exception e) {
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=UTF-8",
                    "<h1>投影仪助手</h1><p>页面加载失败</p>");
        }
    }

    private Response handleUpload(IHTTPSession session) {
        try {
            Map<String, String> files = new HashMap<>();
            session.parseBody(files);
            // 优先读前端放在 URL query 里的原始文件名（最可靠）
            String filename = session.getParms().get("filename");
            if (filename == null || filename.isEmpty()) {
                filename = session.getParms().get("name");
            }
            if (filename == null || filename.isEmpty()) {
                // NanoHTTPD 会把 multipart 字段名对应的原始文件名放入 parms
                filename = session.getParms().get("file");
            }
            if (filename == null || filename.isEmpty()) {
                // 最后尝试从 Content-Disposition 头解析
                for (Map.Entry<String, String> e : session.getParms().entrySet()) {
                    String v = e.getValue();
                    if (v != null && v.toLowerCase().contains("filename=")) {
                        int s = v.toLowerCase().indexOf("filename=") + 9;
                        int t = v.indexOf(';', s);
                        filename = (t > s ? v.substring(s, t) : v.substring(s)).trim();
                        filename = filename.replace("\"", "");
                        break;
                    }
                }
            }
            if (filename == null || filename.isEmpty()) filename = "upload.bin";
            filename = safeName(filename);

            String tmpPath = null;
            for (Map.Entry<String, String> e : files.entrySet()) {
                tmpPath = e.getValue();
                break;
            }
            if (tmpPath == null) {
                return json("{\"ok\":false,\"msg\":\"no file content\"}");
            }

            boolean toRom = "rom".equals(session.getParms().get("target"));
            File destDir = toRom ? romDir : uploadDir;
            if (!destDir.exists()) destDir.mkdirs();
            File target = uniqueFile(new File(destDir, filename));
            copy(new File(tmpPath), target);
            return json("{\"ok\":true,\"name\":" + quote(target.getName())
                    + ",\"size\":" + target.length() + ",\"rom\":" + toRom + "}");
        } catch (Exception e) {
            Log.e(TAG, "upload error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    /** 流式二进制上传：请求体直接就是文件字节，绕开 multipart，稳定支持大 ROM */
    private Response handleUploadRaw(IHTTPSession session) {
        try {
            String filename = session.getParms().get("filename");
            if (filename == null || filename.isEmpty()) filename = session.getParms().get("name");
            if (filename == null || filename.isEmpty()) filename = "upload.bin";
            filename = safeName(filename);

            boolean toRom = "rom".equals(session.getParms().get("target"));
            File destDir = toRom ? romDir : uploadDir;
            if (!destDir.exists()) destDir.mkdirs();
            File target = uniqueFile(new File(destDir, filename));

            // 按 Content-Length 精确读取：keep-alive 下读到流结束会一直阻塞，
            // 服务端不返回响应导致客户端超时报「网络错误」。读满声明长度即立即返回。
            // NanoHTTPD 保留 header 原始大小写，浏览器发的是 "Content-Length"，
            // 必须大小写不敏感查找，否则永远取不到 → 退回阻塞读取 → 客户端超时「网络错误」
            long contentLength = -1;
            for (Map.Entry<String, String> h : session.getHeaders().entrySet()) {
                if ("content-length".equalsIgnoreCase(h.getKey())) {
                    try { contentLength = Long.parseLong(h.getValue().trim()); } catch (Exception ignore) {}
                    break;
                }
            }
            Log.i(TAG, "upload-raw filename=" + filename + " contentLength=" + contentLength);
            InputStream in = session.getInputStream();
            FileOutputStream out = new FileOutputStream(target);
            byte[] buf = new byte[16384];
            long total = 0;
            if (contentLength > 0) {
                while (total < contentLength) {
                    int want = (int) Math.min(buf.length, contentLength - total);
                    int len = in.read(buf, 0, want);
                    if (len < 0) break;
                    out.write(buf, 0, len);
                    total += len;
                }
            } else {
                int len;
                while ((len = in.read(buf)) > 0) {
                    out.write(buf, 0, len);
                    total += len;
                }
            }
            out.flush();
            out.close();

            return json("{\"ok\":true,\"name\":" + quote(target.getName())
                    + ",\"size\":" + total + ",\"rom\":" + toRom + "}");
        } catch (Exception e) {
            Log.e(TAG, "upload-raw error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    /** 同一文件的分块可能并发到达，seek+write 需按文件加锁避免串位（FastUploadServer 共用） */
    public static final java.util.concurrent.ConcurrentHashMap<String, Object> uploadLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** 分块上传：流式直写、仅首块截断、支持并发分块，避免每块全量进内存与反复改文件元数据 */
    private Response handleUploadChunk(IHTTPSession session) {
        RandomAccessFile raf = null;
        try {
            String filename = session.getParms().get("filename");
            if (filename == null || filename.isEmpty()) filename = "upload.bin";
            filename = safeName(filename);
            boolean toRom = "rom".equals(session.getParms().get("target"));
            File destDir = toRom ? romDir : uploadDir;
            if (!destDir.exists()) destDir.mkdirs();
            File target = new File(destDir, filename);

            long offset = -1;
            boolean first = false;
            try { offset = Long.parseLong(session.getParms().get("offset")); } catch (Exception ignore) {}
            if (offset < 0) offset = 0;
            String firstStr = session.getParms().get("first");
            first = "1".equals(firstStr) || offset == 0;

            // 按 Content-Length 精确读取本块
            long contentLength = -1;
            for (Map.Entry<String, String> h : session.getHeaders().entrySet()) {
                if ("content-length".equalsIgnoreCase(h.getKey())) {
                    try { contentLength = Long.parseLong(h.getValue().trim()); } catch (Exception ignore) {}
                    break;
                }
            }
            InputStream in = session.getInputStream();
            byte[] buf = new byte[65536];
            Object lock = uploadLocks.computeIfAbsent(target.getAbsolutePath(), k -> new Object());
            long got;
            synchronized (lock) {
                raf = new RandomAccessFile(target, "rw");
                if (first) raf.setLength(0); // 仅首块清空旧文件，避免每块都改文件长度元数据
                raf.seek(offset);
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
            return json("{\"ok\":true,\"offset\":" + offset + ",\"got\":" + got + "}");
        } catch (Exception e) {
            Log.e(TAG, "upload-chunk error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        } finally {
            if (raf != null) { try { raf.close(); } catch (Exception ignore) {} }
        }
    }

    private Response handleDownload(String uri) {
        try {
            String name = safeName(URLDecoder.decode(uri.substring("/api/download/".length()), "UTF-8"));
            File file = new File(uploadDir, name);
            if (!file.isFile()) {
                return json("{\"ok\":false,\"msg\":\"文件不存在\"}", Response.Status.NOT_FOUND);
            }
            FileInputStream fis = new FileInputStream(file);
            return newFixedLengthResponse(Response.Status.OK, "application/octet-stream", fis, file.length());
        } catch (Exception e) {
            return json("{\"ok\":false,\"msg\":\"下载失败\"}", Response.Status.NOT_FOUND);
        }
    }

    /** 读取投影仪剪贴板（切主线程 + 同步等待） */
    private Response handleClipboardGet() {
        final String[] result = new String[]{""};
        final Object lock = new Object();
        new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        context.getSystemService(Context.CLIPBOARD_SERVICE);
                android.content.ClipData clip = cm != null ? cm.getPrimaryClip() : null;
                if (clip != null && clip.getItemCount() > 0) {
                    CharSequence cs = clip.getItemAt(0).getText();
                    result[0] = cs == null ? "" : cs.toString();
                }
            } catch (Exception e) { result[0] = ""; }
            synchronized (lock) { lock.notify(); }
        });
        try { synchronized (lock) { lock.wait(2000); } } catch (InterruptedException ignored) {}
        return json("{\"ok\":true,\"text\":" + quote(result[0]) + "}");
    }

    /** 写入投影仪剪贴板（切主线程） */
    private Response handleClipboardSet(IHTTPSession session) {
        try {
            String text = session.getParms().get("text");
            if (text == null) text = "";
            final String finalText = text;
            final boolean[] done = new boolean[]{false};
            final Object lock = new Object();
            new android.os.Handler(android.os.Looper.getMainLooper()).post(() -> {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager)
                            context.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null) {
                        cm.setPrimaryClip(android.content.ClipData.newPlainText("投影仪助手", finalText));
                        done[0] = true;
                    }
                } catch (Exception e) { done[0] = false; }
                synchronized (lock) { lock.notify(); }
            });
            try { synchronized (lock) { lock.wait(2000); } } catch (InterruptedException ignored) {}
            return json("{\"ok\":" + done[0] + "}");
        } catch (Exception e) {
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    /** 返回某个 ROM 的同名封面图（按游戏名在两个目录里找） */
    private Response handleCover(IHTTPSession session) {
        try {
            String name = safeName(session.getParms().get("name"));
            if (name == null || name.isEmpty()) {
                return json("{\"ok\":false}", Response.Status.NOT_FOUND);
            }
            List<GameInfo> games = scanGames(context, romDir, uploadDir);
            for (GameInfo g : games) {
                if (g.name.equals(name) && g.cover != null) {
                    File cover = new File(g.cover);
                    String mime = "image/png";
                    String low = g.cover.toLowerCase();
                    if (low.endsWith(".jpg") || low.endsWith(".jpeg")) mime = "image/jpeg";
                    else if (low.endsWith(".webp")) mime = "image/webp";
                    FileInputStream fis = new FileInputStream(cover);
                    return newFixedLengthResponse(Response.Status.OK, mime, fis, cover.length());
                }
            }
            return json("{\"ok\":false}", Response.Status.NOT_FOUND);
        } catch (Exception e) {
            return json("{\"ok\":false}", Response.Status.NOT_FOUND);
        }
    }

    private static volatile byte[] blackJpeg = null;

    /** 运行时生成一张 240x160 黑色 WebP 作为无画面时的占位图，避免硬编码字节数组。 */
    private byte[] blackPlaceholder() {
        if (blackJpeg != null) return blackJpeg;
        try {
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    240, 160, android.graphics.Bitmap.Config.ARGB_8888);
            bmp.eraseColor(0xFF000000);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, bos);
            bmp.recycle();
            blackJpeg = bos.toByteArray();
            return blackJpeg;
        } catch (Exception e) {
            return new byte[0];
        }
    }

    /** 手机屏幕镜像：返回模拟器最新一帧的 WebP（更小更快）。无帧时返回黑色占位图。 */
    private Response handleFrame() {
        FrameCache.noteFrameRequest();
        byte[] png = FrameCache.getLatestJpeg();
        if (png != null && png.length > 0 && FrameCache.isRunning()) {
            Response r = newFixedLengthResponse(Response.Status.OK, "image/jpeg",
                    new ByteArrayInputStream(png), png.length);
            r.addHeader("Cache-Control", "no-store, no-cache, must-revalidate");
            return r;
        }
        byte[] black = blackPlaceholder();
        Response r = newFixedLengthResponse(Response.Status.OK, "image/jpeg",
                new ByteArrayInputStream(black), black.length);
        r.addHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        return r;
    }

    /** MJPEG 长连接推流：一次连接持续推送 multipart 帧，手机端 <img> 原生解析，
     *  无逐帧 HTTP 往返开销，帧率只受编码速度限制。浏览器断开时 read 返回 -1 自动结束。 */
    private Response handleStream() {
        Response r = newChunkedResponse(Response.Status.OK,
                "multipart/x-mixed-replace;boundary=FRAME", new MjpegStream());
        r.addHeader("Cache-Control", "no-store, no-cache, must-revalidate");
        return r;
    }

    /** 持续产出 --FRAME multipart 块的输入流：有新帧就推新帧，无帧推黑图占位保持连接。 */
    private static final class MjpegStream extends InputStream {
        private static final byte[] BOUNDARY =
                "--FRAME\r\nContent-Type: image/jpeg\r\nContent-Length: ".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] HEAD_END = "\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
        private static final byte[] FRAME_END = "\r\n".getBytes(StandardCharsets.US_ASCII);

        private byte[] chunk = new byte[0];
        private int pos = 0;
        private long lastVersion = -1;
        private byte[] lastFrame = null;   // 缓存最后一帧真实画面，无新帧时复用，避免闪烁
        private long lastSent = 0;

        @Override
        public int read() {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n < 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) {
            while (pos >= chunk.length) {
                if (!nextChunk()) return -1;
            }
            int n = Math.min(len, chunk.length - pos);
            System.arraycopy(chunk, pos, b, off, n);
            pos += n;
            return n;
        }

        private boolean nextChunk() {
            FrameCache.noteFrameRequest(); // 保持编码器活跃
            long ver = FrameCache.getEncodedVersion();
            byte[] frame = null;
            if (ver != lastVersion) {
                byte[] latest = FrameCache.getLatestJpeg();
                if (latest != null && latest.length > 0) {
                    frame = latest;
                    lastVersion = ver;
                    lastFrame = latest;
                }
            }
            if (frame == null) {
                // 没有新帧：复用上一帧真实画面（保持浏览器显示稳定，不闪白屏）。
                // 若还没有任何真实帧（模拟器未启动），才推一次黑图占位。
                if (lastFrame != null) {
                    frame = lastFrame;
                } else {
                    frame = blackFrame();
                }
                // 无新帧时短轮询等待下一帧；间隔随目标帧率动态调整，避免高帧率被拖慢
                int waitMs = Math.max(4, 500 / FrameCache.getTargetFps());
                try { Thread.sleep(waitMs); } catch (InterruptedException e) { return false; }
            }
            byte[] len = Integer.toString(frame.length).getBytes(StandardCharsets.US_ASCII);
            chunk = new byte[BOUNDARY.length + len.length + HEAD_END.length + frame.length + FRAME_END.length];
            int o = 0;
            System.arraycopy(BOUNDARY, 0, chunk, o, BOUNDARY.length); o += BOUNDARY.length;
            System.arraycopy(len, 0, chunk, o, len.length); o += len.length;
            System.arraycopy(HEAD_END, 0, chunk, o, HEAD_END.length); o += HEAD_END.length;
            System.arraycopy(frame, 0, chunk, o, frame.length); o += frame.length;
            System.arraycopy(FRAME_END, 0, chunk, o, FRAME_END.length);
            pos = 0;
            return true;
        }

        private static byte[] blackFrame() {
            // 1x1 WebP 占位（解码为黑），避免无帧时浏览器报错；真正画面由新帧覆盖
            return BLACK_WEBP;
        }

        private static final byte[] BLACK_WEBP = buildBlack();

        private static byte[] buildBlack() {
            try {
                android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                        8, 8, android.graphics.Bitmap.Config.ARGB_8888);
                bmp.eraseColor(0xFF000000);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, bos);
                bmp.recycle();
                return bos.toByteArray();
            } catch (Throwable t) {
                return new byte[0];
            }
        }
    }

    private Response handleDelete(String uri) {
        try {
            String name = safeName(URLDecoder.decode(uri.substring("/api/files/".length()), "UTF-8"));
            File file = new File(uploadDir, name);
            if (file.isFile() && file.delete()) {
                return json("{\"ok\":true}");
            }
            return json("{\"ok\":false,\"msg\":\"删除失败\"}");
        } catch (Exception e) {
            return json("{\"ok\":false,\"msg\":\"删除失败\"}");
        }
    }

    private Response handleInstall(String uri) {
        try {
            String name = safeName(URLDecoder.decode(uri.substring("/api/install/".length()), "UTF-8"));
            File file = new File(uploadDir, name);
            if (!file.isFile()) {
                return json("{\"ok\":false,\"msg\":\"文件不存在\"}");
            }
            if (!name.toLowerCase().endsWith(".apk")) {
                return json("{\"ok\":false,\"msg\":\"仅支持安装 APK 文件\"}");
            }
            Uri apkUri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                apkUri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", file);
            } else {
                apkUri = Uri.fromFile(file);
            }
            Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.getPackageManager().canRequestPackageInstalls()) {
                return json("{\"ok\":false,\"msg\":\"请先允许安装未知应用权限\"}");
            }
            context.startActivity(intent);
            return json("{\"ok\":true,\"msg\":\"已调起安装\"}");
        } catch (Exception e) {
            Log.e(TAG, "install error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    private Response handleUninstall(String uri) {
        try {
            String pkg = URLDecoder.decode(uri.substring("/api/uninstall/".length()), "UTF-8").trim();
            Intent intent = new Intent(Intent.ACTION_UNINSTALL_PACKAGE);
            intent.setData(Uri.parse("package:" + pkg));
            intent.putExtra(Intent.EXTRA_RETURN_RESULT, false);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return json("{\"ok\":true}");
        } catch (Exception e) {
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    private String infoJson() {
        String ip = NetUtils.getLocalIp(context);
        String url = "http://" + ip + ":8899";
        String qr = qrDataUrl(url);
        File filesDir = uploadDir;
        StatFs stat = new StatFs(filesDir.getPath());
        long total, avail;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR2) {
            total = stat.getTotalBytes();
            avail = stat.getAvailableBytes();
        } else {
            total = (long) stat.getBlockCount() * stat.getBlockSize();
            avail = (long) stat.getAvailableBlocks() * stat.getBlockSize();
        }
        String ver = "3.3";
        try {
            ver = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception ignore) {}
        StringBuilder zd = new StringBuilder("[");
        File[] rl = romDir.listFiles();
        File[] ul = uploadDir.listFiles();
        zd.append(quote("扫描目录: " + romDir.getAbsolutePath() + " (可列出=" + (rl != null)
                + ", 文件数=" + (rl == null ? -1 : rl.length) + ") | "
                + uploadDir.getAbsolutePath() + " (可列出=" + (ul != null)
                + ", 文件数=" + (ul == null ? -1 : ul.length) + ")"));
        int zn = 0;
        for (File dir : new File[]{romDir, uploadDir}) {
            File[] list = dir.listFiles();
            if (list == null) continue;
            for (File f : list) {
                if (zn >= 12) break;
                if (!f.isFile() || !f.getName().toLowerCase().endsWith(".zip")) continue;
                String d;
                try { d = RomZip.diagnose(f); } catch (Throwable t) { d = f.getName() + " 诊断异常:" + t; }
                zd.append(",").append(quote(d));
                zn++;
            }
        }
        zd.append("]");
        return "{\"version\":" + quote("v" + ver)
                + ",\"device\":" + quote(deviceName)
                + ",\"ip\":" + quote(ip)
                + ",\"port\":8899"
                + ",\"url\":" + quote(url)
                + ",\"qrcode\":" + (qr == null ? "null" : quote(qr))
                + ",\"android\":true"
                + ",\"platform\":\"Android\""
                + ",\"zipDiag\":" + zd
                + ",\"storage\":{\"total\":" + quote(humanSize(total))
                + ",\"used\":" + quote(humanSize(total - avail))
                + ",\"free\":" + quote(humanSize(avail)) + "}}";
    }

    private String filesJson() {
        StringBuilder sb = new StringBuilder("[");
        File[] list = uploadDir.listFiles();
        if (list != null) {
            java.util.Arrays.sort(list, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            boolean first = true;
            SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
            for (File f : list) {
                if (!f.isFile()) continue;
                if (!first) sb.append(",");
                first = false;
                sb.append("{\"name\":").append(quote(f.getName()))
                        .append(",\"size\":").append(quote(humanSize(f.length())))
                        .append(",\"mtime\":").append(quote(sdf.format(new Date(f.lastModified()))))
                        .append(",\"is_apk\":").append(f.getName().toLowerCase().endsWith(".apk"))
                        .append(",\"icon\":").append(quote(fileIcon(f.getName())))
                        .append("}");
            }
        }
        sb.append("]");
        return sb.toString();
    }

    private String appsJson() {
        StringBuilder sb = new StringBuilder("[");
        try {
            PackageManager pm = context.getPackageManager();
            List<PackageInfo> packages = pm.getInstalledPackages(0);
            boolean first = true;
            for (PackageInfo pi : packages) {
                ApplicationInfo app = pi.applicationInfo;
                if (app == null) continue;
                boolean isSystem = (app.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                if (isSystem) continue;
                if (!first) sb.append(",");
                first = false;
                CharSequence labelSeq = pm.getApplicationLabel(app);
                String label = labelSeq == null ? pi.packageName : labelSeq.toString();
                sb.append("{\"package\":").append(quote(pi.packageName))
                  .append(",\"label\":").append(quote(label)).append("}");
            }
        } catch (Exception e) {
            Log.e(TAG, "apps error", e);
        }
        sb.append("]");
        return sb.toString();
    }

    /** 列出 GBA 游戏 ROM（.gba/.gb/.gbc/.zip/.7z）：两处都扫、同名去重、最近游玩优先 */
    private String gamesJson() {
        StringBuilder sb = new StringBuilder("[");
        SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        List<GameInfo> games = scanGames(context, romDir, uploadDir);
        boolean first = true;
        for (GameInfo g : games) {
            if (!first) sb.append(",");
            first = false;
            String plat = g.platform != null ? g.platform : platformOfFile(new File(g.path));
            String platLabel = "n64".equals(plat) ? "N64" : "psp".equals(plat) ? "PSP"
                    : "ps1".equals(plat) ? "PS1" : "GBA";
            sb.append("{\"name\":").append(quote(g.name))
                    .append(",\"title\":").append(quote(g.title))
                    .append(",\"platform\":").append(quote(platLabel))
                    .append(",\"size\":").append(quote(humanSize(g.size)))
                    .append(",\"mtime\":").append(quote(sdf.format(new Date(g.mtime))))
                    .append(",\"played\":").append(g.played)
                    .append(",\"cover\":").append(g.cover != null)
                    .append("}");
        }
        sb.append("]");
        return sb.toString();
    }

    /** 用 My Boy 模拟器打开指定 ROM */
    private Response handlePlay(String uri) {
        try {
            String name = safeName(URLDecoder.decode(uri.substring("/api/play/".length()), "UTF-8"));
            File rom = new File(romDir, name);
            if (!rom.isFile()) rom = new File(uploadDir, name);
            if (!rom.isFile()) {
                return json("{\"ok\":false,\"msg\":\"游戏文件不存在\"}");
            }
            if (!isMyBoyInstalled()) {
                return json("{\"ok\":false,\"msg\":\"未检测到 My Boy 模拟器，请先在投影仪上安装\"}");
            }
            Uri romUri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                romUri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", rom);
            } else {
                romUri = Uri.fromFile(rom);
            }
            Intent intent = new Intent(Intent.ACTION_VIEW);
            intent.setClassName(MYBOY_PKG, "com.fastemulator.gba.EmulatorActivity");
            intent.setDataAndType(romUri, "application/x-gba-rom");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return json("{\"ok\":true,\"msg\":\"已调起 My Boy\"}");
        } catch (Exception e) {
            Log.e(TAG, "play error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    /** 用内置 mGBA 模拟器打开 ROM（无需安装任何外部模拟器） */
    private Response handlePlayNative(String uri) {
        try {
            String name = safeName(URLDecoder.decode(uri.substring("/api/play-native/".length()), "UTF-8"));
            File rom = new File(romDir, name);
            if (!rom.isFile()) rom = new File(uploadDir, name);
            if (!rom.isFile()) {
                return json("{\"ok\":false,\"msg\":\"游戏文件不存在\"}");
            }
            markPlayed(context, name);
            Intent intent = new Intent(context, EmulatorActivity.class);
            intent.putExtra("rom", rom.getAbsolutePath());
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return json("{\"ok\":true,\"msg\":\"已启动内置模拟器\"}");
        } catch (Exception e) {
            Log.e(TAG, "play-native error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    /** 打开 My Boy 的指定设置页：bluetooth=手柄配对, keymap=按键映射, main=主界面 */
    /**
     * 手机手柄按键：接收前端发来的 GBA 按键位 mask（整数），刷新 native 手机按键路。
     * - keys=N  设置手机按键 mask（0 表示全部松开）
     * - 无 keys 或 clear=1 时清除
     * native 层会与物理按键 OR 合并，并有 1.2s 超时自动松开保护。
     */
    private Response handlePad(IHTTPSession session) {
        try {
            String clear = session.getParms().get("clear");
            if (clear != null && !"0".equals(clear)) {
                MgbaCore.nativeClearPhoneKeys();
                EmuRenderer.reportPhoneKeys(0);
                return json("{\"ok\":true,\"keys\":0}");
            }
            String ks = session.getParms().get("keys");
            int mask = 0;
            if (ks != null) {
                try { mask = Integer.parseInt(ks.trim()); } catch (NumberFormatException ignore) {}
                if (mask < 0) mask = 0;
                MgbaCore.nativeSetPhoneKeys(mask);
                EmuRenderer.reportPhoneKeys(mask);
            }
            // 触摸（旧 NDS 用，N64 无触摸屏；保留参数兼容）
            String tsx = session.getParms().get("tx");
            String tsy = session.getParms().get("ty");
            String tsp = session.getParms().get("tp");
            if (tsx != null && tsy != null) {
                int tx = 0, ty = 0;
                try { tx = Integer.parseInt(tsx.trim()); } catch (Exception ignore) {}
                try { ty = Integer.parseInt(tsy.trim()); } catch (Exception ignore) {}
                boolean pressed = tsp != null && !"0".equals(tsp);
                MgbaCore.nativeSetTouch(tx, ty, pressed);
            }
            return json("{\"ok\":true,\"keys\":" + mask + "}");
        } catch (Exception e) {
            Log.e(TAG, "pad error", e);
            return json("{\"ok\":false,\"msg\":\"pad error\"}");
        }
    }

    /** 手机端设置模拟倍速：POST /api/emulator/speed?value=1|2|4|8|16 */
    private Response handleSpeed(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) {
                return json("{\"ok\":false,\"speed\":" + EmuRenderer.getSpeedGlobal() + ",\"msg\":\"缺少 value\"}");
            }
            int v;
            try { v = Integer.parseInt(vs.trim()); }
            catch (NumberFormatException e) { return json("{\"ok\":false,\"msg\":\"无效数值\"}"); }
            int actual = EmuRenderer.setSpeedGlobal(v);
            // 持久化到 SharedPreferences，重开游戏仍生效
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putInt("speed", actual).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"speed\":" + actual + "}");
        } catch (Exception e) {
            Log.e(TAG, "speed error", e);
            return json("{\"ok\":false,\"msg\":\"speed error\"}");
        }
    }

    /** 手机端设置推流帧率：POST /api/emulator/fps?value=15|20|25|30|45|60|90|120 */
    private Response handleFps(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) {
                return json("{\"ok\":false,\"fps\":" + FrameCache.getTargetFps() + ",\"msg\":\"缺少 value\"}");
            }
            int v;
            try { v = Integer.parseInt(vs.trim()); }
            catch (NumberFormatException e) { return json("{\"ok\":false,\"msg\":\"无效数值\"}"); }
            FrameCache.setTargetFps(v);
            int actual = FrameCache.getTargetFps();
            // 持久化到 SharedPreferences，重开仍生效
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putInt("fps", actual).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"fps\":" + actual + "}");
        } catch (Exception e) {
            Log.e(TAG, "fps error", e);
            return json("{\"ok\":false,\"msg\":\"fps error\"}");
        }
    }

    /** 手机端设置 PSP 性能档：POST /api/emulator/perf?value=0|1|2（0流畅 1均衡 2画质） */
    private Response handlePerf(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) {
                return json("{\"ok\":false,\"perf\":" + MgbaCore.nativeGetPerfMode() + ",\"msg\":\"缺少 value\"}");
            }
            int v;
            try { v = Integer.parseInt(vs.trim()); }
            catch (NumberFormatException e) { return json("{\"ok\":false,\"msg\":\"无效数值\"}"); }
            if (v < 0) v = 0;
            if (v > 2) v = 2;
            MgbaCore.nativeSetPerfMode(v);
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putInt("pspPerf", v).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"perf\":" + v + ",\"msg\":\"下次进入 PSP 游戏生效\"}");
        } catch (Exception e) {
            Log.e(TAG, "perf error", e);
            return json("{\"ok\":false,\"msg\":\"perf error\"}");
        }
    }

    /** 手机端设置 PSP 渲染后端：POST /api/emulator/hw?value=0|1（1=GLES硬件 0=软件兼容） */
    private Response handleHwRender(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) {
                return json("{\"ok\":false,\"hw\":" + MgbaCore.nativeGetHwRender() + ",\"msg\":\"缺少 value\"}");
            }
            int v = Integer.parseInt(vs.trim());
            MgbaCore.nativeSetHwRender(v);
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putBoolean("pspHw", v != 0).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"hw\":" + v + ",\"msg\":\"下次进入 PSP 游戏生效\"}");
        } catch (Exception e) {
            Log.e(TAG, "hw error", e);
            return json("{\"ok\":false,\"msg\":\"hw error\"}");
        }
    }

    /** 当前游戏的存档目录：getExternalFilesDir/states/ */
    private File stateDir() {
        File base = context.getExternalFilesDir(null);
        return new File(base, "states");
    }

    /** 当前游戏 baseName（EmulatorActivity 启动游戏时写入） */
    private String curBase() {
        try {
            android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
            return sp.getString("curBase", "");
        } catch (Exception e) { return ""; }
    }

    private File slotFile(int slot) {
        String base = curBase();
        if (base == null || base.isEmpty()) return null;
        return new File(stateDir(), base + "_s" + slot + ".ss");
    }

    /** 查询 3 个存档槽位状态，供手机端存档面板显示 */
    private Response handleSlots() {
        try {
            StringBuilder sb = new StringBuilder("{\"ok\":true,\"slots\":[");
            for (int i = 1; i <= 3; i++) {
                if (i > 1) sb.append(",");
                File f = slotFile(i);
                boolean exists = f != null && f.isFile();
                String time = "";
                if (exists) {
                    long m = f.lastModified();
                    time = new java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
                            .format(new java.util.Date(m));
                }
                sb.append("{\"slot\":").append(i).append(",\"exists\":").append(exists)
                        .append(",\"time\":\"").append(time).append("\"}");
            }
            sb.append("]}");
            return json(sb.toString());
        } catch (Exception e) {
            Log.e(TAG, "slots error", e);
            return json("{\"ok\":false,\"slots\":[]}");
        }
    }

    /** 手机端存档/读档：POST /api/emulator/save|load?slot=1|2|3 */
    private Response handleSaveLoad(IHTTPSession session, boolean save) {
        try {
            String ss = session.getParms().get("slot");
            int slot = 1;
            try { if (ss != null) slot = Integer.parseInt(ss.trim()); } catch (Exception ignore) {}
            if (slot < 1 || slot > 3) slot = 1;
            if (!FrameCache.isRunning()) {
                return json("{\"ok\":false,\"msg\":\"游戏未在运行\"}");
            }
            File f = slotFile(slot);
            if (f == null) {
                return json("{\"ok\":false,\"msg\":\"未检测到当前游戏，请先在投影仪上开始游戏\"}");
            }
            if (!save && !f.isFile()) {
                return json("{\"ok\":false,\"msg\":\"存档位 " + slot + " 还没有存档\"}");
            }
            // GPU 直出（GBA/PSP/N64 硬件渲染）时手机未看画面就不会刷新 FrameCache，
            // 不能再用 FrameCache.isRunning() 判断，否则会误报「游戏未在运行」。
            if (!EmuRenderer.isActive()) {
                return json("{\"ok\":false,\"msg\":\"游戏未在运行\"}");
            }
            // PSP 硬件直出下 libretro 即时存档不可用（读档会触发核心空指针崩溃），
            // 明确提示改用游戏内记忆棒存档，避免手机端误以为点击没反应。
            if ("psp".equals(context.getSharedPreferences("emu", 0).getString("curPlatform", "gba"))) {
                return json("{\"ok\":false,\"msg\":\"PSP 请使用游戏内记忆棒存档（即时存档已停用）\"}");
            }
            // 投递到渲染线程串行执行，避免与 nativeRunFrame 并发导致 core 损坏卡死；
            // N64 整机状态约 17MB，弱 CPU 上序列化耗时可能超过 3 秒，这里放宽到 8 秒。
            boolean ok = EmuRenderer.submitSaveLoad(f.getAbsolutePath(), save, 8000L);
            String msg = save ? (ok ? "已存档到槽位 " + slot : "存档失败")
                              : (ok ? "已读取槽位 " + slot : "读档失败");
            return json("{\"ok\":" + ok + ",\"slot\":" + slot + ",\"msg\":\"" + msg + "\"}");
        } catch (Exception e) {
            Log.e(TAG, (save ? "save" : "load") + " error", e);
            return json("{\"ok\":false,\"msg\":\"操作失败\"}");
        }
    }

    /** 手机遥控器：POST /api/remote/{key} 或 /api/remote/volume?value=N */
    private Response handleRemote(String uri, IHTTPSession session) {
        try {
            String key = uri.substring("/api/remote/".length()).trim();
            boolean ok = false;
            switch (key) {
                case "home":      ok = RemoteService.home(); break;
                case "back":      ok = RemoteService.back(); break;
                case "recents":   ok = RemoteService.recents(); break;
                case "notifications": ok = RemoteService.notifications(); break;
                case "quicksettings": ok = RemoteService.quickSettings(); break;
                case "power":     ok = RemoteService.powerDialog(); break;
                case "lock":      ok = RemoteService.lockScreen(); break;
                case "volup":     ok = RemoteService.volumeUp(context); break;
                case "voldown":   ok = RemoteService.volumeDown(context); break;
                case "mute":      ok = RemoteService.volumeMute(context); break;
                case "playpause": ok = RemoteService.playPause(context); break;
                case "next":      ok = RemoteService.mediaNext(context); break;
                case "prev":      ok = RemoteService.mediaPrev(context); break;
                case "volume": {
                    String vs = session.getParms().get("value");
                    try { ok = RemoteService.setVolume(context, Integer.parseInt(vs)); }
                    catch (Exception e) { ok = false; }
                    break;
                }
                default:
                    return json("{\"ok\":false,\"msg\":\"未知按键\"}");
            }
            // 音量/静音/媒体键无需无障碍； homes/recents/power 等系统键失败时提示开启无障碍
            boolean noA11y = key.startsWith("vol") || key.equals("mute")
                    || key.equals("playpause") || key.equals("next") || key.equals("prev")
                    || key.equals("volume");
            if (!ok && !noA11y) {
                return json("{\"ok\":false,\"msg\":\"无障碍服务未开启，请先在投影仪上开启\"}");
            }
            return json("{\"ok\":" + ok + ",\"key\":\"" + key + "\"}");
        } catch (Exception e) {
            Log.e(TAG, "remote error", e);
            return json("{\"ok\":false,\"msg\":\"遥控失败\"}");
        }
    }

    private Response handleSharp(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) {
                return json("{\"ok\":false,\"sharp\":" + EmuRenderer.getSharpGlobal() + ",\"msg\":\"缺少 value\"}");
            }
            int v;
            try { v = Integer.parseInt(vs.trim()); }
            catch (NumberFormatException e) { return json("{\"ok\":false,\"msg\":\"无效数值\"}"); }
            int actual = EmuRenderer.setSharpGlobal(v);
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putInt("sharp", actual).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"sharp\":" + actual + "}");
        } catch (Exception e) {
            Log.e(TAG, "sharp error", e);
            return json("{\"ok\":false,\"msg\":\"sharp error\"}");
        }
    }

    /** 手机端设置基础画质模式：POST /api/emulator/filter?value=0|1|2 （0清晰像素/1怀旧/2平滑，默认0） */
    private Response handleFilter(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) {
                return json("{\"ok\":false,\"filter\":" + EmuRenderer.getFilterGlobal() + ",\"msg\":\"缺少 value\"}");
            }
            int v;
            try { v = Integer.parseInt(vs.trim()); }
            catch (NumberFormatException e) { return json("{\"ok\":false,\"msg\":\"无效数值\"}"); }
            int actual = EmuRenderer.setFilterGlobal(v);
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putInt("filter", actual).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"filter\":" + actual + "}");
        } catch (Exception e) {
            Log.e(TAG, "filter error", e);
            return json("{\"ok\":false,\"msg\":\"filter error\"}");
        }
    }

    private Response handleCrt(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) return json("{\"ok\":false,\"crt\":" + EmuRenderer.getCrtGlobal() + ",\"msg\":\"缺少 value\"}");
            int v;
            try { v = Integer.parseInt(vs.trim()); }
            catch (NumberFormatException e) { return json("{\"ok\":false,\"msg\":\"无效数值\"}"); }
            int actual = EmuRenderer.setCrtGlobal(v);
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putInt("crt", actual).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"crt\":" + actual + "}");
        } catch (Exception e) {
            Log.e(TAG, "crt error", e);
            return json("{\"ok\":false,\"msg\":\"crt error\"}");
        }
    }

    private Response handleRotate(IHTTPSession session) {
        try {
            String vs = session.getParms().get("value");
            if (vs == null) return json("{\"ok\":false,\"rotation\":" + EmuRenderer.getRotationGlobal() + ",\"msg\":\"缺少 value\"}");
            int v;
            try { v = Integer.parseInt(vs.trim()); }
            catch (NumberFormatException e) { return json("{\"ok\":false,\"msg\":\"无效数值\"}"); }
            int actual = EmuRenderer.setRotationGlobal(v);
            try {
                android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
                sp.edit().putInt("rotation", actual).apply();
            } catch (Exception ignore) {}
            return json("{\"ok\":true,\"rotation\":" + actual + "}");
        } catch (Exception e) {
            Log.e(TAG, "rotate error", e);
            return json("{\"ok\":false,\"msg\":\"rotate error\"}");
        }
    }

    /** N64 选项（排查用，也供网页/脚本设置）：GET 查看，POST 改 dynarec/threaded/lowres（0/1） */
    private Response handleN64Opt(IHTTPSession session) {
        try {
            android.content.SharedPreferences sp = context.getSharedPreferences("emu", android.content.Context.MODE_PRIVATE);
            boolean changed = false;
            String v;
            if ((v = session.getParms().get("dynarec")) != null) {
                boolean b = "1".equals(v) || "true".equalsIgnoreCase(v);
                sp.edit().putBoolean("n64Dynarec", b).apply();
                MgbaCore.nativeSetN64Cpu(b);
                changed = true;
            }
            if ((v = session.getParms().get("threaded")) != null) {
                boolean b = "1".equals(v) || "true".equalsIgnoreCase(v);
                sp.edit().putBoolean("n64Threaded", b).apply();
                MgbaCore.nativeSetN64Threaded(b);
                changed = true;
            }
            if ((v = session.getParms().get("lowres")) != null) {
                boolean b = "1".equals(v) || "true".equalsIgnoreCase(v);
                sp.edit().putBoolean("n64LowRes", b).apply();
                MgbaCore.nativeSetN64LowRes(b);
                changed = true;
            }
            return json("{\"ok\":true,\"changed\":" + changed
                    + ",\"dynarec\":" + sp.getBoolean("n64Dynarec", true)
                    + ",\"threaded\":" + sp.getBoolean("n64Threaded", false)
                    + ",\"lowres\":" + sp.getBoolean("n64LowRes", false) + "}");
        } catch (Exception e) {
            Log.e(TAG, "n64opt error", e);
            return json("{\"ok\":false,\"msg\":" + quote("n64opt error: " + e.getMessage()) + "}");
        }
    }

    private Response handleOpenSettings(IHTTPSession session) {
        try {
            String which = session.getParms().get("which");
            if (!isMyBoyInstalled()) {
                return json("{\"ok\":false,\"msg\":\"未检测到 My Boy 模拟器\"}");
            }
            String activity;
            if ("bluetooth".equals(which)) {
                activity = "com.fastemulator.gba.BluetoothDeviceListActivity";
            } else if ("keymap".equals(which)) {
                activity = "com.fastemulator.gba.settings.KeyMappingsActivity";
            } else if ("settings".equals(which)) {
                activity = "com.fastemulator.gba.settings.EmulatorSettings";
            } else {
                activity = "com.fastemulator.gba.RomListActivity";
            }
            Intent intent = new Intent();
            intent.setClassName(MYBOY_PKG, activity);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return json("{\"ok\":true,\"msg\":\"已打开设置\"}");
        } catch (Exception e) {
            Log.e(TAG, "open settings error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    private boolean isMyBoyInstalled() {
        try {
            context.getPackageManager().getPackageInfo(MYBOY_PKG, 0);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private String emulatorStatusJson() {
        boolean installed = isMyBoyInstalled();
        String diag;
        try { diag = MgbaCore.nativeDiag(); } catch (Throwable t) { diag = "n/a"; }
        try { diag = diag + " " + EmuRenderer.getPreviewDiag(); } catch (Throwable ignore) {}
        String plat = context.getSharedPreferences("emu", 0).getString("curPlatform", "gba");
        String abi = (Build.SUPPORTED_ABIS != null && Build.SUPPORTED_ABIS.length > 0)
                ? Build.SUPPORTED_ABIS[0] : "unknown";
        String lastErr;
        try { lastErr = MgbaCore.nativeLastError(); } catch (Throwable t) { lastErr = ""; }
        String crash = "";
        try {
            File cf = new File(context.getExternalFilesDir(null), "ppsspp/.psp_crash.log");
            if (cf.isFile()) {
                byte[] b = new byte[(int) Math.min(cf.length(), 14000)];
                java.io.FileInputStream fis = new java.io.FileInputStream(cf);
                int n = fis.read(b);
                fis.close();
                if (n > 0) crash = new String(b, 0, n, "UTF-8").trim();
            }
        } catch (Throwable ignored) {}
        String stderr = "";
        try {
            File ef = new File(context.getExternalFilesDir(null), "ppsspp/.psp_core.err");
            if (ef.isFile() && ef.length() > 0) {
                long len = ef.length();
                int cap = 1200;
                byte[] b = new byte[(int) Math.min(len, cap)];
                java.io.FileInputStream fis = new java.io.FileInputStream(ef);
                if (len > cap) fis.skip(len - cap);
                int n = fis.read(b);
                fis.close();
                if (n > 0) stderr = new String(b, 0, n, "UTF-8").trim();
            }
        } catch (Throwable ignored) {}
        String logcat = "";
        try { logcat = logcatTail(); } catch (Throwable t) { logcat = ""; }
        String corelog = "";
        try {
            File lf = new File(context.getExternalFilesDir(null), "ppsspp/.psp_core.log");
            if (lf.isFile() && lf.length() > 0) {
                long len = lf.length();
                int cap = 1600;
                byte[] b = new byte[(int) Math.min(len, cap)];
                java.io.FileInputStream fis = new java.io.FileInputStream(lf);
                if (len > cap) fis.skip(len - cap);
                int n = fis.read(b);
                fis.close();
                if (n > 0) corelog = new String(b, 0, n, "UTF-8").trim();
            }
        } catch (Throwable ignored) {}
        int hwKeys = 0;
        try { hwKeys = MgbaCore.nativeGetHwKeys(); } catch (Throwable ignore) {}
        String hwLast = "";
        int hwLastBit = 0;
        String hwRaw = "";
        boolean gameOn = false;
        try {
            long nowMs = System.currentTimeMillis();
            long hwAt = EmulatorActivity.getHwLastAt();
            if (hwAt > 0 && nowMs - hwAt < 5000) {
                hwLast = EmulatorActivity.getHwLast();
                hwLastBit = EmulatorActivity.getHwLastBit();
            }
            long rawAt = EmulatorActivity.getHwRawAt();
            if (rawAt > 0 && nowMs - rawAt < 5000) hwRaw = EmulatorActivity.getHwRaw();
            gameOn = EmulatorActivity.isGameOn();
        } catch (Throwable ignore) {}
        return "{\"installed\":" + installed
                + ",\"package\":" + quote(MYBOY_PKG)
                + ",\"romDir\":" + quote(romDir.getAbsolutePath())
                + ",\"platform\":" + quote(plat)
                + ",\"abi\":" + quote(abi)
                + ",\"lastError\":" + quote(lastErr)
                + ",\"diag\":" + quote(diag)
                + ",\"fps\":" + EmuRenderer.getActualFps()
                + ",\"keys\":" + EmuRenderer.getLastPhoneKeys()
                + ",\"hwkeys\":" + hwKeys
                + ",\"hwlast\":" + quote(hwLast)
                + ",\"hwlastBit\":" + hwLastBit
                + ",\"hwraw\":" + quote(hwRaw)
                + ",\"gameOn\":" + gameOn
                + ",\"crash\":" + quote(crash)
                + ",\"stderr\":" + quote(stderr)
                + ",\"logcat\":" + quote(logcat)
                + ",\"corelog\":" + quote(corelog) + "}";
    }

    /** 读 logcat 中本应用相关的崩溃/渲染日志（Android 8 起未授权应用只能读自己 uid 的日志），只取尾部 */
    private String logcatTail() {
        StringBuilder all = new StringBuilder();
        Process p = null;
        try {
            p = new ProcessBuilder("/system/bin/logcat", "-d", "-t", "800", "-v", "time", "-s",
                    "GLideN64:V", "libc:F", "DEBUG:F", "AndroidRuntime:E",
                    "mgba_jni:V", "libretro_bridge:V", "AssistantServer:V")
                    .redirectErrorStream(true).start();
            java.io.InputStream in = p.getInputStream();
            byte[] buf = new byte[8192];
            int n;
            int guard = 0;
            while ((n = in.read(buf)) > 0 && guard < 40) {
                all.append(new String(buf, 0, n, "UTF-8"));
                guard++;
            }
            in.close();
            p.destroy();
        } catch (Throwable t) {
            return "logcat 不可用: " + t.getClass().getSimpleName() + ": " + t.getMessage();
        }
        String s = all.toString();
        if (s.length() > 3500) s = s.substring(s.length() - 3500);
        return s.trim();
    }

    /** 检测已连接的蓝牙/USB 手柄（InputDevice 方式） */
    private String gamepadJson() {
        StringBuilder sb = new StringBuilder();
        int count = 0;
        try {
            InputManager im = (InputManager) context.getSystemService(Context.INPUT_SERVICE);
            if (im != null) {
                int[] ids = im.getInputDeviceIds();
                for (int id : ids) {
                    InputDevice dev = im.getInputDevice(id);
                    if (dev == null) continue;
                    int sources = dev.getSources();
                    boolean gamepad = (sources & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
                    boolean joystick = (sources & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
                    if (!gamepad && !joystick) continue;
                    if (count > 0) sb.append(",");
                    count++;
                    sb.append("{\"name\":").append(quote(dev.getName()))
                            .append(",\"id\":").append(dev.getId())
                            .append(",\"vendor\":").append(dev.getVendorId())
                            .append(",\"product\":").append(dev.getProductId())
                            .append(",\"kind\":").append(quote(gamepad ? "手柄" : "摇杆"))
                            .append("}");
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "gamepad error", e);
        }
        return "{\"count\":" + count + ",\"devices\":[" + sb + "]}";
    }

    private Response handleDeleteGame(String uri) {
        try {
            String name = safeName(URLDecoder.decode(uri.substring("/api/games/".length()), "UTF-8"));
            File file = new File(romDir, name);
            if (!file.isFile()) file = new File(uploadDir, name);
            if (file.isFile() && file.delete()) {
                return json("{\"ok\":true}");
            }
            return json("{\"ok\":false,\"msg\":\"删除失败\"}");
        } catch (Exception e) {
            return json("{\"ok\":false,\"msg\":\"删除失败\"}");
        }
    }

    /** 删除指定游戏的所有存档（3 个手动槽 + 自动存档 + 隔离的 .bad），不影响 ROM 本身 */
    private Response handleDeleteGameSaves(String uri) {
        try {
            String name = safeName(URLDecoder.decode(uri.substring("/api/game-saves/".length()), "UTF-8"));
            int dot = name.lastIndexOf('.');
            String base = dot > 0 ? name.substring(0, dot) : name;
            if (base.isEmpty()) return json("{\"ok\":false,\"msg\":\"无效游戏名\"}");
            File dir = stateDir();
            File[] files = dir.listFiles();
            int count = 0;
            if (files != null) {
                for (File f : files) {
                    if (!f.isFile()) continue;
                    String fn = f.getName();
                    // 匹配 {base}_s1.ss / _s2.ss / _s3.ss / _auto.ss 及其 .bad 隔离副本
                    if ((fn.startsWith(base + "_s") && fn.endsWith(".ss"))
                        || fn.startsWith(base + "_auto.ss")) {
                        if (f.delete()) count++;
                    }
                }
            }
            return json("{\"ok\":true,\"count\":" + count + "}");
        } catch (Exception e) {
            Log.e(TAG, "delete game saves error", e);
            return json("{\"ok\":false,\"msg\":\"删除存档失败\"}");
        }
    }

    private String browseJson(String path) {
        try {
            if (path == null || path.isEmpty()) {
                File dl = android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS);
                path = dl.getAbsolutePath();
            }
            File dir = new File(path);
            if (!dir.exists() || !dir.isDirectory()) {
                dir = android.os.Environment.getExternalStorageDirectory();
                path = dir.getAbsolutePath();
            }
            String parent = dir.getParent();
            if (parent == null || !new File(parent).exists()) parent = "";
            StringBuilder sb = new StringBuilder();
            sb.append("{\"path\":").append(quote(path))
              .append(",\"parent\":").append(quote(parent))
              .append(",\"items\":[");
            File[] children = dir.listFiles();
            boolean first = true;
            if (children != null) {
                java.util.Arrays.sort(children, (a, b) -> {
                    if (a.isDirectory() && !b.isDirectory()) return -1;
                    if (!a.isDirectory() && b.isDirectory()) return 1;
                    return a.getName().compareToIgnoreCase(b.getName());
                });
                SimpleDateFormat sdf = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
                for (File f : children) {
                    String n = f.getName();
                    if (n.startsWith(".")) continue;
                    if (!first) sb.append(",");
                    first = false;
                    boolean isDir = f.isDirectory();
                    boolean isApk = !isDir && n.toLowerCase().endsWith(".apk");
                    sb.append("{\"name\":").append(quote(n))
                      .append(",\"path\":").append(quote(f.getAbsolutePath()))
                      .append(",\"isDir\":").append(isDir)
                      .append(",\"is_apk\":").append(isApk)
                      .append(",\"size\":").append(quote(isDir ? "" : humanSize(f.length())))
                      .append(",\"mtime\":").append(quote(sdf.format(new Date(f.lastModified()))))
                      .append(",\"icon\":").append(quote(isDir ? "📁" : (isApk ? "📦" : fileIcon(n))))
                      .append("}");
                }
            }
            sb.append("]}");
            return sb.toString();
        } catch (Exception e) {
            Log.e(TAG, "browse error", e);
            String dl = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS).getAbsolutePath();
            return "{\"path\":" + quote(dl) + ",\"parent\":\"\",\"items\":[],\"error\":"
                    + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}";
        }
    }

    private Response handleInstallPath(IHTTPSession session) {
        try {
            String path = session.getParms().get("path");
            if (path == null || path.isEmpty()) {
                return json("{\"ok\":false,\"msg\":\"缺少路径参数\"}");
            }
            File file = new File(path);
            if (!file.isFile()) {
                return json("{\"ok\":false,\"msg\":\"文件不存在\"}");
            }
            if (!file.getName().toLowerCase().endsWith(".apk")) {
                return json("{\"ok\":false,\"msg\":\"仅支持安装 APK 文件\"}");
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !context.getPackageManager().canRequestPackageInstalls()) {
                return json("{\"ok\":false,\"msg\":\"请先允许安装未知应用权限\"}");
            }
            Uri apkUri;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                apkUri = FileProvider.getUriForFile(context, context.getPackageName() + ".fileprovider", file);
            } else {
                apkUri = Uri.fromFile(file);
            }
            Intent intent = new Intent(Intent.ACTION_INSTALL_PACKAGE);
            intent.setDataAndType(apkUri, "application/vnd.android.package-archive");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return json("{\"ok\":true,\"msg\":\"已调起安装\"}");
        } catch (Exception e) {
            Log.e(TAG, "install-path error", e);
            return json("{\"ok\":false,\"msg\":" + quote(e.getMessage() == null ? "error" : e.getMessage()) + "}");
        }
    }

    private String qrDataUrl(String text) {
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 300, 300, hints);
            int w = matrix.getWidth(), h = matrix.getHeight();
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.RGB_565);
            int[] pixels = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    pixels[y * w + x] = matrix.get(x, y) ? 0xFF1F2430 : 0xFFFFFFFF;
                }
            }
            bmp.setPixels(pixels, 0, w, 0, 0, w, h);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos);
            return "data:image/png;base64," + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
        } catch (WriterException e) {
            return null;
        }
    }

    private String fileIcon(String name) {
        String e = name.contains(".") ? name.substring(name.lastIndexOf('.') + 1).toLowerCase() : "";
        if (e.equals("apk")) return "📦";
        if (isIn(e, "mp4", "mkv", "avi", "mov", "webm", "flv")) return "🎬";
        if (isIn(e, "jpg", "jpeg", "png", "gif", "webp", "bmp")) return "🖼️";
        if (isIn(e, "mp3", "wav", "flac", "aac", "m4a")) return "🎵";
        if (e.equals("pdf")) return "📕";
        if (isIn(e, "doc", "docx")) return "📘";
        if (isIn(e, "xls", "xlsx", "csv")) return "📗";
        if (isIn(e, "zip", "rar", "7z", "tar", "gz")) return "🗜️";
        if (isIn(e, "txt", "md", "log", "json")) return "📄";
        return "📎";
    }

    private boolean isIn(String v, String... arr) {
        for (String a : arr) if (a.equals(v)) return true;
        return false;
    }

    private String humanSize(long n) {
        String[] u = {"B", "KB", "MB", "GB", "TB"};
        double d = n;
        int i = 0;
        while (d >= 1024 && i < u.length - 1) { d /= 1024; i++; }
        return String.format(Locale.US, "%.1f%s", d, u[i]);
    }

    private String safeName(String name) {
        if (name == null) return "unnamed";
        name = name.replace("\\", "/");
        return new File(name).getName();
    }

    private File uniqueFile(File f) {
        if (!f.exists()) return f;
        String n = f.getName();
        int dot = n.lastIndexOf('.');
        String base = dot > 0 ? n.substring(0, dot) : n;
        String ext = dot > 0 ? n.substring(dot) : "";
        return new File(f.getParentFile(), base + "_" + System.currentTimeMillis() + ext);
    }

    private void copy(File src, File dst) throws IOException {
        InputStream in = new FileInputStream(src);
        FileOutputStream out = new FileOutputStream(dst);
        byte[] buf = new byte[8192];
        int len;
        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
        out.close();
        in.close();
    }

    private String readAll(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        String line;
        while ((line = reader.readLine()) != null) sb.append(line).append("\n");
        reader.close();
        return sb.toString();
    }

    private String quote(String s) {
        if (s == null) return "\"\"";
        StringBuilder sb = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        sb.append("\"");
        return sb.toString();
    }

    private Response json(String body) {
        return json(body, Response.Status.OK);
    }

    private Response json(String body, Response.Status status) {
        Response r = newFixedLengthResponse(status, "application/json; charset=UTF-8", body);
        r.addHeader("Connection", "close");
        return r;
    }
}
