package com.haydou.maps;

import android.Manifest;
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
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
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
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground service maintaining direct Classic Bluetooth SPP V1 link to Redmi Watch 4.
 * v1.2.0: 500ms fused/GPS tracking, bearing smoothing, dual-route Auto-Match (car vs small-road motor),
 * fast auto-reroute (>45m), native 312x360 CARTO Dark/Voyager rendering, and ACK-paced streaming.
 */
public class WatchBridgeService extends Service implements LocationListener {
    public static final String ACTION_START = "com.haydou.maps.START";
    public static final String ACTION_STOP = "com.haydou.maps.STOP";
    public static final String ACTION_PUSH_NAV = "com.haydou.maps.PUSH_NAV";
    public static final String ACTION_PUSH_CLEAR = "com.haydou.maps.PUSH_CLEAR";
    public static final String ACTION_PUSH_THEME = "com.haydou.maps.PUSH_THEME";
    public static final String ACTION_START_DEMO = "com.haydou.maps.START_DEMO";
    public static final String ACTION_STOP_DEMO = "com.haydou.maps.STOP_DEMO";
    public static final String ACTION_START_ROUTE = "com.haydou.maps.START_ROUTE";
    public static final String ACTION_CLEAR_ROUTE = "com.haydou.maps.CLEAR_ROUTE";

    public static final String EXTRA_DEST = "extra_dest";

    private static final String CHANNEL_ID = "haydou_maps_bridge";
    private static final int NOTIF_ID = 4401;
    private static final String WATCH_PKG = "com.haydou.maps";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private static final int CHUNK_B64_SIZE = 1100;
    private static final long CHUNK_DELAY_MS = 18L;
    private static final long ACK_TIMEOUT_MS = 1900L;
    private static final long MIN_FRAME_GAP_MS = 1350L;
    private static final long REROUTE_COOLDOWN_MS = 6500L;
    private static final double REROUTE_DRIFT_METERS = 45.0;

    private final ExecutorService btWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService mapWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService routePool = Executors.newFixedThreadPool(2);
    private final AtomicInteger mapIdSeq = new AtomicInteger(1);
    private final AtomicBoolean renderQueued = new AtomicBoolean(false);
    private final AtomicBoolean routeCalcBusy = new AtomicBoolean(false);

    private volatile WatchSession session;
    private volatile WatchSession.AppRef watchApp;
    private volatile boolean running = false;
    private volatile boolean demoActive = false;

    // ACK flow control
    private volatile boolean frameInFlight = false;
    private volatile int inflightId = -1;
    private volatile long frameSentAt = 0L;
    private volatile long lastAckCompletedAt = 0L;

    // Map & smoothed bearing state
    private volatile long lastMapSentAt = 0L;
    private volatile double lastMapLat = 0.0;
    private volatile double lastMapLon = 0.0;
    private volatile float lastMapBearing = -999f;
    private volatile long lastRenderedMapVer = -1L;
    private volatile double prevBearingLat = 0.0;
    private volatile double prevBearingLon = 0.0;
    private volatile boolean hasPrevBearingPt = false;
    private volatile long lastRerouteAt = 0L;

