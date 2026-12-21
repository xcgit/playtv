// Generic libretro backend (PSP / PS1 / NDS), dlopen'd per-ROM.
// Mirrors the mGBA bridge surface (psp_* names kept for zero-change routing in
// mgba_jni.c). Software/CPU XRGB8888 frames feed the same Canvas/MJPEG path.
//
//  PSP (.iso/.cso/.zso/.pbp/.elf/.prx) -> libretro.so       (PPSSPP, soft render)
//  PS1 (.bin/.cue/.chd/.ccd/.img/.toc/.m3u) -> libpsxcore.so (PCSX ReARMed, HLE BIOS)
//  NDS (.nds/.ds/.srl) -> libndscore.so                      (melonDS, FreeBIOS)
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <dlfcn.h>
#include <time.h>
#include <android/log.h>
#include "libretro.h"

#define LOG_TAG "libretro_bridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define AUDIO_SCRATCH 16384

static int64_t psp_now_ms(void);

typedef enum { LR_PSP = 0, LR_PS1 = 1, LR_NDS = 2 } LrPlatform;

// libretro joypad ids (libretro.h)
// A=8(circle), B=0(cross), X=9(triangle), Y=1(square), L=10,R=11,
// SELECT=2, START=3, UP=4,DOWN=5,LEFT=6,RIGHT=7
// Our GBA-style bit mask: A=0,B=1,SELECT=2,START=3,RIGHT=4,LEFT=5,UP=6,DOWN=7,R=8,L=9
// Phone pad also sends: bit10=triangle, bit11=square, bit12=L2, bit13=R2
enum {
    GB_KEY_A = 0, GB_KEY_B = 1, GB_KEY_SELECT = 2, GB_KEY_START = 3,
    GB_KEY_RIGHT = 4, GB_KEY_LEFT = 5, GB_KEY_UP = 6, GB_KEY_DOWN = 7,
    GB_KEY_R = 8, GB_KEY_L = 9,
    GB_KEY_TRIANGLE = 10, GB_KEY_SQUARE = 11, GB_KEY_L2 = 12, GB_KEY_R2 = 13
};

typedef bool (*fn_env_t)(unsigned, void*);
typedef void (*fn_video_t)(const void*, unsigned, unsigned, size_t);
typedef void (*fn_audio_s_t)(int16_t, int16_t);
typedef size_t (*fn_audio_sb_t)(const int16_t*, size_t);
typedef void (*fn_void_t)(void);
typedef int16_t (*fn_input_t)(unsigned, unsigned, unsigned, unsigned);

// core function pointers
static struct {
    void* h;
    void (*init)(void);
    void (*deinit)(void);
    unsigned (*api_version)(void);
    void (*get_system_info)(struct retro_system_info*);
    void (*get_system_av_info)(struct retro_system_av_info*);
    bool (*load_game)(const struct retro_game_info*);
    void (*unload_game)(void);
    void (*run)(void);
    void (*reset)(void);
    void (*set_environment)(fn_env_t);
    void (*set_video_refresh)(fn_video_t);
    void (*set_audio_sample)(fn_audio_s_t);
    void (*set_audio_sample_batch)(fn_audio_sb_t);
    void (*set_input_poll)(fn_void_t);
    void (*set_input_state)(fn_input_t);
    void (*set_controller_port_device)(unsigned, unsigned);
    size_t (*serialize_size)(void);
    bool (*serialize)(void*, size_t);
    bool (*unserialize)(const void*, size_t);
    unsigned (*get_region)(void);
} C;

