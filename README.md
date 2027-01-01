# 投影仪助手 · PlayTV

一个运行在 Android 投影仪 / 电视盒子上的**文件传输 + 应用管理 + 多平台游戏中心**助手。设备跑一个后台服务并开启局域网 HTTP（默认 `8899` 端口），手机连同一个 WiFi 后用浏览器打开地址即可完成全部操作——无需在投影仪上装任何额外模拟器或第三方软件。

内置游戏中心支持 **GBA / GBC / PSP / PS1 / NDS** 五大平台，手机可当虚拟手柄，投影仪端直接出画面，也支持遥控器操作本机界面。

---

## 支持的投影仪（CPU / GPU）

### 已实测设备

| 投影仪 | CPU（SoC） | GPU | 系统 / 架构 | 实测结果 |
|--------|------------|-----|-------------|----------|
| 极米 NEW Z6X（GMUI） | MStar 6A848：4 核 64 位，2×Cortex-A73 1.5GHz + 2×Cortex-A53 1.45GHz | Arm Mali-G51 | Android 8.0（API 26），armeabi-v7a 32 位用户态，2GB RAM + 16GB ROM | GBA / PSP / PS1 / NDS 均正常；PSP 使用 GLES3 硬件直出约 60fps；NDS 的 32 位核心无 JIT，只能解释器 + 软件光栅（2D 较流畅，重 3D 偏慢，已默认开多线程渲染） |

> 该机 SoC 为 64 位，但 GMUI 系统运行 32 位用户态，因此实际加载的是 `armeabi-v7a` 核心（PSP 核心在 32 位下自动改用 IR JIT 并关闭 FastMemory）。

### 通用要求

- **系统**：Android 5.0+（`minSdk 21`），推荐 Android 8.0+（GMUI 等定制 TV 系统可用）
- **CPU**：ARM 架构；APK 同时内置 `arm64-v8a` 与 `armeabi-v7a` 两套预编译核心，按系统用户态位数自动匹配
- **GPU**：支持 OpenGL ES 2.0 / 3.0 的 Arm Mali 等移动 GPU（PSP / PS1 / NDS 的硬件渲染依赖 GLES；GLES 不可用时自动降级软件渲染，帧率会明显下降）
- **其他 Android 投影仪 / 电视盒子**：只要满足上述条件即可安装运行，但未逐一实测；若换机后出现花屏或黑屏，可在游戏界面切换「软件兼容」重试

---

## 功能特性

### 文件与应用管理
- **浏览器上传**：APK、游戏（ISO/CSO/PBP/GBA 等）、文档、图片、视频，支持多选；上传后 APK 可**一键安装**
- **文件浏览 / 下载 / 删除**，查看已安装应用列表并卸载
- **复制访问地址 / 扫码分享**，查看存储占用
- 服务**默认开机自启**（`BOOT_COMPLETED` + `MY_PACKAGE_REPLACED`），以**前台服务**常驻通知栏
- 文件扫描 `Download` 目录 + 助手自身上传目录，同名去重

### 多平台游戏中心
| 平台 | 支持格式 | 核心 | 说明 |
|------|----------|------|------|
| GBA / GBC / GB | `.gba .gb .gbc .zip .7z` | mGBA（源码编译） | GPU 直出（GLES2 纹理 + 着色器缩放/后处理）、自动存档、多槽位存档/读档、回溯 |
| PSP | `.iso .cso .zso .pbp .elf .prx` | PPSSPP（libretro 核心） | 预编译 so，无需 ZL/ZR |
| PS1 | `.bin .cue .chd .ccd .img .toc .m3u` | PCSX ReARMed（libretro 核心） | 同上 |
| NDS | `.nds .ds .srl` | melonDS（libretro 核心） | GPU 直出（RGB565 纹理 + GLES2 着色器缩放/后处理/上屏）、多线程软件渲染、点/划画面即触摸，自动显示 X/Y |

- **游戏按平台自动分类**，浏览器端为卡带墙，投影仪本机为带焦点边框的列表（遥控器移动一目了然）
- 虚拟按键**按平台自动适配**：GBA 只显示 A/B，NDS 显示 X/Y，PSP/PS1 显示 △/□
- 浏览器端与投影仪本机端均可操作

