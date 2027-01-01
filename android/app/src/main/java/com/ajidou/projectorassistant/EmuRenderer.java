package com.ajidou.projectorassistant;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.PixelCopy;
import android.view.SurfaceHolder;
import android.view.Window;
import android.view.SurfaceView;

/** Canvas-based renderer: reads the mGBA framebuffer into an ARGB8888 Bitmap and
 *  draws it on a SurfaceView. Avoids GLES entirely for maximum compatibility on
 *  custom projector ROMs whose GLES2 driver may be broken. Drives the emulation
 *  loop and audio on a dedicated render thread. */
public class EmuRenderer implements SurfaceHolder.Callback {

    private static final String TAG = "EmuRenderer";

    // filter ids must match EmulatorActivity
    public static final int FILTER_SHARP = 0;   // 清晰像素
    public static final int FILTER_RETRO = 1;   // GBA 怀旧
    public static final int FILTER_SMOOTH = 2;  // 平滑

    private final SurfaceView view;
    private final SurfaceHolder holder;
    private final AudioPlayer audio;
    private volatile boolean running = true;
    private volatile boolean paused = false;
    private volatile int filter = FILTER_SHARP; // 默认清晰像素（整数倍缩放，像素完美）
    private volatile int sharp = 2; // 清晰度增强档位：0关 1弱 2中(默认) 3强
    private int[] enhanceTmp; // 锐化时保存原始帧，避免边处理边污染邻域
    private volatile int crt = 0; // CRT 扫描线：0关 1弱 2中 3强
    private volatile int rotation = 0; // 画面旋转：0/90/180/270 度
    private int[] rotArgb; // 旋转用的临时缓冲
    private volatile int speed = 1;
    // fixed-timestep clock: keeps emulation at a steady 60fps regardless of
    // lockCanvas/vsync jitter, so motion is smooth and audio stays continuous.
    private static final long FRAME_NS = 16_666_667L; // 60fps in nanoseconds
    private long nextFrameNs = 0;

    private Thread thread;
    private Bitmap frameBmp;
    private int[] argb;
    private int vw = 0, vh = 0;
    private final Paint paint = new Paint();
    // phone screen mirroring: render thread only copies pixels (cheap); encoding
    // happens on a separate daemon thread in FrameCache to keep audio/frames smooth.
    private long lastPublishMs = 0;
    // v7.15 直出模式手机预览：PixelCopy 异步抓 SurfaceView（仅观看时），不碰 GL/EGL
    private long lastPreviewMs = 0;
    private long lastPreviewCheckMs = 0;
    private boolean previewWant = false;
    private boolean copyInFlight = false;
    private Bitmap copyBmp;
    private int[] prevArgb;
    private final Handler copyHandler = new Handler(Looper.getMainLooper());
    private static volatile String sPrevDiag = "";
    public static String getPreviewDiag() { return sPrevDiag; }
    private boolean tryWindowCopy = true;
    // PSP GPU 直出：EGL 直接渲染到 SurfaceView 窗口，零 CPU 回读、零 lockCanvas。
    // 由 EmulatorActivity 在进入 PSP 且硬件渲染可用时置位。
    private static volatile boolean sDirectHw = false;
    public static void setDirectHw(boolean on) { sDirectHw = on; }
    public static boolean isDirectHw() { return sDirectHw; }
    // 直出平台：true = GBA/GB（CPU 帧缓冲在 nativePresent 上传纹理 + GLES 着色器上屏，预览取 CPU 帧）；
    // false = PSP（核心在 runFrame 内自行渲染并上屏，预览从窗口后缓冲回读）
    private static volatile boolean sDirectGba = false;
    public static void setDirectGba(boolean on) { sDirectGba = on; }
    // 直出后处理已由 native 着色器完成（N64：blit 着色器做缩放/旋转/清晰度增强/CRT）。
    // 此时窗口回读的预览帧已是最终方向，publishFrame 不能再按 rotation 旋转一次。
    private static volatile boolean sDirectPost = false;
    public static void setDirectPost(boolean on) { sDirectPost = on; }
    // 直出是否已建立（EGL 成功）。GBA 只在核心产出新帧时上传+swap，避免重复上屏吃 vsync
    private boolean directReady = false;

    // 手机端画面推流节流：PSP 软件渲染时放宽到 50ms，把 CPU 让给 PPSSPP 软光栅
    private static volatile long sPublishIntervalMs = 16;
    public static void setPublishInterval(long ms) { sPublishIntervalMs = ms < 16 ? 16 : ms; }

