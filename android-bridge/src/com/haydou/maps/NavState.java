package com.haydou.maps;

import android.content.Context;
import android.content.SharedPreferences;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Shared navigation, route, GPS, theme, and Bluetooth connection state. */
public final class NavState {
    private static final String PREFS = "haydou_maps_prefs";
    private static final String KEY_MAC = "watch_mac";
    private static final String KEY_AUTH = "watch_auth_key";
    private static final String KEY_DAY = "day_theme";
    private static final String KEY_MODE = "nav_mode";

    public static final int MODE_MIRROR = 0;
    public static final int MODE_GPS = 1;

    public interface UiObserver {
        void onStateChanged();
    }

    public static volatile boolean serviceRunning = false;
    public static volatile boolean watchConnected = false;
    public static volatile boolean listenerConnected = false;
    public static volatile boolean mirrorActive = false;
    public static volatile int navMode = MODE_MIRROR;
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
    public static volatile String instruction = "Buka Google Maps atau tekan Demo";
    public static volatile String eta = "";
    public static volatile String arrowDebug = "";
    public static volatile String rawMapsNotif = "";
    public static volatile long navSeq = 0;

    // Live GPS (only considered valid when hasGpsFix == true)
    public static volatile double gpsLat = 0.0;
    public static volatile double gpsLon = 0.0;
    public static volatile float gpsBearing = 0f;
    public static volatile boolean hasBearing = false;
    public static volatile boolean hasGpsFix = false;
    public static volatile long gpsTimeMs = 0;

    // Active OSRM route
    public static volatile List<MapRenderer.LatLng> routePoints = null;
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

    public static void clearNavKeepRoute() {
        isLive = false;
        isDemo = false;
        direction = "IDLE";
        distance = "HaydouMaps";
        instruction = "Menunggu Google Maps...";
        eta = "";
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
        routePoints = null;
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

    public static void setNavMode(Context ctx, int mode) {
        if (mode != MODE_MIRROR && mode != MODE_GPS) return;
        if (navMode != mode) {
            navMode = mode;
            if (ctx != null) {
                ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putInt(KEY_MODE, mode).apply();
            }
            notifyUi();
        }
    }

    public static void loadPrefs(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        isDayTheme = sp.getBoolean(KEY_DAY, false);
        navMode = sp.getInt(KEY_MODE, MODE_MIRROR);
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
