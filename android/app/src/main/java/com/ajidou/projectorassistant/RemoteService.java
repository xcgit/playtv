package com.ajidou.projectorassistant;

import android.accessibilityservice.AccessibilityService;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Toast;

/** 手机浏览器遥控投影仪：通过无障碍服务执行系统级动作（返回/Home/最近任务等）。
 *  音量用 AudioManager，无需无障碍即可调节。 */
public class RemoteService extends AccessibilityService {
    private static final String TAG = "RemoteService";
    private static volatile RemoteService instance;
    private static final Handler main = new Handler(Looper.getMainLooper());

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { /* 不需要监听事件 */ }

    @Override
    public void onInterrupt() { }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
    }

    /** 无障碍服务是否已开启 */
    public static boolean isEnabled(Context ctx) {
        if (instance != null) return true;
        try {
            String flat = Settings.Secure.getString(ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(flat)) return false;
            String target = ctx.getPackageName() + "/" + RemoteService.class.getName();
            for (String s : flat.split(":")) {
                if (s.equalsIgnoreCase(target)) return true;
            }
        } catch (Exception e) { }
        return false;
    }

    /** 打开系统无障碍设置页，引导用户手动开启 */
    public static void openAccessibilitySettings(Context ctx) {
        try {
            Intent it = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(it);
        } catch (Exception e) {
            Toast.makeText(ctx, "请到 设置→无障碍 中开启投影仪助手", Toast.LENGTH_LONG).show();
        }
    }

    // ---------- 系统动作（需无障碍） ----------
    private static boolean globalAction(final int action) {
        final RemoteService s = instance;
        if (s == null) return false;
        main.post(() -> {
            try { s.performGlobalAction(action); }
            catch (Exception e) { Log.e(TAG, "globalAction error", e); }
        });
        return true;
    }

    public static boolean home()    { return globalAction(AccessibilityService.GLOBAL_ACTION_HOME); }
    public static boolean back()    { return globalAction(AccessibilityService.GLOBAL_ACTION_BACK); }
    public static boolean recents() { return globalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); }
    public static boolean notifications() {
        return globalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
    }
    public static boolean quickSettings() {
        return globalAction(Build.VERSION.SDK_INT >= 24
                ? AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
                : AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
    }
    public static boolean powerDialog() {
        return globalAction(Build.VERSION.SDK_INT >= 28
                ? AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
                : AccessibilityService.GLOBAL_ACTION_HOME);
    }
    public static boolean lockScreen() {
        return globalAction(Build.VERSION.SDK_INT >= 28
                ? AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN
                : AccessibilityService.GLOBAL_ACTION_HOME);
    }

    // ---------- 音量（无需无障碍） ----------
    public static boolean volumeUp(Context ctx)   { return adjustVolume(ctx, AudioManager.ADJUST_RAISE); }
    public static boolean volumeDown(Context ctx) { return adjustVolume(ctx, AudioManager.ADJUST_LOWER); }
    public static boolean volumeMute(Context ctx) { return adjustVolume(ctx, AudioManager.ADJUST_TOGGLE_MUTE); }
    private static boolean adjustVolume(Context ctx, int how) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, how,
                    AudioManager.FX_FOCUS_NAVIGATION_UP);
            return true;
        } catch (Exception e) { Log.e(TAG, "volume error", e); return false; }
    }

    // ---------- 媒体播放控制（无需无障碍，系统公开 API） ----------
    public static boolean mediaKey(Context ctx, int keyCode) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            KeyEvent down = new KeyEvent(KeyEvent.ACTION_DOWN, keyCode);
            KeyEvent up = new KeyEvent(KeyEvent.ACTION_UP, keyCode);
            am.dispatchMediaKeyEvent(down);
            am.dispatchMediaKeyEvent(up);
            return true;
        } catch (Exception e) { Log.e(TAG, "mediaKey error", e); return false; }
    }
    public static boolean playPause(Context ctx) { return mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE); }
    public static boolean mediaNext(Context ctx) { return mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_NEXT); }
    public static boolean mediaPrev(Context ctx) { return mediaKey(ctx, KeyEvent.KEYCODE_MEDIA_PREVIOUS); }

    /** 获取媒体音量 [0,max] 与当前值，供 UI 显示进度 */
    public static String volumeInfo(Context ctx) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            return "{\"ok\":true,\"cur\":" + cur + ",\"max\":" + max + "}";
        } catch (Exception e) { return "{\"ok\":false}"; }
    }

    /** 设置媒体音量到指定值 */
    public static boolean setVolume(Context ctx, int val) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            if (val < 0) val = 0; if (val > max) val = max;
            am.setStreamVolume(AudioManager.STREAM_MUSIC, val, 0);
            return true;
        } catch (Exception e) { return false; }
    }
}
