package com.ajidou.projectorassistant;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.ajidou.projectorassistant.AssistantServer.GameInfo;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int REQ_NOTIF = 1001;
    private static final int REQ_INSTALL = 1002;
    public static final String ACTION_STATE = "com.ajidou.projectorassistant.STATE";
    public static final String EXTRA_RUNNING = "running";
    public static final String EXTRA_URL = "url";

    private TextView tvStatus, tvAddress, tvHint;
    private Button btnToggle, btnCopy, btnRefreshGames;
    private ImageView ivQr;
    private LinearLayout gameList;
    private LinearLayout gameFilter;
    private String gameFilterKey = "all";
    private java.util.List<GameInfo> allGames = new java.util.ArrayList<>();
    private volatile boolean serviceRunning = false;

    private final BroadcastReceiver stateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (ACTION_STATE.equals(intent.getAction())) {
                serviceRunning = intent.getBooleanExtra(EXTRA_RUNNING, false);
                String url = intent.getStringExtra(EXTRA_URL);
                updateUi(url);
            }
        }
    };

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // 首页/映射核对：投影仪停在助手界面时也记录实体手柄按键（映射回显不只在游戏内生效）
        EmulatorActivity.probePadKey(this, event);
        return super.dispatchKeyEvent(event);
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tvStatus);
        tvAddress = findViewById(R.id.tvAddress);
        tvHint = findViewById(R.id.tvHint);
        btnToggle = findViewById(R.id.btnToggle);
        btnCopy = findViewById(R.id.btnCopy);
        btnRefreshGames = findViewById(R.id.btnRefreshGames);
        gameList = findViewById(R.id.gameList);
        gameFilter = findViewById(R.id.gameFilter);
        ivQr = findViewById(R.id.ivQr);

        btnToggle.setOnClickListener(v -> toggleService());
        btnCopy.setOnClickListener(v -> copyAddress());
        btnRefreshGames.setOnClickListener(v -> loadGames());

        checkPermissions();
        refreshAddress();
        // 服务默认开启：进入 App 自动拉起
        BootReceiver.startServiceSafely(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter filter = new IntentFilter(ACTION_STATE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(stateReceiver, filter);
        }
        AssistantService.queryState(this);
        loadGames();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(stateReceiver); } catch (Exception ignored) {}
    }

    private void checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
        }
        // Android 11+ 浏览公共目录需要"所有文件访问"权限
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                && !android.os.Environment.isExternalStorageManager()) {
            new AlertDialog.Builder(this)
                    .setTitle("需要文件访问权限")
                    .setMessage("为支持读取下载目录里的游戏 ROM、浏览文件（如下载目录中的 APK），请允许本应用管理所有文件。")
                    .setPositiveButton("去授权", (d, w) -> {
                        try {
                            Intent in = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:" + getPackageName()));
                            startActivity(in);
                        } catch (Exception e) {
                            startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                        }
                    })
                    .setNegativeButton("稍后", null)
                    .show();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls()) {
            new AlertDialog.Builder(this)
                    .setTitle("需要安装权限")
                    .setMessage("为支持从手机一键安装 APK，请允许本应用安装未知应用。")
                    .setPositiveButton("去设置", (d, w) -> {
                        Intent in = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName()));
                        try { startActivityForResult(in, REQ_INSTALL); }
                        catch (Exception e) { startActivity(new Intent(Settings.ACTION_SECURITY_SETTINGS)); }
                    })
                    .setNegativeButton("稍后", null)
                    .show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "通知权限已授予", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_INSTALL) {
            boolean ok = Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                    || getPackageManager().canRequestPackageInstalls();
            tvHint.setText(ok ? "安装权限已就绪，服务启动后即可用手机管理。"
                    : "未授予安装权限，APK 安装将被系统拦截。");
        }
    }

    private void toggleService() {
        if (serviceRunning) {
            stopService(new Intent(this, AssistantService.class));
            serviceRunning = false;
            updateUi(null);
            Toast.makeText(this, "服务已停止", Toast.LENGTH_SHORT).show();
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !getPackageManager().canRequestPackageInstalls()) {
                Toast.makeText(this, "请先在设置中允许安装未知应用", Toast.LENGTH_LONG).show();
                checkPermissions();
                return;
            }
            Intent intent = new Intent(this, AssistantService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
            Toast.makeText(this, "服务启动中…", Toast.LENGTH_SHORT).show();
        }
    }

    private void refreshAddress() {
        String ip = NetUtils.getLocalIp(this);
        String url = "http://" + ip + ":8899";
        tvAddress.setText(url);
        generateQr(url);
    }

    private void updateUi(String url) {
        if (serviceRunning) {
            tvStatus.setText("● 运行中");
            tvStatus.setTextColor(0xFF10B981);
            btnToggle.setText("停止服务");
            if (url != null && !url.isEmpty()) {
                tvAddress.setText(url);
                generateQr(url);
            } else {
                refreshAddress();
            }
        } else {
            tvStatus.setText("● 未启动");
            tvStatus.setTextColor(0xFFEF4444);
            btnToggle.setText("启动服务");
        }
    }

    /** 加载游戏列表：复用服务端扫描逻辑，按模拟器类型分组，点条目直接启动内置模拟器 */
    private void loadGames() {
        if (gameList == null) return;
        try {
            allGames = AssistantServer.scanGames(this, null, null);
        } catch (Exception e) {
            allGames = new java.util.ArrayList<>();
        }
        renderGameFilter();
        renderGameList();
    }

    /** 平台顺序与展示信息 */
    private static final String[] PLAT_KEYS = {"gba", "psp", "ps1", "n64"};
    private static final String[] PLAT_NAMES = {"GBA 掌机", "PSP 掌机", "PS1 主机", "N64 主机"};
    private static final String[] PLAT_ICONS = {"🟢", "🟣", "🔴", "🟡"};
    private static final int[] PLAT_COLORS = {0xFF059669, 0xFF5B4FD6, 0xFFDC2626, 0xFFD97706};

    private static String platKey(GameInfo g) {
        if (g.platform != null) return g.platform;
        String n = g.name == null ? "" : g.name.toLowerCase();
        String ext = n.contains(".") ? n.substring(n.lastIndexOf('.') + 1) : "";
        return AssistantServer.platformOfExt(ext);
    }

    /** 渲染顶部分类条：全部 + 各平台，带数量；遥控器可点选 */
    private void renderGameFilter() {
        if (gameFilter == null) return;
        gameFilter.removeAllViews();
        int[] counts = new int[PLAT_KEYS.length];
        for (GameInfo g : allGames) {
            String k = platKey(g);
            for (int i = 0; i < PLAT_KEYS.length; i++) if (PLAT_KEYS[i].equals(k)) counts[i]++;
        }
        addFilterChip("all", "全部", allGames.size(), 0xFF4F46E5);
        for (int i = 0; i < PLAT_KEYS.length; i++) {
            addFilterChip(PLAT_KEYS[i], PLAT_NAMES[i], counts[i], PLAT_COLORS[i]);
        }
    }

    private void addFilterChip(final String key, String label, int count, int color) {
        TextView chip = new TextView(this);
        chip.setText(label + "  " + count);
        chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
        chip.setTextColor(0xFFFFFFFF);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(14), dp(8), dp(14), dp(8));
        chip.setClickable(true);
        chip.setFocusable(true);
        chip.setBackground(chipBg(key.equals(gameFilterKey) ? color : 0xFF2B334C));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(8);
        chip.setLayoutParams(lp);
        chip.setOnClickListener(v -> {
            gameFilterKey = key;
            renderGameFilter();
            renderGameList();
        });
        gameFilter.addView(chip);
    }

    /** 渲染游戏列表：按当前分类过滤，按平台分组，列表行样式 + 醒目遥控焦点边框 */
    private void renderGameList() {
        gameList.removeAllViews();
        if (allGames.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("还没有游戏。把 ROM 拷进 Download 目录，或用手机上传后点「刷新」。");
            empty.setTextColor(0xFF9AA3BA);
            empty.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setPadding(0, dp(6), 0, dp(6));
            gameList.addView(empty);
            return;
        }
        final String filter = gameFilterKey;
        boolean anyGroup = false;
        for (int i = 0; i < PLAT_KEYS.length; i++) {
            final String pk = PLAT_KEYS[i];
            if (!"all".equals(filter) && !filter.equals(pk)) continue;
            java.util.List<GameInfo> group = new java.util.ArrayList<>();
            for (GameInfo g : allGames) if (pk.equals(platKey(g))) group.add(g);
            if (group.isEmpty()) continue;
            anyGroup = true;
            // 分组标题
            TextView head = new TextView(this);
            head.setText(PLAT_ICONS[i] + "  " + PLAT_NAMES[i] + "   ·   " + group.size() + " 款");
            head.setTextColor(0xFFEFF1F7);
            head.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
            head.setTypeface(null, android.graphics.Typeface.BOLD);
            head.setPadding(dp(2), dp(10), dp(2), dp(6));
            gameList.addView(head);
            for (final GameInfo g : group) {
                LinearLayout item = new LinearLayout(this);
                item.setOrientation(LinearLayout.HORIZONTAL);
                item.setGravity(Gravity.CENTER_VERTICAL);
                item.setClickable(true);
                item.setFocusable(true);
                item.setBackground(gameItemBg());
                item.setPadding(dp(12), dp(11), dp(12), dp(11));
                LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                ilp.bottomMargin = dp(8);
                item.setLayoutParams(ilp);
                // 遥控器聚焦时整行浮起 + 高亮边框，一目了然
                item.setOnFocusChangeListener((v, hasFocus) -> {
                    v.setElevation(hasFocus ? dp(8) : 0);
                    v.setTranslationZ(hasFocus ? dp(6) : 0);
                });

                TextView icon = new TextView(this);
                icon.setText("🕹️");
                icon.setTextSize(24);
                icon.setPadding(0, 0, dp(10), 0);
                item.addView(icon);

                LinearLayout txt = new LinearLayout(this);
                txt.setOrientation(LinearLayout.VERTICAL);
                txt.setLayoutParams(new LinearLayout.LayoutParams(0,
                        LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
                TextView title = new TextView(this);
                String mark = g.played > 0 ? "  ·  最近玩过" : "";
                title.setText(g.title + mark);
                title.setTextColor(0xFFEFF1F7);
                title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15);
                title.setSingleLine(true);
                title.setEllipsize(android.text.TextUtils.TruncateAt.END);
                TextView meta = new TextView(this);
                meta.setText((g.size / 1024 / 1024) + "." + ((g.size / 1024) % 1024) + " MB"
                        + (g.cover != null ? "  ·  有封面" : ""));
                meta.setTextColor(0xFF9AA3BA);
                meta.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11);
                txt.addView(title);
                txt.addView(meta);
                item.addView(txt);

                TextView play = new TextView(this);
                play.setText("▶ 玩");
                play.setTextColor(0xFFFFFFFF);
                play.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
                play.setBackground(copyBtnBg());
                play.setPadding(dp(12), dp(6), dp(12), dp(6));
                item.addView(play);

                item.setOnClickListener(v -> playGame(g));
                gameList.addView(item);
            }
        }
        if (!anyGroup) {
            TextView empty = new TextView(this);
            empty.setText("这个分类下还没有游戏。把对应 ROM 拷进 Download 目录后点「刷新」。");
            empty.setTextColor(0xFF9AA3BA);
            empty.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setPadding(0, dp(6), 0, dp(6));
            gameList.addView(empty);
        }
    }

    private android.graphics.drawable.Drawable chipBg(int color) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(16));
        return d;
    }

    /** 启动游戏（同 Web 端逻辑：记录最近游玩 + 打开模拟器） */
    private void playGame(GameInfo g) {
        try {
            File rom = new File(g.path);
            if (!rom.isFile()) {
                Toast.makeText(this, "游戏文件不存在", Toast.LENGTH_SHORT).show();
                loadGames();
                return;
            }
            AssistantServer.markPlayed(this, g.name);
            Intent intent = new Intent(this, EmulatorActivity.class);
            intent.putExtra("rom", g.path);
            startActivity(intent);
        } catch (Exception e) {
            Toast.makeText(this, "启动失败：" + e.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private android.graphics.drawable.Drawable gameItemBg() {
        android.graphics.drawable.StateListDrawable d = new android.graphics.drawable.StateListDrawable();
        // 遥控器聚焦：醒目粗亮边框 + 深紫底
        android.graphics.drawable.GradientDrawable focused = new android.graphics.drawable.GradientDrawable();
        focused.setColor(0xFF2A3050);
        focused.setCornerRadius(dp(12));
        focused.setStroke(dp(3), 0xFF818CF8);
        d.addState(new int[]{android.R.attr.state_focused}, focused);
        // 按下态
        android.graphics.drawable.GradientDrawable pressed = new android.graphics.drawable.GradientDrawable();
        pressed.setColor(0xFF373F6B);
        pressed.setCornerRadius(dp(12));
        pressed.setStroke(dp(3), 0xFF6366F1);
        d.addState(new int[]{android.R.attr.state_pressed}, pressed);
        // 默认
        android.graphics.drawable.GradientDrawable normal = new android.graphics.drawable.GradientDrawable();
        normal.setColor(0xFF222940);
        normal.setCornerRadius(dp(12));
        normal.setStroke(dp(1), 0xFF323B57);
        d.addState(new int[]{}, normal);
        return d;
    }

    private android.graphics.drawable.Drawable copyBtnBg() {
        return roundedBg(0xFF4F46E5);
    }

    private android.graphics.drawable.Drawable roundedBg(int color) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(10));
        return d;
    }

    private int dp(int v) {
        return (int) android.util.TypedValue.applyDimension(
                android.util.TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void copyAddress() {
        String url = tvAddress.getText().toString();
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(android.content.ClipData.newPlainText("地址", url));
        Toast.makeText(this, "地址已复制", Toast.LENGTH_SHORT).show();
    }

    private void generateQr(String text) {
        try {
            Map<EncodeHintType, Object> hints = new HashMap<>();
            hints.put(EncodeHintType.CHARACTER_SET, "UTF-8");
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.MARGIN, 1);
            BitMatrix matrix = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 512, 512, hints);
            int w = matrix.getWidth(), h = matrix.getHeight();
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565);
            int[] pixels = new int[w * h];
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    pixels[y * w + x] = matrix.get(x, y) ? 0xFF1F2430 : 0xFFFFFFFF;
                }
            }
            bmp.setPixels(pixels, 0, w, 0, 0, w, h);
            ivQr.setImageBitmap(bmp);
        } catch (WriterException e) {
            ivQr.setImageResource(android.R.drawable.ic_dialog_alert);
        }
    }
}
