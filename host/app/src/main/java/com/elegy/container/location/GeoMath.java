package com.elegy.container.location;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 纯 Java 的几何 / NMEA-0183 工具，不依赖 Android 类，便于在宿主 JVM 上做
 * 位置推进与校验和的独立反证（避免只靠设备自证）。
 *
 * <p>P5-ENG-2：轨迹推进与米制偏移全部在 WGS84 地心直角坐标（ECEF）与局部切平面
 * ENU 中完成，只在最终输出时转换为 (lat, lon)。因此跨 ±180° 日界线不会出现
 * 经度跳变，极区也不会被纬度钳制压平。</p>
 */
public final class GeoMath {

    /** WGS84 长半轴（米）。 */
    public static final double WGS84_A = 6378137.0;
    /** WGS84 扁率。 */
    public static final double WGS84_F = 1.0 / 298.257223563;
    /** WGS84 第一偏心率平方。 */
    public static final double WGS84_E2 = WGS84_F * (2.0 - WGS84_F);

    /** 每度纬度约 111.32 km（仅用于启发式/探针，不用于轨迹推进）。 */
    public static final double METERS_PER_DEG_LAT = 111320.0;

    private GeoMath() {
    }

    // ------------------------------------------------------------ ECEF / ENU

    /** 大地坐标 -> ECEF（米）。 */
    public static double[] geodeticToEcef(double latDeg, double lonDeg, double hM) {
        double lat = Math.toRadians(latDeg);
        double lon = Math.toRadians(lonDeg);
        double sinLat = Math.sin(lat);
        double cosLat = Math.cos(lat);
        double n = WGS84_A / Math.sqrt(1.0 - WGS84_E2 * sinLat * sinLat);
        double x = (n + hM) * cosLat * Math.cos(lon);
        double y = (n + hM) * cosLat * Math.sin(lon);
        double z = (n * (1.0 - WGS84_E2) + hM) * sinLat;
        return new double[]{x, y, z};
    }

    /** ECEF -> 大地坐标 {lat, lon(规范到 [-180,180)), h}。 */
    public static double[] ecefToGeodetic(double x, double y, double z) {
        double lon = Math.atan2(y, x);
        double p = Math.hypot(x, y);
        double lat = Math.atan2(z, p * (1.0 - WGS84_E2));
        double h = 0.0;
        for (int i = 0; i < 8; i++) {
            double sinLat = Math.sin(lat);
            double n = WGS84_A / Math.sqrt(1.0 - WGS84_E2 * sinLat * sinLat);
            double cosLat = Math.cos(lat);
            if (Math.abs(cosLat) > 1e-12) {
                h = p / cosLat - n;
            } else {
                h = Math.abs(z) - WGS84_A * (1.0 - WGS84_F);
            }
            double next = Math.atan2(z, p * (1.0 - WGS84_E2 * n / (n + h)));
            if (Math.abs(next - lat) < 1e-14) {
                lat = next;
                break;
            }
            lat = next;
        }
        double sinLat = Math.sin(lat);
        double n = WGS84_A / Math.sqrt(1.0 - WGS84_E2 * sinLat * sinLat);
        double cosLat = Math.cos(lat);
        if (Math.abs(cosLat) > 1e-12) {
            h = p / cosLat - n;
        } else {
            h = Math.abs(z) - WGS84_A * (1.0 - WGS84_F);
        }
        return new double[]{Math.toDegrees(lat), wrapLon(Math.toDegrees(lon)), h};
    }

    /** 以 (lat0, lon0) 为原点的局部 ENU 偏移（米）-> ECEF 增量。 */
    public static double[] enuToEcefDelta(double lat0Deg, double lon0Deg,
                                          double east, double north, double up) {
        double lat = Math.toRadians(lat0Deg);
        double lon = Math.toRadians(lon0Deg);
        double sinLat = Math.sin(lat);
        double cosLat = Math.cos(lat);
        double sinLon = Math.sin(lon);
        double cosLon = Math.cos(lon);
        double dx = -sinLon * east - sinLat * cosLon * north + cosLat * cosLon * up;
        double dy = cosLon * east - sinLat * sinLon * north + cosLat * sinLon * up;
        double dz = cosLat * north + sinLat * up;
        return new double[]{dx, dy, dz};
    }

