package com.haydou.maps;

import android.app.Notification;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.RemoteViews;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Intercepts active Google Maps turn-by-turn notifications (Indonesian & English),
 * including extracting & classifying Google Maps' actual turn arrow bitmap when the
 * notification text only displays distance + street name (e.g. "150 m" / "ke arah Jl. X").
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
            "(mnt|min|jam|hr|hour|detik|sec|eta|tiba|arriving|pwt|\\d+[:.]\\d{2})",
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

    private long lastPushedNavSeq = -1L;
    private long lastPushAtMs = 0L;

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || !MAPS_PKG.equals(sbn.getPackageName())) return;
        long beforeSeq = NavState.navSeq;
        if (parseNotification(sbn)) {
            long now = System.currentTimeMillis();
            if (NavState.navSeq != lastPushedNavSeq && (NavState.navSeq != beforeSeq || (now - lastPushAtMs) > 2500L)) {
                if ((now - lastPushAtMs) >= 750L) {
                    lastPushedNavSeq = NavState.navSeq;
                    lastPushAtMs = now;
                    pushUpdateToBridge();
                }
            }
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null || !MAPS_PKG.equals(sbn.getPackageName())) return;
        // Only clear nav text (KEEP routePoints & destPoint intact in case Google Maps just swapped notifications!)
        if (!scanActive() && !NavState.isDemo && NavState.isLive) {
            NavState.clearNavKeepRoute();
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
        String extraTitle = "";
        String extraText = "";
        String extraSub = "";
        Bundle ex = n.extras;
        if (ex != null) {
            extraTitle = cleanText(ex.getCharSequence(Notification.EXTRA_TITLE));
            extraText = cleanText(ex.getCharSequence(Notification.EXTRA_TEXT));
            extraSub = cleanText(ex.getCharSequence(Notification.EXTRA_SUB_TEXT));
            addClean(lines, extraTitle);
            addClean(lines, extraText);
            addClean(lines, extraSub);
            addClean(lines, ex.getCharSequence(Notification.EXTRA_BIG_TEXT));
            addClean(lines, ex.getCharSequence(Notification.EXTRA_INFO_TEXT));
            addClean(lines, ex.getCharSequence(Notification.EXTRA_SUMMARY_TEXT));
            CharSequence[] textLines = ex.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
            if (textLines != null) {
                for (CharSequence cs : textLines) addClean(lines, cs);
            }
        }

        // Inflate Google Maps RemoteViews with MAPS_PKG context so its drawables & text actually resolve!
        Bitmap arrowBmp = null;
        RemoteViews rv = (n.bigContentView != null) ? n.bigContentView : n.contentView;
        if (rv != null) {
            try {
                Context mapsCtx = createPackageContext(MAPS_PKG, Context.CONTEXT_IGNORE_SECURITY);
                FrameLayout parent = new FrameLayout(mapsCtx);
                View inflated = rv.apply(mapsCtx, parent);
                collectTextViews(inflated, lines);
                arrowBmp = findLargestIconBitmap(inflated);
            } catch (Throwable ignored) {
                try {
                    FrameLayout parent = new FrameLayout(this);
                    View inflated = rv.apply(this, parent);
                    collectTextViews(inflated, lines);
                    arrowBmp = findLargestIconBitmap(inflated);
                } catch (Throwable ignored2) {}
            }
        }

        if (arrowBmp == null) {
            arrowBmp = extractLargeIconBitmap(n);
        }

        if (lines.isEmpty()) return false;

        StringBuilder joinedSb = new StringBuilder();
        for (String l : lines) joinedSb.append(' ').append(l);
        String allJoined = joinedSb.toString();

        String dist = "";
        String instr = "";
        String eta = "";

        // Fast-path for standard Android 12-15 Google Maps notifications:
        // title="150 m", text="ke arah Jl. X" / "Jl. X", subText="6 mnt · 1,3 km · PWT: 18.43"
        if (!extraTitle.isEmpty()) {
            Matcher tm = DIST_PREFIX.matcher(extraTitle);
            if (tm.matches()) {
                dist = tm.group(1).trim();
                String rest = tm.group(2) != null ? tm.group(2).trim() : "";
                if (!rest.isEmpty()) instr = rest;
            }
        }
        if (instr.isEmpty() && !extraText.isEmpty()) {
            instr = extraText;
        }
        if (!extraSub.isEmpty() && ETA_HINT.matcher(extraSub).find()) {
            eta = extraSub;
        }

        for (String line : lines) {
            String low = line.toLowerCase(Locale.ROOT);
            if (low.equals("keluar dari navigasi") || low.equals("exit navigation")
                    || low.equals("keluar") || low.equals("exit")
                    || low.equals("bisukan") || low.equals("mute")
                    || low.equals("maps") || low.equals("google maps")) {
                continue;
            }
            if (eta.isEmpty() && ETA_HINT.matcher(line).find()
                    && (line.contains("\u00b7") || line.contains("-") || low.contains("mnt")
                    || low.contains("min") || low.contains("jam") || low.contains("pwt"))) {
                eta = line;
                continue;
            }
            Matcher dm = DIST_PREFIX.matcher(line);
            if (dist.isEmpty() && dm.matches()) {
                dist = dm.group(1).trim();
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
        if (dist.isEmpty()) {
            Matcher im = INLINE_DIST.matcher(allJoined);
            if (im.find()) dist = im.group(1).trim();
        }
        if (dist.isEmpty()) dist = "Lurus";
        if (instr.isEmpty()) instr = "Ikuti rute Google Maps";

        // 1. Check explicit maneuver words first (NEVER treat "ke arah" / "menuju" as STRAIGHT before checking icon!)
        String dir = classifyExplicitTurnText(instr + " " + allJoined);
        String source = "TXT";

        // 2. Analyze Google Maps' actual turn arrow bitmap (handles left/right turns when text only shows street name!)
        if ("UNKNOWN".equals(dir) && arrowBmp != null) {
            dir = classifyArrowBitmap(arrowBmp);
            source = "BMP";
        }

        // 3. Fallback to explicit straight text or default STRAIGHT
        if ("UNKNOWN".equals(dir)) {
            dir = "STRAIGHT";
            source = "DEF";
        }

        String dbg = dir + " (" + source + ")";
        String rawSummary = "T:" + extraTitle + " | X:" + extraText + " | S:" + extraSub;
        NavState.rawMapsNotif = rawSummary;
        if (!dbg.equals(NavState.arrowDebug)) {
            NavState.arrowDebug = dbg;
            NavState.addLog("Google Maps -> " + dir + " [" + source + "] " + dist + " | " + instr + " | " + eta);
        }

        double etaDistMeters = parseDistanceMeters(eta);
        if (etaDistMeters > 0) {
            NavState.autoMatchRouteToGoogleMaps(etaDistMeters);
        }

        NavState.updateNav(true, false, dir, dist, instr, eta);
        return true;
    }

    /** Extract total remaining route distance in meters from Google Maps ETA text (e.g. "9 mnt · 2,7 km"). */
    private static double parseDistanceMeters(String text) {
        if (text == null || text.isEmpty()) return -1.0;
        Matcher m = INLINE_DIST.matcher(text);
        if (!m.find()) return -1.0;
        try {
            String raw = m.group(1).toLowerCase(Locale.ROOT).trim();
            boolean isKm = raw.endsWith("km");
            boolean isMi = raw.endsWith("mi");
            boolean isFt = raw.endsWith("ft");
            String num = raw.replaceAll("[^0-9.,]", "").replace(',', '.');
            if (num.isEmpty()) return -1.0;
            double v = Double.parseDouble(num);
            if (isKm) return v * 1000.0;
            if (isMi) return v * 1609.34;
            if (isFt) return v * 0.3048;
            return v;
        } catch (Throwable ignored) {
            return -1.0;
        }
    }

    /** Matches ONLY explicit turn/maneuver keywords; returns UNKNOWN for generic street text like "ke arah Jl. X". */
    public static String classifyExplicitTurnText(String raw) {
        if (raw == null) return "UNKNOWN";
        String s = raw.toLowerCase(Locale.ROOT);

        if (s.contains("tiba") || s.contains("sampai") || s.contains("tujuan anda")
                || s.contains("arrived") || s.contains("destination")) {
            return "ARRIVE";
        }
        if (s.contains("putar balik") || s.contains("putaran balik") || s.contains("u-turn") || s.contains("u turn")) {
            return "UTURN";
        }
        if (s.contains("bundaran") || s.contains("bunderan") || s.contains("roundabout")
                || s.contains("rotary") || s.contains("keluar ke-")) {
            return "ROUNDABOUT";
        }
        if (s.contains("tajam ke kanan") || s.contains("tajam kanan") || s.contains("sharp right")) {
            return "SHARP_RIGHT";
        }
        if (s.contains("tajam ke kiri") || s.contains("tajam kiri") || s.contains("sharp left")) {
            return "SHARP_LEFT";
        }
        if (s.contains("serong kanan") || s.contains("agak ke kanan") || s.contains("ambil jalur kanan")
                || s.contains("tetap di kanan") || s.contains("ambil kanan")
                || s.contains("slight right") || s.contains("keep right") || s.contains("exit right")) {
            return "SLIGHT_RIGHT";
        }
        if (s.contains("serong kiri") || s.contains("agak ke kiri") || s.contains("ambil jalur kiri")
                || s.contains("tetap di kiri") || s.contains("ambil kiri")
                || s.contains("slight left") || s.contains("keep left") || s.contains("exit left")) {
            return "SLIGHT_LEFT";
        }
        if (s.contains("belok kanan") || s.contains("ke kanan") || s.contains("turn right") || s.contains("kanan")) {
            return "RIGHT";
        }
        if (s.contains("belok kiri") || s.contains("ke kiri") || s.contains("turn left") || s.contains("kiri")) {
            return "LEFT";
        }
        if (s.contains("lurus terus") || s.contains("tetap lurus") || s.contains("go straight")) {
            return "STRAIGHT";
        }
        return "UNKNOWN";
    }

    /**
     * Geometric classifier for Google Maps maneuver bitmaps (transparent OR colored badge).
     * Compares upper-half vs lower-half horizontal center of mass (shaft vs arrowhead) + symmetry.
     */
    private String classifyArrowBitmap(Bitmap bmp) {
        if (bmp == null) return "UNKNOWN";
        try {
            int w = bmp.getWidth();
            int h = bmp.getHeight();
            if (w < 16 || h < 16) return "UNKNOWN";

            // Detect whether corners are transparent or opaque solid background
            int c0 = bmp.getPixel(1, 1);
            boolean transparentBg = Color.alpha(c0) < 60;
            int bgR = Color.red(c0), bgG = Color.green(c0), bgB = Color.blue(c0);

            int minX = w, maxX = -1, minY = h, maxY = -1;
            int fgCount = 0;
            boolean[][] mask = new boolean[h][w];

            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int px = bmp.getPixel(x, y);
                    int a = Color.alpha(px);
                    boolean isFg;
                    if (transparentBg) {
                        int lum = (Color.red(px) + Color.green(px) + Color.blue(px)) / 3;
                        isFg = (a > 100 && lum > 110);
                    } else {
                        int dr = Math.abs(Color.red(px) - bgR);
                        int dg = Math.abs(Color.green(px) - bgG);
                        int db = Math.abs(Color.blue(px) - bgB);
                        int dist = dr + dg + db;
                        int lum = (Color.red(px) + Color.green(px) + Color.blue(px)) / 3;
                        isFg = (a > 120 && (dist > 150 || lum > 205));
                    }
                    if (isFg) {
                        mask[y][x] = true;
                        fgCount++;
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (y < minY) minY = y;
                        if (y > maxY) maxY = y;
                    }
                }
            }

            if (fgCount < 20 || maxX <= minX || maxY <= minY) return "UNKNOWN";

            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            int splitY = minY + (int) (bh * 0.55f);

            double upSumX = 0, lowSumX = 0;
            int upCnt = 0, lowCnt = 0;
            int lowMinX = maxX, lowMaxX = minX;

            // Also track y-centroid of extreme left & extreme right columns to tell sharp vs normal vs slight turn
            double leftEdgeSumY = 0, rightEdgeSumY = 0;
            int leftEdgeCnt = 0, rightEdgeCnt = 0;
            int edgeBand = Math.max(2, bw / 5);

            for (int y = minY; y <= maxY; y++) {
                for (int x = minX; x <= maxX; x++) {
                    if (!mask[y][x]) continue;
                    if (y <= splitY) {
                        upSumX += x;
                        upCnt++;
                    } else {
                        lowSumX += x;
                        lowCnt++;
                        if (x < lowMinX) lowMinX = x;
                        if (x > lowMaxX) lowMaxX = x;
                    }
                    if (x <= minX + edgeBand) {
                        leftEdgeSumY += y;
                        leftEdgeCnt++;
                    }
                    if (x >= maxX - edgeBand) {
                        rightEdgeSumY += y;
                        rightEdgeCnt++;
                    }
                }
            }

            if (upCnt < 8 || lowCnt < 6) return "UNKNOWN";

            double upAvgX = upSumX / upCnt;
            double lowAvgX = lowSumX / lowCnt;
            double shiftNorm = (upAvgX - lowAvgX) / (double) bw; // Negative => points LEFT, Positive => points RIGHT
            double lowSpread = (lowMaxX - lowMinX) / (double) bw;

            // Detect U-Turn: wide two-legged bottom half with a clear gap between legs
            if (lowSpread > 0.58) {
                int midLowX = (lowMinX + lowMaxX) / 2;
                int gapTestY = minY + (int) (bh * 0.78f);
                boolean midEmpty = true;
                for (int dx = -1; dx <= 1; dx++) {
                    int tx = Math.max(minX, Math.min(maxX, midLowX + dx));
                    if (mask[gapTestY][tx]) {
                        midEmpty = false;
                        break;
                    }
                }
                if (midEmpty) return "UTURN";
            }

            // Detect Left / Right based on shaft (lower) vs arrowhead (upper) horizontal shift!
            // Also compare upper center vs bounding box center for icons where shaft is centered
            double bboxMidX = (minX + maxX) / 2.0;
            double lowOffsetFromMid = (lowAvgX - bboxMidX) / (double) bw; // >0 means shaft sits on RIGHT -> arrow turns LEFT!

            // Strong signal: for a LEFT turn, shaft is on right side (lowOffset > +0.08) and upper extends left (shiftNorm < -0.06)
            if (shiftNorm < -0.07 || lowOffsetFromMid > 0.11) {
                double tipYNorm = (leftEdgeCnt > 0) ? ((leftEdgeSumY / leftEdgeCnt) - minY) / (double) bh : 0.35;
                if (tipYNorm > 0.56) return "SHARP_LEFT";
                if (tipYNorm < 0.24 && Math.abs(shiftNorm) < 0.16) return "SLIGHT_LEFT";
                return "LEFT";
            }

            // For a RIGHT turn, shaft is on left side (lowOffset < -0.08) and upper extends right (shiftNorm > +0.06)
            if (shiftNorm > 0.07 || lowOffsetFromMid < -0.11) {
                double tipYNorm = (rightEdgeCnt > 0) ? ((rightEdgeSumY / rightEdgeCnt) - minY) / (double) bh : 0.35;
                if (tipYNorm > 0.56) return "SHARP_RIGHT";
                if (tipYNorm < 0.24 && Math.abs(shiftNorm) < 0.16) return "SLIGHT_RIGHT";
                return "RIGHT";
            }

            return "STRAIGHT";
        } catch (Throwable ignored) {
            return "UNKNOWN";
        }
    }

    private Bitmap findLargestIconBitmap(View v) {
        if (v == null) return null;
        Bitmap best = null;
        if (v instanceof ImageView) {
            Bitmap b = drawableToBitmap(((ImageView) v).getDrawable());
            if (b != null && b.getWidth() >= 24 && b.getHeight() >= 24) {
                best = b;
            }
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                Bitmap child = findLargestIconBitmap(vg.getChildAt(i));
                if (child != null && (best == null || (child.getWidth() * child.getHeight() > best.getWidth() * best.getHeight()))) {
                    best = child;
                }
            }
        }
        return best;
    }

    @SuppressWarnings("deprecation")
    private Bitmap extractLargeIconBitmap(Notification n) {
        try {
            Icon icon = n.getLargeIcon();
            if (icon != null) {
                Drawable d = icon.loadDrawable(this);
                Bitmap b = drawableToBitmap(d);
                if (b != null) return b;
            }
        } catch (Throwable ignored) {}
        try {
            if (n.extras != null) {
                Object obj = n.extras.get(Notification.EXTRA_LARGE_ICON);
                if (obj instanceof Bitmap) return (Bitmap) obj;
                if (obj instanceof Icon) {
                    return drawableToBitmap(((Icon) obj).loadDrawable(this));
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private Bitmap drawableToBitmap(Drawable d) {
        if (d == null) return null;
        try {
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();
            if (w <= 0) w = 64;
            if (h <= 0) h = 64;
            if (w > 128) w = 128;
            if (h > 128) h = 128;
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            d.setBounds(0, 0, w, h);
            d.draw(c);
            return bmp;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private void collectTextViews(View v, List<String> out) {
        if (v == null) return;
        if (v instanceof TextView) {
            addClean(out, ((TextView) v).getText());
        }
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectTextViews(vg.getChildAt(i), out);
            }
        }
    }

    private static String cleanText(CharSequence cs) {
        if (cs == null) return "";
        return cs.toString()
                .replace('\u00A0', ' ')
                .replace('\u202F', ' ')
                .replace('\u2009', ' ')
                .replace('\n', ' ')
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static void addClean(List<String> list, CharSequence cs) {
        String s = cleanText(cs);
        if (s.isEmpty() || s.length() > 140) return;
        for (String existing : list) {
            if (existing.equalsIgnoreCase(s)) return;
        }
        list.add(s);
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
