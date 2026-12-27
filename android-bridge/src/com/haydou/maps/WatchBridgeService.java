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
import android.net.Uri;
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
 * Foreground service maintaining direct Classic Bluetooth SPP V1 link to Redmi Watch 4.
 * Supports Opsi B:
 *  - MODE_MIRROR: live Google Maps MediaProjection capture cropped to 390:450 portrait + ACK pacing
 *  - MODE_GPS:    background fused/passive GPS + OSRM blue polyline portrait rendering (phone screen off OK)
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
    public static final String ACTION_START_MIRROR = "com.haydou.maps.START_MIRROR";
    public static final String ACTION_STOP_MIRROR = "com.haydou.maps.STOP_MIRROR";
    public static final String ACTION_SET_MODE = "com.haydou.maps.SET_MODE";

    public static final String EXTRA_DEST = "extra_dest";
    public static final String EXTRA_LAUNCH_GMAPS = "extra_launch_gmaps";
    public static final String EXTRA_RESULT_CODE = "extra_result_code";
    public static final String EXTRA_RESULT_DATA = "extra_result_data";
    public static final String EXTRA_MODE = "extra_mode";

    private static final String CHANNEL_ID = "haydou_maps_bridge";
    private static final int NOTIF_ID = 4401;
    private static final String WATCH_PKG = "com.haydou.maps";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    private static final int CHUNK_B64_SIZE = 1350;
    private static final long CHUNK_DELAY_MS = 8L;
    private static final long ACK_TIMEOUT_MS = 1600L;
    private static final long MIRROR_MIN_GAP_MS = 260L;
    private static final long GPS_MIN_GAP_MS = 800L;

    private final ExecutorService btWorker = Executors.newSingleThreadExecutor();
    private final ExecutorService mapWorker = Executors.newSingleThreadExecutor();
    private final AtomicInteger mapIdSeq = new AtomicInteger(1);
    private final ScreenMirrorCapture mirrorCapture = new ScreenMirrorCapture();

    private volatile WatchSession session;
    private volatile WatchSession.AppRef watchApp;
    private volatile boolean running = false;
    private volatile boolean demoActive = false;

    // ACK flow control state
    private volatile boolean frameInFlight = false;
    private volatile int inflightId = -1;
    private volatile long frameSentAt = 0L;
    private volatile long lastAckCompletedAt = 0L;

    // GPS map state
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
            stopMirrorInternal("Layanan dihentikan");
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

        boolean needsProjectionType = ACTION_START_MIRROR.equals(action) || mirrorCapture.isActive();
        startForegroundSafe(
                needsProjectionType ? "Mirror Google Maps aktif..." : "Menyambungkan ke Redmi Watch 4...",
                needsProjectionType);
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
            if (NavState.navMode == NavState.MODE_GPS) {
                refreshBestLastKnownLocation();
                scheduleMapRender(false);
            }
        } else if (ACTION_PUSH_CLEAR.equals(action)) {
            demoActive = false;
            NavState.isDemo = false;
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"clear\"}"));
        } else if (ACTION_PUSH_THEME.equals(action)) {
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"theme\",\"day\":" + (NavState.isDayTheme ? 1 : 0) + "}"));
            if (NavState.navMode == NavState.MODE_GPS || demoActive) {
                scheduleMapRender(true);
            }
        } else if (ACTION_START_DEMO.equals(action)) {
            stopMirrorInternal("Beralih ke mode Demo");
            startDemoSequence();
        } else if (ACTION_STOP_DEMO.equals(action)) {
            demoActive = false;
            NavState.clearNavKeepRoute();
            btWorker.execute(() -> sendRawJsonSafe("{\"t\":\"clear\"}"));
        } else if (ACTION_SET_MODE.equals(action)) {
            int mode = intent.getIntExtra(EXTRA_MODE, NavState.MODE_MIRROR);
            NavState.setNavMode(this, mode);
            if (mode == NavState.MODE_GPS) {
                stopMirrorInternal("Beralih ke mode GPS Hemat");
                refreshBestLastKnownLocation();
                scheduleMapRender(true);
            } else {
                NavState.addLog("Mode Mirror Google Maps dipilih");
            }
        } else if (ACTION_START_MIRROR.equals(action)) {
            int rc = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            @SuppressWarnings("deprecation")
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            boolean launchGmaps = intent.getBooleanExtra(EXTRA_LAUNCH_GMAPS, false);
            if (data != null) {
                startMirrorInternal(rc, data, launchGmaps);
            } else {
                NavState.addLog("Data izin Mirror tidak valid");
            }
        } else if (ACTION_STOP_MIRROR.equals(action)) {
            stopMirrorInternal("Mirror dihentikan pengguna");
        } else if (ACTION_START_ROUTE.equals(action)) {
            String dest = intent.getStringExtra(EXTRA_DEST);
            boolean launchGmaps = intent.getBooleanExtra(EXTRA_LAUNCH_GMAPS, false);
            if (dest != null && !dest.trim().isEmpty()) {
                startDestinationRoute(dest.trim(), launchGmaps);
            }
        }

        return START_STICKY;
    }

    private void startForegroundSafe(String text, boolean withMediaProjection) {
        Notification notif = buildNotification(text);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int type = 0;
            if (hasLocPermission()) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            }
            if (hasBtConnectPermission()) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            }
            if (withMediaProjection) {
                type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            }
            try {
                if (type != 0) {
                    startForeground(NOTIF_ID, notif, type);
                    return;
                }
            } catch (Throwable t) {
                NavState.addLog("Fallback FGS: " + t.getMessage());
                if (withMediaProjection) {
                    try {
                        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
                        return;
                    } catch (Throwable ignored) {}
                }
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

    private void startMirrorInternal(int resultCode, Intent data, boolean launchGmaps) {
        demoActive = false;
        NavState.setNavMode(this, NavState.MODE_MIRROR);
        try {
            mirrorCapture.start(this, resultCode, data, new ScreenMirrorCapture.Callback() {
                @Override
                public boolean shouldCaptureNow() {
                    WatchSession s = session;
                    return running && s != null && s.isAlive()
                            && NavState.navMode == NavState.MODE_MIRROR
                            && !demoActive
                            && canSendFrameNow(MIRROR_MIN_GAP_MS);
                }

                @Override
                public void onFrameReady(byte[] jpeg) {
                    sendMapJpegAsync(jpeg, "MIRROR");
                }

                @Override
                public void onFrameSkippedIdle() {
                    // Diam (mis. berhenti di lampu merah) — hemat Bluetooth & baterai jam
                }

                @Override
                public void onMirrorStopped(String reason) {
                    NavState.mirrorActive = false;
                    NavState.syncStat = "Mirror off";
                    NavState.addLog(reason);
                    updateNotification(NavState.watchConnected ? "Terhubung ke Redmi Watch 4" : "Menyambung ulang...");
                    NavState.notifyUi();
                }
            });
            NavState.mirrorActive = true;
            NavState.syncStat = "Mirror aktif";
            NavState.addLog("Mirror Google Maps AKTIF (ACK cepat 195x225)");
            updateNotification("Mirror Google Maps aktif ke Redmi Watch 4");
            NavState.notifyUi();

            if (launchGmaps) {
                openGoogleMapsApp();
            }
        } catch (Throwable t) {
            NavState.mirrorActive = false;
            NavState.syncStat = "Gagal";
            NavState.addLog("Gagal mulai Mirror: " + t.getMessage());
            NavState.notifyUi();
        }
    }

    private void stopMirrorInternal(String reason) {
        boolean wasActive = mirrorCapture.isActive() || NavState.mirrorActive;
        mirrorCapture.stop();
        NavState.mirrorActive = false;
        if (wasActive) {
            NavState.syncStat = "Siap";
            NavState.addLog(reason);
            NavState.notifyUi();
        }
    }

    private void openGoogleMapsApp() {
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage("com.google.android.apps.maps");
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(launch);
            }
        } catch (Throwable t) {
            NavState.addLog("Gagal membuka Google Maps: " + t.getMessage());
        }
    }

    private void startWatchLoop() {
        loopThread = new Thread(() -> {
            while (running) {
                try {
                    if (session == null || !session.isAlive()) {
                        connectAndAuth();
                    }
                    if (session != null && session.isAlive() && !demoActive
                            && NavState.navMode == NavState.MODE_GPS) {
                        refreshBestLastKnownLocation();
                        long now = System.currentTimeMillis();
                        if (now - lastMapSentAt > 2000L) {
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
        NavState.watchConnected = true;
        NavState.connectionStatus = "Terhubung ke Redmi Watch 4";
        updateNotification(NavState.mirrorActive
                ? "Mirror Google Maps aktif ke Redmi Watch 4"
                : "Terhubung ke Redmi Watch 4 (Siap)");
        NavState.notifyUi();

        Thread.sleep(320);
        sendCurrentNavSafe();
        if (NavState.navMode == NavState.MODE_GPS || NavState.isDemo) {
            scheduleMapRender(true);
        }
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
                btWorker.execute(this::sendCurrentNavSafe);
                if (NavState.navMode == NavState.MODE_GPS || demoActive) {
                    scheduleMapRender(true);
                }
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
                if (!"MIRROR".equals(tag) || NavState.framesSent % 10 == 1) {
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
        if (!force && NavState.navMode != NavState.MODE_GPS && !demoActive) return;
        mapWorker.execute(() -> {
            WatchSession sess = session;
            WatchSession.AppRef app = watchApp;
            if (sess == null || app == null || !sess.isAlive()) return;
            if (!force && !canSendFrameNow(GPS_MIN_GAP_MS)) return;

            if (!NavState.isDemo && !NavState.hasGpsFix) {
                refreshBestLastKnownLocation();
                if (!NavState.hasGpsFix) return;
            }

            double lat = NavState.gpsLat;
            double lon = NavState.gpsLon;
            float bearing = NavState.gpsBearing;
            long now = System.currentTimeMillis();

            // Auto-compute or auto-reroute OSRM blue polyline if destination is known
            if (!NavState.isDemo && NavState.destPoint != null && NavState.hasGpsFix) {
                boolean needRoute = (NavState.routePoints == null || NavState.routePoints.size() < 2);
                boolean drifted = !needRoute
                        && MapRenderer.minDistanceToRouteMeters(lat, lon, NavState.routePoints) > 120.0;
                if ((needRoute || drifted) && (now - lastRerouteAt) > 15000L) {
                    lastRerouteAt = now;
                    MapRenderer.RouteResult rr = MapRenderer.fetchRoute(
                            lat, lon, NavState.destPoint.lat, NavState.destPoint.lon, NavState.destLabel);
                    if (rr != null && rr.points.size() >= 2) {
                        NavState.routePoints = rr.points;
                        NavState.mapVersion++;
                        NavState.addLog("Garis biru OSRM diperbarui (" + rr.points.size() + " titik)");
                    }
                }
            }

            double movedMeters = MapRenderer.distanceMeters(lat, lon, lastMapLat, lastMapLon);
            float bearingDiff = Math.abs(bearing - lastMapBearing);
            if (bearingDiff > 180f) bearingDiff = 360f - bearingDiff;
            boolean verChanged = (lastRenderedMapVer != NavState.mapVersion);

            if (!force && !verChanged && movedMeters < 3.0 && bearingDiff < 10f && (now - lastMapSentAt) < 2000L) {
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

            sendMapJpegAsync(jpeg, demoActive ? "DEMO" : "GPS");
        });
    }

    private void startDestinationRoute(String query, boolean launchGoogleMaps) {
        demoActive = false;
        mapWorker.execute(() -> {
            for (int i = 0; i < 7 && !NavState.hasGpsFix; i++) {
                refreshBestLastKnownLocation();
                if (NavState.hasGpsFix) break;
                try { Thread.sleep(500); } catch (InterruptedException ignored) { break; }
            }

            NavState.addLog("Mencari koordinat tujuan: " + query);
            MapRenderer.LatLng dest = MapRenderer.resolveDestination(
                    query, NavState.gpsLat, NavState.gpsLon, NavState.hasGpsFix);
            if (dest == null) {
                NavState.addLog("Gagal menemukan koordinat untuk: " + query);
                if (launchGoogleMaps) openGoogleMapsNav(query);
                return;
            }

            NavState.destPoint = dest;
            NavState.destLabel = query;
            NavState.addLog(String.format(Locale.US, "Tujuan ketemu: %.5f, %.5f", dest.lat, dest.lon));

            if (launchGoogleMaps) {
                openGoogleMapsNav(String.format(Locale.US, "%.6f,%.6f", dest.lat, dest.lon));
            }

            if (NavState.hasGpsFix) {
                lastRerouteAt = System.currentTimeMillis();
                MapRenderer.RouteResult rr = MapRenderer.fetchRoute(
                        NavState.gpsLat, NavState.gpsLon, dest.lat, dest.lon, query);
                if (rr != null && rr.points.size() >= 2) {
                    NavState.routePoints = rr.points;
                    String distStr = rr.distanceMeters >= 1000
                            ? String.format(Locale.US, "%.1f km", rr.distanceMeters / 1000.0)
                            : String.format(Locale.US, "%d m", Math.round(rr.distanceMeters));
                    String etaStr = "Menunggu ETA Maps \u00b7 " + distStr;
                    NavState.mapVersion++;
                    if (!NavState.isLive || NavState.eta.isEmpty()) {
                        NavState.updateNav(true, false,
                                NavState.direction.equals("IDLE") ? "STRAIGHT" : NavState.direction,
                                distStr, "Menuju " + query, etaStr);
                    }
                    NavState.addLog("Garis biru OSRM siap: " + distStr + " (" + rr.points.size() + " titik)");
                    btWorker.execute(this::sendCurrentNavSafe);
                    scheduleMapRender(true);
                    return;
                }
            }

            NavState.mapVersion++;
            scheduleMapRender(true);
        });
    }

    private void openGoogleMapsNav(String target) {
        try {
            Uri uri = Uri.parse("google.navigation:q=" + Uri.encode(target));
            Intent mapIntent = new Intent(Intent.ACTION_VIEW, uri);
            mapIntent.setPackage("com.google.android.apps.maps");
            mapIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(mapIntent);
        } catch (Throwable ignored) {}
    }

    private void startDemoSequence() {
        demoActive = true;
        List<MapRenderer.LatLng> demoRoute = MapRenderer.buildDemoRoute();
        NavState.routePoints = demoRoute;
        NavState.destPoint = demoRoute.get(demoRoute.size() - 1);
        NavState.addLog("Memulai simulasi DEMO (kiri/kanan/bundaran + garis biru)...");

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
                try { Thread.sleep(5000); } catch (InterruptedException ignored) { break; }
            }
        }, "haydou-demo").start();
    }

    private void startLocation() {
        try {
            locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
            if (locationManager == null) return;

            String[] wanted = (Build.VERSION.SDK_INT >= 31)
                    ? new String[]{"fused", LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER}
                    : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER};

            for (String p : wanted) {
                try {
                    if (locationManager.getAllProviders().contains(p)) {
                        long minMs = LocationManager.PASSIVE_PROVIDER.equals(p) ? 1000L : 1500L;
                        float minM = LocationManager.PASSIVE_PROVIDER.equals(p) ? 2f : 2f;
                        locationManager.requestLocationUpdates(p, minMs, minM, this);
                    }
                } catch (Throwable ignored) {}
            }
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
        try {
            if (locationManager != null) locationManager.removeUpdates(this);
        } catch (Throwable ignored) {}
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
        NavState.hasGpsFix = true;

        if (loc.hasBearing() && (!loc.hasSpeed() || loc.getSpeed() > 0.7f)) {
            NavState.gpsBearing = loc.getBearing();
            NavState.hasBearing = true;
            prevBearingLat = lat;
            prevBearingLon = lon;
            hasPrevBearingPt = true;
        } else if (hasPrevBearingPt) {
            double moved = MapRenderer.distanceMeters(prevBearingLat, prevBearingLon, lat, lon);
            if (moved >= 5.0) {
                NavState.gpsBearing = MapRenderer.computeBearing(prevBearingLat, prevBearingLon, lat, lon);
                NavState.hasBearing = true;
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
            if (NavState.navMode == NavState.MODE_GPS) {
                NavState.mapVersion++;
                scheduleMapRender(true);
            }
        } else if (NavState.watchConnected && NavState.navMode == NavState.MODE_GPS && !demoActive) {
            double d = MapRenderer.distanceMeters(lat, lon, lastMapLat, lastMapLon);
            if (d >= 3.0) {
                scheduleMapRender(false);
            }
        }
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
        stopMirrorInternal("Layanan ditutup");
        disconnectWatch();
        stopLocation();
        releaseWakeLock();
        NavState.serviceRunning = false;
        NavState.watchConnected = false;
        super.onDestroy();
    }
}
