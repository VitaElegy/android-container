package com.elegy.container.ui;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * AMap Web Service client (POI text search + reverse geocoding) and exact
 * GCJ-02 <-> WGS-84 coordinate conversion.
 *
 * <p>Mirrors xhey-watermark-camera's geo.py semantics:
 * AMap tiles & APIs use GCJ-02, whereas Android LocationManager / GNSS / NMEA
 * use WGS-84. Converting transparently ensures guest apps land on the exact building.</p>
 */
public final class AmapGeoClient {

    private static final String PREF = "container_space_ui";
    private static final String KEY_AMAP = "amap_web_key_v1";
    private static final String AMAP_BASE = "https://restapi.amap.com";

    private static final double PI = Math.PI;
    private static final double AXIS_A = 6378245.0;
    private static final double EE = 0.00669342162296594323;

    public static final class PoiItem {
        public final String name;
        public final String address;
        public final String kind;
        public final double gcjLat;
        public final double gcjLon;

        public PoiItem(String name, String address, String kind, double gcjLat, double gcjLon) {
            this.name = name;
            this.address = address;
            this.kind = kind;
            this.gcjLat = gcjLat;
            this.gcjLon = gcjLon;
        }
    }

    private AmapGeoClient() {
    }

    public static String getKey(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        if (sp.contains(KEY_AMAP)) {
            return sp.getString(KEY_AMAP, "").trim();
        }
        String def = com.elegy.container.BuildConfig.DEFAULT_MAP_WEB_KEY;
        return def == null ? "" : def.trim();
    }