    // 自动读档预热：PPSSPP 需先跑过若干帧完成 boot（gpu 就绪）才能安全 unserialize，
    // 否则在 boot 未完成状态下读档/补跑帧会解引用空指针（sig=11 addr=0x8）。
    private static volatile String sPendingAutoLoad = null;
    private static int sFramesSinceInit = 0;
    private static final int AUTOLOAD_WARMUP_FRAMES = 12;
    public static void postAutoLoad(String path) { sPendingAutoLoad = path; sFramesSinceInit = 0; }
    public static void clearAutoLoad() { sPendingAutoLoad = null; }

    // 实际渲染帧率统计：区分「核心卡（软件渲染fps低）」与「手柄按键没送达」
    private static volatile int sActualFps = 0;
    private static volatile int sLastPhoneKeys = 0;
    private int fpsFrameCnt = 0;
    private long fpsWindowStart = 0;
    public static int getActualFps() { return sActualFps; }
    public static int getLastPhoneKeys() { return sLastPhoneKeys; }
    public static void reportPhoneKeys(int mask) { sLastPhoneKeys = mask; }

    public EmuRenderer(SurfaceView view) {
        this.view = view;
        this.holder = view.getHolder();
        this.holder.addCallback(this);
        this.audio = new AudioPlayer();
        paint.setAntiAlias(true);
        paint.setFilterBitmap(false); // 默认最近邻，清晰像素模式
    }

    // ---------- public API (kept identical for EmulatorActivity) ----------
    public void setPaused(boolean p) { paused = p; }
    public void stop() {
        running = false;
        previewWant = false;
        try { MgbaCore.nativeSetPreviewWant(false); } catch (Throwable ignore) {}
        if (copyBmp != null) {
            try { copyBmp.recycle(); } catch (Throwable ignore) {}
            copyBmp = null;
        }
    }
    public void startAudio() { audio.start(); }
    public void stopAudio() { audio.stop(); }

    public void setFilter(int f) {
        filter = f;
        // 平滑与怀旧都用双线性，清晰像素用最近邻；均保留抗锯齿边缘
        paint.setFilterBitmap(f != FILTER_SHARP);
    }
    public void setSpeed(int s) {
        if (s < 1) s = 1;
        if (s > 16) s = 16;
        speed = s;
    }
    public int getSpeed() { return speed; }
    public int getFilter() { return filter; }

    public void setSharp(int s) { if (s < 0) s = 0; if (s > 3) s = 3; sharp = s; }
    public int getSharp() { return sharp; }

    public void setCrt(int c) { if (c < 0) c = 0; if (c > 3) c = 3; crt = c; }
    public int getCrt() { return crt; }
    public void setRotation(int r) {
        // normalize to 0/90/180/270
        r = ((r % 360) + 360) % 360;
        r = Math.round(r / 90f) * 90;
        if (r == 360) r = 0;
        rotation = r;
    }
    public int getRotation() { return rotation; }

