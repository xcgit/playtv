package com.ajidou.projectorassistant;

import android.content.Context;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * ZIP 压缩包 ROM 支持：从 .zip 里识别可运行的单文件 ROM（N64/PSP/PS1/GBA 等），
 * 并在启动前把它解压到应用缓存目录，再把解压后的路径交给模拟器核心。
 *
 * 说明：
 * - 只处理「单文件可运行」的格式；{{bin/cue}}、{{m3u}} 这类多文件/清单格式不支持从 zip 直接跑。
 * - 解压目录为 {{压缩包名_大小_mtime/包内原文件名}}，同一 zip 多次启动直接复用；
 *   换包后自动清理旧解压目录。
 * - 存档仍按原 zip 名定位（EmulatorActivity 的 savePath / baseName 都来自 zip），不会因解压丢失。
 */
public final class RomZip {
    private RomZip() {}

    /** 解压缓存子目录 */
    private static final String CACHE_SUB = "romzip";

    /** 压缩包内可识别的 ROM 扩展名 → 平台。顺序无关，按包内条目顺序取第一个命中的。 */
    private static final String[] EXT_N64 = {"n64", "z64", "v64"};
    private static final String[] EXT_PSP = {"iso", "cso", "zso", "pbp", "elf", "prx"};
    private static final String[] EXT_PS1 = {"chd", "img"};
    private static final String[] EXT_GBA = {"gba", "gb", "gbc"};

    public static boolean isZip(String path) {
        return path != null && path.toLowerCase().endsWith(".zip");
    }

    public static boolean isZip(File f) {
        return f != null && isZip(f.getName());
    }

    private static String extOf(String name) {
        if (name == null) return "";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        int dot = name.lastIndexOf('.');
        if (dot <= slash + 1) return "";
        return name.substring(dot + 1).toLowerCase();
    }

    private static boolean in(String ext, String[] arr) {
        for (String s : arr) if (s.equals(ext)) return true;
        return false;
    }

    /** 扩展名 → 平台；无法识别返回 null */
    private static String platformForExt(String ext) {
        if (in(ext, EXT_N64)) return "n64";
        if (in(ext, EXT_PSP)) return "psp";
        if (in(ext, EXT_PS1)) return "ps1";
        if (in(ext, EXT_GBA)) return "gba";
        return null;
    }

    /** 压缩包内命中 ROM 的条目信息 */
    private static final class Hit {
        ZipEntry entry;
        String baseName;   // 去掉目录后的文件名
        String ext;
        String platform;
    }

    private static ZipFile open(File zip) throws IOException {
        try {
            return new ZipFile(zip);
        } catch (IllegalArgumentException e) {
            // 包内中文文件名非 UTF-8（常见于 Windows 打包的 GBK 名），退回 GBK 再试
            return new ZipFile(zip, Charset.forName("GBK"));
        }
    }

    private static Hit findHit(ZipFile zf) {
        java.util.Enumeration<? extends ZipEntry> en = zf.entries();
        while (en.hasMoreElements()) {
            ZipEntry e = en.nextElement();
            if (e.isDirectory()) continue;
            String n = e.getName();
            if (n == null) continue;
            String norm = n.replace('\\', '/');
            if (norm.startsWith("__MACOSX/") || norm.indexOf("/.") >= 0) continue;
            String base = norm.substring(norm.lastIndexOf('/') + 1);
            if (base.isEmpty() || base.startsWith(".")) continue;
            String ext = extOf(base);
            String plat = platformForExt(ext);
            if (plat == null) continue;
            Hit h = new Hit();
            h.entry = e;
            h.baseName = base;
            h.ext = ext;
            h.platform = plat;
            return h;
        }
        return null;
    }

    /**
     * 判断 zip 内 ROM 的平台（n64/psp/ps1/gba）；打不开或包内没有可运行 ROM 返回 null。
     */
    public static String platformOfZip(String zipPath) {
        if (zipPath == null) return null;
        return platformOfZip(new File(zipPath));
    }

    public static String platformOfZip(File zip) {
        if (zip == null || !zip.isFile()) return null;
        ZipFile zf = null;
        try {
            zf = open(zip);
            Hit h = findHit(zf);
            return h == null ? null : h.platform;
        } catch (Throwable t) {
            return null;
        } finally {
            if (zf != null) try { zf.close(); } catch (IOException ignored) {}
        }
    }

