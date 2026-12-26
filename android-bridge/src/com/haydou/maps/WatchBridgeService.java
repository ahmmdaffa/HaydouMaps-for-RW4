package com.haydou.maps;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.content.Intent;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Base64;

import com.haydou.maps.spp.Crypto;
import com.haydou.maps.spp.WatchSession;

import org.json.JSONObject;

import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground service maintaining direct Classic Bluetooth SPP V1 link to Redmi Watch 4,
 * streaming Google Maps turn-by-turn text + live rendered OSM JPEG maps over @system.interconnect.
 */
public class WatchBridgeService extends Service implements LocationListener {
    public static final String ACTION_START = "com.haydou.maps.START";
    public static final String ACTION_STOP = "com.haydou.maps.STOP";
    public static final String ACTION_PUSH_NAV = "com.haydou.maps.PUSH_NAV";
    public static final String ACTION_PUSH_CLEAR = "com.haydou.maps.PUSH_CLEAR";
    public static final String ACTION_PUSH_THEME = "com.haydou.maps.PUSH_THEME";
    public static final String ACTION_START_DEMO = "com.haydou.maps.START_DEMO";
    public static final String ACTION_START_ROUTE = "com.haydou.maps.START_ROUTE";
    public static final String EXTRA_DEST = "extra_dest";

    private static final String CHANNEL_ID = "haydou_maps_bridge";
    private static final int NOTIF_ID = 4401;
    private static final String WATCH_PKG = "com.haydou.maps";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final int CHUNK_B64_SIZE = 780;

    private final ExecutorService btWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService mapWorker = Executors.newSingleThreadExecutor();
    private final AtomicInteger mapIdSeq = new AtomicInteger(1);

    private volatile WatchSession session;
    private volatile WatchSession.AppRef watchApp;
    private volatile boolean running = false;
    private volatile boolean demoActive = false;
    private volatile long lastMapSentAt = 0;
    private volatile double lastMapLat = 0;
    private volatile double lastMapLon = 0;
    private volatile long lastRenderedMapVer = -1;

    private LocationManager locationManager;
    private PowerManager.WakeLock wakeLock;
    private Thread loopThread;

    @Override
    public void onCreate() {
        super.onCreate();
        NavState.loadPrefs(this);
        createNotifChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent != null && intent.getAction() != null) ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            demoActive = false;
            running = false;
            disconnectWatch();
            stopLocation();
            releaseWakeLock();
            NavState.serviceRunning = false;
            NavState.watchConnected = false;
            NavState.connectionStatus = "Terputus";
            NavState.addLog("Layanan dihentikan");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForeground(NOTIF_ID, buildNotification("Menyambungkan ke Redmi Watch 4..."));
        acquireWakeLock();
        NavState.serviceRunning = true;
        startLocation();

        if (!running) {
            running = true;
            startWatchLoop();
        }

