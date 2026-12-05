package com.zaa.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps the phone's relay running while a TV plays from it, even with the app in the background:
 * a "Casting to <TV>" notification with a Stop button, and Wi-Fi kept awake.
 */
public class RelayService extends Service {
    private static final String CHANNEL = "casting";
    private static final String ACTION_STOP = "com.zaa.player.STOP_CASTING";
    private static final String EXTRA_TV = "tv";
    private WifiManager.WifiLock wifiLock;

    static void start(Context c, String tvName) {
        Intent i = new Intent(c, RelayService.class).putExtra(EXTRA_TV, tvName);
        try {
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (RuntimeException e) {
            AppLog.w("cast", "couldn't keep casting in the background: " + e.getClass().getSimpleName());
        }
    }

    static void stop(Context c) {
        c.stopService(new Intent(c, RelayService.class));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            CastController.stop(getApplicationContext());
            stopSelf();
            return START_NOT_STICKY;
        }
        String tv = intent != null ? intent.getStringExtra(EXTRA_TV) : null;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Casting to a TV",
                    NotificationManager.IMPORTANCE_LOW));
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
        }
        int piFlags = Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, RelayService.class).setAction(ACTION_STOP), piFlags);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Casting to " + (tv != null ? tv : "TV"))
                .setContentText("abah2jer is sending the stream from this phone. Keep it on the same Wi-Fi.")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(android.R.drawable.ic_media_pause, "Stop casting", stop).build());
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(42, b.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(42, b.build());
            }
        } catch (RuntimeException e) {
            AppLog.w("cast", "background casting not allowed: " + e.getClass().getSimpleName());
        }
        if (wifiLock == null) {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "abah2jer:cast");
                wifiLock.setReferenceCounted(false);
                wifiLock.acquire();
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        wifiLock = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
