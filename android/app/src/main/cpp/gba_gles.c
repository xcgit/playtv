// GBA / GB / NDS GPU 直出渲染（GLES2 + EGL 窗口 surface）。
//
// 说明：GBA 没有 3D GPU，mGBA 核心的 2D PPU/合成仍在 CPU 上以软件方式渲染到
// 240x160（GB 为 160x144）帧缓冲；NDS 的 melonDS 0.9.3 核心同样只有软件渲染器，
// CPU 光栅出 RGB565 帧（256x384 上下屏 / 其他布局按核心输出尺寸）。
// 但“出帧之后”的所有事情都可以交给 GPU：
//   1) 帧缓冲直接作为纹理上传（GBA: RGBA8888 零转换；NDS: GL_UNSIGNED_SHORT_5_6_5
//      直接吃 RGB565，免掉逐像素转 XRGB8888 与 int[] 拷贝）；
//   2) 顶点/片元着色器完成整数倍像素完美缩放、双线性铺满、锐化+对比度+饱和度、
//      CRT 扫描线、90/180/270 旋转；
//   3) EGL 窗口 surface 直接 eglSwapBuffers 上屏，取代 lockCanvas + CPU drawBitmap。
// 整体思路与 PSP 直出一致；EGL 初始化失败时返回 false，由 Java 自动回退 Canvas。
#include "gba_gles.h"

#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <EGL/egl.h>
#include <GLES2/gl2.h>
#include <android/log.h>
#include <android/native_window.h>

#define LOG_TAG "gba_gles"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

typedef struct {
    ANativeWindow* win;
    EGLDisplay dpy;
    EGLConfig cfg;
    EGLContext ctx;
    EGLSurface surf;
    bool eglReady;
    bool failed;
    GLuint prog;
    GLuint tex;
    GLint aPos, aTex;
    GLint uTex, uTexel, uSize, uSharp, uCon, uSat, uCrt;
    int texW, texH;
    int texFmt; // -1=未上传 0=RGBA8888 1=RGB565
    int frames;
    char renderer[64];
} GbaGl;

static GbaGl G;

static const char* kVS =
    "attribute vec2 aPos;\n"
    "attribute vec2 aTex;\n"
    "varying vec2 vTex;\n"
    "void main() {\n"
    "    vTex = aTex;\n"
    "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
    "}\n";

// 与 EmuRenderer.applyEnhance / applyCrt 的公式保持一致：
//   gray = (77R + 150G + 29B) / 256
//   v = (v - 128) * con/100 + 128；v = gray + (v - gray) * sat/100
//   v += (4v - 四邻域原始值之和) * amt/400（邻域取原始纹理像素）
//   CRT：游戏像素奇数行（0 基）乘以 dark 系数
static const char* kFS =
    "#ifdef GL_FRAGMENT_PRECISION_HIGH\n"
    "precision highp float;\n"
    "#else\n"
    "precision mediump float;\n"
    "#endif\n"
    "varying vec2 vTex;\n"
    "uniform sampler2D uTex;\n"
    "uniform vec2 uTexel;\n"
    "uniform vec2 uSize;\n"
    "uniform float uSharp;\n"
    "uniform float uCon;\n"
    "uniform float uSat;\n"
    "uniform float uCrt;\n"
    "void main() {\n"
    "    vec3 col = texture2D(uTex, vTex).rgb;\n"
    "    if (uSharp > 0.0) {\n"
    "        float gray = dot(col, vec3(0.30078125, 0.5859375, 0.11328125));\n"
    "        col = (col - 0.5) * uCon + 0.5;\n"
    "        col = vec3(gray) + (col - vec3(gray)) * uSat;\n"
    "        vec3 l = texture2D(uTex, vTex - vec2(uTexel.x, 0.0)).rgb;\n"
    "        vec3 r = texture2D(uTex, vTex + vec2(uTexel.x, 0.0)).rgb;\n"
    "        vec3 u = texture2D(uTex, vTex - vec2(0.0, uTexel.y)).rgb;\n"
    "        vec3 d = texture2D(uTex, vTex + vec2(0.0, uTexel.y)).rgb;\n"
    "        col = col + (4.0 * col - (l + r + u + d)) * uSharp;\n"
    "    }\n"
    "    if (uCrt > 0.0) {\n"
    "        float row = floor(vTex.y * uSize.y);\n"
    "        if (mod(row, 2.0) > 0.5) col *= uCrt;\n"
    "    }\n"
    "    gl_FragColor = vec4(clamp(col, 0.0, 1.0), 1.0);\n"
    "}\n";