static struct {
    bool inited;
    LrPlatform platform;
    uint32_t* video;      // XRGB8888 frame (0x00RRGGBB in memory: B,G,R,X)
    unsigned vw, vh;
    int pixelFormat;      // 0=unset, 1=XRGB8888, 2=RGB565 (melonDS only supports RGB565)
    unsigned long vrCalls; // diagnostic: number of video_refresh calls with data
    size_t lastPitch;      // diagnostic: pitch from last video_refresh
    uint32_t diagPixel;    // diagnostic: first pixel of last frame (post-conversion)
    int sampleRate;
    int16_t audio[AUDIO_SCRATCH * 2];
    int audioAvail;
    uint32_t hwKeys;
    uint32_t phoneKeys;
    int64_t phoneKeysAt;   // monotonic ms of last phone key update
    // NDS touch: normalized 0..255 screen coords + pressed flag
    int touchX, touchY;
    bool touchPressed;
    int64_t touchAt;
    char systemDir[512];
    char saveDir[512];
    char romPath[1024];
} P;

// ---------- platform detection ----------
static bool ext_is(const char* path, const char* const* exts) {
    if (!path) return false;
    const char* dot = strrchr(path, '.');
    if (!dot) return false;
    char ext[16] = {0};
    size_t i = 0;
    const char* p = dot + 1;
    while (*p && i < sizeof(ext) - 1) { ext[i++] = (*p >= 'A' && *p <= 'Z') ? (*p + 32) : *p; p++; }
    for (int k = 0; exts[k]; k++) if (!strcmp(ext, exts[k])) return true;
    return false;
}

static LrPlatform detect_platform(const char* path) {
    static const char* const psp[] = {"iso","cso","zso","pbp","elf","prx",NULL};
    static const char* const ps1[] = {"bin","cue","chd","ccd","img","toc","m3u",NULL};
    static const char* const nds[] = {"nds","ds","srl",NULL};
    if (ext_is(path, nds)) return LR_NDS;
    if (ext_is(path, psp)) return LR_PSP;
    if (ext_is(path, ps1)) return LR_PS1;
    return LR_PSP; // default
}

static const char* core_so_name(LrPlatform p) {
    switch (p) {
        case LR_PS1: return "libpsxcore.so";
        case LR_NDS: return "libndscore.so";
        default:     return "libretro.so";
    }
}

// ---------- libretro callbacks ----------
static void lr_video_refresh(const void* data, unsigned width, unsigned height, size_t pitch) {
    if (!data || data == RETRO_HW_FRAME_BUFFER_VALID || width == 0 || height == 0) return;
    P.vrCalls++;
    P.lastPitch = pitch;
    size_t need = (size_t) width * height;
    if (!P.video || P.vw != width || P.vh != height) {
        free(P.video);
        P.video = (uint32_t*) calloc(need, sizeof(uint32_t));
        P.vw = width;
        P.vh = height;
    }
    // Infer bytes-per-pixel from pitch (most reliable; independent of whether
    // the core called SET_PIXEL_FORMAT). RGB565 rows are ~width*2 bytes,
    // XRGB8888 rows are ~width*4 bytes. Fall back to P.pixelFormat if ambiguous.
    size_t bpp = 4;
    if (pitch >= (size_t) width * 4) bpp = 4;
    else if (pitch >= (size_t) width * 2) bpp = 2;
    else bpp = (P.pixelFormat == 2) ? 2 : 4;

    const uint8_t* src = (const uint8_t*) data;
    if (bpp == 2) {
        // RGB565 -> XRGB8888 (melonDS emits RGB565).
        // Memory in P.video is B,G,R,X per 32-bit word; psp_read_frame_argb
        // later maps that to Android ARGB8888.
        for (unsigned y = 0; y < height; y++) {
            const uint16_t* row = (const uint16_t*)(src + (size_t) y * pitch);
            uint32_t* dst = P.video + (size_t) y * width;
            for (unsigned x = 0; x < width; x++) {
                uint16_t px = row[x];
                uint32_t r = (px >> 11) & 0x1Fu;
                uint32_t g = (px >> 5) & 0x3Fu;
                uint32_t b = px & 0x1Fu;
                // expand 5/6/5 to 8 bit; store as XRGB8888 (0x00RRGGBB),
                // matching psp_read_frame_argb which reads B/G/R from bits 0/8/16.
                r = (r << 3) | (r >> 2);
                g = (g << 2) | (g >> 4);
                b = (b << 3) | (b >> 2);
                dst[x] = (r << 16) | (g << 8) | b;
            }
        }
    } else {
        // XRGB8888 (PSP/PS1): direct row copy.
        for (unsigned y = 0; y < height; y++) {
            memcpy(P.video + (size_t) y * width, src + (size_t) y * pitch, (size_t) width * 4);
        }
    }
    P.diagPixel = P.video[0];
}

