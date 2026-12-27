package com.haydou.maps;

import android.content.Context;
import android.content.SharedPreferences;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Shared navigation, route candidates (auto-matched to Google Maps), GPS, theme, and Bluetooth state. */
public final class NavState {
    private static final String PREFS = "haydou_maps_prefs";
    private static final String KEY_MAC = "watch_mac";
    private static final String KEY_AUTH = "watch_auth_key";
    private static final String KEY_DAY = "day_theme";
    private static final String KEY_DEST_LAT = "dest_lat";
    private static final String KEY_DEST_LON = "dest_lon";
    private static final String KEY_DEST_LABEL = "dest_label";
    private static final String KEY_DEST_TS = "dest_ts";
    private static final long DEST_TTL_MS = 6L * 3600L * 1000L; // 6 hours

    public interface UiObserver {
        void onStateChanged();
    }

    public static volatile boolean serviceRunning = false;
    public static volatile boolean watchConnected = false;
    public static volatile boolean listenerConnected = false;
    public static volatile String connectionStatus = "Belum terhubung";
    public static volatile String syncStat = "Siap";
    public static volatile float lastFrameKb = 0f;
    public static volatile long lastAckMs = 0L;
    public static volatile int framesSent = 0;

    public static volatile boolean isLive = false;
    public static volatile boolean isDemo = false;
    public static volatile boolean isDayTheme = false; // Default: Malam (Gelap)

    public static volatile String direction = "IDLE";
    public static volatile String distance = "HaydouMaps";
    public static volatile String instruction = "Pilih tujuan di Google Maps";
    public static volatile String eta = "";
    public static volatile double gmapsTotalDistMeters = -1.0;
    public static volatile String arrowDebug = "";
    public static volatile String rawMapsNotif = "";
    public static volatile long navSeq = 0;

    // Live GPS (only valid when hasGpsFix == true)
    public static volatile double gpsLat = 0.0;
    public static volatile double gpsLon = 0.0;
    public static volatile float gpsBearing = 0f;
    public static volatile float gpsSpeedMps = 0f;
    public static volatile boolean hasBearing = false;
    public static volatile boolean hasGpsFix = false;
    public static volatile long gpsTimeMs = 0;

    // Active route + dual candidates for automatic Google Maps distance matching (car vs narrow/motor)
    public static volatile List<MapRenderer.LatLng> routePoints = null;
    public static volatile List<MapRenderer.LatLng> routePointsCar = null;
    public static volatile double routeDistCar = -1.0;
    public static volatile List<MapRenderer.LatLng> routePointsBike = null;
    public static volatile double routeDistBike = -1.0;
    public static volatile boolean routeUsingBike = false;
    public static volatile String routeProfileLabel = "Otomatis";
    public static volatile String routeStatus = "Belum";
    public static volatile long routeCreatedAt = 0L;
    public static volatile boolean autoMatchDone = false;
    public static volatile MapRenderer.LatLng destPoint = null;
    public static volatile String destLabel = "";
    public static volatile long mapVersion = 0;

    private static final ArrayDeque<String> LOGS = new ArrayDeque<>();
    private static volatile UiObserver observer;

    private NavState() {}

    public static void setObserver(UiObserver obs) {
        observer = obs;
    }

    public static void notifyUi() {
        UiObserver obs = observer;
        if (obs != null) obs.onStateChanged();
    }

    public static synchronized void addLog(String msg) {
        String ts = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        LOGS.addFirst("[" + ts + "] " + msg);
        while (LOGS.size() > 35) LOGS.removeLast();
        notifyUi();
    }

    public static synchronized String getLogsText() {
        StringBuilder sb = new StringBuilder();
        for (String line : LOGS) sb.append(line).append('\n');
        return sb.toString();
    }

    public static void updateNav(boolean live, boolean demo, String dir, String dist, String instr, String etaStr) {
        boolean changed = (isLive != live)
                || (isDemo != demo)
                || !safeEq(direction, dir)
                || !safeEq(distance, dist)
                || !safeEq(instruction, instr)
                || !safeEq(eta, etaStr);
        isLive = live;
        isDemo = demo;
        direction = (dir != null && !dir.isEmpty()) ? dir : "STRAIGHT";
        distance = (dist != null && !dist.isEmpty()) ? dist : "Lurus";
        instruction = (instr != null && !instr.isEmpty()) ? instr : "Ikuti rute";
        eta = (etaStr != null) ? etaStr : "";
        if (changed) {
            navSeq++;
            notifyUi();
        }
    }

