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
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Native high-resolution (312x360) smartwatch map renderer using CARTO Dark Matter (Malam)
 * and CARTO Voyager (Siang) tiles with parallel fetching, Snap-to-Route, Heading-Up rotation,
 * vivid Google-blue route polyline, and Apple/Google-style blue circular navigation chevron.
 */
public final class MapRenderer {
    public static final int MAP_W = 234;
    public static final int MAP_H = 270;
    private static final int TILE_SIZE = 256;
    private static final int JPEG_QUALITY = 70;
    private static final String UA = "HaydouMaps/1.2.3 (RedmiWatch4; non-commercial)";

    private static final LruCache<String, Bitmap> TILE_CACHE = new LruCache<>(128);
    private static final ExecutorService TILE_POOL = Executors.newFixedThreadPool(4);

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

    public static final class SnapResult {
        public final double lat;
        public final double lon;
        public final int segIndex;
        public final double distMeters;
        public final float segBearing;
        public final boolean snapped;

        public SnapResult(double lat, double lon, int segIndex, double distMeters, float segBearing, boolean snapped) {
            this.lat = lat;
            this.lon = lon;
            this.segIndex = segIndex;
            this.distMeters = distMeters;
            this.segBearing = segBearing;
            this.snapped = snapped;
        }
    }

    private MapRenderer() {}

    private static final String OLC_ALPHABET = "23456789CFGHJMPQRVWX";

    /** Resolve destination from ANY Google Maps share link/text, Plus Code, coordinates, Photon, or Nominatim. */
    public static LatLng resolveDestination(String query, double nearLat, double nearLon, boolean hasNear) {
        if (query == null) return null;
        String q = query.trim();
        if (q.isEmpty()) return null;

        LatLng direct = extractDestCoords(q, nearLat, nearLon, hasNear);
        if (direct != null) return direct;

        List<String> candidates = new ArrayList<>();

        // Parse "Dari X ke Y melalui Z" / "From X to Y via Z" from Google Maps "Bagikan petunjuk arah"
        Matcher dirId = Pattern.compile("(?i)\\bdari\\s+.+?\\s+ke\\s+([^\\r\\n]+?)(?:\\s+melalui\\s+|\\s+lewat\\s+|$)").matcher(q);
        if (dirId.find()) addCandidateVariants(candidates, dirId.group(1));
        Matcher dirEn = Pattern.compile("(?i)\\bfrom\\s+.+?\\s+to\\s+([^\\r\\n]+?)(?:\\s+via\\s+|$)").matcher(q);
        if (dirEn.find()) addCandidateVariants(candidates, dirEn.group(1));

        // Follow short share URLs (maps.app.goo.gl / goo.gl/maps) with Desktop UA + intent:// unpacking
        String url = extractFirstUrl(q);
        if (url != null) {
            List<String> chain = resolveRedirectChain(url, candidates);
            for (int i = chain.size() - 1; i >= 0; i--) {
                LatLng fromUrl = extractDestCoords(chain.get(i), nearLat, nearLon, hasNear);
                if (fromUrl != null) return fromUrl;
            }
            for (int i = chain.size() - 1; i >= 0; i--) {
                String placeText = extractPlaceText(chain.get(i));
                if (placeText != null) addCandidateVariants(candidates, placeText);
            }
        }

        // Non-URL lines of shared text (skip boilerplate Google Maps lines)
        List<String> cleanLines = new ArrayList<>();
        for (String line : q.split("\\r?\\n")) {
            String l = line.replaceAll("https?://\\S+", "").trim();
            if (l.isEmpty()) continue;
            String low = l.toLowerCase(Locale.ROOT);
            if (low.startsWith("petunjuk arah bersama") || low.startsWith("shared route")
                    || low.startsWith("untuk mendapatkan rute terbaik") || low.startsWith("for the best route")
                    || low.matches("^\\d+\\s*(?:mnt|min|jam|hr).*")) {
                continue;
            }
            if (low.startsWith("dari ") && low.contains(" ke ")) continue;
            if (low.startsWith("from ") && low.contains(" to ")) continue;
            cleanLines.add(l);
        }
        if (!cleanLines.isEmpty()) {
            StringBuilder joined = new StringBuilder();
            for (String l : cleanLines) {
                if (joined.length() > 0) joined.append(", ");
                joined.append(l);
            }
            addCandidateVariants(candidates, joined.toString());
            for (String l : cleanLines) addCandidateVariants(candidates, l);
        }

        // Check for Open Location Code (Plus Code, e.g. "FJ6Q+8X Mojosongo, Surakarta")
        for (String c : new ArrayList<>(candidates)) {
            LatLng olc = tryResolvePlusCode(c, nearLat, nearLon, hasNear);
            if (olc != null) return olc;
        }

        // Pass 1: Local bounding-box search (~42 km around current GPS) — accurate for city streets like "Jalan Mawar 2"!
        if (hasNear) {
            for (String c : candidates) {
                LatLng p = geocodePhoton(c, nearLat, nearLon, true, true);
                if (p != null) return p;
                LatLng n = geocodeNominatim(c, nearLat, nearLon, true, true);
                if (n != null) return n;
            }
        }

        // Pass 2: Wider / nationwide Indonesia search (for inter-city trips or before GPS lock)
        for (String c : candidates) {
            LatLng p = geocodePhoton(c, nearLat, nearLon, hasNear, false);
            if (p != null) return p;
        }
        for (String c : candidates) {
            LatLng n = geocodeNominatim(c, nearLat, nearLon, hasNear, false);
            if (n != null) return n;
        }
        return null;
    }

