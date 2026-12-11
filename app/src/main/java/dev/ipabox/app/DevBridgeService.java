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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.io.IOException;

/**
 * Foreground service hosting {@link DevBridgeServer} while developer debugging is enabled.
 */
public final class DevBridgeService extends Service {
    private static final String TAG = "IpaBoxDev";
    private static final String ACTION_START = "dev.ipabox.app.devbridge.START";
    private static final String ACTION_STOP = "dev.ipabox.app.devbridge.STOP";
    private static final String ACTION_RESTART = "dev.ipabox.app.devbridge.RESTART";
    private static final String CHANNEL = "ipabox_dev_bridge";
    private static final int NOTIFICATION_ID = 2;

    private static volatile DevBridgeServer activeServer;
    private static volatile String activeBind;

    static void start(Context c) {
        c.startForegroundService(new Intent(c, DevBridgeService.class).setAction(ACTION_START));
    }

    static void stop(Context c) {
        c.startService(new Intent(c, DevBridgeService.class).setAction(ACTION_STOP));
    }

    static void restartIfRunning(Context c) {
        if (isRunning()) {
            c.startForegroundService(new Intent(c, DevBridgeService.class).setAction(ACTION_RESTART));
        }
    }

    static boolean isRunning() {
        return activeServer != null;
    }

    static String bindSummary(Context c) {
        if (activeBind != null) return activeBind;
        boolean lan = ContainerSettings.isDevBridgeLanAllowed(c);
        if (lan) {
            String ip = DevBridgeServer.findLanIpv4();
            if (ip != null) return ip + ":" + ContainerSettings.DEV_BRIDGE_PORT;
            return "0.0.0.0:" + ContainerSettings.DEV_BRIDGE_PORT;
        }
        return "127.0.0.1:" + ContainerSettings.DEV_BRIDGE_PORT;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? ACTION_START : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            ContainerSettings.setDevBridgeEnabled(this, false);
            stopBridge();
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_RESTART.equals(action)) {
            stopBridge();
        }
        startForeground(NOTIFICATION_ID, notification());
        if (activeServer == null) {
            startBridge();
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null && activeServer != null) {
                nm.notify(NOTIFICATION_ID, notification());
            }
        }
        return START_STICKY;
    }

    private void startBridge() {
        boolean lan = ContainerSettings.isDevBridgeLanAllowed(this);
        String token = ContainerSettings.getDevBridgeToken(this);
        int port = ContainerSettings.DEV_BRIDGE_PORT;
        DevBridgeServer srv = new DevBridgeServer(this, port, lan, token);
        try {
            srv.start();
            activeServer = srv;
            String lanIp = lan ? DevBridgeServer.findLanIpv4() : null;
            activeBind = (lan ? (lanIp != null ? lanIp : "0.0.0.0") : "127.0.0.1") + ":" + port;
        } catch (IOException e) {
            Log.e(TAG, "cannot start DevBridgeServer", e);
            activeServer = null;
            activeBind = null;
            ContainerSettings.setDevBridgeEnabled(this, false);
            new Handler(Looper.getMainLooper()).post(() -> Toast.makeText(
                    getApplicationContext(),
                    getString(R.string.settings_dev_start_failed, String.valueOf(e.getMessage())),
                    Toast.LENGTH_LONG).show());
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
    }

    private void stopBridge() {
        if (activeServer != null) {
            activeServer.stop();
            activeServer = null;
        }
        activeBind = null;
    }

    private Notification notification() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL,
                getString(R.string.notification_channel_dev_bridge),
                NotificationManager.IMPORTANCE_LOW));

        PendingIntent openSettings = PendingIntent.getActivity(
                this,
                10,
                new Intent(this, SettingsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopIntent = PendingIntent.getService(
                this,
                11,
                new Intent(this, DevBridgeService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE);

        String endpoint = bindSummary(this);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_stat_ipabox)
                .setLargeIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                .setContentTitle(getString(R.string.notification_title_dev_bridge))
                .setContentText(getString(R.string.notification_text_dev_bridge, endpoint))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openSettings)
                .addAction(new Notification.Action.Builder(
                        Icon.createWithResource(this, R.drawable.ic_stat_ipabox),
                        getString(R.string.btn_stop_container),
                        stopIntent).build())
                .build();
    }

    @Override
    public void onDestroy() {
        stopBridge();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
