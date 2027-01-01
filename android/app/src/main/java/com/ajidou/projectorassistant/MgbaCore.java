package com.ajidou.projectorassistant;

import java.nio.ByteBuffer;

/** Thin wrapper over the native mGBA JNI bridge. */
public final class MgbaCore {
    static { System.loadLibrary("projemu"); }

    // GBA key bits
    public static final int KEY_A = 0, KEY_B = 1, KEY_SELECT = 2, KEY_START = 3;
    public static final int KEY_RIGHT = 4, KEY_LEFT = 5, KEY_UP = 6, KEY_DOWN = 7;
    public static final int KEY_R = 8, KEY_L = 9;
    public static final int KEY_X = 10, KEY_Y = 11; // PSP △/□、N64 C↑/C↓（周边按键或虚拟键）
    public static final int KEY_L2 = 12, KEY_R2 = 13; // N64 Z / R 肩（实体手柄 L2/R2 默认映射）

    public static native boolean nativeInit(String romPath, String savePath);
    /** 为 PSP(PPSSPP) 核心设置可写系统目录与存档目录，须在 nativeInit 之前调用。 */
    public static native void nativeSetDirs(String systemDir, String saveDir, String libDir);
    public static native void nativeDeinit();
    public static native ByteBuffer nativeVideoBuffer();
    public static native int nativeVideoWidth();
    public static native int nativeVideoHeight();
    /** 把帧缓冲转成 ARGB_8888 int[]，返回写入像素数（绕开 GLES 的 Canvas 渲染路径） */
    public static native int nativeReadFrameArgb(int[] out);
    /** 直出模式手机预览：取一帧回读画面转 ARGB（仅在看流时有效），无新帧返回 0 */
    public static native int nativeReadPreviewArgb(int[] out);
    /** 通知 native 是否有手机在观看预览（false 时停止回读，零开销） */
    public static native void nativeSetPreviewWant(boolean on);
    public static native void nativeSetKeys(int mask);
    /** 读取当前实体手柄按键位掩码（供浏览器手柄页实时回显核对映射） */
    public static native int nativeGetHwKeys();
    // 手机手柄按键（与物理按键独立，两路 OR 合并；1.2s 无心跳自动松开）
    public static native void nativeSetPhoneKeys(int mask);
    public static native void nativeClearPhoneKeys();
    /** 触摸屏（仅旧 NDS 使用，保留无害）：x/y 归一化 0..255 */
    public static native void nativeSetTouch(int x, int y, boolean pressed);
    public static native void nativeRunFrame();
    public static native int nativeSampleRate();
    public static native int nativeReadAudio(short[] out);
    public static native void nativeClearAudio();
    public static native boolean nativeSaveState(String path);
    public static native boolean nativeLoadState(String path);
    /** 诊断：返回当前核心渲染状态（平台/尺寸/像素格式/帧数/首像素） */
    public static native String nativeDiag();
    /** 诊断：返回最近一次加载失败的具体原因 */
    public static native String nativeLastError();
    /** PSP 性能档：0 流畅(自动跳帧) / 1 均衡 / 2 画质(不跳帧)，须在 nativeInit 之前调用 */
    public static native void nativeSetPerfMode(int mode);
    public static native int nativeGetPerfMode();
    public static native void nativeSetHwRender(int on);
    /** N64 mupen64plus CPU 核心：true=动态重编译 JIT（快）/ false=缓存解释器（稳），须在 nativeInit 之前调用 */
    public static native void nativeSetN64Cpu(boolean on);
    /** N64 GLideN64 多线程渲染：模拟与 GL 渲染分两个核心并行（提性能但增输入延迟），须在 nativeInit 之前调用 */
    public static native void nativeSetN64Threaded(boolean on);
    /** N64 低分辨率渲染：true=320x240（省 GPU）/ false=640x480，须在 nativeInit 之前调用 */
    public static native void nativeSetN64LowRes(boolean on);
    public static native int nativeGetHwRender();
    public static native String nativeHwRenderer();
    /** GBA/GB GPU 直出：上传当前帧纹理、着色器后处理后直接上屏；返回 false 需回退 Canvas。
     *  PSP 直出的上屏在核心 runFrame 内完成，这里只返回直出是否可用。 */
    public static native boolean nativePresent(int filter, int sharp, int crt, int rotation);
    /** GPU 直出：把 SurfaceView 的 Surface 交给 EGL 桥接（PSP / GBA 共用），零 CPU 回读 */
    public static native void nativeAttachSurface(Object surface);
    public static native void nativeDetachSurface();
    /** GPU 直出是否真正建立；false 表示已降级软件，需回退 Canvas 绘制 */
    public static native boolean nativeIsDirectActive();
    /** 返回上次 native 崩溃现场（阶段/信号/地址），无崩溃时为空串 */
    public static native String nativeCrashReport();

    // 即时回溯（rewind）—— 默认关闭，按需开启
    public static native void nativeRewindEnable(boolean enable);
    public static native void nativeRewindInit();
    public static native void nativeRewindAppend();
    public static native boolean nativeRewindStep();
    public static native boolean nativeCanRewind();

    // 金手指（cheats）
    public static native boolean nativeCheatAdd(String code);
    public static native void nativeCheatClear();
    public static native void nativeCheatSetEnabled(boolean enabled);

    public static int key(int k) { return 1 << k; }
}