    /** ECEF 增量 -> 采样点 (lat0, lon0) 局部 ENU（米），是 enuToEcefDelta 的转置。 */
    public static double[] ecefToEnuDelta(double lat0Deg, double lon0Deg,
                                          double dx, double dy, double dz) {
        double lat = Math.toRadians(lat0Deg);
        double lon = Math.toRadians(lon0Deg);
        double sinLat = Math.sin(lat);
        double cosLat = Math.cos(lat);
        double sinLon = Math.sin(lon);
        double cosLon = Math.cos(lon);
        double east = -sinLon * dx + cosLon * dy;
        double north = -sinLat * cosLon * dx - sinLat * sinLon * dy + cosLat * dz;
        double up = cosLat * cosLon * dx + cosLat * sinLon * dy + sinLat * dz;
        return new double[]{east, north, up};
    }

    /**
     * 以 (lat0, lon0, h0) 为参考，把 ENU 米制偏移叠加到大地坐标。
     * 返回 {lat, lon(规范到 [-180,180)), h}；无任何纬度钳制。
     */
    public static double[] offsetEnuGeodetic(double lat0Deg, double lon0Deg, double h0M,
                                             double east, double north, double up) {
        double[] base = geodeticToEcef(lat0Deg, lon0Deg, h0M);
        double[] d = enuToEcefDelta(lat0Deg, lon0Deg, east, north, up);
        return ecefToGeodetic(base[0] + d[0], base[1] + d[1], base[2] + d[2]);
    }

    public static double metersPerDegLon(double latDeg) {
        double cos = Math.cos(Math.toRadians(latDeg));
        if (cos < 1e-6) {
            cos = 1e-6;
        }
        return METERS_PER_DEG_LAT * cos;
    }

    /** 从 (lat, lon) 沿 bearingDeg 方向推进 meters。返回 {lat, lon}。 */
    public static double[] advance(double lat, double lon, double meters, double bearingDeg) {
        double rad = Math.toRadians(bearingDeg);
        double north = meters * Math.cos(rad);
        double east = meters * Math.sin(rad);
        double[] p = offsetEnuGeodetic(lat, lon, 0.0, east, north, 0.0);
        return new double[]{p[0], p[1]};
    }

    /** 以米为单位的东/北偏移叠加到经纬度。 */
    public static double[] offsetEnu(double lat, double lon, double eastM, double northM) {
        double[] p = offsetEnuGeodetic(lat, lon, 0.0, eastM, northM, 0.0);
        return new double[]{p[0], p[1]};
    }

    /** 仅用于自检/兜底：把极端输入收敛到合法大地坐标范围。 */
    public static double clampLat(double lat) {
        return Math.max(-90.0, Math.min(90.0, lat));
    }

    /** 经度规范化到 [-180, 180)；+180 映射为 -180。 */
    public static double wrapLon(double lon) {
        double v = lon % 360.0;
        if (v >= 180.0) {
            v -= 360.0;
        } else if (v < -180.0) {
            v += 360.0;
        }
        return v;
    }

    public static float normalizeBearing(float deg) {
        float d = deg % 360f;
        if (d < 0) {
            d += 360f;
        }
        if (d >= 360f) {
            d = 0f;
        }
        return d;
    }

    /** Haversine 距离（米），用于探针/自检。 */
    public static double distanceMeters(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371000.0;
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dp = p2 - p1;
        double dl = Math.toRadians(wrapLon(lon2 - lon1));
        double a = Math.sin(dp / 2) * Math.sin(dp / 2)
                + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    public static double bearingDegrees(double lat1, double lon1, double lat2, double lon2) {
        double p1 = Math.toRadians(lat1);
        double p2 = Math.toRadians(lat2);
        double dl = Math.toRadians(wrapLon(lon2 - lon1));
        double y = Math.sin(dl) * Math.cos(p2);
        double x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dl);
        return normalizeBearing((float) Math.toDegrees(Math.atan2(y, x)));
    }

    // ------------------------------------------------------------ 确定性抖动

    /** splitmix64：跨进程/跨次运行稳定的伪随机源。 */
    public static long mix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    /** [0,1) 的确定性伪随机数。 */
    public static double unit(long seed, long a, long b) {
        long h = mix64(seed ^ mix64(a * 0x9E3779B97F4A7C15L + b));
        return (h >>> 11) * 0x1.0p-53;
    }

    /** [-1,1) 的确定性伪随机数。 */
    public static double signed(long seed, long a, long b) {
        return unit(seed, a, b) * 2.0 - 1.0;
    }

    /** 平滑阶跃，0->0，1->1，一阶导在两端为 0。 */
    public static double smoothStep(double t) {
        double x = Math.max(0.0, Math.min(1.0, t));
        return x * x * (3.0 - 2.0 * x);
    }

    /** 防溢出的加法；溢出返回 fallback。 */
    public static long addExactOr(long a, long b, long fallback) {
        try {
            return Math.addExact(a, b);
        } catch (ArithmeticException e) {
            return fallback;
        }
    }

    // ------------------------------------------------------------ 量化

