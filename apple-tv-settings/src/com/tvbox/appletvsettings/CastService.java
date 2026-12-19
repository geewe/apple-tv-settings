package com.tvbox.appletvsettings;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;

/** Keeps the DLNA renderer alive in the background. */
public class CastService extends Service {
    static final String CHANNEL = "cast_receiver";
    static final int NOTI_ID = 4201;

    static void startIfEnabled(Context ctx) {
        boolean enabled = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE).getBoolean("dlna_enabled", true);
        if (!enabled) return;
        try {
            Intent i = new Intent(ctx, CastService.class);
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i); else ctx.startService(i);
        } catch (Throwable ignore) {}
    }

    @Override public void onCreate() {
        super.onCreate();
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "推送与投屏", NotificationManager.IMPORTANCE_LOW);
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
            b.setContentTitle("推送与投屏")
                    .setContentText("DLNA 媒体接收已开启")
                    .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                    .setOngoing(true);
            startForeground(NOTI_ID, b.build());
        } catch (Throwable e) {
            android.util.Log.w("CastService", "startForeground failed", e);
            stopSelf();
            return;
        }
        DlnaServer srv = DlnaServer.get();
        if (srv == null) srv = new DlnaServer(this);
        if (!srv.isRunning()) {
            boolean nameSaved = false;
            String name = getSharedPreferences("settings", MODE_PRIVATE).getString("dlna_name", "");
            if (name != null && !name.isEmpty()) srv.setFriendlyName(name);
            srv.start();
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        super.onDestroy();
        // keep server until process dies
    }
}
