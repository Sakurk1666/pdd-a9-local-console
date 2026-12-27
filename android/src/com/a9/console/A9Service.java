package com.a9.console;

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
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

/** Keeps the camera session and HTTP console alive as a foreground service. */
public class A9Service extends Service {
    static final String CHANNEL = "a9_console";
    static final int NOTIF_ID = 1001;
    CameraClient client;
    WebServer web;
    PowerManager.WakeLock wakeLock;
    WifiManager.WifiLock wifiLock;
    Handler handler;
    volatile boolean started = false;

    final Runnable updater = new Runnable() {
        @Override public void run() {
            if (!started) return;
            refreshNetwork();
            updateNotification();
            handler.postDelayed(this, 3000);
        }
    };

    /** Without internet on the camera AP, unbound sockets get ENETUNREACH; bind to the Wi-Fi network. */
    void refreshNetwork() {
        try {
            android.net.ConnectivityManager cm = (android.net.ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            android.net.Network chosen = null;
            android.net.Network fallback = null;
            for (android.net.Network n : cm.getAllNetworks()) {
                android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
                if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue;
                if (fallback == null) fallback = n;
                android.net.LinkProperties lp = cm.getLinkProperties(n);
                boolean match = false;
                if (lp != null) {
                    for (android.net.LinkAddress la : lp.getLinkAddresses()) {
                        String ip = la.getAddress().getHostAddress();
                        if (ip != null && ip.startsWith("192.168.9.")) { match = true; break; }
                    }
                }
                chosen = match ? n : (chosen == null ? chosen : chosen);
                if (match) break;
            }
            CameraClient.wifiNetwork = chosen != null ? chosen : fallback;
        } catch (Throwable t) {
            CameraClient.log("refreshNetwork failed: " + t);
        }
    }

    @Override public void onCreate() {
        super.onCreate();
        handler = new Handler(Looper.getMainLooper());
        createChannel();
        refreshNetwork();
        client = new CameraClient(getFilesDir());
        web = new WebServer(client, this);
        acquireLocks();
        client.stateListener = this::updateNotification;
        started = true;
        startForegroundCompat();
        client.start();
        web.start();
        handler.postDelayed(updater, 1500);
        CameraClient.log("service created");
    }

    private void acquireLocks() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "a9:console");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Throwable t) {
            CameraClient.log("wake lock failed: " + t);
        }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "a9:wifi");
            wifiLock.setReferenceCounted(false);
            wifiLock.acquire();
        } catch (Throwable t) {
            CameraClient.log("wifi lock failed: " + t);
        }
    }

    private void createChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        NotificationChannel ch = new NotificationChannel(CHANNEL, "A9 控制台", NotificationManager.IMPORTANCE_LOW);
        ch.setDescription("摄像头画面服务运行状态");
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    private String statusText() {
        String ip = WebServer.lanIp();
        String url = ip == null ? "等待连接摄像头热点" : "http://" + ip + ":" + WebServer.PORT + "/";
        return url + (client.connected ? " · 画面在线" : " · 等待摄像头");
    }

    private Notification buildNotification() {
        Intent it = new Intent(this, MainActivity.class);
        it.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, it, flags);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setContentTitle("A9 控制台运行中")
                .setContentText(statusText())
                .setStyle(new Notification.BigTextStyle().bigText(statusText() + "\n主手机连同一个摄像头热点，用浏览器打开上面的地址。"))
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
    }

    private void startForegroundCompat() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            nm.notify(NOTIF_ID, buildNotification());
        } catch (Throwable t) {
            CameraClient.log("notify failed: " + t);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override public void onDestroy() {
        started = false;
        if (handler != null) handler.removeCallbacks(updater);
        try { if (web != null) web.stop(); } catch (Throwable ignored) {}
        try { if (client != null) client.closeAll(); } catch (Throwable ignored) {}
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        try { if (wifiLock != null && wifiLock.isHeld()) wifiLock.release(); } catch (Throwable ignored) {}
        CameraClient.log("service destroyed");
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }
}