### 画面与体验
- **清晰度切换**（清晰像素 / 平滑 / 复古）、**颗粒感**、**CRT 扫描线**、**画面旋转**
- **帧率可调**，默认 60 帧
- **加速**（1/2/4/8/16 倍）、**截图**、**回溯**、**多槽位存档**
- **按键震动反馈**（手机端，4 档）
- **最近游玩** + 封面
- **手机当手柄**：画面 MJPEG 推流到手机，手机虚拟按键投射到投影仪；投影仪端自动隐藏虚拟键
- **按需手机预览**：仅在浏览器打开手机手柄页观看时才回读画面推流，无人观看零回读/零编码开销，游戏保持 60fps
- **GBA/GB GPU 直出渲染**：mGBA 出帧后帧缓冲直接上传 RGBA 纹理（零格式转换），GLES2 着色器完成整数倍/铺满缩放、锐化+对比度+饱和度、CRT 扫描线、旋转，并由 `eglSwapBuffers` 直接上屏，取代 `lockCanvas` + CPU `drawBitmap` 拉伸与逐像素 Java 后处理；EGL 不可用自动回退 Canvas，也可在设置里切「软件兼容」
- **NDS GPU 直出渲染**：melonDS 0.9.3 核心只有软件渲染器，CPU 光栅出 RGB565 双屏帧；出帧后由 `gba_gles` 以 `GL_UNSIGNED_SHORT_5_6_5` 纹理直接上传（GPU 解包色彩，省掉逐像素转 XRGB8888 与 int[] 拷贝），同一套 GLES2 着色器缩放/锐化/CRT/旋转后 `eglSwapBuffers` 上屏；直出热路径不做整帧 CPU 转换，仅在软件回退/手机预览时按需转换；EGL 不可用自动回退 Canvas，设置里可切「NDS 渲染后端」软件兼容
- **实体手柄映射反馈**：手机浏览器「🎯 映射」页实时显示实体手柄「实体键 → 模拟器键」并高亮对应键位，便于核对映射（仅打开该页时轮询）
- **模拟器防息屏**（`FLAG_KEEP_SCREEN_ON`）
- 遥控器支持：通过无障碍服务（`RemoteService`）实现按键映射

### 两套运行形态
- **Android APK**：完整游戏中心 + 服务（本项目主要交付物）
- **Python 脚本**：`projector_assistant.py`，可在 PC / 树莓派 / 任意 Python 设备跑纯文件传输与管理（不含模拟器）

---

## 目录结构

```
.
├── projector_assistant.py          # Python 版服务（FastAPI，端口 8899）
├── 投影仪助手.apk                   # 预编译安装包（v7.30 / versionCode 90）
└── android/                        # Android 工程
    ├── app/
    │   ├── build.gradle            # 构建配置（SDK 34，arm64-v8a / armeabi-v7a）
    │   └── src/main/
    │       ├── java/.../            # Java 源码（服务、UI、模拟器桥接）
    │       ├── cpp/                 # JNI 桥接（mGBA + libretro）
    │       ├── jniLibs/arm64-v8a/、armeabi-v7a/  # 预编译核心：libretro / libpsxcore / libndscore / libprojemu
    │       ├── assets/index.html    # 浏览器端 Web UI
    │       └── assets/ppsspp/PPSSPP/# PPSSPP 运行时资源（字体/中文/配置）
    ├── third_party/mgba/            # mGBA 核心源码（参与编译）
    └── third_party/ppsspp.tar.gz    # PPSSPP 源码包（参考，不参与构建）
```

> PPSSPP / PS1 / NDS 的核心已预编译为 `jniLibs` 下的 so，**PPSSPP 源码树未纳入本仓库**，日常编译无需它。仅 mGBA 走源码编译。

---

## 编译步骤

### 环境要求
- **JDK 17**
- **Android SDK Platform 34**（`compileSdk 34` / `targetSdk 34`）
- **Android NDK 26** + **CMake 3.22.1**
- Gradle 8.5.2（用工程自带 Gradle Wrapper 即可）
- `minSdk 21`（Android 5.0+）

### 1. 配置 SDK 路径
在 `android/` 下创建 `local.properties`（该文件已加入 `.gitignore`，不会提交）：

```properties
sdk.dir=/你的/Android/Sdk路径
```

例如 Windows：`sdk.dir=C\:\\Users\\你的用户名\\AppData\\Local\\Android\\Sdk`

### 2. 命令行编译
```bash
cd android
./gradlew assembleDebug      # 生成 debug 包
# 或
./gradlew assembleRelease    # 生成 release 包
```

产物路径：`android/app/build/outputs/apk/debug/app-debug.apk`

### 3. Android Studio 编译
用 Android Studio 打开 `android/` 目录，等待 Gradle 同步完成，菜单 `Build → Build Bundle(s)/APK(s) → Build APK(s)`。

### 依赖说明
构建依赖均来自阿里云镜像 + Google/Maven 中央库（见 `settings.gradle`、`build.gradle`），无需手动下载。NanoHTTPD 用于内置 HTTP 服务，ZXing 用于二维码，AndroidX Core 用于 FileProvider。

---

## 安装与使用

### 1. 安装到投影仪
把 `投影仪助手.apk`（或自己编译的产物）用 U 盘、局域网传输或 `adb install` 装到投影仪：