    private static boolean isNotOrigin(LatLng p, double nearLat, double nearLon, boolean hasNear) {
        if (p == null) return false;
        if (!hasNear) return true;
        return distanceMeters(p.lat, p.lon, nearLat, nearLon) >= 55.0;
    }

    private static void addCandidateVariants(List<String> out, String text) {
        if (text == null) return;
        String t = text.replace('+', ' ')
                .replaceAll("(?i)^[23456789CFGHJMPQRVWX]{4,8}\\s+[23456789CFGHJMPQRVWX]{2,4}\\s*,?\\s*", "")
                .replaceAll("\\s+", " ")
                .trim();
        // Also strip raw Plus Code with '+' intact
        t = text.replaceAll("(?i)\\b[23456789CFGHJMPQRVWX]{4,8}\\+[23456789CFGHJMPQRVWX]{2,4}\\b,?", "")
                .replace('+', ' ')
                .replaceAll("\\s+", " ")
                .replaceAll("^[,\\s]+|[,\\s]+$", "")
                .trim();
        if (t.isEmpty()) return;

        addWithJalanExpansion(out, t);
        String noPostcode = t.replaceAll("\\b\\d{5}\\b", "").replaceAll(",\\s*,", ",").replaceAll(",\\s*$", "").trim();
        addWithJalanExpansion(out, noPostcode);

        String[] parts = noPostcode.split(",");
        if (parts.length >= 2) {
            String first = parts[0].trim();
            String city = "";
            for (int i = parts.length - 1; i >= 1; i--) {
                String p = parts[i].trim();
                String low = p.toLowerCase(Locale.ROOT);
                if (low.startsWith("kota ") || low.startsWith("kabupaten ") || low.startsWith("kab. ")
                        || low.contains("surakarta") || low.contains("solo") || low.contains("jakarta")
                        || low.contains("bandung") || low.contains("surabaya") || low.contains("semarang")
                        || low.contains("yogyakarta") || low.contains("karanganyar") || low.contains("sukoharjo")) {
                    city = p.replaceAll("(?i)^kota\\s+", "");
                    break;
                }
            }
            if (!city.isEmpty()) {
                addWithJalanExpansion(out, first + ", " + city);
                if (parts.length >= 3) addWithJalanExpansion(out, parts[1].trim() + ", " + city);
            }
            if (parts.length >= 3) {
                addWithJalanExpansion(out, first + ", " + parts[1].trim());
            }
            addWithJalanExpansion(out, first);
        }
    }

    private static void addWithJalanExpansion(List<String> out, String raw) {
        if (raw == null) return;
        String s = raw.trim();
        if (s.length() < 3) return;
        String expanded = s.replaceAll("(?i)\\bJln\\.?\\s+", "Jalan ")
                .replaceAll("(?i)\\bJl\\.?\\s+", "Jalan ")
                .replaceAll("(?i)\\bGg\\.?\\s+", "Gang ");
        // Put "Jalan ..." BEFORE "Jl. ..." because OSM/Photon indexes full "Jalan"!
        addUnique(out, expanded);
        addUnique(out, s);
    }

    private static void addUnique(List<String> out, String s) {
        if (s == null) return;
        String v = s.trim();
        if (v.length() < 3 || v.startsWith("http://") || v.startsWith("https://")) return;
        for (String e : out) if (e.equalsIgnoreCase(v)) return;
        out.add(v);
    }

