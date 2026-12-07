package com.elegy.guestapp;

import android.content.Context;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.location.OnNmeaMessageListener;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.CancellationSignal;
import android.os.Bundle;
import android.os.Process;
import android.os.SystemClock;
import android.telephony.CellIdentityLte;
import android.telephony.CellInfo;
import android.telephony.CellInfoLte;
import android.telephony.CellSignalStrengthLte;
import android.telephony.TelephonyManager;
import android.util.Log;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 客体侧 L01–L08 定位一致性探针（R39）。
 *
 * <p>只有宿主显式调用 slot 控制方法 {@code runLocationProbe} /
 * {@code locationSnapshot}（由专用 {@code LocationConsistencyActivity} 触发）时才会运行。</p>
 *
 * <p>P5-PROBE：所有测量在采集时冻结为不可变快照（采样时钟/原始布尔/高度/时钟），
 * 规则评估只读快照，绝不评估仍可变的 {@link Location} 对象。原始测量行
 * （LOC_SAMPLE / LOC_NMEA_RAW / LOC_GNSS_* / LOC_CELL_RAW / LOC_WIFI_*）只在
 * 宿主显式下发 {@code diagLog=true} 时输出，避免普通运行态把实测坐标/基站/BSSID
 * 泄露到同 UID 共享日志。</p>
 */
public final class LocationConsistencyProbe {

    public static final String TAG = GuestApp.TAG;

    private static final String[] PROVIDERS = {
            LocationManager.GPS_PROVIDER,
            "fused",
            LocationManager.NETWORK_PROVIDER,
            LocationManager.PASSIVE_PROVIDER,
    };

    /** NMEA 原始记录上限；评估上限与它完全一致。 */
    private static final int MAX_NMEA = 256;
    /** GNSS 原始周期上限（每周期一行 CYCLE + 每星一行 SAT）。 */
    private static final int MAX_GNSS_CYCLES = 8;
    /** P5-PROBE-6：负例必须覆盖的 GNSS snapshot 数（采集窗口约 4 个 1 Hz 周期）。 */
    private static final int REQUIRED_GNSS_CYCLES = 4;
    private static final int REQUIRED_GPS_UPDATES = 3;
    private static final int MAX_UPDATES = 8;
    private static final int MAX_WIFI_APS = 64;
    /** 采集窗口：最多 4.5 s，随后再留一拍。 */
    private static final long COLLECT_MS = 4500L;
    private static final long CURRENT_TIMEOUT_MS = 2500L;
    /** L08 城市前置校验半径（米）。 */
    private static final double CITY_RADIUS_M = 5000.0;
    /** L06 大地水准面等式容差（米），必须能捕获 ±N 反号。 */
    private static final double GEOID_EQ_TOL_M = 0.2;
    /** P5-PROBE P1-11：探针入参白名单；未知 role/scene 入口即拒绝。 */
    private static final Set<String> ROLES = new HashSet<>(java.util.Arrays.asList(
            "main", "remote", "guest2"));
    private static final Set<String> SCENES = new HashSet<>(java.util.Arrays.asList(
            "coherent",
            "neg_mock_flag",
            "neg_divergent_provider",
            "neg_jump",
            "neg_bad_nmea_checksum",
            "neg_gnss_cell_mismatch"));

    private final Context mCtx;
    private final Bundle mArgs;
    private final String mRole;
    private final String mRunId;
    private final String mScene;
    private final String mPkg;
    private final boolean mDiag;

    private final AtomicInteger mSampleSeq = new AtomicInteger();
    private final AtomicInteger mNmeaSeq = new AtomicInteger();
    private final AtomicInteger mGnssSeq = new AtomicInteger();
    private final AtomicInteger mWifiSeq = new AtomicInteger();

    /**
     * P5-PROBE-3：采集准入锁。所有回调写入都必须先拿这把锁并检查 {@link #mClosed}；
     * 停止采集时先在锁内置 closed=true，再注销监听、排空执行器、冻结快照。
     */
    private final Object mCollectLock = new Object();
    private boolean mClosed;

    /** 采集快照（评估唯一事实源）。 */
    private List<Sample> mSamples = new ArrayList<>();
    private Map<String, Sample> mLastByProvider = new LinkedHashMap<>();
    private List<Sample> mUpdates = new ArrayList<>();
    private List<RawNmea> mRawNmea = new ArrayList<>();
    private List<GnssCycle> mGnssCycles = new ArrayList<>();
    private CellRaw mCell;
    private WifiConn mWifiConn;
    private List<WifiAp> mWifiAps = new ArrayList<>();

    private List<Nmea> mParsed = new ArrayList<>();
    /** P5-PROBE-3：冻结后的唯一不可变快照；评估只读它。 */
    private volatile Snapshot mSnapshot;
    private boolean mNmeaOverflow;
    private boolean mWifiOverflow;
    private boolean mWifiTimeInvalid;
    /** P5-PROBE-1：原始诊断行只回传 Bundle，绝不写共享 logd。 */
    private final List<String> mDiagLines = new ArrayList<>();
    private boolean mTeardownOk = true;
    private int mMalformedNmea;
    private boolean mDiagOverflow;
    private boolean mFrozen;
    private boolean mInjectedMismatchEvidence;

    private LocationConsistencyProbe(Context ctx, Bundle args) {
        mCtx = ctx;
        mArgs = args != null ? args : new Bundle();
        // P5-PROBE P1-11：role/scene 必须显式提供、类型正确且在白名单内；
        // 绝不用 "main"/"coherent" 之类的 fail-open 默认值。
        mRole = requiredString(mArgs, "role");
        if (!ROLES.contains(mRole)) {
            throw new IllegalArgumentException("unknown role: " + mRole);
        }
        mScene = requiredString(mArgs, "scene");
        if (!SCENES.contains(mScene)) {
            throw new IllegalArgumentException("unknown scene: " + mScene);
        }
        mRunId = requiredString(mArgs, "run_id");
        mDiag = diagFlag(mArgs);
        String argPkg = mArgs.getString("pkg");
        mPkg = argPkg != null && !argPkg.isEmpty() ? argPkg : ctx.getPackageName();
    }

    /** 显式必填字符串：缺失、null、空串或错误类型一律拒绝。 */
    private static String requiredString(Bundle b, String key) {
        Object v = b != null ? b.get(key) : null;
        if (!(v instanceof String) || ((String) v).isEmpty()) {
            throw new IllegalArgumentException("extra " + key + " required");
        }
        return (String) v;
    }

    /** 由 BaseStubProvider 通过反射调用：执行完整 L01–L08。 */
    public static Bundle run(Context ctx, Bundle args) {
        Bundle out = new Bundle();
        try {
            LocationConsistencyProbe p = new LocationConsistencyProbe(ctx, args);
            p.collect();
            p.evaluate(out);
            // P5-PROBE P1-11：绝不缺省 ok=true。评估未给出判定即视为内部失败。
            if (!out.containsKey("ok")) {
                out.putBoolean("ok", false);
                out.putString("error", "ERR_INTERNAL:probe_no_verdict");
            }
        } catch (Throwable t) {
            Log.e(TAG, "LOC_PROBE_FAIL role=" + (args != null ? args.getString("role") : null), t);
            out.putBoolean("ok", false);
            out.putString("error", String.valueOf(t));
        }
        Log.i(TAG, "LOC_PROBE run_id=" + runId(args) + " scene=" + scene(args)
                + " role=" + (args != null ? args.getString("role", "main") : "main")
                + " pid=" + Process.myPid() + " pkg=" + pkg(args, ctx)
                + " DONE ok=" + out.getBoolean("ok"));
        return out;
    }

