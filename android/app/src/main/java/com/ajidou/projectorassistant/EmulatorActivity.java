package com.ajidou.projectorassistant;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.input.InputManager;
import android.view.SurfaceView;
import android.os.Bundle;
import android.os.Handler;
import android.util.SparseIntArray;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Full-screen GBA emulator with on-screen controls, gamepad mapping,
 *  visual filters, speed control and auto-save. */
public class EmulatorActivity extends Activity {

    private static final int PANEL_PAD = 0, PANEL_SAVE = 1, PANEL_FILTER = 2, PANEL_SPEED = 3, PANEL_TOOL = 4;
    private static final int AUTOSAVE_INTERVAL = 15000; // 15s，更及时地自动保存

    // GBA key labels in display order; values are MgbaCore key indices.
    // 末尾 X/Y 为扩展逻辑位（PSP △/□、N64 C↑/C↓），Z/R 为 N64 Z 键与 R 肩键（实体手柄 L2/R2 默认映射）。
    private static final String[] GBA_LABELS = {"A", "B", "L", "R", "START", "SELECT", "↑", "↓", "←", "→", "X", "Y", "Z", "R"};
    private static final int[] GBA_IDX = {
            MgbaCore.KEY_A, MgbaCore.KEY_B, MgbaCore.KEY_L, MgbaCore.KEY_R,
            MgbaCore.KEY_START, MgbaCore.KEY_SELECT, MgbaCore.KEY_UP, MgbaCore.KEY_DOWN,
            MgbaCore.KEY_LEFT, MgbaCore.KEY_RIGHT, MgbaCore.KEY_X, MgbaCore.KEY_Y,
            MgbaCore.KEY_L2, MgbaCore.KEY_R2
    };

    // 实体手柄按键回显（供浏览器「映射」页实时显示，核对“实体键 → 模拟器键”映射）
    private static volatile String sHwLast = "";
    private static volatile int sHwLastBit = 0;
    private static volatile long sHwLastAt = 0L;
    private static volatile String sHwRaw = "";
    private static volatile long sHwRawAt = 0L;
    private static volatile boolean sGameOn = false;
    public static String getHwLast() { return sHwLast; }
    public static int getHwLastBit() { return sHwLastBit; }
    public static long getHwLastAt() { return sHwLastAt; }
    public static String getHwRaw() { return sHwRaw; }
    public static long getHwRawAt() { return sHwRawAt; }
    public static boolean isGameOn() { return sGameOn; }

    /** 事件是否来自实体手柄/摇杆（部分手柄 source 不带宽 GAMEPAD 位，用按键码兜底） */
    private static boolean isPadKey(int kc, int src) {
        return (src & (InputDevice.SOURCE_GAMEPAD | InputDevice.SOURCE_JOYSTICK)) != 0
                || KeyEvent.isGamepadButton(kc);
    }

    /** 逻辑键位在屏幕/回显上的名字：PSP/PS1 用 ○ × △ □，N64 用 A/B/C↑↓←→/Z/L/R，其余用 A/B/X/Y */
    static String hwLabel(String plat, int idx) {
        boolean psp = "psp".equals(plat) || "ps1".equals(plat);
        if (psp) {
            switch (idx) {
                case 0: return "○";
                case 1: return "×";
                case 10: return "△";
                case 11: return "□";
            }
        }
        if ("n64".equals(plat)) {
            switch (idx) {
                case 0: return "A";
                case 1: return "B";
                case 2: return "L";
                case 3: return "C→";
                case 4: return "START";
                case 5: return "C←";
                case 6: return "↑";
                case 7: return "↓";
                case 8: return "←";
                case 9: return "→";
                case 10: return "C↑";
                case 11: return "C↓";
                case 12: return "Z";
                case 13: return "R";
            }
        }
        if (idx >= 0 && idx < GBA_LABELS.length) return GBA_LABELS[idx];
        return "?";
    }

    /** 实体手柄四键（右四键）默认映射：A→下/×/B，B→右/○/A，X→左/□/Y，Y→上/△/X（位置一一对应） */
    private static int defaultPadIndex(int kc, boolean fourFace) {
        switch (kc) {
            case KeyEvent.KEYCODE_BUTTON_A: return 1;
            case KeyEvent.KEYCODE_BUTTON_B: return 0;
            case KeyEvent.KEYCODE_BUTTON_X: return fourFace ? 11 : 0;
            case KeyEvent.KEYCODE_BUTTON_Y: return fourFace ? 10 : 1;
            case KeyEvent.KEYCODE_BUTTON_L1: return 2;
            case KeyEvent.KEYCODE_BUTTON_R1: return 3;
            case KeyEvent.KEYCODE_BUTTON_START: return 4;
            case KeyEvent.KEYCODE_BUTTON_SELECT: return 5;
            case KeyEvent.KEYCODE_DPAD_UP: return 6;
            case KeyEvent.KEYCODE_DPAD_DOWN: return 7;
            case KeyEvent.KEYCODE_DPAD_LEFT: return 8;
            case KeyEvent.KEYCODE_DPAD_RIGHT: return 9;
            case KeyEvent.KEYCODE_BUTTON_THUMBL: return 5;
            case KeyEvent.KEYCODE_BUTTON_THUMBR: return 4;
            default: return -1;
        }
    }

    /** 投影仪助手首页等非游戏界面前台时也采集实体手柄按键，映射页无需进游戏也能核对 */
    public static void probePadKey(Context ctx, KeyEvent ev) {
        if (ev == null || ev.getAction() != KeyEvent.ACTION_DOWN) return;
        int kc = ev.getKeyCode();
        int src = ev.getSource();
        if (!isPadKey(kc, src)) return;
        String plat = "gba";
        try {
            plat = ctx.getSharedPreferences("emu", Context.MODE_PRIVATE).getString("curPlatform", "gba");
        } catch (Throwable ignore) {}
        boolean fourFace = "psp".equals(plat) || "ps1".equals(plat) || "n64".equals(plat);
        int idx = defaultPadIndex(kc, fourFace);
        long now = System.currentTimeMillis();
        String mapped = idx >= 0 ? hwLabel(plat, idx) : "未映射";
        sHwRaw = keyName(kc) + "(kc=" + kc + ",src=0x" + Integer.toHexString(src) + ") → " + mapped;
        sHwRawAt = now;
        sHwLast = keyName(kc) + " → " + mapped;
        sHwLastBit = (idx >= 0 && idx < GBA_IDX.length) ? MgbaCore.key(GBA_IDX[idx]) : 0;
        sHwLastAt = now;
    }

    private SurfaceView glView;
    private EmuRenderer renderer;
    private String romPath, savePath, baseName, curPlatform = "gba";
    private int keys = 0;
    private final Handler handler = new Handler();
    private SharedPreferences prefs;
    private InputManager inputManager;

    private FrameLayout overlay;
    private LinearLayout sideBar;
    private FrameLayout panelHost;
    private View padLayer;
    private boolean showPad = true;  // 投影仪屏幕虚拟键：默认显示（截图配置）
    private boolean padForceShow = false; // 连手柄时手动强制显示虚拟键（默认不强制）
    private int currentPanel = -1;
    private TextView[] sideBtns;

    private SparseIntArray keyMap = new SparseIntArray(); // android keycode -> index into GBA_LABELS
    private int capturingGba = -1;
    // 回溯默认关闭：持续记录会拖慢投影仪渲染，进游戏后由用户按需开启
    private boolean rewindOn = false;

    // 按键测试模式
    private boolean testMode = false;
    private int testedIdx = -1;          // 当前按下的 GBA 键索引（高亮）
    private String testedKeyName = "";   // 当前按下的物理键名
    private final Handler testRefresh = new Handler();

    // 虚拟按键可调：透明度 / 大小 / 位置偏移
    private static final String PAD_ALPHA = "padAlpha";
    private static final String PAD_SCALE = "padScale";
    private static final String PAD_OFFSET = "padOffset";

