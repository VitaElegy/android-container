package com.elegy.container.location;

import android.os.Bundle;
import android.os.SystemClock;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;

/**
 * 单个客体的虚拟定位配置（不可变）。
 *
 * <p>配置按客体包名独立保存在 :hs 台账进程，槽位进程只能通过
 * {@code content://com.elegy.container.registry} 的
 * {@code setLocationProfile/getLocationProfile/clearLocationProfile}
 * 读取自己包名的配置。<b>不同客体之间不共享、不回退</b>。</p>
 *
 * <p>默认 {@link #isEnabled()} 为 false：宿主只安装透传代理，不改变原生定位行为。
 * 只有通过 :hs 显式下发 enabled=true 的配置后，同源引擎才接管。</p>
 *
 * <p>P5-ENG：本类是所有定位配置的唯一事实源，{@link #fromBundle(Bundle)} 严格校验
 * 每个键的运行时类型，键存在但类型不符直接拒绝，绝不静默回退默认值；
 * {@link Builder#build()} 对全部域做物理范围检查（含 LTE earfcn、Wi-Fi 频段/单播
 * MAC、成对时钟锚点）。</p>
 */
public final class VirtualLocationProfile {

    public static final String FAULT_NONE = "none";
    public static final String FAULT_MOCK_FLAG = "mock_flag";
    public static final String FAULT_DIVERGENT_PROVIDER = "divergent_provider";
    public static final String FAULT_JUMP = "jump";
    public static final String FAULT_BAD_NMEA_CHECKSUM = "bad_nmea_checksum";
    public static final String FAULT_GNSS_CELL_MISMATCH = "gnss_cell_mismatch";

    public static final float DEFAULT_SPEED_MPS = 1.35f;
    public static final float DEFAULT_BEARING_DEG = 42.0f;
    public static final float DEFAULT_ACCURACY_M = 4.2f;
    public static final long DEFAULT_SEED = 20261205L;

    /** 允许 0..63 个邻居 AP（主 AP + 邻居总数 1..64）。 */
    public static final int MIN_NEIGHBOR_APS = 0;
    /** 主 AP + 周边 AP 的总数上限（AOSP 扫描结果上限级别）。 */
    public static final int MAX_APS = 64;

    /** 时钟锚点下界：2020-01-01T00:00:00Z。 */
    public static final long MIN_ANCHOR_EPOCH_MS = 1577836800000L;
    /** 时钟锚点上界相对当前墙钟的前瞻窗口。 */
    public static final long MAX_ANCHOR_AHEAD_MS = 86_400_000L;
    /** elapsedRealtime 锚点最多允许前瞻 60 秒，杜绝远未来锚点冻结位置。 */
    public static final long MAX_ELAPSED_AHEAD_NANOS = 60_000_000_000L;

    // ------------------------------------------------------------ 域范围（唯一事实源）

    public static final double MIN_LAT = -90.0;
    public static final double MAX_LAT = 90.0;
    public static final double MIN_LON = -180.0;
    public static final double MAX_LON = 180.0;
    public static final double MIN_ALT_M = -500.0;
    public static final double MAX_ALT_M = 100_000.0;
    public static final float MIN_SPEED_MPS = 0f;
    public static final float MAX_SPEED_MPS = 1000f;
    public static final float MIN_ACCURACY_M = 0f;      // 开区间 (0, 10000]
    public static final float MAX_ACCURACY_M = 10_000f;
    public static final double MIN_GEOID_M = -120.0;
    public static final double MAX_GEOID_M = 120.0;

    public static final int MIN_MCC = 1;
    public static final int MAX_MCC = 999;
    public static final int MIN_MNC = 0;
    public static final int MAX_MNC = 999;
    public static final int MIN_TAC = 0;
    public static final int MAX_TAC = 65535;
    public static final int MIN_CI = 0;
    public static final int MAX_CI = 268_435_455;
    public static final int MIN_PCI = 0;
    public static final int MAX_PCI = 503;
    public static final int MIN_EARFCN = 0;
    public static final int MAX_EARFCN = 262_143;
    public static final int MIN_RSRP = -140;
    public static final int MAX_RSRP = -44;

    public static final int MIN_WIFI_RSSI = -127;
    public static final int MAX_WIFI_RSSI = 0;
    public static final int MIN_SSID_BYTES = 1;
    public static final int MAX_SSID_BYTES = 32;

    private static final String[] FAULT_MODES = {
            FAULT_NONE,
            FAULT_MOCK_FLAG,
            FAULT_DIVERGENT_PROVIDER,
            FAULT_JUMP,
            FAULT_BAD_NMEA_CHECKSUM,
            FAULT_GNSS_CELL_MISMATCH,
    };

    // ------------------------------------------------------------ 字段

    private final String pkg;
    private final long registryVersion;
    private final boolean enabled;
    private final long anchorWallMs;
    private final long anchorElapsedNanos;
    private final double baseLat;
    private final double baseLon;
    private final double baseAltM;
    private final float speedMps;
    private final float bearingDeg;
    private final float baseAccuracyM;
    private final long seed;

    private final int mcc;
    private final int mnc;
    private final int tac;
    private final int ci;
    private final int pci;
    private final int rsrp;
    private final int earfcn;
    private final double geoidUndulationM;