    public static void setKey(Context ctx, String key) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_AMAP, key == null ? "" : key.trim())
                .apply();
    }

    public static boolean hasKey(Context ctx) {
        return !getKey(ctx).isEmpty();
    }

    public static String maskedKeyTail(Context ctx) {
        String k = getKey(ctx);
        if (k.length() <= 4) return k.isEmpty() ? "" : "****";
        return "…" + k.substring(k.length() - 4);
    }

    // ------------------------------------------------------------ GCJ-02 <-> WGS-84

    public static boolean outOfChina(double lon, double lat) {
        return lon < 72.004 || lon > 137.8347 || lat < 0.8293 || lat > 55.8271;
    }

    private static double transformLat(double x, double y) {
        double ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y
                + 0.2 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(y * PI) + 40.0 * Math.sin(y / 3.0 * PI)) * 2.0 / 3.0;
        ret += (160.0 * Math.sin(y / 12.0 * PI) + 320.0 * Math.sin(y * PI / 30.0)) * 2.0 / 3.0;
        return ret;
    }

    private static double transformLon(double x, double y) {
        double ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y
                + 0.1 * Math.sqrt(Math.abs(x));
        ret += (20.0 * Math.sin(6.0 * x * PI) + 20.0 * Math.sin(2.0 * x * PI)) * 2.0 / 3.0;
        ret += (20.0 * Math.sin(x * PI) + 40.0 * Math.sin(x / 3.0 * PI)) * 2.0 / 3.0;
        ret += (150.0 * Math.sin(x / 12.0 * PI) + 300.0 * Math.sin(x / 30.0 * PI)) * 2.0 / 3.0;
        return ret;
    }

    /** Returns {gcjLat, gcjLon}. */
    public static double[] wgs84ToGcj02(double wgsLat, double wgsLon) {
        if (outOfChina(wgsLon, wgsLat)) {
            return new double[]{wgsLat, wgsLon};
        }
        double dLat = transformLat(wgsLon - 105.0, wgsLat - 35.0);
        double dLon = transformLon(wgsLon - 105.0, wgsLat - 35.0);
        double radLat = wgsLat / 180.0 * PI;
        double magic = Math.sin(radLat);
        magic = 1.0 - EE * magic * magic;
        double sqrtMagic = Math.sqrt(magic);
        dLat = (dLat * 180.0) / ((AXIS_A * (1.0 - EE)) / (magic * sqrtMagic) * PI);
        dLon = (dLon * 180.0) / (AXIS_A / sqrtMagic * Math.cos(radLat) * PI);
        return new double[]{wgsLat + dLat, wgsLon + dLon};
    }

    /** Exact iterative inverse: returns {wgsLat, wgsLon}. */
    public static double[] gcj02ToWgs84(double gcjLat, double gcjLon) {
        if (outOfChina(gcjLon, gcjLat)) {
            return new double[]{gcjLat, gcjLon};
        }
        double wLat = gcjLat;
        double wLon = gcjLon;
        for (int i = 0; i < 4; i++) {
            double[] g = wgs84ToGcj02(wLat, wLon);
            wLat += gcjLat - g[0];
            wLon += gcjLon - g[1];
        }
        return new double[]{wLat, wLon};
    }

    // ------------------------------------------------------------ AMap REST API

    public static List<PoiItem> searchPoi(Context ctx, String query, int limit) throws Exception {
        String key = getKey(ctx);
        if (key.isEmpty()) {
            throw new IllegalStateException("未配置高德 Web 服务 Key");
        }
        String url = AMAP_BASE + "/v3/place/text?key=" + enc(key)
                + "&keywords=" + enc(query)
                + "&offset=" + Math.max(1, Math.min(20, limit))
                + "&page=1&extensions=base&citylimit=false";
        JSONObject json = httpGetJson(url);
        if (!"1".equals(json.optString("status"))) {
            throw new IllegalStateException("高德返回错误：" + json.optString("info", "unknown"));
        }
        JSONArray pois = json.optJSONArray("pois");
        List<PoiItem> out = new ArrayList<>();
        if (pois == null) return out;
        for (int i = 0; i < pois.length(); i++) {
            JSONObject p = pois.optJSONObject(i);
            if (p == null) continue;
            String loc = p.optString("location", "");
            String[] parts = loc.split(",");
            if (parts.length != 2) continue;
            try {
                double lon = Double.parseDouble(parts[0].trim());
                double lat = Double.parseDouble(parts[1].trim());
                String name = p.optString("name", "").trim();
                if (name.isEmpty()) continue;
                String addr = buildAddress(p);
                String kind = mapTypeCn(p.optString("typecode", ""), p.optString("type", ""));
                out.add(new PoiItem(name, addr, kind, lat, lon));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    public static String reverseGeocode(Context ctx, double gcjLat, double gcjLon) throws Exception {
        String key = getKey(ctx);
        if (key.isEmpty()) {
            return null;
        }
        String loc = String.format(Locale.US, "%.6f,%.6f", gcjLon, gcjLat);
        String url = AMAP_BASE + "/v3/geocode/regeo?key=" + enc(key)
                + "&location=" + enc(loc)
                + "&extensions=all&radius=300&pois=1&roadlevel=0";
        JSONObject json = httpGetJson(url);
        if (!"1".equals(json.optString("status"))) {
            return null;
        }
        JSONObject rg = json.optJSONObject("regeocode");
        if (rg == null) return null;
        JSONArray pois = rg.optJSONArray("pois");
        if (pois != null && pois.length() > 0) {
            JSONObject first = pois.optJSONObject(0);
            if (first != null) {
                String n = first.optString("name", "").trim();
                if (!n.isEmpty()) return n;
            }
        }
        String formatted = rg.optString("formatted_address", "").trim();
        return formatted.isEmpty() ? null : formatted;
    }

    public static String testKey(String rawKey) throws Exception {
        String key = rawKey == null ? "" : rawKey.trim();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("请输入高德 Web 服务 Key");
        }
        String url = AMAP_BASE + "/v3/place/text?key=" + enc(key)
                + "&keywords=" + enc("天府广场") + "&offset=1&page=1";
        JSONObject json = httpGetJson(url);
        if (!"1".equals(json.optString("status"))) {
            throw new IllegalStateException("校验失败：" + json.optString("info", "INVALID_KEY"));
        }
        JSONArray pois = json.optJSONArray("pois");
        if (pois != null && pois.length() > 0) {
            return pois.getJSONObject(0).optString("name", "校验通过");
        }
        return "校验通过";
    }

    private static JSONObject httpGetJson(String urlStr) throws Exception {
        HttpURLConnection conn = null;
        try {
            URL u = new URL(urlStr);
            conn = (HttpURLConnection) u.openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(7000);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            BufferedReader br = new BufferedReader(new InputStreamReader(
                    code >= 200 && code < 400 ? conn.getInputStream() : conn.getErrorStream(),
                    StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) {
                sb.append(line);
            }
            br.close();
            if (code < 200 || code >= 300) {
                throw new IllegalStateException("HTTP " + code);
            }
            return new JSONObject(sb.toString());
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String enc(String s) throws Exception {
        return URLEncoder.encode(s, "UTF-8");
    }

    private static String buildAddress(JSONObject p) {
        StringBuilder sb = new StringBuilder();
        String[] fields = {"cityname", "adname", "address"};
        for (String f : fields) {
            Object v = p.opt(f);
            if (v instanceof String) {
                String s = ((String) v).trim();
                if (!s.isEmpty() && sb.indexOf(s) < 0) {
                    if (sb.length() > 0) sb.append(" ");
                    sb.append(s);
                }
            }
        }
        return sb.toString();
    }

    private static String mapTypeCn(String tc, String fallback) {
        if (tc != null && tc.length() >= 2) {
            switch (tc.substring(0, 2)) {
                case "05": return "餐饮";
                case "06": return "购物";
                case "07": return "生活";
                case "09": return "医疗";
                case "10": return "酒店";
                case "11": return "景点";
                case "12": return "商务";
                case "13": return "机构";
                case "14": return "科教";
                case "15": return "交通";
                case "16": return "金融";
                case "17": return "企业";
                default: break;
            }
        }
        if (fallback != null && !fallback.isEmpty()) {
            String first = fallback.split(";")[0];
            return first.length() > 4 ? first.substring(0, 4) : first;
        }
        return "地点";
    }
}
