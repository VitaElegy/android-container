package com.elegy.container.debug;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.location.Criteria;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.location.OnNmeaMessageListener;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Looper;
import android.os.SystemClock;
import android.telephony.CellIdentityLte;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.CellSignalStrengthLte;
import android.telephony.TelephonyManager;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.location.GeoMath;
import com.elegy.container.location.LocationBinderProxy;
import com.elegy.container.location.LocationProfileStore;
import com.elegy.container.location.VirtualLocationProfile;
import com.elegy.container.location.WirelessBinderProxy;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 独立 :locprobe 进程内的 Binder 代理自检。绝不装载客体、不修改主进程状态。
 *
 * <p>构造一个最小 GuestRuntime（package=com.elegy.locprobe），安装
 * LocationBinderProxy / WirelessBinderProxy 后，用真实 framework API
 * （LocationManager / WifiManager / TelephonyManager）走完整 Binder 代理链，
 * 验证 getLastLocation、getCurrentLocation、registerLocationListener、
 * GenSS 状态/NMEA 回调、getAllCellInfo、getConnectionInfo、getScanResults，
 * 以及 unregister 后推送线程被清理。</p>
 */
public class LocationProxyProbeActivity extends Activity {

    private static final String TAG = "Container";
    private static final String PROBE_PKG = "com.elegy.locprobe";

    private String mRunId = "unknown";
    private boolean mDiag;
    private boolean mDiagOk = true;
    /** P5-PROBE P1-11：registry 各模式的预期布尔值（拒绝/空读）是否全部成立。 */
    private boolean mRegistryExpectationsOk = true;

