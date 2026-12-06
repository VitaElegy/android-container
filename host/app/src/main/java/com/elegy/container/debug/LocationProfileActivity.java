package com.elegy.container.debug;

import android.app.Activity;
import android.location.GnssStatus;
import android.location.Location;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.os.Bundle;
import android.os.SystemClock;
import android.telephony.CellIdentityLte;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.location.GeoMath;
import com.elegy.container.location.VirtualLocationEngine;
import com.elegy.container.location.VirtualLocationProfile;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 测试脚本配置 :hs 虚拟定位 profile 的 debug 入口（只在 probe/debug 变体注册）。
 *
 * <p>用法（不改变 DebugActivity 既有默认逻辑）：</p>
 * <pre>
 * adb shell am start -n com.elegy.container/.debug.LocationProfileActivity \
 *   --es action set --es profile_pkg com.elegy.guestapp --ez enabled true \
 *   --es fault_mode none --ef speed_mps 1.35 --ef bearing_deg 42.0
 * </pre>
 *
 * <p>P5-REG-1：onCreate 最开头先做内核可信启动源校验（仅 root/ADB shell），
 * BuildConfig.ENABLE_LOC_DEBUG_UI=false 的 release 变体根本不会声明本 Activity。</p>
 *
 * <p>P5-REG-5：action 白名单 + 全部类型化覆盖项严格校验；畸形数字/类型不符直接
 * 拒绝，未知 action 绝不默认当 set。自测按星座校验真实载波频点，任何断言失败
 * 立即输出失败状态。</p>
 */
public class LocationProfileActivity extends Activity {

    private static final String TAG = "Container";