static size_t lr_audio_batch(const int16_t* data, size_t frames) {
    if (!data || frames == 0) return 0;
    const int capShorts = AUDIO_SCRATCH * 2;
    size_t need = frames * 2; // stereo shorts
    if (need > (size_t) capShorts) { frames = capShorts / 2; need = frames * 2; }
    if (P.audioAvail + (int) need > capShorts) {
        int keep = capShorts - (int) need;
        if (keep < 0) keep = 0;
        int drop = P.audioAvail - keep;
        if (drop > 0) {
            memmove(P.audio, P.audio + drop, (size_t) keep * sizeof(int16_t));
            P.audioAvail = keep;
        }
    }
    memcpy(P.audio + P.audioAvail, data, need * sizeof(int16_t));
    P.audioAvail += (int) need;
    return frames;
}

static void lr_audio_sample(int16_t left, int16_t right) {
    if (P.audioAvail + 2 > AUDIO_SCRATCH * 2) return;
    P.audio[P.audioAvail++] = left;
    P.audio[P.audioAvail++] = right;
}

static void lr_input_poll(void) {
    // Touch timeout: release if no heartbeat for 1.2s (page closed mid-touch).
    if (P.touchPressed && (psp_now_ms() - P.touchAt) > 1200) P.touchPressed = false;
}

