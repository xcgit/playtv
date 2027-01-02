# 投影仪助手 · PlayTV

一个运行在 Android 投影仪 / 电视盒子上的**文件传输 + 应用管理 + 多平台游戏中心**助手。设备跑一个后台服务并开启局域网 HTTP（默认 `8899` 端口），手机连同一个 WiFi 后用浏览器打开地址即可完成全部操作——无需在投影仪上装任何额外模拟器或第三方软件。

内置游戏中心支持 **GBA / GBC / PSP / PS1 / N64** 五大平台，手机可当虚拟手柄，投影仪端直接出画面，也支持遥控器操作本机界面。

---

## 支持的投影仪（CPU / GPU）

### 已实测设备

| 投影仪 | CPU（SoC） | GPU | 系统 / 架构 | 实测结果 |
|--------|------------|-----|-------------|----------|
| 极米 NEW Z6X（GMUI） | MStar 6A848：4 核 64 位，2×Cortex-A73 1.5GHz + 2×Cortex-A53 1.45GHz | Arm Mali-G51 | Android 8.0（API 26），armeabi-v7a 32 位用户态，2GB RAM + 16GB ROM | GBA / PSP / PS1 / N64 均正常；PSP 使用 GLES3 硬件直出约 60fps；N64 使用 mupen64plus-next 核心 + GLideN64 GPU 直出渲染（32 位 ARMv7 动态重编译 JIT，可在设置里切缓存解释器 / 320x240 省性能 / 多线程渲染） |

> 该机 SoC 为 64 位，但 GMUI 系统运行 32 位用户态，因此实际加载的是 `armeabi-v7a` 核心（PSP 核心在 32 位下自动改用 IR JIT 并关闭 FastMemory）。

### 通用要求

- **系统**：Android 5.0+（`minSdk 21`），推荐 Android 8.0+（GMUI 等定制 TV 系统可用）
- **CPU**：ARM 架构；APK 同时内置 `arm64-v8a` 与 `armeabi-v7a` 两套预编译核心，按系统用户态位数自动匹配
- **GPU**：支持 OpenGL ES 2.0 / 3.0 的 Arm Mali 等移动 GPU（PSP / N64 的硬件渲染依赖 GLES；N64 必须 GLES 直出，EGL 初始化失败会给出明确提示；PS1 仍为软件渲染，PSP 在 GLES 不可用时自动降级软件渲染）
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
| GBA / GBC / GB | `.gba .gb .gbc .zip` | mGBA（源码编译） | GPU 直出（GLES2 纹理 + 着色器缩放/后处理）、自动存档、多槽位存档/读档、回溯 |
| PSP | `.iso .cso .zso .pbp .elf .prx` | PPSSPP（libretro 核心） | 预编译 so，无需 ZL/ZR |
| PS1 | `.bin .cue .chd .ccd .img .toc .m3u` | PCSX ReARMed（libretro 核心） | 同上 |
| N64 | `.n64 .z64 .v64 .zip` | mupen64plus-next（libretro 核心，GLideN64） | GPU 直出（GLideN64 渲染到离屏 FBO → 桥 blit 着色器完成缩放/清晰度增强/CRT/旋转后铺到窗口默认帧缓冲 → eglSwapBuffers，16:9 屏幕 4:3 居中留黑边）、GPU 渲染零 CPU 整帧拷贝、动态重编译 JIT、自动读写 `.srm` 存档（SRAM/EEPROM/FlashRAM/Controller Pak） |