    private static final Set<String> ACTIONS = new HashSet<>(
            java.util.Arrays.asList("set", "clear", "get", "selftest"));

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!HostControl.requireTrustedActivityIngress(this, "LocationProfileActivity")) {
            return;
        }
        Bundle in = getIntent() != null ? getIntent().getExtras() : null;
        // P5-PROBE P1：缺省 action 直接拒绝，绝不默认走写操作 set。
        String action = null;
        String pkg = "com.elegy.guestapp";
        String runId = "none";
        boolean ok = false;
        try {
            if (in == null || !in.containsKey("action")) {
                throw new IllegalArgumentException("action required");
            }
            Object rawAction = in.get("action");
            if (!(rawAction instanceof String)
                    || ((String) rawAction).isEmpty()) {
                throw new IllegalArgumentException("action must be non-empty String");
            }
            action = (String) rawAction;
            {
                if (in.containsKey("run_id")) {
                    Object rawRun = in.get("run_id");
                    if (!(rawRun instanceof String)) {
                        throw new IllegalArgumentException("run_id must be String, not null");
                    }
                    runId = (String) rawRun;
                }
                if (in.containsKey("profile_pkg")) {
                    Object rawPkg = in.get("profile_pkg");
                    if (!(rawPkg instanceof String)) {
                        throw new IllegalArgumentException("profile_pkg must be String, not null");
                    }
                    pkg = (String) rawPkg;
                }
            }
            if (pkg == null || pkg.isEmpty()) {
                throw new IllegalArgumentException("profile_pkg must not be empty");
            }
            // P5-PROBE P1-11：包名必须是合法 Android 包名（至少两段、字母开头、
            // 仅字母数字下划线），绝不放行任意串。
            if (!pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
                    || pkg.length() > 128) {
                throw new IllegalArgumentException("invalid profile_pkg");
            }
            // P5-PROBE P1-11：diagLog 若出现必须是 Boolean；字符串 "true"/"false"
            // 一律拒绝。本 Activity 不写诊断遥测，但类型契约必须严格。
            if (in.containsKey("diagLog") && !(in.get("diagLog") instanceof Boolean)) {
                throw new IllegalArgumentException("diagLog must be Boolean");
            }
            if (!runId.matches("[A-Za-z0-9_.-]{1,80}")) {
                throw new IllegalArgumentException("invalid run_id");
            }
            if (!ACTIONS.contains(action)) {
                throw new IllegalArgumentException("unknown action: " + action);
            }
            if ("selftest".equals(action)) {
                ok = runSelfTest();
                return;
            }
            if ("clear".equals(action)) {
                Bundle req = new Bundle();
                req.putString("pkg", pkg);
                Bundle out = HostControl.call(this,
                        RegistryProvider.M_CLEAR_LOCATION_PROFILE, req);
                // P5-PROBE P1-11：影响成功判定的回执字段必须显式类型化校验，
                // 缺失/错误类型直接拒绝，绝不用 fail-open 默认值。
                ok = requireBool(out, "ok");
                boolean existed = requireBool(out, "found");
                Log.i(TAG, "SMOKE LOCPROFILE clear pkg=" + pkg + " ok=" + ok
                        + " existed=" + existed
                        + " run_id=" + runId);
            } else if ("get".equals(action)) {
                Bundle req = new Bundle();
                req.putString("pkg", pkg);
                Bundle out = HostControl.call(this,
                        RegistryProvider.M_GET_LOCATION_PROFILE, req);
                boolean found = requireBool(out, "found");
                String desc = "none";
                if (found) {
                    VirtualLocationProfile p = VirtualLocationProfile.fromBundle(
                            out.getBundle("profile"));
                    desc = p.describeRedacted();
                }
                ok = requireBool(out, "ok");
                Log.i(TAG, "SMOKE LOCPROFILE get pkg=" + pkg + " ok=" + ok
                        + " found=" + found + " " + desc + " run_id=" + runId);
            } else {
                VirtualLocationProfile p = buildProfile(pkg, in);
                Bundle req = new Bundle();
                req.putString("pkg", pkg);
                req.putBundle("profile", p.toBundle());
                Bundle out = HostControl.call(this,
                        RegistryProvider.M_SET_LOCATION_PROFILE, req);
                ok = requireBool(out, "ok");
                Log.i(TAG, "SMOKE LOCPROFILE set pkg=" + pkg + " ok=" + ok
                        + " " + p.describeRedacted()
                        + " pushed=" + (out != null ? out.getInt("pushed") : -1));
            }
        } catch (Throwable t) {
            Log.e(TAG, "SMOKE LOCPROFILE fail action=" + action + " pkg=" + pkg
                    + " err=" + t.getClass().getSimpleName());
            ok = false;
        } finally {
            Log.i(TAG, "SMOKE LOCPROFILE STATUS action=" + action + " pkg=" + pkg
                    + " ok=" + ok);
            finish();
        }
    }

    // ------------------------------------------------------------ 引擎自检

    /**
     * 直接调用同源引擎（不经过 Binder），在真机上验证：
     * 运动学、4 provider 包络、GNSS 12 星与真实载波频点、5 类 NMEA 校验和与
     * h=H+N 等式、Cell/Wi-Fi 时间戳与字段完整性，以及 5 种 faultMode 的阴性反转。
     * 任何断言失败立即输出 FAIL 状态并停止。
     */
    /** P5-PROBE P1-11：回执布尔字段必须是显式 Boolean；缺失或错误类型即拒绝。 */
    private static boolean requireBool(Bundle b, String key) {
        if (b == null) {
            throw new IllegalArgumentException("receipt missing: " + key);
        }
        Object v = b.get(key);
        if (!(v instanceof Boolean)) {
            throw new IllegalArgumentException("receipt " + key + " must be Boolean");
        }
        return (Boolean) v;
    }

    private boolean runSelfTest() {
        HiddenApi.ensureExempt();
        long anchor = SystemClock.elapsedRealtimeNanos() - 2_000_000_000L;
        VirtualLocationProfile p = VirtualLocationProfile
                .mountainViewPreset("com.elegy.selftest")
                .anchorElapsedNanos(anchor)
                .anchorWallMs(System.currentTimeMillis() - 2000L)
                .build();
        VirtualLocationEngine e = new VirtualLocationEngine(p);
        long t0 = anchor + 2_000_000_000L;
        int failed = 0;

        // ---- 1) 运动学：速度/航向与真实位移一致
        Location g1 = e.location("gps", t0);
        Location g2 = e.location("gps", t0 + 1_000_000_000L);
        float dist = g1.distanceTo(g2);
        float implied = dist;   // 1 秒
        boolean moveOk = g1.getSpeed() > 0f && g2.getSpeed() > 0f
                && Math.abs(implied - g1.getSpeed()) <= 0.6f;
        failed += check("kinematics", moveOk, "dist=" + dist + " speed="
                + g1.getSpeed() + " bearing=" + g1.getBearing()
                + " alt=" + g1.getAltitude());

        // ---- 2) 四 provider 同源不同比特
        Location pf = e.location("fused", t0);
        Location pn = e.location("network", t0);
        Location pp = e.location("passive", t0);
        boolean providersOk = g1.getElapsedRealtimeNanos() == pf.getElapsedRealtimeNanos()
                && pn.getElapsedRealtimeNanos() == g1.getElapsedRealtimeNanos()
                && g1.getAccuracy() > 0f && pf.getAccuracy() > 0f
                && pn.getAccuracy() >= 12f
                && (g1.getLatitude() != pf.getLatitude()
                || g1.getLongitude() != pf.getLongitude())
                && g1.distanceTo(pn) < 60f;
        failed += check("providers", providersOk, "gpsToFused=" + g1.distanceTo(pf)
                + " gpsToNet=" + g1.distanceTo(pn)
                + " gpsToPassive=" + g1.distanceTo(pp) + " netAcc=" + pn.getAccuracy());

        // ---- 3) GNSS 12 星 + 按星座校验真实载波频点
        GnssStatus st = e.gnssStatus(t0);
        int used = 0;
        int carrierChecked = 0;
        boolean carrierOk = true;
        String carrierBad = "none";
        // P5-PROBE P1-14：卫星键 (constellation, svid) 必须唯一，且三个星座全在。
        Set<Integer> satKeys = new HashSet<>();
        Set<Integer> constellationsSeen = new HashSet<>();
        boolean satelliteKeyOk = true;
        for (int i = 0; i < st.getSatelliteCount(); i++) {
            if (st.usedInFix(i)) {
                used++;
            }
            int constellation = st.getConstellationType(i);
            constellationsSeen.add(constellation);
            if (!satKeys.add(constellation * 1000 + st.getSvid(i))) {
                satelliteKeyOk = false;
            }
            if (!st.hasCarrierFrequencyHz(i)) {
                carrierOk = false;
                carrierBad = "noCarrier c=" + constellation + " svid=" + st.getSvid(i);
                break;
            }
            float f = st.getCarrierFrequencyHz(i);
            float expected = Float.NaN;
            switch (constellation) {
                case GnssStatus.CONSTELLATION_GPS:
                    expected = VirtualLocationEngine.GPS_CARRIER_FREQUENCY_HZ;
                    break;
                case GnssStatus.CONSTELLATION_BEIDOU:
                    expected = VirtualLocationEngine.BEIDOU_B1I_CARRIER_FREQUENCY_HZ;
                    break;
                case GnssStatus.CONSTELLATION_GLONASS: {
                    // FDMA：先验有限性，再从载频反推频点并按 G1 栅格复算。
                    if (!Float.isFinite(f)) {
                        carrierOk = false;
                        carrierBad = "fcn_finite c=" + constellation;
                        break;
                    }
                    int fcn = Math.round((f - VirtualLocationEngine.GLONASS_L1_BASE_FREQUENCY_HZ)
                            / VirtualLocationEngine.GLONASS_CHANNEL_STEP_HZ);
                    if (fcn < -7 || fcn > 6) {
                        carrierOk = false;
                        carrierBad = "fcn_range c=" + constellation + " fcn=" + fcn;
                        break;
                    }
                    expected = VirtualLocationEngine.GLONASS_L1_BASE_FREQUENCY_HZ
                            + fcn * VirtualLocationEngine.GLONASS_CHANNEL_STEP_HZ;
                    break;
                }
                default:
                    expected = Float.NaN;
                    break;
            }
            if (!Float.isFinite(expected) || Math.abs(f - expected) > 1f) {
                carrierOk = false;
                carrierBad = "c=" + constellation + " svid=" + st.getSvid(i)
                        + " f=" + f + " expect=" + expected;
                break;
            }
            carrierChecked++;
        }
        final boolean allConstellations = constellationsSeen.contains(
                GnssStatus.CONSTELLATION_GPS)
                && constellationsSeen.contains(GnssStatus.CONSTELLATION_BEIDOU)
                && constellationsSeen.contains(GnssStatus.CONSTELLATION_GLONASS);
        boolean gnssOk = st.getSatelliteCount() == 12 && used == 8
                && carrierOk && carrierChecked == 12
                && satelliteKeyOk && allConstellations
                && constellationsSeen.size() == 3;
        failed += check("gnss", gnssOk, "count=" + st.getSatelliteCount()
                + " used=" + used + " carrierChecked=" + carrierChecked
                + " uniqueKeys=" + satelliteKeyOk
                + " constellations=" + constellationsSeen.size()
                + (carrierOk ? "" : " bad=" + carrierBad));

        // ---- 4) NMEA：5 类语句 + 校验和 + h = H + N
        List<String> nmea = e.nmea(t0);
        int gga = 0, rmc = 0, gsa = 0, gsv = 0, vtg = 0, badCs = 0;
        boolean ggaShapeOk = true;
        double ggaMsl = Double.NaN;
        double ggaGeoid = Double.NaN;
        double rmcCourse = Double.NaN;
        double vtgCourse = Double.NaN;
        for (String line : nmea) {
            String body = GeoMath.bodyOf(line);
            if (body == null || GeoMath.declaredChecksum(line) != GeoMath.xorChecksum(body)) {
                badCs++;
            }
            String[] f = body != null ? body.split(",", -1) : new String[0];
            if (line.startsWith("$GPGGA")) {
                gga++;
                if (f.length != 15 || !"M".equals(f[10]) || !"M".equals(f[12])
                        || parseIntSafe(f[6]) < 1) {
                    ggaShapeOk = false;
                }
                if (f.length > 11) {
                    ggaMsl = parseDouble(f[9]);
                    ggaGeoid = parseDouble(f[11]);
                }
            } else if (line.startsWith("$GPRMC")) {
                rmc++;
                if (f.length > 8) {
                    rmcCourse = parseDouble(f[8]);
                }
            } else if (line.startsWith("$GPGSA")) {
                gsa++;
            } else if (line.startsWith("$GPGSV")) {
                gsv++;
            } else if (line.startsWith("$GPVTG")) {
                vtg++;
                if (f.length > 1) {
                    vtgCourse = parseDouble(f[1]);
                }
            }
        }
        // P5-PROBE P1-14：GSA 必须恰好一条（单次定位解），绝不放行重复/拆分。
        boolean nmeaTypesOk = gga == 1 && rmc == 1 && gsa == 1 && gsv >= 1 && vtg == 1
                && badCs == 0 && ggaShapeOk;
        double hEll = ggaMsl + ggaGeoid;
        boolean geoidOk = Double.isFinite(hEll)
                && Math.abs(hEll - g1.getAltitude()) < 1e-6;
        boolean bearingOk = Double.isFinite(rmcCourse) && Double.isFinite(vtgCourse)
                && rmcCourse >= 0.0 && rmcCourse < 360.0
                && vtgCourse >= 0.0 && vtgCourse < 360.0;
        failed += check("nmea", nmeaTypesOk && geoidOk && bearingOk,
                "lines=" + nmea.size() + " gga=" + gga + " rmc=" + rmc + " gsa=" + gsa
                        + " gsv=" + gsv + " vtg=" + vtg + " badCs=" + badCs
                        + " H=" + ggaMsl + " N=" + ggaGeoid
                        + " h=" + g1.getAltitude() + " dh=" + (hEll - g1.getAltitude())
                        + " rmcCourse=" + rmcCourse + " vtgCourse=" + vtgCourse);

        // ---- 5) CellInfo：PLMN/TAC/CI/PCI/EARFCN/RSRP/时间戳全部写入
        CellInfo ci = e.cellInfo(t0);
        boolean cellOk = false;
        String cellDesc = "null";
        if (ci instanceof CellInfoLte) {
            CellInfoLte lte = (CellInfoLte) ci;
            CellIdentityLte id = lte.getCellIdentity();
            cellOk = id != null && id.getMcc() == p.mcc() && id.getMnc() == p.mnc()
                    && id.getTac() == p.tac() && id.getCi() == p.ci()
                    && id.getPci() == p.pci() && id.getEarfcn() == p.earfcn()
                    && lte.getCellSignalStrength().getRsrp() == p.rsrp()
                    && lte.getTimeStamp() == t0;
            cellDesc = "mcc=" + id.getMcc() + " mnc=" + id.getMnc()
                    + " tac=" + id.getTac() + " ci=" + id.getCi()
                    + " pci=" + id.getPci() + " earfcn=" + id.getEarfcn()
                    + " rsrp=" + lte.getCellSignalStrength().getRsrp()
                    + " ts=" + lte.getTimeStamp();
        }
        failed += check("cell", cellOk, cellDesc);

        // ---- 6) Wi-Fi：SSID 不带引号、wifiSsid 必填、全字段完整且时间戳对齐
        WifiInfo wi = e.wifiInfo(t0);
        List<ScanResult> scans = e.scanResults(t0);
        // P5-ENG P1：SSID 已由引擎按原始 UTF-8 字节校验；这里不再对平台显示串
        // 做首尾引号剥离，避免把 SSID 自身合法的引号误删。
        boolean wifiOk = wi != null
                && p.wifiBssid().equals(wi.getBSSID())
                && scans != null && scans.size() == 1 + p.neighborCount();
        String wifiDesc = "ssid=" + (wi != null ? wi.getSSID() : null)
                + " aps=" + (scans != null ? scans.size() : -1);
        if (wifiOk) {
            Set<String> seen = new HashSet<>();
            for (ScanResult sr : scans) {
                if (sr == null || sr.SSID == null
                        || sr.capabilities == null
                        || !VirtualLocationProfile.isValidBssid(sr.BSSID)
                        || sr.timestamp != t0 / 1000L
                        || !seen.add(sr.BSSID.toUpperCase(Locale.US))) {
                    wifiOk = false;
                    wifiDesc = "invalid scanResult " + (sr != null ? sr.BSSID : "null");
                    break;
                }
            }
        }
        failed += check("wifi", wifiOk, wifiDesc);

        // ---- 7) 阴性反证：5 种 faultMode 必须让对应断言反转
        VirtualLocationProfile mock = faultProfile(p, VirtualLocationProfile.FAULT_MOCK_FLAG);
        Location ml = new VirtualLocationEngine(mock).location("gps", t0);
        failed += check("fault_mock", ml.isMock(), "isMock=" + ml.isMock());

        VirtualLocationProfile div = faultProfile(p,
                VirtualLocationProfile.FAULT_DIVERGENT_PROVIDER);
        VirtualLocationEngine de = new VirtualLocationEngine(div);
        double netDiv = de.location("gps", t0).distanceTo(de.location("network", t0));
        failed += check("fault_diverge", netDiv > 40_000.0,
                "gpsToNetMeters=" + netDiv);

        VirtualLocationProfile jump = faultProfile(p, VirtualLocationProfile.FAULT_JUMP);
        VirtualLocationEngine je = new VirtualLocationEngine(jump);
        Location j1 = je.locationForPush("gps", t0, 1L);
        Location j2 = je.locationForPush("gps", t0 + 1_000_000_000L, 2L);
        failed += check("fault_jump", j1.distanceTo(j2) > 5_000f,
                "dist=" + j1.distanceTo(j2));

        VirtualLocationProfile bad = faultProfile(p,
                VirtualLocationProfile.FAULT_BAD_NMEA_CHECKSUM);
        String first = new VirtualLocationEngine(bad).nmea(t0).get(0);
        String badBody = GeoMath.bodyOf(first);
        int declared = GeoMath.declaredChecksum(first);
        int actual = badBody != null ? GeoMath.xorChecksum(badBody) : -1;
        failed += check("fault_bad_checksum", declared != actual,
                "declared=" + declared + " actual=" + actual);

        VirtualLocationProfile mm = faultProfile(p,
                VirtualLocationProfile.FAULT_GNSS_CELL_MISMATCH);
        VirtualLocationEngine me = new VirtualLocationEngine(mm);
        CellInfo mmCell = me.cellInfo(t0);
        String mmMcc = "null";
        String mmMnc = "null";
        if (mmCell instanceof CellInfoLte) {
            CellIdentityLte mmId = ((CellInfoLte) mmCell).getCellIdentity();
            mmMcc = String.valueOf(mmId.getMcc());
            mmMnc = String.valueOf(mmId.getMnc());
        }
        WifiInfo mmWifi = me.wifiInfo(t0);
        // P5-PROBE P1-14：GNSS 三星座必须做星座内 SVID 平移，且星数/usedInFix/
        // CN0/仰角/方位角/载频保持不变（只换号，不动物理量）。
        GnssStatus mst = me.gnssStatus(t0);
        boolean shiftOk = mst.getSatelliteCount() == st.getSatelliteCount();
        Set<Integer> shiftConstellations = new HashSet<>();
        // P5-PROBE P1-14：逐星座断言“精确模偏移后的 SVID”，并要求平移结果在
        // 星座内唯一；只断言“变号了”不足以证明注入契约。
        java.util.Map<Integer, Set<Integer>> shiftedSvid = new java.util.HashMap<>();
        for (int i = 0; shiftOk && i < st.getSatelliteCount(); i++) {
            final int baseC = st.getConstellationType(i);
            final int mmC = mst.getConstellationType(i);
            final int baseSvid = st.getSvid(i);
            final int mmSvid = mst.getSvid(i);
            final int modulus = gnssShiftModulus(baseC);
            final int offset = gnssShiftOffset(baseC);
            final int expectedSvid = modulus > 0
                    ? ((baseSvid + offset - 1) % modulus) + 1 : baseSvid;
            if (mmC != baseC
                    || mst.usedInFix(i) != st.usedInFix(i)
                    || Math.abs(mst.getCn0DbHz(i) - st.getCn0DbHz(i)) > 1e-4f
                    || Math.abs(mst.getElevationDegrees(i)
                    - st.getElevationDegrees(i)) > 1e-4f
                    || Math.abs(mst.getAzimuthDegrees(i)
                    - st.getAzimuthDegrees(i)) > 1e-4f
                    || Math.abs(mst.getCarrierFrequencyHz(i)
                    - st.getCarrierFrequencyHz(i)) > 1f
                    || mmSvid != expectedSvid) {
                shiftOk = false;
                break;
            }
            Set<Integer> seen = shiftedSvid.get(baseC);
            if (seen == null) {
                seen = new HashSet<>();
                shiftedSvid.put(baseC, seen);
            }
            if (!seen.add(mmSvid)) {
                // 平移后 SVID 重复：契约要求星座内唯一。
                shiftOk = false;
                break;
            }
            shiftConstellations.add(mmC);
        }
        final boolean shiftConstOk = shiftConstellations.contains(
                GnssStatus.CONSTELLATION_GPS)
                && shiftConstellations.contains(GnssStatus.CONSTELLATION_BEIDOU)
                && shiftConstellations.contains(GnssStatus.CONSTELLATION_GLONASS);
        final boolean mmWifiOk = mmWifi != null
                && mmWifi.getBSSID() != null
                && mmWifi.getSSID() != null
                && !mmWifi.getSSID().contains("unknown")
                && !p.wifiBssid().equals(mmWifi.getBSSID())
                && !p.wifiSsid().equals(mmWifi.getSSID());
        boolean mismatchOk = "999".equals(mmMcc) && "99".equals(mmMnc)
                && mmWifiOk && shiftOk && shiftConstOk;
        failed += check("fault_mismatch", mismatchOk, "cellMcc=" + mmMcc
                + " cellMnc=" + mmMnc + " gnssShift=" + shiftOk
                + " shiftConstellations=" + shiftConstellations.size()
                + " wifiChanged=" + mmWifiOk);

        if (failed > 0) {
            Log.e(TAG, "SMOKE LOC_SELFTEST FAIL failed=" + failed
                    + " sdk=" + android.os.Build.VERSION.SDK_INT);
            return false;
        }
        Log.i(TAG, "SMOKE LOC_SELFTEST done failed=0 sdk="
                + android.os.Build.VERSION.SDK_INT);
        return true;
    }

    /** 与 VirtualLocationEngine.mismatchSvid 完全一致的星座内模偏移量。 */
    private static int gnssShiftOffset(int constellation) {
        switch (constellation) {
            case GnssStatus.CONSTELLATION_GPS:
                return 7;
            case GnssStatus.CONSTELLATION_BEIDOU:
                return 10;
            case GnssStatus.CONSTELLATION_GLONASS:
                return 5;
            default:
                return 0;
        }
    }

    /** 与 VirtualLocationEngine.mismatchSvid 完全一致的星座内模数。 */
    private static int gnssShiftModulus(int constellation) {
        switch (constellation) {
            case GnssStatus.CONSTELLATION_GPS:
                return 32;
            case GnssStatus.CONSTELLATION_BEIDOU:
                return 63;
            case GnssStatus.CONSTELLATION_GLONASS:
                return 24;
            default:
                return 0;
        }
    }

    private static int check(String name, boolean ok, String detail) {
        // 共享 logd 只留判定；坐标/基站/BSSID 等原始测量值绝不落 logcat。
        if (ok) {
            Log.i(TAG, "SMOKE LOC_SELFTEST_CHECK name=" + name + " PASS");
            return 0;
        }
        Log.e(TAG, "SMOKE LOC_SELFTEST_CHECK name=" + name + " FAIL");
        return 1;
    }

    private static int parseIntSafe(String s) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return Integer.MIN_VALUE;
        }
    }

    private static double parseDouble(String s) {
        try {
            return Double.parseDouble(s);
        } catch (Throwable t) {
            return Double.NaN;
        }
    }

    private static VirtualLocationProfile faultProfile(VirtualLocationProfile base, String fault) {
        return new VirtualLocationProfile.Builder(base.pkg())
                .enabled(true)
                .anchorWallMs(base.anchorWallMs())
                .anchorElapsedNanos(base.anchorElapsedNanos())
                .base(base.baseLat(), base.baseLon(), base.baseAltM())
                .speedMps(base.speedMps())
                .bearingDeg(base.bearingDeg())
                .baseAccuracyM(base.baseAccuracyM())
                .seed(base.seed())
                .cell(base.mcc(), base.mnc(), base.tac(), base.ci(), base.pci(), base.rsrp())
                .earfcn(base.earfcn())
                .geoidUndulationM(base.geoidUndulationM())
                .wifi(base.wifiSsid(), base.wifiBssid(), base.wifiFreqMhz(), base.wifiRssi())
                .neighbors(
                        new String[]{base.neighborSsid(0), base.neighborSsid(1)},
                        new String[]{base.neighborBssid(0), base.neighborBssid(1)},
                        new int[]{base.neighborFreqMhz(0), base.neighborFreqMhz(1)},
                        new int[]{base.neighborRssi(0), base.neighborRssi(1)})
                .faultMode(fault)
                .build();
    }

    // ------------------------------------------------------------ 严格配置解析

    /**
     * 以 Mountain View 预置为基线，按 action=set 的显式覆盖项构造 profile。
     * 每个键先校验运行时类型；畸形数字/类型不符直接抛 IllegalArgumentException。
     */
    private VirtualLocationProfile buildProfile(String pkg, Bundle in) {
        Bundle merged = VirtualLocationProfile.mountainViewPreset(pkg).build().toBundle();
        if (in != null) {
            // P5-ENG-2：两个时钟锚点必须成对显式提供，绝不单边用默认值补齐。
            boolean hasWall = in.containsKey("anchor_wall_ms");
            boolean hasElapsed = in.containsKey("anchor_elapsed_nanos");
            if (hasWall != hasElapsed) {
                throw new IllegalArgumentException(
                        "anchor_wall_ms and anchor_elapsed_nanos must be provided together");
            }
            overrideString(in, merged, "fault_mode", "faultMode");
            overrideString(in, merged, "wifi_ssid", "wifiSsid");
            overrideString(in, merged, "wifi_bssid", "wifiBssid");
            overrideBool(in, merged, "enabled", "enabled");
            overrideDouble(in, merged, "base_lat", "baseLat");
            overrideDouble(in, merged, "base_lon", "baseLon");
            overrideDouble(in, merged, "base_alt_m", "baseAltM");
            overrideFloat(in, merged, "speed_mps", "speedMps",
                    VirtualLocationProfile.MIN_SPEED_MPS,
                    VirtualLocationProfile.MAX_SPEED_MPS);
            overrideFloat(in, merged, "bearing_deg", "bearingDeg", 0.0,
                    Math.nextDown(360.0));
            overrideFloat(in, merged, "accuracy_m", "baseAccuracyM",
                    Math.nextUp((double) VirtualLocationProfile.MIN_ACCURACY_M),
                    VirtualLocationProfile.MAX_ACCURACY_M);
            overrideLong(in, merged, "seed", "seed");
            if (hasWall) {
                overrideLong(in, merged, "anchor_wall_ms", "anchorWallMs");
                overrideLong(in, merged, "anchor_elapsed_nanos", "anchorElapsedNanos");
            }
            overrideInt(in, merged, "mcc", "mcc");
            overrideInt(in, merged, "mnc", "mnc");
            overrideInt(in, merged, "tac", "tac");
            overrideInt(in, merged, "ci", "ci");
            overrideInt(in, merged, "pci", "pci");
            overrideInt(in, merged, "rsrp", "rsrp");
            overrideInt(in, merged, "earfcn", "earfcn");
            overrideDouble(in, merged, "geoid_undulation_m", "geoidUndulationM");
            overrideInt(in, merged, "wifi_freq_mhz", "wifiFreqMhz");
            overrideInt(in, merged, "wifi_rssi", "wifiRssi");
            String[] nSsid = optStringArray(in, "neighbor_ssid");
            String[] nBssid = optStringArray(in, "neighbor_bssid");
            int[] nFreq = optIntArray(in, "neighbor_freq_mhz");
            int[] nRssi = optIntArray(in, "neighbor_rssi");
            boolean any = in.containsKey("neighbor_ssid") || in.containsKey("neighbor_bssid")
                    || in.containsKey("neighbor_freq_mhz")
                    || in.containsKey("neighbor_rssi");
            if (any) {
                if (nSsid == null || nBssid == null || nFreq == null || nRssi == null) {
                    throw new IllegalArgumentException(
                            "neighbor_* must be provided as a complete group");
                }
                merged.putStringArray("neighborSsid", nSsid);
                merged.putStringArray("neighborBssid", nBssid);
                merged.putIntArray("neighborFreqMhz", nFreq);
                merged.putIntArray("neighborRssi", nRssi);
            }
        }
        // P5-ENG-1：移动配置（speed>0）绝不允许未来 elapsed 锚点；位置冻结与
        // 非零速度的矛盾必须在构造阶段直接拒绝。
        Object speedObj = merged.get("speedMps");
        double speed = speedObj instanceof Number ? ((Number) speedObj).doubleValue() : 0.0;
        if (speed > 0.0 && merged.getLong("anchorElapsedNanos", Long.MIN_VALUE)
                > SystemClock.elapsedRealtimeNanos()) {
            throw new IllegalArgumentException("ERR_INVALID_ANCHOR:baseElapsedNanos");
        }
        return VirtualLocationProfile.fromBundle(merged);
    }

    private static String[] optStringArray(Bundle in, String key) {
        if (!in.containsKey(key)) {
            return null;
        }
        Object v = in.get(key);
        if (v == null) {
            throw new IllegalArgumentException("extra " + key + " is explicitly null");
        }
        if (!(v instanceof String[])) {
            throw new IllegalArgumentException("extra " + key + " must be String[]");
        }
        return (String[]) v;
    }

    private static int[] optIntArray(Bundle in, String key) {
        if (!in.containsKey(key)) {
            return null;
        }
        Object v = in.get(key);
        if (v == null) {
            throw new IllegalArgumentException("extra " + key + " is explicitly null");
        }
        if (!(v instanceof int[])) {
            throw new IllegalArgumentException("extra " + key + " must be int[]");
        }
        return (int[]) v;
    }

    private static void overrideString(Bundle in, Bundle out, String from, String to) {
        if (!in.containsKey(from)) {
            return;
        }
        Object v = in.get(from);
        if (v == null) {
            throw new IllegalArgumentException("extra " + from + " is explicitly null");
        }
        if (!(v instanceof String)) {
            throw new IllegalArgumentException("extra " + from + " must be String");
        }
        out.putString(to, (String) v);
    }

    private static void overrideBool(Bundle in, Bundle out, String from, String to) {
        if (!in.containsKey(from)) {
            return;
        }
        Object v = in.get(from);
        if (v == null) {
            throw new IllegalArgumentException("extra " + from + " is explicitly null");
        }
        if (v instanceof Boolean) {
            out.putBoolean(to, (Boolean) v);
            return;
        }
        if (v instanceof String) {
            String s = (String) v;
            if ("true".equals(s)) {
                out.putBoolean(to, true);
                return;
            }
            if ("false".equals(s)) {
                out.putBoolean(to, false);
                return;
            }
        }
        throw new IllegalArgumentException("extra " + from + " must be Boolean");
    }

    private static void overrideInt(Bundle in, Bundle out, String from, String to) {
        if (!in.containsKey(from)) {
            return;
        }
        out.putInt(to, toInt(in, from));
    }

    private static void overrideLong(Bundle in, Bundle out, String from, String to) {
        if (!in.containsKey(from)) {
            return;
        }
        out.putLong(to, toLong(in, from));
    }

    private static void overrideFloat(Bundle in, Bundle out, String from, String to,
                                      double lo, double hi) {
        if (!in.containsKey(from)) {
            return;
        }
        // P5-ENG-1：范围判定在 double 上完成，最后才窄化为 float。
        double d = toDouble(in, from);
        if (!(d >= lo && d <= hi)) {
            throw new IllegalArgumentException("extra " + from
                    + " out of range: " + d + " not in [" + lo + "," + hi + "]");
        }
        float f = (float) d;
        if (!Float.isFinite(f)) {
            throw new IllegalArgumentException("extra " + from + " not finite: " + d);
        }
        out.putFloat(to, f);
    }

    private static void overrideDouble(Bundle in, Bundle out, String from, String to) {
        if (!in.containsKey(from)) {
            return;
        }
        out.putDouble(to, toDouble(in, from));
    }

    private static double toDouble(Bundle in, String key) {
        Object v = in.get(key);
        if (v == null) {
            throw new IllegalArgumentException("extra " + key + " is null");
        }
        double d;
        if (v instanceof Number) {
            d = ((Number) v).doubleValue();
        } else if (v instanceof String) {
            String text = (String) v;
            if (!text.matches("^[+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"
                    + "(?:[eE][+-]?[0-9]+)?$")) {
                throw new IllegalArgumentException("extra " + key
                        + " is not an ASCII decimal: " + v);
            }
            try {
                d = Double.parseDouble(text);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("extra " + key
                        + " is not a number: " + v);
            }
        } else {
            throw new IllegalArgumentException("extra " + key
                    + " has invalid type: " + v.getClass().getName());
        }
        if (!Double.isFinite(d)) {
            throw new IllegalArgumentException("extra " + key + " not finite: " + d);
        }
        return d;
    }

    private static long toLong(Bundle in, String key) {
        Object v = in.get(key);
        if (v == null) {
            throw new IllegalArgumentException("extra " + key + " is null");
        }
        if (v instanceof Integer || v instanceof Long || v instanceof Short
                || v instanceof Byte) {
            return ((Number) v).longValue();
        }
        if (v instanceof String) {
            String text = (String) v;
            if (!text.matches("^-?[0-9]+$")) {
                throw new IllegalArgumentException("extra " + key
                        + " is not an ASCII integer: " + v);
            }
            try {
                return Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("extra " + key
                        + " is not an integer: " + v);
            }
        }
        throw new IllegalArgumentException("extra " + key
                + " has invalid type: " + v.getClass().getName());
    }

    private static int toInt(Bundle in, String key) {
        long v = toLong(in, key);
        if (v < Integer.MIN_VALUE || v > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("extra " + key + " out of int range: " + v);
        }
        return (int) v;
    }
}