```bash
adb install 投影仪助手.apk
```

首次启动需授予以下权限（按需）：
- **安装未知应用**（用于浏览器一键安装 APK）
- **文件管理 / 所有文件访问**（扫描 `Download` 与 ROM）
- **通知**（前台服务常驻）
- **无障碍服务**（遥控器功能，在设置中手动开启「投影仪助手」）

### 2. 手机连接
1. 打开投影仪上的「投影仪助手」App，首页会显示访问地址，例如 `http://192.168.1.50:8899`
2. 手机连**同一个 WiFi**，浏览器打开该地址（或扫 App 内二维码）
3. 即可上传文件、安装 APK、管理应用、进入游戏中心

> 端口固定为 `8899`。若打不开，检查投影仪与手机是否同网段、防火墙是否放行。

### 3. 放游戏 ROM
两种方式：
- **浏览器上传**：在游戏中心上传，支持 ISO/CSO/PBP/GBA 等；选不到 ISO 时在文件选择器点「全部文件 / 浏览」再进目录
- **直接放目录**：把 ROM 拷到投影仪的 `Download` 目录，刷新游戏列表即可识别

游戏按平台自动分类，点封面/卡带启动。

### 4. 手机当手柄
启动游戏后，手机端会显示画面（MJPEG 推流）+ 虚拟手柄，投影仪端同步出画面并隐藏虚拟键。竖屏时上画面下手柄，横屏可只传画面。工具条提供清晰度、CRT、旋转、震动、加速、截图、回溯、存档/读档等按钮。

### 5. 遥控器
投影仪本机界面支持遥控器焦点导航，选中项有醒目边框，移动方向键一目了然。游戏内可通过无障碍服务映射按键。

---

## Python 版（可选）

在 PC / 树莓派 / 任意 Python 设备上运行纯文件管理与传输服务：

```bash
pip install fastapi uvicorn
# 可选：pip install "qrcode[pil]"   启用二维码
python projector_assistant.py
```

浏览器打开 `http://<设备IP>:8899`。可用环境变量 `PROJECTOR_PORT`、`PROJECTOR_NAME` 调整端口与设备名。

---

## 常见问题

- **手机打不开页面**：确认同 WiFi、同网段，投影仪 App 在前台运行，端口 8899 未被占用。
- **安装 APK 失败**：需在系统设置里对「投影仪助手」开启「安装未知应用」权限。
- **游戏列表为空**：ROM 需放在 `Download` 或助手上传目录，点击刷新；确认扩展名受支持。
- **PSP 继续游戏后按键失效 / 时间冻结**：v5.0 已修复（读档后补帧 + 修正 onPause/onResume）。
- **NDS 白屏 / 缺 X、Y**：v5.0 已修复（禁用 melonDS JIT、格式自动识别、按键按平台适配）。
- **画面不清晰**：工具条切换「清晰像素」，或调高帧率、关闭 CRT/颗粒效果。
- **PSP 启动后闪退（`sig=11 addr=0x8 stage=core:run`）**：v7.23 已修复（`ppsspp_skip_buffer_effects` 恒 disabled）。
- **GBA 画面异常/黑屏**：设置里把「GBA 渲染后端」切到「软件兼容」（Canvas 软件绘制）；EGL 初始化失败时会自动回退，一般不会黑屏。
- **NDS 画面异常/黑屏**：设置里把「NDS 渲染后端」切到「软件兼容」（Canvas 软件绘制）；EGL 初始化失败时会自动回退，一般不会黑屏。
- **NDS 卡顿 / 卡在存档或黑屏**：v7.29 已关闭 NDS 定时自动即时存档（此前每 30 秒把数 MB 状态序列化会冻结数秒）；v7.30 默认开启「NDS 多线程渲染」并把渲染线程提到显示优先级、去掉落后时的固定 2ms 等待，尽量榨干 CPU。
- **NDS 为什么没有 PSP 流畅**：内置 NDS 核心是 32 位 melonDS 0.9.3，**没有 JIT 编译器**（只有解释器，检查 `armeabi-v7a/libndscore.so` 无任何 JIT 选项/字符串），且 melonDS 只有 CPU 软件光栅、没有 GPU 渲染后端；而 PSP 用的 PPSSPP 有 IR JIT + GLES 硬件渲染。投影仪系统是 32 位用户态（armeabi-v7a），装不了 64 位 JIT 核心，这是核心/系统层面的硬限制；2D 或轻量 NDS 游戏会明显好于重 3D 游戏。
- **存档/读取点了没反应**：v7.28 已修复手机端提示被全屏手柄层遮挡、以及 GPU 直出下误判游戏未运行的问题；PSP 没有即时存档（硬件直出下会崩溃），请用游戏内「记忆棒存档」。
- **手机预览画面帧率偏低**：手机预览仅在看流时按需推流（JPEG），投影仪本机游戏仍保持 60fps；不观看时不会占用资源。

