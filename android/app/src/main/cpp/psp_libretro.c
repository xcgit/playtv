// Generic libretro backend (PSP / PS1 / N64), dlopen'd per-ROM.
// Mirrors the mGBA bridge surface (psp_* names kept for zero-change routing in
// mgba_jni.c). Software/CPU XRGB8888 frames feed the same Canvas/MJPEG path.
//
//  PSP (.iso/.cso/.zso/.pbp/.elf/.prx) -> libretro.so       (PPSSPP, GLES direct)
//  PS1 (.bin/.cue/.chd/.ccd/.img/.toc/.m3u) -> libpsxcore.so (PCSX ReARMed, HLE BIOS)
//  N64 (.n64/.z64/.v64) -> libn64core.so                     (mupen64plus-next, GLideN64 GLES direct)
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <dlfcn.h>
#include <time.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <android/native_window.h>
#include <signal.h>
#include <fcntl.h>
#include <unistd.h>
#include <ucontext.h>
#include <unwind.h>
#include "libretro.h"
#include "gba_gles.h"

#define LOG_TAG "libretro_bridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define AUDIO_SCRATCH 16384

static int64_t psp_now_ms(void);

typedef enum { LR_PSP = 0, LR_PS1 = 1, LR_N64 = 2 } LrPlatform;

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
    void* (*get_memory_data)(unsigned);
    size_t (*get_memory_size)(unsigned);
} C;

static struct {
    bool inited;
    LrPlatform platform;
    uint32_t* video;      // XRGB8888 frame (0x00RRGGBB in memory: B,G,R,X)
    unsigned vw, vh;
    int pixelFormat;      // 0=unset, 1=XRGB8888, 2=RGB565 (melonDS only supports RGB565)
    // NDS RGB565 直出：保留紧密排列的 565 帧供 gba_gles 纹理上传；P.video（XRGB8888）
    // 只在软件回退 Canvas 或手机预览时按需转换（lazy），直出热路径不做整帧 CPU 转换。
    uint16_t* frame565;
    size_t frame565Cap;
    unsigned f565W, f565H;
    bool f565Fresh;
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
    char lastError[256];   // 最近一次加载失败的具体原因，供 Java Toast 显示
} P;

// PSP 性能档：0=流畅(自动跳帧,默认) 1=均衡 2=画质(不跳帧)
// 低端投影仪(32位+软件渲染)默认走流畅档，保证游戏实时速度与操作响应。
// 32 位核心禁用 FastMemory + 改用 IR JIT，64 位保持 JIT + FastMemory
#define PSP_CPU_CORE    (sizeof(void*) == 4 ? "IR JIT" : "JIT")
#define PSP_FAST_MEMORY (sizeof(void*) == 4 ? "disabled" : "enabled")

static int sPerfMode = 0;
// N64 (mupen64plus-next) 选项：
//  sN64Dynarec  = true  → dynamic_recompiler（ARMv7 动态重编译 JIT，最快）；
//                 false → cached_interpreter（兼容解释器，最稳但慢）
//  sN64Threaded = true  → GLideN64 ThreadedRenderer（模拟与 GL 分两个核心并行，降延迟换取流畅）
//  sN64LowRes   = true  → 4:3 渲染分辨率降到 320x240（GPU 填充压力降到 1/4）
static bool sN64Dynarec = true;
static bool sN64Threaded = false;
static bool sN64LowRes = false;
// N64 上屏后处理参数（由 Java 的 nativePresent 每轮传入，blit 着色器使用）：
//  filter: 0=清晰像素(最近邻) 其他=平滑(双线性)
//  sharp : 清晰度增强 0关/1弱/2中/3强（对比度+饱和度+unsharp，与 EmuRenderer.applyEnhance 同公式）
//  crt   : CRT 扫描线 0关/1弱/2中/3强
//  rot   : 画面旋转 0/90/180/270（顺时针）
static volatile int sDispFilter = 0;
static volatile int sDispSharp = 2;
static volatile int sDispCrt = 0;
static volatile int sDispRot = 0;
void psp_set_display_opts(int filter, int sharp, int crt, int rotation) {
    sDispFilter = filter;
    if (sharp < 0) sharp = 0;
    if (sharp > 3) sharp = 3;
    sDispSharp = sharp;
    if (crt < 0) crt = 0;
    if (crt > 3) crt = 3;
    sDispCrt = crt;
    rotation = ((rotation % 360) + 360) % 360;
    if (rotation >= 315 || rotation < 45) rotation = 0;
    else if (rotation < 135) rotation = 90;
    else if (rotation < 225) rotation = 180;
    else rotation = 270;
    sDispRot = rotation;
}
// N64 SRAM/EEPROM/FlashRAM/Controller Pak（核心整体暴露为一个 save_memory_data 块）
static void* sSramPtr = NULL;
static size_t sSramLen = 0;
static uint8_t* sSramSnap = NULL;
static char sSramPath[1100] = {0};
static int64_t sSramNextMs = 0;

void psp_set_perf_mode(int mode) {
    if (mode < 0) mode = 0;
    if (mode > 2) mode = 2;
    sPerfMode = mode;
}
int psp_get_perf_mode(void) { return sPerfMode; }

// ---------- PSP GLES 硬件渲染（Mali-G51 等 GPU） ----------
// PPSSPP 核心带完整 GLES 后端，启用后由 GPU 光栅化替代 CPU 纯软件渲染，
// 在 32 位无 JIT 的投影仪上可带来 5~10 倍图形提速。
// 若设备 EGL 创建失败或核心未接受 HW_RENDER，自动降级回软件渲染。
static int sWantHw = 1; // 默认尝试硬件渲染；可通过设置/API 关闭以回退软件兼容模式
void psp_reset_hw_probe(void); // 前置声明：on==2 时重置崩溃探针并重试硬件
void psp_set_n64_cpu(int on) { sN64Dynarec = on != 0; }
void psp_set_n64_threaded(int on) { sN64Threaded = on != 0; }
void psp_set_n64_lowres(int on) { sN64LowRes = on != 0; }

void psp_set_hw_render(int on) {
    if (on == 2) { psp_reset_hw_probe(); return; } // 用户主动重试硬件渲染
    sWantHw = on ? 1 : 0;
}
int psp_get_hw_render(void) { return sWantHw; }

static struct {
    bool eglReady;   // EGL display/context/surface 已创建
    bool hwActive;   // 已在渲染线程 makeCurrent 并调用核心 context_reset
    bool hasCb;      // 已从核心拿到 SET_HW_RENDER 回调
    bool direct;     // GPU 直出已建立：EGL surface 绑定到 SurfaceView 窗口，零 CPU 回读
    bool wantDirect; // Java 侧已 attach SurfaceView 窗口，等待渲染线程建立直出
    bool frameReady; // 核心在本帧 video_refresh 产出了硬件帧，待 C.run() 返回后在帧边界 blit/swap
    EGLDisplay dpy;
    EGLConfig cfg;
    EGLSurface surf;        // 窗口 surface（direct=true）或 pbuffer（direct=false）
    EGLContext ctx;
    ANativeWindow* win;     // attach 的 SurfaceView 窗口（direct 时非空）
    // 离屏 FBO：核心渲染到纹理，再由 blit 程序缩放上屏，全程 GPU
    GLuint fbo;             // 核心渲染目标 FBO
    GLuint fboTex;          // FBO 颜色附件纹理
    GLuint fboDepth;        // FBO 深度附件
    int fboW, fboH;         // 离屏 FBO 尺寸
    GLuint blitProg;        // 上屏 blit 着色器程序
    GLint blitPosLoc;
    GLint blitUvLoc;
    GLint blitTexLoc;
    GLint blitTexelLoc;     // 1/纹理宽高（锐化采样邻域）
    GLint blitSizeLoc;      // 纹理宽高（CRT 奇数行）
    GLint blitSharpLoc;
    GLint blitConLoc;
    GLint blitSatLoc;
    GLint blitCrtLoc;
    int winW, winH;         // 窗口 surface 尺寸
    struct retro_hw_render_callback cb;
    char renderer[128];
    char probePath[600]; // 崩溃自愈哨兵文件路径
    int glesMajor;       // 实际创建的 GLES 主版本 (2/3)
    bool hwBootRebuilt;  // v7.9：首次 context_reset 后是否已用有效 draw_ 重建 GPU
    uint8_t* raw;    // 仅软件/诊断用，直出路径不分配
    size_t rawCap;
    // v7.13 直出模式手机预览：仅当手机正在看直播时，每 ~120ms 从窗口后缓冲回读一帧
    uint8_t* prevBuf;
    int prevW, prevH;
    bool prevFresh;
    bool previewWant;
    int64_t prevNextMs;
} H;

// ---------- 崩溃现场落盘（native signal handler） ----------
// 硬件渲染若在投影仪上崩溃，进程重启后 native 状态会复位，常规 diag 看不到现场。
// 这里注册 SIGSEGV/SIGABRT/SIGBUS 处理器，把崩溃前的阶段标记与故障地址写到
// systemDir/.psp_crash.log，status 接口读取后即可精确定位崩溃步骤。
static char g_stage[128] = "initial";
static char g_vdiag[256] = ""; // 崩溃现场的详细诊断快照（渲染线程预格式化，信号处理器直接写出）
static char g_crashPath[600] = {0};
static volatile sig_atomic_t g_crashing = 0;
// 读档窗口：记录最近一次 loadState 的路径与之后的帧数，若窗口内崩溃则自动隔离坏档
static char g_lastStatePath[600] = {0};
static volatile sig_atomic_t g_framesAfterLoad = 9999;

// ---------- 存档后端指纹（16 字节头） ----------
// PPSSPP 的 savestate 与渲染后端强绑定：软件渲染存的档在硬件直出下 retro_unserialize
// 会销毁 DrawContext(g_draw) 却未重建，导致 postshader SetScissorRect 解引用 NULL
// (反汇编 faultPC: ldr r2,[r4,#0x8], r4=NULL, sig=11 addr=0x8 stage=core:run)。
// 给存档加头，跨后端/跨架构/旧版无头存档一律拒绝，避免一进游戏就崩。
#define STATE_HDR_MAGIC "AJDSTv1\0"
typedef struct {
    char magic[8];      // "AJDSTv1\0"
    uint8_t backend;    // 1=硬件直出, 0=软件渲染
    uint8_t abi;        // 4=32位, 8=64位
    uint16_t reserved;
    uint32_t payload;   // 原始 savestate 字节数
} StateHeader;
#define STATE_HDR_SIZE ((int)sizeof(StateHeader))

#define STAGE(...) do { snprintf(g_stage, sizeof(g_stage), __VA_ARGS__); } while (0)

static void crash_write_str(int fd, const char* s) {
    if (!s) return;
    size_t n = strlen(s);
    ssize_t w = write(fd, s, n);
    (void) w;
}
static void crash_write_int(int fd, int v) {
    char tmp[32];
    int i = 0;
    unsigned int u;
    if (v < 0) { crash_write_str(fd, "-"); u = (unsigned int)(-(v + 1)) + 1; }
    else u = (unsigned int) v;
    do { tmp[i++] = (char)('0' + (u % 10)); u /= 10; } while (u && i < 30);
    while (i > 0) { char c = tmp[--i]; write(fd, &c, 1); }
}
static int g_btFd = -1;
static int g_btCount = 0;
static void crash_write_hex(int fd, uintptr_t v) {
    const char* hx = "0123456789abcdef";
    char hbuf[16]; int hn = 0;
    crash_write_str(fd, "0x");
    if (!v) { crash_write_str(fd, "0"); return; }
    while (v && hn < 16) { hbuf[hn++] = hx[v & 0xF]; v >>= 4; }
    while (hn > 0) { char c = hbuf[--hn]; write(fd, &c, 1); }
}
static _Unwind_Reason_Code crash_unwind_cb(struct _Unwind_Context* ctx, void* arg) {
    (void) arg;
    if (g_btFd < 0 || g_btCount >= 16) return _URC_END_OF_STACK;
    uintptr_t pc = (uintptr_t) _Unwind_GetIP(ctx);
    if (pc) {
        if (g_btCount > 0) crash_write_str(g_btFd, ",");
        crash_write_hex(g_btFd, pc);
        g_btCount++;
    }
    return _URC_NO_REASON;
}
// 核心日志接口：PPSSPP 在 context_reset / GPU_Init / draw_ 建立失败时会打日志。
// 落盘到 .psp_core.log，随 /api/emulator/status 的 corelog 字段回传，用于把「猜」变成「看」。
static int g_coreLogFd = -1;
static void core_log_printf(enum retro_log_level level, const char* fmt, ...) {
    (void) level;
    if (g_crashing || !fmt) return;
    if (g_coreLogFd < 0) {
        char p[640];
        snprintf(p, sizeof(p), "%s", g_crashPath[0] ? g_crashPath : "/sdcard/Download/.psp_crash.log");
        char* dot = strstr(p, ".psp_crash.log");
        if (dot) strcpy(dot, ".psp_core.log");
        else snprintf(p, sizeof(p), "/sdcard/Download/.psp_core.log");
        g_coreLogFd = open(p, O_WRONLY | O_CREAT | O_APPEND, 0666);
        if (g_coreLogFd < 0) return;
    }
    // 只保留最近 24KB，避免核心 debug 日志撑爆
    off_t sz = lseek(g_coreLogFd, 0, SEEK_END);
    if (sz > 24000) { ftruncate(g_coreLogFd, 0); lseek(g_coreLogFd, 0, SEEK_SET); }
    char msg[1024];
    va_list ap;
    va_start(ap, fmt);
    int n = vsnprintf(msg, sizeof(msg), fmt, ap);
    va_end(ap);
    if (n > 0) {
        if (n > (int) sizeof(msg) - 1) n = (int) sizeof(msg) - 1;
        write(g_coreLogFd, msg, (size_t) n);
        if (msg[n - 1] != '\n') write(g_coreLogFd, "\n", 1);
    }
}