    /** Extracts human-readable place text from Google Maps URLs (q=, query=, daddr=, destination=, /place/Name/, /dir/Origin/Dest/). */
    private static String extractPlaceText(String rawUrl) {
        if (rawUrl == null) return null;
        try {
            Matcher dm = Pattern.compile("[?&](?:daddr|destination)=([^&#]+)").matcher(rawUrl);
            if (dm.find()) {
                String v = URLDecoder.decode(dm.group(1), "UTF-8").trim();
                if (!v.isEmpty() && !v.startsWith("place_id:")) return v;
            }
            Matcher dirPath = Pattern.compile("/maps/dir/[^/]+/([^/@?#]+)").matcher(rawUrl);
            if (dirPath.find()) {
                String v = URLDecoder.decode(dirPath.group(1), "UTF-8").trim();
                if (!v.isEmpty() && validLatLngPair(v) == null) return v;
            }
            Matcher m = Pattern.compile("[?&](?:q|query)=([^&#]+)").matcher(rawUrl);
            if (m.find()) {
                String v = URLDecoder.decode(m.group(1), "UTF-8").trim();
                if (!v.isEmpty() && !v.startsWith("place_id:")) return v;
            }
            Matcher pm = Pattern.compile("/maps/(?:place|search)/([^/@?#]+)").matcher(rawUrl);
            if (pm.find()) {
                String v = URLDecoder.decode(pm.group(1), "UTF-8").trim();
                if (!v.isEmpty()) return v;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Offline Open Location Code (Plus Code) decoder for Google Maps dropped pins (e.g. "FJ6Q+8X Surakarta"). */
    private static LatLng tryResolvePlusCode(String raw, double nearLat, double nearLon, boolean hasNear) {
        if (raw == null || !raw.contains("+")) return null;
        Matcher m = Pattern.compile("(?i)\\b([23456789CFGHJMPQRVWX]{4,8}\\+[23456789CFGHJMPQRVWX]{2,4})\\b(.*)$").matcher(raw);
        if (!m.find()) return null;
        String code = m.group(1).toUpperCase(Locale.ROOT);
        String locality = m.group(2) != null ? m.group(2).replace(',', ' ').trim() : "";

        int plusIdx = code.indexOf('+');
        if (plusIdx < 4 || (plusIdx & 1) != 0) return null;

        double refLat = nearLat;
        double refLon = nearLon;
        if (plusIdx < 8) {
            if (!locality.isEmpty()) {
                LatLng loc = geocodePhoton(locality, nearLat, nearLon, hasNear, false);
                if (loc == null) loc = geocodeNominatim(locality, nearLat, nearLon, hasNear, false);
                if (loc != null) {
                    refLat = loc.lat;
                    refLon = loc.lon;
                } else if (!hasNear) {
                    return null;
                }
            } else if (!hasNear) {
                return null;
            }
        }

        String clean = code.replace("+", "");
        double[] res = new double[]{20.0, 1.0, 0.05, 0.0025, 0.000125};
        int padPairs = (8 - plusIdx) / 2;
        double latVal = 0.0;
        double lonVal = 0.0;
        int pairCount = clean.length() / 2;
        for (int i = 0; i < pairCount && (i + padPairs) < res.length; i++) {
            int dLat = OLC_ALPHABET.indexOf(clean.charAt(i * 2));
            int dLon = OLC_ALPHABET.indexOf(clean.charAt(i * 2 + 1));
            if (dLat < 0 || dLon < 0) return null;
            double r = res[i + padPairs];
            latVal += dLat * r;
            lonVal += dLon * r;
        }
        double cell = res[Math.min(res.length - 1, pairCount + padPairs - 1)];
        latVal += cell / 2.0;
        lonVal += cell / 2.0;

        if (padPairs == 0) {
            LatLng pt = new LatLng(latVal - 90.0, lonVal - 180.0);
            return isNotOrigin(pt, nearLat, nearLon, hasNear) ? pt : null;
        }
        double area = res[padPairs - 1];
        double rLat = refLat + 90.0;
        double rLon = refLon + 180.0;
        double fullLat = Math.floor(rLat / area) * area + latVal;
        double fullLon = Math.floor(rLon / area) * area + lonVal;
        if (fullLat - rLat > area / 2.0) fullLat -= area;
        else if (rLat - fullLat > area / 2.0) fullLat += area;
        if (fullLon - rLon > area / 2.0) fullLon -= area;
        else if (rLon - fullLon > area / 2.0) fullLon += area;
        LatLng out = new LatLng(fullLat - 90.0, fullLon - 180.0);
        return isNotOrigin(out, nearLat, nearLon, hasNear) ? out : null;
    }

    private static LatLng pickBestCandidate(List<LatLng> pts, double nearLat, double nearLon, boolean hasNear) {
        if (pts == null || pts.isEmpty()) return null;
        if (!hasNear) return pts.get(0);
        double targetDist = NavState.gmapsTotalDistMeters;
        LatLng best = null;
        double bestScore = Double.MAX_VALUE;
        for (LatLng p : pts) {
            double d = distanceMeters(nearLat, nearLon, p.lat, p.lon);
            if (d < 55.0) continue; // Skip current origin location
            // Road distance is typically ~1.28x straight-line distance; match Google Maps distance if live!
            double score = (targetDist > 100.0) ? Math.abs(d * 1.28 - targetDist) : d;
            if (score < bestScore) {
                bestScore = score;
                best = p;
            }
        }
        return best;
    }

    private static LatLng geocodePhoton(String q, double nearLat, double nearLon, boolean hasNear, boolean strictLocal) {
        try {
            String enc = URLEncoder.encode(q, "UTF-8");
            String api = "https://photon.komoot.io/api/?limit=5&q=" + enc;
            if (hasNear) {
                api += String.format(Locale.US, "&lat=%.5f&lon=%.5f", nearLat, nearLon);
                if (strictLocal) {
                    api += String.format(Locale.US, "&bbox=%.4f,%.4f,%.4f,%.4f",
                            nearLon - 0.38, nearLat - 0.38, nearLon + 0.38, nearLat + 0.38);
                }
            }
            String body = httpGetText(api);
            if (body == null) return null;
            JSONArray feats = new JSONObject(body).optJSONArray("features");
            if (feats == null || feats.length() == 0) return null;
            List<LatLng> hits = new ArrayList<>();
            for (int i = 0; i < feats.length(); i++) {
                JSONObject f = feats.getJSONObject(i);
                JSONObject props = f.optJSONObject("properties");
                if (!strictLocal && props != null) {
                    String cc = props.optString("countrycode", "ID");
                    if (!cc.isEmpty() && !"ID".equalsIgnoreCase(cc)) continue;
                }
                JSONArray coords = f.getJSONObject("geometry").getJSONArray("coordinates");
                hits.add(new LatLng(coords.getDouble(1), coords.getDouble(0)));
            }
            return pickBestCandidate(hits, nearLat, nearLon, hasNear);
        } catch (Throwable ignored) {}
        return null;
    }

    private static LatLng geocodeNominatim(String q, double nearLat, double nearLon, boolean hasNear, boolean strictLocal) {
        try {
            String enc = URLEncoder.encode(q, "UTF-8");
            String api = "https://nominatim.openstreetmap.org/search?format=json&limit=5&countrycodes=id&q=" + enc;
            if (hasNear) {
                double span = strictLocal ? 0.38 : 1.5;
                api += String.format(Locale.US, "&viewbox=%.4f,%.4f,%.4f,%.4f%s",
                        nearLon - span, nearLat + span, nearLon + span, nearLat - span,
                        strictLocal ? "&bounded=1" : "");
            }
            String body = httpGetText(api);
            if (body != null) {
                JSONArray arr = new JSONArray(body);
                List<LatLng> hits = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    hits.add(new LatLng(
                            Double.parseDouble(o.getString("lat")),
                            Double.parseDouble(o.getString("lon"))));
                }
                return pickBestCandidate(hits, nearLat, nearLon, hasNear);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Compute road polyline via OSRM / FOSSGIS (main-road car profile OR smaller-road motor/bike profile). */
    public static RouteResult fetchRoute(
            double startLat, double startLon, double destLat, double destLon,
            String destName, boolean preferSmallRoads) {
        String[] servers = preferSmallRoads
                ? new String[]{
                        "https://routing.openstreetmap.de/routed-bike/route/v1/driving/",
                        "https://router.project-osrm.org/route/v1/driving/"
                }
                : new String[]{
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

    /** Project GPS point onto the nearest segment of the route polyline for smooth Snap-to-Route. */
    public static SnapResult snapToRoute(double lat, double lon, List<LatLng> route, double maxSnapMeters) {
        if (route == null || route.size() < 2) {
            return new SnapResult(lat, lon, 0, Double.MAX_VALUE, 0f, false);
        }
        double cosLat = Math.cos(Math.toRadians(lat));
        double bestDist = Double.MAX_VALUE;
        double bestLat = lat;
        double bestLon = lon;
        int bestIdx = 0;
        float bestBearing = 0f;

        for (int i = 0; i < route.size() - 1; i++) {
            LatLng a = route.get(i);
            LatLng b = route.get(i + 1);
            double ax = (a.lon - lon) * cosLat;
            double ay = (a.lat - lat);
            double bx = (b.lon - lon) * cosLat;
            double by = (b.lat - lat);
            double dx = bx - ax;
            double dy = by - ay;
            double len2 = dx * dx + dy * dy;
            double t = (len2 > 1e-14) ? (-(ax * dx + ay * dy) / len2) : 0.0;
            if (t < 0.0) t = 0.0;
            else if (t > 1.0) t = 1.0;

            double pLat = a.lat + (b.lat - a.lat) * t;
            double pLon = a.lon + (b.lon - a.lon) * t;
            double d = distanceMeters(lat, lon, pLat, pLon);
            if (d < bestDist) {
                bestDist = d;
                bestLat = pLat;
                bestLon = pLon;
                bestIdx = i;
                bestBearing = computeBearing(a.lat, a.lon, b.lat, b.lon);
            }
        }

        if (bestDist <= maxSnapMeters) {
            return new SnapResult(bestLat, bestLon, bestIdx, bestDist, bestBearing, true);
        }
        return new SnapResult(lat, lon, bestIdx, bestDist, bestBearing, false);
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
     * Render crisp 312x360 Heading-Up CARTO Dark/Voyager map + Snap-to-Route vivid blue polyline
     * + Apple/Google-style round blue/white navigation chevron to JPEG.
     */
    public static byte[] renderMapJpeg(
            double rawLat,
            double rawLon,
            float bearingDeg,
            boolean rotateHeadingUp,
            List<LatLng> routePoints,
            LatLng destPoint,
            boolean isDayTheme) {

        SnapResult snap = snapToRoute(rawLat, rawLon, routePoints, 32.0);
        double centerLat = snap.snapped ? snap.lat : rawLat;
        double centerLon = snap.snapped ? snap.lon : rawLon;

        Bitmap bmp = Bitmap.createBitmap(MAP_W, MAP_H, Bitmap.Config.RGB_565);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(isDayTheme ? Color.parseColor("#ECEFF3") : Color.parseColor("#181D26"));

        // Zoom 16 on 312x360 gives crisp, large street labels and clear upcoming turns
        int zoom = 16;
        double worldSize = TILE_SIZE * (1 << zoom);
        double centerX = lonToWorldX(centerLon, worldSize);
        double centerY = latToWorldY(centerLat, worldSize);

        // Place navigation chevron comfortably between top clock HUD and bottom turn HUD
        float anchorX = MAP_W / 2f;
        float anchorY = MAP_H * 0.58f;
        double originX = centerX - anchorX;
        double originY = centerY - anchorY;

        // Padding for seamless Heading-Up rotation at any angle
        int padPx = rotateHeadingUp ? 110 : 12;
        int minTx = (int) Math.floor((originX - padPx) / TILE_SIZE);
        int maxTx = (int) Math.floor((originX + MAP_W + padPx) / TILE_SIZE);
        int minTy = (int) Math.floor((originY - padPx) / TILE_SIZE);
        int maxTy = (int) Math.floor((originY + MAP_H + padPx) / TILE_SIZE);
        int maxIdx = (1 << zoom) - 1;

        // Parallel prefetch missing tiles so cold-cache renders in ~300ms instead of 2-3s
        List<int[]> tileCoords = new ArrayList<>();
        List<Future<Bitmap>> futures = new ArrayList<>();
        for (int ty = minTy; ty <= maxTy; ty++) {
            if (ty < 0 || ty > maxIdx) continue;
            for (int tx = minTx; tx <= maxTx; tx++) {
                int wx = ((tx % (maxIdx + 1)) + (maxIdx + 1)) % (maxIdx + 1);
                tileCoords.add(new int[]{tx, ty, wx});
                String key = (isDayTheme ? "es/" : "ed/") + zoom + "/" + wx + "/" + ty;
                Bitmap cached = TILE_CACHE.get(key);
                if (cached != null && !cached.isRecycled()) {
                    futures.add(null);
                } else {
                    final int fwx = wx, fty = ty;
                    futures.add(TILE_POOL.submit((Callable<Bitmap>) () -> fetchMapTile(zoom, fwx, fty, isDayTheme)));
                }
            }
        }

        Paint tilePaint = new Paint(Paint.FILTER_BITMAP_FLAG);
        if (!isDayTheme) {
            // Subtle neutral OLED charcoal contrast boost on Esri World Dark Gray Base (zero color shift!)
            ColorMatrix boost = new ColorMatrix(new float[]{
                    1.18f, 0f,    0f,    0f, -14f,
                    0f,    1.18f, 0f,    0f, -14f,
                    0f,    0f,    1.22f, 0f, -12f,
                    0f,    0f,    0f,    1f,   0f
            });
            tilePaint.setColorFilter(new ColorMatrixColorFilter(boost));
        }

        canvas.save();
        if (rotateHeadingUp) {
            canvas.rotate(-bearingDeg, anchorX, anchorY);
        }

        boolean anyTile = false;
        for (int i = 0; i < tileCoords.size(); i++) {
            int[] tc = tileCoords.get(i);
            int tx = tc[0], ty = tc[1], wx = tc[2];
            Bitmap tile;
            Future<Bitmap> fut = futures.get(i);
            if (fut == null) {
                tile = TILE_CACHE.get((isDayTheme ? "es/" : "ed/") + zoom + "/" + wx + "/" + ty);
            } else {
                try {
                    tile = fut.get();
                } catch (Throwable ignored) {
                    tile = null;
                }
            }
            if (tile != null && !tile.isRecycled()) {
                anyTile = true;
                float dx = (float) (tx * TILE_SIZE - originX);
                float dy = (float) (ty * TILE_SIZE - originY);
                canvas.drawBitmap(tile, dx, dy, tilePaint);
            }
        }

        if (!anyTile) {
            Paint grid = new Paint();
            grid.setColor(isDayTheme ? Color.parseColor("#CBD5E1") : Color.parseColor("#253042"));
            grid.setStrokeWidth(1.5f);
            for (int x = -padPx; x < MAP_W + padPx; x += 40) canvas.drawLine(x, -padPx, x, MAP_H + padPx, grid);
            for (int y = -padPx; y < MAP_H + padPx; y += 40) canvas.drawLine(-padPx, y, MAP_W + padPx, y, grid);
        }

        // Draw vivid Google-Maps Blue Route Polyline (trimming already-passed tail behind user!)
        if (routePoints != null && routePoints.size() >= 2) {
            int startIdx = snap.snapped ? Math.max(0, snap.segIndex) : 0;
            Path path = new Path();
            if (snap.snapped) {
                // Start seamlessly from exact snapped chevron position forward along route
                path.moveTo(anchorX, anchorY);
                for (int i = startIdx + 1; i < routePoints.size(); i++) {
                    LatLng pt = routePoints.get(i);
                    path.lineTo((float) (lonToWorldX(pt.lon, worldSize) - originX),
                            (float) (latToWorldY(pt.lat, worldSize) - originY));
                }
            } else {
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
                    path.lineTo((float) (lonToWorldX(pt.lon, worldSize) - originX),
                            (float) (latToWorldY(pt.lat, worldSize) - originY));
                }
            }

            // Outer dark navy casing
            Paint casing = new Paint(Paint.ANTI_ALIAS_FLAG);
            casing.setStyle(Paint.Style.STROKE);
            casing.setStrokeCap(Paint.Cap.ROUND);
            casing.setStrokeJoin(Paint.Join.ROUND);
            casing.setColor(Color.parseColor("#0A2558"));
            casing.setStrokeWidth(13.5f);
            canvas.drawPath(path, casing);

            // Vivid electric blue core
            Paint blueCore = new Paint(Paint.ANTI_ALIAS_FLAG);
            blueCore.setStyle(Paint.Style.STROKE);
            blueCore.setStrokeCap(Paint.Cap.ROUND);
            blueCore.setStrokeJoin(Paint.Join.ROUND);
            blueCore.setColor(isDayTheme ? Color.parseColor("#2563EB") : Color.parseColor("#00B4FF"));
            blueCore.setStrokeWidth(8.8f);
            canvas.drawPath(path, blueCore);

            // Crisp sky-white center highlight
            Paint hi = new Paint(Paint.ANTI_ALIAS_FLAG);
            hi.setStyle(Paint.Style.STROKE);
            hi.setStrokeCap(Paint.Cap.ROUND);
            hi.setStrokeJoin(Paint.Join.ROUND);
            hi.setColor(Color.parseColor("#E0F2FE"));
            hi.setStrokeWidth(2.3f);
            canvas.drawPath(path, hi);
        } else if (destPoint != null) {
            float dx = (float) (lonToWorldX(destPoint.lon, worldSize) - originX);
            float dy = (float) (latToWorldY(destPoint.lat, worldSize) - originY);
            Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
            dash.setStyle(Paint.Style.STROKE);
            dash.setColor(Color.parseColor("#3B82F6"));
            dash.setStrokeWidth(7f);
            dash.setPathEffect(new DashPathEffect(new float[]{14f, 9f}, 0));
            canvas.drawLine(anchorX, anchorY, dx, dy, dash);
        }

        // Destination red pin
        if (destPoint != null) {
            float dx = (float) (lonToWorldX(destPoint.lon, worldSize) - originX);
            float dy = (float) (latToWorldY(destPoint.lat, worldSize) - originY);
            Paint pinRing = new Paint(Paint.ANTI_ALIAS_FLAG);
            pinRing.setColor(Color.WHITE);
            canvas.drawCircle(dx, dy, 10.5f, pinRing);
            Paint pinBg = new Paint(Paint.ANTI_ALIAS_FLAG);
            pinBg.setColor(Color.parseColor("#EF4444"));
            canvas.drawCircle(dx, dy, 8.2f, pinBg);
            Paint pinCore = new Paint(Paint.ANTI_ALIAS_FLAG);
            pinCore.setColor(Color.WHITE);
            canvas.drawCircle(dx, dy, 3.0f, pinCore);
        }

        canvas.restore();

        // Crisp Apple/Google-style Blue Circular Navigation Chevron (scaled cleanly for 234x270)
        Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
        halo.setColor(Color.argb(72, 37, 99, 235));
        canvas.drawCircle(anchorX, anchorY, 17.5f, halo);

        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setColor(Color.WHITE);
        canvas.drawCircle(anchorX, anchorY, 12.5f, ring);

        Paint disc = new Paint(Paint.ANTI_ALIAS_FLAG);
        disc.setColor(Color.parseColor("#2563EB"));
        canvas.drawCircle(anchorX, anchorY, 10.0f, disc);

        canvas.save();
        if (!rotateHeadingUp) {
            canvas.rotate(bearingDeg, anchorX, anchorY);
        }
        Path chev = new Path();
        chev.moveTo(anchorX, anchorY - 6.6f);
        chev.lineTo(anchorX + 5.4f, anchorY + 4.8f);
        chev.lineTo(anchorX, anchorY + 2.2f);
        chev.lineTo(anchorX - 5.4f, anchorY + 4.8f);
        chev.close();
        Paint chevPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        chevPaint.setColor(Color.WHITE);
        canvas.drawPath(chev, chevPaint);
        canvas.restore();

        ByteArrayOutputStream baos = new ByteArrayOutputStream(10240);
        bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, baos);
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

    private static Bitmap fetchMapTile(int z, int x, int y, boolean isDayTheme) {
        String key = (isDayTheme ? "es/" : "ed/") + z + "/" + x + "/" + y;
        Bitmap cached = TILE_CACHE.get(key);
        if (cached != null && !cached.isRecycled()) return cached;

        // Esri ArcGIS public no-API-key tiles (note tile order is {z}/{y}/{x}!)
        String primaryUrl = isDayTheme
                ? ("https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/" + z + "/" + y + "/" + x)
                : ("https://server.arcgisonline.com/ArcGIS/rest/services/Canvas/World_Dark_Gray_Base/MapServer/tile/" + z + "/" + y + "/" + x);

        Bitmap b = downloadTileBitmap(primaryUrl);
        if (b == null) {
            b = downloadTileBitmap("https://tile.openstreetmap.org/" + z + "/" + x + "/" + y + ".png");
        }
        if (b != null) {
            TILE_CACHE.put(key, b);
        }
        return b;
    }

    private static Bitmap downloadTileBitmap(String u) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(u).openConnection();
            conn.setConnectTimeout(2600);
            conn.setReadTimeout(2600);
            conn.setRequestProperty("User-Agent", UA);
            if (conn.getResponseCode() == 200) {
                InputStream is = conn.getInputStream();
                Bitmap b = BitmapFactory.decodeStream(is);
                is.close();
                return b;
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

    /**
     * Follows short-link redirects (maps.app.goo.gl / goo.gl) using Desktop UA so Google sends clean HTTPS
     * redirects instead of Android intent:// deep-links, while also unpacking intent:// & HTML meta tags!
     */
    private static List<String> resolveRedirectChain(String startUrl, List<String> placeCandidatesOut) {
        List<String> chain = new ArrayList<>();
        chain.add(startUrl);
        String current = startUrl;
        for (int hop = 0; hop < 8; hop++) {
            if (current.startsWith("intent://")) {
                String unpacked = unpackIntentUrl(current);
                if (unpacked == null) break;
                chain.add(unpacked);
                current = unpacked;
            }
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(current).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(6500);
                conn.setReadTimeout(6500);
                conn.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36");
                conn.setRequestProperty("Accept-Language", "id-ID,id;q=0.9,en;q=0.8");
                int code = conn.getResponseCode();
                String loc = conn.getHeaderField("Location");
                if (loc != null && !loc.isEmpty()) {
                    if (loc.startsWith("intent://")) {
                        String fb = unpackIntentUrl(loc);
                        if (fb != null) loc = fb;
                    } else if (loc.startsWith("/")) {
                        URL base = new URL(current);
                        loc = base.getProtocol() + "://" + base.getHost() + loc;
                    }
                    chain.add(loc);
                    current = loc;
                    continue;
                }
                if (code == 200) {
                    InputStream is = conn.getInputStream();
                    byte[] buf = new byte[4096];
                    int total = 0;
                    int n;
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    while ((n = is.read(buf)) > 0 && total < 48000) {
                        bos.write(buf, 0, n);
                        total += n;
                    }
                    is.close();
                    String html = new String(bos.toByteArray(), StandardCharsets.UTF_8);

                    String fb = unpackIntentUrl(html);
                    if (fb != null && !chain.contains(fb)) {
                        chain.add(fb);
                        current = fb;
                        continue;
                    }
                    Matcher mCanon = Pattern.compile("(?i)(?:href|content|url)=[\"'](https://(?:www\\.)?google\\.[^\"'\\s>]+/maps[^\"'\\s>]+)[\"']").matcher(html);
                    if (mCanon.find()) {
                        String cu = mCanon.group(1).replace("&amp;", "&");
                        if (!chain.contains(cu)) chain.add(cu);
                    }
                    // Extract og:title if Google resolved an actual place card (NOT generic "Google Maps")
                    Matcher mOgT = Pattern.compile("<meta\\s+content=\"([^\"]+)\"\\s+property=\"og:title\"").matcher(html);
                    if (mOgT.find()) {
                        String ogTitle = mOgT.group(1).replace("&amp;", "&").trim();
                        if (!ogTitle.isEmpty() && !ogTitle.equalsIgnoreCase("Google Maps")) {
                            String[] splitDot = ogTitle.split("\\u00b7");
                            for (String part : splitDot) addCandidateVariants(placeCandidatesOut, part);
                            addCandidateVariants(placeCandidatesOut, ogTitle.replace('\u00b7', ','));
                            Matcher mMarkers = Pattern.compile("markers=[^\"&]*?(-?\\d+\\.\\d+)(?:%2C|,)(-?\\d+\\.\\d+)").matcher(html);
                            if (mMarkers.find()) {
                                chain.add("geo:" + mMarkers.group(1) + "," + mMarkers.group(2));
                            }
                        }
                    }
                }
                break;
            } catch (Throwable ignored) {
                break;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return chain;
    }

    private static String unpackIntentUrl(String raw) {
        if (raw == null) return null;
        try {
            Matcher m1 = Pattern.compile("S\\.browser_fallback_url=([^;\"'\\s]+)").matcher(raw);
            if (m1.find()) return URLDecoder.decode(m1.group(1), "UTF-8");
            Matcher m2 = Pattern.compile("[?&]link=(https?%3A[^&;\"'\\s]+)").matcher(raw);
            if (m2.find()) return URLDecoder.decode(m2.group(1), "UTF-8");
        } catch (Throwable ignored) {}
        return null;
    }

    /**
     * Extracts destination coordinates from URLs or text.
     * Takes the LAST non-origin coordinate so /maps/dir/Origin/Destination never returns Origin!
     */
    private static LatLng extractDestCoords(String raw, double nearLat, double nearLon, boolean hasNear) {
        if (raw == null || raw.isEmpty()) return null;
        String text = raw;
        try { text = URLDecoder.decode(raw, "UTF-8"); } catch (Throwable ignored) {}

        List<LatLng> exactPins = new ArrayList<>();

        // 1. Explicit destination query parameters (highest priority!)
        Matcher mDestParam = Pattern.compile("[?&](?:daddr|destination|markers)=(?:[^&#]*?)?(-?\\d+\\.\\d+),\\s*(-?\\d+\\.\\d+)").matcher(text);
        while (mDestParam.find()) addIfValid(exactPins, mDestParam.group(1), mDestParam.group(2));

        // 2. Place protobuf !3d<LAT>!4d<LON> and Directions waypoint protobuf !1d<LON>!2d<LAT>
        Matcher m3d4d = Pattern.compile("!3d(-?\\d+\\.\\d+)!4d(-?\\d+\\.\\d+)").matcher(text);
        while (m3d4d.find()) addIfValid(exactPins, m3d4d.group(1), m3d4d.group(2));

        Matcher m1d2d = Pattern.compile("!1d(-?\\d+\\.\\d+)!2d(-?\\d+\\.\\d+)").matcher(text);
        while (m1d2d.find()) addIfValid(exactPins, m1d2d.group(2), m1d2d.group(1)); // !1d=LON, !2d=LAT!

        // 3. /maps/dir/<origin>/<destLat,destLon> (strictly 2nd+ path segment in /dir/)
        Matcher mDirSeg = Pattern.compile("/maps/dir/[^/]+/(-?\\d+\\.\\d+),\\s*\\+?(-?\\d+\\.\\d+)").matcher(text);
        while (mDirSeg.find()) addIfValid(exactPins, mDirSeg.group(1), mDirSeg.group(2));

        // 4. geo:, q=, query=, ll=, /place/lat,lon, /search/lat,lon
        Matcher mGeo = Pattern.compile("geo:(-?\\d+\\.\\d+),\\s*(-?\\d+\\.\\d+)").matcher(text);
        while (mGeo.find()) addIfValid(exactPins, mGeo.group(1), mGeo.group(2));

        Matcher mPlaceCoord = Pattern.compile("/maps/(?:place|search)/(-?\\d+\\.\\d+),\\s*\\+?(-?\\d+\\.\\d+)").matcher(text);
        while (mPlaceCoord.find()) addIfValid(exactPins, mPlaceCoord.group(1), mPlaceCoord.group(2));

        Matcher mQuery = Pattern.compile("[?&](?:q|query|ll)=(-?\\d+\\.\\d+),\\s*(-?\\d+\\.\\d+)").matcher(text);
        while (mQuery.find()) addIfValid(exactPins, mQuery.group(1), mQuery.group(2));

        Matcher mPlain = Pattern.compile("(?m)^\\s*(-?\\d+\\.\\d{4,})\\s*,\\s*\\+?(-?\\d+\\.\\d{4,})\\s*$").matcher(text);
        while (mPlain.find()) addIfValid(exactPins, mPlain.group(1), mPlain.group(2));

        for (int i = exactPins.size() - 1; i >= 0; i--) {
            if (isNotOrigin(exactPins.get(i), nearLat, nearLon, hasNear)) return exactPins.get(i);
        }

        // 5. Fallback: @lat,lon viewport ONLY on specific /maps/place/ URLs when no query text can be geocoded?
        // Only trust @lat,lon when accompanied by high zoom (>= 16z) on a /maps/place/ URL!
        if (text.contains("/maps/place/")) {
            Matcher mAt = Pattern.compile("@(-?\\d+\\.\\d+),(-?\\d+\\.\\d+),(1[6-9]|2[0-2])(?:\\.\\d+)?z").matcher(text);
            LatLng lastAt = null;
            while (mAt.find()) {
                LatLng c = validLatLng(mAt.group(1), mAt.group(2));
                if (c != null && isNotOrigin(c, nearLat, nearLon, hasNear)) lastAt = c;
            }
            if (lastAt != null) return lastAt;
        }
        return null;
    }

    private static void addIfValid(List<LatLng> list, String latS, String lonS) {
        LatLng c = validLatLng(latS, lonS);
        if (c != null) list.add(c);
    }

    private static LatLng validLatLngPair(String s) {
        if (s == null) return null;
        Matcher m = Pattern.compile("^\\s*(-?\\d+\\.\\d+)\\s*,\\s*\\+?(-?\\d+\\.\\d+)\\s*$").matcher(s);
        return m.matches() ? validLatLng(m.group(1), m.group(2)) : null;
    }

    private static LatLng validLatLng(String latStr, String lonStr) {
        try {
            double lat = Double.parseDouble(latStr);
            double lon = Double.parseDouble(lonStr);
            if (Math.abs(lat) <= 90.0 && Math.abs(lon) <= 180.0 && !(lat == 0.0 && lon == 0.0)) {
                return new LatLng(lat, lon);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String httpGetText(String urlStr) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(7000);
            conn.setReadTimeout(7000);
            conn.setRequestProperty("User-Agent", UA);
            if (conn.getResponseCode() != 200) return null;
            BufferedReader br = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            br.close();
            return sb.toString();
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