static int16_t lr_input_state(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port != 0) return 0;
    uint32_t k = P.hwKeys | P.phoneKeys;
    if (device == RETRO_DEVICE_JOYPAD && index == 0) {
        switch (id) {
            case RETRO_DEVICE_ID_JOYPAD_A:      return (k >> GB_KEY_A) & 1;
            case RETRO_DEVICE_ID_JOYPAD_B:      return (k >> GB_KEY_B) & 1;
            case RETRO_DEVICE_ID_JOYPAD_X:      return (k >> GB_KEY_TRIANGLE) & 1;
            case RETRO_DEVICE_ID_JOYPAD_Y:      return (k >> GB_KEY_SQUARE) & 1;
            case RETRO_DEVICE_ID_JOYPAD_SELECT: return (k >> GB_KEY_SELECT) & 1;
            case RETRO_DEVICE_ID_JOYPAD_START:  return (k >> GB_KEY_START) & 1;
            case RETRO_DEVICE_ID_JOYPAD_UP:     return (k >> GB_KEY_UP) & 1;
            case RETRO_DEVICE_ID_JOYPAD_DOWN:   return (k >> GB_KEY_DOWN) & 1;
            case RETRO_DEVICE_ID_JOYPAD_LEFT:   return (k >> GB_KEY_LEFT) & 1;
            case RETRO_DEVICE_ID_JOYPAD_RIGHT:  return (k >> GB_KEY_RIGHT) & 1;
            case RETRO_DEVICE_ID_JOYPAD_L:      return (k >> GB_KEY_L) & 1;
            case RETRO_DEVICE_ID_JOYPAD_R:      return (k >> GB_KEY_R) & 1;
            case RETRO_DEVICE_ID_JOYPAD_L2:     return (k >> GB_KEY_L2) & 1;
            case RETRO_DEVICE_ID_JOYPAD_R2:     return (k >> GB_KEY_R2) & 1;
            case RETRO_DEVICE_ID_JOYPAD_MASK: {
                uint32_t m = 0;
                if (k & (1u << GB_KEY_A))       m |= 1u << RETRO_DEVICE_ID_JOYPAD_A;
                if (k & (1u << GB_KEY_B))       m |= 1u << RETRO_DEVICE_ID_JOYPAD_B;
                if (k & (1u << GB_KEY_TRIANGLE))m |= 1u << RETRO_DEVICE_ID_JOYPAD_X;
                if (k & (1u << GB_KEY_SQUARE))  m |= 1u << RETRO_DEVICE_ID_JOYPAD_Y;
                if (k & (1u << GB_KEY_SELECT))  m |= 1u << RETRO_DEVICE_ID_JOYPAD_SELECT;
                if (k & (1u << GB_KEY_START))   m |= 1u << RETRO_DEVICE_ID_JOYPAD_START;
                if (k & (1u << GB_KEY_UP))      m |= 1u << RETRO_DEVICE_ID_JOYPAD_UP;
                if (k & (1u << GB_KEY_DOWN))    m |= 1u << RETRO_DEVICE_ID_JOYPAD_DOWN;
                if (k & (1u << GB_KEY_LEFT))    m |= 1u << RETRO_DEVICE_ID_JOYPAD_LEFT;
                if (k & (1u << GB_KEY_RIGHT))   m |= 1u << RETRO_DEVICE_ID_JOYPAD_RIGHT;
                if (k & (1u << GB_KEY_L))       m |= 1u << RETRO_DEVICE_ID_JOYPAD_L;
                if (k & (1u << GB_KEY_R))       m |= 1u << RETRO_DEVICE_ID_JOYPAD_R;
                return (int16_t) m;
            }
            default: return 0;
        }
    }
    // Analog left stick: derive from dpad (PSP need stick; harmless elsewhere).
    if (device == RETRO_DEVICE_ANALOG && index == RETRO_DEVICE_INDEX_ANALOG_LEFT) {
        if (id == RETRO_DEVICE_ID_ANALOG_X) {
            int v = 0;
            if (k & (1u << GB_KEY_RIGHT)) v += 32767;
            if (k & (1u << GB_KEY_LEFT))  v -= 32767;
            return (int16_t) v;
        }
        if (id == RETRO_DEVICE_ID_ANALOG_Y) {
            int v = 0;
            if (k & (1u << GB_KEY_DOWN)) v += 32767;
            if (k & (1u << GB_KEY_UP))   v -= 32767;
            return (int16_t) v;
        }
    }
    // NDS touch screen via libretro pointer (normalized 0..255 -> -32768..32767).
    if (device == RETRO_DEVICE_POINTER && index == 0) {
        if (id == RETRO_DEVICE_ID_POINTER_PRESSED) return P.touchPressed ? 1 : 0;
        if (id == RETRO_DEVICE_ID_POINTER_X) return (int16_t) (P.touchX * 257 - 32768);
        if (id == RETRO_DEVICE_ID_POINTER_Y) return (int16_t) (P.touchY * 257 - 32768);
    }
    return 0;
}

