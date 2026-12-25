package com.ajidou.projectorassistant;

import android.graphics.Bitmap;

import java.io.ByteArrayOutputStream;

/** Bridges emulator frames to the phone browser over HTTP.
 *  The render thread only does a cheap int[] copy. A dedicated daemon thread
 *  encodes PNG while a phone is watching. Bitmap/stream are reused across
 *  frames (single encoder thread) to avoid per-frame allocation / GC jank on
 *  low-end projector CPUs. */
public final class FrameCache {
    private static final Object LOCK = new Object();
    private static int[] pixels = new int[240 * 160];
    private static int pxW = 240, pxH = 160;
    private static volatile boolean hasFrame = false;
    private static volatile long lastFrameMs = 0L;

    private static volatile byte[] jpeg = null;
    private static volatile long lastRequestMs = 0L;
    // 每完成一次编码 +1，供 MJPEG 长连接推流检测「是否有新帧」
    private static volatile long encodedVersion = 0L;

    private static volatile boolean encoderStarted = false;

    // 手机推流帧率（每秒帧数），可通过 API 动态调整。默认 60fps。
    private static volatile int targetFps = 60;
    public static void setTargetFps(int fps) {
        if (fps < 5) fps = 5;
        if (fps > 120) fps = 120;
        targetFps = fps;
    }
    public static int getTargetFps() { return targetFps; }

    // Reused across encodes (single encoder thread) — no sync needed.
    private static Bitmap encodeBmp = null;
    private static ByteArrayOutputStream encodeBos = null;

    private FrameCache() {}

    /** Render thread: copy the ARGB frame into the shared buffer. Very cheap. */
    public static void publishArgb(int[] argb, int w, int h) {
        if (argb == null || w <= 0 || h <= 0) return;
        synchronized (LOCK) {
            if (pixels.length != argb.length) pixels = new int[argb.length];
            System.arraycopy(argb, 0, pixels, 0, argb.length);
            pxW = w; pxH = h;
            hasFrame = true;
        }
        lastFrameMs = System.currentTimeMillis();
        ensureEncoder();
    }

    /** HTTP thread: remember that a phone is watching right now. */
    public static void noteFrameRequest() {
        lastRequestMs = System.currentTimeMillis();
    }

    /** HTTP thread: latest encoded frame (may be a few ms stale). */
    public static byte[] getLatestJpeg() {
        return jpeg;
    }

    /** Incremented on every successful encode; MJPEG stream waits for changes. */
    public static long getEncodedVersion() {
        return encodedVersion;
    }

    /** True while a phone/browser is actively watching the preview. */
    public static boolean isWatched() {
        return lastRequestMs > 0 && (System.currentTimeMillis() - lastRequestMs) < 3000L;
    }

    /** True while frames are being produced recently (within 1.5s). */
    public static boolean isRunning() {
        return lastFrameMs > 0 && (System.currentTimeMillis() - lastFrameMs) < 1500L;
    }

    private static void ensureEncoder() {
        if (encoderStarted) return;
        synchronized (LOCK) {
            if (encoderStarted) return;
            encoderStarted = true;
        }
        Thread t = new Thread(new Encoder(), "frame-encoder");
        t.setDaemon(true);
        t.start();
    }

    private static final class Encoder implements Runnable {
        @Override
        public void run() {
            while (true) {
                try {
                    long now = System.currentTimeMillis();
                    // Only encode while a viewer is active and frames are fresh.
                    if (hasFrame && isRunning() && (now - lastRequestMs) < 3000) {
                        long t0 = System.currentTimeMillis();
                        byte[] j = encode();
                        if (j != null) { jpeg = j; encodedVersion++; }
                        long cost = System.currentTimeMillis() - t0;
                        // 按目标帧率计算每帧间隔，编码耗时另计。
                        long targetMs = 1000L / targetFps;
                        long wait = targetMs - cost;
                        Thread.sleep(wait > 2 ? wait : 2);
                    } else {
                        Thread.sleep(200);
                    }
                } catch (Throwable t) {
                    try { Thread.sleep(300); } catch (InterruptedException ignore) {}
                }
            }
        }

        private byte[] encode() {
            int[] copy; int w, h;
            synchronized (LOCK) {
                if (!hasFrame) return null;
                copy = pixels.clone();
                w = pxW; h = pxH;
            }
            try {
                // Reuse Bitmap + stream instead of allocating every frame.
                if (encodeBmp == null || encodeBmp.getWidth() != w || encodeBmp.getHeight() != h) {
                    if (encodeBmp != null) encodeBmp.recycle();
                    encodeBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                }
                encodeBmp.setPixels(copy, 0, w, 0, 0, w, h);
                if (encodeBos == null) encodeBos = new ByteArrayOutputStream(w * h / 4);
                else encodeBos.reset();
                // 手机预览用 JPEG（质量 80）：投影仪 32 位 CPU 上比 WebP 编码快得多
                // （实测 WebP 无损数百 ms、有损也偏重），JPEG 仅十几 ms，手机手柄页流畅。
                // 仅观看时编码，不观看零开销。
                if (!encodeBmp.compress(Bitmap.CompressFormat.JPEG, 65, encodeBos)) return null;
                return encodeBos.toByteArray();
            } catch (Throwable t) {
                return null;
            }
        }
    }
}
