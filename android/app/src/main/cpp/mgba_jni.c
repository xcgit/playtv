// JNI bridge over the mGBA core (libmgba). Minimal surface:
// init / framebuffer / runFrame / audio / keys / savestate / teardown.
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>

#include <mgba/core/core.h>
#include <mgba/core/interface.h>
#include <mgba/core/config.h>
#include <mgba/core/version.h>
#include <mgba/core/blip_buf.h>
#include <mgba/core/serialize.h>
#include <mgba/core/rewind.h>
#include <mgba/core/cheats.h>
#include <mgba-util/vfs.h>
#include <mgba/gba/interface.h>
#include "gba_gles.h"

#define LOG_TAG "mgba_jni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// ---- PSP (PPSSPP libretro) backend interface ----
// Routed by ROM extension; keeps the same JNI surface so the Java layer is unchanged.
extern bool psp_init(const char* romPath, const char* saveDir, const char* systemDir);
extern void psp_deinit(void);
extern void psp_run_frame(void);
extern int psp_video_width(void);
extern int psp_video_height(void);
extern bool psp_has_video(void);
extern int psp_read_frame_argb(jint* dst, jsize cap);
extern int psp_read_preview_argb(jint* dst, jsize cap);
extern void psp_set_preview_want(int on);
extern void psp_set_keys(uint32_t mask);
extern uint32_t psp_get_hw_keys(void);
extern void psp_set_phone_keys(uint32_t mask);
extern void psp_clear_phone_keys(void);
extern void psp_set_touch(int x, int y, bool pressed);
extern int psp_sample_rate(void);
extern int psp_read_audio(jshort* out, jsize cap);
extern const char* psp_diag(void);
extern const char* psp_last_error(void);
extern const char* psp_crash_report(void);
extern void psp_set_perf_mode(int mode);
extern int psp_get_perf_mode(void);
extern void psp_set_hw_render(int on);
extern void psp_set_nds_jit(int on);
extern void psp_set_nds_threaded(int on);
extern int psp_get_hw_render(void);
extern const char* psp_hw_renderer(void);
extern void psp_attach_window(void* nativeWindow);
extern void psp_detach_window(void);
extern bool psp_is_direct_active(void);
extern void psp_clear_audio(void);
extern bool psp_save_state(const char* path);
extern bool psp_load_state(const char* path);
extern void psp_reset(void);
extern bool psp_is_nds(void);
extern bool psp_nds_present(int filter, int sharp, int crt, int rotation);
static bool sIsPsp = false;
static bool sIsNds = false;   // libretro 平台中的 NDS（melonDS）：走 gba_gles RGB565 纹理直出
static bool sLastWasPsp = false;
static char sSystemDir[512] = {0};
static char sSaveDir[512] = {0};
static char sLibDir[512] = {0};

#define SAMPLE_RATE 48000
#define AUDIO_SCRATCH 8192
// 手机手柄按键超时：超过此毫秒数未收到手机心跳则自动松开，防止断网/关页后按键卡死
#define PHONE_KEY_TIMEOUT_MS 1200

// GBA key bit positions (GBA_KEY_*)
enum {
    KEY_A = 0, KEY_B = 1, KEY_SELECT = 2, KEY_START = 3,
    KEY_RIGHT = 4, KEY_LEFT = 5, KEY_UP = 6, KEY_DOWN = 7,
    KEY_R = 8, KEY_L = 9
};

static struct {
    struct mCore* core;
    color_t* video;
    unsigned vw, vh;
    struct VFile* saveVf;
    int16_t audio[AUDIO_SCRATCH * 2];
    int audioAvail;
    struct mCoreRewindContext rewind;
    bool rewindReady;
    bool rewindActive;   // 回溯是否启用（默认关闭，避免每帧存档拖死渲染线程）
    int frameCounter;    // 用于回溯降频采样
    uint32_t hwKeys;     // 物理按键 / 投影仪触屏虚拟键
    uint32_t phoneKeys;  // 手机手柄按键（两路 OR 合并）
    int64_t phoneKeysAt; // 手机按键最近更新时间（单调时钟 ms），用于超时保护
} g;