    private final String wifiSsid;
    private final String wifiBssid;
    private final int wifiFreqMhz;
    private final int wifiRssi;
    private final String[] neighborSsid;
    private final String[] neighborBssid;
    private final int[] neighborFreqMhz;
    private final int[] neighborRssi;

    private final String faultMode;

    private VirtualLocationProfile(Builder b) {
        this.pkg = b.pkg;
        this.registryVersion = b.registryVersion;
        this.enabled = b.enabled;
        this.anchorWallMs = b.anchorWallMs;
        this.anchorElapsedNanos = b.anchorElapsedNanos;
        this.baseLat = b.baseLat;
        this.baseLon = b.baseLon;
        this.baseAltM = b.baseAltM;
        this.speedMps = b.speedMps;
        // 已在 validate() 中限定 [0, 360)，这里绝不静默归一化负值/360。
        this.bearingDeg = b.bearingDeg;
        this.baseAccuracyM = b.baseAccuracyM;
        this.seed = b.seed;
        this.mcc = b.mcc;
        this.mnc = b.mnc;
        this.tac = b.tac;
        this.ci = b.ci;
        this.pci = b.pci;
        this.rsrp = b.rsrp;
        this.earfcn = b.earfcn;
        this.geoidUndulationM = b.geoidUndulationM;
        this.wifiSsid = b.wifiSsid;
        this.wifiBssid = b.wifiBssid;
        this.wifiFreqMhz = b.wifiFreqMhz;
        this.wifiRssi = b.wifiRssi;
        this.neighborSsid = b.neighborSsid.clone();
        this.neighborBssid = b.neighborBssid.clone();
        this.neighborFreqMhz = b.neighborFreqMhz.clone();
        this.neighborRssi = b.neighborRssi.clone();
        this.faultMode = b.faultMode;
    }

    // ------------------------------------------------------------ 读取

    public String pkg() {
        return pkg;
    }

    /** P5-PROXY-1：:hs 台账的全局单调配置版本。 */
    public long registryVersion() {
        return registryVersion;
    }

