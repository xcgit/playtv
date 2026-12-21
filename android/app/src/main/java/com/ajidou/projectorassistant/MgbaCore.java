package com.ajidou.projectorassistant;

import java.nio.ByteBuffer;

/** Thin wrapper over the native mGBA JNI bridge. */
public final class MgbaCore {
    static { System.loadLibrary("projemu"); }

    // GBA key bits
    public static final int KEY_A = 0, KEY_B = 1, KEY_SELECT = 2, KEY_START = 3;
    public static final int KEY_RIGHT = 4, KEY_LEFT = 5, KEY_UP = 6, KEY_DOWN = 7;
    public static final int KEY_R = 8, KEY_L = 9;
    public static final int KEY_X = 10, KEY_Y = 11; // PSP △/□、NDS X/Y

    public static native boolean nativeInit(String romPath, String savePath);
    /** 为 PSP(PPSSPP) 核心设置可写系统目录与存档目录，须在 nativeInit 之前调用。 */
    public static native void nativeSetDirs(String systemDir, String saveDir, String libDir);
    public static native void nativeDeinit();
    public static native ByteBuffer nativeVideoBuffer();
    public static native int nativeVideoWidth();
    public static native int nativeVideoHeight();
    /** 把帧缓冲转成 ARGB_8888 int[]，返回写入像素数（绕开 GLES 的 Canvas 渲染路径） */
    public static native int nativeReadFrameArgb(int[] out);
    public static native void nativeSetKeys(int mask);
    // 手机手柄按键（与物理按键独立，两路 OR 合并；1.2s 无心跳自动松开）
    public static native void nativeSetPhoneKeys(int mask);
    public static native void nativeClearPhoneKeys();
    /** NDS 触摸屏：x/y 归一化 0..255 */
    public static native void nativeSetTouch(int x, int y, boolean pressed);
    public static native void nativeRunFrame();
    public static native int nativeSampleRate();
    public static native int nativeReadAudio(short[] out);
    public static native void nativeClearAudio();
    public static native boolean nativeSaveState(String path);
    public static native boolean nativeLoadState(String path);
    /** 诊断：返回当前核心渲染状态（平台/尺寸/像素格式/帧数/首像素） */
    public static native String nativeDiag();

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