    private final CountDownLatch mCurrent = new CountDownLatch(1);
    private final CountDownLatch mGnss = new CountDownLatch(1);
    private final AtomicInteger mLocationPushes = new AtomicInteger();
    private final AtomicInteger mGnssPushes = new AtomicInteger();
    private final AtomicInteger mGnssStarts = new AtomicInteger();
    private final AtomicInteger mNmeaPushes = new AtomicInteger();
    private final List<String> mNmeaLines = new ArrayList<>();
    private volatile Location mCurrentFix;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!HostControl.requireTrustedActivityIngress(this, "LocationProxyProbeActivity")) {
            return;
        }
        new Thread(this::run, "loc-proxy-probe").start();
    }

    private void run() {
        LocationManager lm = null;
        LocationListener listener = null;
        GnssStatus.Callback gnss = null;
        OnNmeaMessageListener nmea = null;
        CancellationSignal firstCurrent = new CancellationSignal();
        boolean locRegistered = false;
        boolean gnssRegistered = false;
        boolean nmeaRegistered = false;
        boolean lifecycleOk = true;
        boolean currentOk = false;
        boolean gnssOk = false;
        boolean listenerOk = false;
        boolean disabled = false;
        boolean noException = true;
        int beforeRemove = 0;
        int afterRemove = 0;
        int gnssAfterUnreg = 0;
        int nmeaAfterUnreg = 0;
        try {
            HiddenApi.ensureExempt();
            // P5-PROBE P1-11：mode(action) 只接受白名单值，且必须与 disabled 精确一致；
            // 绝不接受任意字符串或缺省值（缺省会让停用/启用语义被静默猜测）。
            String action = getIntent() != null
                    ? getIntent().getStringExtra("action") : null;
            if (action == null || action.isEmpty()) {
                throw new IllegalArgumentException("action required");
            }
            // 白名单：disabled（停用态）/ lifecycle（启用态生命周期自测）/ enabled。
            if (!"enabled".equals(action) && !"disabled".equals(action)
                    && !"lifecycle".equals(action)) {
                throw new IllegalArgumentException("unknown action");
            }
            // P5-PROBE P1-11：disabled 是影响成功判定的入口参数，必须是显式 Boolean；
            // 缺失/字符串/数字一律在入口拒绝，绝不 fail-open 成 false。
            Bundle rawExtras = getIntent() != null ? getIntent().getExtras() : null;
            if (rawExtras == null || !rawExtras.containsKey("disabled")
                    || !(rawExtras.get("disabled") instanceof Boolean)) {
                throw new IllegalArgumentException("disabled must be Boolean");
            }
            boolean disabledFlag = (Boolean) rawExtras.get("disabled");
            if ("disabled".equals(action) != disabledFlag) {
                throw new IllegalArgumentException("action/disabled mismatch");
            }
            disabled = disabledFlag;
            boolean hasRunExtra = getIntent() != null
                    && getIntent().hasExtra("run_id");
            String wantRun = getIntent() != null
                    ? getIntent().getStringExtra("run_id") : null;
            if (hasRunExtra) {
                if (wantRun == null || !wantRun.matches("[A-Za-z0-9_.-]{1,80}")) {
                    throw new IllegalArgumentException("invalid run_id");
                }
                mRunId = wantRun;
            } else {
                mRunId = Long.toHexString(System.currentTimeMillis())
                        + Integer.toHexString(new java.util.Random().nextInt(0x10000));
            }
            // P5-PROBE-1：diagLog 必须是显式 Boolean，绝不默认/强制 true。
            Bundle extras = getIntent() != null ? getIntent().getExtras() : null;
            mDiag = strictBool(extras, "diagLog", false);
            Log.i(TAG, "SMOKE LOC_PROXY start run_id=" + mRunId
                    + " pid=" + android.os.Process.myPid()
                    + " disabled=" + disabled + " diag=" + mDiag);
            VirtualLocationProfile profile = disabled ? null : buildProfile();
            ContentResolver cr = getContentResolver();

            // :locprobe 是宿主自检进程，不在槽位表中：配置只来自本进程 seed。
            ApplicationInfo ai = new ApplicationInfo();
            ai.packageName = PROBE_PKG;
            GuestRuntime rt = new GuestRuntime("com.elegy.container", null, 0, 1,
                    ai, null, null, null, null, this, null);
            rt.localProfileOnly = true;

            if (!disabled) {
                Bundle req = new Bundle();
                req.putString("pkg", PROBE_PKG);
                req.putBundle("profile", profile.toBundle());
                Bundle set = cr.call(RegistryProvider.URI,
                        RegistryProvider.M_SET_LOCATION_PROFILE, null, req);
                Bundle getReq = new Bundle();
                getReq.putString("pkg", PROBE_PKG);
                Bundle got = cr.call(RegistryProvider.URI,
                        RegistryProvider.M_GET_LOCATION_PROFILE, null, getReq);
                // P5-PROBE P1-11：ok/found/enabled 必须是显式 Boolean；缺失或错型
                // 一律判回执畸形，绝不把“缺失”默认成成功或拒绝证据。拒绝还必须
                // 匹配本 op 的精确 reason，才允许输出 setDenied=true。
                final Boolean setOk = strictBoolOrNull(set, "ok");
                final Boolean gotOk = strictBoolOrNull(got, "ok");
                final Boolean found = strictBoolOrNull(got, "found");
                final Boolean enabledFlag = strictBoolOrNull(got, "enabled");
                final boolean deniedReasonOk = deniedReasonMatches(set,
                        "setLocationProfile");
                final boolean setDenied = Boolean.FALSE.equals(setOk) && deniedReasonOk;
                final boolean receiptInvalid = setOk == null || gotOk == null
                        || found == null || enabledFlag == null;
                final boolean readEmpty = Boolean.TRUE.equals(gotOk)
                        && Boolean.FALSE.equals(found)
                        && Boolean.FALSE.equals(enabledFlag);
                if (receiptInvalid || !deniedReasonOk) {
                    mDiagOk = false;
                }
                // P5-PROBE P1-11：set 必须被精确拒绝，GET 必须是 found=false /
                // enabled=false 的空读；found=true 或 enabled=true 一律令最终
                // done ok=false，绝不只看回执字段是否存在。
                if (receiptInvalid || !deniedReasonOk || !setDenied || !readEmpty) {
                    mRegistryExpectationsOk = false;
                }
                Log.i(TAG, "SMOKE LOC_PROXY registry setDenied=" + setDenied
                        + " setErr=" + errOf(set)
                        + " deniedReasonOk=" + deniedReasonOk
                        + " receiptInvalid=" + receiptInvalid
                        + " readEmpty=" + readEmpty
                        + " scope=" + (got != null ? got.getString("scope") : "null")
                        + " run_id=" + mRunId);
            } else {
                Bundle req = new Bundle();
                req.putString("pkg", PROBE_PKG);
                Bundle cleared = cr.call(RegistryProvider.URI,
                        RegistryProvider.M_CLEAR_LOCATION_PROFILE, null, req);
                // P5-PROBE P1-11：clear 拒绝同样必须显式 Boolean + 精确 reason。
                final Boolean clearOk = strictBoolOrNull(cleared, "ok");
                final boolean clearReasonOk = deniedReasonMatches(cleared,
                        "clearLocationProfile");
                final boolean clearDenied = Boolean.FALSE.equals(clearOk) && clearReasonOk;
                final boolean clearInvalid = clearOk == null || !clearReasonOk;
                if (clearInvalid) {
                    mDiagOk = false;
                }
                // P5-PROBE P1-11：停用模式同样要求 clear 被精确拒绝。
                if (clearInvalid || !clearDenied) {
                    mRegistryExpectationsOk = false;
                }
                Log.i(TAG, "SMOKE LOC_PROXY registry clearDenied=" + clearDenied
                        + " clearErr=" + errOf(cleared)
                        + " clearReasonOk=" + clearReasonOk
                        + " receiptInvalid=" + clearInvalid
                        + " mode=disabled run_id=" + mRunId);
            }

            if (profile != null) {
                LocationProfileStore.seedPending(profile.toBundle());
            }
            LocationBinderProxy.install(rt);
            WirelessBinderProxy.install(rt);
            Log.i(TAG, "SMOKE LOC_PROXY installed pkg=" + rt.pkg
                    + " mode=" + (disabled ? "disabled" : "enabled")
                    + " run_id=" + mRunId + " pid=" + android.os.Process.myPid());

            WifiManager wm0 = getSystemService(WifiManager.class);
            TelephonyManager tm0 = getSystemService(TelephonyManager.class);
            lm = getSystemService(LocationManager.class);
            if (lm == null) {
                Log.e(TAG, "SMOKE LOC_PROXY no LocationManager");
                throw new IllegalStateException("no LocationManager");
            }
            Log.i(TAG, "SMOKE LOC_PROXY providers=" + lm.getAllProviders()
                    + " hasGps=" + lm.hasProvider("gps")
                    + " best=" + lm.getBestProvider(new Criteria(), true)
                    + " props=" + (lm.getProviderProperties("gps") != null));

            Location last = lm.getLastKnownLocation("gps");
            Log.i(TAG, "SMOKE LOC_PROXY last=" + describeSafe(last));

            // 4) 首次 getCurrentLocation 也必须有真实 CancellationSignal 与独立 finally。
            final CountDownLatch firstLatch = new CountDownLatch(1);
            final AtomicReference<Location> firstFix = new AtomicReference<>();
            lm.getCurrentLocation("gps", firstCurrent, getMainExecutor(), loc -> {
                firstFix.set(loc);
                firstLatch.countDown();
            });
            currentOk = firstLatch.await(5, TimeUnit.SECONDS)
                    && firstFix.get() != null;
            Log.i(TAG, "SMOKE LOC_PROXY currentOk=" + currentOk
                    + " fix=" + describeSafe(firstFix.get()));

            final AtomicInteger locationPushes = mLocationPushes;
            listener = new LocationListener() {
                @Override
                public void onLocationChanged(Location location) {
                    locationPushes.incrementAndGet();
                }

                @Override
                public void onStatusChanged(String provider, int status, Bundle extras) {
                }

                @Override
                public void onProviderEnabled(String provider) {
                }

                @Override
                public void onProviderDisabled(String provider) {
                }
            };
            Looper main = Looper.getMainLooper();
            lm.requestLocationUpdates("gps", 200L, 0f, listener, main);
            locRegistered = true;
            Thread.sleep(2600);
            beforeRemove = mLocationPushes.get();
            try {
                lm.removeUpdates(listener);
                locRegistered = false;
            } catch (Throwable t) {
                // P5-PROBE P1-13：注销抛异常时保留该注册记录，外层 finally 继续清理。
                noException = false;
                Log.w(TAG, "SMOKE LOC_PROXY locUnregFail=true");
            }
            Thread.sleep(1600);
            afterRemove = mLocationPushes.get();
            listenerOk = beforeRemove >= 2 && afterRemove - beforeRemove <= 1;

            GnssStatus.Callback gnssCb = new GnssStatus.Callback() {
                @Override
                public void onStarted() {
                    mGnssStarts.incrementAndGet();
                }

                @Override
                public void onFirstFix(int ttffMillis) {
                    mGnssStarts.incrementAndGet();
                }

                @Override
                public void onSatelliteStatusChanged(GnssStatus status) {
                    mGnssPushes.incrementAndGet();
                    mGnss.countDown();
                }
            };
            gnss = gnssCb;
            android.os.Handler handler = new android.os.Handler(main);
            lm.registerGnssStatusCallback(gnssCb, handler);
            gnssRegistered = true;
            gnssOk = mGnss.await(5, TimeUnit.SECONDS);
            Log.i(TAG, "SMOKE LOC_PROXY gnssOk=" + gnssOk
                    + " pushes=" + mGnssPushes.get()
                    + " startedEvents=" + mGnssStarts.get());
            try {
                lm.unregisterGnssStatusCallback(gnssCb);
                gnssRegistered = false;
            } catch (Throwable t) {
                noException = false;
                Log.w(TAG, "SMOKE LOC_PROXY gnssUnregFail=true");
            }
            Thread.sleep(800);
            gnssAfterUnreg = mGnssPushes.get();

            OnNmeaMessageListener nmeaCb = (message, timestamp) -> {
                mNmeaPushes.incrementAndGet();
                synchronized (mNmeaLines) {
                    if (mNmeaLines.size() < 32) {
                        mNmeaLines.add(message);
                    }
                }
            };
            nmea = nmeaCb;
            lm.addNmeaListener(nmeaCb, handler);
            nmeaRegistered = true;
            Thread.sleep(2600);
            try {
                lm.removeNmeaListener(nmeaCb);
                nmeaRegistered = false;
            } catch (Throwable t) {
                noException = false;
                Log.w(TAG, "SMOKE LOC_PROXY nmeaUnregFail=true");
            }
            Thread.sleep(800);
            nmeaAfterUnreg = mNmeaPushes.get();

            WifiManager wmAfter = getSystemService(WifiManager.class);
            TelephonyManager tmAfter = getSystemService(TelephonyManager.class);
            WifiInfo wi = wmAfter != null ? wmAfter.getConnectionInfo() : null;
            List<ScanResult> scans = wmAfter != null ? wmAfter.getScanResults() : null;
            Log.i(TAG, "SMOKE LOC_PROXY wifi present=" + (wi != null)
                    + " aps=" + (scans != null ? scans.size() : -1)
                    + " sameManager=" + (wmAfter == wm0));

            List<CellInfo> cells = tmAfter != null ? tmAfter.getAllCellInfo() : null;
            String cellDesc = "size=" + (cells != null ? cells.size() : -1);
            if (cells != null && !cells.isEmpty() && cells.get(0) instanceof CellInfoLte) {
                CellInfoLte lte = (CellInfoLte) cells.get(0);
                CellIdentityLte id = lte.getCellIdentity();
                cellDesc = "size=" + cells.size() + " lte=true fields="
                        + ((id.getMcc() != Integer.MAX_VALUE ? 1 : 0)
                        + (id.getTac() != Integer.MAX_VALUE ? 1 : 0)
                        + (id.getCi() != Integer.MAX_VALUE ? 1 : 0));
            }
            Log.i(TAG, "SMOKE LOC_PROXY cell " + cellDesc
                    + " sameManager=" + (tmAfter == tm0));

            if (!disabled && profile != null) {
                lifecycleOk = runLifecycleSelfTest(lm, rt, profile, main, wm0, tm0);
            }
            Thread.sleep(1500);
        } catch (Throwable t) {
            Log.e(TAG, "SMOKE LOC_PROXY FAIL err=" + t.getClass().getSimpleName());
            lifecycleOk = false;
            noException = false;
        } finally {
            // P5-PROBE P1：每一项注册/current 请求独立 finally 清理，绝不互相短路。
            // P5-PROBE P1-13：每一步独立清理；抛异常必须记入 noException，
            // 绝不再用 catch(Throwable ignored) 静默吞掉。
            if (locRegistered) {
                try {
                    lm.removeUpdates(listener);
                } catch (Throwable t) {
                    noException = false;
                    Log.w(TAG, "SMOKE LOC_PROXY cleanupLocFail=true");
                }
            }
            if (gnssRegistered) {
                try {
                    lm.unregisterGnssStatusCallback(gnss);
                } catch (Throwable t) {
                    noException = false;
                    Log.w(TAG, "SMOKE LOC_PROXY cleanupGnssFail=true");
                }
            }
            if (nmeaRegistered) {
                try {
                    lm.removeNmeaListener(nmea);
                } catch (Throwable t) {
                    noException = false;
                    Log.w(TAG, "SMOKE LOC_PROXY cleanupNmeaFail=true");
                }
            }
            // P5-PROBE P1-13：取消信号的异常同样属于清理失败，必须计入 noException
            // 并体现在双通道回执与最终 ok 中。
            boolean currentCancelOk = true;
            try {
                firstCurrent.cancel();
            } catch (Throwable t) {
                currentCancelOk = false;
                noException = false;
                Log.w(TAG, "SMOKE LOC_PROXY cleanupCurrentFail=true");
            }
            // P5-PROBE P1-13：排空主线程执行器后冻结三流计数；超时/中断必须
            // 让最终 ok 失败，绝不当成“应该已经排空”。
            boolean drainOk = true;
            try {
                final CountDownLatch drain = new CountDownLatch(1);
                getMainExecutor().execute(drain::countDown);
                drainOk = drain.await(2, TimeUnit.SECONDS);
                if (Thread.currentThread().isInterrupted()) {
                    drainOk = false;
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                drainOk = false;
            } catch (Throwable t) {
                drainOk = false;
            }
            if (!drainOk) {
                Log.w(TAG, "SMOKE LOC_PROXY drainFail=true");
            }
            int intLocation = mLocationPushes.get();
            int intGnss = mGnssPushes.get();
            int intNmea = mNmeaPushes.get();
            boolean streamsStable = intLocation == afterRemove
                    && intGnss == gnssAfterUnreg && intNmea == nmeaAfterUnreg;
            boolean disabledSilent = !disabled || intLocation == 0;
            boolean pushThread = pushThreadAlive();
            // P5-PROBE P1-13：停用态最终 ok 必须依赖 noException && streamsStable
            // && pushThreadStopped（外加严格排空结果）；启用态同样要求无异常。
            boolean ok = (!disabled
                    ? (currentOk && listenerOk && gnssOk && lifecycleOk
                    && streamsStable && !pushThread && noException && drainOk)
                    : (noException && streamsStable && !pushThread && drainOk
                    && intLocation == 0))
                    && mDiagOk && mRegistryExpectationsOk;
            Log.i(TAG, "SMOKE LOC_PROXY cleanup pushThreadAlive=" + pushThread
                    + " locationPushes=" + intLocation
                    + " gnssPushes=" + intGnss
                    + " nmeaPushes=" + intNmea
                    + " beforeRemove=" + beforeRemove
                    + " afterRemove=" + afterRemove
                    + " afterDrain=" + intLocation
                    + " gnssAfterUnreg=" + gnssAfterUnreg
                    + " nmeaAfterUnreg=" + nmeaAfterUnreg
                    + " gnssAfterDrain=" + intGnss
                    + " nmeaAfterDrain=" + intNmea
                    + " streamsStable=" + streamsStable
                    + " disabledSilent=" + disabledSilent
                    + " noException=" + noException
                    + " drainOk=" + drainOk
                    + " cancelOk=" + currentCancelOk
                    + " ok=" + ok
                    + " run_id=" + mRunId + " pid=" + android.os.Process.myPid());
            boolean diagOk = diag("LOC_PROXY_CLEANUP run_id=" + mRunId
                    + " disabled=" + disabled
                    + " pushThreadAlive=" + pushThread
                    + " locationPushes=" + intLocation
                    + " gnssPushes=" + intGnss
                    + " nmeaPushes=" + intNmea
                    + " afterRemove=" + afterRemove
                    + " afterDrain=" + intLocation
                    + " gnssAfterUnreg=" + gnssAfterUnreg
                    + " nmeaAfterUnreg=" + nmeaAfterUnreg
                    + " gnssAfterDrain=" + intGnss
                    + " nmeaAfterDrain=" + intNmea
                    + " streamsStable=" + streamsStable
                    + " disabledSilent=" + disabledSilent
                    + " noException=" + noException
                    + " drainOk=" + drainOk
                    + " cancelOk=" + currentCancelOk
                    + " ok=" + ok);
            ok = ok && diagOk;
            Log.i(TAG, "SMOKE LOC_PROXY done sdk=" + android.os.Build.VERSION.SDK_INT
                    + " run_id=" + mRunId + " pid=" + android.os.Process.myPid()
                    + " ok=" + ok);
            runOnUiThread(this::finish);
        }
    }

    private boolean runLifecycleSelfTest(LocationManager lm, GuestRuntime rt,
                                         VirtualLocationProfile profile, Looper main,
                                         WifiManager wm0, TelephonyManager tm0)
            throws Exception {
        LocationProfileStore store = LocationProfileStore.get(rt);
        final AtomicInteger pushes = new AtomicInteger();
        final AtomicReference<Location> periodicFix = new AtomicReference<>();
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                pushes.incrementAndGet();
                periodicFix.set(location);
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };
        final CancellationSignal currentA = new CancellationSignal();
        final CancellationSignal currentB = new CancellationSignal();
        final AtomicInteger cancelledDeliveries = new AtomicInteger();
        final AtomicInteger siblingDeliveries = new AtomicInteger();
        final AtomicReference<Location> siblingFix = new AtomicReference<>();
        // P5-GATE-12：lifecycle 自己的 teardown 标志；必须在同一方法内可观测。
        final LifecycleTeardown td = new LifecycleTeardown();
        boolean locReg = false;
        try {
            lm.requestLocationUpdates("gps", 200L, 0f, listener, main);
            locReg = true;
            Thread.sleep(1500);
            int enabledPushes = pushes.get();
            WifiManager wm1 = getSystemService(WifiManager.class);
            TelephonyManager tm1 = getSystemService(TelephonyManager.class);
            boolean same1 = wm0 != null && tm0 != null
                    && wm1 == wm0 && tm1 == tm0;

            int clearBefore = pushes.get();
            boolean clearThreadBefore = pushThreadAlive();
            store.applyLocalProfile(null);
            // P5-PROBE-8：clear 刚完成后的瞬时观测（第一次采样）。
            int afterClear = pushes.get();
            // 等待推送线程排空后再做第二次独立观测，绝不复用同一个变量。
            long drainDeadline = SystemClock.elapsedRealtime() + 2500L;
            while (pushThreadAlive() && SystemClock.elapsedRealtime() < drainDeadline) {
                Thread.sleep(50L);
            }
            Thread.sleep(1200);
            int clearAfter = pushes.get();
            boolean clearPushThreadAlive = pushThreadAlive();
            boolean clearSilent = afterClear == clearBefore
                    && clearAfter == clearBefore && !clearPushThreadAlive;
            WifiManager wmClear = getSystemService(WifiManager.class);
            TelephonyManager tmClear = getSystemService(TelephonyManager.class);
            boolean sameAfterClear = wm0 != null && tm0 != null
                    && wmClear == wm0 && tmClear == tm0;

            store.applyLocalProfile(profile);
            Thread.sleep(1500);
            int afterReenable = pushes.get();
            WifiManager wmReenable = getSystemService(WifiManager.class);
            TelephonyManager tmReenable = getSystemService(TelephonyManager.class);
            boolean sameAfterReenable = wm0 != null && tm0 != null
                    && wmReenable == wm0 && tmReenable == tm0;

            // 原地替换必须三域都可观测：坐标（北京 vs 上海）、LTE 身份
            // （tac/ci/pci/earfcn）、Wi-Fi SSID/BSSID 集合全部切换。
            VirtualLocationProfile replaced = VirtualLocationProfile
                    .beijingPreset(PROBE_PKG)
                    .speedMps(9.5f)
                    .bearingDeg(123.0f)
                    .faultMode(VirtualLocationProfile.FAULT_NONE)
                    .anchorWallMs(System.currentTimeMillis())
                    .anchorElapsedNanos(SystemClock.elapsedRealtimeNanos())
                    .build();
            store.applyLocalProfile(replaced);
            Thread.sleep(1500);
            int afterReplace = pushes.get();
            WifiManager wm2 = getSystemService(WifiManager.class);
            TelephonyManager tm2 = getSystemService(TelephonyManager.class);
            boolean same2 = wm0 != null && tm0 != null
                    && wm2 == wm0 && tm2 == tm0;
            Location replLoc = lm.getLastKnownLocation("gps");
            WifiInfo replWifi = wm2 != null ? wm2.getConnectionInfo() : null;
            boolean replacedFixOk = replLoc != null
                    && finite(replLoc.getLatitude()) && finite(replLoc.getLongitude())
                    && distanceTo(replLoc, replaced.baseLat(), replaced.baseLon()) < 100.0;
            boolean replacedWifiOk = replWifi != null
                    && replaced.wifiSsid().equals(unquote(replWifi.getSSID()))
                    && replaced.wifiBssid().equalsIgnoreCase(replWifi.getBSSID());
            // P5-PROXY P1：原地替换必须在“现有周期监听回调”里被实测到——
            // 回调收到的坐标要落在替换 profile 的基准点上，而不只是计数增长。
            Location replPeriodic = periodicFix.get();
            boolean replacedPeriodicOk = replPeriodic != null
                    && finite(replPeriodic.getLatitude())
                    && finite(replPeriodic.getLongitude())
                    && distanceTo(replPeriodic, replaced.baseLat(), replaced.baseLon()) < 100.0;
            // 基站（LTE）与 Wi-Fi 扫描同样必须切换到替换 profile。
            boolean replacedCellOk = cellMatchesProfile(tm2, replaced);
            boolean replacedScanOk = scanMatchesProfile(wm2, replaced);

            lm.getCurrentLocation("gps", currentA, getMainExecutor(), loc -> {
                siblingDeliveries.incrementAndGet();
                siblingFix.set(loc);
            });
            // P5-PROBE-8：只使用本次调用返回的 (reqId, generation) 句柄，
            // 绝不读取进程全局“最后一个请求”。
            final long[] siblingHandle = LocationBinderProxy.takeCallCurrentHandle();
            final long siblingReqId = siblingHandle != null ? siblingHandle[0] : -1L;
            final long siblingGen = siblingHandle != null ? siblingHandle[1] : -1L;
            lm.getCurrentLocation("gps", currentB, getMainExecutor(),
                    loc -> cancelledDeliveries.incrementAndGet());
            final long[] cancelHandle = LocationBinderProxy.takeCallCurrentHandle();
            final long cancelReqId = cancelHandle != null ? cancelHandle[0] : -1L;
            final long genAtRequest = cancelHandle != null ? cancelHandle[1] : -1L;
            currentB.cancel();
            Thread.sleep(1200);
            Location siblingLoc = siblingFix.get();
            boolean siblingOk = siblingLoc != null
                    && finite(siblingLoc.getLatitude())
                    && finite(siblingLoc.getLongitude())
                    && !(siblingLoc.getLatitude() == 0.0
                    && siblingLoc.getLongitude() == 0.0)
                    && siblingLoc.getAccuracy() > 0f;
            // P5-PROBE-8：取消/交付回执一律按本调用精确的 (reqId, generation)
            // 查询类型化 map，绝不做全局“最后一次”读取或泛化子串匹配。
            final LocationBinderProxy.CurrentReceipt siblingReceipt =
                    LocationBinderProxy.receiptFor(siblingReqId, siblingGen);
            final LocationBinderProxy.CurrentReceipt cancelReceipt =
                    LocationBinderProxy.receiptFor(cancelReqId, genAtRequest);
            boolean cancelOk = cancelReqId > 0L
                    && siblingReqId > 0L
                    && siblingReqId != cancelReqId
                    && genAtRequest >= 0L
                    && cancelHandle != null && siblingHandle != null
                    && cancelReceipt != null
                    && cancelReceipt.reqId == cancelReqId
                    && cancelReceipt.generation == genAtRequest
                    && cancelReceipt.cancelled
                    && !cancelReceipt.delivered
                    && "explicit_cancel".equals(cancelReceipt.cancelCause)
                    && siblingReceipt != null
                    && siblingReceipt.reqId == siblingReqId
                    && siblingReceipt.generation == siblingGen
                    && siblingReceipt.delivered
                    && siblingReceipt.nonNull
                    && cancelledDeliveries.get() == 0
                    && siblingDeliveries.get() >= 1
                    && siblingLoc != null;

            // GATE-5/GATE-11：保留既有单 token 形态，额外显式发射类型化字段。
            final String cancelSummary = cancelReceipt == null ? "none"
                    : "reqId=" + cancelReceipt.reqId
                    + "_generation=" + cancelReceipt.generation
                    + "_cause=" + sanitize(cancelReceipt.cancelCause);
            final String deliverSummary = siblingReceipt == null ? "none"
                    : "reqId=" + siblingReceipt.reqId
                    + "_generation=" + siblingReceipt.generation;
            final String siblingProvider = siblingReceipt == null
                    ? "none" : sanitize(siblingReceipt.provider);
            final String cancelCause = cancelReceipt == null
                    ? "none" : sanitize(cancelReceipt.cancelCause);
            final boolean cancelCancelled = cancelReceipt != null
                    && cancelReceipt.cancelled;
            final boolean cancelDelivered = cancelReceipt != null
                    && cancelReceipt.delivered;
            final boolean siblingDelivered = siblingReceipt != null
                    && siblingReceipt.delivered;
            final boolean siblingNonNull = siblingReceipt != null
                    && siblingReceipt.nonNull;
            // P5-PROXY P1：maxUpdates 耗尽与 durationMillis 超时是两条独立契约，分别断言：
            //  (A) 长 deadline(15 s) + 小 maxUpdates=2 -> 恰好交付 2 次，由 max_updates 退休；
            //  (B) 长 maxUpdates + 短 duration(1.2 s)  -> 由 duration 退休。
            // 先撤掉前面的监听，避免它们的退休回执污染本次断言。
            if (locReg) {
                try {
                    lm.removeUpdates(listener);
                } catch (Throwable t) {
                    td.unregOk = false;
                    td.noException = false;
                    Log.w(TAG, "SMOKE LOC_PROXY lifecycleUnregFail=true");
                }
                locReg = false;
            }
            RetireProbe maxProbe = runRetireProbe(lm,
                    new LocationRequest.Builder(200L)
                            .setMaxUpdates(2)
                            .setDurationMillis(15000L)
                            .build());
            RetireProbe durProbe = runRetireProbe(lm,
                    new LocationRequest.Builder(200L)
                            .setMaxUpdates(1000)
                            .setDurationMillis(1200L)
                            .build());
            int budgetPushesNow = maxProbe.deliveries;
            int durationPushes = durProbe.deliveries;
            boolean budgetOk = maxProbe.deliveries == 2
                    && maxProbe.summary.contains("reason=maxUpdates");
            boolean durationOk = durProbe.deliveries >= 1 && durProbe.deliveries <= 3
                    && durProbe.summary.contains("reason=duration");
            boolean ok = enabledPushes > 0 && clearSilent
                    && afterReenable > clearAfter && afterReplace > afterReenable
                    && same1 && same2 && sameAfterClear && sameAfterReenable
                    && replacedFixOk && replacedWifiOk && replacedPeriodicOk
                    && replacedCellOk && replacedScanOk
                    && cancelOk && siblingOk && budgetOk && durationOk;
            // P5-GATE-12：在发射 lifecycle 回执之前显式执行全部 teardown
            // （注销/取消 A/B/排空主线程执行器），并把每个标志计入判定。
            teardownLifecycle(lm, listener, locReg, currentA, currentB, td);
            locReg = false;
            ok = ok && td.ok();
            Log.i(TAG, "SMOKE LOC_PROXY lifecycle run_id=" + mRunId
                    + " pid=" + android.os.Process.myPid()
                    + " enabledPushes=" + enabledPushes
                    + " clearBefore=" + clearBefore
                    + " afterClear=" + afterClear
                    + " clearAfter=" + clearAfter
                    + " clearPushThreadAlive=" + clearPushThreadAlive
                    + " afterReenable=" + afterReenable
                    + " afterReplace=" + afterReplace
                    + " sameManagers=" + (same1 && same2)
                    + " replacedFixOk=" + replacedFixOk
                    + " replacedWifiOk=" + replacedWifiOk
                    + " replacedPeriodicOk=" + replacedPeriodicOk
                    + " replacedCellOk=" + replacedCellOk
                    + " replacedScanOk=" + replacedScanOk
                    + " cancelDelivered=" + cancelledDeliveries.get()
                    + " siblingDelivered=" + siblingDeliveries.get()
                    + " siblingOk=" + siblingOk
                    + " siblingReqId=" + siblingReqId
                    + " siblingGen=" + siblingGen
                    + " siblingProvider=" + siblingProvider
                    + " siblingDeliveredReceipt=" + siblingDelivered
                    + " siblingNonNull=" + siblingNonNull
                    + " cancelReqIdValue=" + cancelReqId
                    + " cancelGen=" + genAtRequest
                    + " cancelCause=" + cancelCause
                    + " cancelCancelled=" + cancelCancelled
                    + " cancelDeliveredReceipt=" + cancelDelivered
                    + " budgetPushes=" + budgetPushesNow
                    + " durationPushes=" + durationPushes
                    + " cancelSummary=" + sanitize(cancelSummary)
                    + " deliverSummary=" + sanitize(deliverSummary)
                    + " maxRetireReason=" + sanitizeReason(maxProbe.summary)
                    + " durRetireReason=" + sanitizeReason(durProbe.summary)
                    + " ok=" + ok
                    + " clearSilent=" + clearSilent
                    + " cancelOk=" + cancelOk
                    + " budgetOk=" + budgetOk
                    + " durationOk=" + durationOk
                    + " cancelAOk=" + td.cancelAOk
                    + " cancelBOk=" + td.cancelBOk
                    + " unregOk=" + td.unregOk
                    + " drainOk=" + td.drainOk
                    + " noException=" + td.noException
                    + " teardownOk=" + td.ok()
                    + " sameManagers0=" + (wm0 != null && tm0 != null));
            boolean diagOk = diag("LOC_PROXY_LIFECYCLE run_id=" + mRunId
                    + " enabledPushes=" + enabledPushes
                    + " clearBefore=" + clearBefore
                    + " afterClear=" + afterClear
                    + " clearAfter=" + clearAfter
                    + " clearPushThreadAlive=" + clearPushThreadAlive
                    + " afterReenable=" + afterReenable
                    + " afterReplace=" + afterReplace
                    + " sameManagers=" + (same1 && same2)
                    + " replacedFixOk=" + replacedFixOk
                    + " replacedWifiOk=" + replacedWifiOk
                    + " replacedPeriodicOk=" + replacedPeriodicOk
                    + " replacedCellOk=" + replacedCellOk
                    + " replacedScanOk=" + replacedScanOk
                    + " cancelDelivered=" + cancelledDeliveries.get()
                    + " siblingDelivered=" + siblingDeliveries.get()
                    + " siblingOk=" + siblingOk
                    + " siblingReqId=" + siblingReqId
                    + " siblingGen=" + siblingGen
                    + " siblingProvider=" + siblingProvider
                    + " siblingDeliveredReceipt=" + siblingDelivered
                    + " siblingNonNull=" + siblingNonNull
                    + " cancelReqIdValue=" + cancelReqId
                    + " cancelGen=" + genAtRequest
                    + " cancelCause=" + cancelCause
                    + " cancelCancelled=" + cancelCancelled
                    + " cancelDeliveredReceipt=" + cancelDelivered
                    + " budgetPushes=" + budgetPushesNow
                    + " durationPushes=" + durationPushes
                    // P5-GATE-5：取消/交付回执压成单个 token，避免内嵌空格
                    // 产生第二个 generation= 而破坏严格 key=value 解析。
                    + " cancelReqId=" + sanitize(cancelSummary)
                    + " deliverReqId=" + sanitize(deliverSummary)
                    + " maxRetireReason=" + sanitizeReason(maxProbe.summary)
                    + " durRetireReason=" + sanitizeReason(durProbe.summary)
                    + " cancelAOk=" + td.cancelAOk
                    + " cancelBOk=" + td.cancelBOk
                    + " unregOk=" + td.unregOk
                    + " drainOk=" + td.drainOk
                    + " noException=" + td.noException
                    + " teardownOk=" + td.ok()
                    + " ok=" + ok);
            return ok && diagOk;
        } finally {
            // 每个 current 请求与注册都有独立 finally；teardownLifecycle 幂等，
            // 异常路径同样必须完成注销/取消/排空。
            teardownLifecycle(lm, listener, locReg, currentA, currentB, td);
        }
    }

    /** P5-GATE-12：lifecycle teardown 的双通道标志集合。 */
    private static final class LifecycleTeardown {
        boolean done;
        boolean unregOk = true;
        boolean cancelAOk = true;
        boolean cancelBOk = true;
        boolean drainOk = true;
        boolean noException = true;

        boolean ok() {
            return unregOk && cancelAOk && cancelBOk && drainOk && noException;
        }
    }

    /**
     * P5-GATE-12：lifecycle 的统一 teardown 作用域。幂等；每个动作独立捕获异常，
     * 并以精确标志回报，绝不静默吞掉清理失败。
     */
    private void teardownLifecycle(LocationManager lm, LocationListener listener,
                                   boolean locReg, CancellationSignal a,
                                   CancellationSignal b, LifecycleTeardown td) {
        if (td.done) {
            return;
        }
        td.done = true;
        if (locReg) {
            try {
                lm.removeUpdates(listener);
            } catch (Throwable t) {
                td.unregOk = false;
                td.noException = false;
                Log.w(TAG, "SMOKE LOC_PROXY lifecycleUnregFail=true");
            }
        }
        try {
            a.cancel();
        } catch (Throwable t) {
            td.cancelAOk = false;
            td.noException = false;
            Log.w(TAG, "SMOKE LOC_PROXY lifecycleCancelAFail=true");
        }
        try {
            b.cancel();
        } catch (Throwable t) {
            td.cancelBOk = false;
            td.noException = false;
            Log.w(TAG, "SMOKE LOC_PROXY lifecycleCancelBFail=true");
        }
        try {
            final CountDownLatch drain = new CountDownLatch(1);
            getMainExecutor().execute(drain::countDown);
            td.drainOk = drain.await(2, TimeUnit.SECONDS);
            if (Thread.currentThread().isInterrupted()) {
                td.drainOk = false;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            td.drainOk = false;
            td.noException = false;
        } catch (Throwable t) {
            td.drainOk = false;
            td.noException = false;
        }
        if (!td.drainOk) {
            Log.w(TAG, "SMOKE LOC_PROXY lifecycleDrainFail=true");
        }
    }

    /** 一次 maxUpdates/duration 退休实验的观测结果。 */
    private static final class RetireProbe {
        int deliveries;
        String summary = "none";
    }

    /** P5-PROXY P1：注册 -> 等待“本次注册”退休 -> 记录交付次数与退休原因。 */
    private RetireProbe runRetireProbe(LocationManager lm, LocationRequest request)
            throws Exception {
        final RetireProbe out = new RetireProbe();
        final AtomicInteger count = new AtomicInteger();
        final AtomicReference<Location> last = new AtomicReference<>();
        LocationListener l = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                count.incrementAndGet();
                last.set(location);
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };
        boolean registered = false;
        try {
            lm.requestLocationUpdates("gps", request, getMainExecutor(), l);
            registered = true;
            // P5-PROBE-8：使用本次调用的作用域句柄 regId 查询退休回执，
            // 绝不读进程全局“最后一条”注册/退休记录。
            final long regId = LocationBinderProxy.takeCallRegId();
            if (regId <= 0L) {
                out.summary = "none";
                return out;
            }
            long deadline = SystemClock.elapsedRealtime() + 8000L;
            while (SystemClock.elapsedRealtime() < deadline) {
                String receipt = LocationBinderProxy.retireReceiptFor(regId);
                if (receipt != null) {
                    out.summary = receipt;
                    break;
                }
                Thread.sleep(50L);
            }
            out.deliveries = count.get();
            return out;
        } finally {
            if (registered) {
                try {
                    lm.removeUpdates(l);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * P5-PROBE-9：LTE 必须校验<b>完整返回列表</b>——任何一条非 LTE 或旧 profile
     * 残留都判失败，绝不在混合列表里“找到 1 条匹配”就放行。
     */
    private static boolean cellMatchesProfile(TelephonyManager tm,
                                              VirtualLocationProfile p) {
        if (tm == null || p == null) {
            return false;
        }
        try {
            List<CellInfo> all = tm.getAllCellInfo();
            if (all == null || all.isEmpty()) {
                return false;
            }
            // P5-PROBE-9：预期恰好一条 LTE 结果；重复匹配小区、非 LTE 项一律拒绝。
            if (all.size() != 1) {
                return false;
            }
            CellInfo only = all.get(0);
            if (!(only instanceof CellInfoLte)) {
                return false;
            }
            CellInfoLte lte = (CellInfoLte) only;
            CellIdentityLte id = lte.getCellIdentity();
            CellSignalStrengthLte sig = lte.getCellSignalStrength();
            if (id == null || sig == null) {
                return false;
            }
            if (id.getMcc() != p.mcc() || id.getMnc() != p.mnc()
                    || id.getTac() != p.tac() || id.getCi() != p.ci()
                    || id.getPci() != p.pci() || id.getEarfcn() != p.earfcn()) {
                return false;
            }
            // 信号强度必须与 VirtualLocationEngine.buildCellSignalStrength 完全一致。
            if (sig.getRsrp() != p.rsrp() || sig.getRssi() != -70
                    || sig.getRsrq() != -12 || sig.getRssnr() != 15
                    || sig.getCqi() != 12 || sig.getTimingAdvance() != 0
                    || sig.getLevel() != 3) {
                return false;
            }
            // serving 状态必须为 PRIMARY_SERVING；时间戳必须是本次采集窗口内的
            // elapsedRealtimeNanos（引擎侧写 same now，绝不允许 0/未来/陈旧）。
            if (!lte.isRegistered() || lte.getCellConnectionStatus() != 1) {
                return false;
            }
            final long ts = lte.getTimeStamp();
            final long now = android.os.SystemClock.elapsedRealtimeNanos();
            return ts > 0L && ts <= now && (now - ts) <= 5_000_000_000L;
        } catch (Throwable t) {
            Log.w(TAG, "SMOKE LOC_PROXY cellCheckFail=true");
        }
        return false;
    }

    /**
     * P5-PROBE-9：Wi-Fi 扫描必须逐一比对<b>全部</b>预期 AP（主 AP + 全部邻居）的
     * BSSID / SSID / frequency / RSSI，且返回集合不得含任何旧邻居或多余 AP，
     * 彻底杜绝旧邻居浑水摸鱼。
     */
    private static boolean scanMatchesProfile(WifiManager wm, VirtualLocationProfile p) {
        if (wm == null || p == null) {
            return false;
        }
        try {
            List<ScanResult> rs = wm.getScanResults();
            if (rs == null || rs.size() != 1 + p.neighborCount()) {
                return false;
            }
            final String mainKey = p.wifiBssid().toUpperCase(Locale.US);
            final Set<String> want = new HashSet<>();
            want.add(mainKey);
            final Map<String, Integer> neighborIndex = new HashMap<>();
            for (int i = 0; i < p.neighborCount(); i++) {
                String b = p.neighborBssid(i);
                if (b == null || p.neighborSsid(i) == null) {
                    return false;
                }
                String key = b.toUpperCase(Locale.US);
                want.add(key);
                neighborIndex.put(key, i);
            }
            final Set<String> seen = new HashSet<>();
            boolean mainOk = false;
            for (ScanResult r : rs) {
                if (r == null || r.BSSID == null || r.SSID == null) {
                    return false;
                }
                String key = r.BSSID.toUpperCase(Locale.US);
                if (!seen.add(key) || !want.contains(key)) {
                    return false;
                }
                if (key.equals(mainKey)) {
                    if (!p.wifiSsid().equals(r.SSID)
                            || r.frequency != p.wifiFreqMhz()
                            || r.level != p.wifiRssi()) {
                        return false;
                    }
                    mainOk = true;
                } else {
                    int i = neighborIndex.get(key);
                    if (!p.neighborSsid(i).equals(r.SSID)
                            || r.frequency != p.neighborFreqMhz(i)
                            || r.level != p.neighborRssi(i)) {
                        return false;
                    }
                }
            }
            return mainOk && seen.equals(want);
        } catch (Throwable t) {
            Log.w(TAG, "SMOKE LOC_PROXY scanCheckFail=true");
            return false;
        }
    }

    private static boolean finite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static double distanceTo(Location l, double lat, double lon) {
        float[] out = new float[1];
        Location.distanceBetween(l.getLatitude(), l.getLongitude(), lat, lon, out);
        return out[0];
    }

    private static String unquote(String s) {
        if (s != null && s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static String sanitize(String s) {
        return s == null ? "none" : s.replaceAll("[^A-Za-z0-9_.,:=+-]", "_");
    }

    /**
     * P5-PROXY 热修：退休原因压成单一下划线 token（reason_maxUpdates /
     * delivered_2 / reason_duration），与 :hs 侧严格解析器契约一致；
     * 不能复用允许 '=' 的 sanitize，否则 key=value 会粘成无法匹配的整串。
     */
    private static String sanitizeReason(String s) {
        return s == null ? "none" : s.replaceAll("[^A-Za-z0-9_.,:+-]", "_");
    }

    private static boolean strictBool(Bundle in, String key, boolean def) {
        if (in == null || !in.containsKey(key)) {
            return def;
        }
        Object v = in.get(key);
        if (!(v instanceof Boolean)) {
            throw new IllegalArgumentException("extra " + key + " must be Boolean");
        }
        return (Boolean) v;
    }

    /** P5-PROBE P1-11：缺失或非 Boolean 返回 null，绝不以 false 默认。 */
    private static Boolean strictBoolOrNull(Bundle in, String key) {
        if (in == null || !in.containsKey(key)) {
            return null;
        }
        Object v = in.get(key);
        return v instanceof Boolean ? (Boolean) v : null;
    }

    /** P5-REG-4：控制入口只接受这 4 条规范拒绝原因（与 RegistryProvider 精确一致）。 */
    private static final String[] DENIAL_REASONS = {
            "not pinned host main pid",
            "caller is not host main process",
            "host token not registered",
            "invalid host token",
    };

    /**
     * P5-PROBE P1-11：拒绝证据必须匹配本 op 的精确 reason；普通内部错误、
     * 缺失 error 或任意非拒绝文案都不算“已拒绝”。
     */
    private static boolean deniedReasonMatches(Bundle b, String op) {
        Object raw = b != null ? b.get("error") : null;
        if (!(raw instanceof String)) {
            return false;
        }
        final String err = (String) raw;
        for (String reason : DENIAL_REASONS) {
            if ((op + " denied: " + reason).equals(err)) {
                return true;
            }
        }
        // 经过 sanitizeError 折叠后的固定拒绝码同样可精确识别；泛化的
        // ERR_DENIED:security 不再是有效拒绝证据（无法绑定具体鉴权原因）。
        return "ERR_DENIED:host_main_pid".equals(err)
                || "ERR_DENIED:host_main_process".equals(err)
                || "ERR_DENIED:host_token_missing".equals(err)
                || "ERR_DENIED:host_token_invalid".equals(err);
    }

    private static boolean pushThreadAlive() {
        for (Thread t : Thread.getAllStackTraces().keySet()) {
            if (t.getName().startsWith("container-loc-push") && t.isAlive()) {
                return true;
            }
        }
        return false;
    }

    private boolean diag(String line) {
        if (!mDiag) {
            return true;
        }
        boolean ok = DiagGateProvider.append(this, mRunId, "proxy", "I", line);
        if (!ok) {
            mDiagOk = false;
        }
        return ok;
    }

    private VirtualLocationProfile buildProfile() {
        long anchor = SystemClock.elapsedRealtimeNanos() - 2_000_000_000L;
        return VirtualLocationProfile.shanghaiPreset(PROBE_PKG)
                .anchorWallMs(System.currentTimeMillis() - 2000L)
                .anchorElapsedNanos(anchor)
                .build();
    }

    private static String errOf(Bundle b) {
        if (b == null) {
            return "null";
        }
        String e = b.getString("error");
        if (e == null || e.isEmpty()) {
            return b.getBoolean("ok") ? "none" : "empty";
        }
        return e.replaceAll("[^A-Za-z0-9_.,:=+()\\[\\]-]", "_");
    }

    private static String describeSafe(Location l) {
        if (l == null) {
            return "null";
        }
        // P5-PROBE-1：共享 logcat 不输出 accuracy/speed 等测量值。
        return "provider=" + l.getProvider()
                + " present=true complete=" + l.isComplete();
    }
}