    // ---- 静态桥接：手机端通过 HTTP 设置/读取倍速（与 EmulatorActivity 同进程）----
    private static volatile EmuRenderer sActive;
    private static volatile int sGlobalSpeed = 1;
    private static volatile int sGlobalSharp = 2;
    private static volatile int sGlobalFilter = FILTER_SHARP; // 默认清晰像素
    private static volatile int sGlobalCrt = 0;
    private static volatile int sGlobalRotation = 0;
    // 单轮最多追帧数：PSP/PS1/N64 重平台设为 1，避免卡顿时一次连跑多帧形成「越卡越追」雪崩
    private static volatile int sMaxCatchUp = 4;
    public static void setMaxCatchUp(int n) { sMaxCatchUp = (n < 1) ? 1 : (n > 4 ? 4 : n); }
    public static void attach(EmuRenderer r) {
        sActive = r;
        if (r != null) { r.setSpeed(sGlobalSpeed); r.setSharp(sGlobalSharp); r.setFilter(sGlobalFilter); r.setCrt(sGlobalCrt); r.setRotation(sGlobalRotation); }
    }
    public static void detach(EmuRenderer r) { if (sActive == r) sActive = null; }
    /** 供服务端调用：设置倍速（1/2/4/8/16），返回实际生效值。 */
    public static int setSpeedGlobal(int s) {
        if (s < 1) s = 1;
        if (s > 16) s = 16;
        sGlobalSpeed = s;
        if (sActive != null) sActive.setSpeed(s);
        return sGlobalSpeed;
    }
    public static int getSpeedGlobal() { return sActive != null ? sActive.getSpeed() : sGlobalSpeed; }
    /** 供服务端调用：设置清晰度增强档位（0关/1弱/2中/3强），返回实际生效值。 */
    public static int setSharpGlobal(int s) {
        if (s < 0) s = 0; if (s > 3) s = 3;
        sGlobalSharp = s;
        if (sActive != null) sActive.setSharp(s);
        return sGlobalSharp;
    }
    public static int getSharpGlobal() { return sActive != null ? sActive.getSharp() : sGlobalSharp; }
    /** 供服务端调用：设置基础画质模式（0清晰像素/1怀旧/2平滑），返回实际生效值。 */
    public static int setFilterGlobal(int f) {
        if (f < FILTER_SHARP) f = FILTER_SHARP;
        if (f > FILTER_SMOOTH) f = FILTER_SMOOTH;
        sGlobalFilter = f;
        if (sActive != null) sActive.setFilter(f);
        return sGlobalFilter;
    }
    public static int getFilterGlobal() { return sActive != null ? sActive.getFilter() : sGlobalFilter; }
    /** CRT 扫描线档位（0关/1弱/2中/3强） */
    public static int setCrtGlobal(int c) {
        if (c < 0) c = 0; if (c > 3) c = 3;
        sGlobalCrt = c;
        if (sActive != null) sActive.setCrt(c);
        return sGlobalCrt;
    }
    public static int getCrtGlobal() { return sActive != null ? sActive.getCrt() : sGlobalCrt; }
    /** 画面旋转角度（0/90/180/270） */
    public static int setRotationGlobal(int r) {
        r = ((r % 360) + 360) % 360;
        r = Math.round(r / 90f) * 90;
        if (r == 360) r = 0;
        sGlobalRotation = r;
        if (sActive != null) sActive.setRotation(r);
        return sGlobalRotation;
    }
    public static int getRotationGlobal() { return sActive != null ? sActive.getRotation() : sGlobalRotation; }

    // ---- 存档/读档任务队列：HTTP 线程提交，渲染线程执行，避免与 nativeRunFrame 并发 ----
    private static final java.util.concurrent.BlockingQueue<SaveTask> sSaveQueue =
            new java.util.concurrent.LinkedBlockingQueue<>();

    /** mGBA 的 savestate 操作必须与 nativeRunFrame 在同一线程串行执行，
     *  否则两个线程同时操作 core 会导致状态损坏、卡死。此任务由渲染循环取出执行。 */
    public static final class SaveTask {
        final String path;
        final boolean save;
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        volatile boolean result;
        SaveTask(String path, boolean save) { this.path = path; this.save = save; }
    }

    /** 模拟器界面是否仍存活（GPU 直出时 FrameCache 不更新，不能靠帧时间判断）。 */
    public static boolean isActive() { return sActive != null; }

