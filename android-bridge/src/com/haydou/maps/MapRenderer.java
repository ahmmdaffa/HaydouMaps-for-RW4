package com.haydou.maps;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.util.LruCache;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Free geocoding (Nominatim), road routing (OSRM), and dual-theme OpenStreetMap JPEG renderer
 * sized specifically for Redmi Watch 4 (240x136 -> ~5-8 KB JPEG over SPP V1).
 */
public final class MapRenderer {
    public static final int MAP_W = 240;
    public static final int MAP_H = 136;
    private static final int TILE_SIZE = 256;
    private static final String UA = "HaydouMaps/1.0 (RedmiWatch4; non-commercial)";

    private static final LruCache<String, Bitmap> TILE_CACHE = new LruCache<>(48);

    public static final class LatLng {
        public final double lat;
        public final double lon;

        public LatLng(double lat, double lon) {
            this.lat = lat;
            this.lon = lon;
        }
    }

    public static final class RouteResult {
        public final List<LatLng> points;
        public final double distanceMeters;
        public final double durationSeconds;
        public final String destName;

        public RouteResult(List<LatLng> pts, double dist, double dur, String name) {
            this.points = pts;
            this.distanceMeters = dist;
            this.durationSeconds = dur;
            this.destName = name;
        }
    }

    private MapRenderer() {}

