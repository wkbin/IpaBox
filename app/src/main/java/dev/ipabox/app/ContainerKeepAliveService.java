// SPDX-License-Identifier: GPL-3.0-or-later

package dev.ipabox.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.IBinder;

/**
 * Optional foreground service keeping the Darwin container warm in background for instant launches.
 */
public final class ContainerKeepAliveService extends Service {
    private static final String ACTION_START = "dev.ipabox.app.keepalive.START";
    private static final String ACTION_STOP = "dev.ipabox.app.keepalive.STOP";
    private static final String CHANNEL = "ipabox_container_alive";
    private static final int NOTIFICATION_ID = 3;

    private static volatile ContainerKeepAliveService instance;

    static void start(Context c) {
        try {
            c.startForegroundService(new Intent(c, ContainerKeepAliveService.class).setAction(ACTION_START));
        } catch (RuntimeException ignored) { }
    }

    static void stop(Context c) {
        try {
            c.startService(new Intent(c, ContainerKeepAliveService.class).setAction(ACTION_STOP));
        } catch (RuntimeException ignored) {
            stopRunningInstance();
        }
    }

    static void stopRunningInstance() {
        ContainerKeepAliveService svc = instance;
        if (svc != null) {
            svc.stopForeground(STOP_FOREGROUND_REMOVE);
            svc.stopSelf();
        }
    }

    static boolean isRunning() {
        return instance != null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            instance = null;
            new Thread(Kernel::shutdown, "keepalive-stop").start();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        instance = this;
        startForeground(NOTIFICATION_ID, notification());
        return START_NOT_STICKY;
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL,
                getString(R.string.notification_channel_keep_alive),
                NotificationManager.IMPORTANCE_LOW));

        PendingIntent openHome = PendingIntent.getActivity(
                this,
                20,
                new Intent(this, LauncherActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopIntent = PendingIntent.getService(
                this,
                21,
                new Intent(this, ContainerKeepAliveService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);

        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_monochrome)
                .setContentTitle(getString(R.string.notification_title_keep_alive))
                .setContentText(getString(R.string.notification_text_keep_alive))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openHome)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_launcher_monochrome),
                        getString(R.string.btn_stop_container),
                        stopIntent).build())
                .build();
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