    /** 供服务端调用：把存档/读档任务投递到渲染线程，等待其完成并返回结果。 */
    public static boolean submitSaveLoad(String path, boolean save, long timeoutMs) {
        if (sActive == null) return false;
        SaveTask task = new SaveTask(path, save);
        sSaveQueue.offer(task);
        try {
            if (!task.done.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) return false;
            return task.result;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 不阻塞版本：自动存档用，投递即返回，不等待渲染线程完成。 */
    public static void postSaveLoad(String path, boolean save) {
        if (sActive == null) return;
        sSaveQueue.offer(new SaveTask(path, save));
    }

    /** 渲染线程：执行所有待处理的存档/读档任务（派发前无帧推进，安全）。 */
    private void drainSaveQueue() {
        SaveTask t;
        while ((t = sSaveQueue.poll()) != null) {
            try {
                t.result = t.save ? MgbaCore.nativeSaveState(t.path)
                                  : MgbaCore.nativeLoadState(t.path);
                if (!t.save && t.result) MgbaCore.nativeClearAudio();
            } catch (Throwable e) {
                Log.e(TAG, "save/load task error", e);
                t.result = false;
            } finally {
                t.done.countDown();
            }
        }
    }

    // ---------- SurfaceHolder.Callback ----------
    @Override
    public void surfaceCreated(SurfaceHolder h) {
        running = true;
        sFramesSinceInit = 0;
        // PSP GPU 直出：把 Surface 交给 native，EGL 绑定窗口后核心直接上屏
        if (sDirectHw) {
            try { MgbaCore.nativeAttachSurface(h.getSurface()); }
            catch (Throwable e) { Log.e(TAG, "attach surface failed", e); }
        }
        thread = new Thread(renderLoop, "emu-render");
        thread.start();
    }

    @Override
    public void surfaceChanged(SurfaceHolder h, int fmt, int width, int height) {
        // 直出模式下窗口尺寸变化由 EGL 在每帧 eglQuerySurface 动态读取，无需重建
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder h) {
        running = false;
        sPendingAutoLoad = null;
        boolean retry = true;
        while (retry) {
            try { if (thread != null) thread.join(1000); retry = false; }
            catch (InterruptedException e) { /* retry */ }
        }
        thread = null;
        directReady = false;
        if (sDirectHw) {
            try { MgbaCore.nativeDetachSurface(); }
            catch (Throwable e) { Log.e(TAG, "detach surface failed", e); }
        }
    }

    // ---------- render thread ----------
    private final Runnable renderLoop = new Runnable() {
        @Override
        public void run() {
            // 渲染线程提高调度优先级，尽量留在 A73 大核上，减少低速核心/后台线程抢占造成的抖动
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
            } catch (Throwable t) {
                try {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE);
                } catch (Throwable ignore) { /* keep default priority */ }
            }
            nextFrameNs = System.nanoTime();
            while (running) {
                Canvas c = null;
                try {
                    // Advance emulation on a FIXED 60fps clock, independent of
                    // lockCanvas/vsync jitter. Catch up at most a few frames so a
                    // slow surface never snowballs into a speed-up. Audio is
                    // produced inside nativeRunFrame and consumed by the audio
                    // thread — no blocking write here, so video stays smooth.
                    long now = System.nanoTime();
                    // 存档/读档任务在推进帧之前串行执行，保证 core 操作不并发
                    drainSaveQueue();
                    // 自动读档等核心预热若干帧、boot 完成后再执行，避免 PPSSPP 未就绪时读档崩溃
                    String autoLoad = sPendingAutoLoad;
                    if (autoLoad != null && sFramesSinceInit >= AUTOLOAD_WARMUP_FRAMES) {
                        sPendingAutoLoad = null;
                        try {
                            if (MgbaCore.nativeLoadState(autoLoad)) {
                                MgbaCore.nativeClearAudio();
                            } else {
                                // 存档与当前渲染后端不兼容（旧版无头档 / 软件↔硬件直出切换），
                                // 隔离为 .bad 避免每次进游戏都尝试读档；新自动存档会按当前后端重写。
                                java.io.File bad = new java.io.File(autoLoad + ".bad");
                                new java.io.File(autoLoad).renameTo(bad);
                                Log.w(TAG, "auto load rejected (incompatible state), quarantined");
                            }
                        } catch (Throwable e) { Log.e(TAG, "auto load error", e); }
                        nextFrameNs = System.nanoTime();
                    }
                    boolean didFrame = false;
                    if (paused) {
                        nextFrameNs = now; // don't accumulate a backlog while paused
                    } else {
                        int steps = 0;
                        while (now >= nextFrameNs && steps < sMaxCatchUp) {
                            for (int i = 0; i < speed; i++) MgbaCore.nativeRunFrame();
                            sFramesSinceInit++;
                            fpsFrameCnt++;
                            if (fpsWindowStart == 0) fpsWindowStart = now;
                            else if (now - fpsWindowStart >= 1_000_000_000L) {
                                sActualFps = (int) (fpsFrameCnt * 1_000_000_000L / (now - fpsWindowStart));
                                fpsFrameCnt = 0;
                                fpsWindowStart = now;
                            }
                            nextFrameNs += FRAME_NS;
                            steps++;
                        }
                        didFrame = steps > 0;
                        // 重平台不追帧时，让时钟紧贴真实时间，避免积压出「慢动作」
                        if (sMaxCatchUp == 1 && now > nextFrameNs) nextFrameNs = now;
                        if (now - nextFrameNs > FRAME_NS * 10) nextFrameNs = now; // resync after long stall
                    }

                    // GPU 直出：画面由 EGL 直接上屏（PSP 在核心 runFrame 内已完成，GBA/GB 在此
                    // 上传纹理 + 着色器缩放/锐化/扫描线/旋转 + eglSwapBuffers），
                    // 这里绝不能 lockCanvas（会与 EGL 争抢窗口），只推进帧与音频。
                    // 若 native 直出未建立（EGL 失败降级软件），nativePresent 返回 false，回退 Canvas 绘制避免黑屏。
                    if (sDirectHw) {
                        boolean ok;
                        if (!sDirectGba) {
                            // PSP：核心在 runFrame 内自行渲染并 swap，这里只查询直出是否可用
                            ok = MgbaCore.nativePresent(filter, sharp, crt, rotation);
                        } else if (didFrame || !directReady) {
                            // GBA：CPU 帧缓冲由 native 上传纹理并 swap；仅在核心产出新帧时做，
                            // 暂停/未到帧时间时绝不重复上传同一帧（重复 swap 会白等一个 vsync）
                            ok = MgbaCore.nativePresent(filter, sharp, crt, rotation);
                        } else {
                            ok = directReady;
                        }
                        directReady = ok;
                        if (ok) {
                        // 直出模式手机预览：仅浏览器打开“手机手柄”页拉流时才回读，
                        // 约 6fps 回读 + JPEG（不观看零开销）。
                        long pnow = System.currentTimeMillis();
                        if (pnow - lastPreviewCheckMs >= 250) {
                            lastPreviewCheckMs = pnow;
                            boolean want = FrameCache.isWatched();
                            if (want != previewWant) {
                                previewWant = want;
                                if (!sDirectGba) {
                                    try { MgbaCore.nativeSetPreviewWant(want); } catch (Throwable ignore) {}
                                }
                            }
                        }
                        if (previewWant && pnow - lastPreviewMs >= 150) {
                            int pw = MgbaCore.nativeVideoWidth();
                            int ph = MgbaCore.nativeVideoHeight();
                            if (pw > 0 && ph > 0) {
                                if (argb == null || argb.length < pw * ph) argb = new int[pw * ph];
                                int got = MgbaCore.nativeReadPreviewArgb(argb);
                                if (got == pw * ph) {
                                    vw = pw; vh = ph;
                                    // GBA 直出预览直接用原始帧：清晰度增强/CRT 已由投影端
                                    // GLES 着色器完成，这里再跑一遍 Java 卷积会拖慢渲染线程
                                    lastPreviewMs = pnow;
                                    publishFrame();
                                }
                            }
                        }
                        pacingSleep();
                        continue;
                        }
                    }

                    c = holder.lockCanvas();
                    if (c == null) { sleep(4); continue; }

                    ensureBitmap();
                    if (frameBmp != null) {
                        int got = MgbaCore.nativeReadFrameArgb(argb);
                        if (got == vw * vh) {
                            if (sharp > 0) applyEnhance(argb, vw, vh);
                            if (crt > 0) applyCrt(argb, vw, vh, crt);
                            frameBmp.setPixels(argb, 0, vw, 0, 0, vw, vh);
                        }
                        drawFrame(c, frameBmp);
                        publishFrame();
                    } else {
                        c.drawColor(Color.BLACK);
                    }
                } catch (Exception e) {
                    Log.e(TAG, "render error", e);
                } finally {
                    if (c != null) {
                        try { holder.unlockCanvasAndPost(c); }
                        catch (Exception ignore) { /* surface gone */ }
                    }
                }
                pacingSleep();
            }
        }
    };