    private LocationManager locationManager;
    private volatile boolean locationStarted = false;
    private volatile String lastSentNavJson = "";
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
            NavState.isDemo = false;
            NavState.connectionStatus = "Terputus";
            NavState.syncStat = "Siap";
            NavState.addLog("Layanan dihentikan");
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }

        startForegroundSafe("Menyambungkan ke Redmi Watch 4...");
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
            refreshBestLastKnownLocation();
            scheduleMapRender(false);
        } else if (ACTION_PUSH_CLEAR.equals(action)) {
            demoActive = false;
            NavState.isDemo = false;
            lastSentNavJson = "";
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"clear\"}"));
        } else if (ACTION_PUSH_THEME.equals(action)) {
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"theme\",\"day\":" + (NavState.isDayTheme ? 1 : 0) + "}"));
            scheduleMapRender(true);
        } else if (ACTION_START_DEMO.equals(action)) {
            startDemoSequence();
        } else if (ACTION_STOP_DEMO.equals(action)) {
            demoActive = false;
            NavState.clearNavKeepRoute();
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"clear\"}"));
        } else if (ACTION_START_ROUTE.equals(action)) {
            String dest = intent.getStringExtra(EXTRA_DEST);
            if (dest != null && !dest.trim().isEmpty()) {
                startDestinationRoute(dest.trim());
            }
        } else if (ACTION_CLEAR_ROUTE.equals(action)) {
            NavState.clearActiveDestination(this);
            NavState.addLog("Garis biru direset");
            scheduleMapRender(true);
        }

        return START_STICKY;
    }

    private void startForegroundSafe(String text) {
        Notification notif = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int type = 0;
            if (hasLocPermission()) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            if (hasBtConnectPermission()) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            if (type != 0) {
                try {
                    startForeground(NOTIF_ID, notif, type);
                    return;
                } catch (Throwable ignored) {}
            }
        }
        try {
            startForeground(NOTIF_ID, notif);
        } catch (Throwable ignored) {}
    }

    private boolean hasLocPermission() {
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasBtConnectPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void startWatchLoop() {
        loopThread = new Thread(() -> {
            while (running) {
                try {
                    if (!demoActive) {
                        refreshBestLastKnownLocation();
                        ensurePendingRouteBuilt();
                    }
                    if (session == null || !session.isAlive()) {
                        connectAndAuth();
                    }
                    if (session != null && session.isAlive() && !demoActive) {
                        // Only push initial map or route-version update; when stationary, send ZERO frames to protect watch RAM/flash!
                        if (NavState.hasGpsFix && (lastMapSentAt == 0L || lastRenderedMapVer != NavState.mapVersion)) {
                            scheduleMapRender(false);
                        }
                    }
                    Thread.sleep(900);
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable t) {
                    NavState.watchConnected = false;
                    NavState.connectionStatus = "Gagal: " + t.getMessage();
                    NavState.addLog("Koneksi gagal: " + t.getMessage());
                    updateNotification("Menyambung ulang ke Redmi Watch 4...");
                    disconnectWatch();
                    try { Thread.sleep(3200); } catch (InterruptedException ignored) { break; }
                }
            }
        }, "haydou-bt-loop");
        loopThread.start();
    }

    private void connectAndAuth() throws Exception {
        String mac = NavState.getSavedMac(this);
        String keyHex = NavState.getSavedAuthKey(this);
        if (mac.isEmpty() || keyHex.isEmpty()) {
            NavState.connectionStatus = "Isi jam & Auth Key di Pengaturan";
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
                        frameInFlight = false;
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
        frameInFlight = false;
        lastSentNavJson = "";
        lastMapSentAt = 0L;
        NavState.watchConnected = true;
        NavState.connectionStatus = "Terhubung ke Redmi Watch 4";
        updateNotification("Terhubung ke Redmi Watch 4 (Siap)");
        NavState.notifyUi();

        Thread.sleep(300);
        sendCurrentNavSafe();
        scheduleMapRender(true);
    }

    private void handleWatchIncoming(String text) {
        try {
            JSONObject obj = new JSONObject(text);
            String t = obj.optString("t", "");
            if ("ack".equals(t)) {
                int id = obj.optInt("id", -1);
                long now = System.currentTimeMillis();
                if (id == inflightId || id >= 0) {
                    long rtt = frameSentAt > 0 ? Math.max(1L, now - frameSentAt) : 0L;
                    frameInFlight = false;
                    lastAckCompletedAt = now;
                    NavState.lastAckMs = rtt;
                    NavState.syncStat = String.format(Locale.US, "%.1f KB \u00b7 %d ms",
                            NavState.lastFrameKb, rtt);
                    NavState.notifyUi();
                }
            } else if ("theme".equals(t) || "hello".equals(t)) {
                boolean day = obj.optInt("day", 0) == 1;
                NavState.setDayTheme(this, day);
                NavState.addLog("Jam memilih tema: " + (day ? "SIANG" : "MALAM"));
                lastSentNavJson = "";
                btWorker.execute(this::sendCurrentNavSafe);
                scheduleMapRender(true);
            }
        } catch (Throwable ignored) {}
    }

    private boolean canSendFrameNow(long minGapMs) {
        long now = System.currentTimeMillis();
        if (frameInFlight && (now - frameSentAt) > ACK_TIMEOUT_MS) {
            frameInFlight = false;
        }
        return !frameInFlight && (now - lastAckCompletedAt) >= minGapMs;
    }

    private void sendMapJpegAsync(byte[] jpeg, String tag) {
        if (jpeg == null || jpeg.length < 100) return;
        WatchSession sess = session;
        WatchSession.AppRef app = watchApp;
        if (sess == null || app == null || !sess.isAlive()) return;

        int id = mapIdSeq.getAndIncrement();
        inflightId = id;
        frameInFlight = true;
        frameSentAt = System.currentTimeMillis();
        lastMapSentAt = frameSentAt;
        NavState.lastFrameKb = jpeg.length / 1024f;

        String b64 = Base64.encodeToString(jpeg, Base64.NO_WRAP);
        int total = (b64.length() + CHUNK_B64_SIZE - 1) / CHUNK_B64_SIZE;

        btWorker.execute(() -> {
            WatchSession s = session;
            WatchSession.AppRef a = watchApp;
            if (s == null || a == null || !s.isAlive()) {
                frameInFlight = false;
                return;
            }
            try {
                s.sendAppMessage(a, "{\"t\":\"ms\",\"id\":" + id + ",\"n\":" + total + "}");
                for (int i = 0; i < total; i++) {
                    int st = i * CHUNK_B64_SIZE;
                    int en = Math.min(b64.length(), st + CHUNK_B64_SIZE);
                    String chunk = b64.substring(st, en);
                    s.sendAppMessage(a, "{\"t\":\"mc\",\"id\":" + id + ",\"i\":" + i + ",\"b\":\"" + chunk + "\"}");
                    if (CHUNK_DELAY_MS > 0) Thread.sleep(CHUNK_DELAY_MS);
                }
                s.sendAppMessage(a, "{\"t\":\"me\",\"id\":" + id + "}");
                NavState.framesSent++;
                NavState.syncStat = String.format(Locale.US, "%.1f KB \u00b7 #%d", jpeg.length / 1024f, id);
                NavState.notifyUi();
                if (NavState.framesSent % 6 == 1) {
                    NavState.addLog(String.format(Locale.US, "%s %.1f KB (%d pkt) #%d",
                            tag, jpeg.length / 1024f, total, id));
                }
            } catch (Throwable t) {
                frameInFlight = false;
                NavState.addLog("Gagal kirim peta: " + t.getMessage());
            }
        });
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
            String json = j.toString();
            if (json.equals(lastSentNavJson)) return;
            lastSentNavJson = json;
            sendRawJsonSafe(json);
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
        if (!force && !renderQueued.compareAndSet(false, true)) {
            return;
        }
        mapWorker.execute(() -> {
            renderQueued.set(false);
            WatchSession sess = session;
            WatchSession.AppRef app = watchApp;
            if (sess == null || app == null || !sess.isAlive()) return;
            if (!force && !canSendFrameNow(MIN_FRAME_GAP_MS)) return;

            if (!NavState.isDemo && !NavState.hasGpsFix) {
                refreshBestLastKnownLocation();
                if (!NavState.hasGpsFix) return;
            }

            double lat = NavState.gpsLat;
            double lon = NavState.gpsLon;
            float bearing = NavState.gpsBearing;
            long now = System.currentTimeMillis();

            // Fast Auto-Reroute if user takes a different road / motorcycle shortcut (>45m drift)
            if (!NavState.isDemo && NavState.destPoint != null && NavState.hasGpsFix) {
                boolean needRoute = (NavState.routePoints == null || NavState.routePoints.size() < 2);
                boolean drifted = !needRoute
                        && MapRenderer.snapToRoute(lat, lon, NavState.routePoints, REROUTE_DRIFT_METERS).distMeters > REROUTE_DRIFT_METERS;
                if ((needRoute || drifted) && (now - lastRerouteAt) > REROUTE_COOLDOWN_MS) {
                    lastRerouteAt = now;
                    MapRenderer.RouteResult rr = MapRenderer.fetchRoute(
                            lat, lon, NavState.destPoint.lat, NavState.destPoint.lon,
                            NavState.destLabel, NavState.routeUsingBike);
                    if (rr != null && rr.points.size() >= 2) {
                        NavState.routePoints = rr.points;
                        NavState.mapVersion++;
                        NavState.addLog("Auto-Reroute cepat (" + rr.points.size() + " titik)");
                    }
                }
            }

            double movedMeters = MapRenderer.distanceMeters(lat, lon, lastMapLat, lastMapLon);
            float bearingDiff = Math.abs(bearing - lastMapBearing);
            if (bearingDiff > 180f) bearingDiff = 360f - bearingDiff;
            boolean verChanged = (lastRenderedMapVer != NavState.mapVersion);
            boolean firstFrame = (lastMapSentAt == 0L);

            // TRUE STATIONARY IDLE: when stopped at red lights or desk, send ZERO frames so watch RAM & flash never saturate!
            if (!force && !verChanged && !firstFrame && movedMeters < 4.5 && bearingDiff < 10f) {
                return;
            }

            boolean rotateHeadingUp = NavState.hasBearing || NavState.isDemo;
            byte[] jpeg = MapRenderer.renderMapJpeg(
                    lat, lon, bearing, rotateHeadingUp,
                    NavState.routePoints, NavState.destPoint, NavState.isDayTheme);
            if (jpeg == null || jpeg.length < 100) return;

            lastMapLat = lat;
            lastMapLon = lon;
            lastMapBearing = bearing;
            lastRenderedMapVer = NavState.mapVersion;

            sendMapJpegAsync(jpeg, demoActive ? "DEMO" : "MAP");
        });
    }

    /** Resolves Google Maps Share link (with retries) & computes BOTH car + small-road routes for Auto-Match. */
    private void startDestinationRoute(String query) {
        demoActive = false;
        // Clear any stale route (e.g. from Demo or a previous trip) so the watch never shows the wrong line
        NavState.routePoints = null;
        NavState.routePointsCar = null;
        NavState.routePointsBike = null;
        NavState.routeDistCar = -1.0;
        NavState.routeDistBike = -1.0;
        NavState.destPoint = null;
        NavState.autoMatchDone = false;
        NavState.routeStatus = "Mencari tujuan...";
        NavState.mapVersion++;
        NavState.notifyUi();

        routePool.execute(() -> {
            for (int i = 0; i < 10 && !NavState.hasGpsFix; i++) {
                refreshBestLastKnownLocation();
                if (NavState.hasGpsFix) break;
                try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
            }

            NavState.addLog("Memproses tujuan dari Share Google Maps...");
            MapRenderer.LatLng dest = null;
            for (int attempt = 1; attempt <= 3 && dest == null; attempt++) {
                dest = MapRenderer.resolveDestination(query, NavState.gpsLat, NavState.gpsLon, NavState.hasGpsFix);
                if (dest == null && attempt < 3) {
                    NavState.addLog("Cari tujuan gagal (percobaan " + attempt + "), coba lagi...");
                    try { Thread.sleep(1500L * attempt); } catch (InterruptedException ignored) { break; }
                }
            }
            if (dest == null) {
                NavState.routeStatus = "Gagal cari tujuan";
                NavState.addLog("Tujuan tidak ditemukan. Share ulang dari halaman tempat di Google Maps.");
                NavState.notifyUi();
                return;
            }

            NavState.saveActiveDestination(this, dest, query);
            NavState.mapVersion++;
            NavState.addLog(String.format(Locale.US, "Tujuan terkunci: %.5f, %.5f", dest.lat, dest.lon));

            if (!NavState.hasGpsFix) {
                NavState.routeStatus = "Tunggu GPS...";
                NavState.addLog("GPS belum terkunci; garis biru dibuat otomatis saat GPS aktif");
                NavState.notifyUi();
                scheduleMapRender(true);
                return;
            }

            NavState.routeStatus = "Menghitung rute...";
            NavState.notifyUi();
            final MapRenderer.LatLng fDest = dest;
            final double sLat = NavState.gpsLat;
            final double sLon = NavState.gpsLon;
            lastRerouteAt = System.currentTimeMillis();

            MapRenderer.RouteResult carRes = null;
            MapRenderer.RouteResult bikeRes = null;
            for (int attempt = 1; attempt <= 2 && carRes == null && bikeRes == null; attempt++) {
                Future<MapRenderer.RouteResult> carFut = routePool.submit(() ->
                        MapRenderer.fetchRoute(sLat, sLon, fDest.lat, fDest.lon, query, false));
                MapRenderer.RouteResult bike = MapRenderer.fetchRoute(sLat, sLon, fDest.lat, fDest.lon, query, true);
                MapRenderer.RouteResult car = null;
                try { car = carFut.get(); } catch (Throwable ignored) {}
                carRes = car;
                bikeRes = bike;
                if (carRes == null && bikeRes == null && attempt < 2) {
                    try { Thread.sleep(2000L); } catch (InterruptedException ignored) { break; }
                }
            }

            NavState.routePointsCar = (carRes != null) ? carRes.points : null;
            NavState.routeDistCar = (carRes != null) ? carRes.distanceMeters : -1.0;
            NavState.routePointsBike = (bikeRes != null) ? bikeRes.points : null;
            NavState.routeDistBike = (bikeRes != null) ? bikeRes.distanceMeters : -1.0;
            NavState.routeCreatedAt = System.currentTimeMillis();

            MapRenderer.RouteResult chosen;
            if (bikeRes != null) {
                NavState.routeUsingBike = true;
                chosen = bikeRes;
            } else {
                NavState.routeUsingBike = false;
                chosen = carRes;
            }
            if (chosen == null) {
                NavState.routeStatus = "Server rute sibuk";
                NavState.addLog("Server rute sibuk; garis putus-putus ke tujuan, coba ulang otomatis");
                NavState.notifyUi();
                scheduleMapRender(true);
                return;
            }
            String distStr = chosen.distanceMeters >= 1000
                    ? String.format(Locale.US, "%.1f km", chosen.distanceMeters / 1000.0)
                    : String.format(Locale.US, "%d m", Math.round(chosen.distanceMeters));
            NavState.routePoints = chosen.points;
            NavState.routeProfileLabel = "Auto";
            NavState.routeStatus = "Aktif (" + distStr + ")";
            // If Google Maps already reported its total distance, match immediately
            if (NavState.gmapsTotalDistMeters > 0) {
                NavState.autoMatchRouteToGoogleMaps(NavState.gmapsTotalDistMeters);
            }
            NavState.mapVersion++;
            if (!NavState.isLive) {
                NavState.updateNav(true, false,
                        NavState.direction.equals("IDLE") ? "STRAIGHT" : NavState.direction,
                        distStr, "Lanjutkan di Google Maps", "Menunggu ETA Maps \u00b7 " + distStr);
            }
            NavState.addLog("Garis biru siap: " + distStr + " (" + chosen.points.size() + " titik)");
            NavState.notifyUi();
            btWorker.execute(this::sendCurrentNavSafe);
            scheduleMapRender(true);
        });
    }
    private void startDemoSequence() {
        demoActive = true;
        List<MapRenderer.LatLng> demoRoute = MapRenderer.buildDemoRoute();
        NavState.routePoints = demoRoute;
        NavState.destPoint = demoRoute.get(demoRoute.size() - 1);
        NavState.routeProfileLabel = "Demo";
        NavState.addLog("Memulai simulasi DEMO CARTO 312x360...");

        new Thread(() -> {
            Object[][] steps = new Object[][]{
                    {"LEFT", "150 m", "Belok kiri ke Jl. Sudirman", "14 mnt \u00b7 4.2 km", -6.2050, 106.8225, 0f},
                    {"RIGHT", "300 m", "Belok kanan ke Jl. Thamrin", "11 mnt \u00b7 3.4 km", -6.1980, 106.8229, 10f},
                    {"ROUNDABOUT", "80 m", "Bundaran HI (Keluar ke-2)", "9 mnt \u00b7 2.7 km", -6.1950, 106.8230, 35f}
            };
            int idx = 0;
            while (running && demoActive) {
                Object[] st = steps[idx % steps.length];
                NavState.gpsLat = (Double) st[4];
                NavState.gpsLon = (Double) st[5];
                NavState.gpsBearing = (Float) st[6];
                NavState.hasBearing = true;
                NavState.mapVersion++;
                NavState.updateNav(false, true, (String) st[0], (String) st[1], (String) st[2], (String) st[3]);
                btWorker.execute(this::sendCurrentNavSafe);
                scheduleMapRender(true);
                idx++;
                try { Thread.sleep(4500); } catch (InterruptedException ignored) { break; }
            }
        }, "haydou-demo").start();
    }

    private void startLocation() {
        if (locationStarted) return;
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) return;

            String[] wanted = (Build.VERSION.SDK_INT >= 31)
                    ? new String[]{"fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}
                    : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};

            int reg = 0;
            for (String p : wanted) {
                try {
                    if (locationManager.getAllProviders().contains(p)) {
                        boolean fastProvider = "fused".equals(p) || LocationManager.GPS_PROVIDER.equals(p);
                        long minMs = fastProvider ? 800L : 1500L;
                        float minM = 2f;
                        locationManager.requestLocationUpdates(p, minMs, minM, this);
                        reg++;
                    }
                } catch (Throwable ignored) {}
            }
            if (reg > 0) locationStarted = true;
            refreshBestLastKnownLocation();
        } catch (SecurityException ignored) {
        } catch (Throwable ignored) {}
    }

    private void refreshBestLastKnownLocation() {
        try {
            if (locationManager == null) return;
            Location best = null;
            for (String p : locationManager.getAllProviders()) {
                try {
                    Location l = locationManager.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) {
                        best = l;
                    }
                } catch (Throwable ignored) {}
            }
            if (best != null && (!NavState.hasGpsFix || best.getTime() > NavState.gpsTimeMs)) {
                onLocationChanged(best);
            }
        } catch (Throwable ignored) {}
    }

    private void stopLocation() {
        locationStarted = false;
        try {
            if (locationManager != null) locationManager.removeUpdates(this);
        } catch (Throwable ignored) {}
    }

    /** Shortest-angle low-pass smoothing so the map rotates smoothly and NEVER spins wildly when stopped. */
    private void applySmoothedBearing(float targetDeg, float alpha) {
        if (!NavState.hasBearing) {
            NavState.gpsBearing = (targetDeg + 360f) % 360f;
            NavState.hasBearing = true;
            return;
        }
        float cur = NavState.gpsBearing;
        float delta = ((targetDeg - cur + 540f) % 360f) - 180f;
        NavState.gpsBearing = (cur + delta * alpha + 360f) % 360f;
    }

    @Override
    public void onLocationChanged(Location loc) {
        if (loc == null || demoActive) return;
        double lat = loc.getLatitude();
        double lon = loc.getLongitude();
        if (lat == 0.0 && lon == 0.0) return;

        boolean firstFix = !NavState.hasGpsFix;
        NavState.gpsLat = lat;
        NavState.gpsLon = lon;
        NavState.gpsTimeMs = loc.getTime();
        NavState.gpsSpeedMps = loc.hasSpeed() ? loc.getSpeed() : 0f;
        NavState.hasGpsFix = true;

        // Smooth bearing ONLY when genuinely moving (holds steady at red lights!)
        if (loc.hasBearing() && loc.hasSpeed() && loc.getSpeed() >= 1.2f) {
            applySmoothedBearing(loc.getBearing(), 0.35f);
            prevBearingLat = lat;
            prevBearingLon = lon;
            hasPrevBearingPt = true;
        } else if (hasPrevBearingPt) {
            double moved = MapRenderer.distanceMeters(prevBearingLat, prevBearingLon, lat, lon);
            if (moved >= 6.0) {
                float calc = MapRenderer.computeBearing(prevBearingLat, prevBearingLon, lat, lon);
                applySmoothedBearing(calc, 0.30f);
                prevBearingLat = lat;
                prevBearingLon = lon;
            }
        } else {
            prevBearingLat = lat;
            prevBearingLon = lon;
            hasPrevBearingPt = true;
        }

        if (firstFix) {
            NavState.addLog(String.format(Locale.US, "GPS HP terkunci: %.5f, %.5f", lat, lon));
            ensurePendingRouteBuilt();
            NavState.mapVersion++;
            scheduleMapRender(true);
        } else if (NavState.watchConnected && !demoActive) {
            double d = MapRenderer.distanceMeters(lat, lon, lastMapLat, lastMapLon);
            if (d >= 4.5) {
                scheduleMapRender(false);
            }
        }
    }

    /** Automatically computes the blue route if a destination is saved/pending and GPS just became ready. */
    private void ensurePendingRouteBuilt() {
        if (demoActive || !NavState.hasGpsFix || NavState.destPoint == null) return;
        if (NavState.routePoints != null && NavState.routePoints.size() >= 2) return;
        long now = System.currentTimeMillis();
        if ((now - lastRerouteAt) < 5500L) return;
        if (!routeCalcBusy.compareAndSet(false, true)) return;

        lastRerouteAt = now;
        final MapRenderer.LatLng dest = NavState.destPoint;
        final double sLat = NavState.gpsLat;
        final double sLon = NavState.gpsLon;
        final String label = NavState.destLabel;

        routePool.execute(() -> {
            try {
                NavState.routeStatus = "Menghitung...";
                NavState.notifyUi();
                Future<MapRenderer.RouteResult> carFut = routePool.submit(() ->
                        MapRenderer.fetchRoute(sLat, sLon, dest.lat, dest.lon, label, false));
                MapRenderer.RouteResult bikeRes = MapRenderer.fetchRoute(sLat, sLon, dest.lat, dest.lon, label, true);
                MapRenderer.RouteResult carRes = null;
                try { carRes = carFut.get(); } catch (Throwable ignored) {}

                NavState.routePointsCar = (carRes != null) ? carRes.points : null;
                NavState.routeDistCar = (carRes != null) ? carRes.distanceMeters : -1.0;
                NavState.routePointsBike = (bikeRes != null) ? bikeRes.points : null;
                NavState.routeDistBike = (bikeRes != null) ? bikeRes.distanceMeters : -1.0;
                NavState.routeCreatedAt = System.currentTimeMillis();

                MapRenderer.RouteResult chosen = (bikeRes != null) ? bikeRes : carRes;
                if (chosen != null && chosen.points.size() >= 2) {
                    NavState.routeUsingBike = (chosen == bikeRes);
                    NavState.routePoints = chosen.points;
                    String distStr = chosen.distanceMeters >= 1000
                            ? String.format(Locale.US, "%.1f km", chosen.distanceMeters / 1000.0)
                            : String.format(Locale.US, "%d m", Math.round(chosen.distanceMeters));
                    NavState.routeStatus = "Aktif (" + distStr + ")";
                    if (NavState.gmapsTotalDistMeters > 0) {
                        NavState.autoMatchRouteToGoogleMaps(NavState.gmapsTotalDistMeters);
                    }
                    NavState.mapVersion++;
                    NavState.addLog("Garis biru aktif otomatis: " + distStr);
                    NavState.notifyUi();
                    scheduleMapRender(true);
                }
            } finally {
                routeCalcBusy.set(false);
            }
        });
    }

    @Override public void onStatusChanged(String p, int s, Bundle e) {}
    @Override public void onProviderEnabled(String p) {}
    @Override public void onProviderDisabled(String p) {}

    private void disconnectWatch() {
        frameInFlight = false;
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
