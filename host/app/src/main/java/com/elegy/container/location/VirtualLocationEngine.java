package com.elegy.container.location;

import android.location.GnssStatus;
import android.location.Location;
import android.net.wifi.ScanResult;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.telephony.CellIdentityLte;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.CellSignalStrengthLte;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 单客体、单进程的虚拟定位同源引擎。
 *
 * <p>所有 provider（gps/fused/network/passive）、GNSS 卫星、NMEA、CellInfo、Wi-Fi
 * 都从同一个 {@link #fixAt(long)} 纪元与同一组卫星派生；跨 provider 只允许存在
 * 落在各自精度包络内的微小非全等偏移。定位默认不接管：是否启用完全由
 * {@link VirtualLocationProfile#isEnabled()} 决定，代理层在 disabled 时 100% 透传。</p>
 *
 * <p>P5-ENG-2：轨迹在 WGS84 ECEF / 局部 ENU 米制坐标系中连续推进，速度与航向由
 * 实际输出轨迹的中心差分求出；高度严格满足 {@code h = H + N}，H 与 N 均量化到
 * 0.1 m。本类没有静态可变状态，实体按槽位进程创建，线程安全。</p>
 */
public final class VirtualLocationEngine {

    private static final String TAG = "Container";

    public static final String PROVIDER_GPS = "gps";
    public static final String PROVIDER_FUSED = "fused";
    public static final String PROVIDER_NETWORK = "network";
    public static final String PROVIDER_PASSIVE = "passive";

    public static final List<String> ALL_PROVIDERS = Collections.unmodifiableList(
            Arrays.asList(PROVIDER_GPS, PROVIDER_FUSED, PROVIDER_NETWORK, PROVIDER_PASSIVE));

    /** AOSP GnssStatus：GPS L1 / 北斗 B1I / GLONASS FDMA L1 的真实载频。 */
    public static final float GPS_CARRIER_FREQUENCY_HZ = 1575.42e6f;
    public static final float BEIDOU_B1I_CARRIER_FREQUENCY_HZ = 1561.098e6f;
    public static final float GLONASS_L1_BASE_FREQUENCY_HZ = 1602.0e6f;
    public static final float GLONASS_CHANNEL_STEP_HZ = 0.5625e6f;

    /** GLONASS FDMA 频点枚举（-7..+6）。 */
    public static final int[] GLONASS_FCN = {-7, -6, -5, -4, -3, -2, -1, 0, 1, 2, 3, 4, 5, 6};

    /** 轨迹导数默认中心差分步长（秒）；高速时按速度自适应缩小。 */
    private static final double DERIVATIVE_DT_MAX_SEC = 0.025;
    private static final double DERIVATIVE_DT_MIN_SEC = 1e-4;
    /** 期望的差分空间步长（米）：dt = 0.05 / max(1, speed)。 */
    private static final double DERIVATIVE_SPAN_M = 0.05;

    private static final String SCAN_CAPABILITIES =
            "[WPA2-PSK-CCMP][RSN-PSK-CCMP][ESS]";

    private static final double TAU = Math.PI * 2.0;

    /** 故障位移的米制幅度：divergent_provider / jump 各自固定。 */
    private static final double DIVERGENT_OFFSET_M = 50_000.0;
    private static final double JUMP_OFFSET_M = 11_000.0;

    private final VirtualLocationProfile mProfile;
    private final Sat[] mSats;
    private final int mUsedInFix;

    /** 参考点：profile 的 MSL 高度与量化后的 N。 */
    private final double mBaseMslM;
    private final double mGeoidM;
    private final double mBaseEllM;

    /** P5-ENG-2：连续轨迹模型（极点/日界线无奇异性）。 */
    private final TrajectoryModel mTraj;
    /** P5-ENG-2 热修：故障偏移的固定锚点标架（t=0），不随轨迹标架旋转。 */
    private final TrajectoryModel.Frame mAnchorFrame;
    private final double mSinBearing;
    private final double mCosBearing;

    private final double mPhaseAlong1;
    private final double mPhaseAlong2;
    private final double mPhaseCross1;
    private final double mPhaseCross2;
    private final double mPhaseAlt;
    private final double mPhaseAcc;
    private final double mPhaseJitterTime;

    private final Object mSeqLock = new Object();
    private long mLocationSeq;

    public VirtualLocationEngine(VirtualLocationProfile profile) {
        if (profile == null) {
            throw new IllegalArgumentException("profile required");
        }
        mProfile = profile;
        mBaseMslM = profile.baseAltM();
        mGeoidM = GeoMath.quantize01(profile.geoidUndulationM());
        mBaseEllM = mBaseMslM + mGeoidM;
        long seed = profile.seed();
        mPhaseAlong1 = GeoMath.unit(seed, 1, 0) * TAU;
        mPhaseAlong2 = GeoMath.unit(seed, 2, 0) * TAU;
        mPhaseCross1 = GeoMath.unit(seed, 3, 0) * TAU;
        mPhaseCross2 = GeoMath.unit(seed, 4, 0) * TAU;
        mPhaseAlt = GeoMath.unit(seed, 5, 0) * TAU;
        mPhaseAcc = GeoMath.unit(seed, 6, 0) * TAU;
        mPhaseJitterTime = GeoMath.unit(seed, 9, 0) * TAU;
        mTraj = new TrajectoryModel(profile.baseLat(), profile.baseLon(), mBaseEllM,
                profile.speedMps(), profile.bearingDeg(), seed);
        mAnchorFrame = mTraj.frame(0L);
        double bearingRad = Math.toRadians(profile.bearingDeg());
        mSinBearing = Math.sin(bearingRad);
        mCosBearing = Math.cos(bearingRad);
        mSats = buildSatellites(seed);
        int used = 0;
        for (Sat s : mSats) {
            if (s.usedInFix) {
                used++;
            }
        }
        mUsedInFix = used;
    }

    public VirtualLocationProfile profile() {
        return mProfile;
    }

    public List<String> providers() {
        return ALL_PROVIDERS;
    }

    public boolean hasProvider(String provider) {
        return provider != null && ALL_PROVIDERS.contains(provider);
    }

    public int satelliteCount() {
        return mSats.length;
    }

    public int usedInFixCount() {
        return mUsedInFix;
    }

    // ------------------------------------------------------------ 运动学与同源 Fix

    static final class Fix {
        final long nowNanos;
        final long timeMs;
        final double lat;
        final double lon;
        /** 量化到 0.1 m 的水准面高 H。 */
        final double mslM;
        /** 椭球高 h = H + N。 */
        final double ellM;
        final double distM;
        final double dtSec;
        final float speed;
        final float bearing;

        Fix(long nowNanos, long timeMs, double lat, double lon, double mslM, double ellM,
            double distM, double dtSec, float speed, float bearing) {
            this.nowNanos = nowNanos;
            this.timeMs = timeMs;
            this.lat = lat;
            this.lon = lon;
            this.mslM = mslM;
            this.ellM = ellM;
            this.distM = distM;
            this.dtSec = dtSec;
            this.speed = speed;
            this.bearing = bearing;
        }
    }

    /**
     * P5-ENG-2：该 provider 的米制偏移，全部在轨迹自身的连续切平面标架内施加。
     *
     * <p>旧实现把 {@code (east, north)} 按采样点局部地理 {@code (lat, lon)} 重建 ENU
     * 后叠加，越过北极点瞬间经度翻转 180°，偏移向量随之翻转，输出轨迹出现
     * {@code 2|offset|} 的跳变，导数被污染（11.1695 s 处 1344.40 m/s vs 真实
     * 1999.52 m/s）。现在偏移只依赖轨迹标架 {@code (along, cross)}——该标架由
     * 解析切向量与椭球法向给出，在极点与日界线处都连续。</p>
     */
    private TrajectoryModel.Displacement displacementFor(final String provider,
                                                         final boolean jump) {
        return (elapsedNanos, frame, out) -> {
            double dtSec = Math.max(0.0, elapsedNanos) / 1_000_000_000.0;
            double distM = mProfile.speedMps() * dtSec;
            float accuracy = accuracyFor(provider, distM);
            double[] off = providerOffsetEnu(provider, accuracy, distM);
            double along = off[0] * mSinBearing + off[1] * mCosBearing;
            double cross = off[0] * mCosBearing - off[1] * mSinBearing;
            TrajectoryModel.addOffset(out, frame, along, cross);
            // P5-ENG-2 热修：故障偏移必须是持久的固定位置偏移，固定在锚点标架，
            // 绝不随轨迹标架旋转。否则 50 km/11 km 偏移的方向会随时间旋转：
            // 相邻故障样本出现数百米漂移（neg_jump_not_persistent），报告速度也
            // 会被标架旋转污染成 km/s 级。固定在锚点后，常量偏移对中心差分求导
            // 严格抵消，位置与速度仍同源；正常样本完全不受影响。
            if (mProfile.hasFault(VirtualLocationProfile.FAULT_DIVERGENT_PROVIDER)
                    && PROVIDER_NETWORK.equals(provider)) {
                TrajectoryModel.addOffset(out, mAnchorFrame, 0.0, DIVERGENT_OFFSET_M);
            }
            if (jump) {
                TrajectoryModel.addOffset(out, mAnchorFrame, JUMP_OFFSET_M, 0.0);
            }
        };
    }

    /** 实际输出点（含 provider 偏移与连续/离散故障偏移），已规范化到地表。 */
    private double[] outputEcef(String provider, double elapsedNanos, boolean periodic,
                                long sampleIndex, boolean applyJump) {
        return mTraj.emittedEcef(Math.max(0.0, elapsedNanos),
                displacementFor(provider, applyJump));
    }

    private boolean jumpFor(boolean periodic, long sampleIndex) {
        return mProfile.hasFault(VirtualLocationProfile.FAULT_JUMP)
                && periodic && sampleIndex >= 2;
    }

    /**
     * P5-ENG-2：报告速度 = 实际发射坐标的中心差分，并对步长做 dt / (dt/2)
     * 敛散校验（不收敛自动减半，上限 6 次）。因此报告速度与发射坐标的数值导数
     * 在极点过境（含 t = 11.1695 s）、日界线与 1000 m/s 长航时下严格一致。
     */
    private TrajectoryModel.Velocity velocityFor(String provider, long nowNanos,
                                                 boolean periodic, long sampleIndex) {
        long anchor = mProfile.anchorElapsedNanos();
        // P5-ENG-1：锚点尚未到达时位置被钳在 t=0；此时速度必须严格为 0，
        // 绝不允许坐标静止却报告非零速度。
        if (nowNanos < anchor) {
            return new TrajectoryModel.Velocity(0.0, 0.0);
        }
        double elapsed = Math.max(0.0, (double) (nowNanos - anchor));
        // 固定 25 ms 在 1000 m/s 时跨越 25 m，会与空间抖动周期混叠；按速度自适应
        // 选初值（1000 m/s -> 0.1 ms），再由敛散校验继续减半。
        double dtSec = Math.min(DERIVATIVE_DT_MAX_SEC,
                Math.max(DERIVATIVE_DT_MIN_SEC,
                        DERIVATIVE_SPAN_M / Math.max(1.0, mProfile.speedMps())));
        boolean jump = jumpFor(periodic, sampleIndex);
        // 故障偏移已固定在锚点标架，是常量 ECEF 位移；中心差分严格抵消，
        // 报告速度仍是实际发射坐标的真实导数（位置与速度同源）。
        return mTraj.velocity(elapsed, displacementFor(provider, jump), dtSec);
    }

    /**
     * 速度与航向由实际输出轨迹的 ECEF 中心差分求出，并投影到采样点局部 ENU。
     * NMEA 使用 GPS 轨迹的同一个速度/航向。
     */
    Fix fixAt(long nowNanos) {
        long anchor = mProfile.anchorElapsedNanos();
        long elapsedNanos = Math.max(0L, nowNanos - anchor);
        double dtSec = elapsedNanos / 1_000_000_000.0;
        double[] ecef = outputEcef(PROVIDER_GPS, elapsedNanos, false, 0L, false);
        double[] pos = GeoMath.ecefToGeodetic(ecef[0], ecef[1], ecef[2]);
        long timeMs = wallTimeMs(nowNanos);

        TrajectoryModel.Velocity v = velocityFor(PROVIDER_GPS, nowNanos, false, 0L);

        // 精确量化大地水准面等式：H 量化到 0.1 m，N 固定量化，h = H + N。
        TrajectoryModel.Enu cur = mTraj.enuAt(elapsedNanos);
        double msl = GeoMath.quantize01(mBaseMslM + cur.up);
        double ell = msl + mGeoidM;
        return new Fix(nowNanos, timeMs, pos[0], pos[1], msl, ell,
                mProfile.speedMps() * dtSec, dtSec,
                (float) v.speed, GeoMath.normalizeBearing((float) v.bearing));
    }

    // ------------------------------------------------------------ Location

    public Location location(String provider) {
        return location(provider, SystemClock.elapsedRealtimeNanos());
    }

    /**
     * 生成指定 provider 的一次定位采样。所有 provider 共享同一 nowNanos 纪元；
     * 唯一的差异是精度包络内的确定性小偏移与 passive 的跟随语义。
     *
     * @throws IllegalArgumentException provider 不在本引擎支持的 4 个之内（绝不回落 GPS）。
     */
    public Location location(String provider, long nowNanos) {
        return locationInternal(provider, fixAt(nowNanos), false, 0L);
    }

    /**
     * 周期推送（requestLocationUpdates）专用入口。jump 故障只在第 2 个及以后的
     * 周期样本上叠加米制突变，这样 L05 的相邻位移速度检查能看到突变，而
     * getLastKnownLocation/getCurrentLocation 的一次性采样不受污染。
     */
    public Location locationForPush(String provider, long nowNanos, long sampleIndex) {
        return locationInternal(provider, fixAt(nowNanos), true, sampleIndex);
    }

    /** 兼容入口：不参与 jump 计数（一次性采样语义）。 */
    public Location locationForPush(String provider, long nowNanos) {
        return locationInternal(provider, fixAt(nowNanos), false, 0L);
    }

    Location locationForPush(String provider, Fix tick, long sampleIndex) {
        return locationInternal(provider, tick, true, sampleIndex);
    }

    private Location locationInternal(String provider, Fix f, boolean periodic,
                                      long sampleIndex) {
        if (provider == null || !hasProvider(provider)) {
            throw new IllegalArgumentException("invalid provider: " + provider);
        }
        final String p = provider;
        long nowNanos = f.nowNanos;
        synchronized (mSeqLock) {
            ++mLocationSeq;
        }

        float accuracy = accuracyFor(p, f.distM);
        boolean jump = jumpFor(periodic, sampleIndex);
        double[] ecef = outputEcef(p, Math.max(0L, nowNanos
                - mProfile.anchorElapsedNanos()), periodic, sampleIndex, jump);
        double[] pos = GeoMath.ecefToGeodetic(ecef[0], ecef[1], ecef[2]);
        TrajectoryModel.Velocity v = velocityFor(p, nowNanos, periodic, sampleIndex);

        Location loc = new Location(p);
        loc.setTime(f.timeMs);
        loc.setElapsedRealtimeNanos(nowNanos);
        loc.setLatitude(pos[0]);
        loc.setLongitude(GeoMath.wrapLon(pos[1]));
        loc.setAltitude(f.ellM);
        loc.setSpeed((float) v.speed);
        loc.setBearing(GeoMath.normalizeBearing((float) v.bearing));
        loc.setAccuracy(accuracy);
        loc.setVerticalAccuracyMeters(accuracy * 1.6f);
        loc.setSpeedAccuracyMetersPerSecond(0.12f);
        loc.setBearingAccuracyDegrees(3.2f);
        if (Build.VERSION.SDK_INT >= 34) {
            try {
                loc.setMslAltitudeMeters(f.mslM);
                loc.setMslAltitudeAccuracyMeters(accuracy * 1.8f);
            } catch (Throwable t) {
                Log.w(TAG, "LOC_MSL_FAIL " + t);
            }
        }

        Bundle extras = new Bundle();
        extras.putInt("satellites", PROVIDER_NETWORK.equals(p) ? 0 : mUsedInFix);
        loc.setExtras(extras);

        if (mProfile.hasFault(VirtualLocationProfile.FAULT_MOCK_FLAG)) {
            markMock(loc);
        }
        return loc;
    }

    /** 量化后的水准面高 H（米）。 */
    public double mslAltitudeM(double ellipsoidAltM) {
        return GeoMath.quantize01(ellipsoidAltM - mGeoidM);
    }

    /** 与 {@link Location#getTime()} 同纪元的 Unix 毫秒（NMEA 回调时间戳使用）。 */
    public long wallTimeMs(long nowNanos) {
        long anchor = mProfile.anchorElapsedNanos();
        long elapsedNanos = Math.max(0L, nowNanos - anchor);
        return GeoMath.addExactOr(
                mProfile.anchorWallMs(), elapsedNanos / 1_000_000L, mProfile.anchorWallMs());
    }

    private float accuracyFor(String provider, double distM) {
        double phase = TAU * distM / 29.0 + mPhaseAcc;
        double base = mProfile.baseAccuracyM();
        switch (provider) {
            case PROVIDER_GPS:
            case PROVIDER_PASSIVE:
                return (float) Math.max(0.5, base + 0.7 * Math.sin(phase));
            case PROVIDER_FUSED:
                return (float) Math.max(0.5, base * 1.15 + 0.6 * Math.sin(phase + 1.3));
            case PROVIDER_NETWORK:
                return (float) clamp(Math.max(12.0, base * 2.0)
                        + 3.2 * (1.0 + Math.sin(phase + 2.4)), 12.0, 18.5);
            default:
                return (float) Math.max(0.5, base);
        }
    }

    private float accuracyFor(String provider, Fix f) {
        return accuracyFor(provider, f.distM);
    }

    /** 与旧 applyProviderOffset 相同的东/北偏移（米）。 */
    private double[] providerOffsetEnu(String provider, float accuracy, double distM) {
        long salt;
        double factor;
        switch (provider) {
            case PROVIDER_GPS:
                salt = 0x11L;
                factor = 0.15;
                break;
            case PROVIDER_FUSED:
                salt = 0x22L;
                factor = 0.16;
                break;
            case PROVIDER_NETWORK:
                salt = 0x33L;
                factor = 0.18;
                break;
            default:
                salt = 0x44L;
                factor = 0.14;
                break;
        }
        double angle = GeoMath.unit(mProfile.seed(), 0xA5, salt) * TAU;
        double mag = accuracy * factor;
        double east = Math.sin(angle) * mag;
        double north = Math.cos(angle) * mag;
        double drift = 0.08 * Math.sin(TAU * distM / 37.0 + salt);
        east += Math.cos(angle) * drift;
        north -= Math.sin(angle) * drift;
        return new double[]{east, north};
    }

    private static double clamp(double v, double lo, double hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static void markMock(Location loc) {
        try {
            loc.setMock(true);
        } catch (Throwable t) {
            try {
                Field f = findField(loc.getClass(), "mMock");
                if (f != null) {
                    f.setAccessible(true);
                    f.setBoolean(loc, true);
                }
            } catch (Throwable t2) {
                Log.w(TAG, "LOC_MOCK_FLAG_FAIL " + t + " / " + t2);
            }
        }
    }

    // ------------------------------------------------------------ GNSS

    private static final class Sat {
        final int constellation;
        final int svid;
        final float cn0;
        final float elevation;
        final float azimuth;
        final boolean usedInFix;
        final boolean hasEphemeris;
        final boolean hasAlmanac;
        final float carrierHz;

        Sat(int constellation, int svid, float cn0, float elevation, float azimuth,
            boolean usedInFix, boolean hasEphemeris, boolean hasAlmanac, float carrierHz) {
            this.constellation = constellation;
            this.svid = svid;
            this.cn0 = cn0;
            this.elevation = elevation;
            this.azimuth = azimuth;
            this.usedInFix = usedInFix;
            this.hasEphemeris = hasEphemeris;
            this.hasAlmanac = hasAlmanac;
            this.carrierHz = carrierHz;
        }
    }

    private static Sat[] buildSatellites(long seed) {
        // 12 颗可见：8 GPS + 2 BDS + 2 GLONASS；NMEA 只发 GP 语句，
        // 因此只有 8 颗 GPS usedInFix，GGA/GSA/GSV/Extras 的星数全部等于 8。
        int[] gps = {2, 5, 7, 9, 13, 15, 20, 24};   // GPS SVID 1..32
        int[] bds = {5, 6};                          // BDS SVID 1..63
        int[] glo = {3, 4};                          // GLONASS SVID/OSN 1..24
        int[] gloFcn = {1, 4};                       // FDMA 频点 -7..+6
        Sat[] out = new Sat[gps.length + bds.length + glo.length];
        int k = 0;
        for (int i = 0; i < gps.length; i++, k++) {
            out[k] = sat(seed, k, GnssStatus.CONSTELLATION_GPS, gps[i], true,
                    GPS_CARRIER_FREQUENCY_HZ);
        }
        for (int i = 0; i < bds.length; i++, k++) {
            out[k] = sat(seed, k, GnssStatus.CONSTELLATION_BEIDOU, bds[i], false,
                    BEIDOU_B1I_CARRIER_FREQUENCY_HZ);
        }
        for (int i = 0; i < glo.length; i++, k++) {
            float carrier = GLONASS_L1_BASE_FREQUENCY_HZ
                    + gloFcn[i] * GLONASS_CHANNEL_STEP_HZ;
            out[k] = sat(seed, k, GnssStatus.CONSTELLATION_GLONASS, glo[i], false,
                    carrier);
        }
        return out;
    }

    private static Sat sat(long seed, int index, int constellation, int svid,
                           boolean used, float carrierHz) {
        return new Sat(constellation, svid,
                (float) (28.0 + GeoMath.unit(seed, 0xB1, index) * 14.0),
                (float) (18.0 + GeoMath.unit(seed, 0xB2, index) * 58.0),
                (float) (12.0 + GeoMath.unit(seed, 0xB3, index) * 336.0),
                used, true, true, carrierHz);
    }

    /** 星座内合法换号：保持星数/usedInFix/CN0/仰角/方位角/载频不变。 */
    private static int mismatchSvid(Sat s) {
        switch (s.constellation) {
            case GnssStatus.CONSTELLATION_GPS:
                return ((s.svid + 7 - 1) % 32) + 1;
            case GnssStatus.CONSTELLATION_BEIDOU:
                return ((s.svid + 10 - 1) % 63) + 1;
            case GnssStatus.CONSTELLATION_GLONASS:
                return ((s.svid + 5 - 1) % 24) + 1;
            default:
                return s.svid;
        }
    }

    public GnssStatus gnssStatus(long nowNanos) {
        boolean mismatch = mProfile.hasFault(VirtualLocationProfile.FAULT_GNSS_CELL_MISMATCH);
        GnssStatus.Builder b = new GnssStatus.Builder();
        for (Sat s : mSats) {
            b.addSatellite(
                    s.constellation,
                    mismatch ? mismatchSvid(s) : s.svid,
                    s.cn0,
                    s.elevation,
                    s.azimuth,
                    s.hasEphemeris,
                    s.hasAlmanac,
                    s.usedInFix,
                    true,
                    s.carrierHz,
                    true,
                    Math.max(0f, s.cn0 - 2.0f));
        }
        return b.build();
    }

    public GnssStatus gnssStatus() {
        return gnssStatus(SystemClock.elapsedRealtimeNanos());
    }

    // ------------------------------------------------------------ NMEA-0183

    /**
     * 同一 Fix + 同一组卫星格式化 5 类 NMEA 语句：
     * GGA / RMC / GSA / GSV（多帧）/ VTG，每条都带严格 XOR 校验和。
     *
     * <p>GGA 海拔为 MSL 的 H（1 位小数），大地水准面差距为 N（1 位小数）；
     * {@code h = H + N} 与 {@link Location#getAltitude()} 精确同源。</p>
     */
    public List<String> nmea(long nowNanos) {
        return nmea(fixAt(nowNanos));
    }

    List<String> nmea(Fix f) {
        boolean corrupt = mProfile.hasFault(VirtualLocationProfile.FAULT_BAD_NMEA_CHECKSUM);

        int usedSats = mUsedInFix;
        int hdopHundredths = 85 + (usedSats * 2);
        String hdop = String.format(Locale.US, "%.1f", hdopHundredths / 100.0);
        String pdop = String.format(Locale.US, "%.1f", 1.2 + usedSats * 0.07);
        String vdop = String.format(Locale.US, "%.1f", 0.9 + usedSats * 0.06);

        List<String> out = new ArrayList<>();

        // ---- GGA（MSL 高度 + 大地水准面差距，均 1 位小数）
        StringBuilder gga = new StringBuilder("GPGGA,");
        gga.append(GeoMath.nmeaTime(f.timeMs)).append(',')
                .append(GeoMath.nmeaLat(f.lat)).append(',')
                .append(GeoMath.nmeaHemisphereLat(f.lat)).append(',')
                .append(GeoMath.nmeaLon(f.lon)).append(',')
                .append(GeoMath.nmeaHemisphereLon(f.lon)).append(',')
                .append("1,")
                .append(String.format(Locale.US, "%02d", usedSats)).append(',')
                .append(hdop).append(',')
                .append(String.format(Locale.US, "%.1f", f.mslM)).append(",M,")
                .append(String.format(Locale.US, "%.1f", mGeoidM)).append(",M,,");
        out.add(GeoMath.sentence(gga.toString(), corrupt));

        // ---- RMC
        double knots = GeoMath.metersPerSecondToKnots(f.speed);
        StringBuilder rmc = new StringBuilder("GPRMC,");
        rmc.append(GeoMath.nmeaTime(f.timeMs)).append(",A,")
                .append(GeoMath.nmeaLat(f.lat)).append(',')
                .append(GeoMath.nmeaHemisphereLat(f.lat)).append(',')
                .append(GeoMath.nmeaLon(f.lon)).append(',')
                .append(GeoMath.nmeaHemisphereLon(f.lon)).append(',')
                .append(String.format(Locale.US, "%.3f", knots)).append(',')
                .append(GeoMath.formatBearing1(f.bearing)).append(',')
                .append(GeoMath.nmeaDate(f.timeMs)).append(",,,A");
        out.add(GeoMath.sentence(rmc.toString(), corrupt));

        // ---- GSA（仅列参与解算的 GPS PRN，其余 12 槽补空）
        String[] prnSlots = new String[12];
        int slot = 0;
        for (Sat s : mSats) {
            if (s.constellation == GnssStatus.CONSTELLATION_GPS && s.usedInFix
                    && slot < 12) {
                prnSlots[slot++] = String.format(Locale.US, "%02d", s.svid);
            }
        }
        while (slot < 12) {
            prnSlots[slot++] = "";
        }
        StringBuilder gsa = new StringBuilder("GPGSA,A,3,");
        for (int i = 0; i < prnSlots.length; i++) {
            gsa.append(prnSlots[i]);
            if (i != prnSlots.length - 1) {
                gsa.append(',');
            }
        }
        gsa.append(',').append(pdop).append(',').append(hdop).append(',').append(vdop);
        out.add(GeoMath.sentence(gsa.toString(), corrupt));

        // ---- GSV：完整覆盖全部可见 GPS 卫星，与 GSA/GGA 同一星表
        List<Sat> gpsSats = new ArrayList<>();
        for (Sat s : mSats) {
            if (s.constellation == GnssStatus.CONSTELLATION_GPS) {
                gpsSats.add(s);
            }
        }
        int gsvCount = gpsSats.size();
        int frames = (gsvCount + 3) / 4;
        for (int frame = 0; frame < frames; frame++) {
            StringBuilder gsv = new StringBuilder("GPGSV,");
            gsv.append(frames).append(',').append(frame + 1).append(',')
                    .append(String.format(Locale.US, "%02d", gsvCount));
            int start = frame * 4;
            int end = Math.min(start + 4, gsvCount);
            for (int i = start; i < end; i++) {
                Sat sv = gpsSats.get(i);
                gsv.append(',')
                        .append(String.format(Locale.US, "%02d", sv.svid)).append(',')
                        .append(Math.round(sv.elevation)).append(',')
                        .append(Math.round(sv.azimuth)).append(',')
                        .append(Math.round(sv.cn0));
            }
            out.add(GeoMath.sentence(gsv.toString(), corrupt));
        }

        // ---- VTG
        double kmh = GeoMath.metersPerSecondToKmh(f.speed);
        StringBuilder vtg = new StringBuilder("GPVTG,");
        vtg.append(GeoMath.formatBearing1(f.bearing)).append(",T,,M,")
                .append(String.format(Locale.US, "%.3f", knots)).append(",N,")
                .append(String.format(Locale.US, "%.3f", kmh)).append(",K,A");
        out.add(GeoMath.sentence(vtg.toString(), corrupt));

        return out;
    }

    public List<String> nmea() {
        return nmea(SystemClock.elapsedRealtimeNanos());
    }

    /** 探针/自检：返回 NMEA 语句中出现过的 GPS PRN 数（用于 GSV 覆盖检查）。 */
    public int gpsPrnCount() {
        int n = 0;
        for (Sat s : mSats) {
            if (s.constellation == GnssStatus.CONSTELLATION_GPS) {
                n++;
            }
        }
        return n;
    }

    // ------------------------------------------------------------ CellInfo

    /**
     * 构造后立即回读全部必填字段（PLMN/TAC/CI/PCI/EARFCN/RSRP/时间戳），
     * 任一写入失败即返回 null，绝不返回半成品。
     */
    public CellInfo cellInfo(long nowNanos) {
        boolean mismatch = mProfile.hasFault(VirtualLocationProfile.FAULT_GNSS_CELL_MISMATCH);
        int mcc = mismatch ? 999 : mProfile.mcc();
        int mnc = mismatch ? 99 : mProfile.mnc();

        Object identity = buildCellIdentity(mcc, mnc);
        Object strength = buildCellSignalStrength();
        Object info = newInstance("android.telephony.CellInfoLte");
        if (info == null) {
            Log.w(TAG, "LOC_CELL_CTOR_FAIL CellInfoLte");
            return null;
        }
        setField(info, "mCellIdentityLte", identity);
        setField(info, "mCellSignalStrengthLte", strength);
        // AOSP CellInfo.mTimeStamp 是 elapsedRealtimeNanos（纳秒），绝不能用微秒。
        setField(info, "mTimeStamp", nowNanos);
        setField(info, "mRegistered", Boolean.TRUE);
        setField(info, "mCellConnectionStatus", 1); // PRIMARY_SERVING
        if (!(info instanceof CellInfoLte)) {
            Log.e(TAG, "LOC_CELL_TYPE_FAIL " + info.getClass().getName());
            return null;
        }
        CellInfoLte lte = (CellInfoLte) info;
        if (!validateCell(lte, mcc, mnc, mProfile.tac(), mProfile.ci(), mProfile.pci(),
                mProfile.earfcn(), mProfile.rsrp(), nowNanos)) {
            return null;
        }
        return lte;
    }

    private boolean validateCell(CellInfoLte lte, int mcc, int mnc, int tac, int ci,
                                 int pci, int earfcn, int rsrp, long nowNanos) {
        try {
            CellIdentityLte id = lte.getCellIdentity();
            CellSignalStrengthLte sig = lte.getCellSignalStrength();
            if (id == null || sig == null) {
                Log.e(TAG, "LOC_CELL_NULL idPresent=" + (id != null)
                        + " sigPresent=" + (sig != null));
                return false;
            }
            boolean ok = id.getMcc() == mcc && id.getMnc() == mnc
                    && id.getTac() == tac && id.getCi() == ci && id.getPci() == pci
                    && id.getEarfcn() == earfcn
                    && sig.getRsrp() == rsrp
                    && sig.getRssi() == -70
                    && sig.getRsrq() == -12
                    && sig.getRssnr() == 15
                    && sig.getCqi() == 12
                    && sig.getCqiTableIndex() == 1
                    && sig.getTimingAdvance() == 0
                    && sig.getLevel() == 3
                    && lte.isRegistered()
                    && lte.getCellConnectionStatus() == 1
                    && lte.getTimeStamp() == nowNanos;
            if (!ok) {
                Log.e(TAG, "LOC_CELL_FIELD_MISMATCH fieldsDiffer=true"
                        + " tsMatches=" + (lte.getTimeStamp() == nowNanos));
            }
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "LOC_CELL_VALIDATE_FAIL " + t);
            return false;
        }
    }

    private Object buildCellIdentity(int mcc, int mnc) {
        // AOSP 的 CellIdentityLte(mcc,mnc,...) 用 String.valueOf(mnc) 落库；
        // mnc=0 会变成 1 位字符串 "0" 并被判为 unavailable（getMnc=MAX_VALUE）。
        // 因此优先走 31–36 都存在的 12 参构造，显式给 "00"/"460" 这种
        // 2/3 位字符串，保证 getMnc() 与 profile 完全一致。
        String mccStr = String.format(Locale.US, "%03d", mcc);
        String mncStr = String.format(Locale.US, "%02d", mnc);
        try {
            Class<?> cls = Class.forName("android.telephony.CellIdentityLte");
            for (Constructor<?> c : cls.getDeclaredConstructors()) {
                Class<?>[] pt = c.getParameterTypes();
                if (pt.length == 12
                        && pt[0] == int.class && pt[1] == int.class
                        && pt[2] == int.class && pt[3] == int.class
                        && pt[4] == int[].class && pt[5] == int.class
                        && pt[6] == String.class && pt[7] == String.class
                        && java.util.Collection.class.isAssignableFrom(pt[10])) {
                    c.setAccessible(true);
                    // 第 4 个参数是真实 EARFCN，绝不是 UNAVAILABLE。
                    Object o = c.newInstance(mProfile.ci(), mProfile.pci(), mProfile.tac(),
                            mProfile.earfcn(), new int[0], CellInfo.UNAVAILABLE,
                            mccStr, mncStr, null, null,
                            java.util.Collections.emptySet(), null);
                    if (o != null) {
                        return o;
                    }
                }
            }
            try {
                Constructor<?> c = cls.getDeclaredConstructor(int.class, int.class,
                        int.class, int.class, int.class);
                c.setAccessible(true);
                Object o = c.newInstance(mcc, mnc, mProfile.ci(), mProfile.pci(),
                        mProfile.tac());
                setField(o, "mMncStr", mncStr);
                setField(o, "mMccStr", mccStr);
                setField(o, "mEarfcn", mProfile.earfcn());
                return o;
            } catch (Throwable ignored) {
                Object o = cls.getDeclaredConstructor().newInstance();
                setField(o, "mMcc", mcc);
                setField(o, "mMnc", mnc);
                setField(o, "mMccStr", mccStr);
                setField(o, "mMncStr", mncStr);
                setField(o, "mCi", mProfile.ci());
                setField(o, "mPci", mProfile.pci());
                setField(o, "mTac", mProfile.tac());
                setField(o, "mEarfcn", mProfile.earfcn());
                return o;
            }
        } catch (Throwable t) {
            Log.w(TAG, "LOC_CELL_IDENTITY_FAIL " + t);
            return null;
        }
    }

    private Object buildCellSignalStrength() {
        Object o = newInstance("android.telephony.CellSignalStrengthLte");
        if (o == null) {
            return null;
        }
        setField(o, "mRssi", -70);
        setField(o, "mRsrp", mProfile.rsrp());
        setField(o, "mRsrq", -12);
        setField(o, "mRssnr", 15);
        setField(o, "mCqi", 12);
        setField(o, "mCqiTableIndex", 1);
        setField(o, "mTimingAdvance", 0);
        setField(o, "mLevel", 3);
        return o;
    }

    // ------------------------------------------------------------ Wi-Fi

    public WifiInfo wifiInfo(long nowNanos) {
        boolean mismatch = mProfile.hasFault(VirtualLocationProfile.FAULT_GNSS_CELL_MISMATCH);
        String ssid = mismatch ? "TamperedNet" : mProfile.wifiSsid();
        String bssid = mismatch ? mismatchBssid(0xffff) : mProfile.wifiBssid();

        Object o = newInstance("android.net.wifi.WifiInfo");
        if (o == null) {
            Log.w(TAG, "LOC_WIFI_CTOR_FAIL WifiInfo");
            return null;
        }
        Object wifiSsid = buildWifiSsid(ssid);
        if (wifiSsid == null) {
            // 绝不返回一个 getSSID() 会退化成 <unknown ssid> 的对象。
            Log.e(TAG, "LOC_WIFI_SSID_UNAVAILABLE len=" + ssid.length());
            return null;
        }
        setField(o, "mWifiSsid", wifiSsid);
        setField(o, "mSSID", ssid);
        setField(o, "mBSSID", bssid);
        setField(o, "mFrequency", mProfile.wifiFreqMhz());
        setField(o, "mRssi", mProfile.wifiRssi());
        setField(o, "mNetworkId", 1);
        setField(o, "mLinkSpeed", 866);
        setField(o, "mTxLinkSpeedMbps", 866);
        setField(o, "mRxLinkSpeedMbps", 780);
        setField(o, "mSupplicantState", SupplicantState.COMPLETED);
        setField(o, "mWifiStandard", 6); // WIFI_STANDARD_11AX
        try {
            byte[] ip = {10, 0, 0, 42};
            setField(o, "mIpAddress", InetAddress.getByAddress(ip));
        } catch (Throwable ignored) {
        }
        if (o instanceof WifiInfo) {
            WifiInfo wi = (WifiInfo) o;
            // P5-ENG P1：只按 WifiSsid 原始字节回读，绝不剥离 SSID 自身合法存在的引号。
            byte[] want = ssid.getBytes(StandardCharsets.UTF_8);
            Object stored = null;
            Field f = findField(wi.getClass(), "mWifiSsid");
            if (f != null) {
                try {
                    f.setAccessible(true);
                    stored = f.get(wi);
                } catch (Throwable ignored) {
                }
            }
            byte[] got = readSsidBytes(stored);
            if (got == null || !Arrays.equals(want, got)
                    || !bssid.equals(wi.getBSSID())) {
                Log.e(TAG, "LOC_WIFI_READBACK_MISMATCH ssidBytesEqual=false");
                return null;
            }
            return wi;
        }
        return null;
    }

    /**
     * 构造真实的 WifiSsid：API 31/32 只有旧版字节工厂（createFromByteArray /
     * createFromAsciiEncoded），API 33+ 才是 fromBytes。构造后回读字节严格校验，
     * 绝不静默退化成 {@code <unknown ssid>}。
     */
    private Object buildWifiSsid(String ssid) {
        byte[] want = ssid.getBytes(StandardCharsets.UTF_8);
        Object out = null;
        Class<?> cls;
        try {
            cls = Class.forName("android.net.wifi.WifiSsid");
        } catch (Throwable t) {
            Log.w(TAG, "LOC_WIFI_SSID_CLASS_FAIL " + t);
            return null;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            out = invokeSsidFactory(cls, "fromBytes", want);
        }
        if (out == null) {
            out = invokeSsidFactory(cls, "createFromByteArray", want);
        }
        if (out == null) {
            out = invokeSsidFactory(cls, "createFromAsciiEncoded", ssid);
        }
        if (out == null) {
            Log.e(TAG, "LOC_WIFI_SSID_FACTORY_FAIL sdk=" + Build.VERSION.SDK_INT
                    + " len=" + ssid.length());
            return null;
        }
        byte[] got = readSsidBytes(out);
        if (got == null || !Arrays.equals(want, got)) {
            Log.e(TAG, "LOC_WIFI_SSID_READBACK_FAIL sdk=" + Build.VERSION.SDK_INT
                    + " wantLen=" + want.length
                    + " gotLen=" + (got != null ? got.length : -1));
            return null;
        }
        // P5-ENG P1：只比对 getBytes()/getOctets() 原始字节；SSID 首尾的 " 属于
        // 内容本身，绝不在校验阶段剥离（平台显示层才负责加引号）。
        return out;
    }

    private static Object invokeSsidFactory(Class<?> cls, String name, Object arg) {
        try {
            for (java.lang.reflect.Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != 1) {
                    continue;
                }
                Class<?> pt = m.getParameterTypes()[0];
                if (arg instanceof byte[] && pt == byte[].class) {
                    m.setAccessible(true);
                    return m.invoke(null, arg);
                }
                if (arg instanceof String && pt == String.class) {
                    m.setAccessible(true);
                    return m.invoke(null, arg);
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static byte[] readSsidBytes(Object wifiSsid) {
        for (String name : new String[]{"getBytes", "getOctets"}) {
            try {
                java.lang.reflect.Method m = wifiSsid.getClass().getDeclaredMethod(name);
                m.setAccessible(true);
                Object v = m.invoke(wifiSsid);
                if (v instanceof byte[]) {
                    return (byte[]) v;
                }
            } catch (Throwable ignored) {
            }
        }
        try {
            java.lang.reflect.Field f = wifiSsid.getClass().getDeclaredField("octets");
            f.setAccessible(true);
            Object v = f.get(wifiSsid);
            if (v instanceof java.io.ByteArrayOutputStream) {
                return ((java.io.ByteArrayOutputStream) v).toByteArray();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 故障替换用的 MAC 生成器：每个字节严格两位十六进制且首字节为单播
     * （b0 & 1 == 0）。index 写入 b1/b2，保证无论 AP 列表多长都唯一且格式合法。
     */
    static String mismatchBssid(int index) {
        int[] b = new int[6];
        b[0] = 0x02;                              // 本地管理 + 单播（b0 & 1 == 0）
        // 把 index 拆分到两个偶数字节：每个字节最高位恒为 0 的第 2 位，
        // 既保证 (val & 0xfe) 仍是两位十六进制，又保证 index 唯一映射。
        b[1] = ((index >>> 7) & 0x7f) << 1;
        b[2] = (index & 0x7f) << 1;
        b[3] = 0x00;
        b[4] = 0x00;
        b[5] = 0x01;
        StringBuilder sb = new StringBuilder(17);
        for (int i = 0; i < b.length; i++) {
            if (i > 0) {
                sb.append(':');
            }
            sb.append(String.format(Locale.US, "%02x", b[i] & 0xfe));
        }
        return sb.toString();
    }

    public List<ScanResult> scanResults(long nowNanos) {
        boolean mismatch = mProfile.hasFault(VirtualLocationProfile.FAULT_GNSS_CELL_MISMATCH);
        long timestampMicros = nowNanos / 1000L;
        List<ScanResult> out = new ArrayList<>();
        String connectedSsid = mismatch ? "TamperedNet" : mProfile.wifiSsid();
        String connectedBssid = mismatch ? mismatchBssid(0xffff) : mProfile.wifiBssid();
        out.add(scanResult(connectedSsid, connectedBssid, mProfile.wifiFreqMhz(),
                mProfile.wifiRssi(), timestampMicros));
        for (int i = 0; i < mProfile.neighborCount(); i++) {
            String ssid = mismatch ? ("TamperedNet-" + i) : mProfile.neighborSsid(i);
            String bssid = mismatch ? mismatchBssid(i) : mProfile.neighborBssid(i);
            out.add(scanResult(ssid, bssid, mProfile.neighborFreqMhz(i),
                    mProfile.neighborRssi(i), timestampMicros));
        }
        // 严禁返回半成品或插入 null 项；任一 AP 校验失败即整体退回原生透传。
        java.util.HashSet<String> seen = new java.util.HashSet<>();
        for (int i = 0; i < out.size(); i++) {
            ScanResult sr = out.get(i);
            if (sr == null) {
                Log.e(TAG, "LOC_SCAN_INVALID idx=" + i + " null");
                return null;
            }
            if (!seen.add(sr.BSSID.toUpperCase(Locale.US))) {
                Log.e(TAG, "LOC_SCAN_DUP_BSSID idx=" + i);
                return null;
            }
        }
        Log.i(TAG, "LOC_SCAN_TS timestampSet=" + (timestampMicros > 0)
                + " aps=" + out.size());
        return out;
    }

    private ScanResult scanResult(String ssid, String bssid, int freq, int rssi,
                                  long timestampMicros) {
        ScanResult sr;
        try {
            sr = new ScanResult();
        } catch (Throwable t) {
            try {
                Constructor<ScanResult> c = ScanResult.class.getDeclaredConstructor();
                c.setAccessible(true);
                sr = c.newInstance();
            } catch (Throwable t2) {
                Log.w(TAG, "LOC_SCANRESULT_CTOR_FAIL " + t + " / " + t2);
                return null;
            }
        }
        // AOSP：ScanResult.SSID 是不带双引号的显示文本；wifiSsid 必填。
        sr.SSID = ssid;
        sr.BSSID = bssid;
        sr.capabilities = SCAN_CAPABILITIES;
        sr.level = rssi;
        sr.frequency = freq;
        sr.timestamp = timestampMicros;
        sr.channelWidth = 0; // CHANNEL_WIDTH_20MHZ
        sr.centerFreq0 = freq;
        sr.centerFreq1 = 0;
        Object wifiSsid = buildWifiSsid(ssid);
        if (wifiSsid == null) {
            Log.e(TAG, "LOC_SCAN_SSID_FAIL len=" + ssid.length());
            return null;
        }
        setField(sr, "wifiSsid", wifiSsid);
        setField(sr, "wifiStandard", 6);
        setField(sr, "mWifiStandard", 6);
        if (!validateScanResult(sr, ssid, bssid, freq, rssi, timestampMicros, wifiSsid)) {
            return null;
        }
        return sr;
    }

    private static boolean validateScanResult(ScanResult sr, String ssid, String bssid,
                                              int freq, int rssi, long timestampMicros,
                                              Object wifiSsid) {
        if (sr.SSID == null || !ssid.equals(sr.SSID)) {
            Log.e(TAG, "LOC_SCAN_SSID_MISMATCH equal=false");
            return false;
        }
        byte[] wantSsid = ssid.getBytes(StandardCharsets.UTF_8);
        byte[] gotSsid = readSsidBytes(wifiSsid);
        if (gotSsid == null || !Arrays.equals(wantSsid, gotSsid)) {
            Log.e(TAG, "LOC_SCAN_SSID_BYTES_MISMATCH equal=false");
            return false;
        }
        if (!VirtualLocationProfile.isValidBssid(sr.BSSID) || !bssid.equals(sr.BSSID)) {
            Log.e(TAG, "LOC_SCAN_BSSID_INVALID valid=false");
            return false;
        }
        if (!SCAN_CAPABILITIES.equals(sr.capabilities)
                || sr.frequency != freq || sr.level != rssi
                || sr.timestamp != timestampMicros
                || sr.channelWidth != 0
                || sr.centerFreq0 != freq
                || sr.centerFreq1 != 0
                || sr.getWifiStandard() != 6) {
            Log.e(TAG, "LOC_SCAN_FIELD_MISMATCH fieldsDiffer=true"
                    + " capPresent=" + (sr.capabilities != null));
            return false;
        }
        try {
            Field f = findField(sr.getClass(), "wifiSsid");
            if (f == null) {
                Log.e(TAG, "LOC_SCAN_WIFISSID_MISSING_FIELD");
                return false;
            }
            f.setAccessible(true);
            if (f.get(sr) != wifiSsid) {
                Log.e(TAG, "LOC_SCAN_WIFISSID_NOT_STORED");
                return false;
            }
        } catch (Throwable t) {
            Log.e(TAG, "LOC_SCAN_WIFISSID_VERIFY_FAIL err="
                    + t.getClass().getSimpleName());
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------ 反射工具

    private static Object newInstance(String className) {
        try {
            Class<?> cls = Class.forName(className);
            Constructor<?> c = cls.getDeclaredConstructor();
            c.setAccessible(true);
            return c.newInstance();
        } catch (Throwable t) {
            Log.w(TAG, "LOC_NEW_INSTANCE_FAIL " + className + " " + t);
            return null;
        }
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static boolean setField(Object target, String name, Object value) {
        if (target == null) {
            return false;
        }
        try {
            Field f = findField(target.getClass(), name);
            if (f == null) {
                return false;
            }
            f.setAccessible(true);
            f.set(target, value);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // 供探针检查构建类型（不依赖 hidden API）。
    public static String buildInfo() {
        return "engine=2 sdk=" + Build.VERSION.SDK_INT
                + " carriers=" + GPS_CARRIER_FREQUENCY_HZ;
    }
}