    /**
     * 帧节奏休眠：核心跑满（落后于 60fps 时钟）时不再无条件 sleep(2)，立刻开始下一帧，
     * 把 CPU 全部留给模拟；只有确实提前完成时才按剩余时间休眠（最多 4ms，保证能及时响应暂停/退出）。
     */
    private void pacingSleep() {
        if (paused) { sleep(8); return; }
        long waitNs = nextFrameNs - System.nanoTime();
        if (waitNs > 1_500_000L) {
            long ms = waitNs / 1_000_000L;
            if (ms > 4) ms = 4;
            sleep(ms);
        } else if (waitNs > 0) {
            Thread.yield();
        }
    }

    /** Hand the current ARGB frame to FrameCache. Only a cheap int[] copy happens
     *  on this (render) thread; PNG encoding is done asynchronously so emulation
     *  and audio stay smooth. Throttled to ~60fps — the encoder thread (33fps)
     *  and the phone pull loop set the real ceiling, so don't starve them here. */
    private void publishFrame() {
        long now = System.currentTimeMillis();
        if (now - lastPublishMs < sPublishIntervalMs) return;
        lastPublishMs = now;
        if (argb == null) return;
        if (sDirectPost) {
            // N64 直出预览取自窗口后缓冲，native blit 已完成旋转/锐化/CRT，直接发布
            FrameCache.publishArgb(argb, vw, vh);
            return;
        }
        if (rotation == 90 || rotation == 270) {
            int pw = vh, ph = vw;
            if (rotArgb == null || rotArgb.length < pw * ph) rotArgb = new int[pw * ph];
            rotateArgb(argb, rotArgb, vw, vh, rotation);
            FrameCache.publishArgb(rotArgb, pw, ph);
        } else if (rotation == 180) {
            if (rotArgb == null || rotArgb.length < vw * vh) rotArgb = new int[vw * vh];
            rotateArgb(argb, rotArgb, vw, vh, 180);
            FrameCache.publishArgb(rotArgb, vw, vh);
        } else {
            FrameCache.publishArgb(argb, vw, vh);
        }
    }