    /** 是否为 zip 内可运行的单文件 ROM（用于平台归类 / 列表展示） */
    public static boolean hasRunnableRom(File zip) {
        return platformOfZip(zip) != null;
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        File[] list = f.isDirectory() ? f.listFiles() : null;
        if (list != null) for (File c : list) deleteTree(c);
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String sanitizeBase(String name) {
        String base = name;
        if (base.toLowerCase().endsWith(".zip")) base = base.substring(0, base.length() - 4);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < base.length() && sb.length() < 48; i++) {
            char c = base.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-') {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        if (sb.length() == 0) sb.append("rom");
        return sb.toString();
    }

    /**
     * 把 zip 里的 ROM 解压到缓存并返回可执行文件；非 zip 直接返回原文件。
     * 解压失败或包内没有可运行 ROM 返回 null。
     */
    public static File resolve(Context ctx, File file) {
        if (file == null || !file.isFile()) return null;
        if (!isZip(file)) return file;

        File cacheBase = null;
        if (ctx != null) {
            try { cacheBase = ctx.getExternalCacheDir(); } catch (Throwable ignored) {}
            if (cacheBase == null) {
                try { cacheBase = ctx.getCacheDir(); } catch (Throwable ignored) {}
            }
        }
        if (cacheBase == null) return null;
        File dir = new File(cacheBase, CACHE_SUB);
        if (!dir.isDirectory() && !dir.mkdirs()) return null;

        ZipFile zf = null;
        try {
            zf = open(file);
            Hit h = findHit(zf);
            if (h == null) return null;
            String base = sanitizeBase(file.getName());
            String key = base + "_" + file.length() + "_"
                    + Long.toHexString(file.lastModified());
            // 同一 zip 解到独立子目录，解压后的文件名保持包内原名（N64 的 .srm 存档名也随之稳定）
            File keyDir = new File(dir, key);
            File target = new File(keyDir, h.baseName);

            long expect = h.entry.getSize();
            boolean ok = target.isFile() && target.length() > 0
                    && (expect < 0 || target.length() == expect);
            if (!ok) {
                if (!keyDir.isDirectory() && !keyDir.mkdirs()) return null;
                // 清理同一压缩包的旧解压目录（zip 内容被替换 / mtime 变了）
                File[] olds = dir.listFiles();
                if (olds != null) {
                    String prefix = base + "_";
                    for (File o : olds) {
                        if (o.isDirectory() && o.getName().startsWith(prefix) && !o.getName().equals(key)) {
                            deleteTree(o);
                        }
                    }
                }
                File tmp = new File(keyDir, h.baseName + ".part");
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                InputStream in = null;
                FileOutputStream out = null;
                try {
                    in = zf.getInputStream(h.entry);
                    out = new FileOutputStream(tmp);
                    byte[] buf = new byte[64 * 1024];
                    int n;
                    long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        total += n;
                        if (total > 3L * 1024 * 1024 * 1024) throw new IOException("entry too large");
                    }
                    out.getFD().sync();
                    out.close();
                    out = null;
                    if (!tmp.renameTo(target)) {
                        // rename 失败（少见）时直接拷贝替换
                        FileOutputStream direct = new FileOutputStream(target);
                        FileInputStream fis = new FileInputStream(tmp);
                        try {
                            byte[] b = new byte[64 * 1024];
                            int r;
                            while ((r = fis.read(b)) > 0) direct.write(b, 0, r);
                            direct.getFD().sync();
                        } finally {
                            try { fis.close(); } catch (IOException ignored) {}
                            try { direct.close(); } catch (IOException ignored) {}
                        }
                        //noinspection ResultOfMethodCallIgnored
                        tmp.delete();
                    }
                } catch (Throwable t) {
                    //noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                    //noinspection ResultOfMethodCallIgnored
                    target.delete();
                    return null;
                } finally {
                    if (in != null) try { in.close(); } catch (IOException ignored) {}
                    if (out != null) try { out.close(); } catch (IOException ignored) {}
                }
                if (!target.isFile() || target.length() <= 0
                        || (expect >= 0 && target.length() != expect)) {
                    return null;
                }
            }
            return target;
        } catch (Throwable t) {
            return null;
        } finally {
            if (zf != null) try { zf.close(); } catch (IOException ignored) {}
        }
    }
}