    private Runnable autoSaveTask;
    private InputManager.InputDeviceListener deviceListener;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 模拟器运行期间保持屏幕常亮，防止投影仪因息屏/超时自动关机
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        sGameOn = false;
        romPath = getIntent().getStringExtra("rom");
        if (romPath == null || !new File(romPath).isFile()) {
            Toast.makeText(this, "游戏文件不存在", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        baseName = new File(romPath).getName();
        baseName = baseName.substring(0, baseName.lastIndexOf('.'));
        File romFile = new File(romPath);
        savePath = new File(romFile.getParentFile(), baseName + ".sav").getAbsolutePath();
        // ZIP 压缩包：识别包内 ROM（n64/z64/v64、iso/cso/pbp、chd、gba 等单文件格式），
        // 解压到应用缓存后再把解压路径交给核心；存档/即时存档仍按 zip 原名定位。
        String runRomPath = romPath;
        if (RomZip.isZip(romPath)) {
            File ex = RomZip.resolve(this, romFile);
            if (ex == null) {
                Toast.makeText(this, "压缩包内没有可运行的游戏 ROM（支持 zip 里的 .n64/.z64/.v64/.iso/.cso/.pbp/.chd/.gba 等单文件 ROM）",
                        Toast.LENGTH_LONG).show();
                finish();
                return;
            }
            runRomPath = ex.getAbsolutePath();
        }
        final String platKey = platformOf(romPath);
        prefs = getSharedPreferences("emu", MODE_PRIVATE);
        inputManager = (InputManager) getSystemService(INPUT_SERVICE);

        // PSP/PS1/N64 games run on libretro cores. Prepare a writable system
        // dir (assets) and save dir before init so the native bridge can dlopen
        // the right core from the native lib dir.
        if (!"gba".equals(platKey)) {
            File pspRoot = new File(getExternalFilesDir(null), "ppsspp");
            copyPspAssets();
            String libDir = getApplicationInfo().nativeLibraryDir;
            MgbaCore.nativeSetDirs(pspRoot.getAbsolutePath(),
                    new File(pspRoot, "save").getAbsolutePath(), libDir);
            // 重平台禁止单轮追帧雪崩；PSP 默认走「流畅」档（自动跳帧），
            // 让投影仪弱 CPU 下游戏保持实时速度与操作响应。
            EmuRenderer.setMaxCatchUp(1);
            // PSP 软光栅本身极耗 CPU，把手机预览画面推流降到 20fps，
            // 减少渲染线程 int[] 拷贝与 PNG 编码对主循环的抢占。
            EmuRenderer.setPublishInterval(50);
            FrameCache.setTargetFps(20);
            if ("psp".equals(platKey)) {
                MgbaCore.nativeSetPerfMode(prefs.getInt("pspPerf", 0));
                // 默认启用 Mali/Adreno 等 GPU 的 GLES 硬件渲染；EGL 不可用时自动降级软件。
                boolean hwOn = prefs.getBoolean("pspHw", true);
                MgbaCore.nativeSetHwRender(hwOn ? 1 : 0);
                // GPU 直出：EGL 绑定 SurfaceView 窗口直接上屏，零 CPU 回读（彻底解决回读崩溃与卡顿）
                EmuRenderer.setDirectHw(hwOn);
                EmuRenderer.setDirectGba(false);
                EmuRenderer.setDirectPost(false);
                if (hwOn) FrameCache.setTargetFps(6); // 直出模式：仅手机手柄页打开时按 ~8fps 推预览
            } else if ("n64".equals(platKey)) {
                // N64：mupen64plus-next 核心 + GLideN64 直接在 GPU 上渲染到桥接层提供的离屏 FBO，
                // 帧边界由桥 blit 到窗口默认帧缓冲并 eglSwapBuffers 上屏（与 PSP 同走直出通道：
                // setDirectGba(false) 表示上屏在核心 runFrame 内完成，nativePresent 只报告直出状态）。
                // 全程 GPU，零 CPU 整帧拷贝；EGL 不可用时核心无法渲染，进入前会给出明确报错。
                MgbaCore.nativeSetN64Cpu(prefs.getBoolean("n64Dynarec", true));
                MgbaCore.nativeSetN64Threaded(prefs.getBoolean("n64Threaded", false));
                MgbaCore.nativeSetN64LowRes(prefs.getBoolean("n64LowRes", false));
                EmuRenderer.setDirectHw(true);
                EmuRenderer.setDirectGba(false);
                // N64 的缩放/旋转/清晰度增强/CRT 由桥的 blit 着色器完成（预览回读已是最终画面）
                EmuRenderer.setDirectPost(true);
                FrameCache.setTargetFps(6); // 直出模式：仅手机手柄页打开时按 ~6fps 推预览
            } else {
                // PS1：libretro 软件渲染 + Canvas
                EmuRenderer.setDirectHw(false);
                EmuRenderer.setDirectGba(false);
                EmuRenderer.setDirectPost(false);
            }
        } else {
            EmuRenderer.setMaxCatchUp(4);
            EmuRenderer.setPublishInterval(16);
            // GBA/GB：mGBA 出帧后由 GLES 纹理直出（EGL 窗口上屏 + 着色器缩放/锐化/扫描线），
            // 省掉 lockCanvas 软件拉伸与逐像素 Java 后处理；EGL 不可用时自动回退 Canvas。
            boolean gbaHw = prefs.getBoolean("gbaHw", true);
            EmuRenderer.setDirectHw(gbaHw);
            EmuRenderer.setDirectGba(gbaHw);
            EmuRenderer.setDirectPost(false);
            FrameCache.setTargetFps(gbaHw ? 6 : 60);
        }

        if (!MgbaCore.nativeInit(runRomPath, savePath)) {
            String reason = "无法加载游戏（格式不支持或文件损坏）";
            try {
                String detail = MgbaCore.nativeLastError();
                if (detail != null && !detail.trim().isEmpty()) reason = detail;
            } catch (Throwable ignored) {}
            Toast.makeText(this, reason, Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        sGameOn = true;
        // 记录当前游戏 baseName，供手机端 HTTP 存档/读档 API 定位存档文件
        curPlatform = platKey;
        prefs.edit().putString("curBase", baseName).putString("curPlatform", curPlatform).apply();

        loadSettings();
        buildUi();

        // 自动读档：PSP 用游戏内记忆棒存档（libretro 即时读档在硬件直出下必崩），
        // N64 整机即时状态约 17MB，序列化/反序列化要数秒，跳过自动即时存档/读档
        if (!"psp".equals(curPlatform) && !"n64".equals(curPlatform)
                && prefs.getBoolean("autosave", true)
                && new File(autoStatePath()).exists()) {
            final String autoPath = autoStatePath();
            // 渲染线程在 surfaceCreated 后才启动，等核心预热若干帧（boot 完成）后再读档
            EmuRenderer.postAutoLoad(autoPath);
            Toast.makeText(this, "已自动读取上次进度", Toast.LENGTH_SHORT).show();
        }
        scheduleAutoSave();
        registerDeviceListener();
    }

    /** 监听手柄热插拔：插上物理手柄自动隐藏虚拟键，拔掉后恢复 */
    private void registerDeviceListener() {
        if (inputManager == null) return;
        deviceListener = new InputManager.InputDeviceListener() {
            @Override public void onInputDeviceAdded(int deviceId) { applyPadVisibility(); }
            @Override public void onInputDeviceRemoved(int deviceId) { applyPadVisibility(); }
            @Override public void onInputDeviceChanged(int deviceId) { applyPadVisibility(); }
        };
        inputManager.registerInputDeviceListener(deviceListener, handler);
    }

    private boolean isLibretroRom(String path) {
        if (path == null) return false;
        String p = path.toLowerCase();
        if (p.endsWith(".zip")) {
            // zip：包内是 N64/PSP/PS1 ROM 走 libretro，包内是 GBA/GB/GBC 走 mGBA
            return !"gba".equals(platformOf(path));
        }
        return p.endsWith(".iso") || p.endsWith(".cso") || p.endsWith(".zso")
                || p.endsWith(".pbp") || p.endsWith(".elf") || p.endsWith(".prx")
                || p.endsWith(".bin") || p.endsWith(".cue") || p.endsWith(".chd")
                || p.endsWith(".ccd") || p.endsWith(".img") || p.endsWith(".toc")
                || p.endsWith(".m3u") || p.endsWith(".n64") || p.endsWith(".z64")
                || p.endsWith(".v64");
    }

    /** 平台标识，供 Web UI 显示标签与触摸控制。 */
    private String platformOf(String path) {
        if (path == null) return "gba";
        String p = path.toLowerCase();
        if (p.endsWith(".zip")) {
            // 打开压缩包看里面的 ROM 扩展名决定平台，识别不了按 GBA 处理
            String zp = RomZip.platformOfZip(path);
            return zp != null ? zp : "gba";
        }
        if (p.endsWith(".n64") || p.endsWith(".z64") || p.endsWith(".v64")) return "n64";
        if (p.endsWith(".iso") || p.endsWith(".cso") || p.endsWith(".zso") || p.endsWith(".pbp")
                || p.endsWith(".elf") || p.endsWith(".prx")) return "psp";
        if (p.endsWith(".bin") || p.endsWith(".cue") || p.endsWith(".chd") || p.endsWith(".ccd")
                || p.endsWith(".img") || p.endsWith(".toc") || p.endsWith(".m3u")) return "ps1";
        return "gba";
    }

    /** Copy PPSSPP system assets (compat.ini/fonts) from APK to writable dir once. */
    private void copyPspAssets() {
        File root = new File(getExternalFilesDir(null), "ppsspp");
        File marker = new File(root, ".assets_ready");
        if (marker.exists()) return;
        try {
            copyAssetFolder("ppsspp", root);
            new File(root, "save").mkdirs();
            marker.createNewFile();
        } catch (Exception e) {
            android.util.Log.e("EmulatorActivity", "copyPspAssets failed", e);
        }
    }

    private void copyAssetFolder(String from, File to) throws IOException {
        String[] children = getAssets().list(from);
        if (children == null || children.length == 0) {
            // leaf file
            InputStream in = getAssets().open(from);
            OutputStream out = new FileOutputStream(to);
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            out.close();
            return;
        }
        if (!to.exists() && !to.mkdirs()) return;
        for (String c : children) copyAssetFolder(from + "/" + c, new File(to, c));
    }

    // ---------- settings persistence ----------
    private void loadSettings() {
        // 一次性默认配置：覆盖旧版本遗留值，保证新装即为截图这套配置 + 60fps
        if (!prefs.getBoolean("defaults_v40", false)) {
            prefs.edit()
                    .putBoolean("showPad", true)     // 投影仪屏幕虚拟键：显示
                    .putInt(PAD_ALPHA, 100)          // 不透明
                    .putInt(PAD_SCALE, 100)          // 标准
                    .putInt(PAD_OFFSET, 0)           // 底部
                    .putInt("filter", EmuRenderer.FILTER_SHARP) // 清晰像素
                    .putInt("sharp", 2)              // 颗粒感：中
                    .putInt("speed", 1)              // 加速：1x
                    .putInt("fps", 60)               // 推流帧率：60
                    .putBoolean("defaults_v40", true)
                    .apply();
            FrameCache.setTargetFps(60);
        }
        showPad = prefs.getBoolean("showPad", true);
        keyMap = new SparseIntArray();
        // 实体手柄右四键（Xbox 布局）按位置对应：A(下)->B/×，B(右)->A/○，X(左)->Y/□，Y(上)->X/△
        // GBA 只有两键，X/Y 继续兼容映射到 A/B
        boolean fourFace = "psp".equals(curPlatform) || "ps1".equals(curPlatform) || "n64".equals(curPlatform);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_A, 1);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_B, 0);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_X, fourFace ? 11 : 0);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_Y, fourFace ? 10 : 1);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_L1, 2);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_R1, 3);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_START, 4);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_SELECT, 5);
        keyMap.put(KeyEvent.KEYCODE_DPAD_UP, 6);
        keyMap.put(KeyEvent.KEYCODE_DPAD_DOWN, 7);
        keyMap.put(KeyEvent.KEYCODE_DPAD_LEFT, 8);
        keyMap.put(KeyEvent.KEYCODE_DPAD_RIGHT, 9);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_THUMBL, 5);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_THUMBR, 4);
        keyMap.put(KeyEvent.KEYCODE_BUTTON_L2, 12);   // N64 Z 键
        keyMap.put(KeyEvent.KEYCODE_BUTTON_R2, 13);   // N64 R 肩键
        keyMap.put(KeyEvent.KEYCODE_Z, 1);          // keyboard fallbacks
        keyMap.put(KeyEvent.KEYCODE_X, 0);
        keyMap.put(KeyEvent.KEYCODE_ENTER, 4);
        // 投影仪遥控器常用键：OK/确认键当 A，菜单键当 B， RETURN 当 START
        keyMap.put(KeyEvent.KEYCODE_DPAD_CENTER, 0); // 遥控器 OK -> GBA A
        keyMap.put(KeyEvent.KEYCODE_MENU, 1);        // 遥控器菜单 -> GBA B
        keyMap.put(KeyEvent.KEYCODE_SPACE, 0);       // 空格 -> GBA A
        keyMap.put(KeyEvent.KEYCODE_K, 0);           // K -> GBA A
        keyMap.put(KeyEvent.KEYCODE_J, 1);           // J -> GBA B
        keyMap.put(KeyEvent.KEYCODE_1, 0);           // 数字 1 -> GBA A
        keyMap.put(KeyEvent.KEYCODE_2, 1);           // 数字 2 -> GBA B
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            if (e.getKey().startsWith("km_")) {
                try {
                    int kc = Integer.parseInt(e.getKey().substring(3));
                    keyMap.put(kc, (Integer) e.getValue());
                } catch (Exception ignored) { }
            }
        }
        // v7.24 迁移：旧版把实体 X/Y 固定映射成 A/B，PSP/PS1/N64 的 △/□（或 C↑/C↓）永远按不到。
        // 仅在保存值仍是旧默认值时替换，保留用户自己改绑的键。
        if (fourFace && prefs.getInt("kmver", 1) < 2) {
            if (keyMap.get(KeyEvent.KEYCODE_BUTTON_X, -1) == 0) keyMap.put(KeyEvent.KEYCODE_BUTTON_X, 11);
            if (keyMap.get(KeyEvent.KEYCODE_BUTTON_Y, -1) == 1) keyMap.put(KeyEvent.KEYCODE_BUTTON_Y, 10);
            prefs.edit().putInt("kmver", 2).apply();
        }
    }

    private void saveKeyMap() {
        SharedPreferences.Editor ed = prefs.edit();
        for (Map.Entry<String, ?> e : prefs.getAll().entrySet()) {
            if (e.getKey().startsWith("km_")) ed.remove(e.getKey());
        }
        for (int i = 0; i < keyMap.size(); i++) {
            ed.putInt("km_" + keyMap.keyAt(i), keyMap.valueAt(i));
        }
        ed.apply();
    }

    // ---------- UI construction ----------
    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        glView = new SurfaceView(this);
        renderer = new EmuRenderer(glView);
        root.addView(glView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlay = new FrameLayout(this);
        overlay.setClickable(false);
        root.addView(overlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        overlay.addView(buildTopBar(), topLp());
        padLayer = buildPadLayer();
        overlay.addView(padLayer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        applyPadVisibility();

        sideBar = buildSideBar();
        root.addView(sideBar, sideBarLp());
        // 投影仪端不再显示左侧工具列；设置入口改到顶栏标题点击
        sideBar.setVisibility(View.GONE);

        panelHost = new FrameLayout(this);
        panelHost.setVisibility(View.GONE);
        root.addView(panelHost, panelHostLp());

        setContentView(root);
        renderer.startAudio();

        // apply saved filter / speed / sharp / crt / rotation
        EmuRenderer.setFilterGlobal(prefs.getInt("filter", EmuRenderer.FILTER_SHARP));
        EmuRenderer.setSpeedGlobal(prefs.getInt("speed", 1));
        EmuRenderer.setSharpGlobal(prefs.getInt("sharp", 2));
        EmuRenderer.setCrtGlobal(prefs.getInt("crt", 0));
        EmuRenderer.setRotationGlobal(prefs.getInt("rotation", 0));
        EmuRenderer.attach(renderer);
    }

    private FrameLayout.LayoutParams topLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        return lp;
    }

    private View buildTopBar() {
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setBackgroundColor(0x99000000);
        top.setPadding(dp(12), dp(8), dp(12), dp(8));
        TextView title = new TextView(this);
        title.setText("🎮 " + baseName);
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        // 左侧工具列已隐藏，点击标题栏呼出设置面板作为入口
        top.setOnClickListener(v -> showPanel(0));
        TextView hint = new TextView(this);
        hint.setText("点标题栏设置");
        hint.setTextColor(0xFFBBBBCC);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        top.addView(title);
        top.addView(hint);
        return top;
    }

    private View buildPadLayer() {
        FrameLayout layer = new FrameLayout(this);
        layer.setClickable(false);
        layer.setAlpha(readPadAlpha());

        int off = prefs.getInt(PAD_OFFSET, 0); // 底部键上移量，肩键下移量

        // 虚拟摇杆：按下拖动控制方向，松手自动回中。替代原十字键。
        int joySize = (int) (dp(150) * readPadScale());
        FrameLayout.LayoutParams padLp = new FrameLayout.LayoutParams(joySize, joySize);
        padLp.gravity = Gravity.BOTTOM | Gravity.START;
        padLp.setMargins(dp(16), dp(16), dp(16), dp(16) + off);
        padLp.bottomMargin = dp(16) + off;
        layer.addView(makeJoystick(joySize), padLp);

        FrameLayout.LayoutParams abLp = padLp(Gravity.BOTTOM | Gravity.END);
        abLp.bottomMargin = dp(16) + off;
        layer.addView(makeAB(), abLp);

        // 肩键移到屏幕下方可达区（L 左下方向键之上、R 右下 AB 之上），
        // 不再放到画面上方——那里手指够不到。
        boolean hasFace4 = "n64".equals(curPlatform) || "psp".equals(curPlatform) || "ps1".equals(curPlatform);
        int shoulderBottom = dp(16) + off + dp(hasFace4 ? 226 : 170);
        FrameLayout.LayoutParams lLp = padLp(Gravity.BOTTOM | Gravity.START, dp(16));
        lLp.bottomMargin = shoulderBottom;
        layer.addView(keyBtn("L", MgbaCore.KEY_L, 44), lLp);

        FrameLayout.LayoutParams rLp = padLp(Gravity.BOTTOM | Gravity.END, dp(16));
        rLp.bottomMargin = shoulderBottom;
        layer.addView(keyBtn("n64".equals(curPlatform) ? "C→" : "R", MgbaCore.KEY_R, 44), rLp);
        return layer;
    }

    private float readPadAlpha() {
        int a = prefs.getInt(PAD_ALPHA, 100); // 百分比
        return a / 100f;
    }

    private float readPadScale() {
        return prefs.getInt(PAD_SCALE, 100) / 100f; // 百分比
    }

    private FrameLayout.LayoutParams padLp(int gravity) { return padLp(gravity, dp(16)); }
    private FrameLayout.LayoutParams padLp(int gravity, int margin) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = gravity;
        lp.setMargins(margin, margin, margin, margin);
        return lp;
    }

    /** 虚拟摇杆：触摸拖动，按偏移方向置位 GBA 方向键；松手回中并清除。 */
    private View makeJoystick(final int size) {
        return new View(this) {
            private final Paint basePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint knobPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private float knobX = 0f, knobY = 0f; // 摇杆头相对圆心偏移(px)
            private boolean dragging = false;
            // 正确的 mGBA 方向位
            private final int BIT_UP = MgbaCore.key(MgbaCore.KEY_UP);      // 1<<6
            private final int BIT_DOWN = MgbaCore.key(MgbaCore.KEY_DOWN);  // 1<<7
            private final int BIT_LEFT = MgbaCore.key(MgbaCore.KEY_LEFT);  // 1<<5
            private final int BIT_RIGHT = MgbaCore.key(MgbaCore.KEY_RIGHT);// 1<<4
            private final int DIR_MASK = BIT_UP | BIT_DOWN | BIT_LEFT | BIT_RIGHT;

            {
                basePaint.setColor(0x4DFFFFFF);
                basePaint.setStyle(Paint.Style.STROKE);
                basePaint.setStrokeWidth(dp(2));
                knobPaint.setColor(0xB3FFFFFF);
                knobPaint.setStyle(Paint.Style.FILL);
                setOnTouchListener((v, ev) -> {
                    float cx = size / 2f, cy = size / 2f;
                    float maxR = size * 0.34f; // 摇杆头最大移动半径
                    switch (ev.getAction()) {
                        case MotionEvent.ACTION_DOWN:
                        case MotionEvent.ACTION_MOVE: {
                            dragging = true;
                            float dx = ev.getX() - cx, dy = ev.getY() - cy;
                            float dist = (float) Math.sqrt(dx * dx + dy * dy);
                            if (dist > maxR) { dx = dx / dist * maxR; dy = dy / dist * maxR; }
                            knobX = dx; knobY = dy;
                            int dirs = 0;
                            float dead = maxR * 0.35f; // 死区，轻碰不误触
                            if (dy < -dead) dirs |= BIT_UP;
                            if (dy > dead) dirs |= BIT_DOWN;
                            if (dx < -dead) dirs |= BIT_LEFT;
                            if (dx > dead) dirs |= BIT_RIGHT;
                            keys = (keys & ~DIR_MASK) | dirs;
                            MgbaCore.nativeSetKeys(keys);
                            invalidate();
                            return true;
                        }
                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL:
                            dragging = false;
                            knobX = 0f; knobY = 0f;
                            keys &= ~DIR_MASK;
                            MgbaCore.nativeSetKeys(keys);
                            invalidate();
                            return true;
                    }
                    return true;
                });
            }

            @Override
            protected void onDraw(Canvas c) {
                float cx = getWidth() / 2f, cy = getHeight() / 2f;
                float r = size * 0.44f;
                c.drawCircle(cx, cy, r, basePaint);              // 底盘圆环
                c.drawCircle(cx, cy, size * 0.06f, basePaint);   // 中心标记
                c.drawCircle(cx + knobX, cy + knobY, size * 0.17f, knobPaint); // 摇杆头
            }
        };
    }

    private View makeAB() {
        LinearLayout ab = new LinearLayout(this);
        ab.setOrientation(LinearLayout.VERTICAL);
        ab.setClickable(false);
        float sc = readPadScale();
        boolean n64 = "n64".equals(curPlatform);
        boolean pspish = "psp".equals(curPlatform) || "ps1".equals(curPlatform);
        if (pspish) {
            // PSP/PS1 标准菱形四键：上△(X) 右○(A) 下×(B) 左□(Y)，四键等大 + PSP 经典配色
            // 与 libretro 映射一致：A=○(Circle) B=×(Cross) X=△(Triangle) Y=□(Square)
            int sz = (int) (dp(56) * sc);
            FrameLayout diamond = new FrameLayout(this);
            diamond.setClickable(false);
            diamond.addView(faceBtn("△", MgbaCore.KEY_X, 0xFF7EE787), framePos(sz, sz, 0));
            diamond.addView(faceBtn("○", MgbaCore.KEY_A, 0xFFFF8A8A), framePos(sz, sz * 2, sz));
            diamond.addView(faceBtn("×", MgbaCore.KEY_B, 0xFF79C0FF), framePos(sz, sz, sz * 2));
            diamond.addView(faceBtn("□", MgbaCore.KEY_Y, 0xFFF9A8D4), framePos(sz, 0, sz));
            ab.addView(diamond, new LinearLayout.LayoutParams(sz * 3, sz * 3));
        } else if (n64) {
            // N64 四键等大 2x2：上排 C↑ / C↓，下排 B / A
            int sz = (int) (dp(56) * sc);
            LinearLayout r0 = new LinearLayout(this);
            r0.setGravity(Gravity.CENTER_HORIZONTAL);
            r0.addView(keyBtn("C↑", MgbaCore.KEY_X, 56), new LinearLayout.LayoutParams(sz, sz));
            r0.addView(keyBtn("C↓", MgbaCore.KEY_Y, 56), new LinearLayout.LayoutParams(sz, sz));
            LinearLayout r1 = new LinearLayout(this);
            r1.addView(keyBtn("B", MgbaCore.KEY_B, 56), new LinearLayout.LayoutParams(sz, sz));
            r1.addView(keyBtn("A", MgbaCore.KEY_A, 56), new LinearLayout.LayoutParams(sz, sz));
            ab.addView(r0); ab.addView(r1);
        } else {
            // GBA 只有 A/B，保持原样
            LinearLayout r1 = new LinearLayout(this);
            r1.addView(keyBtn("B", MgbaCore.KEY_B, 62), new LinearLayout.LayoutParams((int)(dp(62)*sc), (int)(dp(62)*sc)));
            r1.addView(keyBtn("A", MgbaCore.KEY_A, 62), new LinearLayout.LayoutParams((int)(dp(62)*sc), (int)(dp(62)*sc)));
            ab.addView(r1);
        }
        LinearLayout r2 = new LinearLayout(this);
        if (n64) {
            // N64：C← / Z / START 一键一排（Z 为 N64 核心的 L2 位）
            r2.addView(keyBtn("C←", MgbaCore.KEY_SELECT, 48), new LinearLayout.LayoutParams((int)(dp(48)*sc), (int)(dp(48)*sc)));
            r2.addView(keyBtn("Z", MgbaCore.KEY_L2, 48), new LinearLayout.LayoutParams((int)(dp(48)*sc), (int)(dp(48)*sc)));
            r2.addView(keyBtn("START", MgbaCore.KEY_START, 56), new LinearLayout.LayoutParams((int)(dp(56)*sc), (int)(dp(56)*sc)));
        } else {
            r2.addView(keyBtn("SEL", MgbaCore.KEY_SELECT, 48), new LinearLayout.LayoutParams((int)(dp(48)*sc), (int)(dp(48)*sc)));
            r2.addView(keyBtn("START", MgbaCore.KEY_START, 56), new LinearLayout.LayoutParams((int)(dp(56)*sc), (int)(dp(56)*sc)));
        }
        ab.addView(r2);
        return ab;
    }

    private FrameLayout.LayoutParams framePos(int size, int left, int top) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size, Gravity.TOP | Gravity.LEFT);
        lp.leftMargin = left;
        lp.topMargin = top;
        return lp;
    }

    private TextView faceBtn(String label, int keyIndex, int textColor) {
        TextView b = keyBtn(label, keyIndex, 56);
        b.setTextColor(textColor);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22 * readPadScale());
        GradientDrawable gd = new GradientDrawable();
        gd.setShape(GradientDrawable.OVAL);
        gd.setColor(0x77000000);
        gd.setStroke(Math.max(1, (int) dp(1)), 0x99000000);
        b.setBackground(gd);
        return b;
    }

    private View makeShoulders() {
        LinearLayout sh = new LinearLayout(this);
        sh.setOrientation(LinearLayout.HORIZONTAL);
        sh.setClickable(false);
        sh.addView(keyBtn("L", MgbaCore.KEY_L, 44));
        sh.addView(keyBtn("R", MgbaCore.KEY_R, 44));
        return sh;
    }

    private TextView keyBtn(String label, int keyIndex, int sizeDp) {
        TextView b = new TextView(this);
        float scale = readPadScale();
        int size = (int) (dp(sizeDp) * scale);
        b.setText(label);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, (keyIndex < 0 ? 12 : 16) * scale);
        b.setTypeface(null, Typeface.BOLD);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundColor(keyIndex < 0 ? Color.TRANSPARENT : 0x66000000);
        // 不在这里 setLayoutParams：调用方（如十字键 FrameLayout）会传入带 gravity 的
        // LayoutParams 精确定位；这里若覆盖会丢失 gravity，导致按键堆到左上角、点击错位。
        if (keyIndex >= 0) {
            final int bit = MgbaCore.key(keyIndex);
            b.setOnTouchListener((v, ev) -> {
                switch (ev.getAction()) {
                    case MotionEvent.ACTION_DOWN: keys |= bit; break;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL: keys &= ~bit; break;
                }
                MgbaCore.nativeSetKeys(keys);
                return true;
            });
        }
        return b;
    }

    // ---------- side bar ----------
    private LinearLayout buildSideBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.VERTICAL);
        bar.setBackgroundColor(0xDDFFFFFF);
        bar.setPadding(dp(6), dp(10), dp(6), dp(10));
        String[] icons = {"🎮", "💾", "✨", "⚡", "🛠", "✕"};
        sideBtns = new TextView[icons.length];
        for (int i = 0; i < icons.length; i++) {
            TextView b = new TextView(this);
            b.setText(icons[i]);
            b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
            b.setGravity(Gravity.CENTER);
            b.setTextColor(Color.parseColor("#2A2B36"));
            b.setBackground(roundBg(0x00000000, 12));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(46), dp(46));
            lp.bottomMargin = dp(8);
            b.setLayoutParams(lp);
            final int idx = i;
            b.setOnClickListener(v -> {
                if (idx == 5) { closePanel(); return; }
                showPanel(idx);
            });
            sideBtns[i] = b;
            bar.addView(b);
        }
        return bar;
    }

    private FrameLayout.LayoutParams sideBarLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
        lp.setMargins(dp(8), 0, 0, 0);
        return lp;
    }

    private FrameLayout.LayoutParams panelHostLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_VERTICAL;
        lp.setMargins(dp(66), 0, dp(12), 0);
        return lp;
    }

    /** 投影仪虚拟键显示：连上物理手柄时自动隐藏；否则按开关与面板状态显示 */
    private void applyPadVisibility() {
        if (padLayer == null) return;
        boolean gamepad = !detectGamepads().isEmpty();
        boolean visible = showPad && (!gamepad || padForceShow);
        padLayer.setVisibility((visible && currentPanel == -1) ? View.VISIBLE : View.GONE);
    }

    private void showPanel(int type) {
        currentPanel = (currentPanel == type) ? -1 : type;
        applyPanelState();
    }

    /** 面板内 Tab 点击：强制切换到指定面板（不 toggle） */
    private void showPanelForce(int type) {
        currentPanel = type;
        applyPanelState();
    }

    private void applyPanelState() {
        panelHost.removeAllViews();
        for (int i = 0; i < sideBtns.length; i++) {
            if (i == 5) continue;
            sideBtns[i].setBackground(roundBg(currentPanel == i ? 0xFF2A2B36 : 0x00000000, 12));
            sideBtns[i].setTextColor(currentPanel == i ? Color.WHITE : Color.parseColor("#2A2B36"));
        }
        if (currentPanel == -1) {
            panelHost.setVisibility(View.GONE);
            applyPadVisibility();
            return;
        }
        panelHost.setVisibility(View.VISIBLE);
        padLayer.setVisibility(View.GONE);
        panelHost.addView(buildPanel(currentPanel));
    }

    private void closePanel() {
        currentPanel = -1;
        panelHost.setVisibility(View.GONE);
        panelHost.removeAllViews();
        applyPadVisibility();
        for (int i = 0; i < sideBtns.length; i++) {
            if (i == 5) continue;
            sideBtns[i].setBackground(roundBg(0x00000000, 12));
            sideBtns[i].setTextColor(Color.parseColor("#2A2B36"));
        }
    }

    private void refreshPanel() {
        if (currentPanel >= 0) {
            panelHost.removeAllViews();
            panelHost.addView(buildPanel(currentPanel));
        }
    }

    // ---------- panels ----------
    private View buildPanel(int type) {
        int cardW = Math.min(dp(560), getResources().getDisplayMetrics().widthPixels - dp(96));
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(0xFFF2F1F6);
        card.setLayoutParams(new FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT));
        card.setPadding(dp(18), dp(16), dp(18), dp(16));

        TextView head = new TextView(this);
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        head.setTextColor(Color.parseColor("#1F2029"));
        head.setTypeface(null, Typeface.BOLD);
        head.setPadding(0, 0, 0, dp(10));
        card.addView(head);

        // 面板内分类 Tab：侧边栏已隐藏，用户点标题栏进来后靠这排切换各设置面板
        String[] tabLabels = {"🎮 手柄", "💾 存档", "✨ 画面", "⚡ 速度", "🛠 工具"};
        LinearLayout tabs = new LinearLayout(this);
        tabs.setOrientation(LinearLayout.HORIZONTAL);
        tabs.setPadding(0, 0, 0, dp(10));
        for (int ti = 0; ti < tabLabels.length; ti++) {
            final int tp = ti;
            TextView tab = new TextView(this);
            tab.setText(tabLabels[ti]);
            tab.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            tab.setGravity(Gravity.CENTER);
            tab.setPadding(dp(8), dp(7), dp(8), dp(7));
            tab.setTextColor(type == tp ? Color.WHITE : Color.parseColor("#5A5B68"));
            tab.setBackground(roundBg(type == tp ? 0xFF4F46E5 : 0xFFE4E4EC, 10));
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (ti > 0) tlp.leftMargin = dp(4);
            tab.setLayoutParams(tlp);
            tab.setOnClickListener(v -> {
                if (currentPanel != tp) showPanelForce(tp);
            });
            tabs.addView(tab);
        }
        card.addView(tabs);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        card.addView(body, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        switch (type) {
            case PANEL_PAD: head.setText("🎮 外接手柄"); buildPadPanel(body); break;
            case PANEL_SAVE: head.setText("💾 存档"); buildSavePanel(body); break;
            case PANEL_FILTER: head.setText("✨ 画面 · 清晰度"); buildFilterPanel(body); break;
            case PANEL_SPEED: head.setText("⚡ 游戏加速"); buildSpeedPanel(body); break;
            case PANEL_TOOL: head.setText("🛠 工具箱"); buildToolPanel(body); break;
        }
        return card;
    }

    private void buildPadPanel(LinearLayout body) {
        String devs = detectGamepads();
        // status row + connect button
        LinearLayout stRow = new LinearLayout(this);
        stRow.setOrientation(LinearLayout.HORIZONTAL);
        stRow.setGravity(Gravity.CENTER_VERTICAL);
        stRow.setBackgroundColor(0xFFFFFFFF);
        stRow.setPadding(dp(12), dp(8), dp(8), dp(8));
        TextView st = new TextView(this);
        st.setText(devs.isEmpty() ? "未连接手柄" : "已连接：" + devs);
        st.setTextColor(devs.isEmpty() ? Color.parseColor("#9A8B3A") : Color.parseColor("#2E7D4F"));
        st.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        st.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView conn = new TextView(this);
        conn.setText("连接");
        conn.setTextColor(Color.WHITE);
        conn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        conn.setBackground(roundBg(0xFF4F46E5, 10));
        conn.setPadding(dp(14), dp(7), dp(14), dp(7));
        conn.setOnClickListener(v -> refreshPanel());
        stRow.addView(st);
        stRow.addView(conn);
        body.addView(stRow, wrapMatch());

        // 投影仪屏幕虚拟键开关：连上物理手柄时自动隐藏，无需手动操作
        final boolean gamepadConnected = !devs.isEmpty();
        LinearLayout padToggleRow = new LinearLayout(this);
        padToggleRow.setOrientation(LinearLayout.HORIZONTAL);
        padToggleRow.setGravity(Gravity.CENTER_VERTICAL);
        padToggleRow.setBackgroundColor(0xFFFFFFFF);
        padToggleRow.setPadding(dp(12), dp(6), dp(8), dp(6));
        TextView padToggleLabel = new TextView(this);
        padToggleLabel.setText("投影仪屏幕虚拟键");
        padToggleLabel.setTextColor(Color.parseColor("#33354A"));
        padToggleLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        padToggleLabel.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView padToggle = new TextView(this);
        Runnable refreshToggle = () -> {
            boolean visible = showPad && (!gamepadConnected || padForceShow);
            padToggle.setText(visible ? "已显示" : (gamepadConnected ? "手柄已连·自动隐藏" : "已隐藏"));
            padToggle.setBackground(roundBg(visible ? 0xFF2E7D4F : 0xFF8A8B98, 10));
        };
        refreshToggle.run();
        padToggle.setTextColor(Color.WHITE);
        padToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        padToggle.setPadding(dp(12), dp(6), dp(12), dp(6));
        padToggle.setOnClickListener(v -> {
            if (gamepadConnected) {
                // 手柄已连时，点击可在「强制显示」与「自动隐藏」间切换
                padForceShow = !padForceShow;
            } else {
                showPad = !showPad;
                prefs.edit().putBoolean("showPad", showPad).apply();
            }
            refreshToggle.run();
            applyPadVisibility();
        });
        padToggleRow.addView(padToggleLabel);
        padToggleRow.addView(padToggle);
        body.addView(padToggleRow, wrapMatch(dp(6)));

        TextView tip = new TextView(this);
        tip.setText(capturingGba >= 0
                ? "请按手柄上的键完成绑定（再点同一键取消）"
                : "点手柄上的键位可重新绑定");
        tip.setTextColor(Color.parseColor("#8A8B98"));
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        tip.setPadding(0, dp(10), 0, dp(6));
        body.addView(tip);

        // 按键测试开关 + 实时结果
        LinearLayout testRow = new LinearLayout(this);
        testRow.setOrientation(LinearLayout.HORIZONTAL);
        testRow.setGravity(Gravity.CENTER_VERTICAL);
        testRow.setBackgroundColor(0xFFFFFFFF);
        testRow.setPadding(dp(12), dp(8), dp(8), dp(8));
        TextView testLabel = new TextView(this);
        String testStatus = testMode
                ? (testedIdx >= 0 ? "检测到：" + hwLabel(curPlatform, testedIdx) + " ← " + testedKeyName : "按键测试开启，请按手柄/键盘…")
                : "按键测试：关闭";
        testLabel.setText(testStatus);
        testLabel.setTextColor(testMode
                ? (testedIdx >= 0 ? Color.parseColor("#2E7D4F") : Color.parseColor("#C0392B"))
                : Color.parseColor("#8A8B98"));
        testLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        testLabel.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView testToggle = new TextView(this);
        testToggle.setText(testMode ? "■ 停止" : "▶ 测试");
        testToggle.setTextColor(Color.WHITE);
        testToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        testToggle.setBackground(roundBg(testMode ? 0xFFC0392B : 0xFF10B981, 10));
        testToggle.setPadding(dp(12), dp(7), dp(12), dp(7));
        testToggle.setOnClickListener(v -> {
            testMode = !testMode;
            testedIdx = -1;
            testedKeyName = "";
            if (!testMode) releaseAllKeys();
            refreshPanel();
        });
        testRow.addView(testLabel);
        testRow.addView(testToggle);
        body.addView(testRow, wrapMatch(dp(8)));

        // 虚拟按键设置：透明度 / 大小 / 位置
        TextView vhead = new TextView(this);
        vhead.setText("触屏虚拟按键");
        vhead.setTextColor(Color.parseColor("#2A2B36"));
        vhead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        vhead.setTypeface(null, Typeface.BOLD);
        vhead.setPadding(0, dp(4), 0, dp(4));
        body.addView(vhead);
        body.addView(virtualKeyOption("透明度", PAD_ALPHA, 100,
                new int[]{100, 75, 50, 30}, new String[]{"不透明", "75%", "50%", "30%"}));
        body.addView(virtualKeyOption("大小", PAD_SCALE, 100,
                new int[]{80, 100, 120, 140}, new String[]{"小", "标准", "大", "超大"}));
        body.addView(virtualKeyOption("位置", PAD_OFFSET, 0,
                new int[]{0, 40, 80, 120}, new String[]{"底部", "上移一点", "上移较多", "尽量靠上"}));

        // graphic gamepad —— 固定设计画布(360x300dp)，按可用宽度等比缩放，避免窄屏按键重叠
        FrameLayout pad = new FrameLayout(this);
        pad.setBackground(roundBg(0xFFF7F7FA, 22));
        int designW = dp(360), designH = dp(300);
        int availW = getResources().getDisplayMetrics().widthPixels - dp(96) - dp(36);
        float scale = Math.min(1f, (availW - dp(8)) / (float) designW);
        int actualH = (int) (designH * scale);
        body.addView(pad, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, actualH));

        FrameLayout canvas = new FrameLayout(this);
        FrameLayout.LayoutParams cpl = new FrameLayout.LayoutParams(designW, designH);
        cpl.gravity = Gravity.CENTER;
        canvas.setLayoutParams(cpl);
        canvas.setScaleX(scale);
        canvas.setScaleY(scale);
        pad.addView(canvas);

        // shoulder buttons（统一用 TOP|START + 绝对坐标）
        addAt(canvas, padKey("L", 2, 2), Gravity.TOP | Gravity.START, dp(30), dp(8), 0, 0, dp(78), dp(34));
        addAt(canvas, padKey("R", 3, 2), Gravity.TOP | Gravity.START, dp(252), dp(8), 0, 0, dp(78), dp(34));

        // D-pad (cross)，中心 x=95dp
        addAt(canvas, padKey("▲", 6, 1), Gravity.TOP | Gravity.START, dp(66), dp(70), 0, 0, dp(58), dp(58));
        addAt(canvas, padKey("◀", 8, 1), Gravity.TOP | Gravity.START, dp(8), dp(128), 0, 0, dp(58), dp(58));
        addAt(canvas, padKey("", -1, 1), Gravity.TOP | Gravity.START, dp(66), dp(128), 0, 0, dp(58), dp(58));
        addAt(canvas, padKey("▶", 9, 1), Gravity.TOP | Gravity.START, dp(124), dp(128), 0, 0, dp(58), dp(58));
        addAt(canvas, padKey("▼", 7, 1), Gravity.TOP | Gravity.START, dp(66), dp(186), 0, 0, dp(58), dp(58));

        // A / B (diagonal, A upper-right, B lower-left) —— x 起点均 > 十字键右边界(182dp)
        addAt(canvas, padKey("A", 0, 0), Gravity.TOP | Gravity.START, dp(262), dp(86), 0, 0, dp(66), dp(66));
        addAt(canvas, padKey("B", 1, 0), Gravity.TOP | Gravity.START, dp(192), dp(152), 0, 0, dp(66), dp(66));

        // SELECT / START capsule pair at bottom center
        LinearLayout sys = new LinearLayout(this);
        sys.setOrientation(LinearLayout.HORIZONTAL);
        sys.setGravity(Gravity.CENTER);
        View sel = padKey("SELECT", 5, 2);
        sel.setLayoutParams(new LinearLayout.LayoutParams(dp(78), dp(34)));
        sys.addView(sel);
        View start = padKey("START", 4, 2);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(dp(78), dp(34));
        sp.leftMargin = dp(12);
        start.setLayoutParams(sp);
        sys.addView(start);
        addAt(canvas, sys, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0, 0, dp(14),
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private void addAt(FrameLayout parent, View v, int gravity,
                       int ml, int mt, int mr, int mb, int w, int h) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(w, h);
        lp.gravity = gravity;
        lp.setMargins(ml, mt, mr, mb);
        v.setLayoutParams(lp);
        parent.addView(v);
    }

    /** Graphic pad key. style: 0 round (A/B), 1 square (D-pad), 2 capsule (L/R/SELECT/START). */
    private View padKey(String label, int gbaIdx, int style) {
        LinearLayout k = new LinearLayout(this);
        k.setOrientation(LinearLayout.VERTICAL);
        k.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        int mainSize;
        if (style == 0) {
            bg.setShape(GradientDrawable.OVAL);
            mainSize = 20;
        } else if (style == 1) {
            bg.setCornerRadius(dp(10));
            mainSize = 18;
        } else {
            bg.setCornerRadius(dp(16));
            mainSize = 12;
        }
        boolean highlighted = testMode && testedIdx == gbaIdx;
        bg.setColor(gbaIdx < 0 ? 0xFFE4E4EC : (highlighted ? 0xFF10B981 : 0xFFFFFFFF));
        bg.setStroke(dp(highlighted ? 2 : 1), gbaIdx < 0 ? 0xFFE4E4EC
                : (highlighted ? 0xFF059669 : 0xFFD6D6E0));
        k.setBackground(bg);

        TextView main = new TextView(this);
        main.setText(label);
        main.setTextColor(gbaIdx < 0 ? 0xFFC6C6D0
                : (highlighted ? Color.WHITE : Color.parseColor("#33354A")));
        main.setTextSize(TypedValue.COMPLEX_UNIT_SP, mainSize);
        main.setGravity(Gravity.CENTER);
        main.setTypeface(null, Typeface.BOLD);
        k.addView(main);

        if (gbaIdx >= 0) {
            TextView sub = new TextView(this);
            boolean cap = capturingGba == gbaIdx;
            boolean hl = testMode && testedIdx == gbaIdx;
            sub.setText(hl ? "● " + testedKeyName : (cap ? "按…" : boundKeyName(gbaIdx)));
            sub.setTextColor(hl ? Color.WHITE : (cap ? Color.parseColor("#C0392B") : Color.parseColor("#8A8B98")));
            sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
            sub.setGravity(Gravity.CENTER);
            sub.setSingleLine(true);
            k.addView(sub);
            final int idx = gbaIdx;
            k.setOnClickListener(v -> captureGba(idx));
        }
        return k;
    }

    private void captureGba(int idx) {
        if (capturingGba == idx) {
            capturingGba = -1;
        } else {
            capturingGba = idx;
            Toast.makeText(this, "请按手柄/键盘上的按键…", Toast.LENGTH_SHORT).show();
        }
        refreshPanel();
    }

    private View mapRow(int gbaIdx) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackgroundColor(0xFFFFFFFF);
        row.setPadding(dp(10), dp(8), dp(10), dp(8));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(6);
        row.setLayoutParams(lp);

        TextView name = new TextView(this);
        name.setText(hwLabel(curPlatform, gbaIdx));
        name.setTextColor(Color.parseColor("#2A2B36"));
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String bound = boundKeyName(gbaIdx);
        TextView val = new TextView(this);
        val.setText(capturingGba == gbaIdx ? "按按键…" : bound);
        val.setTextColor(capturingGba == gbaIdx ? Color.parseColor("#C0392B") : Color.parseColor("#4F46E5"));
        val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        row.addView(name);
        row.addView(val);
        final int idx = gbaIdx;
        row.setOnClickListener(v -> {
            if (capturingGba == idx) {
                capturingGba = -1;
            } else {
                capturingGba = idx;
                Toast.makeText(this, "请按手柄/键盘上的按键…", Toast.LENGTH_SHORT).show();
            }
            refreshPanel();
        });
        return row;
    }

    private String boundKeyName(int gbaIdx) {
        for (int i = 0; i < keyMap.size(); i++) {
            if (keyMap.valueAt(i) == gbaIdx) return keyName(keyMap.keyAt(i));
        }
        return "未绑定";
    }

    private static String keyName(int kc) {
        switch (kc) {
            case KeyEvent.KEYCODE_BUTTON_A: return "A键";
            case KeyEvent.KEYCODE_BUTTON_B: return "B键";
            case KeyEvent.KEYCODE_BUTTON_X: return "X键";
            case KeyEvent.KEYCODE_BUTTON_Y: return "Y键";
            case KeyEvent.KEYCODE_BUTTON_L1: return "L1";
            case KeyEvent.KEYCODE_BUTTON_R1: return "R1";
            case KeyEvent.KEYCODE_BUTTON_L2: return "L2";
            case KeyEvent.KEYCODE_BUTTON_R2: return "R2";
            case KeyEvent.KEYCODE_BUTTON_START: return "START";
            case KeyEvent.KEYCODE_BUTTON_SELECT: return "SELECT";
            case KeyEvent.KEYCODE_DPAD_UP: return "↑";
            case KeyEvent.KEYCODE_DPAD_DOWN: return "↓";
            case KeyEvent.KEYCODE_DPAD_LEFT: return "←";
            case KeyEvent.KEYCODE_DPAD_RIGHT: return "→";
            case KeyEvent.KEYCODE_Z: return "Z";
            case KeyEvent.KEYCODE_X: return "X";
            case KeyEvent.KEYCODE_ENTER: return "回车";
            default:
                String s = KeyEvent.keyCodeToString(kc);
                return s.startsWith("KEYCODE_") ? s.substring(8) : s;
        }
    }

    /** 虚拟按键设置行：点击在不同档位间循环切换 */
    private View virtualKeyOption(String label, final String prefKey, int def,
                                  final int[] values, final String[] names) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(0xFFFFFFFF);
        row.setPadding(dp(12), dp(9), dp(12), dp(9));
        LinearLayout.LayoutParams lp = wrapMatch(dp(4));
        row.setLayoutParams(lp);

        TextView name = new TextView(this);
        name.setText(label);
        name.setTextColor(Color.parseColor("#2A2B36"));
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        name.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        int cur = prefs.getInt(prefKey, def);
        int curIdx = 0;
        for (int i = 0; i < values.length; i++) if (values[i] == cur) curIdx = i;
        final TextView val = new TextView(this);
        val.setText(names[curIdx]);
        val.setTextColor(Color.parseColor("#4F46E5"));
        val.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        val.setPadding(dp(10), dp(4), dp(10), dp(4));
        val.setBackground(roundBg(0xFFEEF2FF, 8));

        row.addView(name);
        row.addView(val);
        row.setOnClickListener(v -> {
            int now = prefs.getInt(prefKey, def);
            int idx = 0;
            for (int i = 0; i < values.length; i++) if (values[i] == now) idx = i;
            int next = (idx + 1) % values.length;
            prefs.edit().putInt(prefKey, values[next]).apply();
            applyPadSettings();
            val.setText(names[next]);
        });
        return row;
    }

    /** 应用虚拟按键设置：透明度即时生效，大小/位置需重建 padLayer */
    private void applyPadSettings() {
        if (padLayer != null && overlay != null) {
            overlay.removeView(padLayer);
            padLayer = buildPadLayer();
            overlay.addView(padLayer, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
    }

    /** 按键测试：轻量刷新面板（去抖，避免连续按键频繁重建） */
    private void updateTestDisplay() {
        testRefresh.removeCallbacks(testRefreshTask);
        testRefresh.postDelayed(testRefreshTask, 30);
    }

    private final Runnable testRefreshTask = new Runnable() {
        @Override
        public void run() {
            if (currentPanel == PANEL_PAD && !isFinishing()) refreshPanel();
        }
    };

    /** 释放所有按键状态（退出测试模式时调用） */
    private void releaseAllKeys() {
        keys = 0;
        MgbaCore.nativeSetKeys(keys);
    }

    private String detectGamepads() {
        List<String> names = new ArrayList<>();
        if (inputManager == null) return "";
        // 与 /api/gamepad 保持一致：用标准 getInputDeviceIds()，避免反射漏检
        try {
            for (int id : inputManager.getInputDeviceIds()) {
                InputDevice d = inputManager.getInputDevice(id);
                if (d == null) continue;
                int s = d.getSources();
                boolean pad = (s & InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD;
                boolean joy = (s & InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK;
                if (pad || joy) {
                    String n = d.getName();
                    if (n != null && !n.isEmpty()) names.add(n);
                }
            }
        } catch (Exception ignored) {}
        return names.isEmpty() ? "" : android.text.TextUtils.join("、", names);
    }

    private void buildSavePanel(LinearLayout body) {
        // PSP：硬件直出下 libretro 即时存档读档会触发核心内部空指针崩溃，
        // 改用游戏原生记忆棒存档（PPSSPP 自动写到 ppsspp/save/PSP/SAVEDATA）。
        if ("psp".equals(curPlatform)) {
            TextView tip = new TextView(this);
            tip.setText("PSP 使用游戏内「记忆棒存档」：在游戏里的存档点保存即可，"
                    + "进度会自动写入本机的记忆棒目录，下次进入同一游戏自动续上。\n\n"
                    + "即时存档（随时存/读）在 PSP 硬件直出模式下会导致核心崩溃，已停用。");
            tip.setTextColor(Color.parseColor("#2A2B36"));
            tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            tip.setPadding(dp(12), dp(14), dp(12), dp(14));
            body.addView(tip, wrapMatch());
            TextView path = new TextView(this);
            File ms = new File(new File(getExternalFilesDir(null), "ppsspp"), "save/PSP/SAVEDATA");
            path.setText("存档目录：" + ms.getAbsolutePath());
            path.setTextColor(Color.parseColor("#818CF8"));
            path.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            path.setPadding(dp(12), dp(4), dp(12), dp(10));
            body.addView(path, wrapMatch());
            return;
        }
        boolean n64 = "n64".equals(curPlatform);
        if (n64) {
            TextView n64Tip = new TextView(this);
            n64Tip.setText("N64 整机即时状态约 17MB，定时自动存档会造成明显卡顿，已改为仅手动存档"
                    + "（游戏内存档/记忆卡会正常写入 .srm，不受影响）。下面 3 个槽位可随时存/读。");
            n64Tip.setTextColor(Color.parseColor("#5A5B68"));
            n64Tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            n64Tip.setPadding(dp(4), 0, dp(4), dp(8));
            body.addView(n64Tip, wrapMatch());
        }
        // autosave switch row（N64 不显示：禁用定时自动即时存档）
        if (!n64) {
        LinearLayout sw = new LinearLayout(this);
        sw.setOrientation(LinearLayout.HORIZONTAL);
        sw.setBackgroundColor(0xFFFFFFFF);
        sw.setPadding(dp(12), dp(10), dp(12), dp(10));
        sw.setGravity(Gravity.CENTER_VERTICAL);
        TextView swl = new TextView(this);
        swl.setText("自动存档（每 30 秒）");
        swl.setTextColor(Color.parseColor("#2A2B36"));
        swl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        swl.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        CheckBox cb = new CheckBox(this);
        cb.setChecked(prefs.getBoolean("autosave", true));
        cb.setOnCheckedChangeListener((b, checked) -> {
            prefs.edit().putBoolean("autosave", checked).apply();
            scheduleAutoSave();
            Toast.makeText(this, checked ? "已开启自动存档" : "已关闭自动存档", Toast.LENGTH_SHORT).show();
        });
        sw.addView(swl);
        sw.addView(cb);
        body.addView(sw, wrapMatch());
        }

        // 3 个手动槽位 + 自动存档
        for (int slot = 1; slot <= 3; slot++) {
            body.addView(saveSlotRow("存档位 " + slot, statePath(slot), false), wrapMatch(dp(6)));
        }
        if (!n64) body.addView(saveSlotRow("自动存档", autoStatePath(), true), wrapMatch(dp(8)));

        TextView expImp = new TextView(this);
        expImp.setText("导出 / 导入（.ss 存档文件，用于备份或换设备）");
        expImp.setTextColor(Color.parseColor("#8A8B98"));
        expImp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        expImp.setPadding(0, dp(4), 0, dp(6));
        body.addView(expImp);

        LinearLayout btns = new LinearLayout(this);
        btns.setOrientation(LinearLayout.HORIZONTAL);
        btns.setWeightSum(2);
        TextView b1 = actionBtn("📤 导出到 Download", v -> exportSaves());
        TextView b2 = actionBtn("📥 从 Download 导入", v -> importSaves());
        b1.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        b2.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ((LinearLayout.LayoutParams) b2.getLayoutParams()).leftMargin = dp(8);
        btns.addView(b1); btns.addView(b2);
        body.addView(btns, wrapMatch(dp(10)));

        TextView tip = new TextView(this);
        tip.setText("导出目录：Download/投影仪存档/；把 .ss 文件放回该目录即可导入。");
        tip.setTextColor(Color.parseColor("#8A8B98"));
        tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        body.addView(tip);
    }

    private View saveSlotRow(String label, String path, boolean auto) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setBackgroundColor(0xFFFFFFFF);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        row.setGravity(Gravity.CENTER_VERTICAL);
        File f = new File(path);
        TextView t = new TextView(this);
        String time = f.exists()
                ? new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(new Date(f.lastModified()))
                : "空";
        t.setText(label + "  ·  " + time);
        t.setTextColor(Color.parseColor("#2A2B36"));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setLayoutParams(new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(t);
        // 自动存档不允许手动存，但都可读可删
        if (!auto) row.addView(miniBtn("存", v -> saveStateTo(path)));
        if (f.exists()) {
            row.addView(miniBtn("读", v -> loadFrom(path)));
            row.addView(miniBtn("删", v -> {
                f.delete();
                Toast.makeText(this, "已删除", Toast.LENGTH_SHORT).show();
                refreshPanel();
            }));
        }
        return row;
    }

    private void buildFilterPanel(LinearLayout body) {
        String[] labels = {"清晰像素", "GBA 怀旧", "平滑"};
        String[] subs = {"整数倍放大，像素完美无锯齿（默认）", "暖色调 + 扫描线 + 暗角", "线性插值，画面柔和"};
        int cur = prefs.getInt("filter", EmuRenderer.FILTER_SHARP);
        for (int i = 0; i < labels.length; i++) {
            final int f = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundColor(0xFFFFFFFF);
            row.setPadding(dp(12), dp(12), dp(12), dp(12));
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lp = wrapMatch();
            lp.bottomMargin = dp(8);
            row.setLayoutParams(lp);
            TextView radio = new TextView(this);
            radio.setText(cur == f ? "◉" : "○");
            radio.setTextColor(Color.parseColor("#4F46E5"));
            radio.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            radio.setPadding(0, 0, dp(10), 0);
            LinearLayout txt = new LinearLayout(this);
            txt.setOrientation(LinearLayout.VERTICAL);
            TextView l = new TextView(this);
            l.setText(labels[i]);
            l.setTextColor(Color.parseColor("#2A2B36"));
            l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            TextView s = new TextView(this);
            s.setText(subs[i]);
            s.setTextColor(Color.parseColor("#8A8B98"));
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            txt.addView(l); txt.addView(s);
            row.addView(radio);
            row.addView(txt, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.setOnClickListener(v -> {
                EmuRenderer.setFilterGlobal(f);
                prefs.edit().putInt("filter", f).apply();
                refreshPanel();
            });
            body.addView(row);
        }

        // 清晰度增强（颗粒感/锐化）：与滤镜独立，叠加生效
        TextView sharpHead = new TextView(this);
        sharpHead.setText("清晰度增强 · 颗粒感");
        sharpHead.setTextColor(Color.parseColor("#4F46E5"));
        sharpHead.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        sharpHead.setPadding(dp(12), dp(6), dp(12), dp(6));
        body.addView(sharpHead);
        final String[] sharpLabels = {"关闭", "弱", "中（默认）", "强"};
        final String[] sharpSubs = {"原始像素，不增强", "轻度锐化提亮", "锐化+对比度+饱和度", "最强锐化，颗粒感明显"};
        int curSharp = prefs.getInt("sharp", 2);
        for (int i = 0; i < sharpLabels.length; i++) {
            final int sv = i;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundColor(0xFFFFFFFF);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lp = wrapMatch();
            lp.bottomMargin = dp(6);
            row.setLayoutParams(lp);
            TextView radio = new TextView(this);
            radio.setText(curSharp == sv ? "◉" : "○");
            radio.setTextColor(Color.parseColor("#4F46E5"));
            radio.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
            radio.setPadding(0, 0, dp(10), 0);
            LinearLayout txt = new LinearLayout(this);
            txt.setOrientation(LinearLayout.VERTICAL);
            TextView l = new TextView(this);
            l.setText(sharpLabels[i]);
            l.setTextColor(Color.parseColor("#2A2B36"));
            l.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            TextView s = new TextView(this);
            s.setText(sharpSubs[i]);
            s.setTextColor(Color.parseColor("#8A8B98"));
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            txt.addView(l); txt.addView(s);
            row.addView(radio);
            row.addView(txt, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.setOnClickListener(v -> {
                EmuRenderer.setSharpGlobal(sv);
                prefs.edit().putInt("sharp", sv).apply();
                refreshPanel();
            });
            body.addView(row);
        }

        // PSP 性能档（仅 PSP 生效）：流畅=自动跳帧，均衡=轻度跳帧，画质=不跳帧
        if ("psp".equals(curPlatform)) {
            addChipRow(body, "PSP 性能档（流畅度/画质）", new String[]{"流畅", "均衡", "画质"},
                    prefs.getInt("pspPerf", 0), v -> {
                        prefs.edit().putInt("pspPerf", v).apply();
                        MgbaCore.nativeSetPerfMode(v);
                        Toast.makeText(this, v == 0 ? "流畅档：自动跳帧，游戏实时不拖慢"
                                : v == 1 ? "均衡档：轻度跳帧" : "画质档：不跳帧（低端投影仪可能卡顿）",
                                Toast.LENGTH_SHORT).show();
                        refreshPanel();
                    });

            // PSP 渲染后端：硬件 GLES(GPU) 优先，若花屏/黑屏可切「软件兼容」重试
            addChipRow(body, "PSP 渲染后端", new String[]{"硬件 GLES", "软件兼容"},
                    prefs.getBoolean("pspHw", true) ? 0 : 1, v -> {
                        prefs.edit().putBoolean("pspHw", v == 0).apply();
                        // 选「硬件 GLES」传 2：清零崩溃探针计数 + 清崩溃日志，给一次重试机会
                        MgbaCore.nativeSetHwRender(v == 0 ? 2 : 0);
                        if (v == 0) {
                            File probe = new File(new File(getExternalFilesDir(null), "ppsspp"), ".hw_probe");
                            if (probe.exists()) probe.delete();
                        }
                        Toast.makeText(this, v == 0 ? "硬件 GLES：重置并重试 GPU 渲染（下次进入游戏生效）"
                                : "软件兼容：CPU 软件渲染（下次进入游戏生效）",
                                Toast.LENGTH_SHORT).show();
                        refreshPanel();
                    });
        }

        // N64（mupen64plus-next + GLideN64）：核心在 GPU 上渲染到离屏 FBO，桥接层 blit 到窗口上屏
        if ("n64".equals(curPlatform)) {
            addChipRow(body, "N64 CPU 核心", new String[]{"动态重编译 JIT", "缓存解释器"},
                    prefs.getBoolean("n64Dynarec", true) ? 0 : 1, v -> {
                        prefs.edit().putBoolean("n64Dynarec", v == 0).apply();
                        Toast.makeText(this, v == 0 ? "动态重编译：ARM 实时翻译 N64 指令，速度最快（下次进入游戏生效）"
                                : "缓存解释器：兼容性最好但较慢（下次进入游戏生效）",
                                Toast.LENGTH_SHORT).show();
                        refreshPanel();
                    });
            addChipRow(body, "N64 渲染分辨率", new String[]{"640x480 标准", "320x240 省性能"},
                    prefs.getBoolean("n64LowRes", false) ? 1 : 0, v -> {
                        prefs.edit().putBoolean("n64LowRes", v == 1).apply();
                        Toast.makeText(this, v == 1 ? "320x240：GPU 填充量降到 1/4，帧率更稳（下次进入游戏生效）"
                                : "640x480：画面更清晰（下次进入游戏生效）",
                                Toast.LENGTH_SHORT).show();
                        refreshPanel();
                    });
            addChipRow(body, "N64 多线程渲染", new String[]{"开启", "关闭"},
                    prefs.getBoolean("n64Threaded", false) ? 0 : 1, v -> {
                        prefs.edit().putBoolean("n64Threaded", v == 0).apply();
                        Toast.makeText(this, v == 0 ? "多线程渲染：模拟与 GL 渲染分两个核心并行，帧率更高但增加输入延迟（下次生效）"
                                : "单线程渲染：输入更跟手（下次进入游戏生效）",
                                Toast.LENGTH_SHORT).show();
                        refreshPanel();
                    });
            // 重置 GPU 直出：清零崩溃探针（.hw_probe / 崩溃日志），下次进入游戏重新尝试硬件渲染
            addChipRow(body, "N64 GPU 直出（异常时重置重试）", new String[]{"GPU 直出"},
                    0, v -> {
                        MgbaCore.nativeSetHwRender(2);
                        File probe = new File(new File(getExternalFilesDir(null), "ppsspp"), ".hw_probe");
                        if (probe.exists()) probe.delete();
                        Toast.makeText(this, "已重置 GPU 渲染探针：下次进入游戏重新建立 GLES 直出（N64 必须 GPU 渲染）",
                                Toast.LENGTH_SHORT).show();
                        refreshPanel();
                    });
            TextView n64Note = new TextView(this);
            n64Note.setText("N64 采用 mupen64plus-next 核心 + GLideN64 GPU 渲染：画面由 GPU 直接渲染并上屏，"
                    + "与 GBA/PSP 同为零 CPU 拷贝直出。若出现卡顿可试「320x240」或开启「多线程渲染」；"
                    + "若花屏/闪退请把 CPU 核心切回「缓存解释器」。");
            n64Note.setTextColor(Color.parseColor("#5A5B68"));
            n64Note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            n64Note.setLineSpacing(dp(2), 1f);
            n64Note.setPadding(dp(4), 0, dp(4), dp(8));
            body.addView(n64Note, wrapMatch());
        }

        // GBA/GB 渲染后端（仅非 libretro 平台生效）
        if (!isLibretroRom(romPath)) {
            addChipRow(body, "GBA 渲染后端", new String[]{"GPU 直出", "软件兼容"},
                    prefs.getBoolean("gbaHw", true) ? 0 : 1, v -> {
                        prefs.edit().putBoolean("gbaHw", v == 0).apply();
                        Toast.makeText(this, v == 0 ? "GPU 直出：纹理上传 + GLES 着色器上屏（下次进入游戏生效）"
                                : "软件兼容：Canvas 软件绘制（下次进入游戏生效）",
                                Toast.LENGTH_SHORT).show();
                        refreshPanel();
                    });
        }
        // CRT 扫描线档位
        addChipRow(body, "CRT 扫描线", new String[]{"关闭", "弱", "中", "强"},
                prefs.getInt("crt", 0), v -> {
                    EmuRenderer.setCrtGlobal(v);
                    prefs.edit().putInt("crt", v).apply();
                    refreshPanel();
                });
        // 画面旋转
        addChipRow(body, "画面旋转", new String[]{"0°", "90°", "180°", "270°"},
                prefs.getInt("rotation", 0) / 90, v -> {
                    EmuRenderer.setRotationGlobal(v * 90);
                    prefs.edit().putInt("rotation", v * 90).apply();
                    refreshPanel();
                });
    }

    /** 紧凑横向 chip 选择行：label + 4 个档位按钮，当前项高亮。 */
    private void addChipRow(LinearLayout body, String label, String[] opts, int cur,
                            java.util.function.IntConsumer onPick) {
        TextView head = new TextView(this);
        head.setText(label);
        head.setTextColor(Color.parseColor("#4F46E5"));
        head.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        head.setPadding(dp(12), dp(10), dp(12), dp(4));
        body.addView(head);
        LinearLayout chips = new LinearLayout(this);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(dp(12), 0, dp(12), dp(10));
        for (int i = 0; i < opts.length; i++) {
            final int v = i;
            TextView chip = new TextView(this);
            chip.setText(opts[i]);
            chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            chip.setGravity(Gravity.CENTER);
            chip.setTextColor(cur == i ? Color.WHITE : Color.parseColor("#4F46E5"));
            chip.setBackground(roundBg(cur == i ? 0xFF4F46E5 : 0xFFFFFFFF, 10));
            chip.setPadding(dp(10), dp(7), dp(10), dp(7));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = i < opts.length - 1 ? dp(6) : 0;
            chip.setLayoutParams(lp);
            chip.setOnClickListener(x -> onPick.accept(v));
            chips.addView(chip);
        }
        body.addView(chips);
    }

    private void buildSpeedPanel(LinearLayout body) {
        TextView sub = new TextView(this);
        sub.setText("选择模拟速度倍率，加速时音频会同步精简以保持节奏");
        sub.setTextColor(Color.parseColor("#8A8B98"));
        sub.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        sub.setPadding(0, 0, 0, dp(10));
        body.addView(sub);
        int cur = prefs.getInt("speed", 1);
        final int[] speeds = {1, 2, 4, 8, 16};
        String[] labels = {"1x 正常", "2x", "4x", "8x", "16x"};
        for (int i = 0; i < labels.length; i++) {
            final int sp = speeds[i];
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setBackgroundColor(cur == sp ? 0xFF4F46E5 : 0xFFFFFFFF);
            row.setPadding(dp(14), dp(14), dp(14), dp(14));
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams lp = wrapMatch();
            lp.bottomMargin = dp(8);
            row.setLayoutParams(lp);
            TextView r = new TextView(this);
            r.setText(cur == sp ? "◉" : "○");
            r.setTextColor(cur == sp ? Color.WHITE : Color.parseColor("#4F46E5"));
            r.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
            r.setPadding(0, 0, dp(10), 0);
            TextView t = new TextView(this);
            t.setText(labels[i]);
            t.setTextColor(cur == sp ? Color.WHITE : Color.parseColor("#2A2B36"));
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            row.addView(r); row.addView(t);
            row.setOnClickListener(v -> {
                EmuRenderer.setSpeedGlobal(sp);
                prefs.edit().putInt("speed", sp).apply();
                Toast.makeText(this, "速度 " + sp + "x", Toast.LENGTH_SHORT).show();
                refreshPanel();
            });
            body.addView(row);
        }
    }

    // ---------- 工具箱：截图 / 回溯 / 金手指 ----------
    private void buildToolPanel(LinearLayout body) {
        // —— 截图 ——
        TextView s1 = sectionTitle(body, "📷 游戏截图");
        TextView shot = actionBtn("📷 截图并保存到 Download", v -> takeScreenshot());
        body.addView(shot, wrapMatch(dp(6)));

        // —— 即时回溯（默认关闭，按需开启）——
        sectionTitle(body, "⏪ 即时回溯");
        TextView rewindTip = new TextView(this);
        rewindTip.setText(rewindOn
                ? "回溯已开启：每 4 帧记录一次，按一次回退约 0.07 秒，可连按。开启期间可能略微降低帧率，不用时请关闭。"
                : "回溯默认关闭（避免拖慢投影仪）。开启后可回退几秒，代价是持续记录画面、占用性能。");
        rewindTip.setTextColor(Color.parseColor("#8A8B98"));
        rewindTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        rewindTip.setPadding(0, 0, 0, dp(8));
        body.addView(rewindTip);
        LinearLayout rwRow = new LinearLayout(this);
        rwRow.setOrientation(LinearLayout.HORIZONTAL);
        rwRow.setWeightSum(3);
        TextView tgl = actionBtn(rewindOn ? "🟢 关闭回溯" : "⚪ 开启回溯", v -> {
            rewindOn = !rewindOn;
            MgbaCore.nativeRewindEnable(rewindOn);
            Toast.makeText(this, rewindOn ? "回溯已开启（可能降低帧率）" : "回溯已关闭，性能已恢复", Toast.LENGTH_SHORT).show();
            refreshPanel();
        });
        TextView b1 = actionBtn("⏪ 回退一步", v -> {
            if (!rewindOn) { Toast.makeText(this, "请先开启回溯", Toast.LENGTH_SHORT).show(); return; }
            boolean ok = MgbaCore.nativeRewindStep();
            Toast.makeText(this, ok ? "⏪ 已回退" : "已到最早记录", Toast.LENGTH_SHORT).show();
        });
        TextView b2 = actionBtn("🔄 重置", v -> {
            if (!rewindOn) { Toast.makeText(this, "请先开启回溯", Toast.LENGTH_SHORT).show(); return; }
            MgbaCore.nativeRewindInit();
            Toast.makeText(this, "回溯记录已清空", Toast.LENGTH_SHORT).show();
        });
        tgl.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        b1.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        b2.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ((LinearLayout.LayoutParams) b1.getLayoutParams()).leftMargin = dp(6);
        ((LinearLayout.LayoutParams) b2.getLayoutParams()).leftMargin = dp(6);
        rwRow.addView(tgl); rwRow.addView(b1); rwRow.addView(b2);
        body.addView(rwRow, wrapMatch(dp(10)));

        // —— 金手指 ——
        sectionTitle(body, "🔓 金手指 / Cheats");
        TextView cheatTip = new TextView(this);
        cheatTip.setText("输入 GameShark/Action Replay 码，每行一个，例如：\n0300D6E0 00000063");
        cheatTip.setTextColor(Color.parseColor("#8A8B98"));
        cheatTip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        cheatTip.setPadding(0, 0, 0, dp(8));
        body.addView(cheatTip);
        final android.widget.EditText cheatInput = new android.widget.EditText(this);
        cheatInput.setHint("每行一个 8+8 位作弊码");
        cheatInput.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        cheatInput.setBackgroundColor(0xFFFFFFFF);
        cheatInput.setPadding(dp(12), dp(10), dp(12), dp(10));
        cheatInput.setMinLines(3);
        cheatInput.setGravity(Gravity.TOP);
        body.addView(cheatInput, wrapMatch(dp(8)));

        LinearLayout ckRow = new LinearLayout(this);
        ckRow.setOrientation(LinearLayout.HORIZONTAL);
        ckRow.setWeightSum(3);
        TextView apply = actionBtn("✅ 应用", v -> {
            String text = cheatInput.getText().toString().trim();
            if (text.isEmpty()) { Toast.makeText(this, "请先输入作弊码", Toast.LENGTH_SHORT).show(); return; }
            int okCount = 0, total = 0;
            MgbaCore.nativeCheatClear();
            for (String line : text.split("\\n")) {
                line = line.trim();
                if (line.isEmpty()) continue;
                total++;
                if (MgbaCore.nativeCheatAdd(line)) okCount++;
            }
            Toast.makeText(this, "已应用 " + okCount + "/" + total + " 条作弊码", Toast.LENGTH_SHORT).show();
        });
        TextView clear = actionBtn("🗑 清除", v -> {
            MgbaCore.nativeCheatClear();
            cheatInput.setText("");
            Toast.makeText(this, "已清除所有作弊码", Toast.LENGTH_SHORT).show();
        });
        TextView toggle = actionBtn("开关", v -> {
            boolean on = prefs.getBoolean("cheatsOn", true);
            prefs.edit().putBoolean("cheatsOn", !on).apply();
            MgbaCore.nativeCheatSetEnabled(!on);
            Toast.makeText(this, !on ? "金手指已开启" : "金手指已关闭", Toast.LENGTH_SHORT).show();
        });
        LinearLayout.LayoutParams k1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        apply.setLayoutParams(k1);
        LinearLayout.LayoutParams k2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        k2.leftMargin = dp(6); clear.setLayoutParams(k2);
        LinearLayout.LayoutParams k3 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        k3.leftMargin = dp(6); toggle.setLayoutParams(k3);
        ckRow.addView(apply); ckRow.addView(clear); ckRow.addView(toggle);
        body.addView(ckRow, wrapMatch(dp(4)));
    }

    private TextView sectionTitle(LinearLayout body, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.parseColor("#2A2B36"));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        t.setTypeface(null, Typeface.BOLD);
        t.setPadding(0, dp(8), 0, dp(6));
        body.addView(t);
        return t;
    }

    /** 截图：取帧缓冲按 RGBA 编码成 PNG 存到 Download */
    private void takeScreenshot() {
        try {
            java.nio.ByteBuffer fb = MgbaCore.nativeVideoBuffer();
            if (fb == null) { Toast.makeText(this, "截图失败：无画面", Toast.LENGTH_SHORT).show(); return; }
            int w = MgbaCore.nativeVideoWidth(), h = MgbaCore.nativeVideoHeight();
            fb.position(0);
            android.graphics.Bitmap bmp = android.graphics.Bitmap.createBitmap(
                    w, h, android.graphics.Bitmap.Config.ARGB_8888);
            bmp.copyPixelsFromBuffer(fb);

            File dir = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_PICTURES);
            if (!dir.exists()) dir.mkdirs();
            String name = baseName + "_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
                    .format(new Date()) + ".png";
            File out = new File(dir, name);
            java.io.OutputStream os = new java.io.FileOutputStream(out);
            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, os);
            os.close();
            bmp.recycle();
            Toast.makeText(this, "✅ 截图已保存：Pictures/" + name, Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "截图失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    // ---------- helpers ----------
    private LinearLayout.LayoutParams wrapMatch() { return wrapMatch(0); }
    private LinearLayout.LayoutParams wrapMatch(int bottomMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = bottomMargin;
        return lp;
    }

    private TextView actionBtn(String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.parseColor("#4F46E5"));
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setGravity(Gravity.CENTER);
        b.setBackground(roundBg(0xFFFFFFFF, 12));
        b.setPadding(dp(10), dp(12), dp(10), dp(12));
        b.setOnClickListener(l);
        return b;
    }

    private TextView miniBtn(String text, View.OnClickListener l) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setGravity(Gravity.CENTER);
        b.setBackground(roundBg(0xFF4F46E5, 10));
        b.setPadding(dp(10), dp(6), dp(10), dp(6));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(6);
        b.setLayoutParams(lp);
        b.setOnClickListener(l);
        return b;
    }

    private GradientDrawable roundBg(int color, int radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(radiusDp));
        return d;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                v, getResources().getDisplayMetrics());
    }

    // ---------- save / load ----------
    private String statePath() {
        return statePath(1);
    }

    private String statePath(int slot) {
        return new File(getExternalFilesDir(null), "states/" + baseName + "_s" + slot + ".ss").getAbsolutePath();
    }

    /** 导出所有存档到公共 Download/投影仪存档/ 目录 */
    private void exportSaves() {
        try {
            File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS), "投影仪存档");
            if (!dir.exists()) dir.mkdirs();
            int n = 0;
            File statesDir = new File(getExternalFilesDir(null), "states");
            File[] files = statesDir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().startsWith(baseName + "_") && f.getName().endsWith(".ss")) {
                        copyFile(f, new File(dir, f.getName()));
                        n++;
                    }
                }
            }
            Toast.makeText(this, "✅ 已导出 " + n + " 个存档到 Download/投影仪存档/", Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            Toast.makeText(this, "导出失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    /** 从 Download/投影仪存档/ 导入本游戏的存档 */
    private void importSaves() {
        try {
            File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_DOWNLOADS), "投影仪存档");
            if (!dir.isDirectory()) { Toast.makeText(this, "没有找到存档目录", Toast.LENGTH_SHORT).show(); return; }
            File statesDir = new File(getExternalFilesDir(null), "states");
            if (!statesDir.exists()) statesDir.mkdirs();
            int n = 0;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    if (f.isFile() && f.getName().startsWith(baseName + "_") && f.getName().endsWith(".ss")) {
                        copyFile(f, new File(statesDir, f.getName()));
                        n++;
                    }
                }
            }
            Toast.makeText(this, "✅ 已导入 " + n + " 个存档", Toast.LENGTH_LONG).show();
            refreshPanel();
        } catch (Exception e) {
            Toast.makeText(this, "导入失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private void copyFile(File src, File dst) throws java.io.IOException {
        java.io.InputStream in = new java.io.FileInputStream(src);
        java.io.OutputStream out = new java.io.FileOutputStream(dst);
        byte[] buf = new byte[8192];
        int len;
        while ((len = in.read(buf)) > 0) out.write(buf, 0, len);
        in.close();
        out.close();
    }

    private String autoStatePath() {
        return new File(getExternalFilesDir(null), "states/" + baseName + "_auto.ss").getAbsolutePath();
    }

    private void saveStateTo(String path) {
        File f = new File(path);
        if (f.getParentFile() != null) f.getParentFile().mkdirs();
        // 存档/读档在渲染线程执行，N64 状态约 17MB 在弱 CPU 上可能耗时数秒；
        // 不能阻塞 UI 线程（否则点按钮像卡死没反应），后台等待并回主线程反馈。
        Toast.makeText(this, "正在存档…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = EmuRenderer.submitSaveLoad(path, true, 8000L);
            handler.post(() -> {
                if (isFinishing()) return;
                Toast.makeText(this, ok ? "✅ 已存档" : "存档失败", Toast.LENGTH_SHORT).show();
                refreshPanel();
            });
        }, "save-state").start();
    }

    private void loadFrom(String path) {
        if (!new File(path).exists()) {
            Toast.makeText(this, "还没有存档", Toast.LENGTH_SHORT).show();
            return;
        }
        Toast.makeText(this, "正在读档…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            boolean ok = EmuRenderer.submitSaveLoad(path, false, 8000L);
            handler.post(() -> {
                if (isFinishing()) return;
                Toast.makeText(this, ok ? "✅ 已读档" : "读档失败", Toast.LENGTH_SHORT).show();
                if (ok) closePanel();
            });
        }, "load-state").start();
    }

    private void scheduleAutoSave() {
        if (autoSaveTask != null) handler.removeCallbacks(autoSaveTask);
        // PSP 用游戏内记忆棒存档，不写 libretro 即时存档（读档会崩）；
        // N64 整机状态约 17MB，定时序列化会让游戏周期性卡住数秒，故不启用定时自动即时存档
        if ("psp".equals(curPlatform) || "n64".equals(curPlatform)) return;
        if (!prefs.getBoolean("autosave", true)) return;
        autoSaveTask = new Runnable() {
            @Override
            public void run() {
                if (prefs.getBoolean("autosave", true) && !isFinishing()) {
                    File f = new File(autoStatePath());
                    if (f.getParentFile() != null) f.getParentFile().mkdirs();
                    EmuRenderer.postSaveLoad(autoStatePath(), true);
                }
                handler.postDelayed(this, AUTOSAVE_INTERVAL);
            }
        };
        handler.postDelayed(autoSaveTask, AUTOSAVE_INTERVAL);
    }

    // ---------- input ----------
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int kc = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (down && capturingGba >= 0) {
            keyMap.put(kc, capturingGba);
            saveKeyMap();
            capturingGba = -1;
            Toast.makeText(this, "已绑定 " + keyName(kc), Toast.LENGTH_SHORT).show();
            refreshPanel();
            return true;
        }
        int idx = keyMap.get(kc, -1);
        int src = event.getSource();
        boolean fromPad = isPadKey(kc, src);
        if (down) {
            String mapped = idx >= 0 ? hwLabel(curPlatform, idx) : "未映射";
            long now = System.currentTimeMillis();
            // 原始按键记录（含 source/keycode，用于排查手柄按键码不识别或 source 异常）
            sHwRaw = keyName(kc) + "(kc=" + kc + ",src=0x" + Integer.toHexString(src) + ") → " + mapped;
            sHwRawAt = now;
            if (fromPad) {
                sHwLast = keyName(kc) + " → " + mapped;
                sHwLastBit = (idx >= 0 && idx < GBA_IDX.length) ? MgbaCore.key(GBA_IDX[idx]) : 0;
                sHwLastAt = now;
            }
        }
        // 按键测试模式：任意键实时高亮对应 GBA 键位
        if (testMode && kc != KeyEvent.KEYCODE_BACK) {
            int mapped = keyMap.get(kc, -1);
            if (down) {
                testedIdx = mapped;
                testedKeyName = keyName(kc);
            } else {
                // 只有松开的是当前高亮键才清除
                if (mapped == testedIdx) { testedIdx = -1; testedKeyName = ""; }
            }
            updateTestDisplay();
            return true;
        }
        if (kc == KeyEvent.KEYCODE_BACK) {
            if (currentPanel >= 0) { closePanel(); return true; }
            new AlertDialog.Builder(this)
                    .setTitle("退出游戏")
                    .setMessage("进度已自动保存，确定退出？")
                    .setPositiveButton("退出", (d, w) -> finish())
                    .setNegativeButton("继续玩", null)
                    .show();
            return true;
        }
        if (idx < 0) return super.dispatchKeyEvent(event);
        int bit = MgbaCore.key(GBA_IDX[idx]);
        if (down) keys |= bit; else keys &= ~bit;
        MgbaCore.nativeSetKeys(keys);
        return true;
    }

    @Override
    protected void onPause() {
        super.onPause();
        // 投影仪是专用游戏屏：手机当手柄时本 App 必然失去焦点，
        // 这里绝不能暂停核心，否则游戏时间冻结、虚拟按键全部失效。
        // 只在真正暂停菜单时由 setPaused 控制。
        if (!"psp".equals(curPlatform) && !"n64".equals(curPlatform)
                && prefs.getBoolean("autosave", true)) {
            // 退出/切后台时同步落盘（走渲染线程队列，避免与 C.run() 并发），
            // 等待渲染线程完成，确保 onDestroy 停止线程前进度一定写入。
            EmuRenderer.submitSaveLoad(autoStatePath(), true, 2000L);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 兜底：恢复焦点时强制解除暂停，避免任何原因卡住的暂停状态导致时间冻结。
        if (renderer != null) renderer.setPaused(false);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (autoSaveTask != null) handler.removeCallbacks(autoSaveTask);
        if (deviceListener != null && inputManager != null) {
            inputManager.unregisterInputDeviceListener(deviceListener);
            deviceListener = null;
        }
        if (renderer != null) { EmuRenderer.detach(renderer); renderer.stop(); renderer.stopAudio(); }
        MgbaCore.nativeDeinit();
        sGameOn = false;
        sHwLast = ""; sHwLastBit = 0; sHwLastAt = 0L;
        sHwRaw = ""; sHwRawAt = 0L;
    }
}
