package com.haydou.maps;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.DashPathEffect;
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
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Free geocoding (Google Share URL + Photon + Nominatim), OSRM road routing (primary + mirror),
 * and Heading-Up OpenStreetMap JPEG renderer with vivid Google-blue route polyline for Redmi Watch 4.
 */
public final class MapRenderer {
    public static final int MAP_W = 195;
    public static final int MAP_H = 225;
    private static final int TILE_SIZE = 256;
    private static final String UA = "HaydouMaps/1.1.0 (RedmiWatch4; non-commercial)";

    private static final LruCache<String, Bitmap> TILE_CACHE = new LruCache<>(64);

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

    /** Resolve destination from Google Maps share link, raw coordinates, Photon, or Nominatim. */
    public static LatLng resolveDestination(String query, double nearLat, double nearLon, boolean hasNear) {
        if (query == null) return null;
        String q = query.trim();
        if (q.isEmpty()) return null;

        LatLng direct = extractCoords(q);
        if (direct != null) return direct;

        // Follow Google Maps short share URLs (maps.app.goo.gl / goo.gl/maps)
        String url = extractFirstUrl(q);
        if (url != null) {
            String resolved = resolveRedirectsAndBody(url);
            LatLng fromUrl = extractCoords(resolved);
            if (fromUrl != null) return fromUrl;
        }

        // Clean text query for geocoders
        String cleaned = q.replaceAll("https?://\\S+", "").replace('\n', ' ').trim();
        if (cleaned.isEmpty()) cleaned = q;

        // Geocoder 1: Photon (Komoot) — great for Indonesian malls, cafes, streets, biased near GPS
        LatLng photon = geocodePhoton(cleaned, nearLat, nearLon, hasNear);
        if (photon != null) return photon;

        // Geocoder 2: Nominatim (OpenStreetMap)
        LatLng nom = geocodeNominatim(cleaned, nearLat, nearLon, hasNear);
        if (nom != null) return nom;

        return null;
    }