static int64_t monoNowMs(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

static bool isPspRom(const char* path) {
    if (!path) return false;
    const char* dot = strrchr(path, '.');
    if (!dot) return false;
    char ext[16] = {0};
    size_t i = 0;
    const char* p = dot + 1;
    while (*p && i < sizeof(ext) - 1) { ext[i++] = (*p >= 'A' && *p <= 'Z') ? (*p + 32) : *p; p++; }
    // libretro-backed formats: PSP, PS1, NDS. Bridge picks the exact core by ext.
    return !strcmp(ext, "iso") || !strcmp(ext, "cso") || !strcmp(ext, "zso")
        || !strcmp(ext, "pbp") || !strcmp(ext, "elf") || !strcmp(ext, "prx")
        || !strcmp(ext, "bin") || !strcmp(ext, "cue") || !strcmp(ext, "chd")
        || !strcmp(ext, "ccd") || !strcmp(ext, "img") || !strcmp(ext, "toc")
        || !strcmp(ext, "m3u") || !strcmp(ext, "nds") || !strcmp(ext, "ds")
        || !strcmp(ext, "srl");
}

static bool isNdsRomExt(const char* path) {
    if (!path) return false;
    const char* dot = strrchr(path, '.');
    if (!dot) return false;
    char ext[8] = {0};
    size_t i = 0;
    const char* p = dot + 1;
    while (*p && i < sizeof(ext) - 1) { ext[i++] = (*p >= 'A' && *p <= 'Z') ? (*p + 32) : *p; p++; }
    return !strcmp(ext, "nds") || !strcmp(ext, "ds") || !strcmp(ext, "srl");
}

// Java calls this before nativeInit to hand over writable dirs for the PSP core.
JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetDirs(JNIEnv* env, jobject thiz,
        jstring jSystemDir, jstring jSaveDir, jstring jLibDir) {
    sSystemDir[0] = 0;
    sSaveDir[0] = 0;
    sLibDir[0] = 0;
    if (jSystemDir) {
        const char* s = (*env)->GetStringUTFChars(env, jSystemDir, NULL);
        snprintf(sSystemDir, sizeof(sSystemDir), "%s", s);
        (*env)->ReleaseStringUTFChars(env, jSystemDir, s);
    }
    if (jSaveDir) {
        const char* s = (*env)->GetStringUTFChars(env, jSaveDir, NULL);
        snprintf(sSaveDir, sizeof(sSaveDir), "%s", s);
        (*env)->ReleaseStringUTFChars(env, jSaveDir, s);
    }
    if (jLibDir) {
        const char* s = (*env)->GetStringUTFChars(env, jLibDir, NULL);
        snprintf(sLibDir, sizeof(sLibDir), "%s", s);
        (*env)->ReleaseStringUTFChars(env, jLibDir, s);
    }
}

// Append newly generated stereo samples into g.audio without dropping what a
// slow consumer hasn't read yet. When the buffer is full, drop the OLDEST frames
// (compact to front) so newly generated audio always fits -> continuous sound.
static void drainAudio(void) {
    if (!g.core) return;
    struct blip_t* left = g.core->getAudioChannel(g.core, 0);
    struct blip_t* right = g.core->getAudioChannel(g.core, 1);
    if (!left || !right) return;

    int avail = blip_samples_avail(left); // stereo frames available
    if (avail <= 0) return;

    const int capShorts = AUDIO_SCRATCH * 2;          // buffer capacity in shorts
    if (avail > AUDIO_SCRATCH) avail = AUDIO_SCRATCH; // never read more than capacity
    int needShorts = avail * 2;

    // If not enough room, compact by dropping the oldest (front) frames.
    if (g.audioAvail + needShorts > capShorts) {
        int keep = capShorts - needShorts;            // shorts of oldest data to keep
        if (keep < 0) keep = 0;
        int drop = g.audioAvail - keep;               // shorts to drop from front
        if (drop > 0) {
            memmove(g.audio, g.audio + drop, (size_t) keep * sizeof(int16_t));
            g.audioAvail = keep;
        }
    }

    int off = g.audioAvail; // short offset (interleaved L,R)
    blip_read_samples(left, g.audio + off, avail, 1);
    blip_read_samples(right, g.audio + off + 1, avail, 1);
    g.audioAvail += avail * 2;
}

static void teardown(void) {
    g.rewindActive = false;
    g.frameCounter = 0;
    g.hwKeys = 0;
    g.phoneKeys = 0;
    if (g.rewindReady) {
        mCoreRewindContextDeinit(&g.rewind);
        g.rewindReady = false;
    }
    if (g.core) {
        g.core->deinit(g.core);
        g.core = NULL;
    }
    if (g.saveVf) {
        g.saveVf->close(g.saveVf);
        g.saveVf = NULL;
    }
    free(g.video);
    g.video = NULL;
    g.vw = g.vh = 0;
    g.audioAvail = 0;
}

JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeInit(JNIEnv* env, jobject thiz,
        jstring jRomPath, jstring jSavePath) {
    teardown();
    sIsPsp = false;
    sIsNds = false;
    sLastWasPsp = false;

    const char* romPathRaw = (*env)->GetStringUTFChars(env, jRomPath, NULL);
    bool psp = isPspRom(romPathRaw);
    if (psp) {
        sLastWasPsp = true;
        sIsNds = isNdsRomExt(romPathRaw);
        // PPSSPP needs a writable system dir (assets copied there by Java) and a
        // save dir for memstick/savestate. savePath's parent is a good save dir.
        char saveDir[512] = {0};
        const char* slash = strrchr(romPathRaw, '/');
        if (slash) {
            size_t n = (size_t)(slash - romPathRaw);
            if (n < sizeof(saveDir)) { memcpy(saveDir, romPathRaw, n); saveDir[n] = 0; }
        }
        const char* useSave = sSaveDir[0] ? sSaveDir : (saveDir[0] ? saveDir : "/sdcard");
        LOGI("routing to PSP backend: %s", romPathRaw);
        if (sLibDir[0]) setenv("AJD_NATIVE_LIB_DIR", sLibDir, 1);
        bool ok = psp_init(romPathRaw, useSave, sSystemDir[0] ? sSystemDir : "/sdcard");
        (*env)->ReleaseStringUTFChars(env, jRomPath, romPathRaw);
        sIsPsp = ok;
        return ok ? JNI_TRUE : JNI_FALSE;
    }
    (*env)->ReleaseStringUTFChars(env, jRomPath, romPathRaw);

    const char* romPath = (*env)->GetStringUTFChars(env, jRomPath, NULL);
    struct VFile* rom = VFileOpen(romPath, O_RDONLY);
    (*env)->ReleaseStringUTFChars(env, jRomPath, romPath);
    if (!rom) {
        LOGE("cannot open ROM");
        return JNI_FALSE;
    }

    struct mCore* core = mCoreFindVF(rom);
    if (!core) {
        LOGE("unrecognized ROM");
        rom->close(rom);
        return JNI_FALSE;
    }
    if (!core->init(core)) {
        LOGE("core init failed");
        rom->close(rom);
        core->deinit(core);
        return JNI_FALSE;
    }

    mCoreInitConfig(core, NULL);
    // Game Boy / Color: disable SGB borders so GB games stay at 160x144
    if (core->platform(core) == mPLATFORM_GB) {
        mCoreConfigSetIntValue(&core->config, "sgb.borders", 0);
        core->reloadConfigOption(core, "sgb.borders", &core->config);
    }

    unsigned w, h;
    core->desiredVideoDimensions(core, &w, &h);
    color_t* video = calloc((size_t) w * h, sizeof(color_t));
    core->setVideoBuffer(core, video, w);
    core->setAudioBufferSize(core, 2048);
    blip_set_rates(core->getAudioChannel(core, 0), core->frequency(core), SAMPLE_RATE);
    blip_set_rates(core->getAudioChannel(core, 1), core->frequency(core), SAMPLE_RATE);

    if (!core->loadROM(core, rom)) {
        LOGE("loadROM failed");
        rom->close(rom);
        core->deinit(core);
        free(video);
        return JNI_FALSE;
    }

    struct VFile* saveVf = NULL;
    if (jSavePath) {
        const char* savePath = (*env)->GetStringUTFChars(env, jSavePath, NULL);
        saveVf = VFileOpen(savePath, O_RDWR | O_CREAT);
        if (!saveVf) saveVf = VFileOpen(savePath, O_RDONLY);
        (*env)->ReleaseStringUTFChars(env, jSavePath, savePath);
        if (saveVf) core->loadSave(core, saveVf);
    }

    core->reset(core);

    g.core = core;
    g.video = video;
    g.vw = w;
    g.vh = h;
    g.saveVf = saveVf;
    g.audioAvail = 0;

    // 即时回溯默认关闭：rewind 每帧需完整存档+diff，投影仪弱 CPU 上会拖死渲染线程导致无响应。
    // 改由用户在工具箱主动开启时才初始化并降频记录。
    memset(&g.rewind, 0, sizeof(g.rewind));
    g.rewindReady = false;
    g.rewindActive = false;
    g.frameCounter = 0;
    g.hwKeys = 0;
    g.phoneKeys = 0;
    g.phoneKeysAt = 0;

    LOGI("core up: %ux%u freq=%d", w, h, core->frequency(core));
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeDeinit(JNIEnv* env, jobject thiz) {
    if (sIsPsp) {
        // NDS 直出用的是 gba_gles 的 EGL surface：退出时先释放（幂等，surfaceDestroyed 再调也安全）
        if (sIsNds) gba_gles_detach();
        psp_deinit();
        sIsPsp = false;
        sIsNds = false;
        return;
    }
    sIsNds = false;
    teardown();
}

JNIEXPORT jobject JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeVideoBuffer(JNIEnv* env, jobject thiz) {
    if (sIsPsp) return NULL; // PSP screenshot path uses nativeReadFrameArgb instead
    if (!g.video) return NULL;
    return (*env)->NewDirectByteBuffer(env, g.video, (jlong) g.vw * g.vh * sizeof(color_t));
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeVideoWidth(JNIEnv* env, jobject thiz) {
    if (sIsPsp) return psp_video_width();
    return (jint) g.vw;
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeVideoHeight(JNIEnv* env, jobject thiz) {
    if (sIsPsp) return psp_video_height();
    return (jint) g.vh;
}

// 把 mGBA 帧缓冲(内存字节序 R,G,B,A)转成 Android ARGB_8888 int[]，返回写入像素数。
// GPU 直出模式下仅在手机预览/软件回退路径按需调用，平时由 gba_gles 直接上传纹理。
static int gba_copy_frame_argb(JNIEnv* env, jintArray out) {
    if (!g.video) return 0;
    jsize cap = (*env)->GetArrayLength(env, out);
    jsize n = (jsize) g.vw * (jsize) g.vh;
    if (n > cap) n = cap;
    jint* dst = (*env)->GetIntArrayElements(env, out, NULL);
    if (!dst) return 0;
    uint32_t* src = (uint32_t*) g.video;
    for (jsize i = 0; i < n; i++) {
        uint32_t v = src[i];
        uint32_t r = v & 0xFFu;
        uint32_t gg = (v >> 8) & 0xFFu;
        uint32_t b = (v >> 16) & 0xFFu;
        dst[i] = (jint) (0xFF000000u | (r << 16) | (gg << 8) | b);
    }
    (*env)->ReleaseIntArrayElements(env, out, dst, 0);
    return n;
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeReadFrameArgb(JNIEnv* env, jobject thiz, jintArray out) {
    if (sIsPsp) {
        jsize cap = (*env)->GetArrayLength(env, out);
        jint* dst = (*env)->GetIntArrayElements(env, out, NULL);
        if (!dst) return 0;
        int n = psp_read_frame_argb(dst, cap);
        (*env)->ReleaseIntArrayElements(env, out, dst, 0);
        return n;
    }
    return gba_copy_frame_argb(env, out);
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetKeys(JNIEnv* env, jobject thiz, jint mask) {
    if (sIsPsp) { psp_set_keys((uint32_t) mask); return; }
    g.hwKeys = (uint32_t) mask;
    if (g.core) g.core->setKeys(g.core, g.hwKeys | g.phoneKeys);
}

// 实体手柄按键回显：返回物理按键 mask（手机手柄之外的一路，用于浏览器核对映射）
JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeGetHwKeys(JNIEnv* env, jobject thiz) {
    if (sIsPsp) return (jint) psp_get_hw_keys();
    return (jint) g.hwKeys;
}

// 手机手柄：设置手机按键 mask（与物理按键独立，两路 OR 合并）
JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetPhoneKeys(JNIEnv* env, jobject thiz, jint mask) {
    if (sIsPsp) { psp_set_phone_keys((uint32_t) mask); return; }
    g.phoneKeys = (uint32_t) mask;
    g.phoneKeysAt = monoNowMs();
    if (g.core) g.core->setKeys(g.core, g.hwKeys | g.phoneKeys);
}

// 手机手柄：清除所有手机按键（关页/停玩时调用）
JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeClearPhoneKeys(JNIEnv* env, jobject thiz) {
    if (sIsPsp) { psp_clear_phone_keys(); return; }
    g.phoneKeys = 0;
    if (g.core) g.core->setKeys(g.core, g.hwKeys);
}

// NDS touch screen: x/y normalized 0..255, pressed flag.
JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetTouch(JNIEnv* env, jobject thiz,
        jint x, jint y, jboolean pressed) {
    if (sIsPsp) psp_set_touch((int) x, (int) y, pressed == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeRunFrame(JNIEnv* env, jobject thiz) {
    if (sIsPsp) { psp_run_frame(); return; }
    if (!g.core) return;
    // 手机手柄超时保护：超过 1.2s 没收到心跳，自动松开所有手机按键，防止卡死。
    if (g.phoneKeys != 0 && (monoNowMs() - g.phoneKeysAt) > PHONE_KEY_TIMEOUT_MS) {
        g.phoneKeys = 0;
        g.core->setKeys(g.core, g.hwKeys);
    }
    // 回溯默认关闭；仅在用户主动开启后降频采样（每 4 帧一次），避免每帧完整存档拖慢渲染。
    if (g.rewindActive && g.rewindReady) {
        if ((++g.frameCounter % 4) == 0) mCoreRewindAppend(&g.rewind, g.core);
    }
    g.core->runFrame(g.core);
    drainAudio();
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSampleRate(JNIEnv* env, jobject thiz) {
    if (sIsPsp) return psp_sample_rate();
    return SAMPLE_RATE;
}

JNIEXPORT jstring JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeDiag(JNIEnv* env, jobject thiz) {
    if (sIsPsp) return (*env)->NewStringUTF(env, psp_diag());
    char buf[192];
    snprintf(buf, sizeof(buf), "gba-core %ux%u %s", g.vw, g.vh, gba_gles_info());
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetPerfMode(JNIEnv* env, jobject thiz, jint mode) {
    psp_set_perf_mode((int) mode);
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeGetPerfMode(JNIEnv* env, jobject thiz) {
    return psp_get_perf_mode();
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetNdsJit(JNIEnv* env, jobject thiz, jboolean on) {
    psp_set_nds_jit(on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetNdsThreaded(JNIEnv* env, jobject thiz, jboolean on) {
    psp_set_nds_threaded(on ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetHwRender(JNIEnv* env, jobject thiz, jint on) {
    psp_set_hw_render((int) on);
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeGetHwRender(JNIEnv* env, jobject thiz) {
    return psp_get_hw_render();
}

JNIEXPORT jstring JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeHwRenderer(JNIEnv* env, jobject thiz) {
    return (*env)->NewStringUTF(env, psp_hw_renderer());
}

// GPU 直出：把 SurfaceView 的 Surface 转成 ANativeWindow 交给 EGL 桥接
// （PSP 走 psp_libretro 的 EGL 状态，GBA/GB 走 gba_gles 的 GLES2 纹理直出）。
// 注意 ANativeWindow_fromSurface 会 acquire 一个引用，由对应 detach 释放。
JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeAttachSurface(JNIEnv* env, jobject thiz, jobject surface) {
    if (!surface) {
        if (sIsPsp && !sIsNds) psp_detach_window(); else gba_gles_detach();
        return;
    }
    ANativeWindow* win = ANativeWindow_fromSurface(env, surface);
    LOGI("nativeAttachSurface: win=%p psp=%d nds=%d", (void*) win, sIsPsp ? 1 : 0, sIsNds ? 1 : 0);
    if (sIsPsp && !sIsNds) psp_attach_window((void*) win);
    else gba_gles_attach((void*) win);
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeDetachSurface(JNIEnv* env, jobject thiz) {
    if (sIsPsp && !sIsNds) psp_detach_window();
    else gba_gles_detach();
}

// GBA/GB/NDS GPU 直出：上传当前帧纹理 + 着色器后处理后 eglSwapBuffers 上屏。
//   GBA/GB：mGBA RGBA 帧缓冲；NDS：melonDS RGB565 帧缓冲（GL_UNSIGNED_SHORT_5_6_5）。
// PSP 直出的上屏发生在核心 runFrame 内部（eglSwapBuffers），这里只报告是否直出可用。
JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativePresent(JNIEnv* env, jobject thiz,
        jint filter, jint sharp, jint crt, jint rotation) {
    if (sIsPsp) {
        if (sIsNds) {
            return psp_nds_present((int) filter, (int) sharp, (int) crt, (int) rotation)
                   ? JNI_TRUE : JNI_FALSE;
        }
        return psp_is_direct_active() ? JNI_TRUE : JNI_FALSE;
    }
    if (!g.video) return JNI_FALSE;
    return gba_gles_present(g.video, (int) g.vw, (int) g.vh,
            (int) filter, (int) sharp, (int) crt, (int) rotation) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeReadPreviewArgb(JNIEnv* env, jobject thiz, jintArray out) {
    if (!sIsPsp) return gba_copy_frame_argb(env, out);
    jsize cap = (*env)->GetArrayLength(env, out);
    jint* dst = (*env)->GetIntArrayElements(env, out, NULL);
    if (!dst) return 0;
    // NDS 直出：预览帧直接取 CPU 帧缓冲（RGB565 按需转 ARGB），与 GBA 预览路径一致
    int n = sIsNds ? psp_read_frame_argb(dst, cap) : psp_read_preview_argb(dst, cap);
    (*env)->ReleaseIntArrayElements(env, out, dst, 0);
    return n;
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSetPreviewWant(JNIEnv* env, jobject thiz, jboolean on) {
    if (sIsPsp && !sIsNds) psp_set_preview_want(on ? 1 : 0);
}

JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeIsDirectActive(JNIEnv* env, jobject thiz) {
    if (sIsPsp) {
        if (sIsNds) return gba_gles_active() ? JNI_TRUE : JNI_FALSE;
        return psp_is_direct_active() ? JNI_TRUE : JNI_FALSE;
    }
    return gba_gles_active() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeCrashReport(JNIEnv* env, jobject thiz) {
    return (*env)->NewStringUTF(env, psp_crash_report());
}

JNIEXPORT jstring JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeLastError(JNIEnv* env, jobject thiz) {
    // PSP/PS1/NDS：成功时返回空串；失败时返回具体原因（如核心库架构不匹配）
    if (sLastWasPsp) return (*env)->NewStringUTF(env, psp_last_error());
    return (*env)->NewStringUTF(env, "GBA 核心无法识别该 ROM（格式不支持或文件损坏）");
}

JNIEXPORT jint JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeReadAudio(JNIEnv* env, jobject thiz, jshortArray out) {
    if (sIsPsp) {
        jsize cap = (*env)->GetArrayLength(env, out);
        jshort* dst = (*env)->GetShortArrayElements(env, out, NULL);
        if (!dst) return 0;
        int n = psp_read_audio(dst, cap);
        (*env)->ReleaseShortArrayElements(env, out, dst, 0);
        return n;
    }
    if (g.audioAvail <= 0) return 0;
    jsize cap = (*env)->GetArrayLength(env, out);
    int n = g.audioAvail;
    if (n > cap) n = cap;
    (*env)->SetShortArrayRegion(env, out, 0, n, g.audio);
    // 关键：消费已读出的样本，剩余数据前移并递减计数。
    // 否则 audioAvail 永不下降，Java 层 while(nativeReadAudio()>0) 会死循环卡住渲染线程。
    int remain = g.audioAvail - n;
    if (remain > 0) {
        memmove(g.audio, g.audio + n, (size_t) remain * sizeof(int16_t));
    }
    g.audioAvail = remain;
    return n;
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeClearAudio(JNIEnv* env, jobject thiz) {
    if (sIsPsp) { psp_clear_audio(); return; }
    g.audioAvail = 0;
    if (g.core) {
        struct blip_t* left = g.core->getAudioChannel(g.core, 0);
        struct blip_t* right = g.core->getAudioChannel(g.core, 1);
        if (left) blip_clear(left);
        if (right) blip_clear(right);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeSaveState(JNIEnv* env, jobject thiz, jstring jPath) {
    if (sIsPsp) {
        const char* path = (*env)->GetStringUTFChars(env, jPath, NULL);
        bool ok = psp_save_state(path);
        (*env)->ReleaseStringUTFChars(env, jPath, path);
        return ok ? JNI_TRUE : JNI_FALSE;
    }
    if (!g.core) return JNI_FALSE;
    const char* path = (*env)->GetStringUTFChars(env, jPath, NULL);
    struct VFile* vf = VFileOpen(path, O_RDWR | O_CREAT | O_TRUNC);
    (*env)->ReleaseStringUTFChars(env, jPath, path);
    if (!vf) return JNI_FALSE;
    bool ok = mCoreSaveStateNamed(g.core, vf, SAVESTATE_SAVEDATA | SAVESTATE_RTC | SAVESTATE_METADATA);
    vf->close(vf);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeLoadState(JNIEnv* env, jobject thiz, jstring jPath) {
    if (sIsPsp) {
        const char* path = (*env)->GetStringUTFChars(env, jPath, NULL);
        bool ok = psp_load_state(path);
        (*env)->ReleaseStringUTFChars(env, jPath, path);
        return ok ? JNI_TRUE : JNI_FALSE;
    }
    if (!g.core) return JNI_FALSE;
    const char* path = (*env)->GetStringUTFChars(env, jPath, NULL);
    struct VFile* vf = VFileOpen(path, O_RDONLY);
    (*env)->ReleaseStringUTFChars(env, jPath, path);
    if (!vf) return JNI_FALSE;
    bool ok = mCoreLoadStateNamed(g.core, vf, SAVESTATE_SAVEDATA | SAVESTATE_RTC);
    vf->close(vf);
    return ok ? JNI_TRUE : JNI_FALSE;
}

// ---------- 即时回溯 ----------
JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeRewindInit(JNIEnv* env, jobject thiz) {
    if (!g.core) return;
    if (g.rewindReady) mCoreRewindContextDeinit(&g.rewind);
    memset(&g.rewind, 0, sizeof(g.rewind));
    mCoreRewindContextInit(&g.rewind, 120, false);
    g.rewindReady = true;
    g.frameCounter = 0;
}

/** 主动开启/关闭回溯。开启时才初始化缓冲；关闭后停止采样，渲染性能恢复。 */
JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeRewindEnable(JNIEnv* env, jobject thiz, jboolean enable) {
    if (!enable) {
        g.rewindActive = false;
        return;
    }
    if (!g.core) return;
    if (!g.rewindReady) {
        memset(&g.rewind, 0, sizeof(g.rewind));
        mCoreRewindContextInit(&g.rewind, 120, false);
        g.rewindReady = true;
    }
    g.frameCounter = 0;
    g.rewindActive = true;
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeRewindAppend(JNIEnv* env, jobject thiz) {
    if (g.core && g.rewindReady) mCoreRewindAppend(&g.rewind, g.core);
}

JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeRewindStep(JNIEnv* env, jobject thiz) {
    if (!g.core || !g.rewindReady) return JNI_FALSE;
    bool ok = mCoreRewindRestore(&g.rewind, g.core);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeCanRewind(JNIEnv* env, jobject thiz) {
    return (g.rewindReady && g.rewind.current > 0) ? JNI_TRUE : JNI_FALSE;
}

// ---------- 金手指 ----------
JNIEXPORT jboolean JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeCheatAdd(JNIEnv* env, jobject thiz, jstring jCode) {
    if (!g.core || !g.core->cheatDevice) return JNI_FALSE;
    struct mCheatDevice* dev = g.core->cheatDevice(g.core);
    if (!dev) return JNI_FALSE;
    const char* code = (*env)->GetStringUTFChars(env, jCode, NULL);
    struct mCheatSet* set = dev->createSet(dev, "cheats");
    bool ok = mCheatAddLine(set, code, 0);
    if (ok) {
        mCheatAddSet(dev, set);
        set->enabled = true;
        mCheatRefresh(dev, set);
    } else {
        mCheatSetDeinit(set);
    }
    (*env)->ReleaseStringUTFChars(env, jCode, code);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeCheatClear(JNIEnv* env, jobject thiz) {
    if (!g.core || !g.core->cheatDevice) return;
    struct mCheatDevice* dev = g.core->cheatDevice(g.core);
    if (!dev) return;
    mCheatDeviceClear(dev);
}

JNIEXPORT void JNICALL
Java_com_ajidou_projectorassistant_MgbaCore_nativeCheatSetEnabled(JNIEnv* env, jobject thiz, jboolean enabled) {
    if (!g.core || !g.core->cheatDevice) return;
    struct mCheatDevice* dev = g.core->cheatDevice(g.core);
    if (!dev) return;
    size_t i;
    for (i = 0; i < mCheatSetsSize(&dev->cheats); ++i) {
        struct mCheatSet* set = *mCheatSetsGetPointer(&dev->cheats, i);
        bool newEnabled = enabled ? JNI_TRUE : JNI_FALSE;
        if (set->enabled != newEnabled) {
            set->enabled = newEnabled;
            mCheatRefresh(dev, set);
        }
    }
}