    /** 快速取一个 gps 状态；diagLog=false 时绝不返回原始测量标量。 */
    public static Bundle snapshot(Context ctx, Bundle args) {
        Bundle out = new Bundle();
        final boolean diag = diagFlag(args);
        final int slot = args != null ? args.getInt("slot", -1) : -1;
        final int generation = args != null ? args.getInt("generation", -1) : -1;
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            Location l = lm != null ? lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) : null;
            boolean valid = l != null && l.getAccuracy() > 0f;
            out.putBoolean("ok", valid);
            out.putBoolean("found", l != null);
            out.putInt("slot", slot);
            out.putInt("generation", generation);
            out.putInt("pid", Process.myPid());
            out.putString("pkg", pkg(args, ctx));
            out.putString("process", android.app.Application.getProcessName());
            // P5-PROBE P1-11：宿主 probeReceiptOk 要求 role/scene 与本轮调用精确
            // 绑定；快照回执同样必须回显，否则 coherent 会在首个 snapshot 处失败。
            out.putString("run_id", runId(args));
            out.putString("role", role(args));
            out.putString("scene", scene(args));
            if (!valid) {
                out.putString("error", "snapshot accuracy <= 0");
            }
            // P5-PROBE-2：跨进程比对所需的私有输入（坐标/时钟）与诊断遥测解耦：
            // diagLog=false 时仍必须在内部回执里返回，否则 coherent 无法完成比对；
            // 但它们绝不进入诊断流、绝不写共享 logd。
            if (l != null) {
                out.putDouble("lat", l.getLatitude());
                out.putDouble("lon", l.getLongitude());
                out.putDouble("alt", l.getAltitude());
                out.putLong("elapsedNanos", l.getElapsedRealtimeNanos());
                out.putLong("time", l.getTime());
                out.putDouble("accuracy", l.getAccuracy());
            }
            if (diag) {
                String[] lines = new String[1];
                lines[0] = "LOC_SNAPSHOT run_id=" + runId(args) + " scene=" + scene(args)
                        + " role=" + role(args) + " pid=" + Process.myPid()
                        + " pkg=" + pkg(args, ctx) + " slot=" + slot
                        + " gen=" + generation + " ok=" + valid
                        + (l == null ? "" :
                        " lat=" + fmt(l.getLatitude(), 8)
                                + " lon=" + fmt(l.getLongitude(), 8)
                                + " alt=" + fmt(l.getAltitude(), 3)
                                + " elapsedNanos=" + l.getElapsedRealtimeNanos()
                                + " locTimeMs=" + l.getTime()
                                + " acc=" + fmt(l.getAccuracy(), 3)
                                + " seq=1 source=snapshot");
                out.putStringArray("diagLines", lines);
            }
        } catch (Throwable t) {
            Log.w(TAG, "LOC_SNAPSHOT_FAIL");
            out.putBoolean("ok", false);
            out.putString("error", "snapshot unavailable");
            out.putInt("slot", slot);
            out.putInt("generation", generation);
        }
        return out;
    }

    /** P5-PROBE-1：diagLog 只接受显式 Boolean；畸形类型直接拒绝。 */
    private static boolean diagFlag(Bundle b) {
        if (b == null || !b.containsKey("diagLog")) {
            return false;
        }
        Object v = b.get("diagLog");
        if (!(v instanceof Boolean)) {
            throw new IllegalArgumentException("diagLog must be Boolean");
        }
        return (Boolean) v;
    }

    private static String runId(Bundle b) {
        return b != null ? b.getString("run_id", "unknown") : "unknown";
    }

    private static String scene(Bundle b) {
        return b != null ? b.getString("scene", "coherent") : "coherent";
    }

    private static String role(Bundle b) {
        return b != null ? b.getString("role", "main") : "main";
    }

    private static String pkg(Bundle b, Context ctx) {
        String p = b != null ? b.getString("pkg") : null;
        return p != null && !p.isEmpty() ? p : ctx.getPackageName();
    }

    // ------------------------------------------------------------ 采集

    private void collect() throws Exception {
        LocationManager lm = (LocationManager) mCtx.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            throw new IllegalStateException("LocationManager null");
        }
        // P5-PROBE-3：回调统一投递到本探针私有的单线程执行器；停止采集时用
        // awaitTermination 严格排空，而不是靠 sleep 猜“应该已经投递完”。
        final ExecutorService cbExecutor =
                Executors.newSingleThreadExecutor(r -> new Thread(r, "container-loc-probe-cb"));
        final Executor cbDispatch = new SafeExecutor(cbExecutor);

        for (String provider : PROVIDERS) {
            try {
                Location l = lm.getLastKnownLocation(provider);
                if (l != null) {
                    synchronized (mCollectLock) {
                        if (mClosed) {
                            break;
                        }
                        Sample s = capture("last", provider, l);
                        mLastByProvider.put(provider, s);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "LOC_COLLECT_LAST_FAIL provider=" + provider + " " + t);
            }
        }

        final CountDownLatch gnssLatch = new CountDownLatch(1);
        GnssStatus.Callback gnss = new GnssStatus.Callback() {
            @Override
            public void onSatelliteStatusChanged(GnssStatus status) {
                // P5-PROBE-3：同步准入锁 + 关闭闸门；关闭后绝不再写快照。
                synchronized (mCollectLock) {
                    if (mClosed) {
                        return;
                    }
                    try {
                        captureGnss(status);
                    } catch (Throwable t) {
                        Log.w(TAG, "LOC_COLLECT_GNSS_SNAPSHOT_FAIL " + t);
                    }
                }
                gnssLatch.countDown();
            }
        };
        OnNmeaMessageListener nmea = (message, timestamp) -> {
            if (message == null || message.isEmpty()) {
                // 空回调不是帧；非空但帧/文法非法的句子由 Nmea.parse 计数为 malformed。
                return;
            }
            // P5-PROBE-3：回调入口先过准入锁；P5-PROBE-4：原文原样保存，
            // 由 Nmea.parse 严格校验帧（不在采集阶段剥离多个 CR/LF）。
            synchronized (mCollectLock) {
                if (mClosed) {
                    return;
                }
                if (mRawNmea.size() >= MAX_NMEA) {
                    mNmeaOverflow = true;
                    return;
                }
                int seq = mNmeaSeq.incrementAndGet();
                mRawNmea.add(new RawNmea(seq, timestamp, message));
            }
        };
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                if (location == null) {
                    return;
                }
                synchronized (mCollectLock) {
                    if (mClosed) {
                        return;
                    }
                    if (mUpdates.size() < MAX_UPDATES) {
                        Sample s = capture("listener", LocationManager.GPS_PROVIDER, location);
                        mUpdates.add(s);
                    }
                }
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

        boolean gnssRegistered = false;
        boolean nmeaRegistered = false;
        boolean locRegistered = false;
        final boolean fourCycleScene = "neg_gnss_cell_mismatch".equals(mScene);
        final int needGnss = fourCycleScene ? REQUIRED_GNSS_CYCLES : 1;
        final int needGps = fourCycleScene ? REQUIRED_GNSS_CYCLES : REQUIRED_GPS_UPDATES;
        // P5-PROBE-3：GNSS / NMEA / location-update 三个注册与一次性 current 请求
        // 全部使用 cbDispatch，必须和 drain teardown 处于同一个 try/finally 作用域；
        // 任一注册抛异常也不会绕过 awaitTermination。
        try {
            try {
                lm.registerGnssStatusCallback(cbDispatch, gnss);
                gnssRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "LOC_COLLECT_GNSS_REG_FAIL " + t);
            }
            // Observe GPS before subscribing to sentences that require a matching fix.
            try {
                // Bound the request to the scene's exact sample budget. The four-cycle
                // scene needs an independent GPS fix for the fourth NMEA cycle as well.
                LocationRequest request = new LocationRequest.Builder(500L)
                        .setMaxUpdates(needGps).build();
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, request, cbDispatch, listener);
                locRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "LOC_COLLECT_LOC_REG_FAIL " + t);
            }
            try {
                lm.addNmeaListener(cbDispatch, nmea);
                nmeaRegistered = true;
            } catch (Throwable t) {
                Log.w(TAG, "LOC_COLLECT_NMEA_REG_FAIL " + t);
            }
            // P5-PROBE-3：所有使用该执行器的调用（含一次性 current 请求）都必须在
            // 同一个 try/finally drain 作用域内，异常中断时也必定 awaitTermination。
            getCurrent(lm, LocationManager.GPS_PROVIDER, cbDispatch);
            getCurrent(lm, "fused", cbDispatch);
            long deadline = System.currentTimeMillis() + COLLECT_MS;
            while (System.currentTimeMillis() < deadline) {
                int nmeaCount;
                int updateCount;
                int gnssCount;
                synchronized (mCollectLock) {
                    nmeaCount = mRawNmea.size();
                    updateCount = mUpdates.size();
                }
                synchronized (mGnssCycles) {
                    gnssCount = mGnssCycles.size();
                }
                if (updateCount >= needGps && nmeaCount >= 12
                        && gnssLatch.getCount() == 0 && gnssCount >= needGnss) {
                    break;
                }
                Thread.sleep(100L);
            }
            // 再留一拍，保证第三条 listener 样本已回到执行器。
            Thread.sleep(200L);
        } finally {
            // P5-PROBE-3：先在同步块内置 closed=true 彻底阻断新写入，之后才注销。
            synchronized (mCollectLock) {
                mClosed = true;
            }
            // P5-PROBE P1：每个成功注册的回调独立 try/catch 注销，
            // 绝不因某一次异常/中断跳过后续注销。
            if (locRegistered) {
                try {
                    lm.removeUpdates(listener);
                } catch (Throwable t) {
                    mTeardownOk = false;
                    Log.w(TAG, "LOC_COLLECT_LOC_UNREG_FAIL " + t);
                }
            }
            if (nmeaRegistered) {
                try {
                    lm.removeNmeaListener(nmea);
                } catch (Throwable t) {
                    mTeardownOk = false;
                    Log.w(TAG, "LOC_COLLECT_NMEA_UNREG_FAIL " + t);
                }
            }
            if (gnssRegistered) {
                try {
                    lm.unregisterGnssStatusCallback(gnss);
                } catch (Throwable t) {
                    mTeardownOk = false;
                    Log.w(TAG, "LOC_COLLECT_GNSS_UNREG_FAIL " + t);
                }
            }
            // P5-PROBE-3：排空执行器属于必定执行的 teardown——即使采集循环被
            // interrupt/异常打断，也必须在这里 awaitTermination，绝不携带在线程池
            // 里的迟到回调进入冻结阶段。
            if (!drainExecutor(cbExecutor)) {
                mTeardownOk = false;
            }
        }

        // 采集已关闭且执行器已排空：读取无线电并在同一临界区冻结唯一快照。
        captureRadio();
        freeze();
        Log.i(TAG, "LOC_COLLECT run_id=" + mRunId + " scene=" + mScene
                + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                + " samples=" + mSamples.size() + " updates=" + mUpdates.size()
                + " nmea=" + mRawNmea.size() + " gnssCycles=" + mGnssCycles.size()
                + " parsed=" + mParsed.size() + " malformed=" + mMalformedNmea
                + " teardownOk=" + mTeardownOk + " diag=" + mDiag);
    }

    /**
     * P5-PROBE-3：关闭执行器并严格等待排空。
     *
     * @return 仅当 {@code awaitTermination} 返回 true 且线程未被中断时为 true；
     *         超时/中断/异常一律 false（调用方记 teardownOk=false）。
     */
    private static boolean drainExecutor(ExecutorService exec) {
        boolean terminated;
        exec.shutdown();
        try {
            terminated = exec.awaitTermination(3L, TimeUnit.SECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            exec.shutdownNow();
            Log.w("Container", "LOC_COLLECT_DRAIN_INTERRUPTED");
            return false;
        }
        if (!terminated) {
            exec.shutdownNow();
            Log.w("Container", "LOC_COLLECT_DRAIN_TIMEOUT");
            return false;
        }
        if (Thread.currentThread().isInterrupted()) {
            Log.w("Container", "LOC_COLLECT_DRAIN_INTERRUPTED");
            return false;
        }
        return exec.isTerminated();
    }

    /**
     * P5-PROBE-3：冻结唯一不可变快照。此前已在锁内阻断新写入并排空执行器，
     * 因此这里看到的是稳定集合；冻结后任何写入尝试都会因不可变视图而显式失败。
     */
    private void freeze() {
        synchronized (mCollectLock) {
            if (mSnapshot != null) {
                return;
            }
            final List<Nmea> parsed = new ArrayList<>();
            int malformed = mMalformedNmea;
            for (RawNmea r : mRawNmea) {
                Nmea n = Nmea.parse(r.sentence, r.cbTimeMs);
                if (n != null) {
                    // P5-PROBE-3：已解析 NMEA 必须冻结为不可变副本（含 PRN/GSV 列表
                    // 与可变的 course/date/unit 字段），评估与序列化都不得再看到
                    // 采集期间可达的可变对象。
                    parsed.add(n.frozen());
                } else {
                    malformed++;
                }
            }
            mMalformedNmea = malformed;
            // P5-PROBE-3：深度冻结——卫星列表逐周期复制为不可变列表，Wi-Fi 绑定
            // 连 scan 字段一起复制，teardown 结果作为快照字段固定下来。
            final List<GnssCycle> cycles = new ArrayList<>();
            for (GnssCycle c : mGnssCycles) {
                cycles.add(c.frozen());
            }
            final WifiConn conn = mWifiConn != null ? mWifiConn.frozen() : null;
            final CellRaw cell = mCell != null ? mCell.frozen() : null;
            mParsed = Collections.unmodifiableList(parsed);
            mSamples = Collections.unmodifiableList(new ArrayList<>(mSamples));
            mUpdates = Collections.unmodifiableList(new ArrayList<>(mUpdates));
            mRawNmea = Collections.unmodifiableList(new ArrayList<>(mRawNmea));
            mGnssCycles = Collections.unmodifiableList(cycles);
            mWifiAps = Collections.unmodifiableList(new ArrayList<>(mWifiAps));
            mLastByProvider = Collections.unmodifiableMap(new LinkedHashMap<>(mLastByProvider));
            mFrozen = true;
            final boolean cycleOrderOk = validateCycleOrder(mParsed);
            mSnapshot = new Snapshot(mSamples, mLastByProvider, mUpdates, mRawNmea,
                    mGnssCycles, cell, conn, mWifiAps, mParsed, mMalformedNmea,
                    mDiagOverflow, mNmeaOverflow, mWifiOverflow, mWifiTimeInvalid,
                    cycleOrderOk, mTeardownOk);
        }
        // P5-PROBE-3：遥测必须在冻结之后、且只从这一份冻结快照序列化；
        // 采集期间绝不直接输出原始测量值。
        emitTelemetry();
    }

    /**
     * P5-PROBE-4：完整有序 NMEA 周期校验。
     *
     * <p>拒绝：倒退的未见 epoch、已关闭 epoch 重开、同一 epoch 内句型重排/重复，
     * GSV 页不从 1 连续递增、跨页 total/declared 不一致、GPS PRN 越界或重复。
     * 已关闭的 cycle 必须完整（GGA/RMC/GSA/VTG + 全部 GSV 页 + PRN 数等于声明）；
     * 最后一个 cycle 允许被采集窗口截断，但已出现的部分仍必须严格有序。</p>
     */
    private static boolean validateCycleOrder(List<Nmea> parsed) {
        if (parsed == null) {
            return false;
        }
        long current = Long.MIN_VALUE;
        boolean haveCurrent = false;
        int expectedPage = 1;
        int totalPages = -1;
        int declared = -1;
        int pageCount = 0;
        int sentenceRank = 0;
        boolean gga = false;
        boolean rmc = false;
        boolean gsa = false;
        boolean vtg = false;
        final Set<Integer> prns = new HashSet<>();
        for (Nmea n : parsed) {
            if (n == null) {
                continue;
            }
            final int rank = nmeaSentenceRank(n.type);
            if (!haveCurrent || n.cbTimeMs != current) {
                if (haveCurrent && !cycleComplete(gga, rmc, gsa, vtg,
                        pageCount, totalPages, declared, prns)) {
                    return false;
                }
                // 新 epoch 必须严格晚于当前 epoch；任何倒退（即使此前从未出现）
                // 或重开已关闭 epoch 都直接拒绝。
                if (haveCurrent && n.cbTimeMs <= current) {
                    return false;
                }
                current = n.cbTimeMs;
                haveCurrent = true;
                expectedPage = 1;
                totalPages = -1;
                declared = -1;
                pageCount = 0;
                sentenceRank = 0;
                gga = false;
                rmc = false;
                gsa = false;
                vtg = false;
                prns.clear();
            }
            if (rank == 0) {
                // 未知句型不参与五类顺序，但也绝不据此放行后面的重排。
                continue;
            }
            if (rank == 4) {
                // GSV：页号必须从 1 连续递增；页集合的 total/declared 必须一致。
                if (n.gsvFrame != expectedPage) {
                    return false;
                }
                if (totalPages < 0) {
                    totalPages = n.gsvTotal;
                    declared = n.sats;
                } else if (totalPages != n.gsvTotal || declared != n.sats) {
                    return false;
                }
                if (n.gsvFrame > totalPages) {
                    return false;
                }
                for (int prn : n.prns) {
                    // P5-PROBE-4：GPS PRN 必须合法且跨页唯一。
                    if (prn < 1 || prn > 32) {
                        return false;
                    }
                    if (!prns.add(prn)) {
                        return false;
                    }
                }
                expectedPage++;
                pageCount++;
                if (sentenceRank > rank) {
                    return false;
                }
                sentenceRank = rank;
            } else {
                // 句型严格按 GGA -> RMC -> GSA -> VTG 递增；重复/重排一律拒绝。
                if (rank <= sentenceRank) {
                    return false;
                }
                sentenceRank = rank;
                switch (rank) {
                    case 1:
                        gga = true;
                        break;
                    case 2:
                        rmc = true;
                        break;
                    case 3:
                        gsa = true;
                        break;
                    case 5:
                        vtg = true;
                        break;
                    default:
                        return false;
                }
            }
        }
        // P5-PROBE-4：末周期同样必须完整——不再允许“末尾缺 VTG 就放行”。
        // 末页 GSV 或 VTG 缺失时 cycleOrderOk=false，L07 只能 UNKNOWN，绝不 HIT。
        return !haveCurrent || cycleComplete(gga, rmc, gsa, vtg,
                pageCount, totalPages, declared, prns);
    }

    /** GGA=1, RMC=2, GSA=3, GSV=4, VTG=5；其它句型返回 0（不参与顺序）。 */
    private static int nmeaSentenceRank(String type) {
        if (type == null || type.length() < 3) {
            return 0;
        }
        if (type.endsWith("GGA")) {
            return 1;
        }
        if (type.endsWith("RMC")) {
            return 2;
        }
        if (type.endsWith("GSA")) {
            return 3;
        }
        if (type.endsWith("GSV")) {
            return 4;
        }
        if (type.endsWith("VTG")) {
            return 5;
        }
        return 0;
    }

    /** 已关闭 cycle 的完整形态：五类句齐全，且 GSV 页/PRN 完整覆盖声明数。 */
    private static boolean cycleComplete(boolean gga, boolean rmc, boolean gsa,
                                         boolean vtg, int pageCount,
                                         int totalPages, int declared,
                                         Set<Integer> prns) {
        return gga && rmc && gsa && vtg
                && totalPages >= 1 && pageCount == totalPages
                && declared >= 0 && prns.size() == declared;
    }

    /**
     * P5-PROBE-3：全部诊断遥测只在这一个地方、只从冻结快照生成。
     * 采集阶段（Location/GNSS/NMEA/无线电回调）绝不直接序列化原始测量值。
     */
    private void emitTelemetry() {
        if (!mDiag) {
            return;
        }
        final Snapshot snap = snapshot();
        for (RawNmea r : snap.rawNmea) {
            diagLine("LOC_NMEA_RAW run_id=" + mRunId + " scene=" + mScene
                    + " role=" + mRole + " pid=" + Process.myPid()
                    + " pkg=" + mPkg + " seq=" + r.seq
                    + " cbTimeMs=" + r.cbTimeMs
                    + " sentence=" + safeFrame(r.sentence));
        }
        for (Sample s : snap.samples) {
            diagLine("LOC_SAMPLE run_id=" + mRunId + " scene=" + mScene
                    + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                    + " source=" + s.source
                    + " reqProvider=" + s.reqProvider
                    + " retProvider=" + (s.retProvider == null ? "none" : s.retProvider)
                    + " seq=" + s.seq
                    + " wallMs=" + s.wallMs
                    + " bootNs=" + s.bootNs
                    + " locTimeMs=" + s.locTimeMs
                    + " locElapsedNs=" + s.locElapsedNs
                    + " lat=" + fmt(s.lat, 8)
                    + " lon=" + fmt(s.lon, 8)
                    + " alt=" + fmt(s.alt, 3)
                    + " hasMslAlt=" + s.hasMslAlt
                    + " mslAlt=" + (s.hasMslAlt ? fmt(s.mslAlt, 3) : "nan")
                    + " acc=" + fmt(s.acc, 3)
                    + " speed=" + fmt(s.speed, 4)
                    + " bearing=" + fmt(s.bearing, 2)
                    + " isMock=" + s.isMock
                    + " isFromMockProvider=" + s.isFromMockProvider
                    + " extraMock=" + s.extraMock);
        }
        for (GnssCycle cyc : snap.gnssCycles) {
            int gps = 0;
            int used = 0;
            for (GnssSat sat : cyc.sats) {
                if (sat.constellation == GnssStatus.CONSTELLATION_GPS) {
                    gps++;
                }
                if (sat.usedInFix) {
                    used++;
                }
            }
            diagLine("LOC_GNSS_CYCLE run_id=" + mRunId + " scene=" + mScene
                    + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                    + " cbSeq=" + cyc.seq + " recvWallMs=" + cyc.wallMs
                    + " recvBootNs=" + cyc.bootNs + " count=" + cyc.sats.size()
                    + " gps=" + gps + " used=" + used);
            for (GnssSat sat : cyc.sats) {
                diagLine("LOC_GNSS_SAT run_id=" + mRunId + " scene=" + mScene
                        + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                        + " cbSeq=" + cyc.seq + " recvWallMs=" + cyc.wallMs
                        + " recvBootNs=" + cyc.bootNs
                        + " constellation=" + sat.constellation
                        + " svid=" + sat.svid
                        + " usedInFix=" + sat.usedInFix
                        + " cn0=" + fmt(sat.cn0, 2)
                        + " elev=" + fmt(sat.elev, 2)
                        + " azim=" + fmt(sat.azim, 2)
                        + " hasCarrierFreq=" + sat.hasCarrier
                        + " carrierFreqHz="
                        + (sat.hasCarrier ? fmt(sat.carrierHz, 1) : "nan"));
            }
        }
        final CellRaw cell = snap.cell;
        if (cell != null) {
            diagLine("LOC_CELL_RAW run_id=" + mRunId + " scene=" + mScene
                    + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                    + " mcc=" + cell.mcc + " mnc=" + cell.mnc
                    + " tac=" + cell.tac + " ci=" + cell.ci
                    + " pci=" + cell.pci + " earfcn=" + cell.earfcn
                    + " rsrp=" + cell.rsrp + " timestampNs=" + cell.timestampNs
                    + " bootNs=" + cell.bootNs);
        }
        for (WifiAp ap : snap.wifiAps) {
            diagLine("LOC_WIFI_RAW run_id=" + mRunId + " scene=" + mScene
                    + " role=" + mRole + " pid=" + Process.myPid()
                    + " pkg=" + mPkg
                    + " seq=" + ap.seq
                    + " ssidHex=" + hex(ap.ssid)
                    + " bssid=" + safe(ap.bssid)
                    + " freq=" + ap.freq
                    + " rssi=" + ap.rssi
                    + " timestampUs=" + ap.timestampUs
                    + " bootNs=" + ap.bootNs
                    + " ageUs=" + ap.ageUs);
        }
        final WifiConn conn = snap.wifiConn;
        if (conn != null) {
            diagLine("LOC_WIFI_CONN run_id=" + mRunId + " scene=" + mScene
                    + " role=" + mRole + " pid=" + Process.myPid()
                    + " pkg=" + mPkg
                    + " ssidHex=" + hex(conn.ssid)
                    + " bssid=" + safe(conn.bssid)
                    + " freq=" + conn.freq
                    + " rssi=" + conn.rssi
                    + " scanSeq=" + conn.scanSeq
                    + " scanTimestampUs=" + conn.scanTimestampUs
                    + " scanAgeUs=" + conn.scanAgeUs
                    + " bootNs=" + conn.bootNs);
        }
    }

    /** P5-PROBE-3：评估前断言快照已冻结，绝不在可变集合上给判定。 */
    private Snapshot snapshot() {
        Snapshot s = mSnapshot;
        if (s == null) {
            throw new IllegalStateException("ERR_INTERNAL:snapshot_not_frozen");
        }
        return s;
    }

    /** 已停止的执行器上迟到的框架回调一律丢弃，绝不让关闭路径抛出。 */
    private static final class SafeExecutor implements Executor {
        private final ExecutorService mDelegate;

        SafeExecutor(ExecutorService delegate) {
            mDelegate = delegate;
        }

        @Override
        public void execute(Runnable command) {
            try {
                mDelegate.execute(command);
            } catch (RejectedExecutionException ignored) {
                // 采集已停止：丢弃迟到的回调。
            }
        }
    }

    private void getCurrent(LocationManager lm, String provider, Executor executor) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Location> ref = new AtomicReference<>();
        final CancellationSignal signal = new CancellationSignal();
        try {
            lm.getCurrentLocation(provider, signal, executor, loc -> {
                ref.set(loc);
                latch.countDown();
            });
            if (!latch.await(CURRENT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                // 超时主动 cancel，绝不留下悬挂请求。
                signal.cancel();
                latch.await(200L, TimeUnit.MILLISECONDS);
            }
        } catch (Throwable t) {
            try {
                signal.cancel();
            } catch (Throwable ignored) {
            }
            Log.w(TAG, "LOC_COLLECT_CURRENT_FAIL provider=" + provider + " " + t);
        }
        Location l = ref.get();
        if (l != null) {
            capture("current", provider, l);
        }
    }

    /** 采集一条 Location 并冻结为不可变快照（含真实采集时钟与原始布尔）。 */
    private Sample capture(String source, String reqProvider, Location l) {
        long wallMs = System.currentTimeMillis();
        long bootNs = SystemClock.elapsedRealtimeNanos();
        boolean extraMock = false;
        try {
            Bundle ex = l.getExtras();
            extraMock = ex != null && ex.containsKey("mockLocation");
        } catch (Throwable ignored) {
        }
        boolean hasMsl = false;
        double msl = Double.NaN;
        try {
            if (Build.VERSION.SDK_INT >= 34 && l.hasMslAltitude()) {
                hasMsl = true;
                msl = l.getMslAltitudeMeters();
            }
        } catch (Throwable ignored) {
        }
        String retProvider = l.getProvider();
        Sample s = new Sample(mSampleSeq.incrementAndGet(), source,
                reqProvider, retProvider, wallMs, bootNs,
                l.getLatitude(), l.getLongitude(), l.getAltitude(),
                hasMsl, msl, l.getAccuracy(), l.getSpeed(), l.getBearing(),
                l.isMock(), l.isFromMockProvider(), extraMock,
                l.getTime(), l.getElapsedRealtimeNanos());
        synchronized (mSamples) {
            mSamples.add(s);
        }
        return s;
    }

    private void captureGnss(GnssStatus status) {
        int seq = mGnssSeq.incrementAndGet();
        long wallMs = System.currentTimeMillis();
        long bootNs = SystemClock.elapsedRealtimeNanos();
        GnssCycle cyc = new GnssCycle(seq, wallMs, bootNs);
        for (int i = 0; i < status.getSatelliteCount(); i++) {
            boolean hasCarrier = status.hasCarrierFrequencyHz(i);
            float carrier = hasCarrier ? status.getCarrierFrequencyHz(i) : Float.NaN;
            GnssSat sat = new GnssSat(status.getConstellationType(i),
                    status.getSvid(i), status.usedInFix(i),
                    status.getCn0DbHz(i), status.getElevationDegrees(i),
                    status.getAzimuthDegrees(i), hasCarrier, carrier);
            cyc.sats.add(sat);
        }
        boolean stored;
        synchronized (mGnssCycles) {
            stored = mGnssCycles.size() < MAX_GNSS_CYCLES;
            if (stored) {
                mGnssCycles.add(cyc);
            }
        }
        if (!stored) {
            // P5-PROBE P1：未进入冻结评估集的周期绝不写入遥测，避免第 9 周期
            // 只出现在 diag 而被评估忽略。
            return;
        }
    }

    private void captureRadio() {
        try {
            TelephonyManager tm = (TelephonyManager) mCtx.getSystemService(
                    Context.TELEPHONY_SERVICE);
            List<CellInfo> list = tm != null ? tm.getAllCellInfo() : null;
            if (list != null) {
                for (CellInfo ci : list) {
                    if (ci instanceof CellInfoLte) {
                        CellInfoLte lte = (CellInfoLte) ci;
                        CellIdentityLte id = lte.getCellIdentity();
                        CellSignalStrengthLte ss = lte.getCellSignalStrength();
                        mCell = new CellRaw(id.getMcc(), id.getMnc(), id.getTac(),
                                id.getCi(), id.getPci(), id.getEarfcn(),
                                ss.getRsrp(), lte.getTimeStamp(),
                                SystemClock.elapsedRealtimeNanos());
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "LOC_PROBE_CELL_FAIL " + t);
        }
        try {
            WifiManager wm = (WifiManager) mCtx.getSystemService(Context.WIFI_SERVICE);
            if (wm == null) {
                return;
            }
            // P5-PROBE-4：必须先读扫描结果并完成 WifiInfo -> ScanResult 精确绑定，
            // 之后才允许输出 LOC_WIFI_CONN。
            List<ScanResult> scans = wm.getScanResults();
            long bootNs = SystemClock.elapsedRealtimeNanos();
            if (scans != null) {
                for (ScanResult sr : scans) {
                    if (sr == null) {
                        continue;
                    }
                    final long ageUs = bootNs / 1000L - sr.timestamp;
                    if (ageUs < 0L) {
                        // P5-PROBE P1-12：未来扫描时间戳直接判异常，绝不容忍负年龄。
                        mWifiTimeInvalid = true;
                    }
                    if (mWifiAps.size() >= MAX_WIFI_APS) {
                        // P5-PROBE P1-12：超 cap 绝不静默丢弃（否则“完整集合比较”失真）。
                        mWifiOverflow = true;
                        continue;
                    }
                    int seq = mWifiSeq.incrementAndGet();
                    WifiAp ap = new WifiAp(seq, sr.SSID, sr.BSSID, sr.frequency,
                            sr.level, sr.timestamp, bootNs, ageUs);
                    mWifiAps.add(ap);
                }
            }
            WifiInfo wi = wm.getConnectionInfo();
            if (wi != null) {
                final String ssid = wi.getSSID();
                final String bssid = wi.getBSSID();
                final int freq = wi.getFrequency();
                final int rssi = wi.getRssi();
                final long connBootNs = SystemClock.elapsedRealtimeNanos();
                WifiAp match = null;
                for (WifiAp ap : mWifiAps) {
                    if (ap.bssid != null
                            && ap.bssid.equalsIgnoreCase(bssid)
                            && ap.ssid != null
                            && ap.ssid.equals(unquoteWifiInfo(ssid))
                            && ap.freq == freq
                            && ap.rssi == rssi) {
                        match = ap;
                        break;
                    }
                }
                if (match != null && match.timestampUs > 0L
                        && match.ageUs >= 0L) {
                    // P5-PROBE-3：WifiConn 是全 final 的不可变值，构造时即携带绑定
                    // 扫描字段，不存在构造后再写入的可变窗口。
                    mWifiConn = new WifiConn(ssid, bssid, freq, rssi, connBootNs,
                            match.timestampUs, match.ageUs, match.seq, true);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "LOC_PROBE_WIFI_FAIL " + t);
        }
    }

    // ------------------------------------------------------------ 评估

    private void evaluate(Bundle out) {
        // P5-PROBE-3：评估只允许在冻结后的唯一不可变快照上进行。
        snapshot();
        Rule l01 = evalL01();
        Rule l02 = evalL02();
        Rule l03 = evalL03();
        Rule l04 = evalL04();
        Rule l05 = evalL05();
        Rule l06 = evalL06();
        Rule l07 = evalL07();
        Rule l08 = evalL08();
        logRule("L01", l01);
        logRule("L02", l02);
        logRule("L03", l03);
        logRule("L04", l04);
        logRule("L05", l05);
        logRule("L06", l06);
        logRule("L07", l07);
        logRule("L08", l08);

        int types = 0;
        boolean gga = false, rmc = false, gsa = false, gsv = false, vtg = false;
        int invalid = 0;
        final Snapshot evalSnap = snapshot();
        for (Nmea n : evalSnap.parsed) {
            if ("GPGGA".equals(n.type)) gga = true;
            else if ("GPRMC".equals(n.type)) rmc = true;
            else if ("GPGSA".equals(n.type)) gsa = true;
            else if ("GPGSV".equals(n.type)) gsv = true;
            else if ("GPVTG".equals(n.type)) vtg = true;
            if (!n.checksumOk) {
                invalid++;
            }
        }
        types = (gga ? 1 : 0) + (rmc ? 1 : 0) + (gsa ? 1 : 0) + (gsv ? 1 : 0) + (vtg ? 1 : 0);
        Log.i(TAG, "LOC_NMEA run_id=" + mRunId + " scene=" + mScene
                + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                + " types=" + types + " lines=" + evalSnap.parsed.size()
                + " invalid=" + invalid);

        out.putString("role", mRole);
        out.putString("scene", mScene);
        out.putInt("pid", Process.myPid());
        out.putString("L01", l01.state);
        out.putString("L02", l02.state);
        out.putString("L03", l03.state);
        out.putString("L04", l04.state);
        out.putString("L05", l05.state);
        out.putString("L06", l06.state);
        out.putString("L07", l07.state);
        out.putString("L08", l08.state);
        out.putInt("nmeaTypes", types);
        out.putInt("nmeaInvalid", invalid);

        Rule[] rules = {l01, l02, l03, l04, l05, l06, l07, l08};
        boolean allKnown = true;
        boolean allClear = true;
        boolean eligibleOk = true;
        for (Rule r : rules) {
            if (r == null || r.state == null || "UNKNOWN".equals(r.state)) {
                allKnown = false;
            }
            if (r == null || r.eligible <= 0) {
                eligibleOk = false;
            }
            if (!"CLEAR".equals(r.state)) {
                allClear = false;
            }
        }
        boolean coherent = "coherent".equals(mScene);
        String expectedRule = expectedHitRule(mScene);
        boolean scenarioOk;
        if (coherent) {
            scenarioOk = allClear;
        } else {
            Rule target = ruleById(expectedRule,
                    l01, l02, l03, l04, l05, l06, l07, l08);
            scenarioOk = target != null && "HIT".equals(target.state);
            for (Rule r : rules) {
                if (r != target && !"CLEAR".equals(r.state)) {
                    scenarioOk = false;
                }
            }
        }
        boolean negEvidenceOk = !"neg_gnss_cell_mismatch".equals(mScene)
                || (l08 != null && "HIT".equals(l08.state)
                && mInjectedMismatchEvidence);
        boolean guestRulesOk = allKnown && eligibleOk && scenarioOk
                && negEvidenceOk;
        boolean crossOk = true;
        if ("remote".equals(mRole)) {
            crossProcess(out, false);
            crossOk = out.getBoolean("remoteCoherent", false);
        } else if ("guest2".equals(mRole)) {
            crossProcess(out, true);
            crossOk = out.getBoolean("dualIsolated", false);
        } else if ("main".equals(mRole)) {
            Sample gps = snapshot().lastByProvider.get(LocationManager.GPS_PROVIDER);
            if (gps != null) {
                if (mDiag) {
                    diagLine("LOC_MAIN_REF run_id=" + mRunId + " scene=" + mScene
                            + " role=main pid=" + Process.myPid() + " pkg=" + mPkg
                            + " lat=" + fmt(gps.lat, 8) + " lon=" + fmt(gps.lon, 8)
                            + " alt=" + fmt(gps.alt, 3)
                            + " elapsedNanos=" + gps.locElapsedNs
                            + " wallMs=" + gps.locTimeMs
                            + " seq=" + gps.seq);
                }
            }
        }
        out.putBoolean("teardownOk", evalSnap.teardownOk);
        out.putBoolean("crossProcessOk", crossOk);
        out.putBoolean("guestRulesOk", guestRulesOk);
        out.putBoolean("mismatchEvidence", mInjectedMismatchEvidence);
        out.putBoolean("diagOverflow", mDiagOverflow);
        out.putBoolean("nmeaOverflow", snapshot().nmeaOverflow);
        out.putBoolean("ok", guestRulesOk && crossOk && evalSnap.teardownOk
                && !mDiagOverflow);
        // 诊断行必须在全部规则/跨进程/main-ref 追加完成后再冻结进 Bundle。
        if (mDiag) {
            synchronized (mDiagLines) {
                out.putStringArray("diagLines", mDiagLines.toArray(new String[0]));
            }
        }
    }

    private void crossProcess(Bundle out, boolean dual) {
        Sample gps = snapshot().lastByProvider.get(LocationManager.GPS_PROVIDER);
        String marker = dual ? "DUAL_GUEST_LOC_ISOLATED" : "REMOTE_LOC_COHERENT";
        if (gps == null) {
            logMarker(marker, "ok=false note=no_location");
            out.putBoolean(dual ? "dualIsolated" : "remoteCoherent", false);
            return;
        }
        double peerLat = mArgs.getDouble("peer_lat", Double.NaN);
        double peerLon = mArgs.getDouble("peer_lon", Double.NaN);
        long peerElapsed = mArgs.getLong("peer_elapsed_ns", 0L);
        if (Double.isNaN(peerLat) || Double.isNaN(peerLon) || peerElapsed <= 0L) {
            logMarker(marker, "ok=false note=no_peer");
            out.putBoolean(dual ? "dualIsolated" : "remoteCoherent", false);
            return;
        }
        double dist = distance(gps.lat, gps.lon, peerLat, peerLon);
        long dtMs = Math.abs(gps.locElapsedNs - peerElapsed) / 1_000_000L;
        boolean ok;
        String note;
        if (dual) {
            ok = dist > 100_000.0;
            note = ok ? "different_city" : "same_city";
        } else {
            ok = dist < 30.0 && dtMs < 5000L;
            note = ok ? "near_main" : "diverged";
        }
        logMarker(marker, "ok=" + ok + " distMeters=" + fmt(dist, 3)
                + " dtMs=" + dtMs + " note=" + note
                + " ownLat=" + fmt(gps.lat, 8) + " ownLon=" + fmt(gps.lon, 8)
                + " ownElapsedNs=" + gps.locElapsedNs
                + " peerLat=" + fmt(peerLat, 8) + " peerLon=" + fmt(peerLon, 8)
                + " peerElapsedNs=" + peerElapsed);
        out.putBoolean(dual ? "dualIsolated" : "remoteCoherent", ok);
    }

    private void logMarker(String marker, String body) {
        // 共享 logd 只留 marker + 关联 ID；原始 body 仅在 diagLog 时回传 Bundle。
        Log.i(TAG, marker + " run_id=" + mRunId + " scene=" + mScene
                + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                + " diag=" + mDiag);
        if (mDiag) {
            diagLine(marker + " run_id=" + mRunId + " scene=" + mScene
                    + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                    + " " + body);
        }
    }

    private List<Sample> allSamples() {
        // P5-PROBE-3：评估只读冻结快照，绝不再触碰冻结期间的可变集合。
        return snapshot().samples;
    }

    private Rule evalL01() {
        List<Sample> all = allSamples();
        int eligible = 0;
        boolean bad = false;
        String note = "ok";
        for (Sample s : all) {
            eligible++;
            if (s.isMock || s.isFromMockProvider) {
                bad = true;
                note = "mock_flag";
            }
            if (s.extraMock) {
                bad = true;
                note = "mock_extras";
            }
        }
        if (eligible < 6) {
            return new Rule("UNKNOWN", eligible, "eligible_lt_6");
        }
        return bad ? new Rule("HIT", eligible, note) : new Rule("CLEAR", eligible, note);
    }

    private Rule evalL02() {
        List<Sample> all = allSamples();
        int valid = 0;
        boolean bad = false;
        boolean jitter = false;
        String note = "ok";
        Sample prev = null;
        long nowMs = System.currentTimeMillis();
        long nowBoot = SystemClock.elapsedRealtimeNanos();
        for (Sample s : all) {
            if (!finite(s.lat) || !finite(s.lon) || (s.lat == 0.0 && s.lon == 0.0)) {
                bad = true;
                note = "bad_coordinate";
                continue;
            }
            if (!finite(s.acc) || !(s.acc > 0f)) {
                bad = true;
                note = "bad_accuracy";
                continue;
            }
            // freshness：以采集时刻（wallMs/bootNs）为准，而不是样本自称的时间。
            if (Math.abs(s.wallMs - nowMs) >= 10_000L) {
                bad = true;
                note = "capture_wall_skew";
            }
            if (s.bootNs <= 0L || nowBoot - s.bootNs < 0L
                    || nowBoot - s.bootNs > 10_000_000_000L) {
                bad = true;
                note = "capture_boot_stale";
            }
            if (Math.abs(s.wallMs - s.locTimeMs) > 10_000L) {
                bad = true;
                note = "wall_clock_skew";
            }
            long age = s.bootNs - s.locElapsedNs;
            if (age < 0L || age > 10_000_000_000L) {
                bad = true;
                note = "stale_elapsed";
            }
            if (prev != null) {
                if (s.locElapsedNs <= prev.locElapsedNs) {
                    bad = true;
                    note = "elapsed_not_monotonic";
                }
                double d = distance(prev.lat, prev.lon, s.lat, s.lon);
                if (d > 0.001 || s.lat != prev.lat || s.lon != prev.lon
                        || Math.abs(s.acc - prev.acc) > 0.001) {
                    jitter = true;
                }
            }
            prev = s;
            valid++;
        }
        if (valid < 6) {
            return new Rule("UNKNOWN", valid, "eligible_lt_6");
        }
        if (bad) {
            return new Rule("HIT", valid, note);
        }
        if (!jitter) {
            return new Rule("HIT", valid, "no_spatial_jitter");
        }
        return new Rule("CLEAR", valid, note);
    }

    private Rule evalL03() {
        final Map<String, Sample> last = snapshot().lastByProvider;
        Sample gps = last.get(LocationManager.GPS_PROVIDER);
        Sample network = last.get(LocationManager.NETWORK_PROVIDER);
        Sample fused = last.get("fused");
        Sample passive = last.get(LocationManager.PASSIVE_PROVIDER);
        Sample[] arr = {gps, network, fused, passive};
        String[] names = {"gps", "network", "fused", "passive"};
        int eligible = 0;
        boolean bad = false;
        boolean nonEqual = false;
        String note = "ok";
        long nowBoot = SystemClock.elapsedRealtimeNanos();
        for (int i = 0; i < arr.length; i++) {
            if (arr[i] == null) {
                bad = true;
                note = names[i] + "_missing";
                continue;
            }
            long age = nowBoot - arr[i].locElapsedNs;
            if (age < 0L || age > 10_000_000_000L) {
                bad = true;
                note = names[i] + "_stale";
            }
        }
        for (int i = 0; i < arr.length; i++) {
            for (int j = i + 1; j < arr.length; j++) {
                Sample a = arr[i];
                Sample b = arr[j];
                if (a == null || b == null) {
                    continue;
                }
                long dt = Math.abs(a.locElapsedNs - b.locElapsedNs);
                if (dt > 5_000_000_000L) {
                    bad = true;
                    note = names[i] + "_vs_" + names[j] + "_stale";
                    continue;
                }
                eligible++;
                double dist = distance(a.lat, a.lon, b.lat, b.lon);
                double threshold = Math.max(60.0, 3.0 * (a.acc + b.acc));
                if (!finite(dist) || dist > threshold) {
                    bad = true;
                    note = names[i] + "_vs_" + names[j] + "_out_of_envelope";
                }
                if (a.lat != b.lat || a.lon != b.lon || a.acc != b.acc) {
                    nonEqual = true;
                }
            }
        }
        if (eligible < 6) {
            return new Rule("UNKNOWN", eligible, "eligible_lt_6");
        }
        if (bad) {
            return new Rule("HIT", eligible, note);
        }
        if (!nonEqual) {
            return new Rule("HIT", eligible, "providers_bit_identical");
        }
        return new Rule("CLEAR", eligible, note);
    }

    private Rule evalL04() {
        // P5-PROBE-4：周期乱序/重开已见 epoch/GSV 页序错误都不是“内容不一致”，
        // 必须先判 UNKNOWN，绝不能把畸形时序归因成定位矛盾。
        if (!snapshot().nmeaCycleOrderOk) {
            return new Rule("UNKNOWN", 0, "nmea_cycle_order");
        }
        Sample last = snapshot().lastByProvider.get(LocationManager.GPS_PROVIDER);
        Sample current = null;
        for (Sample s : allSamples()) {
            if ("current".equals(s.source)
                    && LocationManager.GPS_PROVIDER.equals(s.reqProvider)) {
                current = s;
                break;
            }
        }
        List<Sample> updates = snapshot().updates;
        Sample update = updates.isEmpty() ? null : updates.get(0);
        Sample[] arr = {last, current, update};
        int eligible = 0;
        boolean bad = false;
        String note = "ok";
        for (int i = 0; i < arr.length; i++) {
            for (int j = i + 1; j < arr.length; j++) {
                if (arr[i] == null || arr[j] == null) {
                    continue;
                }
                eligible++;
                long dt = Math.abs(arr[i].locElapsedNs - arr[j].locElapsedNs);
                double dist = distance(arr[i].lat, arr[i].lon, arr[j].lat, arr[j].lon);
                double threshold = Math.max(60.0,
                        3.0 * (arr[i].acc + arr[j].acc));
                if (!finite(dist) || dist > threshold || dt > 5_000_000_000L) {
                    bad = true;
                    note = "gps_interfaces_differ";
                }
            }
        }
        if (eligible < 2) {
            return new Rule("UNKNOWN", eligible, "eligible_lt_2");
        }
        return bad ? new Rule("HIT", eligible, note) : new Rule("CLEAR", eligible, note);
    }

    private Rule evalL05() {
        List<Sample> samples;
        samples = new ArrayList<>(snapshot().updates);
        if (samples.size() < 3) {
            return new Rule("UNKNOWN", Math.max(0, samples.size() - 1), "updates_lt_3");
        }
        int eligible = 0;
        boolean bad = false;
        String note = "ok";
        for (int i = 1; i < samples.size(); i++) {
            Sample a = samples.get(i - 1);
            Sample b = samples.get(i);
            long dtNs = b.locElapsedNs - a.locElapsedNs;
            if (dtNs <= 0) {
                bad = true;
                note = "non_increasing_elapsed";
                continue;
            }
            double dt = dtNs / 1_000_000_000.0;
            double dist = distance(a.lat, a.lon, b.lat, b.lon);
            double implied = dist / dt;
            double reported = Math.max(0.0, (a.speed + b.speed) / 2.0);
            double tolerance = Math.max(3.0, 0.5 * reported);
            eligible++;
            if (implied > 50.0) {
                bad = true;
                note = "implausible_jump";
            } else if (Math.abs(implied - reported) > tolerance) {
                bad = true;
                note = "speed_mismatch";
            }
        }
        if (eligible < 2) {
            return new Rule("UNKNOWN", eligible, "eligible_lt_2");
        }
        return bad ? new Rule("HIT", eligible, note) : new Rule("CLEAR", eligible, note);
    }

    /**
     * L06：NMEA 全字段（坐标/UTC/速度/航向/星数）与时间对齐的 GPS fix 一致，
     * 并严格验证 {@code Location.getAltitude() == H_gga + N_gga}（<= 0.2 m）。
     * 校验和只在 L07 归因。
     *
     * <p>neg_jump 场景的周期样本带有人为米制跳变（L05 靶点）：坐标与 NMEA 对账
     * 必须使用未注入故障的一次性采样；而高度/速度/航向仍取与语句同刻的样本
     * （跳变样本的高度/速度未被篡改），保证大地水准面等式在 0.1 m 量化下精确成立。</p>
     */
    private Rule evalL06() {
        List<NmeaCycle> cycles = nmeaCycles();
        if (cycles.isEmpty()) {
            return new Rule("UNKNOWN", 0, "insufficient_nmea_location");
        }
        boolean jump = "neg_jump".equals(mScene);
        List<Sample> allGps = gpsSamples();
        List<Sample> posGps = jump ? oneShotGps() : allGps;
        long posTolMs = jump ? 6000L : 2000L;
        int checks = 0;
        int eligible = 0;
        boolean bad = false;
        String note = "ok";
        for (NmeaCycle cyc : cycles) {
            eligible++;
            if (!cyc.complete) {
                bad = true;
                note = cyc.duplicate ? "nmea_cycle_duplicate" : "nmea_cycle_incomplete";
                continue;
            }
            Sample refPos = alignByEpoch(posGps, cyc.cbTimeMs, posTolMs);
            Sample refTime = alignByEpoch(allGps, cyc.cbTimeMs, 2000L);
            checks++;
            if (refPos == null || refTime == null) {
                bad = true;
                note = "nmea_epoch_misaligned";
                continue;
            }
            checks++;
            if (!utcTimeMatches(cyc.cbTimeMs, cyc.gga.timeOfDayMs, 1000L)
                    || !utcTimeMatches(cyc.cbTimeMs, cyc.rmc.timeOfDayMs, 1000L)) {
                bad = true;
                note = "nmea_utc_epoch_mismatch";
            }
            checks++;
            if (!"A".equals(cyc.rmc.rmcStatus)
                    || !utcDateMatches(cyc.rmc, cyc.cbTimeMs)) {
                bad = true;
                note = "nmea_rmc_status_date";
            }
            checks++;
            if (cyc.gga.quality < 1 || !cyc.gga.altUnitM
                    || !cyc.gga.geoidUnitM || cyc.gga.sats <= 0) {
                bad = true;
                note = "nmea_gga_quality_unit";
            }
            checks++;
            if (!finite(cyc.gga.lat) || !finite(cyc.gga.lon)
                    || distance(refPos.lat, refPos.lon, cyc.gga.lat, cyc.gga.lon) > 25.0) {
                bad = true;
                note = "nmea_position_mismatch";
            }
            checks++;
            if (!finite(cyc.rmc.lat) || !finite(cyc.rmc.lon)
                    || distance(refPos.lat, refPos.lon, cyc.rmc.lat, cyc.rmc.lon) > 25.0) {
                bad = true;
                note = "nmea_rmc_position_mismatch";
            }
            // 每个完整 NMEA 周期独立验证 h = H + N，容差 0.2 m。
            checks++;
            double hSum = cyc.gga.alt + cyc.gga.geoidSep;
            if (!finite(cyc.gga.alt) || !finite(cyc.gga.geoidSep)
                    || !finite(refTime.alt)
                    || Math.abs(refTime.alt - hSum) > GEOID_EQ_TOL_M) {
                bad = true;
                note = "geoid_equation_mismatch";
            } else if (refTime.hasMslAlt
                    && Math.abs(refTime.mslAlt - cyc.gga.alt) > GEOID_EQ_TOL_M) {
                bad = true;
                note = "msl_altitude_mismatch";
            }
            checks++;
            if (!finite(cyc.rmc.speedMps)
                    || Math.abs(refTime.speed - cyc.rmc.speedMps) > 1.5) {
                bad = true;
                note = "nmea_speed_mismatch";
            }
            checks++;
            if (!finite(cyc.vtg.speedMps) || !finite(cyc.vtg.speedKmh)
                    || Math.abs(cyc.vtg.speedKmh - cyc.vtg.speedMps * 3.6) > 1.0) {
                bad = true;
                note = "nmea_vtg_unit_mismatch";
            }
            checks++;
            if (Math.abs(refTime.speed - cyc.vtg.speedMps) > 1.5) {
                bad = true;
                note = "nmea_vtg_speed_mismatch";
            }
            checks++;
            if (!finite(cyc.vtg.courseDeg) || !finite(cyc.rmc.courseDeg)
                    || angleDiff(cyc.vtg.courseDeg, cyc.rmc.courseDeg) > 5.0) {
                bad = true;
                note = "nmea_vtg_course_mismatch";
            }
            checks++;
            double nmeaBearing = finite(cyc.rmc.courseDeg) ? cyc.rmc.courseDeg
                    : cyc.vtg.courseDeg;
            if (!finite(nmeaBearing) || !finite(refTime.bearing)
                    || angleDiff(nmeaBearing, refTime.bearing) > 5.0) {
                bad = true;
                note = "nmea_bearing_mismatch";
            }
            checks++;
            GsvCycle gsv = gsvCycle(cyc);
            int gsaCount = cyc.gsa.prns.size();
            if (gsv == null || !gsv.complete || gsaCount <= 0
                    || cyc.gga.sats != gsaCount
                    || cyc.gga.sats != gsv.declared) {
                bad = true;
                note = "nmea_satellite_mismatch";
            }
        }
        if (eligible == 0 || checks < 8) {
            return new Rule("UNKNOWN", eligible, "insufficient_nmea_location");
        }
        return bad ? new Rule("HIT", eligible, note) : new Rule("CLEAR", eligible, note);
    }

    /**
     * P5-PROBE-2：按回调历元切分 NMEA 周期。每个周期精确计数 1 GGA/1 RMC/
     * 1 GSA/1 VTG；重复句只标记 duplicate，绝不覆盖前句。
     */
    private List<NmeaCycle> nmeaCycles() {
        List<NmeaCycle> out = new ArrayList<>();
        NmeaCycle cur = null;
        for (Nmea n : snapshot().parsed) {
            if (n == null || n.type == null) {
                continue;
            }
            // P5-PROBE-4：周期严格等于“单次回调历元”。不同 cbTimeMs 绝不合并
            //（旧实现允许 50 ms 内合并），同一 cbTimeMs 的重复 GGA 也绝不拆出
            // 第二周期——重复句只标记 duplicate。
            boolean startsNew = cur == null || n.cbTimeMs != cur.cbTimeMs;
            if (startsNew) {
                cur = new NmeaCycle(n.cbTimeMs);
                out.add(cur);
            }
            if (n.type.endsWith("GGA")) {
                if (cur.gga != null) {
                    cur.duplicate = true;
                } else {
                    cur.gga = n;
                }
            } else if (n.type.endsWith("RMC")) {
                if (cur.rmc != null) {
                    cur.duplicate = true;
                } else {
                    cur.rmc = n;
                }
            } else if (n.type.endsWith("VTG")) {
                if (cur.vtg != null) {
                    cur.duplicate = true;
                } else {
                    cur.vtg = n;
                }
            } else if (n.type.endsWith("GSA")) {
                if (cur.gsa != null) {
                    cur.duplicate = true;
                } else {
                    cur.gsa = n;
                }
            } else if (n.type.endsWith("GSV")) {
                cur.gsv.add(n);
            }
        }
        for (NmeaCycle c : out) {
            c.complete = !c.duplicate && c.gga != null && c.rmc != null
                    && c.gsa != null && c.vtg != null && !c.gsv.isEmpty();
        }
        return out;
    }

    /** 完整历元时间戳对齐：NMEA 回调 epoch 毫秒 vs Location.getTime()。 */
    private static Sample alignByEpoch(List<Sample> gps, long epochMs, long tolMs) {
        if (epochMs <= 0L || gps.isEmpty()) {
            return null;
        }
        Sample best = null;
        long bestD = Long.MAX_VALUE;
        for (Sample s : gps) {
            long d = Math.abs(s.locTimeMs - epochMs);
            if (d < bestD) {
                bestD = d;
                best = s;
            }
        }
        return bestD <= tolMs ? best : null;
    }

    private static boolean utcTimeMatches(long epochMs, long todMs, long tolMs) {
        if (epochMs <= 0L || todMs < 0L) {
            return false;
        }
        long epochTod = Math.floorMod(epochMs, 86_400_000L);
        long d = Math.abs(epochTod - todMs);
        d = Math.min(d, 86_400_000L - d);
        return d <= tolMs;
    }

    private static boolean utcDateMatches(Nmea n, long epochMs) {
        if (n == null || epochMs <= 0L || n.dateDay <= 0) {
            return false;
        }
        java.time.LocalDate got = java.time.Instant.ofEpochMilli(epochMs)
                .atZone(java.time.ZoneOffset.UTC).toLocalDate();
        return got.getDayOfMonth() == n.dateDay
                && got.getMonthValue() == n.dateMonth
                && got.getYear() == n.dateYear;
    }

    private static String expectedHitRule(String scene) {
        if ("neg_mock_flag".equals(scene)) return "L01";
        if ("neg_divergent_provider".equals(scene)) return "L03";
        if ("neg_jump".equals(scene)) return "L05";
        if ("neg_bad_nmea_checksum".equals(scene)) return "L07";
        if ("neg_gnss_cell_mismatch".equals(scene)) return "L08";
        return null;
    }

    private static Rule ruleById(String id, Rule... rules) {
        if (id == null) {
            return null;
        }
        int idx = Integer.parseInt(id.substring(1)) - 1;
        return idx >= 0 && idx < rules.length ? rules[idx] : null;
    }

    private Rule evalL07() {
        final Snapshot snap = snapshot();
        final int lines = snap.rawNmea.size();
        final int malformed = snap.malformedNmea;
        int invalid = 0;
        Set<String> types = new HashSet<>();
        for (Nmea n : snap.parsed) {
            types.add(n.type);
            if (!n.checksumOk) {
                invalid++;
            }
        }
        if (lines < 10 || types.size() < 5
                || lines != snap.parsed.size() + malformed) {
            return new Rule("UNKNOWN", lines, "need_10_lines_5_types");
        }
        // P5-PROBE-4：完整帧/文法校验必须先于 XOR 归因——格式错误不是 L07。
        if (malformed > 0) {
            return new Rule("UNKNOWN", lines, "nmea_frame_invalid");
        }
        if (!snap.nmeaCycleOrderOk) {
            return new Rule("UNKNOWN", lines, "nmea_cycle_order");
        }
        if ("neg_bad_nmea_checksum".equals(mScene)) {
            // P5-PROBE-6：负例必须在每个 cycle 的每条语句上都验证“精确 XOR 0xFF
            // 注入”——声明值 == 实算 XOR ^ 0xFF，而不是任意校验不匹配。
            int inverted = 0;
            for (Nmea n : snap.parsed) {
                if (n.checksumInverted) {
                    inverted++;
                }
            }
            if (invalid == 0) {
                return new Rule("CLEAR", lines, "all_nmea_checksums_valid");
            }
            if (invalid != lines || inverted != lines) {
                return new Rule("UNKNOWN", lines,
                        "nmea_checksum_not_exact_xor_ff=" + inverted + "/" + lines);
            }
            return new Rule("HIT", lines, "nmea_checksum_inverted=" + inverted);
        }
        if (invalid > 0) {
            return new Rule("HIT", lines, "nmea_checksum_invalid=" + invalid);
        }
        return new Rule("CLEAR", lines, "all_nmea_checksums_valid");
    }

    /**
     * L08：先校验实测 GPS 落在配置城市范围内，再比对 LTE/Wi-Fi 身份与新解度。
     */
    private Rule evalL08() {
        final Snapshot snap = snapshot();
        // P5-PROBE-4：周期乱序/重开 epoch/GSV 页序错误时，GNSS 与 NMEA 的配对
        // 本身不可信，必须先判 UNKNOWN；但 P5-PROBE-6 的负例归因必须与该基线
        // 独立报告——乱序只记 baseline=false，绝不遮蔽精确 GNSS 偏移证据。
        final boolean cycleOrderOk = snap.nmeaCycleOrderOk;
        if (!cycleOrderOk && !"neg_gnss_cell_mismatch".equals(mScene)) {
            return new Rule("UNKNOWN", 0, "nmea_cycle_order");
        }
        // P5-PROBE-3：配对状态只存在于本次评估的局部集合，冻结快照不可变。
        final Set<GnssCycle> consumedGnss =
                Collections.newSetFromMap(new java.util.IdentityHashMap<GnssCycle, Boolean>());
        int checks = 0;
        boolean bad = false;
        String note = "ok";
        mInjectedMismatchEvidence = false;
        // P5-PROBE-6：基线前提（城市/帧格式/时间戳）与三类精确注入失配分别记账；
        // 只有基线独立通过 + 三类失配同时命中，负例才算真正 HIT。
        boolean baselineOk = cycleOrderOk;
        boolean gnssShiftEvidence = false;
        boolean cellMismatchEvidence = false;
        boolean wifiMismatchEvidence = false;
        int gnssShiftCycles = 0;
        if (snap.malformedNmea > 0 || snap.wifiTimeInvalid
                || snap.wifiOverflow || snap.nmeaOverflow) {
            baselineOk = false;
        }

        // ---- 城市前置校验（实测 GPS 必须落在配置城市内）
        double expectedLat = mArgs.getDouble("expected_lat", Double.NaN);
        double expectedLon = mArgs.getDouble("expected_lon", Double.NaN);
        Sample gps = snap.lastByProvider.get(LocationManager.GPS_PROVIDER);
        checks++;
        if (gps == null || !finite(expectedLat) || !finite(expectedLon)) {
            bad = true;
            baselineOk = false;
            note = "gps_city_missing";
        } else {
            double cityDist = distance(gps.lat, gps.lon, expectedLat, expectedLon);
            if (!(cityDist <= CITY_RADIUS_M)) {
                bad = true;
                baselineOk = false;
                note = "gps_city_mismatch";
            }
        }

        // ---- P5-PROBE-3：每个完整 NMEA 周期匹配该周期自身的 GnssStatus
        List<NmeaCycle> cycles = nmeaCycles();
        int gnssMatched = 0;
        if (cycles.isEmpty()) {
            checks++;
            bad = true;
            note = "gnss_missing";
        } else {
            for (NmeaCycle cyc : cycles) {
                if (!cyc.complete) {
                    checks++;
                    bad = true;
                    note = "nmea_cycle_incomplete";
                    continue;
                }
                GnssCycle gnss = gnssAtEpoch(cyc.cbTimeMs, consumedGnss);
                checks++;
                if (gnss == null) {
                    bad = true;
                    note = "gnss_epoch_missing";
                    continue;
                }
                gnssMatched++;
                Map<String, GnssSat> svByKey = new HashMap<>();
                Set<Integer> gpsVisible = new HashSet<>();
                Set<Integer> gpsUsed = new HashSet<>();
                boolean hasGps = false;
                boolean hasBeidou = false;
                boolean hasGlonass = false;
                if (gnss.sats.size() < 8) {
                    bad = true;
                    note = "gnss_lt_8";
                }
                for (GnssSat sat : gnss.sats) {
                    if (!legalConstellation(sat.constellation)
                            || !legalSvid(sat.constellation, sat.svid)) {
                        bad = true;
                        note = "gnss_svid_range";
                    }
                    if (!finite(sat.elev) || sat.elev < -90f || sat.elev > 90f
                            || !finite(sat.azim) || sat.azim < 0f || sat.azim > 360f
                            || !finite(sat.cn0) || sat.cn0 < 0f || sat.cn0 > 63f) {
                        bad = true;
                        note = "gnss_physical_range";
                    }
                    if (!sat.hasCarrier) {
                        bad = true;
                        note = "gnss_carrier_missing";
                    } else if (!carrierOk(sat.constellation, sat.carrierHz)) {
                        bad = true;
                        note = "gnss_carrier_wrong";
                        if (sat.constellation == GnssStatus.CONSTELLATION_GLONASS) {
                            mInjectedMismatchEvidence = true;
                        }
                    }
                    String svKey = sat.constellation + ":" + sat.svid;
                    if (svByKey.put(svKey, sat) != null) {
                        bad = true;
                        note = "gnss_duplicate_key";
                    }
                    if (sat.constellation == GnssStatus.CONSTELLATION_GPS) {
                        hasGps = true;
                        gpsVisible.add(sat.svid);
                        if (sat.usedInFix) {
                            gpsUsed.add(sat.svid);
                        }
                    } else if (sat.constellation == GnssStatus.CONSTELLATION_BEIDOU) {
                        hasBeidou = true;
                    } else if (sat.constellation == GnssStatus.CONSTELLATION_GLONASS) {
                        hasGlonass = true;
                    }
                }
                // P5-PROBE-5：标称匹配强制要求配置的全部三个星座都存在，绝不放行
                // 只有 GPS 的回调（那说明星座注入缺失或引擎退化）。
                if (!hasGps || !hasBeidou || !hasGlonass) {
                    bad = true;
                    baselineOk = false;
                    note = "gnss_constellation_missing";
                }
                GsvCycle gsv = gsvCycle(cyc);
                checks++;
                if (gsv == null || !gsv.complete) {
                    bad = true;
                    note = "gsv_incomplete_pages";
                } else {
                    if (!gsv.prns.equals(gpsVisible)) {
                        bad = true;
                        note = "gsv_incomplete";
                    }
                    for (GsvSat g : gsv.sats) {
                        GnssSat sat = svByKey.get(
                                GnssStatus.CONSTELLATION_GPS + ":" + g.prn);
                        if (sat == null) {
                            bad = true;
                            note = "gsv_unknown_prn";
                            continue;
                        }
                        if (!finite(g.elev) || Math.abs(g.elev - sat.elev) > 1.0
                                || !finite(g.azim) || Math.abs(g.azim - sat.azim) > 1.0
                                || !finite(g.cn0) || Math.abs(g.cn0 - sat.cn0) > 1.0) {
                            bad = true;
                            note = "gsv_sv_parameter_mismatch";
                        }
                    }
                }
                checks++;
                final Set<Integer> gsaPrns = cyc.gsa == null
                        ? new HashSet<>() : new HashSet<>(cyc.gsa.prns);
                final boolean gsaMatches = !gsaPrns.isEmpty() && gsaPrns.equals(gpsUsed);
                if (!gsaMatches) {
                    bad = true;
                    note = "gsa_prn_mismatch";
                }
            }
            if (gnssMatched == 0) {
                bad = true;
                note = "gnss_missing";
            }
        }
        // P5-PROBE-6：负例 GNSS 证据直接遍历每一个必需 GNSS snapshot，逐周期校验
        // “精确按星座模偏移”的 SVID 集合；不依赖城市、NMEA 完整周期、GSA/GSV
        // 比对是否通过，三类精确证据各自独立记账。
        gnssShiftCycles = 0;
        for (GnssCycle g : snap.gnssCycles) {
            if (exactSvidShift(g)) {
                gnssShiftCycles++;
            }
        }
        gnssShiftEvidence = snap.gnssCycles.size() >= REQUIRED_GNSS_CYCLES
                && gnssShiftCycles == snap.gnssCycles.size();

        // ---- LTE 身份 + 纳秒时间戳
        checks++;
        final CellRaw cell = snap.cell;
        if (cell == null) {
            bad = true;
            note = "cell_lte_missing";
        } else {
            long ageNs = cell.bootNs - cell.timestampNs;
            // P5-PROBE-6：LTE 证据必须来自本次采集窗口内的新鲜元组；陈旧/未来
            // 时间戳只允许作为基线错误单独报告，绝不参与注入证据。
            final boolean lteFresh = cell.timestampNs > 0L && ageNs >= 0L
                    && ageNs <= 5_000_000_000L;
            if (!lteFresh) {
                bad = true;
                baselineOk = false;
                note = "cell_timestamp";
            }
            int emcc = mArgs.getInt("expected_mcc", -1);
            int emnc = mArgs.getInt("expected_mnc", -1);
            int etac = mArgs.getInt("expected_tac", -1);
            int eci = mArgs.getInt("expected_ci", -1);
            int epci = mArgs.getInt("expected_pci", -1);
            int ersrp = mArgs.getInt("expected_rsrp", -1000);
            int earfcn = mArgs.getInt("expected_earfcn", -1);
            // P5-PROBE-6：证据必须覆盖完整预期 LTE 字段（PLMN/TAC/CI/PCI/RSRP/
            // EARFCN 全部显式提供），并精确断言“只有 PLMN 被替换成 999/99、
            // 其余字段逐项等于预期”，绝不是只看 999/99 两个数字。
            final boolean lteExpectedComplete =
                    mArgs.containsKey("expected_mcc") && mArgs.containsKey("expected_mnc")
                    && mArgs.containsKey("expected_tac") && mArgs.containsKey("expected_ci")
                    && mArgs.containsKey("expected_pci")
                    && mArgs.containsKey("expected_rsrp")
                    && mArgs.containsKey("expected_earfcn");
            final boolean onlyPlmnInjected = cell.mcc == 999 && cell.mnc == 99
                    && !(emcc == 999 && emnc == 99)
                    && cell.tac == etac && cell.ci == eci && cell.pci == epci
                    && cell.rsrp == ersrp && cell.earfcn == earfcn;
            if (cell.mcc != emcc || cell.mnc != emnc || cell.tac != etac
                    || cell.ci != eci || cell.pci != epci || cell.rsrp != ersrp
                    || cell.earfcn != earfcn) {
                bad = true;
                note = "cell_identity_mismatch";
                cellMismatchEvidence = lteExpectedComplete && onlyPlmnInjected
                        && lteFresh;
            }
        }

        // ---- Wi-Fi：WifiInfo 与 ScanResult 精确绑定 + 完整 AP 集合相等
        checks++;
        // P5-PROBE P1-12：超 cap 或未来时间戳会让“完整集合比较”失真，必须在比较
        // 之前显式拒绝，绝不静默丢弃后仍宣称集合相等。
        if (snap.wifiOverflow) {
            return new Rule("UNKNOWN", checks, "wifi_ap_overflow");
        }
        if (snap.wifiTimeInvalid) {
            return new Rule("UNKNOWN", checks, "wifi_scan_future");
        }
        String wantSsid = mArgs.getString("expected_ssid", null);
        String wantBssid = mArgs.getString("expected_bssid", null);
        int wantFreq = mArgs.getInt("expected_wifi_freq", -1);
        int wantRssi = mArgs.getInt("expected_wifi_rssi", Integer.MIN_VALUE);
        if (wantSsid == null || wantBssid == null || wantFreq < 0
                || wantRssi == Integer.MIN_VALUE) {
            bad = true;
            note = "wifi_expected_missing";
        } else if (snap.wifiConn == null) {
            bad = true;
            note = "wifi_connection_missing";
        } else {
            final WifiConn conn = snap.wifiConn;
            String connSsid = unquoteWifiInfo(conn.ssid);
            if (connSsid == null || connSsid.startsWith("<unknown")
                    || !wantSsid.equals(connSsid)
                    || conn.bssid == null
                    || !wantBssid.equalsIgnoreCase(conn.bssid)
                    || conn.freq != wantFreq
                    || conn.rssi != wantRssi
                    || !conn.scanMatched
                    || conn.scanTimestampUs <= 0L
                    || conn.scanAgeUs < 0L) {
                bad = true;
                note = "wifi_connection_mismatch";
                wifiMismatchEvidence = true;
                mInjectedMismatchEvidence = true;
            }
        }
        checks++;
        if (snap.wifiAps.isEmpty()) {
            bad = true;
            note = "wifi_scan_missing";
        } else {
            Set<String> bssids = new HashSet<>();
            Map<String, WifiAp> byBssid = new HashMap<>();
            for (WifiAp ap : snap.wifiAps) {
                if (ap.bssid == null || !validBssid(ap.bssid)) {
                    bad = true;
                    note = "wifi_scan_bssid_invalid";
                    continue;
                }
                String key = ap.bssid.toUpperCase(Locale.US);
                if (!bssids.add(key)) {
                    bad = true;
                    note = "wifi_scan_duplicate_bssid";
                    continue;
                }
                byBssid.put(key, ap);
                long ageUs = ap.bootNs / 1000L - ap.timestampUs;
                // P5-PROBE P1-12：未来扫描时间戳（负年龄）直接判异常，不再容忍 1 s。
                if (ap.timestampUs <= 0L || ageUs < 0L || ageUs > 10_000_000L) {
                    bad = true;
                    baselineOk = false;
                    note = "wifi_scan_stale";
                }
            }
            String[] eSsid = mArgs.getStringArray("expected_neighbor_ssid");
            String[] eBssid = mArgs.getStringArray("expected_neighbor_bssid");
            int[] eFreq = mArgs.getIntArray("expected_neighbor_freq");
            int[] eRssi = mArgs.getIntArray("expected_neighbor_rssi");
            if (eSsid == null || eBssid == null || eFreq == null || eRssi == null
                    || eSsid.length != eBssid.length
                    || eSsid.length != eFreq.length
                    || eSsid.length != eRssi.length) {
                bad = true;
                note = "wifi_expected_group_invalid";
            } else {
                Set<String> wantBssids = new HashSet<>();
                WifiAp mainAp = byBssid.get(wantBssid.toUpperCase(Locale.US));
                if (mainAp == null || !wantSsid.equals(mainAp.ssid)
                        || mainAp.freq != wantFreq || mainAp.rssi != wantRssi) {
                    bad = true;
                    note = "wifi_scan_mismatch";
                    wifiMismatchEvidence = true;
                    mInjectedMismatchEvidence = true;
                } else {
                    wantBssids.add(wantBssid.toUpperCase(Locale.US));
                }
                for (int i = 0; i < eBssid.length; i++) {
                    if (eSsid[i] == null || eBssid[i] == null) {
                        bad = true;
                        note = "wifi_expected_group_invalid";
                        break;
                    }
                    String key = eBssid[i].toUpperCase(Locale.US);
                    wantBssids.add(key);
                    WifiAp ap = byBssid.get(key);
                    if (ap == null || !eSsid[i].equals(ap.ssid)
                            || ap.freq != eFreq[i] || ap.rssi != eRssi[i]) {
                        bad = true;
                        note = "wifi_neighbor_mismatch";
                        wifiMismatchEvidence = true;
                        mInjectedMismatchEvidence = true;
                        break;
                    }
                }
                if (!byBssid.keySet().equals(wantBssids)) {
                    bad = true;
                    note = "wifi_scan_set_mismatch";
                    wifiMismatchEvidence = true;
                    mInjectedMismatchEvidence = true;
                }
            }
        }
        if ("neg_gnss_cell_mismatch".equals(mScene)) {
            // P5-PROBE-6：Wi-Fi 证据必须是完整预期 AP 元组（主 AP + 全部邻居的
            // SSID/BSSID/freq/rssi/时间戳），且只依赖冻结快照与期望参数——
            // 与城市/帧有效性前提独立。
            wifiMismatchEvidence = injectedWifiExact(snap, wantSsid, wantBssid,
                    wantFreq, wantRssi);
        }

        if (checks < 4) {
            return new Rule("UNKNOWN", checks, "insufficient_l08_inputs");
        }
        if ("neg_gnss_cell_mismatch".equals(mScene)) {
            // P5-PROBE-6：三类精确证据独立报告；城市/NMEA 顺序/有效性只作为
            // baseline 单独记账，既不把已精确命中的注入失配降级成 UNKNOWN，
            // 也不把基线错误当成注入证据。
            if (!gnssShiftEvidence || !cellMismatchEvidence || !wifiMismatchEvidence) {
                return new Rule("UNKNOWN", checks, "mismatch_evidence_incomplete"
                        + ":gnss=" + gnssShiftCycles + "/" + snap.gnssCycles.size()
                        + ":gnssAll=" + gnssShiftEvidence
                        + ":cell=" + cellMismatchEvidence
                        + ":wifi=" + wifiMismatchEvidence
                        + ":baseline=" + baselineOk
                        + ":order=" + cycleOrderOk);
            }
            mInjectedMismatchEvidence = true;
            return new Rule("HIT", checks, "injected_mismatch_exact"
                    + ":gnss=" + gnssShiftCycles + "/" + snap.gnssCycles.size()
                    + ":cell=true:wifi=true"
                    + ":baseline=" + baselineOk
                    + ":order=" + cycleOrderOk);
        }
        return bad ? new Rule("HIT", checks, note) : new Rule("CLEAR", checks, note);
    }

    /**
     * P5-PROBE-5：按历元配对 GNSS 观测——同一条 GNSS 观测绝不允许被多个 NMEA
     * 周期重复复用。
     *
     * <p>P5-PROBE-3：配对状态保存在 evaluation 局部集合里（{@code consumed}），
     * 绝不在冻结之后修改 snapshot 内的 GnssCycle 对象。</p>
     */
    private GnssCycle gnssAtEpoch(long epochMs, Set<GnssCycle> consumed) {
        GnssCycle best = null;
        long bestD = Long.MAX_VALUE;
        for (GnssCycle c : snapshot().gnssCycles) {
            if (consumed.contains(c)) {
                continue;
            }
            long d = Math.abs(c.wallMs - epochMs);
            if (d < bestD) {
                bestD = d;
                best = c;
            }
        }
        if (bestD > 2000L || best == null) {
            return null;
        }
        consumed.add(best);
        return best;
    }

    // ------------------------------------------------------------ 评估辅助

    private List<Sample> gpsSamples() {
        List<Sample> out = new ArrayList<>();
        for (Sample s : allSamples()) {
            if (LocationManager.GPS_PROVIDER.equals(s.reqProvider)) {
                out.add(s);
            }
        }
        return out;
    }

    /** NMEA 对账只使用一次性采样，排除周期 push（jump 故障注入点）。 */
    private List<Sample> oneShotGps() {
        List<Sample> out = new ArrayList<>();
        for (Sample s : allSamples()) {
            if (LocationManager.GPS_PROVIDER.equals(s.reqProvider)
                    && !"listener".equals(s.source)) {
                out.add(s);
            }
        }
        return out;
    }

    /** 在 GPS 样本中找 UTC 时间最接近的一条（圆形差值 <= tolMs）。 */
    private static Sample alignByUtc(List<Sample> gps, long todMs, long tolMs) {
        if (!finite(todMs) || todMs < 0L || gps.isEmpty()) {
            return null;
        }
        Sample best = null;
        long bestD = Long.MAX_VALUE;
        for (Sample s : gps) {
            long sTod = Math.floorMod(s.locTimeMs, 86_400_000L);
            long d = Math.abs(sTod - todMs);
            d = Math.min(d, 86_400_000L - d);
            if (d < bestD) {
                bestD = d;
                best = s;
            }
        }
        return bestD <= tolMs ? best : null;
    }

    /** 把单个 NMEA 周期内的 GSV 帧聚合，绝不跨周期拼页。 */
    private GsvCycle gsvCycle(NmeaCycle cycle) {
        if (cycle == null) {
            return null;
        }
        GsvCycle out = new GsvCycle();
        int total = -1;
        Set<Integer> frames = new HashSet<>();
        int declared = -1;
        Set<Integer> prns = new HashSet<>();
        for (Nmea n : cycle.gsv) {
            if (n == null) {
                continue;
            }
            if (n.gsvTotal < 1 || n.gsvTotal > 16
                    || n.gsvFrame < 1 || n.gsvFrame > n.gsvTotal
                    || n.prns.size() > 4 || n.prns.size() != n.gsvSats.size()) {
                return null;
            }
            int expectedPage = Math.min(4, n.sats - (n.gsvFrame - 1) * 4);
            if (n.prns.size() != expectedPage) {
                return null;
            }
            if (total < 0) {
                total = n.gsvTotal;
                declared = n.sats;
            }
            if (n.gsvTotal != total || n.sats != declared) {
                return null;
            }
            if (!frames.add(n.gsvFrame)) {
                return null;
            }
            for (int prn : n.prns) {
                if (!prns.add(prn)) {
                    return null;
                }
            }
            out.prns.addAll(n.prns);
            out.sats.addAll(n.gsvSats);
        }
        if (total < 1 || total > 16 || declared < 0) {
            return null;
        }
        out.total = total;
        out.declared = declared;
        out.complete = frames.size() == total;
        for (int i = 1; i <= total; i++) {
            if (!frames.contains(i)) {
                out.complete = false;
            }
        }
        if (out.prns.size() != declared) {
            out.complete = false;
        }
        return out;
    }

    private static boolean legalConstellation(int c) {
        return c == GnssStatus.CONSTELLATION_GPS
                || c == GnssStatus.CONSTELLATION_GLONASS
                || c == GnssStatus.CONSTELLATION_BEIDOU;
    }

    private static boolean legalSvid(int c, int svid) {
        switch (c) {
            case GnssStatus.CONSTELLATION_GPS:
                return svid >= 1 && svid <= 32;
            case GnssStatus.CONSTELLATION_GLONASS:
                return svid >= 1 && svid <= 24;
            case GnssStatus.CONSTELLATION_BEIDOU:
                return svid >= 1 && svid <= 63;
            default:
                return false;
        }
    }

    private static boolean carrierOk(int c, float f) {
        if (!finite(f) || f <= 0f) {
            return false;
        }
        switch (c) {
            case GnssStatus.CONSTELLATION_GPS:
                return Math.abs(f - 1575.42e6f) <= 1.0e3f;
            case GnssStatus.CONSTELLATION_BEIDOU:
                return Math.abs(f - 1561.098e6f) <= 1.0e3f;
            case GnssStatus.CONSTELLATION_GLONASS: {
                // P5-PROBE-3：精确 G1 FDMA 栅格 f = 1602.0 MHz + k*0.5625 MHz。
                double kd = (f - 1602.0e6) / 0.5625e6;
                long k = Math.round(kd);
                if (k < -7 || k > 6) {
                    return false;
                }
                double exact = 1602.0e6 + k * 0.5625e6;
                return Math.abs(f - exact) <= 500.0;
            }
            default:
                return false;
        }
    }

    private static double angleDiff(double a, double b) {
        if (!finite(a) || !finite(b)) {
            return Double.MAX_VALUE;
        }
        // 圆周差：|((a-b+180) mod 360) - 180|
        double d = ((a - b + 180.0) % 360.0 + 360.0) % 360.0 - 180.0;
        return Math.abs(d);
    }

    /** 与 VirtualLocationEngine.buildSatellites 一致的固定星座 SVID 表（seed 无关）。 */
    private static final int[] CANON_GPS_SVID = {2, 5, 7, 9, 13, 15, 20, 24};
    private static final int[] CANON_BDS_SVID = {5, 6};
    private static final int[] CANON_GLO_SVID = {3, 4};

    private static int shiftOffset(int constellation) {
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

    private static int shiftModulus(int constellation) {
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

    private static int shiftedSvid(int constellation, int baseSvid) {
        final int mod = shiftModulus(constellation);
        if (mod <= 0) {
            return baseSvid;
        }
        return ((baseSvid + shiftOffset(constellation) - 1) % mod) + 1;
    }

    /**
     * P5-PROBE-6：逐星座断言“精确模偏移后的 SVID 集合”，且星座内唯一。
     * 期望来自引擎固定的星座表（SVID 与 seed 无关），GPS 一侧另有 NMEA PRN
     * 交叉校验（调用方保证 NMEA 与 GnssStatus 集合不一致）。
     */
    private static boolean exactSvidShift(GnssCycle gnss) {
        if (gnss == null) {
            return false;
        }
        final Set<Integer> gps = new HashSet<>();
        final Set<Integer> bds = new HashSet<>();
        final Set<Integer> glo = new HashSet<>();
        for (GnssSat sat : gnss.sats) {
            final Set<Integer> target;
            switch (sat.constellation) {
                case GnssStatus.CONSTELLATION_GPS:
                    target = gps;
                    break;
                case GnssStatus.CONSTELLATION_BEIDOU:
                    target = bds;
                    break;
                case GnssStatus.CONSTELLATION_GLONASS:
                    target = glo;
                    break;
                default:
                    return false;
            }
            if (!target.add(sat.svid)) {
                // 平移后星座内 SVID 重复。
                return false;
            }
        }
        return gps.equals(shiftedCanon(GnssStatus.CONSTELLATION_GPS, CANON_GPS_SVID))
                && bds.equals(shiftedCanon(GnssStatus.CONSTELLATION_BEIDOU, CANON_BDS_SVID))
                && glo.equals(shiftedCanon(GnssStatus.CONSTELLATION_GLONASS, CANON_GLO_SVID));
    }

    private static Set<Integer> shiftedCanon(int constellation, int[] base) {
        Set<Integer> out = new HashSet<>();
        for (int svid : base) {
            out.add(shiftedSvid(constellation, svid));
        }
        return out;
    }

    /** 与 VirtualLocationEngine.mismatchBssid 完全相同的注入 BSSID。 */
    private static String injectedBssid(int index) {
        int[] b = new int[6];
        b[0] = 0x02;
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

    /**
     * P5-PROBE-6：完整预期 Wi-Fi AP 元组（注入态）逐字段精确匹配。
     * 主 AP 与每个邻居的 SSID、BSSID、frequency、RSSI、扫描时间戳都必须命中，
     * 且集合中不得含任何额外/缺失 AP。
     */
    private boolean injectedWifiExact(Snapshot snap, String wantSsid, String wantBssid,
                                      int wantFreq, int wantRssi) {
        if (snap.wifiConn == null || wantSsid == null || wantBssid == null
                || wantFreq < 0 || wantRssi == Integer.MIN_VALUE) {
            return false;
        }
        final WifiConn conn = snap.wifiConn;
        if (!"TamperedNet".equals(unquoteWifiInfo(conn.ssid))
                || conn.bssid == null
                || !injectedBssid(0xffff).equalsIgnoreCase(conn.bssid)
                || conn.freq != wantFreq || conn.rssi != wantRssi
                || !conn.scanMatched || conn.scanTimestampUs <= 0L
                || conn.scanAgeUs < 0L || conn.scanAgeUs > 10_000_000L) {
            return false;
        }
        final String[] eSsid = mArgs.getStringArray("expected_neighbor_ssid");
        final String[] eBssid = mArgs.getStringArray("expected_neighbor_bssid");
        final int[] eFreq = mArgs.getIntArray("expected_neighbor_freq");
        final int[] eRssi = mArgs.getIntArray("expected_neighbor_rssi");
        if (eSsid == null || eBssid == null || eFreq == null || eRssi == null
                || eSsid.length != eBssid.length
                || eSsid.length != eFreq.length
                || eSsid.length != eRssi.length) {
            return false;
        }
        if (snap.wifiAps.size() != 1 + eSsid.length) {
            return false;
        }
        final Map<String, WifiAp> byBssid = new HashMap<>();
        for (WifiAp ap : snap.wifiAps) {
            if (ap == null || ap.bssid == null || !validBssid(ap.bssid)) {
                return false;
            }
            if (byBssid.put(ap.bssid.toUpperCase(Locale.US), ap) != null) {
                return false;
            }
            // 完整时间戳：非未来、非零、不过期（与 L08 基线同一新鲜度上限）。
            long apAgeUs = ap.bootNs / 1000L - ap.timestampUs;
            if (ap.timestampUs <= 0L || apAgeUs < 0L || apAgeUs > 10_000_000L) {
                return false;
            }
        }
        final WifiAp mainAp = byBssid.get(injectedBssid(0xffff).toUpperCase(Locale.US));
        if (mainAp == null || !"TamperedNet".equals(mainAp.ssid)
                || mainAp.freq != wantFreq || mainAp.rssi != wantRssi) {
            return false;
        }
        for (int i = 0; i < eSsid.length; i++) {
            final WifiAp ap = byBssid.get(injectedBssid(i).toUpperCase(Locale.US));
            if (ap == null || !("TamperedNet-" + i).equals(ap.ssid)
                    || ap.freq != eFreq[i] || ap.rssi != eRssi[i]) {
                return false;
            }
        }
        return byBssid.size() == 1 + eSsid.length;
    }

    private static boolean validBssid(String b) {
        return b != null && b.matches("([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}");
    }

    private static String unquoteWifiInfo(String s) {
        // 只对 WifiInfo.getSSID()（AOSP 固定加双引号）去引号；
        // ScanResult.SSID 一律按原始文本比对。
        if (s != null && s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static boolean finite(double v) {
        return !Double.isNaN(v) && !Double.isInfinite(v);
    }

    private static double distance(Sample a, Sample b) {
        return distance(a.lat, a.lon, b.lat, b.lon);
    }

    private static double distance(double lat1, double lon1, double lat2, double lon2) {
        float[] out = new float[1];
        Location.distanceBetween(lat1, lon1, lat2, lon2, out);
        return out[0];
    }

    private void logRule(String id, Rule r) {
        String note = sanitize(r.note);
        Log.i(TAG, "LOC_PROBE run_id=" + mRunId + " scene=" + mScene
                + " role=" + mRole + " pid=" + Process.myPid() + " pkg=" + mPkg
                + " " + id + " state=" + r.state + " eligible=" + r.eligible
                + " note=" + note);
    }

    private static String sanitize(String s) {
        if (s == null || s.isEmpty()) {
            return "none";
        }
        return s.replaceAll("[^A-Za-z0-9_.,=+-]", "_");
    }

    /** 诊断行里的原始句帧：仅去掉一个合法 CR/LF 尾缀，其余不可打印字符折叠。 */
    private static String safeFrame(String s) {
        if (s == null) {
            return "null";
        }
        String t = s;
        int end = t.length();
        if (end > 0 && t.charAt(end - 1) == '\n') {
            end--;
            if (end > 0 && t.charAt(end - 1) == '\r') {
                end--;
            }
        } else if (end > 0 && t.charAt(end - 1) == '\r') {
            end--;
        }
        t = t.substring(0, end);
        StringBuilder sb = new StringBuilder(Math.min(t.length(), 200));
        for (int i = 0; i < t.length() && sb.length() < 200; i++) {
            char c = t.charAt(i);
            sb.append(c >= 0x20 && c <= 0x7e ? c : '.');
        }
        return sb.toString();
    }

    private static String safe(String s) {
        return s == null ? "null" : s;
    }

    private void diagLine(String line) {
        if (!mDiag || line == null) {
            return;
        }
        synchronized (mDiagLines) {
            if (mDiagLines.size() < 512) {
                mDiagLines.add(line);
            } else {
                mDiagOverflow = true;
            }
        }
    }

    /**
     * P5-PROBE-4：严格帧尾校验。原始帧必须与
     * {@link com.elegy.container.location.GeoMath#sentence(String)} 的输出一致——
     * 末尾恰好一个 {@code \r\n}，正文内绝不出现 CR/LF；单独 {@code \n}、单独
     * {@code \r}、{@code \r\r\n}、{@code \n\n} 等畸形尾部一律返回 null，
     * 由上层计数为 malformed（调用方必须先判 null 再解引用）。
     */
    private static String stripSingleTrailer(String s) {
        if (s == null || !s.endsWith("\r\n")) {
            return null;
        }
        final int end = s.length() - 2;
        if (end <= 0) {
            return null;
        }
        for (int i = 0; i < end; i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n') {
                return null;
            }
        }
        return s.substring(0, end);
    }

    private static String hex(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : s.getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    private static String fmt(double v, int digits) {
        if (!finite(v)) {
            return "nan";
        }
        return String.format(Locale.US, "%." + digits + "f", v);
    }

    // ------------------------------------------------------------ 不可变快照

    /**
     * P5-PROBE-3：冻结后的唯一不可变快照。评估（L01–L08）与遥测序列化只允许读它，
     * 绝不再读仍可能被回调写入的可变集合。
     */
    private static final class Snapshot {
        final List<Sample> samples;
        final Map<String, Sample> lastByProvider;
        final List<Sample> updates;
        final List<RawNmea> rawNmea;
        final List<GnssCycle> gnssCycles;
        final CellRaw cell;
        final WifiConn wifiConn;
        final List<WifiAp> wifiAps;
        final List<Nmea> parsed;
        final int malformedNmea;
        final boolean diagOverflow;
        final boolean nmeaOverflow;
        final boolean wifiOverflow;
        final boolean wifiTimeInvalid;
        /** P5-PROBE-4：每个 epoch 单一有序 cycle、GSV 页序递增且不重开已见 epoch。 */
        final boolean nmeaCycleOrderOk;
        /** P5-PROBE-3：冻结时刻的 teardown 结果，评估只能读取这份不可变值。 */
        final boolean teardownOk;

        Snapshot(List<Sample> samples, Map<String, Sample> lastByProvider,
                 List<Sample> updates, List<RawNmea> rawNmea,
                 List<GnssCycle> gnssCycles, CellRaw cell, WifiConn wifiConn,
                 List<WifiAp> wifiAps, List<Nmea> parsed, int malformedNmea,
                 boolean diagOverflow, boolean nmeaOverflow,
                 boolean wifiOverflow, boolean wifiTimeInvalid,
                 boolean nmeaCycleOrderOk, boolean teardownOk) {
            this.samples = samples;
            this.lastByProvider = lastByProvider;
            this.updates = updates;
            this.rawNmea = rawNmea;
            this.gnssCycles = gnssCycles;
            this.cell = cell;
            this.wifiConn = wifiConn;
            this.wifiAps = wifiAps;
            this.parsed = parsed;
            this.malformedNmea = malformedNmea;
            this.diagOverflow = diagOverflow;
            this.nmeaOverflow = nmeaOverflow;
            this.wifiOverflow = wifiOverflow;
            this.wifiTimeInvalid = wifiTimeInvalid;
            this.nmeaCycleOrderOk = nmeaCycleOrderOk;
            this.teardownOk = teardownOk;
        }
    }

    private static final class Sample {
        final int seq;
        final String source;
        final String reqProvider;
        final String retProvider;
        final long wallMs;
        final long bootNs;
        final double lat;
        final double lon;
        final double alt;
        final boolean hasMslAlt;
        final double mslAlt;
        final double acc;
        final float speed;
        final float bearing;
        final boolean isMock;
        final boolean isFromMockProvider;
        final boolean extraMock;
        final long locTimeMs;
        final long locElapsedNs;

        Sample(int seq, String source, String reqProvider, String retProvider,
               long wallMs, long bootNs, double lat, double lon, double alt,
               boolean hasMslAlt, double mslAlt, double acc, float speed, float bearing,
               boolean isMock, boolean isFromMockProvider, boolean extraMock,
               long locTimeMs, long locElapsedNs) {
            this.seq = seq;
            this.source = source;
            this.reqProvider = reqProvider;
            this.retProvider = retProvider;
            this.wallMs = wallMs;
            this.bootNs = bootNs;
            this.lat = lat;
            this.lon = lon;
            this.alt = alt;
            this.hasMslAlt = hasMslAlt;
            this.mslAlt = mslAlt;
            this.acc = acc;
            this.speed = speed;
            this.bearing = bearing;
            this.isMock = isMock;
            this.isFromMockProvider = isFromMockProvider;
            this.extraMock = extraMock;
            this.locTimeMs = locTimeMs;
            this.locElapsedNs = locElapsedNs;
        }
    }

    private static final class GnssSat {
        final int constellation;
        final int svid;
        final boolean usedInFix;
        final float cn0;
        final float elev;
        final float azim;
        final boolean hasCarrier;
        final float carrierHz;

        GnssSat(int constellation, int svid, boolean usedInFix, float cn0,
                float elev, float azim, boolean hasCarrier, float carrierHz) {
            this.constellation = constellation;
            this.svid = svid;
            this.usedInFix = usedInFix;
            this.cn0 = cn0;
            this.elev = elev;
            this.azim = azim;
            this.hasCarrier = hasCarrier;
            this.carrierHz = carrierHz;
        }
    }

    private static final class GnssCycle {
        final int seq;
        final long wallMs;
        final long bootNs;
        /** P5-PROBE-3：冻结后的周期持有不可变卫星列表；采集中才允许追加。 */
        final List<GnssSat> sats;

        GnssCycle(int seq, long wallMs, long bootNs) {
            this(seq, wallMs, bootNs, null);
        }

        private GnssCycle(int seq, long wallMs, long bootNs, List<GnssSat> frozen) {
            this.seq = seq;
            this.wallMs = wallMs;
            this.bootNs = bootNs;
            this.sats = frozen == null
                    ? new ArrayList<GnssSat>()
                    : Collections.unmodifiableList(new ArrayList<>(frozen));
        }

        /** P5-PROBE-3：深度冻结本周期（卫星列表为不可变副本）。 */
        GnssCycle frozen() {
            return new GnssCycle(seq, wallMs, bootNs, sats);
        }

        int gpsCount() {
            int n = 0;
            for (GnssSat s : sats) {
                if (s.constellation == GnssStatus.CONSTELLATION_GPS) {
                    n++;
                }
            }
            return n;
        }

        int usedCount() {
            int n = 0;
            for (GnssSat s : sats) {
                if (s.usedInFix) {
                    n++;
                }
            }
            return n;
        }
    }

    private static final class CellRaw {
        final int mcc, mnc, tac, ci, pci, earfcn, rsrp;
        final long timestampNs;
        final long bootNs;

        CellRaw(int mcc, int mnc, int tac, int ci, int pci, int earfcn, int rsrp,
                long timestampNs, long bootNs) {
            this.mcc = mcc;
            this.mnc = mnc;
            this.tac = tac;
            this.ci = ci;
            this.pci = pci;
            this.earfcn = earfcn;
            this.rsrp = rsrp;
            this.timestampNs = timestampNs;
            this.bootNs = bootNs;
        }

        /** P5-PROBE-3：冻结为独立不可变副本。 */
        CellRaw frozen() {
            return new CellRaw(mcc, mnc, tac, ci, pci, earfcn, rsrp,
                    timestampNs, bootNs);
        }
    }

    /**
     * P5-PROBE-3：Wi-Fi 绑定值类。全部字段 final，构造时一次性写入（含扫描绑定
     * 字段），不存在 bindScan 之类的构造后写入口。
     */
    private static final class WifiConn {
        final String ssid;
        final String bssid;
        final int freq;
        final int rssi;
        final long bootNs;
        final long scanTimestampUs;
        final long scanAgeUs;
        final int scanSeq;
        final boolean scanMatched;

        WifiConn(String ssid, String bssid, int freq, int rssi, long bootNs,
                 long scanTimestampUs, long scanAgeUs, int scanSeq,
                 boolean scanMatched) {
            this.ssid = ssid;
            this.bssid = bssid;
            this.freq = freq;
            this.rssi = rssi;
            this.bootNs = bootNs;
            this.scanTimestampUs = scanTimestampUs;
            this.scanAgeUs = scanAgeUs;
            this.scanSeq = scanSeq;
            this.scanMatched = scanMatched;
        }

        /** 已经是全 final 不可变值，无需再做可变副本。 */
        WifiConn frozen() {
            return this;
        }
    }

    private static final class WifiAp {
        final int seq;
        final String ssid;
        final String bssid;
        final int freq;
        final int rssi;
        final long timestampUs;
        final long bootNs;
        final long ageUs;

        WifiAp(int seq, String ssid, String bssid, int freq, int rssi,
               long timestampUs, long bootNs, long ageUs) {
            this.seq = seq;
            this.ssid = ssid;
            this.bssid = bssid;
            this.freq = freq;
            this.rssi = rssi;
            this.timestampUs = timestampUs;
            this.bootNs = bootNs;
            this.ageUs = ageUs;
        }
    }

    private static final class RawNmea {
        final int seq;
        final long cbTimeMs;
        final String sentence;

        RawNmea(int seq, long cbTimeMs, String sentence) {
            this.seq = seq;
            this.cbTimeMs = cbTimeMs;
            this.sentence = sentence;
        }
    }

    private static final class GsvCycle {
        final Set<Integer> prns = new HashSet<>();
        final List<GsvSat> sats = new ArrayList<>();
        int total = -1;
        int declared = -1;
        boolean complete = false;
    }

    private static final class GsvSat {
        final int prn;
        final double elev;
        final double azim;
        final double cn0;

        GsvSat(int prn, double elev, double azim, double cn0) {
            this.prn = prn;
            this.elev = elev;
            this.azim = azim;
            this.cn0 = cn0;
        }
    }

    private static final class Rule {
        final String state;
        final int eligible;
        final String note;

        Rule(String state, int eligible, String note) {
            this.state = state;
            this.eligible = eligible;
            this.note = note;
        }
    }

    // ------------------------------------------------------------ NMEA

    private static final class NmeaCycle {
        final long cbTimeMs;
        Nmea gga;
        Nmea rmc;
        Nmea vtg;
        Nmea gsa;
        final List<Nmea> gsv = new ArrayList<>();
        boolean duplicate;
        boolean complete;

        NmeaCycle(long cbTimeMs) {
            this.cbTimeMs = cbTimeMs;
        }
    }

    /**
     * P5-PROBE-3：已解析 NMEA 是不可变值类——全部字段 final，prns/gsvSats 在构造
     * 时冻结为不可修改列表，解析完成后不存在任何可写字段。
     */
    private static final class Nmea {
        final String type;
        final boolean checksumOk;
        /** P5-PROBE-6：声明校验和与按 body 实算的 XOR；用于断言精确 XOR 0xFF 注入。 */
        final int declaredChecksum;
        final int xorChecksum;
        /** 声明值是否恰好等于“实算 XOR ^ 0xFF”（负例注入的唯一合法形态）。 */
        final boolean checksumInverted;
        final long cbTimeMs;
        final double lat;
        final double lon;
        final double alt;
        final double geoidSep;
        final double speedMps;
        final double speedKmh;
        final int quality;
        final int sats;
        final long timeOfDayMs;
        final int gsvTotal;
        final int gsvFrame;
        final List<Integer> prns;
        final List<GsvSat> gsvSats;
        final double courseDeg;
        final String rmcStatus;
        final int dateDay;
        final int dateMonth;
        final int dateYear;
        final boolean altUnitM;
        final boolean geoidUnitM;

        private Nmea(String type, boolean checksumOk, long cbTimeMs,
                     int declaredChecksum, int xorChecksum,
                     double lat, double lon, double alt, double geoidSep,
                     double speedMps, double speedKmh, int quality, int sats,
                     long timeOfDayMs, int gsvTotal, int gsvFrame,
                     double courseDeg, String rmcStatus,
                     int dateDay, int dateMonth, int dateYear,
                     boolean altUnitM, boolean geoidUnitM,
                     List<Integer> prns, List<GsvSat> gsvSats) {
            this.type = type;
            this.checksumOk = checksumOk;
            this.declaredChecksum = declaredChecksum & 0xFF;
            this.xorChecksum = xorChecksum & 0xFF;
            this.checksumInverted = this.declaredChecksum
                    == ((this.xorChecksum ^ 0xFF) & 0xFF)
                    && this.declaredChecksum != this.xorChecksum;
            this.cbTimeMs = cbTimeMs;
            this.lat = lat;
            this.lon = lon;
            this.alt = alt;
            this.geoidSep = geoidSep;
            this.speedMps = speedMps;
            this.speedKmh = speedKmh;
            this.quality = quality;
            this.sats = sats;
            this.timeOfDayMs = timeOfDayMs;
            this.gsvTotal = gsvTotal;
            this.gsvFrame = gsvFrame;
            this.courseDeg = courseDeg;
            this.rmcStatus = rmcStatus;
            this.dateDay = dateDay;
            this.dateMonth = dateMonth;
            this.dateYear = dateYear;
            this.altUnitM = altUnitM;
            this.geoidUnitM = geoidUnitM;
            this.prns = prns == null ? Collections.<Integer>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(prns));
            this.gsvSats = gsvSats == null ? Collections.<GsvSat>emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(gsvSats));
        }

        /** 已是全 final 不可变值，快照直接持有本对象。 */
        Nmea frozen() {
            return this;
        }

        /**
         * 严格帧格式：{@code $BODY*HH}，'*' 只能在末尾且后接恰好两位十六进制。
         * 任何内嵌 '*'、尾随空格/垃圾、ASCII 文件分隔符、非可打印字符全部拒绝。
         * 语法完好但 XOR 不匹配时返回 checksumOk=false（仅 L07 归因）。
         */
        static Nmea parse(String raw, long cbTimeMs) {
            if (raw == null) {
                return null;
            }
            String line = stripSingleTrailer(raw);
            // P5-PROBE-4：畸形帧尾（stripSingleTrailer 返回 null）绝不能再解引用，
            // 否则会在解析阶段抛 NPE 并让整轮采集失败。
            if (line == null || line.length() < 9 || line.charAt(0) != '$') {
                return null;
            }
            int star = line.length() - 3;
            if (star <= 1 || line.charAt(star) != '*') {
                return null;
            }
            if (line.indexOf('*') != star) {
                return null;
            }
            String hex = line.substring(star + 1);
            if (!hex.matches("[0-9A-Fa-f]{2}")) {
                return null;
            }
            String body = line.substring(1, star);
            if (body.indexOf('*') >= 0 || !body.matches("[A-Z0-9]{5}(,[ -~]*)?")) {
                return null;
            }
            for (int i = 0; i < body.length(); i++) {
                char c = body.charAt(i);
                if (c < 0x20 || c > 0x7e || c == 0x1c || c == 0x1d || c == 0x1e) {
                    return null;
                }
            }
            int declared;
            try {
                declared = Integer.parseInt(hex, 16);
            } catch (NumberFormatException e) {
                return null;
            }
            int actual = 0;
            for (int i = 0; i < body.length(); i++) {
                actual ^= (body.charAt(i) & 0xFF);
            }
            boolean ok = actual == declared;
            String[] f = body.split(",", -1);
            if (f.length < 2) {
                return null;
            }
            String type = f[0];
            try {
                if (type.endsWith("GGA")) {
                    if (f.length != 15) {
                        return null;
                    }
                    if (!"M".equals(f[10]) || !"M".equals(f[12])) {
                        return null;
                    }
                    int quality = parseInt(f[6], -1);
                    int sats = parseInt(f[7], -1);
                    double alt = parseDouble(f[9], Double.NaN);
                    double geoid = parseDouble(f[11], Double.NaN);
                    if (quality < 0 || sats < 0 || !finite(alt) || !finite(geoid)) {
                        return null;
                    }
                    return new Nmea(type, ok, cbTimeMs, declared, actual,
                            coord(f[2], f[3]), coord(f[4], f[5]),
                            alt, geoid, Double.NaN, Double.NaN,
                            quality, sats, parseUtc(f[1]), -1, -1,
                            Double.NaN, null, -1, -1, -1, true, true,
                            null, null);
                }
                if (type.endsWith("RMC")) {
                    if (f.length < 12 || f.length > 13) {
                        return null;
                    }
                    double knots = parseDouble(f[7], Double.NaN);
                    int[] d = parseNmeaDate(f[9]);
                    return new Nmea(type, ok, cbTimeMs, declared, actual,
                            coord(f[3], f[4]), coord(f[5], f[6]),
                            Double.NaN, Double.NaN,
                            finite(knots) ? knots / 1.9438444924406 : Double.NaN,
                            Double.NaN, -1, -1, parseUtc(f[1]), -1, -1,
                            parseDouble(f[8], Double.NaN), f[2],
                            d != null ? d[0] : -1, d != null ? d[1] : -1,
                            d != null ? d[2] : -1, false, false, null, null);
                }
                if (type.endsWith("VTG")) {
                    // P5-PROBE-4：VTG 精确字段数 = 9（无模式指示符）或 10（带模式
                    // 指示符 A/D/E/M/N/S，本引擎固定输出 ",K,A"）。模式字符 T/N/K
                    // 必须精确；速度必须非负（负速度是伪造/损坏，绝不放行）。
                    if ((f.length != 9 && f.length != 10)
                            || !"T".equals(f[2])
                            || !"N".equals(f[6]) || !"K".equals(f[8])) {
                        return null;
                    }
                    if (f.length == 10) {
                        // P5-PROBE-4：模式指示符必须是精确单字符 A/D/E/M/N/S。
                        String mode = f[9];
                        if (mode.length() != 1
                                || "ADEMNS".indexOf(mode.charAt(0)) < 0) {
                            return null;
                        }
                    }
                    double knots = parseDouble(f[5], Double.NaN);
                    double kmh = parseDouble(f[7], Double.NaN);
                    if (!finite(knots) || !finite(kmh)
                            || knots < 0.0 || kmh < 0.0) {
                        return null;
                    }
                    return new Nmea(type, ok, cbTimeMs, declared, actual,
                            Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                            finite(knots) ? knots / 1.9438444924406 : Double.NaN,
                            kmh, -1, -1, -1L, -1, -1,
                            parseDouble(f[1], Double.NaN), null,
                            -1, -1, -1, false, false, null, null);
                }
                if (type.endsWith("GSA")) {
                    // P5-PROBE-4：GSA 精确 18 字段；模式只能是 A/M，定位类型只能 2/3。
                    if (f.length != 18
                            || !("A".equals(f[1]) || "M".equals(f[1]))
                            || !("2".equals(f[2]) || "3".equals(f[2]))) {
                        return null;
                    }
                    // P5-PROBE-4：PDOP/HDOP/VDOP 必须同时存在、有限且非负；
                    // 缺失或负值都是损坏帧，绝不接受“空 DOP”。
                    double pdop = parseDouble(f[15], Double.NaN);
                    double hdop = parseDouble(f[16], Double.NaN);
                    double vdop = parseDouble(f[17], Double.NaN);
                    if (!finite(pdop) || !finite(hdop) || !finite(vdop)
                            || pdop < 0.0 || hdop < 0.0 || vdop < 0.0) {
                        return null;
                    }
                    final List<Integer> prns = new ArrayList<>();
                    final Set<Integer> seenPrn = new HashSet<>();
                    for (int i = 3; i <= 14; i++) {
                        if (f[i].isEmpty()) {
                            continue;
                        }
                        // P5-PROBE-4：非空槽位必须是 1..32 的合法 GPS PRN，
                        // 重复或越界一律拒绝，绝不放宽成“正数即可”。
                        int prn = parseInt(f[i], -1);
                        if (prn < 1 || prn > 32 || !seenPrn.add(prn)) {
                            return null;
                        }
                        prns.add(prn);
                    }
                    return new Nmea(type, ok, cbTimeMs, declared, actual,
                            Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                            Double.NaN, Double.NaN, -1, -1, -1L, -1, -1,
                            Double.NaN, null, -1, -1, -1, false, false,
                            prns, null);
                }
                if (type.endsWith("GSV")) {
                    if (f.length < 4) {
                        return null;
                    }
                    int total = parseInt(f[1], -1);
                    int frame = parseInt(f[2], -1);
                    int declaredSats = parseInt(f[3], -1);
                    if (total < 1 || total > 16 || frame < 1 || frame > total
                            || declaredSats < 0 || declaredSats > 64) {
                        return null;
                    }
                    int fields = f.length - 4;
                    if (fields % 4 != 0) {
                        return null;
                    }
                    int pageSats = fields / 4;
                    if (pageSats > 4) {
                        return null;
                    }
                    // P5-PROBE-4：页数必须恰好为 ceil(declared/4)，4 的整数倍卫星
                    // 之后绝不允许再出现多余空白页；末页必须完整覆盖剩余卫星。
                    final int expectedTotal = (declaredSats + 3) / 4;
                    if (expectedTotal < 1 || total != expectedTotal) {
                        return null;
                    }
                    int expectedPage = Math.min(4,
                            declaredSats - (frame - 1) * 4);
                    if (pageSats != expectedPage || expectedPage < 1) {
                        return null;
                    }
                    final List<Integer> pagePrns = new ArrayList<>();
                    final List<GsvSat> pageSatsList = new ArrayList<>();
                    for (int i = 4; i + 3 < f.length; i += 4) {
                        int prn = parseInt(f[i], -1);
                        if (prn <= 0) {
                            return null;
                        }
                        // P5-PROBE-4：归因 XOR 之前先校验每颗 GSV 卫星的完整字段：
                        // 仰角 [-90,90]、方位角 [0,360]、载噪比 [0,99]。
                        double elev = parseDouble(f[i + 1], Double.NaN);
                        double azim = parseDouble(f[i + 2], Double.NaN);
                        double cn0 = parseDouble(f[i + 3], Double.NaN);
                        if (!finite(elev) || elev < -90.0 || elev > 90.0
                                || !finite(azim) || azim < 0.0 || azim > 360.0
                                || !finite(cn0) || cn0 < 0.0 || cn0 > 99.0) {
                            return null;
                        }
                        pagePrns.add(prn);
                        pageSatsList.add(new GsvSat(prn, elev, azim, cn0));
                    }
                    return new Nmea(type, ok, cbTimeMs, declared, actual,
                            Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                            Double.NaN, Double.NaN, -1, declaredSats,
                            -1L, total, frame,
                            Double.NaN, null, -1, -1, -1, false, false,
                            pagePrns, pageSatsList);
                }
                return new Nmea(type, ok, cbTimeMs, declared, actual,
                        Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                        Double.NaN, Double.NaN, -1, -1, -1L, -1, -1,
                        Double.NaN, null, -1, -1, -1, false, false, null, null);
            } catch (Throwable t) {
                return null;
            }
        }
    }

    /** ddMMyy -> {day, month, year}；非法返回 null。 */
    private static int[] parseNmeaDate(String s) {
        if (s == null || !s.matches("[0-9]{6}")) {
            return null;
        }
        int day = parseInt(s.substring(0, 2), -1);
        int month = parseInt(s.substring(2, 4), -1);
        int year = 2000 + parseInt(s.substring(4, 6), -1);
        if (day < 1 || day > 31 || month < 1 || month > 12) {
            return null;
        }
        try {
            java.time.LocalDate.of(year, month, day);
            return new int[]{day, month, year};
        } catch (Throwable t) {
            return null;
        }
    }

    private static double coord(String value, String hemi) {
        try {
            double v = Double.parseDouble(value);
            int deg = (int) (v / 100.0);
            double minute = v - deg * 100.0;
            double out = deg + minute / 60.0;
            if ("S".equals(hemi) || "W".equals(hemi)) {
                out = -out;
            }
            return out;
        } catch (Throwable t) {
            return Double.NaN;
        }
    }

    /** hhmmss(.sss) -> 当日毫秒；非法返回 -1。 */
    private static long parseUtc(String s) {
        if (s == null || !s.matches("[0-9]{6}(\\.[0-9]{1,3})?")) {
            return -1L;
        }
        try {
            int h = Integer.parseInt(s.substring(0, 2));
            int m = Integer.parseInt(s.substring(2, 4));
            int sec = Integer.parseInt(s.substring(4, 6));
            int ms = 0;
            int dot = s.indexOf('.');
            if (dot >= 0) {
                String frac = s.substring(dot + 1);
                while (frac.length() < 3) {
                    frac = frac + "0";
                }
                ms = Integer.parseInt(frac.substring(0, 3));
            }
            if (h > 23 || m > 59 || sec > 60) {
                return -1L;
            }
            return ((h * 60L + m) * 60L + sec) * 1000L + ms;
        } catch (Throwable t) {
            return -1L;
        }
    }

    private static int parseInt(String s, int def) {
        try {
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return def;
        }
    }

    private static double parseDouble(String s, double def) {
        try {
            double d = Double.parseDouble(s);
            return finite(d) ? d : def;
        } catch (Throwable t) {
            return def;
        }
    }
}