    /** Resolve destination from raw coordinates, Google Maps share link, or place name. */
    public static LatLng resolveDestination(String query, double nearLat, double nearLon) {
        if (query == null) return null;
        String q = query.trim();
        if (q.isEmpty()) return null;

        LatLng direct = extractCoords(q);
        if (direct != null) return direct;

        // Follow Google Maps short share link if present
        String url = extractFirstUrl(q);
        if (url != null) {
            String resolved = resolveRedirects(url);
            LatLng fromUrl = extractCoords(resolved);
            if (fromUrl != null) return fromUrl;
        }

        // Remove URLs & search text via Nominatim
        String cleaned = q.replaceAll("https?://\\S+", "").trim();
        if (cleaned.isEmpty()) cleaned = q;
        try {
            String encoded = URLEncoder.encode(cleaned, "UTF-8");
            String viewbox = String.format(Locale.US, "&viewbox=%.4f,%.4f,%.4f,%.4f",
                    nearLon - 0.5, nearLat + 0.5, nearLon + 0.5, nearLat - 0.5);
            String api = "https://nominatim.openstreetmap.org/search?format=json&limit=1&q="
                    + encoded + viewbox;
            String body = httpGetText(api);
            if (body != null) {
                JSONArray arr = new JSONArray(body);
                if (arr.length() > 0) {
                    JSONObject o = arr.getJSONObject(0);
                    return new LatLng(
                            Double.parseDouble(o.getString("lat")),
                            Double.parseDouble(o.getString("lon")));
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Compute road polyline via free public OSRM server. */
    public static RouteResult fetchRoute(double startLat, double startLon, double destLat, double destLon, String destName) {
        try {
            String url = String.format(Locale.US,
                    "https://router.project-osrm.org/route/v1/driving/%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson",
                    startLon, startLat, destLon, destLat);
            String body = httpGetText(url);
            if (body == null) return null;
            JSONObject root = new JSONObject(body);
            JSONArray routes = root.optJSONArray("routes");
            if (routes == null || routes.length() == 0) return null;
            JSONObject route = routes.getJSONObject(0);
            double dist = route.optDouble("distance", 0);
            double dur = route.optDouble("duration", 0);
            JSONArray coords = route.getJSONObject("geometry").getJSONArray("coordinates");
            List<LatLng> pts = new ArrayList<>(coords.length());
            for (int i = 0; i < coords.length(); i++) {
                JSONArray c = coords.getJSONArray(i);
                pts.add(new LatLng(c.getDouble(1), c.getDouble(0)));
            }
            return new RouteResult(pts, dist, dur, destName);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Render live street map + route polyline + GPS heading dot to lightweight JPEG bytes. */
    public static byte[] renderMapJpeg(
            double centerLat,
            double centerLon,
            float bearingDeg,
            List<LatLng> routePoints,
            LatLng destPoint,
            boolean isDayTheme) {

        Bitmap bmp = Bitmap.createBitmap(MAP_W, MAP_H, Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(isDayTheme ? Color.parseColor("#E2E8F0") : Color.parseColor("#0B1220"));

        int zoom = 16;
        double worldSize = TILE_SIZE * (1 << zoom);
        double centerX = lonToWorldX(centerLon, worldSize);
        double centerY = latToWorldY(centerLat, worldSize);
        double originX = centerX - (MAP_W / 2.0);
        double originY = centerY - (MAP_H * 0.62); // Put GPS slightly lower so more road ahead is visible!

        int minTx = (int) Math.floor(originX / TILE_SIZE);
        int maxTx = (int) Math.floor((originX + MAP_W) / TILE_SIZE);
        int minTy = (int) Math.floor(originY / TILE_SIZE);
        int maxTy = (int) Math.floor((originY + MAP_H) / TILE_SIZE);
        int maxIdx = (1 << zoom) - 1;

        Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (!isDayTheme) {
            // Crisp Google Maps Night Navigation dark color matrix
            ColorMatrix darkCm = new ColorMatrix(new float[]{
                    -0.84f, 0f,     0f,     0f, 224f,
                     0f,   -0.82f,  0f,     0f, 230f,
                     0f,    0f,    -0.74f,  0f, 240f,
                     0f,    0f,     0f,     1f,   0f
            });
            tilePaint.setColorFilter(new ColorMatrixColorFilter(darkCm));
        }

        boolean anyTile = false;
        for (int ty = minTy; ty <= maxTy; ty++) {
            if (ty < 0 || ty > maxIdx) continue;
            for (int tx = minTx; tx <= maxTx; tx++) {
                int wx = ((tx % (maxIdx + 1)) + (maxIdx + 1)) % (maxIdx + 1);
                Bitmap tile = fetchOsmTile(zoom, wx, ty);
                if (tile != null) {
                    anyTile = true;
                    float dx = (float) (tx * TILE_SIZE - originX);
                    float dy = (float) (ty * TILE_SIZE - originY);
                    canvas.drawBitmap(tile, dx, dy, tilePaint);
                }
            }
        }

        // Clean fallback grid if offline / tile temporarily unavailable
        if (!anyTile) {
            Paint grid = new Paint();
            grid.setColor(isDayTheme ? Color.parseColor("#CBD5E1") : Color.parseColor("#182436"));
            grid.setStrokeWidth(1.5f);
            for (int x = 24; x < MAP_W; x += 36) canvas.drawLine(x, 0, x, MAP_H, grid);
            for (int y = 20; y < MAP_H; y += 34) canvas.drawLine(0, y, MAP_W, y, grid);
        }

        // Draw route polyline
        if (routePoints != null && routePoints.size() >= 2) {
            Path path = new Path();
            boolean first = true;
            for (LatLng pt : routePoints) {
                float sx = (float) (lonToWorldX(pt.lon, worldSize) - originX);
                float sy = (float) (latToWorldY(pt.lat, worldSize) - originY);
                if (first) {
                    path.moveTo(sx, sy);
                    first = false;
                } else {
                    path.lineTo(sx, sy);
                }
            }

            Paint outer = new Paint(Paint.ANTI_ALIAS_FLAG);
            outer.setStyle(Paint.Style.STROKE);
            outer.setStrokeCap(Paint.Cap.ROUND);
            outer.setStrokeJoin(Paint.Join.ROUND);
            outer.setColor(isDayTheme ? Color.argb(110, 15, 76, 129) : Color.argb(120, 37, 99, 235));
            outer.setStrokeWidth(12f);
            canvas.drawPath(path, outer);

            Paint core = new Paint(Paint.ANTI_ALIAS_FLAG);
            core.setStyle(Paint.Style.STROKE);
            core.setStrokeCap(Paint.Cap.ROUND);
            core.setStrokeJoin(Paint.Join.ROUND);
            core.setColor(isDayTheme ? Color.parseColor("#1D4ED8") : Color.parseColor("#22D3EE"));
            core.setStrokeWidth(6.5f);
            canvas.drawPath(path, core);

            Paint inner = new Paint(Paint.ANTI_ALIAS_FLAG);
            inner.setStyle(Paint.Style.STROKE);
            inner.setStrokeCap(Paint.Cap.ROUND);
            inner.setStrokeJoin(Paint.Join.ROUND);
            inner.setColor(isDayTheme ? Color.parseColor("#60A5FA") : Color.parseColor("#00E676"));
            inner.setStrokeWidth(2.6f);
            canvas.drawPath(path, inner);
        }

        // Draw destination pin
        if (destPoint != null) {
            float dx = (float) (lonToWorldX(destPoint.lon, worldSize) - originX);
            float dy = (float) (latToWorldY(destPoint.lat, worldSize) - originY);
            if (dx >= -16 && dx <= MAP_W + 16 && dy >= -16 && dy <= MAP_H + 16) {
                Paint pinBg = new Paint(Paint.ANTI_ALIAS_FLAG);
                pinBg.setColor(Color.parseColor("#EF4444"));
                canvas.drawCircle(dx, dy, 8f, pinBg);
                Paint pinCore = new Paint(Paint.ANTI_ALIAS_FLAG);
                pinCore.setColor(Color.WHITE);
                canvas.drawCircle(dx, dy, 3.2f, pinCore);
            }
        }

        // Draw GPS marker + heading triangle
        float cx = MAP_W / 2f;
        float cy = (float) (MAP_H * 0.62);

        Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        halo.setColor(isDayTheme ? Color.argb(70, 29, 78, 216) : Color.argb(75, 56, 189, 248));
        canvas.drawCircle(cx, cy, 16f, halo);

        canvas.save();
        canvas.rotate(bearingDeg, cx, cy);
        Path nose = new Path();
        nose.moveTo(cx, cy - 15f);
        nose.lineTo(cx - 5.5f, cy - 7f);
        nose.lineTo(cx + 5.5f, cy - 7f);
        nose.close();
        Paint nosePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        nosePaint.setColor(isDayTheme ? Color.parseColor("#0F172A") : Color.parseColor("#00E676"));
        canvas.drawPath(nose, nosePaint);
        canvas.restore();

        Paint whiteRim = new Paint(Paint.ANTI_ALIAS_FLAG);
        whiteRim.setColor(Color.WHITE);
        canvas.drawCircle(cx, cy, 8.5f, whiteRim);

        Paint gpsDot = new Paint(Paint.ANTI_ALIAS_FLAG);
        gpsDot.setColor(Color.parseColor("#2563EB"));
        canvas.drawCircle(cx, cy, 6f, gpsDot);

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 58, baos);
        bmp.recycle();
        return baos.toByteArray();
    }

    /** Realistic Sudirman -> Thamrin -> Bundaran HI demo route in Jakarta. */
    public static List<LatLng> buildDemoRoute() {
        List<LatLng> pts = new ArrayList<>();
        pts.add(new LatLng(-6.2088, 106.8224));
        pts.add(new LatLng(-6.2050, 106.8225));
        pts.add(new LatLng(-6.2015, 106.8227));
        pts.add(new LatLng(-6.1980, 106.8229));
        pts.add(new LatLng(-6.1950, 106.8230));
        pts.add(new LatLng(-6.1945, 106.8242));
        pts.add(new LatLng(-6.1935, 106.8230));
        pts.add(new LatLng(-6.1900, 106.8231));
        return pts;
    }

    private static Bitmap fetchOsmTile(int z, int x, int y) {
        String key = z + "/" + x + "/" + y;
        Bitmap cached = TILE_CACHE.get(key);
        if (cached != null && !cached.isRecycled()) return cached;

        String u = "https://tile.openstreetmap.org/" + z + "/" + x + "/" + y + ".png";
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(u).openConnection();
            conn.setConnectTimeout(5000);
            conn.setReadTimeout(5000);
            conn.setRequestProperty("User-Agent", UA);
            if (conn.getResponseCode() == 200) {
                InputStream is = conn.getInputStream();
                Bitmap b = BitmapFactory.decodeStream(is);
                is.close();
                if (b != null) {
                    TILE_CACHE.put(key, b);
                    return b;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }

    private static double lonToWorldX(double lon, double worldSize) {
        return (lon + 180.0) / 360.0 * worldSize;
    }

    private static double latToWorldY(double lat, double worldSize) {
        double sinLat = Math.sin(lat * Math.PI / 180.0);
        double y = 0.5 - Math.log((1.0 + sinLat) / (1.0 - sinLat)) / (4.0 * Math.PI);
        return y * worldSize;
    }

    private static String extractFirstUrl(String text) {
        int idx = text.indexOf("https://");
        if (idx < 0) idx = text.indexOf("http://");
        if (idx < 0) return null;
        int end = idx;
        while (end < text.length() && !Character.isWhitespace(text.charAt(end))) end++;
        return text.substring(idx, end);
    }

    private static String resolveRedirects(String urlStr) {
        String cur = urlStr;
        try {
            for (int i = 0; i < 4; i++) {
                HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0");
                int code = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                c.disconnect();
                if (code >= 300 && code < 400 && loc != null && !loc.isEmpty()) {
                    cur = loc;
                } else {
                    break;
                }
            }
        } catch (Throwable ignored) {}
        return cur;
    }

    private static LatLng extractCoords(String text) {
        if (text == null) return null;
        Matcher m = Pattern.compile("(-?\\d{1,2}\\.\\d{4,}),\\s*(-?\\d{1,3}\\.\\d{4,})").matcher(text);
        if (m.find()) {
            try {
                return new LatLng(Double.parseDouble(m.group(1)), Double.parseDouble(m.group(2)));
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static String httpGetText(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("User-Agent", UA);
            if (conn.getResponseCode() == 200) {
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
                br.close();
                return sb.toString();
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return null;
    }
}