static void crash_handler(int sig, siginfo_t* info, void* uc) {
    if (g_crashing) _exit(1);
    g_crashing = 1;
    int fd = open(g_crashPath[0] ? g_crashPath : "/sdcard/Download/.psp_crash.log",
                  O_WRONLY | O_CREAT | O_TRUNC, 0666);
    if (fd >= 0) {
        crash_write_str(fd, "sig=");
        crash_write_int(fd, sig);
        crash_write_str(fd, " addr=0x");
        // 手写十六进制，避免信号处理器中调用非异步安全函数
        uintptr_t a = (info && sig == SIGSEGV) ? (uintptr_t) info->si_addr : 0;
        const char* hex = "0123456789abcdef";
        char buf[16]; int n = 0;
        if (!a) { crash_write_str(fd, "0"); }
        else {
            while (a && n < 16) { buf[n++] = hex[a & 0xF]; a >>= 4; }
            while (n > 0) { char c = buf[--n]; write(fd, &c, 1); }
        }
        crash_write_str(fd, "\nstage=");
        crash_write_str(fd, g_stage);
        crash_write_str(fd, "\nvdiag=");
        crash_write_str(fd, g_vdiag);
        // 抓故障 PC + 调用栈（_Unwind_Backtrace，NDK API21 可用，信号处理器安全）。
        // 输出十六进制，配合 /proc/self/maps 与带符号的 libretro.so 可定位核心内部崩溃点。
        g_btFd = fd;
        g_btCount = 0;
        crash_write_str(fd, "\nbt=");
        // 0) 故障指令地址（ucontext PC）
        uintptr_t faultPc = 0;
        if (uc) {
            ucontext_t* uctx = (ucontext_t*) uc;
#if defined(__aarch64__)
            faultPc = (uintptr_t) uctx->uc_mcontext.pc;
#elif defined(__arm__)
            faultPc = (uintptr_t) uctx->uc_mcontext.arm_pc;
#endif
        }
        if (faultPc) { crash_write_hex(fd, faultPc); g_btCount++; }
        // 1) 栈回溯帧
        _Unwind_Backtrace(crash_unwind_cb, NULL);
        // 1.5) 寄存器现场 + 栈顶 48 字：定位崩溃前最后一条调用链（LR=直接调用者返回地址）。
        //      SetScissorRect 是虚函数，静态扫描找不到调用点，只能靠这里抓真实调用者。
        if (uc) {
            ucontext_t* uctx = (ucontext_t*) uc;
#if defined(__arm__)
            crash_write_str(fd, "\nregs=lr:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_lr);
            crash_write_str(fd, " sp:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_sp);
            crash_write_str(fd, " r0:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r0);
            crash_write_str(fd, " r1:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r1);
            crash_write_str(fd, " r2:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r2);
            crash_write_str(fd, " r3:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r3);
            crash_write_str(fd, " r4:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r4);
            crash_write_str(fd, " r5:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r5);
            crash_write_str(fd, " r6:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r6);
            crash_write_str(fd, " r7:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r7);
            crash_write_str(fd, " r8:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r8);
            crash_write_str(fd, " r9:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r9);
            crash_write_str(fd, " r10:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_r10);
            crash_write_str(fd, " fp:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_fp);
            crash_write_str(fd, " ip:0x"); crash_write_hex(fd, (uintptr_t) uctx->uc_mcontext.arm_ip);
            uintptr_t sp = (uintptr_t) uctx->uc_mcontext.arm_sp;
            if (sp >= 0x1000 && (sp & 3) == 0) {
                crash_write_str(fd, "\nstk=");
                const uintptr_t* st = (const uintptr_t*) sp;
                for (int si = 0; si < 48; si++) {
                    uintptr_t w = 0;
                    // 防越界：仅当地址落在合理用户空间范围内才读取
                    if ((uintptr_t)(st + si) > 0x1000 && (uintptr_t)(st + si) < 0xFFFF0000u) w = st[si];
                    if (si) crash_write_str(fd, ",");
                    crash_write_hex(fd, w);
                }
            }
#endif
        }
        // 2) 关键 so 的加载基址，用于把绝对 PC 换算成模块内偏移；
        //    同时扫描匿名 rw 小映射，尝试找出 bionic 记录的 abort message
        //    （std::terminate / __stack_chk_fail / fortify 等 abort 前都会 android_set_abort_message）。
        crash_write_str(fd, "\nmaps=");
        int amfd = open("/proc/self/mem", O_RDONLY);
        int mfd = open("/proc/self/maps", O_RDONLY);
        if (mfd >= 0) {
            char mline[512];
            int mi = 0;
            while (mi < (int)sizeof(mline) - 1) {
                ssize_t r = read(mfd, mline + mi, 1);
                if (r <= 0) break;
                if (mline[mi] == '\n') {
                    mline[mi + 1] = 0;
                    if (strstr(mline, "libn64core") || strstr(mline, "libretro.so")
                        || strstr(mline, "libprojemu.so") || strstr(mline, "libGLESv2")
                        || strstr(mline, "libEGL") || strstr(mline, "libc.so")
                        || strstr(mline, "libm.so") || strstr(mline, "libc++")) {
                        crash_write_str(fd, mline);
                    } else if (amfd >= 0) {
                        unsigned long a = 0, b = 0;
                        char perms[8] = {0};
                        int noff = 0;
                        if (sscanf(mline, "%lx-%lx %7s %*s %*s %*s %n", &a, &b, perms, &noff) >= 3
                            && perms[0] == 'r' && perms[1] == 'w'
                            && b > a && (b - a) <= 8192 && a >= 0x10000) {
                            const char* nm = (noff > 0 && noff < (int) strlen(mline)) ? mline + noff : "";
                            if (nm[0] == 0 || strstr(nm, "abort") != NULL) {
                                unsigned char buf[512];
                                ssize_t got = pread(amfd, buf, sizeof(buf), (off_t) a);
                                if (got >= 16) {
                                    // 布局 A（Android 7~10）：{ size_t size; char msg[]; }  size 在 0，msg 在 4
                                    // 布局 B（Android 11+）：{ u64 magic1, magic2; size_t size; char msg[]; }  size 在 16，msg 在 20
                                    static const int moff[2] = { 4, 20 };
                                    for (int k = 0; k < 2; k++) {
                                        int o = moff[k];
                                        if (got < o + 2) continue;
                                        size_t sz = *(size_t*) (buf + o - (int) sizeof(size_t));
                                        if (sz < sizeof(size_t) + 2 || sz > (size_t) got) continue;
                                        size_t len = sz - sizeof(size_t) - 1;
                                        if (len == 0 || len > 300) continue;
                                        if (buf[o + len] != 0) continue;
                                        int ok = 1;
                                        for (size_t j = 0; j < len; j++) {
                                            unsigned char c = buf[o + j];
                                            if ((c < 0x20 && c != '\n' && c != '\t') || c >= 0x7f) { ok = 0; break; }
                                        }
                                        if (ok) {
                                            crash_write_str(fd, "\nabortmsg=");
                                            write(fd, buf + o, len);
                                            break;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    mi = 0;
                } else {
                    mi++;
                }
            }
            close(mfd);
        }
        if (amfd >= 0) close(amfd);
        crash_write_str(fd, "\n");
        close(fd);
        g_btFd = -1;
    }
    // 读档窗口内崩溃：把触发崩溃的存档隔离为 .bad，避免下次进游戏反复闪退。
    // 仅在信号处理器末尾执行（崩溃日志已落盘），随后立即恢复默认处理退出。
    if (g_lastStatePath[0] && g_framesAfterLoad < 30) {
        char bad[640];
        snprintf(bad, sizeof(bad), "%s.bad", g_lastStatePath);
        rename(g_lastStatePath, bad);
    }
    // 恢复默认处理后再次触发，让系统产生标准 tombstone
    signal(sig, SIG_DFL);
    raise(sig);
    _exit(1);
}
static void crash_install(const char* systemDir) {
    if (systemDir && systemDir[0])
        snprintf(g_crashPath, sizeof(g_crashPath), "%s/.psp_crash.log", systemDir);
    else
        snprintf(g_crashPath, sizeof(g_crashPath), "/sdcard/Download/.psp_crash.log");
    g_crashing = 0;
    if (g_coreLogFd >= 0) { close(g_coreLogFd); g_coreLogFd = -1; }
    // 每次进游戏清空核心日志，避免上一局的旧日志干扰本次诊断
    if (g_crashPath[0]) {
        char lp[640];
        snprintf(lp, sizeof(lp), "%s", g_crashPath);
        char* dot = strstr(lp, ".psp_crash.log");
        if (dot) { strcpy(dot, ".psp_core.log"); unlink(lp); }
        // stdout/stderr 重定向到 .psp_core.err：核心/GLideN64 用 printf/fprintf 打出的最后信息
        //（含 bionic abort 提示、std 异常等）也会被留下来，随 /api/emulator/status 的 stderr 字段回传
        strcpy(lp, g_crashPath);
        dot = strstr(lp, ".psp_crash.log");
        if (dot) {
            strcpy(dot, ".psp_core.err");
            int efd = open(lp, O_WRONLY | O_CREAT | O_TRUNC, 0666);
            if (efd >= 0) {
                dup2(efd, 1);
                dup2(efd, 2);
                if (efd > 2) close(efd);
            }
        }
    }
    STAGE("init");
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = crash_handler;
    sa.sa_flags = SA_SIGINFO;
    sigemptyset(&sa.sa_mask);
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
    sigaction(SIGILL, &sa, NULL);
}
const char* psp_crash_report(void) {
    static char buf[512];
    buf[0] = 0;
    if (!g_crashPath[0]) return buf;
    FILE* f = fopen(g_crashPath, "r");
    if (!f) return buf;
    size_t r = fread(buf, 1, sizeof(buf) - 1, f);
    buf[r] = 0;
    fclose(f);
    return buf;
}

// PPSSPP 的 glsym 在启动时解析全部 GLES2 标准函数 + 扩展函数。
// Android 上 eglGetProcAddress 对标准 GLES2 函数通常返回 NULL，必须优先
// 从 libGLESv2.so 显式 dlsym（RTLD_GLOBAL 让核心的 dlsym 也能命中），
// 否则核心拿到 NULL 函数指针，在 retro_run() 里调用即 sig=11 addr=0x0。
static void* g_glesLib = NULL;
static void (*lr_get_proc_address(const char* name))(void) {
    if (!g_glesLib) g_glesLib = dlopen("libGLESv2.so", RTLD_NOW | RTLD_GLOBAL);
    void* p = g_glesLib ? dlsym(g_glesLib, name) : NULL;
    if (!p) p = (void*) eglGetProcAddress(name);
    if (!p) p = dlsym(RTLD_DEFAULT, name);
    return (void (*)(void)) p;
}
// v7.3 GPU 直出：核心始终渲染到默认帧缓冲 0（即已绑定的 EGL 窗口 surface），
// 由 eglSwapBuffers 直接上屏，零 FBO / 零 blit / 零 glReadPixels。
// 关键：v6.9 证明核心在 fb=0 下能稳定跑 53 帧；v7.0/v7.1 让核心渲染到自建 FBO
// （返回 H.fbo）后稳定崩在 vr=13 core:run addr=0x8。32 位 PPSSPP 的 GLES2 后端对
// 外部 FBO 有隐含假设（stencil/attachment/glDrawBuffers），在 Mali-G51 上触发空指针，
// 因此回到 fb=0 这条已验证稳定的核心路径。
static uintptr_t lr_get_current_framebuffer(void) {
    // N64 (mupen64plus-next/GLideN64)：glsm 在 glsm_state_setup 里会对 get_current_framebuffer()
    // 的返回值做 glGetFramebufferAttachmentParameteriv；GLES 对默认帧缓冲 0 做该查询是非法操作，
    // 会留下未初始化的栈垃圾。因此 N64 返回桥自建的离屏 FBO（颜色纹理 + 16 位深度），
    // 核心整帧渲染到该 FBO，帧边界由桥 blit 到窗口默认帧缓冲并 eglSwapBuffers（全程 GPU）。
    // PSP 仍返回 0（PPSSPP 自身渲染到 fb 0，v6.9/v7.3 已验证稳定）。
    if (P.platform == LR_N64 && H.fbo) return (uintptr_t) H.fbo;
    return 0;
}

static bool hw_egl_create(void) {
    STAGE("egl:create");
    memset(&H, 0, sizeof(H));
    H.dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (H.dpy == EGL_NO_DISPLAY) { LOGE("EGL: no display"); return false; }
    EGLint major = 0, minor = 0;
    if (!eglInitialize(H.dpy, &major, &minor)) { LOGE("EGL: init failed"); return false; }
    if (!eglBindAPI(EGL_OPENGL_ES_API)) { LOGE("EGL: bind GLES API failed"); return false; }
    // 核心是 USING_GLES2 构建（GL 符号全是 GLES2），优先 GLES2 上下文最匹配；
    // GLES3 不可用或兼容问题再尝试 GLES2 的其它配置。
    // v7.8 优先 GLES3：PPSSPP 的 Draw::OpenGLContext 需要 GL_EXT_shader_texture_lod /
    // 非幂等纹理等能力，GLES2 上下文下部分 32 位 Mali 驱动创建 draw_ 失败并留 NULL，
    // 直到 CopyToOutput 解引用 draw_->GetDataFormatSupport 才崩。GLES3 上下文向后兼容
    // GLES2 核心调用，且能提供更完整的扩展；失败再回退 GLES2。
    const int versions[2] = { 3, 2 };
    bool ok = false;
    for (int vi = 0; vi < 2 && !ok; vi++) {
        int ver = versions[vi];
        EGLint renderable = (ver == 3) ? EGL_OPENGL_ES3_BIT_KHR : EGL_OPENGL_ES2_BIT;
        // 先试带 16 位深度缓冲，失败再放宽到不要求深度：
        // 部分 Mali-G51 pbuffer 驱动在 EGL_DEPTH_SIZE=16 下 chooseConfig 返回空。
        for (int di = 0; di < 2 && !ok; di++) {
        EGLint depth = di == 0 ? 16 : 0;
        // 必须支持 EGL_WINDOW_BIT：GPU 直出要把 EGL surface 绑到 SurfaceView 窗口。
        // 同时保留 PBUFFER_BIT 供 psp_init 阶段（窗口尚未创建）做冒烟测试。
        const EGLint cfgAttr[] = {
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT | EGL_PBUFFER_BIT,
            EGL_RENDERABLE_TYPE, renderable,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_DEPTH_SIZE, depth,
            EGL_NONE
        };
        EGLint n = 0;
        if (!eglChooseConfig(H.dpy, cfgAttr, &H.cfg, 1, &n) || n < 1) continue;
        const EGLint ctxAttr[] = { EGL_CONTEXT_CLIENT_VERSION, ver, EGL_NONE };
        H.ctx = eglCreateContext(H.dpy, H.cfg, EGL_NO_CONTEXT, ctxAttr);
        if (H.ctx == EGL_NO_CONTEXT) continue;
        const EGLint surfAttr[] = { EGL_WIDTH, 640, EGL_HEIGHT, 480, EGL_NONE };
        H.surf = eglCreatePbufferSurface(H.dpy, H.cfg, surfAttr);
        if (H.surf == EGL_NO_SURFACE) {
            eglDestroyContext(H.dpy, H.ctx); H.ctx = EGL_NO_CONTEXT; continue;
        }
        // 冒烟测试：真正绑定并读一次 GL 版本，确认驱动可用，避免坏驱动让核心崩溃
        STAGE("egl:smoke_makeCurrent");
        if (!eglMakeCurrent(H.dpy, H.surf, H.surf, H.ctx)) {
            LOGE("EGL: makeCurrent smoke failed 0x%x", eglGetError());
            eglDestroySurface(H.dpy, H.surf); H.surf = EGL_NO_SURFACE;
            eglDestroyContext(H.dpy, H.ctx); H.ctx = EGL_NO_CONTEXT;
            continue;
        }
        STAGE("egl:smoke_glGetString");
        const char* glver = (const char*) glGetString(GL_VERSION);
        const char* glren = (const char*) glGetString(GL_RENDERER);
        LOGI("EGL GLES%d smoke: ver=%s ren=%s", ver, glver ? glver : "(null)", glren ? glren : "(null)");
        if (!glver || !glver[0]) {
            eglMakeCurrent(H.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            eglDestroySurface(H.dpy, H.surf); H.surf = EGL_NO_SURFACE;
            eglDestroyContext(H.dpy, H.ctx); H.ctx = EGL_NO_CONTEXT;
            continue;
        }
        H.glesMajor = ver;
        if (glren) { snprintf(H.renderer, sizeof(H.renderer), "%s", glren); H.renderer[60] = 0; }
        // 解绑，等渲染线程 hw_activate() 再绑定，避免跨线程持有当前上下文
        eglMakeCurrent(H.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        ok = true;
        } // depth loop
    }
    if (!ok) { LOGE("EGL: no usable GLES3/GLES2 context"); return false; }
    H.eglReady = true;
    LOGI("EGL ready: %d.%d GLES%d renderer=%s", major, minor, H.glesMajor, H.renderer);
    return true;
}

// ---------- GPU 直出：离屏 FBO + 全屏 blit 着色器 ----------
// 核心渲染到离屏 FBO(H.fbo)，再由极简 GLES2 程序把 FBO 纹理贴到窗口默认帧缓冲并
// eglSwapBuffers 直接上屏。全程 GPU，零 glReadPixels / 零 CPU 像素回读。
static GLuint blit_compile(GLenum type, const char* src) {
    GLuint sh = glCreateShader(type);
    glShaderSource(sh, 1, &src, NULL);
    glCompileShader(sh);
    GLint ok = 0;
    glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[256]; GLint len = 0;
        glGetShaderInfoLog(sh, sizeof(log) - 1, &len, log);
        log[len > 0 ? len : 0] = 0;
        LOGE("blit shader compile failed: %s", log);
        glDeleteShader(sh);
        return 0;
    }
    return sh;
}
static bool blit_program_init(void) {
    static const char* VS =
        "attribute vec2 aPos; attribute vec2 aUv; varying vec2 vUv;\n"
        "void main(){ vUv=aUv; gl_Position=vec4(aPos,0.0,1.0); }\n";
    // 片元着色器与 gba_gles.c 的 kFS 同公式（对应 EmuRenderer.applyEnhance / applyCrt）：
    //   灰 = (77R+150G+29B)/256；对比度 / 饱和度拉伸；unsharp：v += (4v-四邻域和)*amt/400；
    //   CRT 扫描线：游戏像素奇数行乘 dark 系数。旋转在顶点纹理坐标上完成，不进入片元。
    static const char* FS =
        "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
        "precision highp float;\n"
        "#else\n"
        "precision mediump float;\n"
        "#endif\n"
        "varying vec2 vUv; uniform sampler2D uTex;\n"
        "uniform vec2 uTexel; uniform vec2 uSize;\n"
        "uniform float uSharp; uniform float uCon; uniform float uSat; uniform float uCrt;\n"
        "void main(){\n"
        "  vec3 col = texture2D(uTex, vUv).rgb;\n"
        "  if (uSharp > 0.0) {\n"
        "    float gray = dot(col, vec3(0.30078125, 0.5859375, 0.11328125));\n"
        "    col = (col - 0.5) * uCon + 0.5;\n"
        "    col = vec3(gray) + (col - vec3(gray)) * uSat;\n"
        "    vec3 l = texture2D(uTex, vUv - vec2(uTexel.x, 0.0)).rgb;\n"
        "    vec3 rr = texture2D(uTex, vUv + vec2(uTexel.x, 0.0)).rgb;\n"
        "    vec3 u = texture2D(uTex, vUv - vec2(0.0, uTexel.y)).rgb;\n"
        "    vec3 d = texture2D(uTex, vUv + vec2(0.0, uTexel.y)).rgb;\n"
        "    col = col + (4.0 * col - (l + rr + u + d)) * uSharp;\n"
        "  }\n"
        "  if (uCrt > 0.0) {\n"
        "    float row = floor(vUv.y * uSize.y);\n"
        "    if (mod(row, 2.0) > 0.5) col *= uCrt;\n"
        "  }\n"
        "  gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);\n"
        "}\n";
    GLuint vs = blit_compile(GL_VERTEX_SHADER, VS);
    GLuint fs = blit_compile(GL_FRAGMENT_SHADER, FS);
    if (!vs || !fs) { if (vs) glDeleteShader(vs); if (fs) glDeleteShader(fs); return false; }
    GLuint p = glCreateProgram();
    glAttachShader(p, vs); glAttachShader(p, fs);
    glLinkProgram(p);
    glDeleteShader(vs); glDeleteShader(fs);
    GLint ok = 0;
    glGetProgramiv(p, GL_LINK_STATUS, &ok);
    if (!ok) { LOGE("blit program link failed"); glDeleteProgram(p); return false; }
    H.blitProg = p;
    H.blitPosLoc = glGetAttribLocation(p, "aPos");
    H.blitUvLoc = glGetAttribLocation(p, "aUv");
    H.blitTexLoc = glGetUniformLocation(p, "uTex");
    H.blitTexelLoc = glGetUniformLocation(p, "uTexel");
    H.blitSizeLoc = glGetUniformLocation(p, "uSize");
    H.blitSharpLoc = glGetUniformLocation(p, "uSharp");
    H.blitConLoc = glGetUniformLocation(p, "uCon");
    H.blitSatLoc = glGetUniformLocation(p, "uSat");
    H.blitCrtLoc = glGetUniformLocation(p, "uCrt");
    return true;
}
static void fbo_release(void) {
    if (H.fbo) { glDeleteFramebuffers(1, &H.fbo); H.fbo = 0; }
    if (H.fboTex) { glDeleteTextures(1, &H.fboTex); H.fboTex = 0; }
    if (H.fboDepth) { glDeleteRenderbuffers(1, &H.fboDepth); H.fboDepth = 0; }
    H.fboW = H.fboH = 0;
}
static bool fbo_create(int w, int h) {
    fbo_release();
    if (w < 16 || h < 16) { w = 480; h = 272; }
    glGenFramebuffers(1, &H.fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, H.fbo);
    glGenTextures(1, &H.fboTex);
    glBindTexture(GL_TEXTURE_2D, H.fboTex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, H.fboTex, 0);
    glGenRenderbuffers(1, &H.fboDepth);
    glBindRenderbuffer(GL_RENDERBUFFER, H.fboDepth);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT16, w, h);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, H.fboDepth);
    GLint st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glBindRenderbuffer(GL_RENDERBUFFER, 0);
    if (st != GL_FRAMEBUFFER_COMPLETE) {
        LOGE("FBO incomplete: 0x%x", (unsigned) st);
        fbo_release();
        return false;
    }
    H.fboW = w; H.fboH = h;
    LOGI("FBO %dx%d ready", w, h);
    return true;
}
// ---------- N64 帧边界：离屏 FBO → 窗口默认帧缓冲（全 GPU） ----------
// 核心（GLideN64）把整帧渲染到桥提供的离屏 FBO(H.fbo)，这里用 blit 着色器做
// 「旋转 + 清晰度增强/CRT + 等比居中」后铺到窗口默认帧缓冲（全屏 SurfaceView 为 16:9 时
// 4:3 画面两侧留黑边；旋转 90/270 后按 3:4 重新居中），随后 eglSwapBuffers 上屏。
// 全程 GPU，零 CPU 像素拷贝/回读；后处理公式与 gba_gles.c / EmuRenderer.applyEnhance 一致。
// 注意贴图坐标约定：FBO 纹理 v=0 是 GL 底部（游戏画面底部），与 gba_gles 的 CPU 帧
// （v=0 为顶部）相反，因此旋转映射的 v 轴要翻转。
static void n64_blit_to_window(int ww, int wh) {
    if (ww <= 0 || wh <= 0 || H.fboW <= 0 || H.fboH <= 0) return;
    int filter = sDispFilter;
    int sharp = sDispSharp;
    int crt = sDispCrt;
    int rot = sDispRot;
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_CULL_FACE);
    glDisable(GL_BLEND);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
    glDepthMask(GL_FALSE);
    glViewport(0, 0, ww, wh);
    glClearColor(0.0f, 0.0f, 0.0f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);
    // 目标矩形：按（旋转后的）画面宽高比等比适配窗口并居中
    bool quarter = (rot == 90 || rot == 270);
    double aspect = (double) H.fboW / (double) H.fboH;
    if (quarter) aspect = 1.0 / aspect;
    int dw = ww, dh = (int) ((double) ww / aspect + 0.5);
    if (dh > wh) { dh = wh; dw = (int) ((double) wh * aspect + 0.5); }
    if (dw < 1) dw = 1;
    if (dh < 1) dh = 1;
    int dx = (ww - dw) / 2, dy = (wh - dh) / 2;
    glViewport(dx, dy, dw, dh);
    glUseProgram(H.blitProg);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, H.fboTex);
    // 清晰像素 = 最近邻；怀旧/平滑 = 双线性（FBO 纹理 NPOT，仅允许 CLAMP_TO_EDGE + 非 mip 过滤）
    GLint tf = (filter == 0) ? GL_NEAREST : GL_LINEAR;
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, tf);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, tf);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glUniform1i(H.blitTexLoc, 0);
    // 清晰度增强 / CRT 档位系数与 gba_gles.c（EmuRenderer.applyEnhance）完全一致
    static const float kAmt[4] = { 0.0f, 0.225f, 0.40f, 0.625f };   // amt/400
    static const float kCon[4] = { 1.0f, 1.10f, 1.22f, 1.38f };
    static const float kSat[4] = { 1.0f, 1.08f, 1.18f, 1.32f };
    static const float kDark[4] = { 0.0f, 0.82f, 0.70f, 0.58f };
    glUniform2f(H.blitTexelLoc, 1.f / (float) H.fboW, 1.f / (float) H.fboH);
    glUniform2f(H.blitSizeLoc, (float) H.fboW, (float) H.fboH);
    glUniform1f(H.blitSharpLoc, kAmt[sharp]);
    glUniform1f(H.blitConLoc, kCon[sharp]);
    glUniform1f(H.blitSatLoc, kSat[sharp]);
    glUniform1f(H.blitCrtLoc, kDark[crt]);
    // 顶点：全屏四边形（视口已裁到目标矩形），纹理坐标按旋转角度重排（顺时针）
    // v=0 为纹理底部：tl=左上角显示区
    float tlx = 0, tly = 1, trx = 1, try_ = 1, blx = 0, bly = 0, brx = 1, bry = 0;
    if (rot == 90) {
        // 原图左下 -> 屏幕左上，原图右上 -> 屏幕左下（顺时针 90°）
        tlx = 0; tly = 0; trx = 0; try_ = 1; blx = 1; bly = 0; brx = 1; bry = 1;
    } else if (rot == 180) {
        tlx = 1; tly = 0; trx = 0; try_ = 0; blx = 1; bly = 1; brx = 0; bry = 1;
    } else if (rot == 270) {
        tlx = 1; tly = 1; trx = 1; try_ = 0; blx = 0; bly = 1; brx = 0; bry = 0;
    }
    typedef struct { GLfloat x, y, u, v; } BlitVtx;
    BlitVtx quad[4] = {
        { -1.f, -1.f, blx, bly },
        {  1.f, -1.f, brx, bry },
        { -1.f,  1.f, tlx, tly },
        {  1.f,  1.f, trx, try_ },
    };
    glEnableVertexAttribArray((GLuint) H.blitPosLoc);
    glEnableVertexAttribArray((GLuint) H.blitUvLoc);
    glVertexAttribPointer((GLuint) H.blitPosLoc, 2, GL_FLOAT, GL_FALSE, sizeof(BlitVtx), &quad[0].x);
    glVertexAttribPointer((GLuint) H.blitUvLoc, 2, GL_FLOAT, GL_FALSE, sizeof(BlitVtx), &quad[0].u);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glDisableVertexAttribArray((GLuint) H.blitPosLoc);
    glDisableVertexAttribArray((GLuint) H.blitUvLoc);
    glBindTexture(GL_TEXTURE_2D, 0);
    glUseProgram(0);
    glViewport(0, 0, ww, wh);
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
}

// v7.3 帧边界呈现：核心已把整帧渲染到默认帧缓冲 0（窗口 surface），
// 只需 eglSwapBuffers 上屏。零 FBO / 零 blit / 零 GL 状态改动 / 零 CPU 回读。
static void hw_direct_present(unsigned gameW, unsigned gameH) {
    (void) gameW; (void) gameH;
    if (!H.direct) return;
    STAGE("direct:makeCurrent");
    if (eglGetCurrentContext() != H.ctx) {
        if (!eglMakeCurrent(H.dpy, H.surf, H.surf, H.ctx)) {
            LOGE("direct: makeCurrent failed 0x%x", eglGetError());
            return;
        }
    }
    EGLint ww = 0, wh = 0;
    eglQuerySurface(H.dpy, H.surf, EGL_WIDTH, &ww);
    eglQuerySurface(H.dpy, H.surf, EGL_HEIGHT, &wh);
    if (ww <= 0 || wh <= 0) return;
    H.winW = ww; H.winH = wh;
    // N64：核心渲染在离屏 FBO（4:3 例如 640x480），先 blit 到窗口默认帧缓冲（按 4:3 居中
    // 黑边适配 16:9 全屏 SurfaceView），再回读预览 / eglSwapBuffers。
    if (P.platform == LR_N64 && H.fbo && H.blitProg && H.fboTex) {
        n64_blit_to_window(ww, wh);
    }
    // v7.13：手机预览。仅当手机端正在拉流（Java 侧 nativeSetPreviewWant(true)）时，
    // 在 eglSwapBuffers 之前回读一帧默认帧缓冲（约 8fps）。此时上下文/渲染结果确定，
    // 且不改变任何核心 GL 状态；手机不观看时零开销。
    if (H.previewWant && H.prevBuf && H.prevW == ww && H.prevH == wh) {
        int64_t tnow = psp_now_ms();
        if (tnow >= H.prevNextMs) {
            glPixelStorei(GL_PACK_ALIGNMENT, 4);
            glReadPixels(0, 0, ww, wh, GL_RGBA, GL_UNSIGNED_BYTE, H.prevBuf);
            H.prevFresh = true;
            H.prevNextMs = tnow + 150;
        }
    }
    STAGE("direct:swap");
    eglSwapBuffers(H.dpy, H.surf);
}

// 由 Java surfaceCreated/Changed 调用，记录窗口；真正的 EGL/FBO 建立在渲染线程 hw_direct_setup 完成
void psp_attach_window(void* nativeWindow) {
    H.win = (ANativeWindow*) nativeWindow;
    H.wantDirect = (H.win != NULL);
    LOGI("psp_attach_window: win=%p wantDirect=%d", H.win, H.wantDirect ? 1 : 0);
}
void psp_detach_window(void) {
    if (H.win) { ANativeWindow_release(H.win); H.win = NULL; }
    H.wantDirect = false;
    H.direct = false;
}

// 在渲染线程首次进入 hw_ensure 时建立窗口 surface，让核心直接渲染到默认帧缓冲 0。
// 失败时保留原 pbuffer surface 完好，并清 wantDirect 避免每帧重试。
static bool hw_direct_setup(void) {
    STAGE("direct:setup");
    if (!H.eglReady || !H.win) return false;
    int w, h;
    if (P.platform == LR_N64) {
        // N64：窗口缓冲取 SurfaceView 自身像素尺寸（通常是 1280x720 / 1920x1080），
        // 核心只渲染 640x480 到离屏 FBO，再 blit 到窗口默认帧缓冲（4:3 居中留黑边）。
        w = ANativeWindow_getWidth(H.win);
        h = ANativeWindow_getHeight(H.win);
        if (w < 64 || h < 64) { w = 1280; h = 720; }
        if (w > 1920) { h = (int) ((long long) h * 1920 / w); w = 1920; }
        if (h & 1) h++;
        ANativeWindow_setBuffersGeometry(H.win, w, h, 0);
        H.fboW = (P.vw >= 16 && P.vh >= 16) ? (int) P.vw : 640;
        H.fboH = (P.vw >= 16 && P.vh >= 16) ? (int) P.vh : 480;
    } else {
        // PSP：窗口 buffer 尺寸锁定为原生分辨率（480x272），与核心输出一致，
        // 核心 glViewport 铺满整个窗口；SurfaceFlinger 负责按 SurfaceView 比例拉伸上屏。
        w = (P.vw >= 16 && P.vh >= 16) ? (int) P.vw : 480;
        h = (P.vw >= 16 && P.vh >= 16) ? (int) P.vh : 272;
        ANativeWindow_setBuffersGeometry(H.win, w, h, 0);
        H.fboW = w; H.fboH = h;
    }
    EGLSurface winSurf = eglCreateWindowSurface(H.dpy, H.cfg, H.win, NULL);
    if (winSurf == EGL_NO_SURFACE) {
        LOGE("direct: eglCreateWindowSurface failed 0x%x", eglGetError());
        H.wantDirect = false;
        return false;
    }
    STAGE("direct:makeCurrent");
    // 先解绑旧 pbuffer，再绑定窗口 surface 做冒烟
    eglMakeCurrent(H.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (!eglMakeCurrent(H.dpy, winSurf, winSurf, H.ctx)) {
        LOGE("direct: makeCurrent failed 0x%x", eglGetError());
        eglMakeCurrent(H.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        eglDestroySurface(H.dpy, winSurf);
        eglMakeCurrent(H.dpy, H.surf, H.surf, H.ctx);
        H.wantDirect = false;
        return false;
    }
    // 全部就绪后才销毁冒烟 pbuffer 并切换到窗口 surface
    if (H.surf != EGL_NO_SURFACE && H.surf != winSurf) eglDestroySurface(H.dpy, H.surf);
    H.surf = winSurf;
    H.direct = true;
    H.frameReady = false;
    // v7.13 手机预览回读缓冲（窗口尺寸）
    free(H.prevBuf);
    H.prevBuf = (uint8_t*) malloc((size_t) w * (size_t) h * 4);
    H.prevW = H.prevBuf ? w : 0;
    H.prevH = H.prevBuf ? h : 0;
    H.prevFresh = false;
    H.prevNextMs = 0;
    // 窗口 surface 已切换，必须让核心重建 GL 资源（ContextReset）
    H.hwActive = false;
    LOGI("GPU direct ready (%s): win=%dx%d fbo=%dx%d renderer=%s",
         P.platform == LR_N64 ? "n64" : "psp", w, h, H.fboW, H.fboH, H.renderer);
    return true;
}

static void hw_egl_destroy(void) {
    if (H.dpy != EGL_NO_DISPLAY) {
        // 删除 GL 对象前必须保持 context current，否则调用落在空 context 上
        if (eglGetCurrentContext() == H.ctx) {
            if (H.blitProg) { glDeleteProgram(H.blitProg); H.blitProg = 0; }
            fbo_release();
        }
        eglMakeCurrent(H.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (H.surf != EGL_NO_SURFACE) eglDestroySurface(H.dpy, H.surf);
        if (H.ctx != EGL_NO_CONTEXT) eglDestroyContext(H.dpy, H.ctx);
        eglTerminate(H.dpy);
    }
    if (H.win) { ANativeWindow_release(H.win); H.win = NULL; }
    free(H.prevBuf);
    free(H.raw);
    memset(&H, 0, sizeof(H));
}

// 崩溃自愈哨兵：.hw_probe 记录硬件渲染的连续崩溃次数。
// 每次尝试硬件渲染前递增；连续崩溃 2 次后自动锁定软件渲染，避免无限闪退；
// 硬件稳定渲染 20 帧后清零，用户也可通过设置「硬件 GLES」主动清零重试。
static int hw_probe_read(const char* systemDir) {
    if (!systemDir || !systemDir[0]) return 0;
    char p[600];
    snprintf(p, sizeof(p), "%s/.hw_probe", systemDir);
    FILE* f = fopen(p, "r");
    if (!f) return 0;
    int n = 0;
    if (fscanf(f, "%d", &n) != 1 || n < 0) n = 0;
    fclose(f);
    return n;
}
static void hw_probe_write(const char* systemDir, int count) {
    if (!systemDir || !systemDir[0]) return;
    snprintf(H.probePath, sizeof(H.probePath), "%s/.hw_probe", systemDir);
    FILE* f = fopen(H.probePath, "w");
    if (f) { fprintf(f, "%d", count); fclose(f); }
    else H.probePath[0] = 0;
}
static void hw_probe_clear(void) {
    if (H.probePath[0]) { remove(H.probePath); H.probePath[0] = 0; }
    else if (P.systemDir[0]) {
        char p[600]; snprintf(p, sizeof(p), "%s/.hw_probe", P.systemDir); remove(p);
    }
}
static void crash_clear(void) {
    if (g_crashPath[0]) remove(g_crashPath);
}
// 判断上次崩溃是否发生在已修复的崩溃点：
//  - state:postload_run（v6.5 修复：读档后不再裸跑 C.run()）
//  - video:glReadPixels / makeCurrent / bindFbo / glFinish（v6.6/v6.8 修复：回读前绑定 EGL 上下文）
//  - core:run 且 vdiag 显示 ver=6.8 hw=1 egl=1（v6.8 硬件已全线打通，仅因 32 位核心
//    FastMemory/JIT 配置不当在 core:run 内部空指针；v6.9 改用 IR JIT + 关 FastMemory）
// 这类崩溃不代表硬件渲染本身不可用，不应消耗硬件重试次数、更不应把旧探针锁死。
static bool crash_is_fixed_bug(void) {
    if (!g_crashPath[0]) return false;
    FILE* f = fopen(g_crashPath, "r");
    if (!f) return false;
    char buf[512];
    size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    buf[n] = 0;
    if (strstr(buf, "stage=state:postload_run") != NULL
        || strstr(buf, "stage=video:glReadPixels") != NULL
        || strstr(buf, "stage=video:makeCurrent") != NULL
        || strstr(buf, "stage=video:bindFbo") != NULL
        || strstr(buf, "stage=video:glFinish") != NULL)
        return true;
    if (strstr(buf, "stage=core:run") != NULL
        && strstr(buf, "ver=6.8") != NULL
        && strstr(buf, "hw=1 egl=1") != NULL)
        return true;
    // v7.0 彻底重写为 GPU 直出，删除了 glReadPixels 回读路径；
    // 旧版遗留的回读崩溃（ver=6.9 glReadPixels）与直出新架构无关，不该锁死硬件。
    if (strstr(buf, "stage=video:glReadPixels") != NULL
        && strstr(buf, "ver=6.9") != NULL)
        return true;
    // v7.0/v7.1 的 core:run 空指针：v7.0 在 video_refresh 回调栈内做 blit/swap，
    // v7.1 移到帧边界但核心仍渲染到自建 FBO(fb=H.fbo)，两者都稳定崩在 vr=13。
    // v7.3 回到 fb=0 默认帧缓冲直出（v6.9 已验证核心在 fb=0 稳定跑 53 帧），
    // 这些旧崩溃代表已修复的 bug，不该锁死硬件直出。
    if (strstr(buf, "stage=core:run") != NULL
        && strstr(buf, "direct=1") != NULL
        && (strstr(buf, "ver=7.0") != NULL || strstr(buf, "ver=7.1") != NULL
            || strstr(buf, "ver=7.3") != NULL || strstr(buf, "ver=7.4") != NULL
            || strstr(buf, "ver=7.7") != NULL || strstr(buf, "ver=7.8") != NULL))
        return true;
    return false;
}
// 一次性哨兵：针对「已修复崩溃点」只给一次硬件重试机会，避免新版仍崩时无限闪退。
static const char* fix_retry_path(void) {
    static char p[620];
    // 优先用 g_crashPath 所在目录（psp_init 前后都有效），回退 P.systemDir
    const char* base = NULL;
    if (g_crashPath[0]) {
        const char* slash = strrchr(g_crashPath, '/');
        if (slash) {
            size_t len = (size_t)(slash - g_crashPath);
            if (len < sizeof(p) - 24) {
                memcpy(p, g_crashPath, len);
                memcpy(p + len, "/.hw_fix_tried", 15);
                return p;
            }
        }
    }
    base = P.systemDir[0] ? P.systemDir : NULL;
    if (!base) return NULL;
    snprintf(p, sizeof(p), "%s/.hw_fix_tried", base);
    return p;
}
// 每次核心崩溃根因有实质修复时升级此版本，放行一次干净的硬件直出机会：
// 7.9 修复 context_reset 时序：首次 hw_ensure 后立即 C.reset() 令核心以有效
// draw_ 重建 GPU，根除 draw_->SetScissorRect(this=NULL) 的 core:run addr=0x8 崩溃。
// 7.10：v7.9 的 C.reset() 未能根除 core:run addr=0x8；本版在崩溃现场额外抓取
// 寄存器(LR/SP)与栈顶，精确定位调用 SetScissorRect 的上游后再做核心层修复。
// 7.11（真根因，桥接层 1 行修复）：崩溃现场 LR=PresentationCommon::CopyToOutput+0x1c0，
// faultPC=Draw::OpenGLContext::SetScissorRect+0x18（curRenderStep_==NULL 解引用 [r4,#8]）。
// 原因是本桥接在 sPerfMode==0 时把 ppsspp_skip_buffer_effects 设为 enabled，核心
// g_Config.bSkipBufferEffects=true → useBufferedRendering_=false，走
// PrepareCopyDisplayToOutput→DrawFramebufferToOutput→CopyToOutput 这条「无缓冲」路径；
// 它在 EmuFrame 的 draw->BindFramebufferAsRenderTarget(PrimarySwapchain,"BackBuffer")
// 之前执行，一旦该帧末尾没有活动的 GLRenderStep（flush/readback 后 curRenderStep_=nullptr），
// CopyToOutput 首行 draw_->SetScissorRect(0,0,480,272) 必然空指针崩溃。
// 修复：始终上报 disabled，让核心走标准有缓冲渲染（内部 FBO → BackBuffer 绑定后 CopyToOutput）。
#define FIX_RETRY_VER "7.39"
static bool fix_retry_used(void) {
    const char* p = fix_retry_path();
    if (!p) return false;
    FILE* f = fopen(p, "r");
    if (!f) return false;
    char buf[16] = {0};
    size_t n = fread(buf, 1, sizeof(buf) - 1, f);
    fclose(f);
    buf[n] = 0;
    return strcmp(buf, FIX_RETRY_VER) == 0;
}
static void fix_retry_mark(void) {
    const char* p = fix_retry_path();
    if (!p) return;
    FILE* f = fopen(p, "w");
    if (f) { fputs(FIX_RETRY_VER, f); fclose(f); }
}
static void fix_retry_clear(void) {
    const char* p = fix_retry_path();
    if (p) remove(p);
}
void psp_reset_hw_probe(void) {
    hw_probe_clear();
    crash_clear();
    fix_retry_clear();
    sWantHw = 1;
}

// 必须在运行核心的渲染线程上首次调用：绑定 EGL 上下文并让核心重建 GL 资源。
// 关键：retro_run / retro_unserialize / retro_serialize / retro_reset 任一调用前
// 都必须先完成，否则核心会在无 GL 上下文时启动 GPU 线程导致段错误闪退。
static bool hw_ensure(void) {
    if (!H.eglReady || !H.hasCb) return false;
    // Java 侧已 attach SurfaceView 窗口：在渲染线程建立 GPU 直出（窗口 surface + 离屏 FBO + blit）
    if (H.wantDirect && !H.direct) {
        if (!hw_direct_setup()) {
            LOGE("PSP GPU direct setup failed, abort HW (no glReadPixels fallback)");
            return false;
        }
    }
    STAGE("hw:makeCurrent");
    if (!eglMakeCurrent(H.dpy, H.surf, H.surf, H.ctx)) {
        LOGE("EGL: makeCurrent failed: 0x%x", eglGetError());
        return false;
    }
    if (H.hwActive) return true;
    if (P.platform == LR_N64) {
        // N64(GLideN64)：核心渲染到桥提供的离屏 FBO。必须在 context_reset 之前建好 FBO
        // 与 blit 着色器——glsm_state_setup 会在此刻调用 get_current_framebuffer() 并读取附件。
        if (!H.fbo && !fbo_create((int) P.vw, (int) P.vh)) {
            LOGE("N64: FBO create failed");
            return false;
        }
        if (!H.blitProg && !blit_program_init()) {
            LOGE("N64: blit program init failed");
            return false;
        }
    }
    STAGE("hw:context_reset");
    if (H.cb.context_reset) H.cb.context_reset();
    // 校验核心确实建立了可用 GL 上下文：若 glGetString 返回空，说明驱动/函数指针
    // 解析失败，此时绝不能让核心裸跑 C.run()（会在 GPU 线程空指针 sig=11）。
    const char* v = (const char*) glGetString(GL_VERSION);
    if (!v || !v[0]) {
        LOGE("PSP HW: context_reset produced no GL_VERSION, abort HW");
        if (H.cb.context_destroy) H.cb.context_destroy();
        eglMakeCurrent(H.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        H.eglReady = false; H.hwActive = false; H.hasCb = false;
        return false;
    }
    H.hwActive = true;
    const char* r = (const char*) glGetString(GL_RENDERER);
    if (r) {
        snprintf(H.renderer, sizeof(H.renderer), "%s", r);
        if (strlen(H.renderer) > 60) H.renderer[60] = 0;
    }
    LOGI("PSP GLES HW active: %s", H.renderer);
    return true;
}

const char* psp_hw_renderer(void) { return H.hwActive ? H.renderer : ""; }
bool psp_hw_active(void) { return H.hwActive; }
// Java 侧据此判断 GPU 直出是否真正建立；若 false（降级软件）则回退 Canvas 绘制
bool psp_is_direct_active(void) { return H.direct && H.hwActive; }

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
    static const char* const n64[] = {"n64","z64","v64",NULL};
    if (ext_is(path, n64)) return LR_N64;
    if (ext_is(path, psp)) return LR_PSP;
    if (ext_is(path, ps1)) return LR_PS1;
    return LR_PSP; // default
}

static const char* core_so_name(LrPlatform p) {
    switch (p) {
        case LR_PS1: return "libpsxcore.so";
        case LR_N64: return "libn64core.so";
        default:     return "libretro.so";
    }
}

// ---------- libretro callbacks ----------
static void lr_video_refresh(const void* data, unsigned width, unsigned height, size_t pitch) {
    if (width == 0 || height == 0) return;
    // ---- GLES 硬件帧（GPU 直出）：核心已渲染到离屏 FBO ----
    // 关键（v7.1）：video_refresh 是在 C.run() 调用栈内部被核心回调的，此时绝对不能
    // 碰 GL/EGL 状态（不能 eglMakeCurrent / glBindFramebuffer(0) / blit / eglSwapBuffers，
    // 更不能 fbo_create 删掉核心正在绑定的 FBO 或重入 context_reset）。v7.0 正是因为在
    // 回调里做这些操作破坏了核心 GL 状态机，导致 32 位 PPSSPP 在 core:run 空指针
    // sig=11 addr=0x8 且画面黑。这里只记录「本帧有硬件帧」与输出尺寸，真正的 blit/swap
    // 推迟到 psp_run_frame() 中 C.run() 返回后的帧边界执行（栈外、核心已让出 GL）。
    if (data == RETRO_HW_FRAME_BUFFER_VALID) {
        if (!H.hwActive || !H.direct) return;
        P.vw = width;
        P.vh = height;
        H.frameReady = true;
        P.vrCalls++;
        P.lastPitch = (unsigned) width * 4;
        snprintf(g_vdiag, sizeof(g_vdiag),
                 "ver=7.39 direct=1 fbo=%dx%d win=%dx%d gles=%d hw=%d egl=%d cpu=%s fm=%s",
                 H.fboW, H.fboH, H.winW, H.winH, H.glesMajor,
                 H.hwActive ? 1 : 0, H.eglReady ? 1 : 0, PSP_CPU_CORE, PSP_FAST_MEMORY);
        // 稳定输出若干帧后确认硬件渲染可用，清除崩溃探针与崩溃现场
        if (P.vrCalls >= 20) { hw_probe_clear(); crash_clear(); fix_retry_clear(); }
        return;
    }
    if (!data) return;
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
    if (!P.video) return;
    if (bpp == 2) {
        // melonDS RGB565：直接保留原始 565 帧（按行拷成紧密排列 vw*2 字节），
        // 交给 gba_gles 用 GL_UNSIGNED_SHORT_5_6_5 纹理上传上屏（GPU 解包色彩）；
        // XRGB8888(P.video) 仅在软件回退 / 手机预览时按需转换，直出热路径零转换。
        if (P.frame565Cap < need) {
            uint16_t* nb = (uint16_t*) realloc(P.frame565, need * sizeof(uint16_t));
            if (nb) { P.frame565 = nb; P.frame565Cap = need; }
        }
        if (P.frame565 && P.frame565Cap >= need) {
            for (unsigned y = 0; y < height; y++) {
                memcpy(P.frame565 + (size_t) y * width, src + (size_t) y * pitch,
                       (size_t) width * 2);
            }
            P.f565W = width;
            P.f565H = height;
            P.f565Fresh = true;
            uint16_t px = P.frame565[0];
            uint32_t r = (px >> 11) & 0x1Fu, g2 = (px >> 5) & 0x3Fu, b = px & 0x1Fu;
            r = (r << 3) | (r >> 2);
            g2 = (g2 << 2) | (g2 >> 4);
            b = (b << 3) | (b >> 2);
            P.diagPixel = (r << 16) | (g2 << 8) | b;
            return;
        }
        // 兜底：565 缓冲分配失败时退回 CPU 转换
        for (unsigned y = 0; y < height; y++) {
            const uint16_t* row = (const uint16_t*)(src + (size_t) y * pitch);
            uint32_t* dst = P.video + (size_t) y * width;
            for (unsigned x = 0; x < width; x++) {
                uint16_t px = row[x];
                uint32_t r = (px >> 11) & 0x1Fu;
                uint32_t g = (px >> 5) & 0x3Fu;
                uint32_t b = px & 0x1Fu;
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
    if (P.platform == LR_N64) {
        // N64（核心 alt-map=True）按键翻译：
        //  A=JOYPAD_B  B=JOYPAD_Y  C↑=JOYPAD_X  C↓=JOYPAD_A  C←=JOYPAD_L  C→=JOYPAD_R
        //  L=JOYPAD_SELECT  Z=JOYPAD_L2  R=JOYPAD_R2  START=JOYPAD_START  方向键=JOYPAD 方向键
        if (device == RETRO_DEVICE_JOYPAD && index == 0) {
            uint32_t m = 0;
            if (k & (1u << GB_KEY_A))        m |= 1u << RETRO_DEVICE_ID_JOYPAD_B;
            if (k & (1u << GB_KEY_B))        m |= 1u << RETRO_DEVICE_ID_JOYPAD_Y;
            if (k & (1u << GB_KEY_TRIANGLE)) m |= 1u << RETRO_DEVICE_ID_JOYPAD_X;
            if (k & (1u << GB_KEY_SQUARE))   m |= 1u << RETRO_DEVICE_ID_JOYPAD_A;
            if (k & (1u << GB_KEY_L))        m |= 1u << RETRO_DEVICE_ID_JOYPAD_SELECT;
            if (k & (1u << GB_KEY_R))        m |= 1u << RETRO_DEVICE_ID_JOYPAD_R;
            if (k & (1u << GB_KEY_SELECT))   m |= 1u << RETRO_DEVICE_ID_JOYPAD_L;
            if (k & (1u << GB_KEY_L2))       m |= 1u << RETRO_DEVICE_ID_JOYPAD_L2;
            if (k & (1u << GB_KEY_R2))       m |= 1u << RETRO_DEVICE_ID_JOYPAD_R2;
            if (k & (1u << GB_KEY_START))    m |= 1u << RETRO_DEVICE_ID_JOYPAD_START;
            if (k & (1u << GB_KEY_UP))       m |= 1u << RETRO_DEVICE_ID_JOYPAD_UP;
            if (k & (1u << GB_KEY_DOWN))     m |= 1u << RETRO_DEVICE_ID_JOYPAD_DOWN;
            if (k & (1u << GB_KEY_LEFT))     m |= 1u << RETRO_DEVICE_ID_JOYPAD_LEFT;
            if (k & (1u << GB_KEY_RIGHT))    m |= 1u << RETRO_DEVICE_ID_JOYPAD_RIGHT;
            if (id == RETRO_DEVICE_ID_JOYPAD_MASK) return (int16_t) m;
            return (int16_t) ((id < 32u) ? ((m >> id) & 1u) : 0u);
        }
        if (device == RETRO_DEVICE_ANALOG && index == RETRO_DEVICE_INDEX_ANALOG_LEFT) {
            // 左摇杆（N64 Control Stick）：由方向键推导（满幅数字量），核心侧再按 deadzone 归一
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
        return 0;
    }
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
            // RGB565（软件回退路径）accept and convert in video_refresh.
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
                if (!strcmp(key, "ppsspp_backend"))                 v->value = H.eglReady ? "opengl" : "none";
                else if (!strcmp(key, "ppsspp_software_rendering"))  v->value = H.eglReady ? "disabled" : "enabled";
                // 32 位 armeabi-v7a 上 ARMv7 Dynarec JIT 与 FastMemory 在电视盒 SoC
                // (Mali-G51 等) 极易产生固定 addr=0x8 的空指针崩溃：FastMemory 需要
                // 4GB 对齐的 auto-mirror 虚拟地址窗口，32 位进程地址空间不足时 base=NULL，
                // guest 内存访问即 NULL+offset；Dynarec JIT 生成代码也会解引用非法指针。
                // 32 位改用 IR JIT + 关闭 FastMemory（走带 NULL 检查的安全内存路径），
                // 图形仍由 GLES 硬件渲染承担，流畅度不受软件光栅拖累。
                else if (!strcmp(key, "ppsspp_cpu_core"))            v->value = PSP_CPU_CORE;
                else if (!strcmp(key, "ppsspp_internal_resolution")) v->value = "480x272";
                else if (!strcmp(key, "ppsspp_frameskip"))           v->value = (sPerfMode == 0) ? "3" : (sPerfMode == 1) ? "2" : "0";
                else if (!strcmp(key, "ppsspp_auto_frameskip"))      v->value = (sPerfMode == 2) ? "disabled" : "enabled";
                else if (!strcmp(key, "ppsspp_fast_memory"))         v->value = PSP_FAST_MEMORY;
                else if (!strcmp(key, "ppsspp_ignore_bad_memory_access")) v->value = "enabled";
                else if (!strcmp(key, "ppsspp_lower_resolution_for_effects")) v->value = (sPerfMode == 0) ? "enabled" : "disabled";
                // 不得设为 enabled：PPSSPP libretro + GL 在 skip buffer effects 下，呈现走
                // DrawFramebufferToOutput→CopyToOutput，早于 EmuFrame 的 BackBuffer 绑定，
                // curRenderStep_ 为空时 SetScissorRect 空指针崩溃（v7.10 addr=0x8 真根因）。
                else if (!strcmp(key, "ppsspp_skip_buffer_effects"))          v->value = "disabled";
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
            } else if (P.platform == LR_N64) {
                // mupen64plus-next：GLideN64 GLES 渲染 + HLE RSP；性能相关选项由桥接层按设置覆盖。
                // alt-map=True：独立 C 键映射（A/B/C←→↑↓/Z/L/R/START 各占一个 libretro 键，
                // 与 Android 实体手柄/手机虚拟键一一对应，见 lr_input_state 的 N64 分支）。
                if (!strcmp(key, "mupen64plus-rdp-plugin"))            v->value = "gliden64";
                else if (!strcmp(key, "mupen64plus-rsp-plugin"))       v->value = "hle";
                else if (!strcmp(key, "mupen64plus-cpucore")) {
                    // 32 位 ARMv7 动态重编译（new dynarec）默认开启；若花屏/崩溃可切缓存解释器
                    v->value = sN64Dynarec ? "dynamic_recompiler" : "cached_interpreter";
                }
                else if (!strcmp(key, "mupen64plus-ThreadedRenderer")) v->value = sN64Threaded ? "True" : "False";
                // 4:3 渲染分辨率：默认 640x480（Mali-G51 适中）；320x240 把 GPU 填充压力降到 1/4
                else if (!strcmp(key, "mupen64plus-43screensize"))     v->value = sN64LowRes ? "320x240" : "640x480";
                else if (!strcmp(key, "mupen64plus-aspect"))           v->value = "4:3";
                else if (!strcmp(key, "mupen64plus-EnableNativeResFactor")) v->value = "0";
                else if (!strcmp(key, "mupen64plus-EnableFBEmulation")) v->value = "True";
                else if (!strcmp(key, "mupen64plus-MultiSampling"))    v->value = "0";
                else if (!strcmp(key, "mupen64plus-FXAA"))             v->value = "0";
                else if (!strcmp(key, "mupen64plus-Framerate"))        v->value = "Original";
                else if (!strcmp(key, "mupen64plus-FrameDuping"))      v->value = "False";
                else if (!strcmp(key, "mupen64plus-EnableShadersStorage")) v->value = "True";
                else if (!strcmp(key, "mupen64plus-EnableTextureCache")) v->value = "True";
                else if (!strcmp(key, "mupen64plus-EnableLegacyBlending")) v->value = "False";
                else if (!strcmp(key, "mupen64plus-EnableHWLighting")) v->value = "False";
                else if (!strcmp(key, "mupen64plus-alt-map"))          v->value = "True";
                else if (!strcmp(key, "mupen64plus-pak1"))             v->value = "memory";
                else if (!strcmp(key, "mupen64plus-astick-deadzone"))  v->value = "15";
                else if (!strcmp(key, "mupen64plus-astick-sensitivity")) v->value = "100";
                // 部分游戏（如某些 ROM hack）需要可写 TLB 异常处理；保持核心默认（False）
                else if (!strcmp(key, "mupen64plus-IgnoreTLBExceptions")) v->value = "False";
                else {
                    // 核心选项默认值兜底（与 libretro_core_options.h 一致，GLES2 变体）。
                    // 关键：GET_VARIABLE 返回 false 时核心全局变量保持 0，而 MaxTxCacheSize 初始值就是 0，
                    // 导致 TextureCache::_checkCacheSize() 里 `size() >= 0` 恒真、对（可能为空的）链表
                    // pop_back/m_lru erase 非法节点 → free(野指针) SIGABRT（v7.38 实测 sig=6
                    // "Invalid address ... passed to free"，所有 N64 游戏 50~70 帧必崩）。
                    static const char* const n64Defaults[][2] = {
                        { "mupen64plus-MaxTxCacheSize",            "8000" },
                        { "mupen64plus-MaxHiResTxVramLimit",       "0" },
                        { "mupen64plus-txFilterMode",              "None" },
                        { "mupen64plus-txEnhancementMode",         "None" },
                        { "mupen64plus-txFilterIgnoreBG",          "True" },
                        { "mupen64plus-txHiresEnable",             "False" },
                        { "mupen64plus-txCacheCompression",        "True" },
                        { "mupen64plus-txHiresFullAlphaChannel",   "False" },
                        { "mupen64plus-BilinearMode",              "standard" },
                        { "mupen64plus-HybridFilter",              "False" },
                        { "mupen64plus-DitheringPattern",          "False" },
                        { "mupen64plus-DitheringQuantization",     "False" },
                        { "mupen64plus-RDRAMImageDitheringMode",   "False" },
                        { "mupen64plus-EnableLODEmulation",        "True" },
                        { "mupen64plus-EnableCopyAuxToRDRAM",      "False" },
                        { "mupen64plus-EnableCopyColorToRDRAM",    "Sync" },
                        { "mupen64plus-EnableCopyColorFromRDRAM",  "False" },
                        { "mupen64plus-EnableCopyDepthToRDRAM",    "Software" },
                        { "mupen64plus-BackgroundMode",            "OnePiece" },
                        { "mupen64plus-CorrectTexrectCoords",      "Off" },
                        { "mupen64plus-EnableInaccurateTextureCoordinates", "False" },
                        { "mupen64plus-EnableTexCoordBounds",      "False" },
                        { "mupen64plus-EnableNativeResTexrects",   "Disabled" },
                        { "mupen64plus-EnableFragmentDepthWrite",  "False" },
                        { "mupen64plus-EnableN64DepthCompare",     "False" },
                        { "mupen64plus-EnableOverscan",            "Enabled" },
                        { "mupen64plus-OverscanTop",               "0" },
                        { "mupen64plus-OverscanLeft",              "0" },
                        { "mupen64plus-OverscanRight",             "0" },
                        { "mupen64plus-OverscanBottom",            "0" },
                        { "mupen64plus-EnableEnhancedTextureStorage", "False" },
                        { "mupen64plus-EnableHiResAltCRC",         "False" },
                        { "mupen64plus-EnableEnhancedHighResStorage", "False" },
                        { "mupen64plus-GLideN64IniBehaviour",      "late" },
                        { "mupen64plus-virefresh",                 "Auto" },
                        { "mupen64plus-ForceDisableExtraMem",      "False" },
                        { "mupen64plus-CountPerOp",                "0" },
                        { "mupen64plus-CountPerOpDenomPot",        "0" },
                        { "mupen64plus-r-cbutton",                 "C1" },
                        { "mupen64plus-l-cbutton",                 "C2" },
                        { "mupen64plus-d-cbutton",                 "C3" },
                        { "mupen64plus-u-cbutton",                 "C4" },
                        { "mupen64plus-pak2",                      "none" },
                        { "mupen64plus-pak3",                      "none" },
                        { "mupen64plus-pak4",                      "none" },
                    };
                    size_t di;
                    for (di = 0; di < sizeof(n64Defaults) / sizeof(n64Defaults[0]); di++) {
                        if (!strcmp(key, n64Defaults[di][0])) { v->value = n64Defaults[di][1]; break; }
                    }
                }
            }
            return v->value != NULL;
        }
        case RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER: {
            if (!H.eglReady) return false;
            enum retro_hw_context_type* t = (enum retro_hw_context_type*) data;
            *t = RETRO_HW_CONTEXT_OPENGLES3;
            return true;
        }
        case RETRO_ENVIRONMENT_SET_HW_RENDER: {
            if (!H.eglReady || !data) return false;
            struct retro_hw_render_callback* cb = (struct retro_hw_render_callback*) data;
            if (cb->context_type != RETRO_HW_CONTEXT_OPENGLES2 &&
                cb->context_type != RETRO_HW_CONTEXT_OPENGLES3 &&
                cb->context_type != RETRO_HW_CONTEXT_OPENGL) {
                LOGE("core requested unsupported hw context %d", (int) cb->context_type);
                return false;
            }
            H.cb = *cb;
            H.cb.get_current_framebuffer = lr_get_current_framebuffer;
            H.cb.get_proc_address = lr_get_proc_address;
            *cb = H.cb;
            H.hasCb = true;
            LOGI("HW_RENDER accepted: type=%d bottom_left=%d", (int) cb->context_type, cb->bottom_left_origin);
            return true;
        }
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE: {
            struct retro_log_callback* cb = (struct retro_log_callback*) data;
            if (cb) { cb->log = core_log_printf; return true; }
            return false;
        }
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
    L(get_memory_data); L(get_memory_size);
#undef L
}

// ---------- N64 存档介质持久化（SRAM / EEPROM / FlashRAM / Controller Pak） ----------
// mupen64plus-next 把全部存档介质打包在 retro_get_memory_data(RETRO_MEMORY_SAVE_RAM)
// 返回的单块内存里，但核心自身不落盘；由前端负责读写 <saveDir>/<rom 同名>.srm
// （与桌面 mupen64plus 约定一致）。每 5 秒比对一次，有变化才写文件。
static void n64_sram_path(char* out, size_t cap) {
    if (!out || cap < 8) return;
    out[0] = 0;
    const char* slash = strrchr(P.romPath, '/');
    const char* base = slash ? slash + 1 : P.romPath;
    char name[256];
    snprintf(name, sizeof(name), "%s", base);
    char* dot = strrchr(name, '.');
    if (dot && dot != name) *dot = 0;
    const char* dir = P.saveDir[0] ? P.saveDir : NULL;
    char rdir[512] = {0};
    if (!dir && slash) {
        size_t n = (size_t) (slash - P.romPath);
        if (n < sizeof(rdir)) { memcpy(rdir, P.romPath, n); rdir[n] = 0; dir = rdir; }
    }
    if (!dir) dir = "/sdcard";
    snprintf(out, cap, "%s/%s.srm", dir, name);
}
static void n64_sram_load(void) {
    if (P.platform != LR_N64 || !C.get_memory_data || !C.get_memory_size) return;
    sSramPtr = C.get_memory_data(RETRO_MEMORY_SAVE_RAM);
    sSramLen = C.get_memory_size(RETRO_MEMORY_SAVE_RAM);
    free(sSramSnap); sSramSnap = NULL;
    if (!sSramPtr || sSramLen == 0) { sSramPtr = NULL; sSramLen = 0; return; }
    sSramSnap = (uint8_t*) malloc(sSramLen);
    if (sSramSnap) memcpy(sSramSnap, sSramPtr, sSramLen);
    char p[1100]; n64_sram_path(p, sizeof(p));
    if (!p[0]) return;
    FILE* f = fopen(p, "rb");
    if (!f) { LOGI("n64 sram: no existing %s", p); return; }
    fseek(f, 0, SEEK_END); long fsz = ftell(f); fseek(f, 0, SEEK_SET);
    if (fsz > 0 && (size_t) fsz <= sSramLen) {
        size_t r = fread(sSramPtr, 1, (size_t) fsz, f);
        LOGI("n64 sram: loaded %u/%u bytes from %s (file=%ld)", (unsigned) r, (unsigned) sSramLen, p, fsz);
        if (sSramSnap) memcpy(sSramSnap, sSramPtr, sSramLen);
    } else {
        LOGI("n64 sram: file size %ld vs mem %u mismatch, ignored", fsz, (unsigned) sSramLen);
    }
    fclose(f);
}
static void n64_sram_save(int force) {
    if (P.platform != LR_N64 || !sSramPtr || !sSramLen || !sSramSnap) return;
    if (!force) {
        int64_t now = psp_now_ms();
        if (now < sSramNextMs) return;
        sSramNextMs = now + 5000;
        if (memcmp(sSramPtr, sSramSnap, sSramLen) == 0) return;
    }
    char p[1100]; n64_sram_path(p, sizeof(p));
    if (!p[0]) return;
    FILE* f = fopen(p, "wb");
    if (!f) { LOGE("n64 sram: open %s failed", p); return; }
    size_t w = fwrite(sSramPtr, 1, sSramLen, f);
    fclose(f);
    if (w == sSramLen) {
        memcpy(sSramSnap, sSramPtr, sSramLen);
        LOGI("n64 sram: saved %u bytes -> %s", (unsigned) w, p);
    }
}

static void psp_teardown(void) {
    if (C.h) {
        if (P.inited && P.platform == LR_N64) {
            // mupen64plus 的 ROM_CLOSE 会销毁 GLideN64 的 GL 资源，需要当前线程持有 EGL 上下文；
            // 同时把尚未落盘的 SRAM/EEPROM/Controller Pak 存档刷到 .srm。
            // 退出时窗口 surface 可能已被 surfaceDestroyed 释放，绑定失败则临时建 pbuffer 顶上。
            if (H.eglReady && H.ctx != EGL_NO_CONTEXT) {
                bool cur = false;
                if (H.surf != EGL_NO_SURFACE)
                    cur = eglMakeCurrent(H.dpy, H.surf, H.surf, H.ctx);
                if (!cur) {
                    const EGLint pa[] = { EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE };
                    EGLSurface tmp = eglCreatePbufferSurface(H.dpy, H.cfg, pa);
                    if (tmp != EGL_NO_SURFACE) {
                        if (eglMakeCurrent(H.dpy, tmp, tmp, H.ctx)) H.surf = tmp;
                        else eglDestroySurface(H.dpy, tmp);
                    }
                }
            }
            n64_sram_save(1);
        }
        if (P.inited && C.unload_game) C.unload_game();
        if (P.inited && C.deinit) C.deinit();
        dlclose(C.h);
    }
    memset(&C, 0, sizeof(C));
    sSramPtr = NULL; sSramLen = 0;
    free(sSramSnap); sSramSnap = NULL;
    sSramPath[0] = 0; sSramNextMs = 0;
    // 注意：此处绝不能清 .hw_probe 崩溃探针！psp_init() 每次都会先调用
    // psp_teardown()，若在这里清探针，则「崩溃→探针写入→重进清探针→再次崩溃」
    // 会无限循环。探针只在硬件稳定渲染 20 帧或用户主动重试时才清除。
    hw_egl_destroy();
    free(P.video);
    P.video = NULL;
    free(P.frame565);
    P.frame565 = NULL;
    memset(&P, 0, sizeof(P));
}

bool psp_init(const char* romPath, const char* saveDir, const char* systemDir) {
    psp_teardown();
    crash_install(systemDir);
    P.lastError[0] = 0;
    snprintf(P.romPath, sizeof(P.romPath), "%s", romPath);
    if (saveDir) snprintf(P.saveDir, sizeof(P.saveDir), "%s", saveDir);
    if (systemDir) snprintf(P.systemDir, sizeof(P.systemDir), "%s", systemDir);
    P.platform = detect_platform(romPath);
    // PSP(PPSSPP) 与 N64(mupen64plus-next/GLideN64) 启用 GLES 硬件渲染；PS1(PCSX) 保持软件渲染。
    // 崩溃自愈：读取 .hw_probe 连续崩溃次数，达到 2 次则自动锁定不启用硬件避免反复闪退；
    // 否则再给一次硬件机会并递增计数，硬件稳定后清零。
    if ((P.platform == LR_PSP || P.platform == LR_N64) && sWantHw) {
        int probeFails = hw_probe_read(P.systemDir);
        // 上次若崩在已修复的 bug（读档裸跑 / 回读未绑上下文），与硬件渲染本身无关，
        // 不该被遗留探针锁死。只给一次干净机会（哨兵防无限闪退）：
        // 若新版仍崩在同一处，则不再清零，正常计数锁软件。
        if (probeFails >= 2 && crash_is_fixed_bug() && !fix_retry_used()) {
            LOGI("last crash was a fixed bug, grant one clean HW retry");
            hw_probe_clear();
            crash_clear();
            fix_retry_mark();
            probeFails = 0;
        }
        if (probeFails >= 2) {
            LOGE("HW crashed %d times, lock HW off; pick GPU 直出 in settings to retry", probeFails);
        } else if (!hw_egl_create()) {
            LOGE("GLES unavailable for platform %d", (int) P.platform);
        } else {
            hw_probe_write(P.systemDir, probeFails + 1);
        }
    }
    if (P.platform == LR_N64 && (!H.eglReady || !sWantHw)) {
        snprintf(P.lastError, sizeof(P.lastError),
                 "N64 核心需要 GPU(GLideN64) 渲染，但 EGL/GLES 初始化失败或被禁用；请在「画面」设置里点「GPU 直出」重试");
        hw_egl_destroy();
        return false;
    }
    // N64：mupen64plus 的 retro_load_game 会拷贝 game->data（ROM 全文件）并校验 payload，
    // 必须由前端把 ROM 读入内存传进去（PSP/PS1 走光盘/文件路径，data 保持 NULL）。
    void* romData = NULL;
    size_t romSize = 0;
    if (P.platform == LR_N64) {
        FILE* rf = fopen(P.romPath, "rb");
        if (!rf) {
            snprintf(P.lastError, sizeof(P.lastError), "无法打开 N64 ROM 文件");
            hw_egl_destroy();
            return false;
        }
        fseek(rf, 0, SEEK_END);
        long rsz = ftell(rf);
        fseek(rf, 0, SEEK_SET);
        if (rsz < 1024 || rsz > (96L << 20)) {
            fclose(rf);
            snprintf(P.lastError, sizeof(P.lastError),
                     "N64 ROM 大小异常（%ld 字节），可能不是有效的 .n64/.z64/.v64 文件", rsz);
            hw_egl_destroy();
            return false;
        }
        romData = malloc((size_t) rsz);
        if (!romData) {
            fclose(rf);
            snprintf(P.lastError, sizeof(P.lastError), "内存不足，无法载入 N64 ROM（%ld 字节）", rsz);
            hw_egl_destroy();
            return false;
        }
        size_t rd = fread(romData, 1, (size_t) rsz, rf);
        fclose(rf);
        if (rd != (size_t) rsz) {
            free(romData);
            snprintf(P.lastError, sizeof(P.lastError), "读取 N64 ROM 失败（不完整）");
            hw_egl_destroy();
            return false;
        }
        romSize = (size_t) rsz;
        LOGI("n64 rom loaded to memory: %u bytes", (unsigned) romSize);
    }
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
    if (!h) {
        LOGE("cannot dlopen %s: %s", soName, dlerror());
        free(romData);
        snprintf(P.lastError, sizeof(P.lastError),
                 "核心库 %s 加载失败（设备架构不匹配或缺少系统库）", soName);
        return false;
    }
    C.h = h;
    load_sym(h);

    if (!C.init || !C.run || !C.load_game || !C.set_environment) {
        LOGE("missing core functions");
        free(romData);
        psp_teardown();
        snprintf(P.lastError, sizeof(P.lastError), "核心库 %s 缺少必要接口", soName);
        return false;
    }

    C.set_environment(lr_environment);
    C.set_video_refresh(lr_video_refresh);
    C.set_audio_sample(lr_audio_sample);
    C.set_audio_sample_batch(lr_audio_batch);
    C.set_input_poll(lr_input_poll);
    C.set_input_state(lr_input_state);

    // 默认像素格式：XRGB8888（软件回退路径）；core 若调用 SET_PIXEL_FORMAT 会覆盖此值。
    P.pixelFormat = 1;

    STAGE("core:init");
    C.init();
    P.inited = true;

    if (C.set_controller_port_device) {
        C.set_controller_port_device(0, RETRO_DEVICE_JOYPAD);
        C.set_controller_port_device(1, RETRO_DEVICE_JOYPAD);
    }

    struct retro_game_info gi;
    memset(&gi, 0, sizeof(gi));
    gi.path = P.romPath;
    gi.data = romData;
    gi.size = romSize;
    gi.meta = NULL;
    STAGE("core:load_game");
    if (!C.load_game(&gi)) {
        LOGI("retro_load_game failed for %s (platform=%d)", P.romPath, (int) P.platform);
        free(romData);
        C.deinit(); P.inited = false;
        dlclose(C.h); C.h = NULL;
        snprintf(P.lastError, sizeof(P.lastError),
                 P.platform == LR_N64
                 ? "N64 核心无法加载该 ROM（文件损坏/非 N64 ROM，或 GPU 渲染上下文创建失败）"
                 : "核心无法识别该游戏文件（格式不支持或文件不完整/损坏）");
        return false;
    }
    free(romData);
    romData = NULL;

    struct retro_system_av_info av;
    memset(&av, 0, sizeof(av));
    if (C.get_system_av_info) C.get_system_av_info(&av);
    unsigned w = av.geometry.base_width ? av.geometry.base_width : (P.platform == LR_N64 ? 640 : 320);
    unsigned h2 = av.geometry.base_height ? av.geometry.base_height : (P.platform == LR_N64 ? 480 : 240);
    P.video = (uint32_t*) calloc((size_t) w * h2, sizeof(uint32_t));
    P.vw = w; P.vh = h2;
    P.sampleRate = av.timing.sample_rate > 0 ? (int) av.timing.sample_rate : 44100;
    if (P.platform == LR_N64) n64_sram_load();
    STAGE("core:up");
    LOGI("core up: platform=%d %ux%u rate=%d", (int) P.platform, w, h2, P.sampleRate);
    return true;
}

void psp_deinit(void) { psp_teardown(); }

void psp_run_frame(void) {
    if (!P.inited || !C.run) return;
    if (g_framesAfterLoad < 100000) g_framesAfterLoad++;
    // 硬件上下文不可用（eglMakeCurrent / context_reset 失败）时绝不裸跑 C.run()，
    // 否则 PPSSPP 会在无 GL 上下文下调用 NULL 函数指针导致 sig=11 addr=0x0。
    if (H.eglReady && H.hasCb && !hw_ensure()) return;
    // v7.9 根因修复：libretro 规范要求前端在 retro_load_game 内（收到 SET_HW_RENDER 后）
    // 同步调用 hw_render.context_reset()，使 Draw::OpenGLContext 先于 GPU_Init 建立。
    // 本项目 nativeInit 在 UI 线程、EGL 上下文在渲染线程，导致首次 context_reset 晚于
    // PSP_InitUpdate/InitGPU，GPUCommonHW::draw_ 长期为 NULL，第 13~42 帧
    // CopyToOutput 解引用 draw_->SetScissorRect 崩 sig=11 addr=0x8（faultPC +0x927e1a）。
    // 首次 hw_ensure 完成后 draw_ 已就绪，立即 C.reset() 让核心销毁旧 GPU 并以有效
    // draw_ 重新执行 InitGPU，补齐 g_draw。仅对 PPSSPP 硬件直出执行一次。
    if (P.platform == LR_PSP && H.direct && H.hwActive && !H.hwBootRebuilt && C.reset) {
        H.hwBootRebuilt = true;
        STAGE("hw:reset_after_context");
        LOGI("PSP HW: context_reset done, rebuilding GPU with valid draw_ via C.reset()");
        C.reset();
    }
    if (P.phoneKeys != 0 && (psp_now_ms() - P.phoneKeysAt) > 1200) P.phoneKeys = 0;
    STAGE("core:run");
    snprintf(g_vdiag, sizeof(g_vdiag),
             "ver=7.39 direct=%d vr=%lu hw=%d egl=%d cpu=%s fm=%s gles=%d",
             H.direct ? 1 : 0, P.vrCalls, H.hwActive ? 1 : 0, H.eglReady ? 1 : 0,
             PSP_CPU_CORE, PSP_FAST_MEMORY, H.glesMajor);
    C.run();
    // 帧边界：核心已返回、GL 状态完全由我们掌控，此时才做离屏 FBO -> 窗口的 blit 与 eglSwapBuffers。
    // 绝不在 video_refresh 回调栈内删除核心正在绑定的 FBO / 重入 context_reset。
    if (H.direct && H.frameReady) {
        H.frameReady = false;
        hw_direct_present(P.vw, P.vh);
    }
    if (P.platform == LR_N64) n64_sram_save(0);
}

// 直出模式下手机预览拉流用的是窗口尺寸（N64 为 16:9 窗口含 4:3 黑边，PSP 与游戏同尺寸），
// 所以直出激活时宽高返回预览缓冲尺寸，与 nativeReadPreviewArgb 输出保持一致；
// 非直出（软件回退）时仍返回核心画面尺寸，与 nativeReadFrameArgb 一致。
int psp_video_width(void) {
    return (H.direct && H.hwActive && H.prevBuf && H.prevW > 0) ? H.prevW : (int) P.vw;
}
int psp_video_height(void) {
    return (H.direct && H.hwActive && H.prevBuf && H.prevH > 0) ? H.prevH : (int) P.vh;
}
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

// v7.13：直出模式手机预览接口。把最近一次回读的 RGBA 窗口后缓冲转成 Android ARGB int[]，
// 行序上下翻转（GL 原点在左下）。返回像素数；无新帧或缓冲不足返回 0。
void psp_set_preview_want(int on) {
    H.previewWant = on ? true : false;
    if (!on) H.prevFresh = false;
}
int psp_read_preview_argb(jint* dst, jsize cap) {
    if (!H.prevBuf || !H.prevFresh || !dst) return 0;
    int w = H.prevW, h = H.prevH;
    if (w <= 0 || h <= 0) return 0;
    jsize n = (jsize) w * (jsize) h;
    if (n > cap) return 0;
    const uint8_t* src = (const uint8_t*) H.prevBuf;
    for (int y = 0; y < h; y++) {
        const uint8_t* row = src + (size_t) (h - 1 - y) * (size_t) w * 4;
        jint* out = dst + (size_t) y * (size_t) w;
        for (int x = 0; x < w; x++) {
            uint8_t r = row[x * 4 + 0], g = row[x * 4 + 1], b = row[x * 4 + 2];
            out[x] = (jint) (0xFF000000u | ((uint32_t) r << 16) | ((uint32_t) g << 8) | (uint32_t) b);
        }
    }
    H.prevFresh = false;
    return (int) n;
}

static int64_t psp_now_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t) ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

void psp_set_keys(uint32_t mask) { P.hwKeys = mask; }
uint32_t psp_get_hw_keys(void) { return P.hwKeys; }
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
    // PSP 硬件直出（fb=0）绕过了 PPSSPP 自身的显示输出后端 DrawContext(draw_)，
    // 而 libretro 的 retro_unserialize 读档路径会强制解引用 draw_->GetDataFormatSupport
    // 导致 sig=11 addr=0x8（反汇编已证实，且崩溃在核心内部同步发生、前端无法插入
    // context_reset 补救）。因此 PSP 禁用 libretro 即时存档，改用游戏原生记忆棒存档
    // （Memory Stick，P.saveDir/PSP/SAVEDATA），既不崩也保留游戏进度。
    // PS1 / N64 核心无此问题，继续走下方 savestate 逻辑。
    if (P.platform == LR_PSP) return false;
    if (!P.inited || !C.serialize || !C.serialize_size) return false;
    if (H.eglReady && H.hasCb) hw_ensure();
    size_t sz = C.serialize_size();
    if (!sz) return false;
    void* buf = malloc(sz);
    if (!buf) return false;
    if (!C.serialize(buf, sz)) { free(buf); return false; }
    FILE* f = fopen(path, "wb");
    if (!f) { free(buf); return false; }
    StateHeader hd;
    memset(&hd, 0, sizeof(hd));
    memcpy(hd.magic, STATE_HDR_MAGIC, 8);
    hd.backend = H.direct ? 1 : 0;
    hd.abi = (uint8_t) (sizeof(void*) * 8);
    hd.payload = (uint32_t) sz;
    size_t w1 = fwrite(&hd, 1, STATE_HDR_SIZE, f);
    size_t w2 = fwrite(buf, 1, sz, f);
    fclose(f);
    free(buf);
    if (P.platform == LR_N64) n64_sram_save(1);
    return w1 == STATE_HDR_SIZE && w2 == sz;
}

bool psp_load_state(const char* path) {
    // 同上：PSP 禁用 libretro 即时读档，避免 retro_unserialize 内部 draw_ 空指针崩溃。
    if (P.platform == LR_PSP) {
        snprintf(P.lastError, sizeof(P.lastError),
                 "PSP 请使用游戏内记忆棒存档（即时存档不可用）");
        return false;
    }
    if (!P.inited || !C.unserialize || !C.serialize_size) return false;
    STAGE("state:load_hw");
    if (H.eglReady && H.hasCb) hw_ensure();
    FILE* f = fopen(path, "rb");
    if (!f) return false;
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    fseek(f, 0, SEEK_SET);
    if (sz <= STATE_HDR_SIZE) { fclose(f); return false; }
    StateHeader hd;
    if (fread(&hd, 1, STATE_HDR_SIZE, f) != STATE_HDR_SIZE
        || memcmp(hd.magic, STATE_HDR_MAGIC, 8) != 0
        || hd.backend != (H.direct ? 1 : 0)
        || hd.abi != (uint8_t) (sizeof(void*) * 8)
        || hd.payload == 0
        || (long) hd.payload > sz - STATE_HDR_SIZE) {
        fclose(f);
        LOGE("PSP load state rejected: legacy/incompatible backend=%d abi=%d",
             (int) hd.backend, (int) hd.abi);
        return false;
    }
    size_t psz = hd.payload;
    void* buf = malloc(psz);
    if (!buf) { fclose(f); return false; }
    size_t r = fread(buf, 1, psz, f);
    fclose(f);
    if (r != psz) { free(buf); return false; }
    snprintf(g_lastStatePath, sizeof(g_lastStatePath), "%s", path);
    g_framesAfterLoad = 0;
    STAGE("state:unserialize");
    bool ok = C.unserialize(buf, psz);
    free(buf);
    if (!ok) { g_lastStatePath[0] = 0; return false; }
    // 关键修复（仅 PPSSPP）：retro_unserialize 会销毁 PPSSPP 的 DrawContext(g_draw) 而硬件
    // 直出上下文下可能未重建，导致下一次 C.run() 的 postshader SetScissorRect 解引用 NULL。
    // 强制让核心重建 GL 资源（重入 context_reset），补回 g_draw。
    // mupen64plus 的 retro_unserialize 自带 GLideN64 状态恢复，不做此重入。
    if (P.platform == LR_PSP && H.direct && H.hwActive) {
        H.hwActive = false;
        hw_ensure();
    }
    if (P.platform == LR_N64) n64_sram_save(1);
    g_framesAfterLoad = 0;
    // 绝不能在此额外同步调用 C.run()：PPSSPP 的 retro_unserialize 已自带
    // EmuThreadPause()/EmuThreadStart() 恢复运行态；强行补跑一帧会在未就绪状态下崩溃。
    STAGE("state:loaded");
    return true;
}

void psp_reset(void) {
    if (!P.inited || !C.reset) return;
    if (H.eglReady && H.hasCb) hw_ensure();
    C.reset();
}

bool psp_is_n64(void) { return P.platform == LR_N64; }

// 最近一次加载失败原因（成功时为 ""）
const char* psp_last_error(void) { return P.lastError; }

// Diagnostic snapshot for /api/emulator/status (helps debug blank frames).
const char* psp_diag(void) {
    static char buf[640];
    int n = snprintf(buf, sizeof(buf),
             "plat=%d inited=%d %ux%u pf=%d vr=%lu pitch=%u px=0x%08X hw=%d egl=%d direct=%d fbo=%dx%d win=%dx%d probe=%d wantHw=%d fixTried=%d gpu=[%s]",
             (int) P.platform, P.inited ? 1 : 0, P.vw, P.vh, P.pixelFormat,
             P.vrCalls, (unsigned) P.lastPitch, (unsigned) P.diagPixel,
             H.hwActive ? 1 : 0, H.eglReady ? 1 : 0,
             H.direct ? 1 : 0, H.fboW, H.fboH, H.winW, H.winH,
             hw_probe_read(P.systemDir), sWantHw, fix_retry_used() ? 1 : 0,
             H.renderer);
    if (n > 0 && n < (int) sizeof(buf)) {
        if (P.platform == LR_N64) {
            // N64：追加 GLideN64 选项状态、CPU 核心、FBO/blit 与 SRAM 状态
            snprintf(buf + n, sizeof(buf) - (size_t) n,
                     " n64 dyna=%d thr=%d lowres=%d rot=%d sharp=%d crt=%d fbo=%dx%d blit=%d sram=%u stage=%s",
                     sN64Dynarec ? 1 : 0, sN64Threaded ? 1 : 0, sN64LowRes ? 1 : 0,
                     sDispRot, sDispSharp, sDispCrt,
                     H.fboW, H.fboH, H.blitProg ? 1 : 0, (unsigned) sSramLen, g_stage);
        } else {
            snprintf(buf + n, sizeof(buf) - (size_t) n, " stage=%s", g_stage);
        }
    }
    return buf;
}