    /** 量化到 0.1 m（与 NMEA 1 位小数完全一致）。 */
    public static double quantize01(double v) {
        return Math.round(v * 10.0) / 10.0;
    }

    /**
     * 航向格式化为 NMEA 的 1 位小数；四舍五入后 >= 359.95 归 0.0，
     * 保证输出永不出现 360.0。
     */
    public static String formatBearing1(double bearingDeg) {
        double rounded = Math.round(bearingDeg * 10.0) / 10.0;
        if (rounded >= 359.95 || rounded < 0.0) {
            rounded = 0.0;
        }
        return String.format(Locale.US, "%.1f", rounded);
    }

    // ------------------------------------------------------------ NMEA 坐标/时间

    /** 纬度 -> ddmm.mmmm（无符号）。 */
    public static String nmeaLat(double lat) {
        return coordinate(Math.abs(lat), 2);
    }

    /** 经度 -> dddmm.mmmm（无符号）。 */
    public static String nmeaLon(double lon) {
        return coordinate(Math.abs(lon), 3);
    }

    private static String coordinate(double absDeg, int degreeWidth) {
        int deg = (int) Math.floor(absDeg);
        double min = (absDeg - deg) * 60.0;
        min = Math.round(min * 10000.0) / 10000.0;
        if (min >= 60.0) {
            deg += 1;
            min = 0.0;
        }
        String fmt = "%0" + degreeWidth + "d%07.4f";
        return String.format(Locale.US, fmt, deg, min);
    }

    public static char nmeaHemisphereLat(double lat) {
        return lat >= 0 ? 'N' : 'S';
    }

    public static char nmeaHemisphereLon(double lon) {
        return lon >= 0 ? 'E' : 'W';
    }

    /** UTC hhmmss.ss（NMEA 时间字段，基于 profile 锚点推出的合成墙钟）。 */
    public static String nmeaTime(long epochMs) {
        Calendar c = utc(epochMs);
        int h = c.get(Calendar.HOUR_OF_DAY);
        int m = c.get(Calendar.MINUTE);
        int s = c.get(Calendar.SECOND);
        int cs = c.get(Calendar.MILLISECOND) / 10;
        return String.format(Locale.US, "%02d%02d%02d.%02d", h, m, s, cs);
    }

    /** UTC ddmmyy（NMEA 日期字段）。 */
    public static String nmeaDate(long epochMs) {
        Calendar c = utc(epochMs);
        int d = c.get(Calendar.DAY_OF_MONTH);
        int mo = c.get(Calendar.MONTH) + 1;
        int y = c.get(Calendar.YEAR) % 100;
        return String.format(Locale.US, "%02d%02d%02d", d, mo, y);
    }

    private static Calendar utc(long epochMs) {
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"), Locale.US);
        c.setTimeInMillis(epochMs);
        return c;
    }

    // ------------------------------------------------------------ NMEA 校验和

    /** XOR '$' 与 '*' 之间全部 ASCII 字节。 */
    public static int xorChecksum(String body) {
        int sum = 0;
        for (int i = 0; i < body.length(); i++) {
            char ch = body.charAt(i);
            sum ^= (ch & 0xFF);
        }
        return sum & 0xFF;
    }

    /** 组装一条完整语句：$body*XX\r\n。 */
    public static String sentence(String body) {
        return sentence(body, false);
    }

    /**
     * @param corrupt true 时把正确校验和 XOR 0xFF（仅阴性 faultMode 使用）。
     */
    public static String sentence(String body, boolean corrupt) {
        int sum = xorChecksum(body);
        if (corrupt) {
            sum ^= 0xFF;
        }
        return "$" + body + "*" + String.format(Locale.US, "%02X", sum & 0xFF) + "\r\n";
    }

    /** 速度换算：m/s -> knots。 */
    public static double metersPerSecondToKnots(double mps) {
        return mps * 1.9438444924406;
    }

    public static double metersPerSecondToKmh(double mps) {
        return mps * 3.6;
    }

    /** 取一条 NMEA 语句的校验和字段（不含 *），用于自检/探针。 */
    public static int declaredChecksum(String line) {
        int star = line.lastIndexOf('*');
        if (star < 0 || star + 2 >= line.length()) {
            return -1;
        }
        try {
            return Integer.parseInt(line.substring(star + 1, star + 3).trim(), 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 从完整语句中取 $ 与 * 之间的 body。 */
    public static String bodyOf(String line) {
        int dollar = line.indexOf('$');
        int star = line.lastIndexOf('*');
        if (dollar < 0 || star < 0 || star <= dollar) {
            return null;
        }
        return line.substring(dollar + 1, star);
    }
}
