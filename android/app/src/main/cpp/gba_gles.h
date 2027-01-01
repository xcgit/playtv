// GBA / GB GPU 直出渲染（GLES2 + EGL 窗口 surface）。
// 思路与 PSP 直出一致：画面不再走 Java Canvas（lockCanvas + CPU drawBitmap 拉伸），
// 而是由 mGBA 出帧后直接把帧缓冲上传为纹理，着色器完成缩放/锐化/扫描线/旋转，
// 最后 eglSwapBuffers 交给 GPU 上屏。
#ifndef GBA_GLES_H
#define GBA_GLES_H

#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

// 记录 SurfaceView 窗口（ANativeWindow_fromSurface 已 acquire，由本模块 release）。
void gba_gles_attach(void* nativeWindow);
void gba_gles_detach(void);

// 上传一帧并上屏。filter: 0=清晰像素(整数倍+最近邻) 1/2=铺满(线性)；
// sharp: 0..3 清晰度增强；crt: 0..3 扫描线；rot: 0/90/180/270。
// 返回 false 表示 GPU 直出不可用（调用方应回退 Canvas 软件绘制）。
bool gba_gles_present(const void* pixels, int vw, int vh,
                      int filter, int sharp, int crt, int rot);

// 通用版本：fmt 0=RGBA8888（mGBA 帧缓冲），1=RGB565（melonDS NDS 帧缓冲，紧密排列）。
bool gba_gles_present_fmt(const void* pixels, int vw, int vh, int fmt,
                          int filter, int sharp, int crt, int rot);

// GPU 直出是否已建立（EGL 上下文 + 首帧渲染均成功）。
bool gba_gles_active(void);

// 诊断信息（渲染器名称 / 已呈现帧数），用于 /api/emulator/status 的 diag。
const char* gba_gles_info(void);

#ifdef __cplusplus
}
#endif

#endif // GBA_GLES_H
