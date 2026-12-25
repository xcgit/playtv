package com.ajidou.projectorassistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import androidx.core.app.NotificationCompat;

public class AssistantService extends Service {

    private static final String TAG = "AssistantService";
    private static final String CHANNEL_ID = "assistant_channel";
    private static final int NOTIF_ID = 1001;
    private static AssistantServer server;
    private static FastUploadServer fastUpload;
    private static WsUploadServer wsUpload;

    public static void queryState(Context context) {
        boolean running = server != null && server.isRunning();
        String url = "http://" + NetUtils.getLocalIp(context) + ":8899";
        Intent intent = new Intent(MainActivity.ACTION_STATE)
                .putExtra(MainActivity.EXTRA_RUNNING, running)
                .putExtra(MainActivity.EXTRA_URL, url);
        context.sendBroadcast(intent);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        Notification notif = buildNotification();
        startForeground(NOTIF_ID, notif);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (server == null || !server.isRunning()) {
            try {
                // 恢复上次设置的推流帧率
                try {
                    android.content.SharedPreferences sp = getSharedPreferences("emu", MODE_PRIVATE);
                    // 一次性默认配置迁移（与 EmulatorActivity 一致）：截图配置 + 60fps
                    if (!sp.getBoolean("defaults_v40", false)) {
                        sp.edit()
                                .putBoolean("showPad", true)
                                .putInt("padAlpha", 100)
                                .putInt("padScale", 100)
                                .putInt("padOffset", 0)
                                .putInt("filter", EmuRenderer.FILTER_SHARP)
                                .putInt("sharp", 2)
                                .putInt("speed", 1)
                                .putInt("fps", 60)
                                .putBoolean("defaults_v40", true)
                                .apply();
                    }
                    FrameCache.setTargetFps(sp.getInt("fps", 60));
                    EmuRenderer.setSharpGlobal(sp.getInt("sharp", 2));
                    EmuRenderer.setFilterGlobal(sp.getInt("filter", EmuRenderer.FILTER_SHARP));
                    EmuRenderer.setCrtGlobal(sp.getInt("crt", 0));
                    EmuRenderer.setRotationGlobal(sp.getInt("rotation", 0));
                } catch (Exception ignore) {}
                server = new AssistantServer(8899, this);
                server.start();
                fastUpload = new FastUploadServer(this);
                fastUpload.start();
                wsUpload = new WsUploadServer(this);
                wsUpload.start();
                Log.i(TAG, "HTTP server started on 8899, fast upload on " + FastUploadServer.PORT
                        + ", ws upload on " + WsUploadServer.PORT);
            } catch (Exception e) {
                Log.e(TAG, "Failed to start server", e);
            }
        }
        broadcastState();
        return START_STICKY;
    }

    private void broadcastState() {
        String url = "http://" + NetUtils.getLocalIp(this) + ":8899";
        Intent in = new Intent(MainActivity.ACTION_STATE)
                .putExtra(MainActivity.EXTRA_RUNNING, server != null && server.isRunning())
                .putExtra(MainActivity.EXTRA_URL, url);
        sendBroadcast(in);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW);
            channel.setDescription(getString(R.string.channel_desc));
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                        ? PendingIntent.FLAG_IMMUTABLE : 0));
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(getString(R.string.notify_title))
                .setContentText(getString(R.string.notify_text))
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    @Override
    public void onDestroy() {
        if (wsUpload != null) {
            wsUpload.stop();
            wsUpload = null;
        }
        if (fastUpload != null) {
            fastUpload.stop();
            fastUpload = null;
        }
        if (server != null) {
            server.stop();
            server = null;
        }
        broadcastState();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