// Values returned for core options. PSPPP forces software rendering; PS1/NDS
// options fall through (NULL => core defaults, which are CPU-rendered).
static bool lr_environment(unsigned cmd, void* data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
            enum retro_pixel_format* f = (enum retro_pixel_format*) data;
            if (*f == RETRO_PIXEL_FORMAT_XRGB8888) { P.pixelFormat = 1; return true; }
            // melonDS (NDS) only supports RGB565 — accept and convert in video_refresh.
            if (*f == RETRO_PIXEL_FORMAT_RGB565) { P.pixelFormat = 2; return true; }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY: {
            const char** p = (const char**) data;
            *p = P.systemDir[0] ? P.systemDir : "/sdcard";
            return true;
        }
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY: {
            const char** p = (const char**) data;
            *p = P.saveDir[0] ? P.saveDir : "/sdcard";
            return true;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            struct retro_variable* v = (struct retro_variable*) data;
            if (!v || !v->key) return false;
            const char* key = v->key;
            v->value = NULL;
            if (P.platform == LR_PSP) {
                if (!strcmp(key, "ppsspp_backend"))                 v->value = "none";
                else if (!strcmp(key, "ppsspp_software_rendering"))  v->value = "enabled";
                else if (!strcmp(key, "ppsspp_cpu_core"))            v->value = "JIT";
                else if (!strcmp(key, "ppsspp_internal_resolution")) v->value = "480x272";
                else if (!strcmp(key, "ppsspp_frameskip"))           v->value = "0";
                else if (!strcmp(key, "ppsspp_auto_frameskip"))      v->value = "disabled";
                else if (!strcmp(key, "ppsspp_frame_duplication"))   v->value = "disabled";
                else if (!strcmp(key, "ppsspp_cropto16x9"))          v->value = "disabled";
                else if (!strcmp(key, "ppsspp_io_timing_method"))    v->value = "Fast";
                else if (!strcmp(key, "ppsspp_language"))            v->value = "Chinese Simplified";
                else if (!strcmp(key, "ppsspp_psp_model"))           v->value = "psp_1000";
                else if (!strcmp(key, "ppsspp_memstick_inserted"))   v->value = "enabled";
                else if (!strcmp(key, "ppsspp_skip_gpu_readbacks"))  v->value = "enabled";
                else if (!strcmp(key, "ppsspp_texture_filtering"))   v->value = "Nearest";
                else if (!strcmp(key, "ppsspp_mulitsample_level"))   v->value = "Disabled";
                else if (!strcmp(key, "ppsspp_inflight_frames"))     v->value = "No buffer";
                else if (!strcmp(key, "ppsspp_detect_vsync_swap_interval")) v->value = "disabled";
                else if (!strcmp(key, "ppsspp_vr_mode"))             v->value = "disabled";
                else if (!strcmp(key, "ppsspp_cheats"))              v->value = "disabled";
            } else if (P.platform == LR_NDS) {
                // melonDS on TV-box ARM SoCs: its JIT frequently produces an
                // all-white / blank frame, so force the interpreter.
                // Boot straight into the game (no real firmware is shipped in
                // the APK, so the firmware menu would stall/white-screen).
                if (!strcmp(key, "melonds_touch_mode"))         v->value = "Touch";
                else if (!strcmp(key, "melonds_jit_enable"))    v->value = "disabled";
                else if (!strcmp(key, "melonds_boot_directly")) v->value = "enabled";
                else if (!strcmp(key, "melonds_console_mode"))  v->value = "nds";
            }
            return v->value != NULL;
        }
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE:
        case RETRO_ENVIRONMENT_GET_MESSAGE_INTERFACE_VERSION:
        case RETRO_ENVIRONMENT_SET_MESSAGE:
        case RETRO_ENVIRONMENT_SET_MESSAGE_EXT:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_DISPLAY:
        case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK:
        case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
        case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
        case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO:
        case RETRO_ENVIRONMENT_SET_VARIABLES:
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE:
        case RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER:
        case RETRO_ENVIRONMENT_SET_HW_RENDER:
            return false;
        case RETRO_ENVIRONMENT_GET_VFS_INTERFACE:
            return false;
        default:
            return false;
    }
}

static void load_sym(void* h) {
#define L(sym) C.sym = (typeof(C.sym)) dlsym(h, "retro_" #sym)
    L(init); L(deinit); L(api_version); L(get_system_info); L(get_system_av_info);
    L(load_game); L(unload_game); L(run); L(reset); L(set_environment);
    L(set_video_refresh); L(set_audio_sample); L(set_audio_sample_batch);
    L(set_input_poll); L(set_input_state); L(set_controller_port_device);
    L(serialize_size); L(serialize); L(unserialize); L(get_region);
#undef L
}

static void psp_teardown(void) {
    if (C.h) {
        if (P.inited && C.unload_game) C.unload_game();
        if (P.inited && C.deinit) C.deinit();
        dlclose(C.h);
    }
    memset(&C, 0, sizeof(C));
    free(P.video);
    memset(&P, 0, sizeof(P));
}