static GLuint compile_shader(GLenum type, const char* src) {
    GLuint s = glCreateShader(type);
    if (!s) return 0;
    glShaderSource(s, 1, &src, NULL);
    glCompileShader(s);
    GLint ok = 0;
    glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
    if (!ok) {
        char log[256];
        glGetShaderInfoLog(s, (GLsizei) sizeof(log), NULL, log);
        LOGE("shader compile failed: %s", log);
        glDeleteShader(s);
        return 0;
    }
    return s;
}

static void destroy_egl(void) {
    if (G.dpy != EGL_NO_DISPLAY) {
        // 渲染线程已结束；在调用线程解绑并销毁 surface/context 即可，
        // 上下文销毁时驱动会回收纹理与着色器程序。
        eglMakeCurrent(G.dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (G.surf != EGL_NO_SURFACE) { eglDestroySurface(G.dpy, G.surf); G.surf = EGL_NO_SURFACE; }
        if (G.ctx != EGL_NO_CONTEXT) { eglDestroyContext(G.dpy, G.ctx); G.ctx = EGL_NO_CONTEXT; }
        eglTerminate(G.dpy);
        G.dpy = EGL_NO_DISPLAY;
    }
    G.cfg = NULL;
    G.prog = 0;
    G.tex = 0;
    G.texW = G.texH = 0;
    G.texFmt = -1;
    G.eglReady = false;
}

// 在渲染线程首次 present 时建立 EGL（与 PSP 直出相同的延迟初始化方式）。
static bool init_egl(void) {
    if (G.eglReady) return true;
    if (!G.win || G.failed) return false;
    G.dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (G.dpy == EGL_NO_DISPLAY) { G.failed = true; LOGE("no EGL display"); return false; }
    EGLint major = 0, minor = 0;
    if (!eglInitialize(G.dpy, &major, &minor)) {
        G.dpy = EGL_NO_DISPLAY;
        G.failed = true;
        LOGE("eglInitialize failed");
        return false;
    }
    if (!eglBindAPI(EGL_OPENGL_ES_API)) { goto fail_dpy; }
    {
        const EGLint cfgAttr[] = {
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT,
            EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
            EGL_DEPTH_SIZE, 0, EGL_STENCIL_SIZE, 0,
            EGL_NONE
        };
        EGLint n = 0;
        if (!eglChooseConfig(G.dpy, cfgAttr, &G.cfg, 1, &n) || n < 1) {
            LOGE("eglChooseConfig failed (no ES2 window config)");
            goto fail_dpy;
        }
        const EGLint ctxAttr[] = { EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE };
        G.ctx = eglCreateContext(G.dpy, G.cfg, EGL_NO_CONTEXT, ctxAttr);
        if (G.ctx == EGL_NO_CONTEXT) { LOGE("eglCreateContext failed 0x%x", eglGetError()); goto fail_dpy; }
        G.surf = eglCreateWindowSurface(G.dpy, G.cfg, G.win, NULL);
        if (G.surf == EGL_NO_SURFACE) { LOGE("eglCreateWindowSurface failed 0x%x", eglGetError()); goto fail_dpy; }
        if (!eglMakeCurrent(G.dpy, G.surf, G.surf, G.ctx)) {
            LOGE("eglMakeCurrent failed 0x%x", eglGetError());
            goto fail_dpy;
        }
    }
    // 跟随显示器 vsync 上屏：固定 60fps 的仿真时钟天然与 60Hz 投影同步，避免撕裂
    eglSwapInterval(G.dpy, 1);

    {
        GLuint vs = compile_shader(GL_VERTEX_SHADER, kVS);
        GLuint fs = compile_shader(GL_FRAGMENT_SHADER, kFS);
        if (!vs || !fs) {
            if (vs) glDeleteShader(vs);
            if (fs) glDeleteShader(fs);
            goto fail_gl;
        }
        G.prog = glCreateProgram();
        if (!G.prog) { glDeleteShader(vs); glDeleteShader(fs); goto fail_gl; }
        glAttachShader(G.prog, vs);
        glAttachShader(G.prog, fs);
        glLinkProgram(G.prog);
        GLint ok = 0;
        glGetProgramiv(G.prog, GL_LINK_STATUS, &ok);
        glDeleteShader(vs);
        glDeleteShader(fs);
        if (!ok) {
            char log[256];
            glGetProgramInfoLog(G.prog, (GLsizei) sizeof(log), NULL, log);
            LOGE("program link failed: %s", log);
            goto fail_gl;
        }
        G.aPos = glGetAttribLocation(G.prog, "aPos");
        G.aTex = glGetAttribLocation(G.prog, "aTex");
        G.uTex = glGetUniformLocation(G.prog, "uTex");
        G.uTexel = glGetUniformLocation(G.prog, "uTexel");
        G.uSize = glGetUniformLocation(G.prog, "uSize");
        G.uSharp = glGetUniformLocation(G.prog, "uSharp");
        G.uCon = glGetUniformLocation(G.prog, "uCon");
        G.uSat = glGetUniformLocation(G.prog, "uSat");
        G.uCrt = glGetUniformLocation(G.prog, "uCrt");
        glGenTextures(1, &G.tex);
        if (!G.tex) goto fail_gl;
        glBindTexture(GL_TEXTURE_2D, G.tex);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        G.texW = G.texH = 0;
        G.texFmt = -1;
    }

    {
        const char* ren = (const char*) glGetString(GL_RENDERER);
        snprintf(G.renderer, sizeof(G.renderer), "%s", ren ? ren : "GLES2");
    }
    G.eglReady = true;
    G.failed = false;
    LOGI("gba gles ready: renderer=%s es2", G.renderer);
    return true;

fail_gl:
    destroy_egl();
fail_dpy:
    G.failed = true;
    destroy_egl();
    return false;
}

void gba_gles_attach(void* nativeWindow) {
    ANativeWindow* win = (ANativeWindow*) nativeWindow;
    if (G.win == win) return;
    if (G.eglReady || G.dpy != EGL_NO_DISPLAY) destroy_egl();
    if (G.win) { ANativeWindow_release(G.win); G.win = NULL; }
    G.failed = false;
    G.frames = 0;
    G.renderer[0] = 0;
    G.win = win;
    LOGI("gba_gles_attach: win=%p", (void*) win);
}

void gba_gles_detach(void) {
    destroy_egl();
    if (G.win) { ANativeWindow_release(G.win); G.win = NULL; }
    G.failed = false;
    G.frames = 0;
    G.renderer[0] = 0;
}

bool gba_gles_active(void) {
    return G.eglReady && G.win != NULL;
}

bool gba_gles_present(const void* pixels, int vw, int vh,
                      int filter, int sharp, int crt, int rot) {
    return gba_gles_present_fmt(pixels, vw, vh, 0, filter, sharp, crt, rot);
}

bool gba_gles_present_fmt(const void* pixels, int vw, int vh, int fmt,
                          int filter, int sharp, int crt, int rot) {
    if (!G.win || !pixels || vw <= 0 || vh <= 0) return false;
    if (!G.eglReady && !init_egl()) return false;

    if (eglGetCurrentContext() != G.ctx || eglGetCurrentSurface(EGL_DRAW) != G.surf) {
        if (!eglMakeCurrent(G.dpy, G.surf, G.surf, G.ctx)) {
            LOGE("eglMakeCurrent lost: 0x%x", eglGetError());
            return false;
        }
    }

    EGLint ww = 0, wh = 0;
    eglQuerySurface(G.dpy, G.surf, EGL_WIDTH, &ww);
    eglQuerySurface(G.dpy, G.surf, EGL_HEIGHT, &wh);
    if (ww <= 0 || wh <= 0) return false;

    glViewport(0, 0, ww, wh);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glDisable(GL_BLEND);
    glDisable(GL_SCISSOR_TEST);
    glDisable(GL_CULL_FACE);
    glClearColor(0.f, 0.f, 0.f, 1.f);
    glClear(GL_COLOR_BUFFER_BIT);

    glUseProgram(G.prog);
    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, G.tex);
    if (fmt == 1) {
        // melonDS RGB565：GLES2 原生支持 GL_UNSIGNED_SHORT_5_6_5，GPU 直接解包色彩，
        // 无需 CPU 逐像素转 XRGB8888；紧密排列行宽 vw*2 字节，按 2 对齐即可。
        glPixelStorei(GL_UNPACK_ALIGNMENT, 2);
        if (G.texW != vw || G.texH != vh || G.texFmt != 1) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB, vw, vh, 0,
                         GL_RGB, GL_UNSIGNED_SHORT_5_6_5, pixels);
            G.texW = vw;
            G.texH = vh;
            G.texFmt = 1;
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, vw, vh,
                            GL_RGB, GL_UNSIGNED_SHORT_5_6_5, pixels);
        }
    } else {
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        // mGBA 的 color_t 为 32 位，内存字节序 R,G,B,A（低字节 R），与 GL_RGBA 直接对应
        if (G.texW != vw || G.texH != vh || G.texFmt != 0) {
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, vw, vh, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
            G.texW = vw;
            G.texH = vh;
            G.texFmt = 0;
        } else {
            glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, vw, vh, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
        }
    }
    // 清晰像素 = 最近邻；怀旧/平滑 = 线性插值（NPOT 纹理在 ES2 下仅允许 CLAMP_TO_EDGE + 非 mip 过滤）
    GLint tf = (filter == 0) ? GL_NEAREST : GL_LINEAR;
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, tf);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, tf);

    if (sharp < 0) sharp = 0;
    if (sharp > 3) sharp = 3;
    if (crt < 0) crt = 0;
    if (crt > 3) crt = 3;
    static const float kAmt[4] = { 0.0f, 0.225f, 0.40f, 0.625f };   // amt/400
    static const float kCon[4] = { 1.0f, 1.10f, 1.22f, 1.38f };
    static const float kSat[4] = { 1.0f, 1.08f, 1.18f, 1.32f };
    static const float kDark[4] = { 0.0f, 0.82f, 0.70f, 0.58f };
    glUniform1i(G.uTex, 0);
    glUniform2f(G.uTexel, 1.f / (float) vw, 1.f / (float) vh);
    glUniform2f(G.uSize, (float) vw, (float) vh);
    glUniform1f(G.uSharp, kAmt[sharp]);
    glUniform1f(G.uCon, kCon[sharp]);
    glUniform1f(G.uSat, kSat[sharp]);
    glUniform1f(G.uCrt, kDark[crt]);

    // 目标矩形：与 EmuRenderer.drawFrame 的尺寸规则一致
    int dw, dh;
    if (filter == 0) {
        int scale = ww / vw;
        int sy = wh / vh;
        if (sy < scale) scale = sy;
        if (scale < 1) scale = 1;
        dw = vw * scale;
        dh = vh * scale;
    } else {
        float gameAspect = (float) vw / (float) vh;
        float screenAspect = (float) ww / (float) wh;
        if (screenAspect > gameAspect) {
            dh = wh;
            dw = (int) ((float) wh * gameAspect + 0.5f);
        } else {
            dw = ww;
            dh = (int) ((float) ww / gameAspect + 0.5f);
        }
    }
    bool quarter = (rot == 90 || rot == 270);
    int drawW = quarter ? dh : dw;
    int drawH = quarter ? dw : dh;
    int left = (ww - drawW) / 2;
    int top = (wh - drawH) / 2;

    float x0 = 2.f * (float) left / (float) ww - 1.f;
    float x1 = 2.f * (float) (left + drawW) / (float) ww - 1.f;
    float yT = 1.f - 2.f * (float) top / (float) wh;               // 上边（NDC y 向上）
    float yB = 1.f - 2.f * (float) (top + drawH) / (float) wh;     // 下边

    // 纹理坐标（v=0 为游戏首行/屏幕顶部），按旋转角度把游戏的“上”转到对应方向
    float tlx = 0, tly = 0, trx = 1, try_ = 0, blx = 0, bly = 1, brx = 1, bry = 1;
    if (rot == 90) {
        tlx = 0; tly = 1; trx = 0; try_ = 0; blx = 1; bly = 1; brx = 1; bry = 0;
    } else if (rot == 180) {
        tlx = 1; tly = 1; trx = 0; try_ = 1; blx = 1; bly = 0; brx = 0; bry = 0;
    } else if (rot == 270) {
        // 顺时针 270°（= 逆时针 90°）：显示 TL←游戏 TR，TR←BR，BR←BL，BL←TL
        tlx = 1; tly = 0; trx = 1; try_ = 1; blx = 0; bly = 0; brx = 0; bry = 1;
    }

    typedef struct { float x, y, u, v; } Vtx;
    Vtx verts[4] = {
        { x0, yT, tlx, tly },
        { x1, yT, trx, try_ },
        { x0, yB, blx, bly },
        { x1, yB, brx, bry },
    };
    glVertexAttribPointer((GLuint) G.aPos, 2, GL_FLOAT, GL_FALSE, sizeof(Vtx), &verts[0].x);
    glVertexAttribPointer((GLuint) G.aTex, 2, GL_FLOAT, GL_FALSE, sizeof(Vtx), &verts[0].u);
    glEnableVertexAttribArray((GLuint) G.aPos);
    glEnableVertexAttribArray((GLuint) G.aTex);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glDisableVertexAttribArray((GLuint) G.aPos);
    glDisableVertexAttribArray((GLuint) G.aTex);

    if (!eglSwapBuffers(G.dpy, G.surf)) {
        LOGE("eglSwapBuffers failed 0x%x", eglGetError());
        return false;
    }
    G.frames++;
    return true;
}

const char* gba_gles_info(void) {
    static char buf[128];
    if (G.eglReady) {
        snprintf(buf, sizeof(buf), "gpu=on %s frames=%d", G.renderer[0] ? G.renderer : "gles2", G.frames);
    } else {
        snprintf(buf, sizeof(buf), "gpu=%s", G.failed ? "failed" : "off");
    }
    return buf;
}
