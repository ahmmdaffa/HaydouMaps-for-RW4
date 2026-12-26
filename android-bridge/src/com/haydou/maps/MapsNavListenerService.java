package com.haydou.maps;

import android.app.Notification;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.RemoteViews;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Intercepts active Google Maps turn-by-turn navigation notifications (Indonesian & English)
 * and forwards them to WatchBridgeService -> Redmi Watch 4.
 */
public class MapsNavListenerService extends NotificationListenerService {
    private static final String MAPS_PKG = "com.google.android.apps.maps";

    private static final Pattern DIST_PREFIX = Pattern.compile(
            "^(\\d+(?:[.,]\\d+)?\\s*(?:km|m|ft|mi|yd))\\b[\\s\\u00b7\\u2022\\-\\u2013\\u2014:]*(.*)$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern INLINE_DIST = Pattern.compile(
            "\\b(\\d+(?:[.,]\\d+)?\\s*(?:km|m|ft|mi))\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern ETA_HINT = Pattern.compile(
            "(mnt|min|jam|hr|hour|detik|sec|eta|tiba|arriving|\\d+[:.]\\d{2})",
            Pattern.CASE_INSENSITIVE);

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        NavState.listenerConnected = true;
        NavState.addLog("Listener notifikasi Google Maps aktif");
        scanActive();
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        NavState.listenerConnected = false;
        NavState.notifyUi();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !MAPS_PKG.equals(sbn.getPackageName())) return;
        if (parseNotification(sbn)) {
            pushUpdateToBridge();
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null || !MAPS_PKG.equals(sbn.getPackageName())) return;
        if (!scanActive() && !NavState.isDemo) {
            NavState.clearNav();
            pushClearToBridge();
        }
    }

    private boolean scanActive() {
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active == null) return false;
            for (StatusBarNotification sbn : active) {
                if (sbn != null && MAPS_PKG.equals(sbn.getPackageName())) {
                    if (parseNotification(sbn)) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean parseNotification(StatusBarNotification sbn) {
        Notification n = sbn.getNotification();
        if (n == null) return false;

        boolean ongoing = Notification.CATEGORY_NAVIGATION.equals(n.category)
                || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0
                || (n.flags & Notification.FLAG_FOREGROUND_SERVICE) != 0;

        List<String> lines = new ArrayList<>();
        Bundle ex = n.extras;
        if (ex != null) {
            addClean(lines, ex.getCharSequence(Notification.EXTRA_TITLE));
            addClean(lines, ex.getCharSequence(Notification.EXTRA_TEXT));
            addClean(lines, ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
            addClean(lines, ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
            addClean(lines, ex.getCharSequence(Notification.EXTRA_INFO_TEXT));
        }

        // Also inspect RemoteViews (Google Maps frequently puts street/distance in custom layout)
        extractRemoteViewsText(n.bigContentView, lines);
        extractRemoteViewsText(n.contentView, lines);

        if (lines.isEmpty()) return false;

        String dist = "";
        String instr = "";
        String eta = "";
        String allJoined = "";

        for (String line : lines) {
            allJoined = allJoined + " " + line;
            String low = line.toLowerCase(Locale.ROOT);
            if (low.equals("keluar dari navigasi") || low.equals("exit navigation")
                    || low.contains("google maps")) {
                continue;
            }
            if (eta.isEmpty() && ETA_HINT.matcher(line).find()) {
                eta = line;
                continue;
            }
            Matcher dm = DIST_PREFIX.matcher(line);
            if (dm.find()) {
                if (dist.isEmpty()) dist = dm.group(1).trim();
                String rest = dm.group(2) != null ? dm.group(2).trim() : "";
                if (!rest.isEmpty() && instr.isEmpty()) instr = rest;
                continue;
            }
            if (instr.isEmpty()) {
                instr = line;
            } else if (dist.isEmpty()) {
                Matcher im = INLINE_DIST.matcher(line);
                if (im.find()) dist = im.group(1).trim();
            }
        }

        if (!ongoing && dist.isEmpty() && eta.isEmpty()) return false;

        String dir = detectDirection(allJoined);
        if (dist.isEmpty()) dist = "Lurus";
        if (instr.isEmpty()) instr = "Ikuti rute Google Maps";

        NavState.updateNav(true, false, dir, dist, instr, eta);
        return true;
    }

    private void extractRemoteViewsText(RemoteViews rv, List<String> out) {
        if (rv == null) return;
        try {
            FrameLayout parent = new FrameLayout(this);
            View v = rv.apply(this, parent);
            collectTextViews(v, out);
        } catch (Throwable ignored) {}
    }

    private void collectTextViews(View v, List<String> out) {
        if (v instanceof TextView) {
            addClean(out, ((TextView) v).getText());
        } else if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectTextViews(vg.getChildAt(i), out);
            }
        }
    }

    private static void addClean(List<String> list, CharSequence cs) {
        if (cs == null) return;
        String s = cs.toString().replace('\n', ' ').replaceAll("\\s+", " ").trim();
        if (s.isEmpty() || s.length() > 140) return;
        for (String existing : list) {
            if (existing.equalsIgnoreCase(s)) return;
        }
        list.add(s);
    }

    public static String detectDirection(String raw) {
        if (raw == null) return "STRAIGHT";
        String s = raw.toLowerCase(Locale.ROOT);

        if (s.contains("tiba") || s.contains("tujuan") || s.contains("arrive") || s.contains("destination")) {
            return "ARRIVE";
        }
        if (s.contains("putar balik") || s.contains("u-turn") || s.contains("u turn")) {
            return "UTURN";
        }
        if (s.contains("bundaran") || s.contains("roundabout") || s.contains("rotary") || s.contains("keluar ke-")) {
            return "ROUNDABOUT";
        }
        if (s.contains("tajam ke kanan") || s.contains("belok tajam kanan") || s.contains("sharp right")) {
            return "SHARP_RIGHT";
        }
        if (s.contains("tajam ke kiri") || s.contains("belok tajam kiri") || s.contains("sharp left")) {
            return "SHARP_LEFT";
        }
        if (s.contains("serong kanan") || s.contains("ambil jalur kanan") || s.contains("tetap di kanan")
                || s.contains("slight right") || s.contains("keep right")) {
            return "SLIGHT_RIGHT";
        }
        if (s.contains("serong kiri") || s.contains("ambil jalur kiri") || s.contains("tetap di kiri")
                || s.contains("slight left") || s.contains("keep left")) {
            return "SLIGHT_LEFT";
        }
        if (s.contains("kanan") || s.contains("right")) {
            return "RIGHT";
        }
        if (s.contains("kiri") || s.contains("left")) {
            return "LEFT";
        }
        return "STRAIGHT";
    }

    private void pushUpdateToBridge() {
        if (!NavState.serviceRunning) return;
        try {
            Intent i = new Intent(this, WatchBridgeService.class);
            i.setAction(WatchBridgeService.ACTION_PUSH_NAV);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {}
    }

    private void pushClearToBridge() {
        if (!NavState.serviceRunning) return;
        try {
            Intent i = new Intent(this, WatchBridgeService.class);
            i.setAction(WatchBridgeService.ACTION_PUSH_CLEAR);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(i);
            else startService(i);
        } catch (Throwable ignored) {}
    }
}