---

## 版本

- **v7.30**（versionCode 90）：NDS 性能修正：确认 32 位 armeabi-v7a 的 melonDS 核心没有 JIT（v7.29 的「NDS CPU 模式」在 32 位机上不起作用），改为默认开启核心真实存在的 `melonds_threaded_renderer`（把 3D 软光栅放到第二个 CPU 核心并行，设置里新增「NDS 多线程渲染」开关，可在卡顿/异常时关掉），32 位环境下不再显示无效的 CPU 模式开关并给出说明；渲染线程提升到显示优先级；GBA/NDS 只在核心产出新帧时上传纹理并上屏（不再重复 swap 同一帧白等 vsync）；落后 60fps 时去掉每帧固定 sleep(2)，把 CPU 全部让给模拟；`/api/emulator/status` 的 `diag` 追加 `thr=0/1`。
- **v7.29**（versionCode 89）：NDS 流畅度与卡顿修复：关闭 NDS 定时自动即时存档（整机状态数 MB，每 30 秒序列化会让游戏卡住数秒，手动槽位与游戏内存档不受影响）；新增「NDS CPU 模式」设置（默认 JIT 加速，自动禁用 FastMemory 与 literal 优化以规避 32 位地址空间/旧 ARM JIT 白屏问题，可切回兼容解释器；注：32 位 armeabi-v7a 核心未编译 JIT，该开关仅在 64 位环境有效，v7.30 已改用多线程渲染开关）；GBA/NDS 手机预览不再在渲染线程重复跑 Java 清晰度增强/CRT 后处理（投影端 GPU 着色器已处理）。
- **v7.28**（versionCode 88）：修复存档/读档“点了没反应”：手机手柄页 `#toast` 层级低于全屏手柄层导致提示完全不可见（已提到最上层）；存档/读档改由后台线程执行并放宽超时到 8 秒，避免 NDS 等大状态序列化阻塞 UI；手机端存档的运行判断从 `FrameCache.isRunning()` 改为 `EmuRenderer.isActive()`，修复 GPU 直出下不看画面时误报「游戏未在运行」；PSP 禁用即时存档时明确提示改用游戏内记忆棒存档，投影仪端 PSP 说明文字改为深色可读。
- **v7.27**（versionCode 87）：NDS 新增 GPU 直出渲染。melonDS 核心出 RGB565 双屏帧后不再走 `P.video` 整帧 CPU 转换 + `lockCanvas`/`setPixels`/`drawBitmap`，而是由 `gba_gles` 以 `GL_UNSIGNED_SHORT_5_6_5` 纹理直接上传，复用 GLES2 着色器缩放/锐化/CRT/旋转 + EGL 窗口 `eglSwapBuffers` 上屏；XRGB8888 仅在软件回退/手机预览时按需转换；EGL 失败自动回退 Canvas；设置新增「NDS 渲染后端」（GPU 直出 / 软件兼容）；`/api/emulator/status` 的 `diag` 追加 `nds565=宽x高 gpu=[...]`。
- **v7.26**（versionCode 86）：GBA/GB 新增 GPU 直出渲染（`gba_gles.c`：纹理上传 + GLES2 着色器缩放/锐化/CRT/旋转 + EGL 窗口 `eglSwapBuffers` 上屏，直出模式手机预览按需回读）；EGL 失败自动回退 Canvas；设置新增「GBA 渲染后端」（GPU 直出 / 软件兼容）。mGBA 核心本身仍为 CPU 软件渲染（GBA 无 3D GPU）。
- **v7.24**（versionCode 85）：修正实体手柄右四键在 PSP/PS1/NDS 下的映射（X→X/□、Y→Y/△，旧版 X/Y 被固定映射成 A/B 导致 △/□ 无反应），`/api/emulator/status` 新增 `hwraw` / `gameOn`，映射页按平台显示 ○×△□。
- **v7.23**（versionCode 84）：修复 PSP 直出模式 `sig=11 addr=0x8` 崩溃；直出模式按需手机预览（native 回读 + JPEG 推流，无观看零开销）；模拟器防息屏；3D 质感手机手柄按键、竖屏 L/R 与十字键/右侧四键对齐；新增独立「实体手柄映射反馈」页（`/api/emulator/status` 新增 `hwkeys` / `hwlast` / `hwlastBit`）；补充 `armeabi-v7a` 预编译核心。
- **v5.0**（versionCode 41）：GBA/PSP/PS1/NDS 多平台、网页文件传输与遥控器、清晰度/CRT/旋转/震动/60fps、按平台自动适配按键。