    /** 复制并写入新的 registryVersion（用于 :hs 发布）。 */
    public VirtualLocationProfile withRegistryVersion(long version) {
        Bundle b = toBundle();
        b.putLong("registryVersion", version);
        return fromBundle(b);
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long anchorWallMs() {
        return anchorWallMs;
    }

    public long anchorElapsedNanos() {
        return anchorElapsedNanos;
    }

    public double baseLat() {
        return baseLat;
    }

    public double baseLon() {
        return baseLon;
    }

    public double baseAltM() {
        return baseAltM;
    }

    public float speedMps() {
        return speedMps;
    }

    public float bearingDeg() {
        return bearingDeg;
    }

    public float baseAccuracyM() {
        return baseAccuracyM;
    }

    public long seed() {
        return seed;
    }

    public int mcc() {
        return mcc;
    }

    public int mnc() {
        return mnc;
    }

    public int tac() {
        return tac;
    }

    public int ci() {
        return ci;
    }

    public int pci() {
        return pci;
    }

    public int rsrp() {
        return rsrp;
    }

    /** 真实 LTE 频点（EARFCN），绝不使用 {@code CellInfo.UNAVAILABLE}。 */
    public int earfcn() {
        return earfcn;
    }

    /** 大地水准面差距 N（米）：h(椭球高) = H(水准面高) + N。 */
    public double geoidUndulationM() {
        return geoidUndulationM;
    }

    public String wifiSsid() {
        return wifiSsid;
    }

    public String wifiBssid() {
        return wifiBssid;
    }

    public int wifiFreqMhz() {
        return wifiFreqMhz;
    }

    public int wifiRssi() {
        return wifiRssi;
    }

    public int neighborCount() {
        return neighborSsid.length;
    }

    public String neighborSsid(int i) {
        return neighborSsid[i];
    }

    public String neighborBssid(int i) {
        return neighborBssid[i];
    }

    public int neighborFreqMhz(int i) {
        return neighborFreqMhz[i];
    }

    public int neighborRssi(int i) {
        return neighborRssi[i];
    }

    public String faultMode() {
        return faultMode;
    }

    public boolean hasFault(String mode) {
        return mode != null && mode.equals(faultMode);
    }

    public static boolean isKnownFaultMode(String mode) {
        return isKnownFault(mode);
    }

    /** 判断两次刷新得到的配置是否一致；一致时保留旧对象，避免引擎时间轴被重置。 */
    public boolean sameAs(VirtualLocationProfile o) {
        if (o == null || !pkg.equals(o.pkg) || enabled != o.enabled
                || anchorWallMs != o.anchorWallMs
                || anchorElapsedNanos != o.anchorElapsedNanos
                || Double.compare(baseLat, o.baseLat) != 0
                || Double.compare(baseLon, o.baseLon) != 0
                || Double.compare(baseAltM, o.baseAltM) != 0
                || Float.compare(speedMps, o.speedMps) != 0
                || Float.compare(bearingDeg, o.bearingDeg) != 0
                || Float.compare(baseAccuracyM, o.baseAccuracyM) != 0
                || seed != o.seed
                || mcc != o.mcc || mnc != o.mnc || tac != o.tac
                || ci != o.ci || pci != o.pci || rsrp != o.rsrp
                || earfcn != o.earfcn
                || Double.compare(geoidUndulationM, o.geoidUndulationM) != 0
                || wifiFreqMhz != o.wifiFreqMhz || wifiRssi != o.wifiRssi
                || !wifiSsid.equals(o.wifiSsid) || !wifiBssid.equals(o.wifiBssid)
                || !faultMode.equals(o.faultMode)) {
            return false;
        }
        return Arrays.equals(neighborSsid, o.neighborSsid)
                && Arrays.equals(neighborBssid, o.neighborBssid)
                && Arrays.equals(neighborFreqMhz, o.neighborFreqMhz)
                && Arrays.equals(neighborRssi, o.neighborRssi);
    }

    // ------------------------------------------------------------ 脱敏日志

    /**
     * P5-REG-4：同 UID 共享日志，绝不输出基准经纬度/时间锚点/seed/基站/Wi-Fi 标识。
     * 只输出结构元数据 + 配置内容摘要前 12 位。
     */
    public String describeRedacted() {
        return "pkg=" + pkg + " enabled=" + enabled
                + " profileHash=" + profileHash12()
                + " faultMask=" + faultMask();
    }

    /** 配置内容摘要（SHA-256 十六进制，小写）。 */
    public String profileHash() {
        return sha256Hex(canonical());
    }

    /** 前 12 位摘要，用于日志关联同一份配置而不泄露内容。 */
    public String profileHash12() {
        String h = profileHash();
        return h.length() > 12 ? h.substring(0, 12) : h;
    }

    /** 故障模式位掩码；none=0。 */
    public int faultMask() {
        for (int i = 0; i < FAULT_MODES.length; i++) {
            if (FAULT_MODES[i].equals(faultMode)) {
                return 1 << i;
            }
        }
        return 0;
    }

    private String canonical() {
        StringBuilder sb = new StringBuilder(256);
        sb.append("pkg=").append(pkg)
                .append(";enabled=").append(enabled)
                .append(";anchorWall=").append(anchorWallMs)
                .append(";anchorElapsed=").append(anchorElapsedNanos)
                .append(";lat=").append(baseLat)
                .append(";lon=").append(baseLon)
                .append(";alt=").append(baseAltM)
                .append(";speed=").append(speedMps)
                .append(";bearing=").append(bearingDeg)
                .append(";acc=").append(baseAccuracyM)
                .append(";seed=").append(seed)
                .append(";cell=").append(mcc).append('/').append(mnc).append('/')
                .append(tac).append('/').append(ci).append('/').append(pci)
                .append('/').append(rsrp).append('/').append(earfcn)
                .append(";geoid=").append(geoidUndulationM)
                .append(";wifi=").append(wifiSsid).append('/').append(wifiBssid)
                .append('/').append(wifiFreqMhz).append('/').append(wifiRssi)
                .append(";fault=").append(faultMode);
        for (int i = 0; i < neighborSsid.length; i++) {
            sb.append(";ap=").append(neighborSsid[i]).append('/')
                    .append(neighborBssid[i]).append('/')
                    .append(neighborFreqMhz[i]).append('/').append(neighborRssi[i]);
        }
        return sb.toString();
    }

    private static String sha256Hex(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] out = md.digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte b : out) {
                sb.append(String.format(Locale.US, "%02x", b));
            }
            return sb.toString();
        } catch (Throwable t) {
            return "000000000000";
        }
    }

    // ------------------------------------------------------------ Bundle 序列化

    public Bundle toBundle() {
        Bundle b = new Bundle();
        b.putString("pkg", pkg);
        b.putLong("registryVersion", registryVersion);
        b.putBoolean("enabled", enabled);
        b.putLong("anchorWallMs", anchorWallMs);
        b.putLong("anchorElapsedNanos", anchorElapsedNanos);
        b.putDouble("baseLat", baseLat);
        b.putDouble("baseLon", baseLon);
        b.putDouble("baseAltM", baseAltM);
        b.putFloat("speedMps", speedMps);
        b.putFloat("bearingDeg", bearingDeg);
        b.putFloat("baseAccuracyM", baseAccuracyM);
        b.putLong("seed", seed);
        b.putInt("mcc", mcc);
        b.putInt("mnc", mnc);
        b.putInt("tac", tac);
        b.putInt("ci", ci);
        b.putInt("pci", pci);
        b.putInt("rsrp", rsrp);
        b.putInt("earfcn", earfcn);
        b.putDouble("geoidUndulationM", geoidUndulationM);
        b.putString("wifiSsid", wifiSsid);
        b.putString("wifiBssid", wifiBssid);
        b.putInt("wifiFreqMhz", wifiFreqMhz);
        b.putInt("wifiRssi", wifiRssi);
        b.putStringArray("neighborSsid", neighborSsid.clone());
        b.putStringArray("neighborBssid", neighborBssid.clone());
        b.putIntArray("neighborFreqMhz", neighborFreqMhz.clone());
        b.putIntArray("neighborRssi", neighborRssi.clone());
        b.putString("faultMode", faultMode);
        return b;
    }

    /**
     * 从 :hs 下发的 Bundle 解析。
     *
     * <p>P5-ENG-1：先按 {@code bundle.get(key)} 的运行时类型校验，键存在但类型不符
     * 直接抛 {@link IllegalArgumentException}；绝不用 {@code getDouble/getInt(default)}
     * 把畸形值静默折叠成默认值。字段缺失才使用 Builder 默认值。</p>
     */
    public static VirtualLocationProfile fromBundle(Bundle b) {
        if (b == null) {
            throw invalidField("profile");
        }
        String pkg = requireString(b, "pkg", true);
        if (pkg == null || pkg.isEmpty()) {
            throw invalidField("pkg");
        }
        // P5-ENG-2：baseEpochMs/baseElapsedNanos 必须成对显式提供或成对缺省。
        boolean hasWall = b.containsKey("anchorWallMs");
        boolean hasElapsed = b.containsKey("anchorElapsedNanos");
        if (hasWall != hasElapsed) {
            throw invalidAnchor("anchorElapsedNanos");
        }
        Builder d = new Builder(pkg);
        d.registryVersion = optLongStrict(b, "registryVersion", d.registryVersion);
        d.enabled = optBooleanStrict(b, "enabled", d.enabled);
        if (hasWall) {
            d.anchorWallMs = optLongStrict(b, "anchorWallMs");
            d.anchorElapsedNanos = optLongStrict(b, "anchorElapsedNanos");
        }
        d.baseLat = optDoubleStrict(b, "baseLat", d.baseLat);
        d.baseLon = optDoubleStrict(b, "baseLon", d.baseLon);
        d.baseAltM = optDoubleStrict(b, "baseAltM", d.baseAltM);
        // 浮点域先在 double 精度完成范围检查，最后才窄化为 float。
        d.speedMps = (float) optDecimalInRange(b, "speedMps", d.speedMps,
                MIN_SPEED_MPS, MAX_SPEED_MPS);
        d.bearingDeg = (float) optDecimalInRange(b, "bearingDeg", d.bearingDeg,
                0.0, Math.nextDown(360.0));
        d.baseAccuracyM = (float) optDecimalInRange(b, "baseAccuracyM", d.baseAccuracyM,
                Math.nextUp((double) MIN_ACCURACY_M), MAX_ACCURACY_M);
        d.seed = optLongStrict(b, "seed", d.seed);
        d.mcc = optIntStrict(b, "mcc", d.mcc);
        d.mnc = optIntStrict(b, "mnc", d.mnc);
        d.tac = optIntStrict(b, "tac", d.tac);
        d.ci = optIntStrict(b, "ci", d.ci);
        d.pci = optIntStrict(b, "pci", d.pci);
        d.rsrp = optIntStrict(b, "rsrp", d.rsrp);
        d.earfcn = optIntStrict(b, "earfcn", d.earfcn);
        d.geoidUndulationM = optDoubleStrict(b, "geoidUndulationM", d.geoidUndulationM);
        if (b.containsKey("wifiSsid")) {
            d.wifiSsid = requireString(b, "wifiSsid", true);
        }
        if (b.containsKey("wifiBssid")) {
            d.wifiBssid = requireString(b, "wifiBssid", true);
        }
        d.wifiFreqMhz = optIntStrict(b, "wifiFreqMhz", d.wifiFreqMhz);
        d.wifiRssi = optIntStrict(b, "wifiRssi", d.wifiRssi);

        String[] nSsid = optStringArray(b, "neighborSsid");
        String[] nBssid = optStringArray(b, "neighborBssid");
        int[] nFreq = optIntArray(b, "neighborFreqMhz");
        int[] nRssi = optIntArray(b, "neighborRssi");
        boolean any = b.containsKey("neighborSsid") || b.containsKey("neighborBssid")
                || b.containsKey("neighborFreqMhz") || b.containsKey("neighborRssi");
        if (any) {
            if (nSsid == null || nBssid == null || nFreq == null || nRssi == null) {
                throw invalidField("neighborSsid");
            }
            d.neighborSsid = nSsid;
            d.neighborBssid = nBssid;
            d.neighborFreqMhz = nFreq;
            d.neighborRssi = nRssi;
        }
        String fault = requireString(b, "faultMode", false);
        if (fault != null) {
            d.faultMode = fault;
        }
        return d.build();
    }

    /** 供 debug 入口生成带默认值的完整 Bundle。 */
    public static Bundle defaultBundle(String pkg) {
        return new Builder(pkg).build().toBundle();
    }

    // ------------------------------------------------------------ 固定错误码

    /** P5-REG-4：校验异常只允许固定错误码 + 字段名。 */
    private static IllegalArgumentException invalidField(String field) {
        return new IllegalArgumentException("ERR_INVALID_FIELD:" + field);
    }

    private static IllegalArgumentException invalidAnchor(String field) {
        return new IllegalArgumentException("ERR_INVALID_ANCHOR:" + field);
    }

    private static IllegalArgumentException invalidBssid(String field) {
        return new IllegalArgumentException("ERR_INVALID_BSSID:" + field);
    }

    private static IllegalArgumentException invalidSsid(String field) {
        return new IllegalArgumentException("ERR_INVALID_SSID:" + field);
    }

    // ------------------------------------------------------------ 严格 Bundle 读取

    private static Object raw(Bundle b, String key) {
        return b.get(key);
    }

    private static boolean has(Bundle b, String key) {
        return b.containsKey(key);
    }

    /** 缺省返回 fallback；键存在但值为 null 或类型不符直接拒绝。 */
    private static String requireString(Bundle b, String key, boolean required) {
        if (!has(b, key)) {
            if (required) {
                throw invalidField(key);
            }
            return null;
        }
        Object v = raw(b, key);
        if (v == null) {
            throw invalidField(key);
        }
        if (!(v instanceof String)) {
            throw invalidField(key);
        }
        return (String) v;
    }

    private static boolean optBooleanStrict(Bundle b, String key, boolean def) {
        if (!has(b, key)) {
            return def;
        }
        Object v = raw(b, key);
        if (v == null) {
            throw invalidField(key);
        }
        if (!(v instanceof Boolean)) {
            throw invalidField(key);
        }
        return (Boolean) v;
    }

    /** 精确整型：Integer/Long/Short/Byte，或严格 ASCII 整数字符串。 */
    private static long optLongStrict(Bundle b, String key) {
        if (!has(b, key)) {
            throw invalidField(key);
        }
        Object v = raw(b, key);
        if (v == null) {
            throw invalidField(key);
        }
        String text = null;
        if (v instanceof Integer || v instanceof Long || v instanceof Short
                || v instanceof Byte) {
            return ((Number) v).longValue();
        } else if (v instanceof String) {
            text = (String) v;
        } else {
            throw invalidField(key);
        }
        if (!text.matches("^-?[0-9]+$")) {
            throw invalidField(key);
        }
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw invalidField(key);
        }
    }

    private static long optLongStrict(Bundle b, String key, long def) {
        if (!has(b, key)) {
            return def;
        }
        return optLongStrict(b, key);
    }

    private static int optIntStrict(Bundle b, String key, int def) {
        if (!has(b, key)) {
            return def;
        }
        long v = optLongStrict(b, key);
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw invalidField(key);
        }
        return (int) v;
    }

    private static double optDecimalInRange(Bundle b, String key, double def,
                                            double lo, double hi) {
        if (!has(b, key)) {
            return def;
        }
        double d = optDoubleStrict(b, key, def);
        if (!(d >= lo && d <= hi)) {
            throw invalidField(key);
        }
        return d;
    }

    private static double optDoubleStrict(Bundle b, String key, double def) {
        if (!has(b, key)) {
            return def;
        }
        Object v = raw(b, key);
        if (v == null) {
            throw invalidField(key);
        }
        double d;
        if (v instanceof Number) {
            d = ((Number) v).doubleValue();
        } else if (v instanceof String) {
            String text = (String) v;
            if (!text.matches("^[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"
                    + "(?:[eE][+-]?[0-9]+)?$")) {
                throw invalidField(key);
            }
            try {
                d = Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw invalidField(key);
            }
        } else {
            throw invalidField(key);
        }
        if (!Double.isFinite(d)) {
            throw invalidField(key);
        }
        return d;
    }

    private static String[] optStringArray(Bundle b, String key) {
        if (!has(b, key)) {
            return null;
        }
        Object v = raw(b, key);
        if (v == null) {
            throw invalidField(key);
        }
        if (!(v instanceof String[])) {
            throw invalidField(key);
        }
        return (String[]) v;
    }

    private static int[] optIntArray(Bundle b, String key) {
        if (!has(b, key)) {
            return null;
        }
        Object v = raw(b, key);
        if (v == null) {
            throw invalidField(key);
        }
        if (!(v instanceof int[])) {
            throw invalidField(key);
        }
        return (int[]) v;
    }

    // ------------------------------------------------------------ 预置场景

    /** 北京预置：N=-8.5 m、earfcn=1850、460/00、单播 BSSID 集合与其它预置完全不相交。 */
    public static Builder beijingPreset(String pkg) {
        return new Builder(pkg)
                .enabled(true)
                .base(39.9087, 116.3975, 43.5)
                .speedMps(1.35f)
                .bearingDeg(42.0f)
                .baseAccuracyM(4.2f)
                .seed(20261205L)
                .cell(460, 0, 46821, 21847231, 178, -93)
                .earfcn(1850)
                .geoidUndulationM(-8.5)
                .wifi("Beijing-Lab-5G", "8C:1A:BF:2E:10:01", 5180, -58)
                .neighbors(
                        new String[]{"Beijing-Lab-2.4G", "CMCC-Office-BJ", "ChinaNet-BJ"},
                        new String[]{"8C:1A:BF:2E:10:02", "8C:1A:BF:2E:10:03",
                                "8C:1A:BF:2E:10:04"},
                        new int[]{2437, 5745, 2412},
                        new int[]{-71, -77, -83});
    }

    /** 上海预置：N=+12.3 m、earfcn=38950、460/00、单播 BSSID 集合与其它预置完全不相交。 */
    public static Builder shanghaiPreset(String pkg) {
        return new Builder(pkg)
                .enabled(true)
                .base(31.2304, 121.4737, 8.5)
                .speedMps(1.35f)
                .bearingDeg(42.0f)
                .baseAccuracyM(4.2f)
                .seed(20261206L)
                .cell(460, 0, 12345, 998877, 201, -91)
                .earfcn(38950)
                .geoidUndulationM(12.3)
                .wifi("Shanghai-Lab-5G", "D0:17:69:3A:20:01", 5745, -61)
                .neighbors(
                        new String[]{"Shanghai-Lab-2.4G", "CMCC-Office-SH", "ChinaNet-SH"},
                        new String[]{"D0:17:69:3A:20:02", "D0:17:69:3A:20:03",
                                "D0:17:69:3A:20:04"},
                        new int[]{2437, 5180, 2462},
                        new int[]{-69, -75, -80});
    }

    /** Mountain View 预置：N=-32.5 m、美国 PLMN 310/260、earfcn=5230。 */
    public static Builder mountainViewPreset(String pkg) {
        return new Builder(pkg)
                .enabled(true)
                .base(37.4219983, -122.084, 12.0)
                .speedMps(1.35f)
                .bearingDeg(42.0f)
                .baseAccuracyM(4.2f)
                .seed(20261205L)
                .cell(310, 260, 46821, 21847231, 178, -93)
                .earfcn(5230)
                .geoidUndulationM(-32.5)
                .wifi("ElegyLab-5G", "3C:5A:B4:12:34:56", 5180, -58)
                .neighbors(
                        new String[]{"ElegyLab-2.4G", "CMCC-Office", "GoogleGuest"},
                        new String[]{"3C:5A:B4:12:34:57", "A4:5E:60:9F:12:34",
                                "A4:5E:60:9F:12:35"},
                        new int[]{2437, 5745, 2412},
                        new int[]{-71, -77, -85});
    }

    // ------------------------------------------------------------ Builder

    public static final class Builder {
        private final String pkg;
        private long registryVersion;
        private boolean enabled = false;
        private long anchorWallMs;
        private long anchorElapsedNanos;
        private double baseLat = 37.4219983;
        private double baseLon = -122.084;
        private double baseAltM = 12.0;
        private float speedMps = DEFAULT_SPEED_MPS;
        private float bearingDeg = DEFAULT_BEARING_DEG;
        private float baseAccuracyM = DEFAULT_ACCURACY_M;
        private long seed = DEFAULT_SEED;
        private int mcc = 310;
        private int mnc = 260;
        private int tac = 46821;
        private int ci = 21847231;
        private int pci = 178;
        private int rsrp = -93;
        private int earfcn = 5230;
        private double geoidUndulationM = -32.5;
        private String wifiSsid = "ElegyLab-5G";
        private String wifiBssid = "3C:5A:B4:12:34:56";
        private int wifiFreqMhz = 5180;
        private int wifiRssi = -58;
        private String[] neighborSsid = {"ElegyLab-2.4G", "CMCC-Office", "GoogleGuest"};
        private String[] neighborBssid = {"3C:5A:B4:12:34:57", "A4:5E:60:9F:12:34",
                "A4:5E:60:9F:12:35"};
        private int[] neighborFreqMhz = {2437, 5745, 2412};
        private int[] neighborRssi = {-71, -77, -85};
        private String faultMode = FAULT_NONE;

        public Builder(String pkg) {
            if (pkg == null || pkg.isEmpty()) {
                throw invalidField("pkg");
            }
            this.pkg = pkg;
            this.anchorWallMs = System.currentTimeMillis();
            this.anchorElapsedNanos = SystemClock.elapsedRealtimeNanos();
        }

        public Builder registryVersion(long v) {
            if (v < 0L) {
                throw invalidField("registryVersion");
            }
            registryVersion = v;
            return this;
        }

        public Builder enabled(boolean v) {
            enabled = v;
            return this;
        }

        public Builder anchorWallMs(long v) {
            anchorWallMs = v;
            return this;
        }

        public Builder anchorElapsedNanos(long v) {
            anchorElapsedNanos = v;
            return this;
        }

        public Builder base(double lat, double lon, double altM) {
            baseLat = lat;
            baseLon = lon;
            baseAltM = altM;
            return this;
        }

        public Builder baseLat(double v) {
            baseLat = v;
            return this;
        }

        public Builder baseLon(double v) {
            baseLon = v;
            return this;
        }

        public Builder baseAltM(double v) {
            baseAltM = v;
            return this;
        }

        public Builder speedMps(float v) {
            speedMps = v;
            return this;
        }

        public Builder bearingDeg(float v) {
            bearingDeg = v;
            return this;
        }

        public Builder baseAccuracyM(float v) {
            baseAccuracyM = v;
            return this;
        }

        public Builder seed(long v) {
            seed = v;
            return this;
        }

        public Builder cell(int mcc, int mnc, int tac, int ci, int pci, int rsrp) {
            this.mcc = mcc;
            this.mnc = mnc;
            this.tac = tac;
            this.ci = ci;
            this.pci = pci;
            this.rsrp = rsrp;
            return this;
        }

        public Builder earfcn(int v) {
            earfcn = v;
            return this;
        }

        public Builder geoidUndulationM(double v) {
            geoidUndulationM = v;
            return this;
        }

        public Builder wifi(String ssid, String bssid, int freqMhz, int rssi) {
            wifiSsid = ssid;
            wifiBssid = bssid;
            wifiFreqMhz = freqMhz;
            wifiRssi = rssi;
            return this;
        }

        public Builder neighbors(String[] ssid, String[] bssid, int[] freqMhz, int[] rssi) {
            neighborSsid = ssid;
            neighborBssid = bssid;
            neighborFreqMhz = freqMhz;
            neighborRssi = rssi;
            return this;
        }

        public Builder faultMode(String v) {
            faultMode = v;
            return this;
        }

        public VirtualLocationProfile build() {
            validate();
            return new VirtualLocationProfile(this);
        }

        private void validate() {
            if (pkg == null || pkg.isEmpty()) {
                throw invalidField("pkg");
            }
            // ---- 成对时钟锚点：绝不静默替换非法锚点
            long now = System.currentTimeMillis();
            long maxWall;
            try {
                maxWall = Math.addExact(now, MAX_ANCHOR_AHEAD_MS);
            } catch (ArithmeticException e) {
                maxWall = Long.MAX_VALUE;
            }
            if (anchorWallMs < MIN_ANCHOR_EPOCH_MS || anchorWallMs > maxWall) {
                throw invalidAnchor("anchorWallMs");
            }
            if (anchorElapsedNanos < 0) {
                throw invalidAnchor("anchorElapsedNanos");
            }
            long nowElapsed = SystemClock.elapsedRealtimeNanos();
            // P5-ENG-1：移动配置绝不允许未来 elapsed 锚点。否则位置在 t=0 冻结，
            // 速度差分却仍然非零，会产生“坐标静止但报告 9.55 m/s”的矛盾。
            if (speedMps > 0f && anchorElapsedNanos > nowElapsed) {
                throw invalidAnchor("baseElapsedNanos");
            }
            long maxElapsed;
            try {
                maxElapsed = Math.addExact(nowElapsed, MAX_ELAPSED_AHEAD_NANOS);
            } catch (ArithmeticException e) {
                maxElapsed = Long.MAX_VALUE;
            }
            if (anchorElapsedNanos > maxElapsed) {
                throw invalidAnchor("anchorElapsedNanos");
            }
            // ---- 位置/运动学
            if (!Double.isFinite(baseLat) || baseLat < MIN_LAT || baseLat > MAX_LAT) {
                throw invalidField("baseLat");
            }
            if (!Double.isFinite(baseLon) || baseLon < MIN_LON || baseLon > MAX_LON) {
                throw invalidField("baseLon");
            }
            if (!Double.isFinite(baseAltM) || baseAltM < MIN_ALT_M || baseAltM > MAX_ALT_M) {
                throw invalidField("baseAltM");
            }
            if (!Float.isFinite(speedMps) || speedMps < MIN_SPEED_MPS
                    || speedMps > MAX_SPEED_MPS) {
                throw invalidField("speedMps");
            }
            if (!Float.isFinite(bearingDeg) || bearingDeg < 0f || bearingDeg >= 360f) {
                throw invalidField("bearingDeg");
            }
            if (!Float.isFinite(baseAccuracyM) || !(baseAccuracyM > MIN_ACCURACY_M)
                    || baseAccuracyM > MAX_ACCURACY_M) {
                throw invalidField("baseAccuracyM");
            }
            if (!Double.isFinite(geoidUndulationM)
                    || geoidUndulationM < MIN_GEOID_M || geoidUndulationM > MAX_GEOID_M) {
                throw invalidField("geoidUndulationM");
            }
            // ---- LTE
            if (mcc < MIN_MCC || mcc > MAX_MCC
                    || String.format(Locale.US, "%03d", mcc).length() != 3) {
                throw invalidField("mcc");
            }
            if (mnc < MIN_MNC || mnc > MAX_MNC) {
                throw invalidField("mnc");
            }
            String mncStr = String.format(Locale.US, "%02d", mnc);
            if (mncStr.length() < 2 || mncStr.length() > 3) {
                throw invalidField("mnc");
            }
            if (tac < MIN_TAC || tac > MAX_TAC) {
                throw invalidField("tac");
            }
            if (ci < MIN_CI || ci > MAX_CI) {
                throw invalidField("ci");
            }
            if (pci < MIN_PCI || pci > MAX_PCI) {
                throw invalidField("pci");
            }
            if (earfcn < MIN_EARFCN || earfcn > MAX_EARFCN) {
                throw invalidField("earfcn");
            }
            if (rsrp < MIN_RSRP || rsrp > MAX_RSRP) {
                throw invalidField("rsrp");
            }
            // ---- Wi-Fi
            if (!isValidFault(faultMode)) {
                throw invalidField("faultMode");
            }
            if (wifiSsid == null || wifiBssid == null) {
                throw invalidField("wifiSsid");
            }
            checkSsid("wifiSsid", wifiSsid);
            if (!isValidBssid(wifiBssid)) {
                throw invalidBssid("wifiBssid");
            }
            if (!isValidWifiFreq(wifiFreqMhz)) {
                throw invalidField("wifiFreqMhz");
            }
            if (wifiRssi < MIN_WIFI_RSSI || wifiRssi > MAX_WIFI_RSSI) {
                throw invalidField("wifiRssi");
            }
            if (neighborSsid == null || neighborBssid == null
                    || neighborFreqMhz == null || neighborRssi == null) {
                throw invalidField("neighborSsid");
            }
            if (neighborSsid.length != neighborBssid.length
                    || neighborSsid.length != neighborFreqMhz.length
                    || neighborSsid.length != neighborRssi.length) {
                throw invalidField("neighborSsid");
            }
            if (neighborSsid.length < MIN_NEIGHBOR_APS
                    || neighborSsid.length > MAX_APS - 1) {
                throw invalidField("neighborSsid");
            }
            java.util.HashSet<String> bssids = new java.util.HashSet<>();
            if (!bssids.add(wifiBssid.toUpperCase(Locale.US))) {
                throw invalidBssid("wifiBssid");
            }
            for (int i = 0; i < neighborSsid.length; i++) {
                if (neighborSsid[i] == null || neighborBssid[i] == null) {
                    throw invalidField("neighborSsid[" + i + "]");
                }
                checkSsid("neighborSsid[" + i + "]", neighborSsid[i]);
                if (!isValidWifiFreq(neighborFreqMhz[i])) {
                    throw invalidField("neighborFreqMhz[" + i + "]");
                }
                if (neighborRssi[i] < MIN_WIFI_RSSI || neighborRssi[i] > MAX_WIFI_RSSI) {
                    throw invalidField("neighborRssi[" + i + "]");
                }
                if (!isValidBssid(neighborBssid[i])) {
                    throw invalidBssid("neighborBssid[" + i + "]");
                }
                if (!bssids.add(neighborBssid[i].toUpperCase(Locale.US))) {
                    throw invalidBssid("neighborBssid[" + i + "]");
                }
            }
        }

        private static void checkSsid(String field, String ssid) {
            // P5-ENG P1：严格 UTF-8 编码，拒绝未配对代理项等 malformed 输入。
            java.nio.charset.CharsetEncoder enc = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            byte[] encoded;
            try {
                java.nio.ByteBuffer bb = enc.encode(java.nio.CharBuffer.wrap(ssid));
                encoded = new byte[bb.remaining()];
                bb.get(encoded);
            } catch (java.nio.charset.CharacterCodingException e) {
                throw invalidSsid(field);
            }
            if (!Arrays.equals(encoded, ssid.getBytes(StandardCharsets.UTF_8))) {
                throw invalidSsid(field);
            }
            int len = encoded.length;
            if (len < MIN_SSID_BYTES || len > MAX_SSID_BYTES) {
                throw invalidSsid(field);
            }
        }
    }

    // ------------------------------------------------------------ 校验工具

    /** BSSID 必须是 6 组两位十六进制并以 ':' 分隔。 */
    public static boolean isValidBssid(String bssid) {
        if (bssid == null || !bssid.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) {
            return false;
        }
        int[] b = parseBssid(bssid);
        if (b == null) {
            return false;
        }
        boolean allZero = true;
        boolean allFf = true;
        for (int v : b) {
            if (v != 0) {
                allZero = false;
            }
            if (v != 0xff) {
                allFf = false;
            }
        }
        if (allZero || allFf) {
            return false;
        }
        // 组播位/本地管理位：单播要求 (b0 & 1) == 0。
        return (b[0] & 1) == 0;
    }

    public static int[] parseBssid(String bssid) {
        if (bssid == null || !bssid.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}")) {
            return null;
        }
        String[] parts = bssid.split(":");
        int[] out = new int[6];
        for (int i = 0; i < 6; i++) {
            out[i] = Integer.parseInt(parts[i], 16);
        }
        return out;
    }

    /**
     * 精确 IEEE 802.11 20 MHz 信道中心频率：
     * 2.4 GHz ch1..13 (2412+5*(ch-1)) 与 ch14=2484；
     * 5 GHz 5180..5320 / 5500..5720 / 5745..5885，步进 20；
     * 6 GHz 5935 与 5955+20*k (k=0..58, 5955..7115)。
     */
    public static boolean isValidWifiFreq(int mhz) {
        if (mhz == 2484) {
            return true;
        }
        if (mhz >= 2412 && mhz <= 2472 && (mhz - 2412) % 5 == 0) {
            return true;
        }
        if (mhz >= 5180 && mhz <= 5320 && (mhz - 5180) % 20 == 0) {
            return true;
        }
        if (mhz >= 5500 && mhz <= 5720 && (mhz - 5500) % 20 == 0) {
            return true;
        }
        if (mhz >= 5745 && mhz <= 5885 && (mhz - 5745) % 20 == 0) {
            return true;
        }
        if (mhz == 5935) {
            return true;
        }
        return mhz >= 5955 && mhz <= 7115 && (mhz - 5955) % 20 == 0;
    }

    // ------------------------------------------------------------ 工具

    private static boolean isKnownFault(String mode) {
        if (mode == null) {
            return false;
        }
        for (String m : FAULT_MODES) {
            if (m.equals(mode)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isValidFault(String mode) {
        return isKnownFault(mode);
    }

    public static float normalizeBearing(float deg) {
        float d = deg % 360f;
        if (d < 0) {
            d += 360f;
        }
        return d;
    }
}