bool psp_init(const char* romPath, const char* saveDir, const char* systemDir) {
    psp_teardown();
    snprintf(P.romPath, sizeof(P.romPath), "%s", romPath);
    if (saveDir) snprintf(P.saveDir, sizeof(P.saveDir), "%s", saveDir);
    if (systemDir) snprintf(P.systemDir, sizeof(P.systemDir), "%s", systemDir);
    P.platform = detect_platform(romPath);
    const char* soName = core_so_name(P.platform);

    char libPath[768] = {0};
    const char* libDir = getenv("AJD_NATIVE_LIB_DIR");
    if (libDir && libDir[0])
        snprintf(libPath, sizeof(libPath), "%s/%s", libDir, soName);
    const char* candidates[] = {
        libPath,
        soName,
        NULL
    };
    void* h = NULL;
    for (int i = 0; candidates[i]; i++) {
        if (!candidates[i] || !candidates[i][0]) continue;
        h = dlopen(candidates[i], RTLD_NOW | RTLD_LOCAL);
        if (h) { LOGI("loaded %s from %s", soName, candidates[i]); break; }
        LOGI("dlopen %s failed: %s", candidates[i], dlerror());
    }
    if (!h) { LOGE("cannot dlopen %s: %s", soName, dlerror()); return false; }
    C.h = h;
    load_sym(h);

    if (!C.init || !C.run || !C.load_game || !C.set_environment) {
        LOGE("missing core functions"); psp_teardown(); return false;
    }

    C.set_environment(lr_environment);
    C.set_video_refresh(lr_video_refresh);
    C.set_audio_sample(lr_audio_sample);
    C.set_audio_sample_batch(lr_audio_batch);
    C.set_input_poll(lr_input_poll);
    C.set_input_state(lr_input_state);

    // 默认像素格式：melonDS(NDS) 仅 RGB565，其余 XRGB8888；core 若调用
    // SET_PIXEL_FORMAT 会覆盖此值。
    P.pixelFormat = (P.platform == LR_NDS) ? 2 : 1;

    C.init();
    P.inited = true;

    if (C.set_controller_port_device) {
        C.set_controller_port_device(0, RETRO_DEVICE_JOYPAD);
        C.set_controller_port_device(1, RETRO_DEVICE_JOYPAD);
    }

    struct retro_game_info gi;
    memset(&gi, 0, sizeof(gi));
    gi.path = P.romPath;
    gi.data = NULL;
    gi.size = 0;
    gi.meta = NULL;
    if (!C.load_game(&gi)) {
        LOGE("retro_load_game failed for %s", P.romPath);
        C.deinit(); P.inited = false;
        dlclose(C.h); C.h = NULL;
        return false;
    }

    struct retro_system_av_info av;
    memset(&av, 0, sizeof(av));
    if (C.get_system_av_info) C.get_system_av_info(&av);
    unsigned w = av.geometry.base_width ? av.geometry.base_width : (P.platform == LR_NDS ? 256 : 320);
    unsigned h2 = av.geometry.base_height ? av.geometry.base_height : (P.platform == LR_NDS ? 384 : 240);
    P.video = (uint32_t*) calloc((size_t) w * h2, sizeof(uint32_t));
    P.vw = w; P.vh = h2;
    P.sampleRate = av.timing.sample_rate > 0 ? (int) av.timing.sample_rate
                   : (P.platform == LR_NDS ? 32768 : 44100);
    LOGI("core up: platform=%d %ux%u rate=%d", (int) P.platform, w, h2, P.sampleRate);
    return true;
}

void psp_deinit(void) { psp_teardown(); }

void psp_run_frame(void) {
    if (!P.inited || !C.run) return;
    if (P.phoneKeys != 0 && (psp_now_ms() - P.phoneKeysAt) > 1200) P.phoneKeys = 0;
    C.run();
}