    private void ensureBitmap() {
        int w = MgbaCore.nativeVideoWidth();
        int h = MgbaCore.nativeVideoHeight();
        if (w <= 0 || h <= 0) return;
        if (vw == w && vh == h && frameBmp != null) return;
        vw = w; vh = h;
        argb = new int[w * h];
        frameBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
    }

    private void drawFrame(Canvas c, Bitmap bmp) {
        int cw = c.getWidth(), ch = c.getHeight();
        c.drawColor(Color.BLACK);
        float gameAspect = (float) bmp.getWidth() / bmp.getHeight();
        int dw, dh;
        if (filter == FILTER_SHARP) {
            // 清晰像素（MiMiBit 风格）：整数倍缩放，每个游戏像素都是等大的实心方块，
            // 杜绝非整数倍拉伸造成的像素块大小不一和摩尔纹。取能放进屏幕的最大整数倍。
            int scale = Math.min(cw / bmp.getWidth(), ch / bmp.getHeight());
            if (scale < 1) scale = 1; // 屏幕比游戏还小时至少 1:1
            dw = bmp.getWidth() * scale;
            dh = bmp.getHeight() * scale;
        } else {
            // 怀旧 / 平滑：按比例铺满，最大化利用屏幕
            float screenAspect = (float) cw / ch;
            if (screenAspect > gameAspect) {
                dh = ch; dw = Math.round(ch * gameAspect);
            } else {
                dw = cw; dh = Math.round(cw / gameAspect);
            }
        }
        // 旋转 90/270 时宽高互换，目标尺寸也要跟着交换
        boolean quarter = (rotation == 90 || rotation == 270);
        int drawW = quarter ? dh : dw;
        int drawH = quarter ? dw : dh;
        int left = (cw - drawW) / 2, top = (ch - drawH) / 2;
        Rect dst = new Rect(left, top, left + drawW, top + drawH);
        try {
            if (rotation != 0) {
                c.save();
                // 以目标矩形中心为轴旋转
                float cx = left + drawW / 2f, cy = top + drawH / 2f;
                c.translate(cx, cy);
                c.rotate(rotation);
                // 旋转后绘制区域相对中心交换宽高：原 dw/dh 在旋转坐标系下
                Rect rDst = new Rect(-dw / 2, -dh / 2, dw / 2, dh / 2);
                c.drawBitmap(bmp, null, rDst, paint);
                c.restore();
            } else {
                c.drawBitmap(bmp, null, dst, paint);
            }
        } catch (Exception e) {
            Log.e(TAG, "drawBitmap error", e);
        }
    }