- **游戏按平台自动分类**，浏览器端为卡带墙，投影仪本机为带焦点边框的列表（遥控器移动一目了然）
- 虚拟按键**按平台自动适配**：GBA 只显示 A/B，N64 显示 A/B + C↑/C↓/C←/C→ + Z + L，PSP/PS1 显示 △/□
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
- **N64 GPU 直出渲染（与 GBA/PSP 同思路）**：核心使用 mupen64plus-next（GLideN64 GLES 渲染 + HLE RSP），整帧由 GPU 直接渲染到桥接层提供的离屏 FBO，帧边界由 blit 着色器做清晰度增强（对比度/饱和度/unsharp）、CRT 扫描线、90/180/270 旋转并等比居中铺到窗口默认帧缓冲，再 `eglSwapBuffers` 上屏——全程 GPU、零 CPU 整帧拷贝/回读；滤镜（清晰像素=最近邻 / 平滑=双线性）与旋转/清晰度/CRT 设置均实时生效（与 GBA 的 GLES 着色器同公式）。`retro_load_game` 的 ROM 全文件读入内存传入，`hw_render` 走 GLES 上下文（与 PSP 共用 EGL 直出通道），16:9 投影屏上 4:3 画面两侧自动留黑边。存档介质（SRAM/EEPROM/FlashRAM/Controller Pak）由桥接层打包读写 `<saveDir>/<游戏名>.srm`（5 秒有变化即落盘，退出/存档时强制落盘）。输入按核心 `-alt-map` 独立映射：手机/投影仪虚拟键 A/B/C↑/C↓/C←/C→/Z/L/START/方向键，实体手柄 L2=Z、R2=R，左摇杆由方向键推导驱动 N64 Control Stick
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
├── 投影仪助手.apk                   # 预编译安装包（v7.39 / versionCode 99）
└── android/                        # Android 工程
    ├── app/
    │   ├── build.gradle            # 构建配置（SDK 34，arm64-v8a / armeabi-v7a）
    │   └── src/main/
    │       ├── java/.../            # Java 源码（服务、UI、模拟器桥接）
    │       ├── cpp/                 # JNI 桥接（mGBA + libretro）
    │       ├── jniLibs/arm64-v8a/、armeabi-v7a/  # 预编译核心：libretro / libpsxcore / libn64core / libprojemu
    │       ├── assets/index.html    # 浏览器端 Web UI
    │       └── assets/ppsspp/PPSSPP/# PPSSPP 运行时资源（字体/中文/配置）
    ├── third_party/mgba/            # mGBA 核心源码（参与编译）
    └── third_party/ppsspp.tar.gz    # PPSSPP 源码包（参考，不参与构建）