int psp_video_width(void) { return (int) P.vw; }
int psp_video_height(void) { return (int) P.vh; }
bool psp_has_video(void) { return P.video != NULL; }

// Convert XRGB8888 (memory B,G,R,X per 32-bit word) -> Android ARGB8888 int[].
int psp_read_frame_argb(jint* dst, jsize cap) {
    if (!P.video) return 0;
    jsize n = (jsize) P.vw * (jsize) P.vh;
    if (n > cap) n = cap;
    uint32_t* src = P.video;
    for (jsize i = 0; i < n; i++) {
        uint32_t v = src[i];
        uint32_t b = v & 0xFFu;
        uint32_t g = (v >> 8) & 0xFFu;
        uint32_t r = (v >> 16) & 0xFFu;
        dst[i] = (jint) (0xFF000000u | (r << 16) | (g << 8) | b);
    }
    return n;
}

static int64_t psp_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

void psp_set_keys(uint32_t mask) { P.hwKeys = mask; }
void psp_set_phone_keys(uint32_t mask) { P.phoneKeys = mask; P.phoneKeysAt = psp_now_ms(); }
void psp_clear_phone_keys(void) { P.phoneKeys = 0; }

void psp_set_touch(int x, int y, bool pressed) {
    if (x < 0) x = 0; if (x > 255) x = 255;
    if (y < 0) y = 0; if (y > 255) y = 255;
    P.touchX = x; P.touchY = y; P.touchPressed = pressed; P.touchAt = psp_now_ms();
}

int psp_sample_rate(void) { return P.sampleRate > 0 ? P.sampleRate : 44100; }

int psp_read_audio(jshort* out, jsize cap) {
    if (P.audioAvail <= 0) return 0;
    int n = P.audioAvail;
    if (n > cap) n = cap;
    memcpy(out, P.audio, (size_t) n * sizeof(int16_t));
    int remain = P.audioAvail - n;
    if (remain > 0) memmove(P.audio, P.audio + n, (size_t) remain * sizeof(int16_t));
    P.audioAvail = remain;
    return n;
}
void psp_clear_audio(void) { P.audioAvail = 0; }

bool psp_save_state(const char* path) {
    if (!P.inited || !C.serialize || !C.serialize_size) return false;
    size_t sz = C.serialize_size();
    if (!sz) return false;
    void* buf = malloc(sz);
    if (!buf) return false;
    if (!C.serialize(buf, sz)) { free(buf); return false; }
    FILE* f = fopen(path, "wb");
    if (!f) { free(buf); return false; }
    size_t w = fwrite(buf, 1, sz, f);
    fclose(f);
    free(buf);
    return w == sz;
}

bool psp_load_state(const char* path) {
    if (!P.inited || !C.unserialize || !C.serialize_size) return false;
    FILE* f = fopen(path, "rb");
    if (!f) return false;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= 0) { fclose(f); return false; }
    void* buf = malloc((size_t) sz);
    if (!buf) { fclose(f); return false; }
    size_t r = fread(buf, 1, (size_t) sz, f);
    fclose(f);
    if (r != (size_t) sz) { free(buf); return false; }
    bool ok = C.unserialize(buf, (size_t) sz);
    free(buf);
    if (!ok) return false;
    // Drive one frame so coreState=CORE_NEXTFRAME (PPSSPP) returns to running.
    if (C.run) C.run();
    return true;
}

void psp_reset(void) { if (P.inited && C.reset) C.reset(); }

// Diagnostic snapshot for /api/emulator/status (helps debug blank frames).
const char* psp_diag(void) {
    static char buf[256];
    snprintf(buf, sizeof(buf),
             "plat=%d inited=%d %ux%u pf=%d vr=%lu pitch=%u px=0x%08X",
             (int) P.platform, P.inited ? 1 : 0, P.vw, P.vh, P.pixelFormat,
             P.vrCalls, (unsigned) P.lastPitch, (unsigned) P.diagPixel);
    return buf;
}
