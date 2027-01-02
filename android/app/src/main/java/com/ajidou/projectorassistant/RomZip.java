package com.ajidou.projectorassistant;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * ZIP 压缩包 ROM 支持：从 .zip 里识别可运行的单文件 ROM（N64/PSP/PS1/GBA 等），
 * 并在启动前把它解压到应用缓存目录，再把解压后的路径交给模拟器核心。
 *
 * 说明：
 * - 只处理「单文件可运行」的格式；{{bin/cue}}、{{m3u}} 这类多文件/清单格式不支持从 zip 直接跑。
 * - 解压目录为 {{压缩包名_大小_mtime/包内原文件名}}，同一 zip 多次启动直接复用；
 *   换包后自动清理旧解压目录。
 * - 存档仍按原 zip 名定位（EmulatorActivity 的 savePath / baseName 都来自 zip），不会因解压丢失。
 * - 不依赖系统 java.util.zip.ZipFile：它遇到非 UTF-8/GBK 的怪文件名会直接抛
 *   IllegalArgumentException("MALFORMED[..]") 导致整包打不开；这里自己解析中央目录 +
 *   Inflater 流式解压，文件名用宽松解码（UTF-8 → GBK → 替换字符），任何编码都能读。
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

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final Charset GBK = Charset.forName("GBK");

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

    // ------------------------------------------------------------------
    // 自研 ZIP 读取（只依赖 RandomAccessFile + Inflater，支持 store/deflate、zip64 尺寸）
    // ------------------------------------------------------------------

    private static final int SIG_EOCD = 0x06054b50;
    private static final int SIG_CD = 0x02014b50;
    private static final int SIG_LFH = 0x04034b50;

    /** 中央目录里的一个条目 */
    private static final class Ent {
        String name;          // 宽松解码后的完整路径名
        String base;          // 去掉目录、过滤隐藏/垃圾后的文件名；不可用为 null
        int flags;
        int method;
        long csize;
        long usize;
        long lho;             // 本地头在文件中的绝对偏移（已含 prepended 数据修正）
        long dataOff;         // 压缩数据起始偏移（首次访问时算出）
    }

    private static int u16(byte[] b, int o) {
        return (b[o] & 0xff) | ((b[o + 1] & 0xff) << 8);
    }

    private static long u32(byte[] b, int o) {
        return ((long) (b[o] & 0xff)) | (((long) (b[o + 1] & 0xff)) << 8)
                | (((long) (b[o + 2] & 0xff)) << 16) | (((long) (b[o + 3] & 0xff)) << 24);
    }

    private static long u64(byte[] b, int o) {
        return (u32(b, o) & 0xffffffffL) | ((u32(b, o + 4) & 0xffffffffL) << 32);
    }

    /** 宽松解码文件名：UTF-8 严格 → GBK 严格 → UTF-8 替换字符（保证永不抛异常） */
    private static String decodeName(byte[] b, int flags) {
        if ((flags & 0x800) != 0) return new String(b, UTF8);
        for (Charset cs : new Charset[]{UTF8, GBK}) {
            try {
                return cs.newDecoder()
                        .onMalformedInput(CodingErrorAction.REPORT)
                        .onUnmappableCharacter(CodingErrorAction.REPORT)
                        .decode(ByteBuffer.wrap(b)).toString();
            } catch (Exception ignored) {
            }
        }
        return new String(b, UTF8);
    }

    private static long findEocd(RandomAccessFile raf, long len) throws IOException {
        if (len < 22) return -1;
        int tail = (int) Math.min(len, 65557L); // 22 + 65535 注释上限
        byte[] buf = new byte[tail];
        raf.seek(len - tail);
        raf.readFully(buf);
        for (int i = tail - 22; i >= 0; i--) {
            if (u32(buf, i) == SIG_EOCD && u16(buf, i + 20) == tail - 22 - i) {
                return len - tail + i;
            }
        }
        return -1;
    }

    private static List<Ent> readEntries(RandomAccessFile raf, long len) throws IOException {
        long eocd = findEocd(raf, len);
        if (eocd < 0) throw new IOException("不是 zip：找不到中央目录结尾记录（EOCD）");
        byte[] eb = new byte[22];
        raf.seek(eocd);
        raf.readFully(eb);
        long total = u16(eb, 10);
        long cdSize = u32(eb, 12);
        long cdOff = u32(eb, 16);
        // zip64：EOCD 里字段溢出时到 locator 里找 zip64 EOCD
        if (total == 0xffff || cdSize == 0xffffffffL || cdOff == 0xffffffffL) {
            long loc = eocd - 20;
            if (loc >= 0) {
                byte[] lb = new byte[20];
                raf.seek(loc);
                raf.readFully(lb);
                if (u32(lb, 0) == 0x07064b50) {
                    long z64 = u64(lb, 8);
                    if (z64 >= 0 && z64 + 56 <= len) {
                        byte[] zb = new byte[56];
                        raf.seek(z64);
                        raf.readFully(zb);
                        if (u32(zb, 0) == 0x06064b50) {
                            total = u64(zb, 32);
                            cdSize = u64(zb, 40);
                            cdOff = u64(zb, 48);
                        }
                    }
                }
            }
        }
        // 中央目录实际结束于 EOCD 前；若文件头有前置数据（自解压等），按实际位置修正偏移
        long delta = 0;
        long cdStart = eocd - cdSize;
        if (cdStart < 0 || cdStart + cdSize > len) throw new IOException("zip 中央目录越界（包损坏或非 zip）");
        if (cdStart != cdOff) {
            long d = cdStart - cdOff;
            // 仅当修正后头部签名成立时采用
            if (cdSize >= 46 && cdStart + 4 <= len) {
                byte[] sig = new byte[4];
                raf.seek(cdStart);
                raf.readFully(sig);
                if (u32(sig, 0) == SIG_CD && cdOff > 0) delta = d;
            }
        }
        List<Ent> list = new ArrayList<>();
        long pos = cdStart;
        long end = cdStart + cdSize;
        byte[] fixed = new byte[46];
        int read = 0;
        while (pos + 46 <= end && read < total) {
            raf.seek(pos);
            raf.readFully(fixed);
            if (u32(fixed, 0) != SIG_CD) break;
            Ent e = new Ent();
            e.flags = u16(fixed, 8);
            e.method = u16(fixed, 10);
            e.csize = u32(fixed, 20);
            e.usize = u32(fixed, 24);
            int nameLen = u16(fixed, 28);
            int extraLen = u16(fixed, 30);
            int commentLen = u16(fixed, 32);
            e.lho = u32(fixed, 42);
            long recLen = 46L + nameLen + extraLen + commentLen;
            if (pos + recLen > end) break;
            byte[] nameBytes = new byte[nameLen];
            if (nameLen > 0) {
                raf.seek(pos + 46);
                raf.readFully(nameBytes);
            }
            // zip64 扩展字段：按顺序补 usize / csize / lho
            if (e.usize == 0xffffffffL || e.csize == 0xffffffffL || e.lho == 0xffffffffL) {
                byte[] extra = new byte[extraLen];
                if (extraLen > 0) {
                    raf.seek(pos + 46 + nameLen);
                    raf.readFully(extra);
                }
                int p = 0;
                while (p + 4 <= extraLen) {
                    int id = u16(extra, p);
                    int sz = u16(extra, p + 2);
                    p += 4;
                    if (id == 0x0001) {
                        if (e.usize == 0xffffffffL && p + 8 <= extraLen) { e.usize = u64(extra, p); p += 8; }
                        if (e.csize == 0xffffffffL && p + 8 <= extraLen) { e.csize = u64(extra, p); p += 8; }
                        if (e.lho == 0xffffffffL && p + 8 <= extraLen) { e.lho = u64(extra, p); p += 8; }
                        break;
                    }
                    p += sz;
                }
            }
            e.name = decodeName(nameBytes, e.flags);
            e.base = cleanBase(e.name);
            e.lho = e.lho + delta;
            e.dataOff = -1;
            list.add(e);
            pos += recLen;
            read++;
        }
        return list;
    }

    /** 条目文件名是否可用（跳过目录、__MACOSX 与隐藏文件），返回去目录后的文件名 */
    private static String cleanBase(String raw) {
        if (raw == null) return null;
        String norm = raw.replace('\\', '/');
        if (norm.endsWith("/")) return null;
        String base = null;
        for (String seg : norm.split("/")) {
            if (seg.isEmpty() || ".".equals(seg)) continue; // 跳过 "./" 前缀、重复斜杠（部分工具整包带 ./）
            if ("..".equals(seg)) return null;
            if (seg.startsWith(".")) return null;            // 隐藏文件/目录（.DS_Store 等）
            if ("__MACOSX".equals(seg)) return null;
            base = seg;
        }
        if (base == null) return null;
        // 去掉控制字符，替换文件名非法字符（仅用于解压输出，展示名保留原名也可）
        StringBuilder sb = new StringBuilder(base.length());
        for (int i = 0; i < base.length(); i++) {
            char c = base.charAt(i);
            if (c < 0x20 || c == 0x7f) continue;
            sb.append(c);
        }
        String out = sb.toString().trim();
        if (out.isEmpty() || out.equals(".") || out.equals("..")) return null;
        return out;
    }

    /** 计算压缩数据起始偏移（读本地文件头） */
    private static long dataOffset(RandomAccessFile raf, Ent e) throws IOException {
        if (e.dataOff >= 0) return e.dataOff;
        if (e.lho < 0 || e.lho + 30 > raf.length()) throw new IOException("本地文件头越界: " + e.name);
        byte[] lh = new byte[30];
        raf.seek(e.lho);
        raf.readFully(lh);
        if (u32(lh, 0) != SIG_LFH) throw new IOException("本地文件头签名不匹配: " + e.name);
        int nameLen = u16(lh, 26);
        int extraLen = u16(lh, 28);
        e.dataOff = e.lho + 30 + nameLen + extraLen;
        return e.dataOff;
    }

    /** 以流的方式读出一个条目的解压后数据（store 直接读、deflate 用 Inflater 流式解压） */
    private static InputStream openEntry(RandomAccessFile raf, Ent e, long[] consumed) throws IOException {
        long off = dataOffset(raf, e);
        long len = raf.length();
        if (off < 0 || off > len) throw new IOException("数据偏移越界: " + e.name);
        long avail = len - off;
        long csize = e.csize > 0 ? e.csize : avail;
        if (csize > avail) csize = avail;
        final long dataLen = csize;
        final RandomAccessFile f = raf;
        final long start = off;
        final int method = e.method;
        if (method == 0) {
            final long used = start + dataLen;
            consumed[0] = used;
            return new InputStream() {
                long pos = start;
                @Override public int read() throws IOException {
                    if (pos >= used) return -1;
                    f.seek(pos);
                    int c = f.read();
                    if (c >= 0) pos++;
                    return c;
                }
                @Override public int read(byte[] b, int off, int l) throws IOException {
                    if (pos >= used) return -1;
                    int n = (int) Math.min(l, used - pos);
                    f.seek(pos);
                    int r = f.read(b, off, n);
                    if (r > 0) pos += r;
                    return r <= 0 ? -1 : r;
                }
            };
        }
        if (method != 8) throw new IOException("不支持的压缩方式 " + method + ": " + e.name);
        final Inflater inf = new Inflater(true);
        final byte[] inBuf = new byte[64 * 1024];
        final long dataEnd = start + dataLen;
        consumed[0] = dataEnd;
        final InputStream rawIn = new InputStream() {
            long pos = start;
            boolean eof = false;
            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n <= 0 ? -1 : (one[0] & 0xff);
            }
            @Override public int read(byte[] b, int off, int l) throws IOException {
                if (eof || l == 0) return -1;
                if (pos >= dataEnd) {
                    // 有些包 csize 写着 0 或偏小（流式写入/data descriptor），继续读到本地头不会结束，靠 Inflater 自己判断
                    eof = true;
                    return -1;
                }
                int n = (int) Math.min(l, dataEnd - pos);
                f.seek(pos);
                int r = f.read(b, off, n);
                if (r <= 0) { eof = true; return -1; }
                pos += r;
                return r;
            }
            @Override public void close() {
                inf.end();
            }
        };
        InflaterInputStream iis = new InflaterInputStream(rawIn, inf, 64 * 1024);
        return iis;
    }

    /** 读条目开头几个字节（用于魔数嗅探）；失败返回 0 */
    private static int readHead(RandomAccessFile raf, Ent e, byte[] out) {
        try {
            InputStream in = openEntry(raf, e, new long[1]);
            try {
                int got = 0;
                while (got < out.length) {
                    int r = in.read(out, got, out.length - got);
                    if (r <= 0) break;
                    got += r;
                }
                return got;
            } finally {
                try { in.close(); } catch (IOException ignored) {}
            }
        } catch (Throwable t) {
            return 0;
        }
    }

    private static boolean isN64MagicBytes(byte[] b) {
        if (b == null || b.length < 4) return false;
        int v = ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
        return v == 0x80371240 || v == 0x37804012 || v == 0x40123780 || v == 0x12408037;
    }

    /** 压缩包内命中 ROM 的条目信息 */
    private static final class Hit {
        Ent entry;
        String baseName;   // 去掉目录后的文件名
        String outName;    // 解压后的文件名（魔数嗅探识别时改为 .z64，保证核心按 N64 路由）
        String ext;
        String platform;
    }

    private static Hit makeHit(Ent e, String outName, String ext, String platform) {
        Hit h = new Hit();
        h.entry = e;
        h.baseName = outName;
        h.outName = outName;
        h.ext = ext;
        h.platform = platform;
        return h;
    }

    private static Hit findHit(RandomAccessFile raf, List<Ent> entries) {
        List<Ent> candidates = new ArrayList<>();
        for (Ent e : entries) {
            if (e.base == null) continue;
            String ext = extOf(e.base);
            String plat = platformForExt(ext);
            if (plat != null) return makeHit(e, e.base, ext, plat);
            // 扩展名不认识的大文件先记为候选（例如 N64 ROM 被命名成 .bin/.rom）
            if (candidates.size() < 16 && e.usize >= 64 * 1024 && e.usize <= 128L * 1024 * 1024) {
                candidates.add(e);
            }
        }
        // 按文件头魔数兜底识别 N64 ROM，解压后统一改名 .z64 交给 N64 核心
        byte[] head = new byte[4];
        for (Ent e : candidates) {
            int n = readHead(raf, e, head);
            if (n == 4 && isN64MagicBytes(head)) {
                String base = e.base;
                String ext = extOf(base);
                String stem = ext.isEmpty() ? base : base.substring(0, base.length() - ext.length() - 1);
                if (stem.isEmpty()) stem = "rom";
                return makeHit(e, stem + ".z64", "z64", "n64");
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 对外接口
    // ------------------------------------------------------------------

    /**
     * 判断 zip 内 ROM 的平台（n64/psp/ps1/gba）；打不开或包内没有可运行 ROM 返回 null。
     */
    public static String platformOfZip(String zipPath) {
        if (zipPath == null) return null;
        return platformOfZip(new File(zipPath));
    }

    public static String platformOfZip(File zip) {
        if (zip == null || !zip.isFile()) return null;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(zip, "r");
            List<Ent> entries = readEntries(raf, raf.length());
            Hit h = findHit(raf, entries);
            return h == null ? null : h.platform;
        } catch (Throwable t) {
            return null;
        } finally {
            if (raf != null) try { raf.close(); } catch (IOException ignored) {}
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

        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(file, "r");
            List<Ent> entries = readEntries(raf, raf.length());
            Hit h = findHit(raf, entries);
            if (h == null) return null;
            String base = sanitizeBase(file.getName());
            String key = base + "_" + file.length() + "_"
                    + Long.toHexString(file.lastModified());
            // 同一 zip 解到独立子目录，解压后的文件名保持包内原名（N64 的 .srm 存档名也随之稳定）
            File keyDir = new File(dir, key);
            // 输出文件名再做一次安全处理（不能被解码出路径分隔符）
            String safeName = h.outName.replace('/', '_').replace('\\', '_');
            if (safeName.isEmpty()) safeName = "rom.z64";
            File target = new File(keyDir, safeName);

            long expect = h.entry.usize;
            boolean ok = target.isFile() && target.length() > 0
                    && (expect <= 0 || target.length() == expect);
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
                File tmp = new File(keyDir, safeName + ".part");
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                InputStream in = null;
                FileOutputStream out = null;
                try {
                    in = openEntry(raf, h.entry, new long[1]);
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
                        java.io.FileInputStream fis = new java.io.FileInputStream(tmp);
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
                        || (expect > 0 && target.length() != expect)) {
                    return null;
                }
            }
            return target;
        } catch (Throwable t) {
            return null;
        } finally {
            if (raf != null) try { raf.close(); } catch (IOException ignored) {}
        }
    }

    /** 非 zip 文件头部特征：用于诊断提示是 rar/7z 改了后缀还是别的 */
    private static String sniffContainer(File f) {
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(f, "r");
            byte[] b = new byte[8];
            int n = raf.read(b);
            if (n >= 6 && b[0] == 'R' && b[1] == 'a' && b[2] == 'r' && b[3] == '!' && b[4] == 0x1a && b[5] == 0x07) return "RAR 压缩包";
            if (n >= 6 && b[0] == '7' && b[1] == 'z' && b[2] == (byte) 0xbc && b[3] == (byte) 0xaf && b[4] == 0x27 && b[5] == 0x1c) return "7z 压缩包";
            if (n >= 4 && b[0] == 'P' && b[1] == 'K' && (b[2] == 3 || b[2] == 5) && (b[3] == 4 || b[3] == 6)) return "ZIP";
            if (n >= 4 && (b[0] & 0xff) == 0x80 && (b[1] & 0xff) == 0x37 && (b[2] & 0xff) == 0x12 && (b[3] & 0xff) == 0x40) return "N64 ROM(.z64) 未压缩";
        } catch (Throwable ignored) {
        } finally {
            if (raf != null) try { raf.close(); } catch (IOException ignored) {}
        }
        return null;
    }

    /**
     * 诊断信息（给网页「我的」页展示）：能否解析、条目数、前几个文件名、识别结果。
     */
    public static String diagnose(File zip) {
        if (zip == null || !zip.isFile()) return "文件不存在";
        long kb = zip.length() / 1024;
        RandomAccessFile raf = null;
        try {
            raf = new RandomAccessFile(zip, "r");
            List<Ent> entries;
            try {
                entries = readEntries(raf, raf.length());
            } catch (Throwable t) {
                String cs = sniffContainer(zip);
                return zip.getName() + " (" + kb + "KB): 解析失败 " + t.getMessage()
                        + (cs != null && !"ZIP".equals(cs) ? "（实际是 " + cs + "，请解压或改成正确后缀后重新放入）" : "");
            }
            StringBuilder sb = new StringBuilder();
            sb.append(zip.getName()).append(" (").append(kb).append("KB) 条目=").append(entries.size());
            List<String> names = new ArrayList<>();
            for (Ent e : entries) {
                if (e.base != null && names.size() < 8) {
                    names.add(e.base + "(" + (e.usize / 1024) + "KB)");
                }
            }
            Hit h = null;
            try { h = findHit(raf, entries); } catch (Throwable ignored) {}
            sb.append(" 识别=").append(h == null ? "未识别→GBA" : (h.platform + ":" + h.outName));
            if (!names.isEmpty()) sb.append(" 内容=").append(names);
            return sb.toString();
        } catch (Throwable t) {
            return zip.getName() + " (" + kb + "KB): 诊断异常 " + t.getClass().getSimpleName() + ": " + t.getMessage();
        } finally {
            if (raf != null) try { raf.close(); } catch (IOException ignored) {}
        }
    }
}