    private static LatLng geocodePhoton(String q, double nearLat, double nearLon, boolean hasNear) {
        try {
            String enc = URLEncoder.encode(q, "UTF-8");
            String api = "https://photon.komoot.io/api/?limit=1&q=" + enc;
            if (hasNear) {
                api += String.format(Locale.US, "&lat=%.5f&lon=%.5f", nearLat, nearLon);
            }
            String body = httpGetText(api);
            if (body == null) return null;
            JSONArray feats = new JSONObject(body).optJSONArray("features");
            if (feats != null && feats.length() > 0) {
                JSONArray coords = feats.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates");
                return new LatLng(coords.getDouble(1), coords.getDouble(0));
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static LatLng geocodeNominatim(String q, double nearLat, double nearLon, boolean hasNear) {
        try {
            String enc = URLEncoder.encode(q, "UTF-8");
            String api = "https://nominatim.openstreetmap.org/search?format=json&limit=1&countrycodes=id&q=" + enc;
            if (hasNear) {
                api += String.format(Locale.US, "&viewbox=%.4f,%.4f,%.4f,%.4f",
                        nearLon - 0.35, nearLat + 0.35, nearLon + 0.35, nearLat - 0.35);
            }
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

    /** Compute road polyline via OSRM (primary server + official FOSSGIS OSM mirror fallback). */
    public static RouteResult fetchRoute(double startLat, double startLon, double destLat, double destLon, String destName) {
        String[] servers = new String[]{
                "https://router.project-osrm.org/route/v1/driving/",
                "https://routing.openstreetmap.de/routed-car/route/v1/driving/"
        };
        for (String base : servers) {
            try {
                String url = String.format(Locale.US,
                        "%s%.6f,%.6f;%.6f,%.6f?overview=full&geometries=geojson",
                        base, startLon, startLat, destLon, destLat);
                String body = httpGetText(url);
                if (body == null) continue;
                JSONObject root = new JSONObject(body);
                JSONArray routes = root.optJSONArray("routes");
                if (routes == null || routes.length() == 0) continue;
                JSONObject route = routes.getJSONObject(0);
                double dist = route.optDouble("distance", 0);
                double dur = route.optDouble("duration", 0);
                JSONArray coords = route.getJSONObject("geometry").getJSONArray("coordinates");
                List<LatLng> pts = new ArrayList<>(coords.length());
                for (int i = 0; i < coords.length(); i++) {
                    JSONArray c = coords.getJSONArray(i);
                    pts.add(new LatLng(c.getDouble(1), c.getDouble(0)));
                }
                if (pts.size() >= 2) {
                    return new RouteResult(pts, dist, dur, destName);
                }
            } catch (Throwable ignored) {}
        }
        return null;
    }

    /** Distance in meters between two WGS84 points. */
    public static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLon = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    /** Approximate minimum distance from point to route polyline vertices. */
    public static double minDistanceToRouteMeters(double lat, double lon, List<LatLng> route) {
        if (route == null || route.isEmpty()) return Double.MAX_VALUE;
        double best = Double.MAX_VALUE;
        for (LatLng p : route) {
            double d = distanceMeters(lat, lon, p.lat, p.lon);
            if (d < best) best = d;
        }
        return best;
    }

    /** Compute compass bearing (0..360 deg) from point A to point B. */
    public static float computeBearing(double lat1, double lon1, double lat2, double lon2) {
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double dLon = Math.toRadians(lon2 - lon1);
        double y = Math.sin(dLon) * Math.cos(phi2);
        double x = Math.cos(phi1) * Math.sin(phi2) - Math.sin(phi1) * Math.cos(phi2) * Math.cos(dLon);
        double deg = Math.toDegrees(Math.atan2(y, x));
        return (float) ((deg + 360.0) % 360.0);
    }

    /**
     * Render Heading-Up OpenStreetMap + vivid Google-blue route polyline + GPS chevron to JPEG.
     * Rotates map by -bearingDeg around the GPS marker when moving, matching Google Maps phone!
     */
    public static byte[] renderMapJpeg(
            double centerLat,
            double centerLon,
            float bearingDeg,
            boolean rotateHeadingUp,
            List<LatLng> routePoints,
            LatLng destPoint,
            boolean isDayTheme) {

        Bitmap bmp = Bitmap.createBitmap(MAP_W, MAP_H, Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(isDayTheme ? Color.parseColor("#E2E8F0") : Color.parseColor("#14181F"));

        // Zoom 15 shows ~500m ahead so the blue route polyline & upcoming turns are clearly visible!
        int zoom = 15;
        double worldSize = TILE_SIZE * (1 << zoom);
        double centerX = lonToWorldX(centerLon, worldSize);
        double centerY = latToWorldY(centerLat, worldSize);

        // Anchor GPS marker near lower-center so more road ahead is visible between top & bottom HUDs
        float anchorX = MAP_W / 2f;
        float anchorY = MAP_H * 0.62f;
        double originX = centerX - anchorX;
        double originY = centerY - anchorY;

        // Fetch extra padding tiles so rotation by any angle leaves ZERO empty black corners
        int padPx = rotateHeadingUp ? 130 : 24;
        int minTx = (int) Math.floor((originX - padPx) / TILE_SIZE);
        int maxTx = (int) Math.floor((originX + MAP_W + padPx) / TILE_SIZE);
        int minTy = (int) Math.floor((originY - padPx) / TILE_SIZE);
        int maxTy = (int) Math.floor((originY + MAP_H + padPx) / TILE_SIZE);
        int maxIdx = (1 << zoom) - 1;

        Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (!isDayTheme) {
            // Desaturated neutral dark charcoal matrix (NO neon blue/purple tint!) so the blue route line pops!
            ColorMatrix darkCm = new ColorMatrix(new float[]{
                    -0.25f, -0.50f, -0.10f, 0f, 224f,
                    -0.25f, -0.50f, -0.10f, 0f, 228f,
                    -0.25f, -0.50f, -0.10f, 0f, 234f,
                     0f,     0f,     0f,    1f,   0f
            });
            tilePaint.setColorFilter(new ColorMatrixColorFilter(darkCm));
        }

        // Rotate world around (anchorX, anchorY) by -bearingDeg for Heading-Up view
        canvas.save();
        if (rotateHeadingUp) {
            canvas.rotate(-bearingDeg, anchorX, anchorY);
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

        if (!anyTile) {
            Paint grid = new Paint();
            grid.setColor(isDayTheme ? Color.parseColor("#CBD5E1") : Color.parseColor("#182436"));
            grid.setStrokeWidth(1.5f);
            for (int x = -padPx; x < MAP_W + padPx; x += 34) canvas.drawLine(x, -padPx, x, MAP_H + padPx, grid);
            for (int y = -padPx; y < MAP_H + padPx; y += 34) canvas.drawLine(-padPx, y, MAP_W + padPx, y, grid);
        }

        // Draw vivid Google-Maps Blue Route Polyline!
        if (routePoints != null && routePoints.size() >= 2) {
            Path path = new Path();
            // Connect current GPS dot to first route vertex if user is slightly inside a small residential alley (<250m)
            LatLng p0 = routePoints.get(0);
            if (distanceMeters(centerLat, centerLon, p0.lat, p0.lon) < 250.0) {
                path.moveTo(anchorX, anchorY);
                path.lineTo((float) (lonToWorldX(p0.lon, worldSize) - originX),
                        (float) (latToWorldY(p0.lat, worldSize) - originY));
            } else {
                path.moveTo((float) (lonToWorldX(p0.lon, worldSize) - originX),
                        (float) (latToWorldY(p0.lat, worldSize) - originY));
            }
            for (int i = 1; i < routePoints.size(); i++) {
                LatLng pt = routePoints.get(i);
                float sx = (float) (lonToWorldX(pt.lon, worldSize) - originX);
                float sy = (float) (latToWorldY(pt.lat, worldSize) - originY);
                path.lineTo(sx, sy);
            }

            // Outer dark navy casing for razor-sharp separation
            Paint casing = new Paint(Paint.ANTI_ALIAS_FLAG);
            casing.setStyle(Paint.Style.STROKE);
            casing.setStrokeCap(Paint.Cap.ROUND);
            casing.setStrokeJoin(Paint.Join.ROUND);
            casing.setColor(Color.parseColor("#0B2559"));
            casing.setStrokeWidth(14f);
            canvas.drawPath(path, casing);

            // Vivid electric Google-Maps Blue core
            Paint blueCore = new Paint(Paint.ANTI_ALIAS_FLAG);
            blueCore.setStyle(Paint.Style.STROKE);
            blueCore.setStrokeCap(Paint.Cap.ROUND);
            blueCore.setStrokeJoin(Paint.Join.ROUND);
            blueCore.setColor(isDayTheme ? Color.parseColor("#2563EB") : Color.parseColor("#00B4FF"));
            blueCore.setStrokeWidth(9f);
            canvas.drawPath(path, blueCore);

            // Bright sky-white center gleam
            Paint hi = new Paint(Paint.ANTI_ALIAS_FLAG);
            hi.setStyle(Paint.Style.STROKE);
            hi.setStrokeCap(Paint.Cap.ROUND);
            hi.setStrokeJoin(Paint.Join.ROUND);
            hi.setColor(Color.parseColor("#E0F2FE"));
            hi.setStrokeWidth(2.6f);
            canvas.drawPath(path, hi);
        } else if (destPoint != null) {
            // Dashed blue guide line toward destination while OSRM is still calculating/offline
            float dx = (float) (lonToWorldX(destPoint.lon, worldSize) - originX);
            float dy = (float) (latToWorldY(destPoint.lat, worldSize) - originY);
            Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
            dash.setStyle(Paint.Style.STROKE);
            dash.setColor(Color.parseColor("#3B82F6"));
            dash.setStrokeWidth(6f);
            dash.setPathEffect(new DashPathEffect(new float[]{12f, 8f}, 0));
            canvas.drawLine(anchorX, anchorY, dx, dy, dash);
        }

        // Draw destination pin
        if (destPoint != null) {
            float dx = (float) (lonToWorldX(destPoint.lon, worldSize) - originX);
            float dy = (float) (latToWorldY(destPoint.lat, worldSize) - originY);
            Paint pinRing = new Paint(Paint.ANTI_ALIAS_FLAG);
            pinRing.setColor(Color.WHITE);
            canvas.drawCircle(dx, dy, 9.5f, pinRing);
            Paint pinBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            pinBg.setColor(Color.parseColor("#EF4444"));
            canvas.drawCircle(dx, dy, 7.5f, pinBg);
            Paint pinCore = new Paint(Paint.ANTI_ALIAS_FLAG);
            pinCore.setColor(Color.WHITE);
            canvas.drawCircle(dx, dy, 2.8f, pinCore);
        }

        canvas.restore();

        // Draw GPS navigation chevron (always points straight UP in Heading-Up mode!)
        Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        halo.setColor(Color.argb(75, 59, 130, 246));
        canvas.drawCircle(anchorX, anchorY, 17f, halo);

        canvas.save();
        if (!rotateHeadingUp) {
            canvas.rotate(bearingDeg, anchorX, anchorY);
        }
        Path chevBorder = new Path();
        chevBorder.moveTo(anchorX, anchorY - 14f);
        chevBorder.lineTo(anchorX + 11f, anchorY + 10f);
        chevBorder.lineTo(anchorX, anchorY + 5f);
        chevBorder.lineTo(anchorX - 11f, anchorY + 10f);
        chevBorder.close();
        Paint wb = new Paint(Paint.ANTI_ALIAS_FLAG);
        wb.setColor(Color.WHITE);
        canvas.drawPath(chevBorder, wb);

        Path chevCore = new Path();
        chevCore.moveTo(anchorX, anchorY - 10.5f);
        chevCore.lineTo(anchorX + 7.8f, anchorY + 7.2f);
        chevCore.lineTo(anchorX, anchorY + 3.2f);
        chevCore.lineTo(anchorX - 7.8f, anchorY + 7.2f);
        chevCore.close();
        Paint cb = new Paint(Paint.ANTI_ALIAS_FLAG);
        cb.setColor(Color.parseColor("#2563EB"));
        canvas.drawPath(chevCore, cb);
        canvas.restore();

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        bmp.compress(Bitmap.CompressFormat.JPEG, 52, baos);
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
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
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

    private static String resolveRedirectsAndBody(String urlStr) {
        String cur = urlStr;
        StringBuilder collected = new StringBuilder(urlStr);
        try {
            for (int i = 0; i < 6; i++) {
                HttpURLConnection c = (HttpURLConnection) new URL(cur).openConnection();
                c.setInstanceFollowRedirects(false);
                c.setConnectTimeout(6000);
                c.setReadTimeout(6000);
                c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36");
                int code = c.getResponseCode();
                String loc = c.getHeaderField("Location");
                if (code >= 300 && code < 400 && loc != null && !loc.isEmpty()) {
                    c.disconnect();
                    cur = loc;
                    collected.append(" ").append(loc);
                    if (extractCoords(loc) != null) return loc;
                } else {
                    // Read small portion of HTML body in case Google embeds pin coordinates there
                    try {
                        InputStream is = c.getInputStream();
                        byte[] buf = new byte[16384];
                        int n = is.read(buf);
                        is.close();
                        if (n > 0) collected.append(" ").append(new String(buf, 0, n, StandardCharsets.UTF_8));
                    } catch (Throwable ignored) {}
                    c.disconnect();
                    break;
                }
            }
        } catch (Throwable ignored) {}
        return collected.toString();
    }

    private static LatLng extractCoords(String raw) {
        if (raw == null) return null;
        String text = raw;
        try { text = URLDecoder.decode(raw, "UTF-8"); } catch (Throwable ignored) {}

        // Priority 1: Google Maps exact pin !3d<lat>!4d<lon>
        Matcher pin = Pattern.compile("!3d(-?\\d{1,2}\\.\\d{4,})!4d(-?\\d{1,3}\\.\\d{4,})").matcher(text);
        if (pin.find()) {
            try {
                return new LatLng(Double.parseDouble(pin.group(1)), Double.parseDouble(pin.group(2)));
            } catch (Throwable ignored) {}
        }

        // Priority 2: @lat,lon or standard lat,lon
        Matcher m = Pattern.compile("(-?\\d{1,2}\\.\\d{4,})\\s*,\\s*(-?\\d{1,3}\\.\\d{4,})").matcher(text);
        if (m.find()) {
            try {
                double lat = Double.parseDouble(m.group(1));
                double lon = Double.parseDouble(m.group(2));
                if (Math.abs(lat) <= 90.0 && Math.abs(lon) <= 180.0) {
                    return new LatLng(lat, lon);
                }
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