    /** 清晰度增强：轻度锐化(unsharp) + 对比度拉伸 + 提饱和度，就地处理 argb。
     *  注意：argb 同时用于投影显示和手机推流，两端都会受益。仅处理 RGB，保留 alpha。 */
    private void applyEnhance(int[] px, int w, int h) {
        int n = w * h;
        if (enhanceTmp == null || enhanceTmp.length < n) enhanceTmp = new int[n];
        System.arraycopy(px, 0, enhanceTmp, 0, n);
        int[] src = enhanceTmp;

        // 各档位：锐化强度、对比度(以128为中心)、饱和度系数
        final int amt, con, sat;
        switch (sharp) {
            case 1: amt = 90;  con = 110; sat = 108; break; // 弱
            case 2: amt = 160; con = 122; sat = 118; break; // 中(默认)
            default: amt = 250; con = 138; sat = 132; break; // 强
        }

        for (int y = 0; y < h; y++) {
            int row = y * w;
            int up = (y > 0) ? row - w : row;
            int dn = (y < h - 1) ? row + w : row;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                int c = src[i];
                int r = (c >> 16) & 0xFF, g = (c >> 8) & 0xFF, b = c & 0xFF;

                // 灰度（用于保亮度地提饱和度）
                int gray = (r * 77 + g * 150 + b * 29) >> 8;

                // 对比度拉伸：v = (v-128)*con/100 + 128
                r = clamp(((r - 128) * con) / 100 + 128);
                g = clamp(((g - 128) * con) / 100 + 128);
                b = clamp(((b - 128) * con) / 100 + 128);

                // 饱和度：v = gray + (v-gray)*sat/100
                r = clamp(gray + ((r - gray) * sat) / 100);
                g = clamp(gray + ((g - gray) * sat) / 100);
                b = clamp(gray + ((b - gray) * sat) / 100);

                // unsharp 锐化：v += amt/100 * (4*v - 邻居之和)，仅非边界像素
                if (x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                    int l = i - 1, rt = i + 1, u = up + x, d = dn + x;
                    int cr = (((src[l] >> 16) & 0xFF) + ((src[rt] >> 16) & 0xFF)
                            + ((src[u] >> 16) & 0xFF) + ((src[d] >> 16) & 0xFF));
                    int cg = (((src[l] >> 8) & 0xFF) + ((src[rt] >> 8) & 0xFF)
                            + ((src[u] >> 8) & 0xFF) + ((src[d] >> 8) & 0xFF));
                    int cb = ((src[l] & 0xFF) + (src[rt] & 0xFF) + (src[u] & 0xFF) + (src[d] & 0xFF));
                    r = clamp(r + ((4 * r - cr) * amt) / 400);
                    g = clamp(g + ((4 * g - cg) * amt) / 400);
                    b = clamp(b + ((4 * b - cb) * amt) / 400);
                }

                px[i] = (c & 0xFF000000) | (r << 16) | (g << 8) | b;
            }
        }
    }

    /** CRT 扫描线：每隔一行压暗，模拟 CRT 显像管的水平扫描线。就地处理 argb。
     *  档位 1/2/3 对应压暗强度递增；投影与手机端共用同一 argb，两端同步生效。 */
    private void applyCrt(int[] px, int w, int h, int level) {
        // 暗度系数：未被压暗行保持 100%；压暗行按档位取 82%/70%/58%
        final int dark;
        switch (level) {
            case 1: dark = 82; break;
            case 2: dark = 70; break;
            default: dark = 58; break;
        }
        for (int y = (h > 1 ? 1 : 0); y < h; y += 2) {
            int row = y * w;
            for (int x = 0; x < w; x++) {
                int i = row + x;
                int c = px[i];
                int r = ((c >> 16) & 0xFF) * dark / 100;
                int g = ((c >> 8) & 0xFF) * dark / 100;
                int b = (c & 0xFF) * dark / 100;
                px[i] = (c & 0xFF000000) | (r << 16) | (g << 8) | b;
            }
        }
    }

    /** 把 src(w×h) 按 deg 顺时针旋转写入 dst。90/270 时 dst 为 h×w，180 时为 w×h。 */
    private static void rotateArgb(int[] src, int[] dst, int w, int h, int deg) {
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = src[y * w + x];
                int dx, dy, dw;
                if (deg == 90) {
                    // 顺时针90：新坐标 (h-1-y, x)，新尺寸 h×w
                    dx = h - 1 - y; dy = x; dw = h;
                } else if (deg == 270) {
                    // 顺时针270：新坐标 (y, w-1-x)，新尺寸 h×w
                    dx = y; dy = w - 1 - x; dw = h;
                } else { // 180
                    dx = w - 1 - x; dy = h - 1 - y; dw = w;
                }
                dst[dy * dw + dx] = c;
            }
        }
    }

    private static int clamp(int v) { return v < 0 ? 0 : (v > 255 ? 255 : v); }

    private static void sleep(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException ignore) {}
    }
}
