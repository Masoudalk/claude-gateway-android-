package com.claudegateway.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import com.claudegateway.core.Config;
import com.claudegateway.core.GatewayApp;
import com.claudegateway.core.LogBook;

import java.io.File;

/** Owns the loopback gateway for the lifetime of the foreground service. */
public final class GatewayService extends Service {
    public static final String ACTION_STOP = "com.claudegateway.app.STOP";
    private static final String CHANNEL = "gateway";
    private static final int NOTIF_ID = 1;
    private static volatile GatewayService current;
    private static volatile String lastError = "";

    private volatile GatewayApp app;
    private volatile boolean starting;
    private PowerManager.WakeLock wake;

    public static GatewayService current() {
        return current;
    }

    public static String lastError() {
        return lastError;
    }

    public static boolean isUp() {
        GatewayService s = current;
        return s != null && s.app != null && s.app.isRunning();
    }

    public static int activePort() {
        GatewayService s = current;
        return s != null && s.app != null ? s.app.port() : -1;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        current = this;
        createChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_ID, buildNotification("جارٍ التشغيل…", "بدء البوابة المحلية"));
        synchronized (this) {
            if (app != null && app.isRunning()) {
                updateNotification("تعمل على 127.0.0.1:" + app.port(), "Base URL: http://127.0.0.1:" + app.port());
                return START_STICKY;
            }
            if (starting) return START_STICKY;
            starting = true;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Config cfg = new Config(new File(getFilesDir(), "config.json"), new AndroidVault());
                    cfg.load();
                    LogBook log = new LogBook(new File(getFilesDir(), "requests.json"));
                    GatewayApp a = new GatewayApp(cfg, log, new com.claudegateway.core.Admin.Dashboard() {
                        @Override
                        public String html(String token) throws Exception {
                            return Assets.dashboard(GatewayService.this, token);
                        }
                    });
                    int port = a.start();
                    app = a;
                    lastError = "";
                    if (cfg.wakeLock()) acquireWake();
                    updateNotification("تعمل على 127.0.0.1:" + port, "Base URL: http://127.0.0.1:" + port);
                } catch (Throwable t) {
                    lastError = GatewayApp.friendly(t);
                    app = null;
                    updateNotification("تعذر التشغيل", lastError);
                } finally {
                    starting = false;
                }
            }
        }, "gateway-start").start();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        GatewayApp a = app;
        app = null;
        if (a != null) {
            try { a.stop(); } catch (Exception ignored) {}
            try { a.shutdown(); } catch (Exception ignored) {}
        }
        if (wake != null) {
            try { if (wake.isHeld()) wake.release(); } catch (Exception ignored) {}
            wake = null;
        }
        current = null;
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void acquireWake() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm == null) return;
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ClaudeGateway::gateway");
            wake.setReferenceCounted(false);
            wake.acquire();
        } catch (Exception ignored) {
            // The wake lock is a battery optimisation, not a correctness requirement.
        }
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL, "بوابة Claude", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("حالة البوابة المحلية");
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    private Notification buildNotification(String title, String text) {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, GatewayService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Action stopAction = new Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stop), "إيقاف", stopPi).build();
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_gateway)
                .setContentTitle("Claude Gateway")
                .setContentText(text)
                .setSubText(title)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(content)
                .addAction(stopAction)
                .build();
    }

    private void updateNotification(String title, String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(title, text));
        } catch (Exception ignored) {}
    }
}