    /** Automatically selects whichever candidate route (car vs motor/bike) best matches Google Maps' reported distance. */
    public static boolean autoMatchRouteToGoogleMaps(double gmapsMeters) {
        if (gmapsMeters <= 0) return false;
        gmapsTotalDistMeters = gmapsMeters;
        // Only decide ONCE, right after the route is created (avoids flip-flopping to stale routes while driving)
        if (autoMatchDone || (System.currentTimeMillis() - routeCreatedAt) > 150000L) {
            return false;
        }
        if (routePointsCar == null || routePointsBike == null || routeDistCar <= 0 || routeDistBike <= 0) {
            return false;
        }
        autoMatchDone = true;
        double errCar = Math.abs(routeDistCar - gmapsMeters);
        double errBike = Math.abs(routeDistBike - gmapsMeters);
        // Prefer motor/bike route if closer to Google Maps reported distance
        boolean wantBike = (errBike + 40.0 < errCar);
        if (wantBike != routeUsingBike || routePoints == null) {
            routeUsingBike = wantBike;
            routePoints = wantBike ? routePointsBike : routePointsCar;
            double matchedDist = wantBike ? routeDistBike : routeDistCar;
            String distStr = matchedDist >= 1000
                    ? String.format(Locale.US, "%.1f km", matchedDist / 1000.0)
                    : String.format(Locale.US, "%d m", Math.round(matchedDist));
            routeProfileLabel = wantBike ? "Auto (Jalur Kecil)" : "Auto (Jalur Utama)";
            routeStatus = "Aktif (" + distStr + ")";
            mapVersion++;
            addLog(String.format(Locale.US, "Auto-Match Google Maps (%.1f km) -> %s",
                    gmapsMeters / 1000.0, routeProfileLabel));
            notifyUi();
            return true;
        }
        return false;
    }

    public static void clearNavKeepRoute() {
        isLive = false;
        isDemo = false;
        direction = "IDLE";
        distance = "HaydouMaps";
        instruction = "Menunggu Google Maps...";
        eta = "";
        gmapsTotalDistMeters = -1.0;
        navSeq++;
        notifyUi();
    }

    public static void clearNav() {
        isLive = false;
        isDemo = false;
        direction = "IDLE";
        distance = "HaydouMaps";
        instruction = "Navigasi selesai";
        eta = "";
        gmapsTotalDistMeters = -1.0;
        routePoints = null;
        routePointsCar = null;
        routePointsBike = null;
        routeDistCar = -1.0;
        routeDistBike = -1.0;
        routeUsingBike = false;
        routeProfileLabel = "Otomatis";
        routeStatus = "Belum";
        autoMatchDone = false;
        destPoint = null;
        destLabel = "";
        navSeq++;
        mapVersion++;
        notifyUi();
    }

    public static void setDayTheme(Context ctx, boolean day) {
        if (isDayTheme != day) {
            isDayTheme = day;
            mapVersion++;
            if (ctx != null) {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putBoolean(KEY_DAY, day).apply();
            }
            notifyUi();
        }
    }

    public static void saveActiveDestination(Context ctx, MapRenderer.LatLng pt, String label) {
        destPoint = pt;
        destLabel = (label != null) ? label : "";
        if (ctx == null) return;
        SharedPreferences.Editor ed = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        if (pt != null) {
            ed.putString(KEY_DEST_LAT, Double.toString(pt.lat));
            ed.putString(KEY_DEST_LON, Double.toString(pt.lon));
            ed.putString(KEY_DEST_LABEL, destLabel);
            ed.putLong(KEY_DEST_TS, System.currentTimeMillis());
        } else {
            ed.remove(KEY_DEST_LAT).remove(KEY_DEST_LON).remove(KEY_DEST_LABEL).remove(KEY_DEST_TS);
        }
        ed.apply();
    }

    public static void clearActiveDestination(Context ctx) {
        routePoints = null;
        routePointsCar = null;
        routePointsBike = null;
        routeDistCar = -1.0;
        routeDistBike = -1.0;
        routeUsingBike = false;
        routeProfileLabel = "Otomatis";
        routeStatus = "Belum";
        autoMatchDone = false;
        destPoint = null;
        destLabel = "";
        mapVersion++;
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                    .remove(KEY_DEST_LAT).remove(KEY_DEST_LON).remove(KEY_DEST_LABEL).remove(KEY_DEST_TS)
                    .apply();
        }
        notifyUi();
    }

    public static void loadPrefs(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        isDayTheme = sp.getBoolean(KEY_DAY, false);
        if (destPoint == null) {
            long ts = sp.getLong(KEY_DEST_TS, 0L);
            if (ts > 0 && (System.currentTimeMillis() - ts) < DEST_TTL_MS) {
                try {
                    String latS = sp.getString(KEY_DEST_LAT, null);
                    String lonS = sp.getString(KEY_DEST_LON, null);
                    if (latS != null && lonS != null) {
                        destPoint = new MapRenderer.LatLng(Double.parseDouble(latS), Double.parseDouble(lonS));
                        destLabel = sp.getString(KEY_DEST_LABEL, "");
                        if ("Belum".equals(routeStatus)) {
                            routeStatus = "Siap hitung...";
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }
    }

    public static String getSavedMac(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_MAC, "");
    }

    public static String getSavedAuthKey(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_AUTH, "");
    }

    public static void saveWatchConfig(Context ctx, String mac, String authKey) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_MAC, mac != null ? mac.trim() : "")
                .putString(KEY_AUTH, authKey != null ? authKey.trim() : "")
                .apply();
    }

    private static boolean safeEq(String a, String b) {
        if (a == null) return b == null;
        return a.equals(b);
    }
}