```

> PPSSPP / PS1 / N64 的核心已预编译为 `jniLibs` 下的 so（N64 为 buildbot 版 `mupen64plus_next_gles2_libretro_android.so` 改名为 `libn64core.so`，arm64-v8a / armeabi-v7a 双架构），**PPSSPP 源码树未纳入本仓库**，日常编译无需它。仅 mGBA 走源码编译。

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

- **画面不清晰**：工具条切换「清晰像素」，或调高帧率、关闭 CRT/颗粒效果。
- **PSP 启动后闪退（`sig=11 addr=0x8 stage=core:run`）**：v7.23 已修复（`ppsspp_skip_buffer_effects` 恒 disabled）。
- **GBA 画面异常/黑屏**：设置里把「GBA 渲染后端」切到「软件兼容」（Canvas 软件绘制）；EGL 初始化失败时会自动回退，一般不会黑屏。
- **N64 黑屏 / 提示 EGL 初始化失败**：N64 依赖 GLES GPU 渲染，无法软件回退。进入游戏前若 EGL 创建失败会 Toast 具体原因；可到「画面」设置里点「GPU 直出」重置崩溃探针后重试。若提示 GPU 已被锁定，同样用该按钮重试。
- **N64 帧率偏低 / 卡顿**：到「画面」设置里依次尝试：①「N64 渲染分辨率」切 320x240 省性能（GPU 填充量降到 1/4）；②开启「N64 多线程渲染」（模拟与 GL 渲染分两个核心并行，帧率更高但输入延迟略增）；③确认「N64 CPU 核心」为动态重编译 JIT。N64 整机即时状态约 17MB，已默认关闭定时自动即时存档，仅保留手动 3 槽位（游戏内存档照常写入 `.srm`）。
- **为什么把 NDS 换成 N64**：32 位 armeabi-v7a 的 melonDS 核心没有 JIT、只有 CPU 软件光栅，重 3D 游戏很难流畅；N64 改用 mupen64plus-next（GLideN64 GLES 硬件渲染 + 32 位 ARMv7 动态重编译 JIT），画面由 GPU 直接渲染并上屏，与 GBA/PSP 同为零 CPU 拷贝直出。
- **存档/读取点了没反应**：v7.28 已修复手机端提示被全屏手柄层遮挡、以及 GPU 直出下误判游戏未运行的问题；PSP 没有即时存档（硬件直出下会崩溃），请用游戏内「记忆棒存档」。
- **手机预览画面帧率偏低**：手机预览仅在看流时按需推流（JPEG），投影仪本机游戏仍保持 60fps；不观看时不会占用资源。

---

## 版本

- **v7.39**（versionCode 99）：**修复 N64 游戏启动约 1 秒必闪退**（`sig=6`，stderr `Invalid address ... passed to free: value not allocated`）。根因：桥接层 libretro 选项回调只对少数 key 返回 true，GLideN64 查询 `mupen64plus-MaxTxCacheSize` 时返回 false，核心全局变量保持初始值 **0**；`TextureCache::_checkCacheSize()` 里 `m_textures.size() >= 0` 恒成立，每建一张纹理都会对纹理链表 `back()/pop_back()`，第一次实际用到纹理（约第 50~70 帧）时对空链表弹出并 `free()` 非法节点，触发 bionic abort。修复：为所有未显式返回的 N64 核心选项补上默认值表（与 `libretro_core_options.h` 的 GLES2 默认一致，`MaxTxCacheSize=8000`、`txFilterMode=None`、`EnableCopyColorToRDRAM=Sync` 等）。实测「任天堂明星大乱斗」「纸片马力欧」均能正常进游戏并持续运行（`gameOn=true`、`stage=direct:swap`、47~53fps、无 crash/stderr）。
- **v7.38**（versionCode 98）：N64 崩溃诊断增强：crash 记录补充 `libn64core/libc/libm/libdl/libc++` 映射基址与 abort message；核心 stdout/stderr 落盘为 `stderr`、抓取本应用 logcat 尾部为 `logcat`（`/api/emulator/status` 新增字段）；新增调试接口 `/api/emulator/n64opt?dynarec=&threaded=&lowres=`；网页「我的」页诊断卡显示 `stderr`/`logcat`。
- **v7.37**（versionCode 97）：诊断入口更容易拿到——①网页「我的」页新增「🧪 模拟器 / 崩溃诊断」卡片（进入页面自动加载，点「刷新」可重取），直接显示 `平台/ABI`、`运行中/fps`、`lastError`、`diag`、`crash`、`corelog`，不用再手输 `/api/emulator/status`；②服务端路径匹配放宽：重复斜杠、末尾斜杠、或手输时把 `/api/...` 拼在 `/index.html` 后面都会被归一化，不再返回 `not found`。\n- **v7.36**（versionCode 96）：ZIP 解析改为自研容错读取器（不再依赖系统 `java.util.zip.ZipFile`）——用户的两个 zip（「纸片马力欧」「任天堂明星大乱斗」官方简中版）在设备上解析文件名时抛 `IllegalArgumentException: MALFORMED[1]`（包内为 GBK 文件名且未置 UTF-8 标志，Android 的 ZipFile 即便退回 GBK 也仍失败），导致整包被归到 GBA。现直接解析中央目录（支持 store/deflate、EOCD 搜索、前置数据偏移修正、zip64 尺寸、流式/data descriptor 包），文件名按 UTF-8 → GBK → 替换字符宽松解码；任意编码的 zip 都不会再「打不开」；诊断信息显示条目数/包内文件名/识别结果，若其实是 RAR/7z 改名会明确提示。已用真实「大乱斗」zip 实测：识别为 n64、解压出 16,793,600 字节 `.z64` 且 sha256 与原包内容一致（写法上自研解析器同时替代 ZIP 平台的读取与解压）。\n- **v7.35**（versionCode 95）：排查「zip 被归到 GBA」——①修复包内条目带 `./` 前缀（部分压缩工具整包路径形如 `./game.z64`）被误当隐藏文件跳过的问题；②魔数嗅探下限降到 64KB、候选条目扩到 16 个；③网页「我的」页新增「ZIP 识别诊断」：逐个列出 Download/上传目录里的 zip 的打开方式（UTF-8/GBK 回退/失败原因）、条目数、前 8 个条目名与大小、识别结果（如 `识别=n64:Super Mario 64.z64` 或 `未识别→GBA`），用于定位识别失败原因；空分类提示引导查看诊断。
- **v7.34**（versionCode 94）：ZIP 识别健壮性——①`ZipFile` 默认 UTF-8 打开失败时（Windows 中文名 GBK 打包的 zip 会直接抛错，导致整包认不出来、只能落到 GBA 分类）自动退回 GBK 重试；②包内 ROM 扩展名不认识时（如 `.bin`/`.rom`）按文件头魔数嗅探 N64 ROM（`80 37 12 40` 等四种字节序），识别为 N64 并解压改名 `.z64` 交给核心；③网页「我的」页会显示应用版本号，可用于核对是否已装上对应版本。
- **v7.33**（versionCode 93）：ROM 支持 ZIP 压缩包——新增 `RomZip` 工具：扫描游戏时打开 `.zip` 看包内 ROM 扩展名自动归到对应平台（`.n64/.z64/.v64`→N64、`.iso/.cso/.zso/.pbp/.elf/.prx`→PSP、`.chd/.img`→PS1、`.gba/.gb/.gbc`→GBA，支持 UTF-8 与 GBK 文件名）；启动时把包内单文件 ROM 解压到应用缓存（`cache/romzip/<压缩包名_大小_mtime>/<包内原名>`，同一 zip 直接复用、换包自动清理旧目录），再把解压路径交给核心，因此 N64/PSP/PS1/GBA 的 zip 都能直接玩；存档与即时存档仍按原 zip 名定位（N64 的 `.srm` 用包内 ROM 名，保持稳定）。`bin/cue`、`m3u` 这类多文件格式不支持从 zip 直接运行。
- **v7.32**（versionCode 92）：N64 画面后处理补齐——桥的上屏 blit 着色器升级为与 GBA 同公式的片元处理：①**清晰度增强**（灰度 `(77R+150G+29B)/256` → 对比度/饱和度拉伸 → 5 采样 unsharp，0 关/1 弱/2 中/3 强，默认中）；②**CRT 扫描线**（游戏像素奇数行压暗，0 关/弱/中/强）；③**画面旋转** 0°/90°/180°/270°，顺时针在纹理坐标上重排，旋转 90°/270° 后按 3:4 重新等比居中；④滤镜档（清晰像素=最近邻 / 平滑=双线性）决定 FBO 纹理采样过滤。后处理全部在 N64 帧边界 blit（GPU）内完成，手机预览回读的窗口帧已是最终画面（`EmuRenderer.setDirectPost(true)` 避免 Java 再次旋转）；`diag` 追加 `rot/sharp/crt`。
- **v7.31**（versionCode 91）：**NDS 平台整体替换为 N64 平台**（用户反馈 32 位 melonDS 无 JIT + CPU 软渲染不够流畅）。核心换为 mupen64plus-next（libretro buildbot 的 `mupen64plus_next_gles2` 双架构预编译核心，改名 `libn64core.so`），渲染走 GLideN64 GLES：核心渲染到桥接层提供的离屏 FBO，帧边界由 blit 着色器按 4:3 居中铺到窗口默认帧缓冲并 `eglSwapBuffers` 上屏，全程 GPU 零 CPU 整帧拷贝（与 GBA/PSP 同一套 EGL 直出通道）；`retro_load_game` 的 ROM 全文件读入内存传入；wrappers 通过 `-rdp-plugin gliden64 / -rsp-plugin hle / -alt-map True` 等选项接入，支持动态重编译 JIT、缓存解释器、ThreadedRenderer、640x480/320x240 四档设置（设置面板「N64 CPU 核心 / N64 渲染分辨率 / N64 多线程渲染」）；存档介质（SRAM/EEPROM/FlashRAM/Controller Pak）由桥接层读写 `<saveDir>/<游戏名>.srm`（5 秒有变化即落盘 + 退出/存读档强制落盘）；输入按 `-alt-map` 映射 A/B/C↑/C↓/C←/C→/Z/L/START，实体手柄 L2=Z、R2=R，左摇杆由方向键推导驱动 Control Stick；手机手柄页、投影仪虚拟键、映射反馈页、平台分类（GBA/PSP/PS1/N64）全部同步；N64 关闭定时自动即时存档（17MB 状态过大），保留手动 3 槽位；`/api/emulator/status` 的 `diag` 追加 `n64 dyna/thr/lowres/fbo/blit/sram`。
- **v7.30**（versionCode 90）：NDS 性能修正：确认 32 位 armeabi-v7a 的 melonDS 核心没有 JIT（v7.29 的「NDS CPU 模式」在 32 位机上不起作用），改为默认开启核心真实存在的 `melonds_threaded_renderer`（把 3D 软光栅放到第二个 CPU 核心并行，设置里新增「NDS 多线程渲染」开关，可在卡顿/异常时关掉），32 位环境下不再显示无效的 CPU 模式开关并给出说明；渲染线程提升到显示优先级；GBA/NDS 只在核心产出新帧时上传纹理并上屏（不再重复 swap 同一帧白等 vsync）；落后 60fps 时去掉每帧固定 sleep(2)，把 CPU 全部让给模拟；`/api/emulator/status` 的 `diag` 追加 `thr=0/1`。

- **v7.30**（versionCode 90）：NDS 性能修正：确认 32 位 armeabi-v7a 的 melonDS 核心没有 JIT（v7.29 的「NDS CPU 模式」在 32 位机上不起作用），改为默认开启核心真实存在的 `melonds_threaded_renderer`（把 3D 软光栅放到第二个 CPU 核心并行，设置里新增「NDS 多线程渲染」开关，可在卡顿/异常时关掉），32 位环境下不再显示无效的 CPU 模式开关并给出说明；渲染线程提升到显示优先级；GBA/NDS 只在核心产出新帧时上传纹理并上屏（不再重复 swap 同一帧白等 vsync）；落后 60fps 时去掉每帧固定 sleep(2)，把 CPU 全部让给模拟；`/api/emulator/status` 的 `diag` 追加 `thr=0/1`。
- **v7.29**（versionCode 89）：NDS 流畅度与卡顿修复：关闭 NDS 定时自动即时存档（整机状态数 MB，每 30 秒序列化会让游戏卡住数秒，手动槽位与游戏内存档不受影响）；新增「NDS CPU 模式」设置（默认 JIT 加速，自动禁用 FastMemory 与 literal 优化以规避 32 位地址空间/旧 ARM JIT 白屏问题，可切回兼容解释器；注：32 位 armeabi-v7a 核心未编译 JIT，该开关仅在 64 位环境有效，v7.30 已改用多线程渲染开关）；GBA/NDS 手机预览不再在渲染线程重复跑 Java 清晰度增强/CRT 后处理（投影端 GPU 着色器已处理）。
- **v7.28**（versionCode 88）：修复存档/读档“点了没反应”：手机手柄页 `#toast` 层级低于全屏手柄层导致提示完全不可见（已提到最上层）；存档/读档改由后台线程执行并放宽超时到 8 秒，避免 NDS 等大状态序列化阻塞 UI；手机端存档的运行判断从 `FrameCache.isRunning()` 改为 `EmuRenderer.isActive()`，修复 GPU 直出下不看画面时误报「游戏未在运行」；PSP 禁用即时存档时明确提示改用游戏内记忆棒存档，投影仪端 PSP 说明文字改为深色可读。
- **v7.27**（versionCode 87）：NDS 新增 GPU 直出渲染。melonDS 核心出 RGB565 双屏帧后不再走 `P.video` 整帧 CPU 转换 + `lockCanvas`/`setPixels`/`drawBitmap`，而是由 `gba_gles` 以 `GL_UNSIGNED_SHORT_5_6_5` 纹理直接上传，复用 GLES2 着色器缩放/锐化/CRT/旋转 + EGL 窗口 `eglSwapBuffers` 上屏；XRGB8888 仅在软件回退/手机预览时按需转换；EGL 失败自动回退 Canvas；设置新增「NDS 渲染后端」（GPU 直出 / 软件兼容）；`/api/emulator/status` 的 `diag` 追加 `nds565=宽x高 gpu=[...]`。
- **v7.26**（versionCode 86）：GBA/GB 新增 GPU 直出渲染（`gba_gles.c`：纹理上传 + GLES2 着色器缩放/锐化/CRT/旋转 + EGL 窗口 `eglSwapBuffers` 上屏，直出模式手机预览按需回读）；EGL 失败自动回退 Canvas；设置新增「GBA 渲染后端」（GPU 直出 / 软件兼容）。mGBA 核心本身仍为 CPU 软件渲染（GBA 无 3D GPU）。
- **v7.24**（versionCode 85）：修正实体手柄右四键在 PSP/PS1/NDS 下的映射（X→X/□、Y→Y/△，旧版 X/Y 被固定映射成 A/B 导致 △/□ 无反应），`/api/emulator/status` 新增 `hwraw` / `gameOn`，映射页按平台显示 ○×△□。
- **v7.23**（versionCode 84）：修复 PSP 直出模式 `sig=11 addr=0x8` 崩溃；直出模式按需手机预览（native 回读 + JPEG 推流，无观看零开销）；模拟器防息屏；3D 质感手机手柄按键、竖屏 L/R 与十字键/右侧四键对齐；新增独立「实体手柄映射反馈」页（`/api/emulator/status` 新增 `hwkeys` / `hwlast` / `hwlastBit`）；补充 `armeabi-v7a` 预编译核心。
- **v5.0**（versionCode 41）：GBA/PSP/PS1/NDS 多平台、网页文件传输与遥控器、清晰度/CRT/旋转/震动/60fps、按平台自动适配按键。