        if (ACTION_PUSH_NAV.equals(action)) {
            demoActive = false;
            btWorker.execute(this::sendCurrentNavSafe);
            scheduleMapRender(false);
        } else if (ACTION_PUSH_CLEAR.equals(action)) {
            demoActive = false;
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"clear\"}"));
        } else if (ACTION_PUSH_THEME.equals(action)) {
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"theme\",\"day\":" + (NavState.isDayTheme ? 1 : 0) + "}"));
            scheduleMapRender(true);
        } else if (ACTION_START_DEMO.equals(action)) {
            startDemoSequence();
        } else if (ACTION_START_ROUTE.equals(action)) {
            String dest = intent.getStringExtra(EXTRA_DEST);
            if (dest != null && !dest.trim().isEmpty()) {
                startDestinationRoute(dest.trim());
            }
        }

        return START_STICKY;
    }

    private void startWatchLoop() {
        loopThread = new Thread(() -> {
            while (running) {
                try {
                    if (session == null || !session.isAlive()) {
                        connectAndAuth();
                    }
                    if (session != null && session.isAlive() && (NavState.isLive || NavState.isDemo)) {
                        long now = System.currentTimeMillis();
                        if (now - lastMapSentAt > 3800) {
                            scheduleMapRender(false);
                        }
                    }
                    Thread.sleep(1500);
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable t) {
                    NavState.watchConnected = false;
                    NavState.connectionStatus = "Gagal: " + t.getMessage();
                    NavState.addLog("Koneksi gagal: " + t.getMessage());
                    updateNotification("Menyambung ulang ke Redmi Watch 4...");
                    disconnectWatch();
                    try { Thread.sleep(3500); } catch (InterruptedException ignored) { break; }
                }
            }
        }, "haydou-bt-loop");
        loopThread.start();
    }

    private void connectAndAuth() throws Exception {
        String mac = NavState.getSavedMac(this);
        String keyHex = NavState.getSavedAuthKey(this);
        if (mac.isEmpty() || keyHex.isEmpty()) {
            NavState.connectionStatus = "Isi jam & Auth Key dulu";
            NavState.notifyUi();
            Thread.sleep(2500);
            return;
        }

        byte[] keyBytes = Crypto.unhex(keyHex);
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            throw new Exception("Bluetooth HP mati");
        }

        NavState.connectionStatus = "Menghubungkan Bluetooth...";
        NavState.addLog("Menyambung SPP V1 ke " + mac + "...");
        BluetoothDevice device = adapter.getRemoteDevice(mac);
        BluetoothSocket socket = null;
        try {
            socket = device.createRfcommSocketToServiceRecord(SPP_UUID);
            socket.connect();
        } catch (Throwable primaryErr) {
            try { if (socket != null) socket.close(); } catch (Throwable ignored) {}
            socket = device.createInsecureRfcommSocketToServiceRecord(SPP_UUID);
            socket.connect();
        }

        final BluetoothSocket finalSock = socket;
        WatchSession sess = new WatchSession(
                finalSock.getInputStream(),
                finalSock.getOutputStream(),
                finalSock,
                new WatchSession.Listener() {
                    @Override
                    public void onLog(String msg) {
                        NavState.addLog(msg);
                    }

                    @Override
                    public void onWatchAppMessage(String pkg, String text) {
                        handleWatchIncoming(text);
                    }

                    @Override
                    public void onDisconnected(String reason) {
                        NavState.watchConnected = false;
                        NavState.connectionStatus = "Terputus: " + (reason != null ? reason : "Bluetooth");
                        NavState.addLog("Bluetooth terputus: " + reason);
                        updateNotification("Menyambung ulang ke Redmi Watch 4...");
                    }
                });

        sess.authenticate(keyBytes, Build.VERSION.SDK_INT, Build.MODEL);
        WatchSession.AppRef app = sess.findInstalledApp(WATCH_PKG);
        if (app == null) {
            sess.close();
            throw new Exception("HaydouMaps.rpk belum terpasang di Redmi Watch 4");
        }

        NavState.addLog("Aplikasi ditemukan di jam: " + app.name + " (" + app.pkg + ")");
        sess.launchApp(app);
        session = sess;
        watchApp = app;
        NavState.watchConnected = true;
        NavState.connectionStatus = "Terhubung ke Redmi Watch 4";
        updateNotification("Terhubung ke Redmi Watch 4 (Siap)");
        NavState.notifyUi();

        // Sync initial state right after launching
        Thread.sleep(350);
        sendCurrentNavSafe();
        if (NavState.isLive || NavState.isDemo) {
            scheduleMapRender(true);
        }
    }

    private void handleWatchIncoming(String text) {
        try {
            JSONObject obj = new JSONObject(text);
            String t = obj.optString("t", "");
            if ("theme".equals(t) || "hello".equals(t)) {
                boolean day = obj.optInt("day", 0) == 1;
                NavState.setDayTheme(this, day);
                NavState.addLog("Jam memilih tema: " + (day ? "SIANG" : "MALAM"));
                btWorker.execute(this::sendCurrentNavSafe);
                scheduleMapRender(true);
            }
        } catch (Throwable ignored) {}
    }

    private void sendCurrentNavSafe() {
        try {
            JSONObject j = new JSONObject();
            j.put("t", "nav");
            j.put("live", NavState.isLive ? 1 : 0);
            j.put("demo", NavState.isDemo ? 1 : 0);
            j.put("dir", NavState.direction);
            j.put("dist", NavState.distance);
            j.put("instr", NavState.instruction);
            j.put("eta", NavState.eta);
            j.put("day", NavState.isDayTheme ? 1 : 0);
            sendRawJsonSafe(j.toString());
        } catch (Throwable ignored) {}
    }

    private void sendRawJsonSafe(String json) {
        WatchSession sess = session;
        WatchSession.AppRef app = watchApp;
        if (sess == null || app == null || !sess.isAlive()) return;
        try {
            sess.sendAppMessage(app, json);
        } catch (Throwable t) {
            NavState.addLog("Gagal kirim data ke jam: " + t.getMessage());
        }
    }

    private void scheduleMapRender(boolean force) {
        mapWorker.execute(() -> {
            WatchSession sess = session;
            WatchSession.AppRef app = watchApp;
            if (sess == null || app == null || !sess.isAlive()) return;

            long now = System.currentTimeMillis();
            double lat = NavState.gpsLat;
            double lon = NavState.gpsLon;
            boolean moved = Math.abs(lat - lastMapLat) > 0.00008 || Math.abs(lon - lastMapLon) > 0.00008;
            boolean verChanged = (lastRenderedMapVer != NavState.mapVersion);
            if (!force && !moved && !verChanged && (now - lastMapSentAt) < 8000) return;

            byte[] jpeg = MapRenderer.renderMapJpeg(
                    lat, lon, NavState.gpsBearing,
                    NavState.routePoints, NavState.destPoint, NavState.isDayTheme);
            if (jpeg == null || jpeg.length < 100) return;

            lastMapSentAt = System.currentTimeMillis();
            lastMapLat = lat;
            lastMapLon = lon;
            lastRenderedMapVer = NavState.mapVersion;

            String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
            int total = (b64.length() + CHUNK_B64_SIZE - 1) / CHUNK_B64_SIZE;
            int id = mapIdSeq.getAndIncrement();

            btWorker.execute(() -> {
                WatchSession s = session;
                WatchSession.AppRef a = watchApp;
                if (s == null || a == null || !s.isAlive()) return;
                try {
                    s.sendAppMessage(a, "{\"t\":\"ms\",\"id\":" + id + ",\"n\":" + total + "}");
                    for (int i = 0; i < total; i++) {
                        int st = i * CHUNK_B64_SIZE;
                        int en = Math.min(b64.length(), st + CHUNK_B64_SIZE);
                        String chunk = b64.substring(st, en);
                        s.sendAppMessage(a, "{\"t\":\"mc\",\"id\":" + id + ",\"i\":" + i + ",\"b\":\"" + chunk + "\"}");
                        Thread.sleep(22);
                    }
                    s.sendAppMessage(a, "{\"t\":\"me\",\"id\":" + id + "}");
                    NavState.addLog(String.format(Locale.US, "Peta terkirim (%.1f KB, %d paket)", jpeg.length / 1024f, total));
                } catch (Throwable t) {
                    NavState.addLog("Gagal kirim peta: " + t.getMessage());
                }
            });
        });
    }

    private void startDestinationRoute(String query) {
        demoActive = false;
        mapWorker.execute(() -> {
            NavState.addLog("Mencari tujuan: " + query);
            MapRenderer.LatLng dest = MapRenderer.resolveDestination(query, NavState.gpsLat, NavState.gpsLon);
            if (dest == null) {
                NavState.addLog("Tujuan tidak ditemukan: " + query);
                return;
            }
            NavState.destPoint = dest;
            NavState.destLabel = query;
            MapRenderer.RouteResult rr = MapRenderer.fetchRoute(
                    NavState.gpsLat, NavState.gpsLon, dest.lat, dest.lon, query);
            if (rr != null && rr.points.size() >= 2) {
                NavState.routePoints = rr.points;
                String distStr = rr.distanceMeters >= 1000
                        ? String.format(Locale.US, "%.1f km", rr.distanceMeters / 1000.0)
                        : String.format(Locale.US, "%d m", Math.round(rr.distanceMeters));
                long mins = Math.max(1, Math.round(rr.durationSeconds / 60.0));
                String etaStr = mins + " mnt \u00b7 " + distStr;
                NavState.mapVersion++;
                NavState.updateNav(true, false, "STRAIGHT", distStr, "Menuju " + query, etaStr);
                NavState.addLog("Rute OSRM siap: " + etaStr + " (" + rr.points.size() + " titik)");
                btWorker.execute(this::sendCurrentNavSafe);
                scheduleMapRender(true);
            } else {
                NavState.addLog("OSRM gagal menghitung rute, tetap mengirim posisi peta");
                NavState.mapVersion++;
                scheduleMapRender(true);
            }
        });
    }

    private void startDemoSequence() {
        demoActive = true;
        List<MapRenderer.LatLng> demoRoute = MapRenderer.buildDemoRoute();
        NavState.routePoints = demoRoute;
        NavState.destPoint = demoRoute.get(demoRoute.size() - 1);
        NavState.addLog("Memulai simulasi DEMO ke Redmi Watch 4...");

        new Thread(() -> {
            Object[][] steps = new Object[][]{
                    {"RIGHT", "150 m", "Jl. Jend. Sudirman", "14 mnt \u00b7 4.2 km", -6.2050, 106.8225, 0f},
                    {"STRAIGHT", "650 m", "Jl. M.H. Thamrin", "11 mnt \u00b7 3.4 km", -6.1980, 106.8229, 8f},
                    {"ROUNDABOUT", "80 m", "Bundaran HI (Keluar 2)", "9 mnt \u00b7 2.7 km", -6.1950, 106.8230, 35f}
            };
            int idx = 0;
            while (running && demoActive) {
                Object[] st = steps[idx % steps.length];
                NavState.gpsLat = (Double) st[4];
                NavState.gpsLon = (Double) st[5];
                NavState.gpsBearing = (Float) st[6];
                NavState.mapVersion++;
                NavState.updateNav(false, true, (String) st[0], (String) st[1], (String) st[2], (String) st[3]);
                btWorker.execute(this::sendCurrentNavSafe);
                scheduleMapRender(true);
                idx++;
                try { Thread.sleep(6000); } catch (InterruptedException ignored) { break; }
            }
        }, "haydou-demo").start();
    }

    private void startLocation() {
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) return;
            Location last = null;
            if (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                last = locationManager.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2500L, 4f, this);
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                if (last == null) last = locationManager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER);
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 5000L, 10f, this);
            }
            if (last != null) onLocationChanged(last);
        } catch (SecurityException ignored) {
        } catch (Throwable ignored) {}
    }

    private void stopLocation() {
        try {
            if (locationManager != null) locationManager.removeUpdates(this);
        } catch (Throwable ignored) {}
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (loc == null || demoActive) return;
        NavState.gpsLat = loc.getLatitude();
        NavState.gpsLon = loc.getLongitude();
        if (loc.hasBearing() && loc.getSpeed() > 0.8f) {
            NavState.gpsBearing = loc.getBearing();
        }
        NavState.hasGpsFix = true;
    }

    @Override public void onStatusChanged(String p, int s, Bundle e) {}
    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}

    private void disconnectWatch() {
        WatchSession s = session;
        WatchSession.AppRef a = watchApp;
        session = null;
        watchApp = null;
        if (s != null) {
            s.sendSessionEnd(a);
            s.close();
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HaydouMaps:BridgeLock");
                    wakeLock.acquire();
                }
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
            wakeLock = null;
        } catch (Throwable ignored) {}
    }

    private void createNotifChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "HaydouMaps Bridge", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        return b.setContentTitle("HaydouMaps Bridge")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_mylocation)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification(text));
        } catch (Throwable ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onDestroy() {
        running = false;
        demoActive = false;
        disconnectWatch();
        stopLocation();
        releaseWakeLock();
        NavState.serviceRunning = false;
        NavState.watchConnected = false;
        super.onDestroy();
    }
}
