package com.elegy.container.core;

import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;
import com.elegy.container.diag.DiagReport;
import com.elegy.container.diag.SlotExitInfo;
import com.elegy.container.manifest.BinaryManifest;
import com.elegy.container.ui.SpaceAppStore;
import com.elegy.container.ui.SpaceStagingHelper;

import android.app.Application;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.PatternMatcher;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * :hs 台账进程的入口 Provider。
 *
 * 设计要点：跨越 :hs <-> :pK 的元数据只走 Bundle（call），不走 Cursor，
 * 避免 CursorWindow 2MB 上限；单包元数据里带 splitSourceDirs 与 manifestJson。
 */
public class RegistryProvider extends ContentProvider {

    public static final String TAG = "Container";
    public static final String AUTHORITY = "com.elegy.container.registry";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY);

    // Only the container's registry lookup may pass the guest AMS hook. Drop the marker
    // before the RPC, including any nested calls made while handling that transaction.
    private static final ThreadLocal<Boolean> registryLookup = new ThreadLocal<>();

    public static boolean isSlotRegistryLookup() {
        return Boolean.TRUE.equals(registryLookup.get());
    }

    public static Bundle callFromSlot(Context context, String method, String arg, Bundle extras)
            throws RemoteException {
        ContentResolver resolver = context.getContentResolver();
        if (resolver.getClass().getClassLoader() != ContentResolver.class.getClassLoader()) {
            throw new SecurityException("ERR_DENIED:registry");
        }
        return callUnstable(resolver, URI, method, arg, extras, true);
    }

    private static ContentProviderClient acquireUnstable(ContentResolver resolver, Uri uri,
                                                         boolean fromSlot) {
        if (!fromSlot) return resolver.acquireUnstableContentProviderClient(uri);
        registryLookup.set(true);
        try {
            return resolver.acquireUnstableContentProviderClient(uri);
        } finally {
            registryLookup.remove();
        }
    }

    private static Bundle callUnstable(ContentResolver resolver, Uri uri, String method,
                                       String arg, Bundle extras, boolean fromSlot) throws RemoteException {
        // A stable AMS reference can kill the caller when the provider dies, even in the middle
        // of call(). The control Binder already owns slot liveness and generation cleanup.
        try (ContentProviderClient client = acquireUnstable(resolver, uri, fromSlot)) {
            return client == null ? null : client.call(method, arg, extras);
        }
    }

    static Bundle callUnstableSlot(ContentResolver resolver, Uri uri, String method, String arg,
                                   Bundle extras) {
        try {
            return callUnstable(resolver, uri, method, arg, extras, false);
        } catch (RemoteException e) {
            // Never replay mutations or one-use dispatch tickets. The caller handles a missing
            // receipt while the generation-scoped death recipient recycles the dead slot.
            Log.i(TAG, "SLOT_RPC_UNAVAILABLE authority=" + uri.getAuthority()
                    + " method=" + method + " error=" + e.getClass().getSimpleName());
            return null;
        }
    }

    private Bundle callSlot(Uri uri, String method, String arg, Bundle extras) {
        return callUnstableSlot(getContext().getContentResolver(), uri, method, arg, extras);
    }

    public static final String M_BROADCAST_TICKET = "broadcastTicket";
    public static final String M_BROADCAST_REVOKE = "broadcastRevoke";
    public static final String M_BROADCAST_ROUTE = "broadcastRoute";
    public static final String M_NOTIFICATION_TICKET = "notificationTicket";
    public static final String M_NOTIFICATION_ROUTE = "notificationRoute";
    public static final String M_PING = "ping";
    public static final String M_PACKAGE_META = "queryPackageMeta";
    public static final String M_LIST_PACKAGES = "listPackages";
    public static final String M_LOAD_GUEST_IN_SLOT = "loadGuestInSlot";
    public static final String M_LAUNCH_GUEST_IN_SLOT = "launchGuestInSlot";
    public static final String M_RECOVER_GUEST = "recoverGuest";
    public static final String M_ENSURE_GUEST_PROCESS = "ensureGuestProcess";
    public static final String M_ACTIVITY_STUB = "activityStub";
    public static final String M_RESOLVE_CROSS_GUEST_ACTIVITY = "resolveCrossGuestActivity";
    public static final String M_QUERY_CROSS_GUEST_PACKAGE = "queryCrossGuestPackage";
    public static final String M_ACQUIRE_GUEST_PROVIDER = "acquireGuestProvider";
    public static final String M_SET_LOCATION_PROFILE = "setLocationProfile";
    public static final String M_GET_LOCATION_PROFILE = "getLocationProfile";
    public static final String M_CLEAR_LOCATION_PROFILE = "clearLocationProfile";
    /** 单写权威端的虚拟化配置快照（宿主主进程写，槽位只读）。 */
    private static final Object sConfigLock = new Object();
    public static final String M_GET_VIRTUAL_CONFIG = "getVirtualConfig";
    public static final String M_SET_VIRTUAL_CONFIG = "setVirtualConfig";
    /** 宿主主进程专用的令牌登记入口；其它进程调用一律拒绝。 */
    public static final String M_AUTH_HOST_CONTROL = "authHostControl";
    /** 槽位进程冷启动时向 :hs 登记一次性能力令牌（只回哈希 + registryPid）。 */
    public static final String M_BOOTSTRAP_SLOT_AUTH = "bootstrapSlotAuth";
    /** 宿主主进程 -> :hs -> 活体槽位：转发定位探针（快照/运行）。 */
    public static final String M_FORWARD_LOCATION_SNAPSHOT = "forwardLocationSnapshot";
    public static final String M_FORWARD_LOCATION_PROBE = "forwardLocationProbe";

    /** 管理入口（写/清除/注错/装载）必须携带的进程内鉴权令牌字段。 */
    public static final String EXTRA_HOST_TOKEN = "host_token";
    /** host-main 控制 Binder：旧主进程死亡后才允许新主进程重新登记。 */
    public static final String EXTRA_HOST_CONTROL = "host_control";
    /** 槽位能力令牌：:hs 转发特权 call() 时携带的原始令牌字段。 */
    public static final String EXTRA_SLOT_TOKEN = "_c_slot_token";
    /**
     * P5-REG-3：一次性派发票据。:hs 在 sStateLock 内为每次 load/launch 派发签发，
     * 目标槽位在产生任何副作用前必须向 :hs 原子核销；核销时重新校验调用者预留。
     */
    public static final String EXTRA_DISPATCH_ID = "_c_dispatch_id";
    /** 槽位 -> :hs 的派发票据核销入口。 */
    public static final String M_REDEEM_DISPATCH = "redeemDispatch";
    /** 槽位登记回执：sha256(slotControlToken) 十六进制。 */
    public static final String EXTRA_SLOT_HASH = "slotTokenHash";
    /** 槽位登记回执：:hs 的 PID（槽位据此校验特权 call() 的调用方 PID）。 */
    public static final String EXTRA_REGISTRY_PID = "registryPid";
    /** P5-REG-P1：槽位 bootstrap 必须携带自己的活体控制 Binder（:hs 先 linkToDeath）。 */
    public static final String EXTRA_SLOT_CONTROL = "slot_control";

    /** 槽位数量与 manifest 中 :p0..:pN 保持一致（tools/gen_stubs.py SLOTS）。 */
    public static final int SLOT_COUNT = 8;

    private static final java.util.HashMap<String, String> sApk = new java.util.HashMap<>();
    private static final java.util.HashMap<String, String[]> sSplits = new java.util.HashMap<>();

    /** 按客体包名发布的单一不可变内容版本；远端槽只读这里，不读自身旧缓存。 */
    private static final class ContentVersion {
        final String apk;
        final String[] splits;
        final String digest;

        final java.util.Map<String, ActivityInfo> activities;
        volatile CrossGuestIndex crossIndex;
        final java.util.Map<String, ActivityInfo> receivers = new java.util.HashMap<>();
        BroadcastTickets broadcastTickets = new BroadcastTickets();
        final java.util.Map<String, String> tickets = new java.util.HashMap<>();

        ContentVersion(String apk, String[] splits, String digest, java.util.Map<String, ActivityInfo> activities) {
            this.activities = activities;
            this.apk = apk;
            this.splits = splits == null ? null : splits.clone();
            this.digest = digest;
        }
    }

    private static final java.util.HashMap<String, ContentVersion> sPublished =
            new java.util.HashMap<>();

    /** 按客体包名独立保存的虚拟定位配置；不同客体之间绝不共享/回退。 */
    private static final java.util.HashMap<String, com.elegy.container.location.VirtualLocationProfile>
            sLocationProfiles = new java.util.HashMap<>();

    /**
     * P5-PROXY-1：profile 序号分配、每客体配置发布、每客体版本/代次更新全部由
     * 同一把 {@link #sProfileLock} 保护。旧写者不可能在释放锁后晚发布，版本绝不倒退。
     */
    private static final Object sProfileLock = new Object();
    /** 每个客体的 profile 代次（仅用于脱敏日志关联与推送观测）。 */
    private static final java.util.HashMap<String, Long> sProfileGen = new java.util.HashMap<>();
    /** 全局单调 registryVersion 与每包最近版本（clear 也保留墓碑版本）。 */
    private static long sProfileSeq;
    private static boolean sProfileSeqLoaded;
    private static final java.util.HashMap<String, Long> sProfileVersions =
            new java.util.HashMap<>();
    /** P5-PROXY-1：:hs 冷启动后的高水位；跨进程重启严格单调。 */
    private static final String PROFILE_SEQ_FILE = "loc_profile_seq.dat";

    /**
     * 宿主主进程的进程内鉴权令牌（只在 :hs 内存中保存 SHA-256）。
     *
     * <p>槽位进程与宿主共 UID，所以仅凭 UID/来参包名无法区分“宿主调试入口”与
     * “客体进程”。管理入口要求：调用 PID 经 AMS 同 UID 进程表判定为宿主主进程、
     * 该 PID 不在任何槽位记录中，并携带只有宿主主进程能拿到的随机令牌。</p>
     */
    private static final Object sAuthLock = new Object();
    private static byte[] sHostTokenHash;
    private static volatile int sHostMainPid;
    private static android.os.IBinder sHostControlBinder;

    /**
     * 槽位能力令牌表：按槽位进程 PID 索引，:hs 保留原始令牌，只把
     * sha256(token) 与 registryPid 在 bootstrap 同步回执里交给槽位。
     * 槽位只保存哈希，因此即使客体代码在同一进程内反射读取字段也拿不到原始令牌。
     */
    private static final Object sSlotAuthLock = new Object();
    private static final java.util.HashMap<Integer, SlotAuth> sSlotAuth =
            new java.util.HashMap<>();

    private static final class SlotAuth {
        final String rawToken;
        final byte[] hash;
        final long createdMs;
        final int slot;
        final int generation;
        volatile android.os.IBinder controlBinder;

        SlotAuth(String rawToken, byte[] hash, long createdMs, int slot, int generation) {
            this.rawToken = rawToken;
            this.hash = hash;
            this.createdMs = createdMs;
            this.slot = slot;
            this.generation = generation;
        }
    }

    /** P5-REG-4：日志用的包名标签；非协议内合法包名一律折叠。 */
    private static String safePackageLabel(String pkg) {
        if (pkg == null) {
            return "none";
        }
        return pkg.matches("[A-Za-z][A-Za-z0-9_.]{0,127}") ? pkg : "<invalid>";
    }

    private static String pkgKey(String pkg, String process) {
        return pkg + "#" + normProcess(pkg, process);
    }

    private static final int RESERVED = 0;
    private static final int LOADING = 1;
    private static final int READY = 2;
    private static final int RECYCLING = 3;

    private static final class SlotRecord {
        final String key;
        final String id;
        final String pkg;
        final String process;
        final String digest;
        final int slot;
        final int generation;
        final ActivityStubPool activityStubs;
        final String restartProof = java.util.UUID.randomUUID().toString();
        boolean recoveryLaunch;
        int state;
        boolean loadRedeemed;
        /** 槽位控制 Binder；所有活体校验都必须同时检查它与 isBinderAlive()。 */
        android.os.IBinder controlBinder;
        android.os.IBinder liveness;
        int pid;
        Bundle result;
        /** 同进程换版时在途 RESERVED/LOADING 槽被标记过期，待绑定进程退出后才释槽。 */
        boolean expired;

        SlotRecord(String key, String id, String pkg, String process, String digest,
                   int slot, int generation) {
            this.key = key;
            this.id = id;
            this.pkg = pkg;
            this.process = process;
            this.digest = digest;
            this.slot = slot;
            this.generation = generation;
            this.activityStubs = new ActivityStubPool(pkg);
        }
    }

    /**
     * P5-REG-3：调用者的预留身份。客体 ensure/launch 必须在提交或派发前，
     * 于 sStateLock 内用这份快照重新验证“槽位、代次、内容版本、活体 Binder”四者一致。
     */
    private static final class CallerReservation {
        final SlotRecord rec;
        final int slot;
        final int generation;
        final String pkg;
        final String contentDigest;

        final int pid;
        final android.os.IBinder control;
        final boolean duringLoad;

        CallerReservation(SlotRecord rec) {
            this(rec, false);
        }

        CallerReservation(SlotRecord rec, boolean allowInitializing) {
            this.pid = rec.pid;
            this.control = rec.controlBinder;
            this.duringLoad = allowInitializing && rec.state == LOADING;
            this.rec = rec;
            this.slot = rec.slot;
            this.generation = rec.generation;
            this.pkg = rec.pkg;
            this.contentDigest = rec.digest;
        }
    }

    /**
     * P5-REG-3：一次性派发票据，严格绑定
     * {@code (operation, callerReservation, targetReservation, targetDigest)}。
     *
     * <p>派发前在 sStateLock 内签发；目标槽位产生任何副作用前向 :hs 原子核销。
     * {@code target} 保存签发瞬间的 {@link SlotRecord} <b>对象身份</b>，核销时要求
     * {@code sRecords}/{@code sSlots} 仍指向同一对象、同一代次、同一摘要——因此
     * 槽位被回收/换代/换版后再拿旧票据来核销一律失败。</p>
     */
    private static final class DispatchTicket {
        final String id;
        final String operation;
        final SlotRecord target;
        final String key;
        final int slot;
        final int generation;
        final String pkg;
        final String digest;
        final CallerReservation caller;
        final long createdMs;
        BroadcastTickets.Grant broadcast;

        DispatchTicket(String id, String operation, SlotRecord target,
                       CallerReservation caller, long createdMs) {
            this.id = id;
            this.operation = operation;
            this.target = target;
            this.key = target.key;
            this.slot = target.slot;
            this.generation = target.generation;
            this.pkg = target.pkg;
            this.digest = target.digest;
            this.caller = caller;
            this.createdMs = createdMs;
        }
    }

    private static final java.util.HashMap<String, DispatchTicket> sDispatch =
            new java.util.HashMap<>();
    private static long sDispatchSeq;
    private static final long DISPATCH_TTL_MS = 30_000L;

    private static final java.util.HashMap<String, SlotRecord> sRecords =
            new java.util.HashMap<>();
    private static final java.util.HashMap<Integer, SlotRecord> sSlots =
            new java.util.HashMap<>();
    private static final java.util.HashMap<String, Object> sMonitors =
            new java.util.HashMap<>();
    private static final Object sStateLock = new Object();
    private static final java.util.HashMap<Integer, Integer> sSlotGen =
            new java.util.HashMap<>();
    private static final GuestRestart.Death[] sRestartDeaths = new GuestRestart.Death[SLOT_COUNT];

    private static String normProcess(String pkg, String process) {
        return process == null || process.isEmpty() || pkg.equals(process) ? pkg : process;
    }

    private static String slotId(String pkg, String process) {
        return pkg + "@" + normProcess(pkg, process);
    }

    private static Object monitorFor(String id) {
        synchronized (sStateLock) {
            Object m = sMonitors.get(id);
            if (m == null) {
                m = new Object();
                sMonitors.put(id, m);
            }
            return m;
        }
    }

    private static String snapshotDigest(String path) {
        if (path == null) {
            return null;
        }
        java.io.File f = new java.io.File(path);
        java.io.File parent = f.getParentFile();
        String name = f.getName();
        if (parent == null || !"staged".equals(parent.getName())
                || !name.matches("[0-9a-f]{64}")) {
            return null;
        }
        return name;
    }

    private static int freeSlotLocked() {
        for (int i = 0; i < SLOT_COUNT; i++) {
            if (!sSlots.containsKey(i)) {
                return i;
            }
        }
        throw new IllegalStateException("ERR_NO_FREE_SLOT:slot");
    }

    private static void killRecordLocked(SlotRecord rec) {
        killRecordLocked(rec, false);
    }

    private static void killRecordLocked(SlotRecord rec, boolean releaseUnbound) {
        rec.state = RECYCLING;
        int pid = rec.pid;
        if (pid > 0) {
            try {
                android.os.Process.killProcess(pid);
            } catch (Throwable ignored) {
            }
        }
        // 进程一旦离开，其 PID 的能力令牌必须作废：允许新进程用同一 PID 重新 bootstrap。
        dropSlotAuthForPid(pid);
        if (rec.controlBinder == null && pid <= 0) {
            // 已标记过期的在途握手槽：保持占用，等绑定线程自己收尾；
            // 只有明确失败（releaseUnbound）才立刻释放这个尚无进程的槽。
            if (!rec.expired || releaseUnbound) {
                sRecords.remove(rec.key);
                sSlots.remove(rec.slot);
            }
        }
    }

    /**
     * 槽位存活判定只信 Binder：握手阶段拿到的控制 Binder 注册过 linkToDeath，
     * 它比 /proc/&lt;pid&gt;（同 UID 跨进程在 Android 16 上不可见）和 getUidForPid
     * （对不可见进程返回 -1）都可靠。
     */
    private static boolean binderAlive(SlotRecord rec) {
        return rec != null && rec.controlBinder != null && rec.controlBinder.isBinderAlive();
    }

    private static boolean binderAlive(android.os.IBinder binder) {
        return binder != null && binder.isBinderAlive();
    }

    private String mProcessName;

    @Override
    public boolean onCreate() {
        mProcessName = Application.getProcessName();
        synchronized (sConfigLock) {
            try {
                VirtualConfigStore store = configStore();
                if (store.read().version == 0) store.apply("boot=host");
            } catch (java.io.IOException error) {
                Log.w(TAG, "CONFIG_INIT_FAILED", error);
            }
        }
        Log.i(TAG, "REGISTRY_ONCREATE process=" + mProcessName
                + " pid=" + Process.myPid() + " uid=" + Process.myUid());
        return true;
    }

    private VirtualConfigStore configStore() {
        return new VirtualConfigStore(new java.io.File(getContext().getDataDir(), "config-host"));
    }

    private Bundle setVirtualConfig(Bundle extras) throws java.io.IOException {
        requireHostWrite(M_SET_VIRTUAL_CONFIG, extras);
        VirtualConfiguration config;
        java.util.List<SlotRecord> targets = new java.util.ArrayList<>();
        synchronized (sConfigLock) {
            VirtualConfigStore.Snapshot snap = configStore().apply(extras.getString("payload", ""));
            config = new VirtualConfiguration(snap.version, snap.payload);
            synchronized (sStateLock) {
                for (SlotRecord r : sSlots.values()) {
                    if (r.state == READY && !r.expired && binderAlive(r)) targets.add(r);
                }
            }
        }
        java.util.List<Bundle> receipts = new java.util.ArrayList<>();
        boolean all = true;
        // No registry lock across Binder. A racing SET may supersede this version, but
        // the receiving runtime will never apply an older version over a newer one.
        for (SlotRecord r : targets) {
            Bundle receipt = pushSlotConfig(r, config);
            boolean ok;
            synchronized (sStateLock) {
                ok = sSlots.get(r.slot) == r && r.state == READY && !r.expired
                        && binderAlive(r) && exactConfigReceipt(receipt, r, config, false);
            }
            all &= ok;
            Bundle item = new Bundle();
            item.putInt("slot", r.slot);
            item.putInt("generation", r.generation);
            item.putBoolean("ok", ok);
            if (ok) {
                item.putLong("version", receipt.getLong("version"));
                item.putString("model", receipt.getString("model"));
            }
            receipts.add(item);
            Log.i(TAG, "CONFIG_ACK phase=hot slot=" + r.slot + " gen=" + r.generation
                    + " version=" + config.version() + " ok=" + ok);
        }
        Bundle out = new Bundle();
        out.putBoolean("committed", true);
        out.putLong("version", config.version());
        out.putParcelableArray("slots", receipts.toArray(new Bundle[0]));
        out.putInt("targets", targets.size());
        synchronized (sConfigLock) {
            if (configStore().read().version != config.version()) {
                out.putString("error", "ERR_STALE:configVersion");
                all = false;
            } else if (!all) {
                out.putString("error", "ERR_RECEIPT:configVersion");
            }
        }
        out.putBoolean("ok", all);
        return out;
    }

    private Bundle pushSlotConfig(SlotRecord r, VirtualConfiguration config) {
        String token = slotTokenForPid(r.pid);
        if (token == null) return null;
        Bundle request = new Bundle();
        request.putString(EXTRA_SLOT_TOKEN, token);
        request.putInt("slot", r.slot);
        request.putInt("generation", r.generation);
        request.putInt("pid", r.pid);
        request.putString("pkg", r.pkg);
        request.putString("digest", r.digest);
        request.putLong("version", config.version());
        request.putString("payload", config.payload());
        try {
            return callSlot(slotUri(r.slot),
                    com.elegy.container.stub.BaseStubProvider.M_REFRESH_VIRTUAL_CONFIG, null, request);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static boolean exactConfigReceipt(Bundle receipt, SlotRecord r,
                                              VirtualConfiguration config, boolean allowNonio) {
        return receipt != null && receipt.getBoolean("ok")
                && receipt.getInt("slot", -1) == r.slot
                && receipt.getInt("generation", -1) == r.generation
                && receipt.getInt("pid", -1) == r.pid && r.pkg.equals(receipt.getString("pkg"))
                && receipt.getLong("version", -1) == config.version()
                && (config.model().equals(receipt.getString("model"))
                    || (allowNonio && receipt.containsKey("model") && receipt.getString("model") == null));
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        long begin = System.currentTimeMillis();
        Bundle out = new Bundle();
        out.putString("hsProcess", mProcessName);
        out.putInt("hsPid", Process.myPid());
        out.putInt("hsUid", Process.myUid());
        Throwable callFailure = null;
        try {
            switch (method == null ? "" : method) {
                case M_PING:
                    out.putBoolean("ok", true);
                    break;
                case M_PACKAGE_META:
                    out.putAll(packageMeta(extras));
                    out.putBoolean("ok", true);
                    break;
                case M_LIST_PACKAGES:
                    out.putStringArray("packages", listPackages());
                    out.putBoolean("ok", true);
                    break;
                case M_LOAD_GUEST_IN_SLOT:
                    // P5-REG-5：鉴权也必须在 loadGuestInSlot 的最外层 try/finally 内：
                    // 一旦 Binder 已收到 FD，鉴权失败同样要关闭全部 owned 描述符。
                    out.putAll(loadGuestInSlot(extras, true));
                    out.putBoolean("dispatchOk", true);
                    break;
                case M_LAUNCH_GUEST_IN_SLOT:
                    out.putAll(launchGuestInSlot(extras, null));
                    out.putBoolean("dispatchOk", true);
                    break;
                case M_BROADCAST_REVOKE:
                case M_BROADCAST_TICKET:
                case M_BROADCAST_ROUTE:
                case M_NOTIFICATION_TICKET:
                case M_NOTIFICATION_ROUTE:
                case M_RECOVER_GUEST:
                case M_ACTIVITY_STUB:
                case M_RESOLVE_CROSS_GUEST_ACTIVITY:
                case M_QUERY_CROSS_GUEST_PACKAGE:
                case M_ENSURE_GUEST_PROCESS:
                case M_ACQUIRE_GUEST_PROVIDER: {
                    java.util.List<Object> owned = new java.util.ArrayList<>();
                    try {
                        collectAllDescriptors(extras, owned);
                        if (!owned.isEmpty()) throw new IllegalArgumentException("ERR_UNEXPECTED_FIELD:descriptor");
                        if (M_BROADCAST_TICKET.equals(method) || M_BROADCAST_ROUTE.equals(method)
                                || M_BROADCAST_REVOKE.equals(method)) {
                            out.putAll(broadcastRoute(method, extras));
                        } else if (M_NOTIFICATION_TICKET.equals(method) || M_NOTIFICATION_ROUTE.equals(method)) {
                            out.putAll(notificationRoute(method, extras));
                        } else if (M_RECOVER_GUEST.equals(method)) {
                            out.putAll(recoverGuest(extras));
                        } else if (M_ACTIVITY_STUB.equals(method)) {
                            out.putAll(activityStub(extras));
                        } else if (M_RESOLVE_CROSS_GUEST_ACTIVITY.equals(method)) {
                            resolveCrossGuestActivity(extras, out);
                        } else if (M_QUERY_CROSS_GUEST_PACKAGE.equals(method)) {
                            out.putAll(queryCrossGuestPackage(arg, extras));
                        } else if (M_ENSURE_GUEST_PROCESS.equals(method)) {
                            out.putAll(ensureGuestProcess(extras));
                            out.putBoolean("dispatchOk", true);
                        } else {
                            out.putAll(acquireGuestProvider(arg, extras));
                        }
                    } finally {
                        closeAllOwned(owned);
                    }
                    break;
                }
                case M_SET_LOCATION_PROFILE:
                    out.putAll(setLocationProfile(extras));
                    break;
                case M_GET_LOCATION_PROFILE:
                    out.putAll(getLocationProfile(extras));
                    out.putBoolean("ok", true);
                    break;
                case M_GET_VIRTUAL_CONFIG: {
                    VirtualConfigStore.Snapshot snap;
                    synchronized (sConfigLock) {
                        snap = configStore().read();
                    }
                    out.putBoolean("ok", true);
                    out.putLong("version", snap.version);
                    out.putString("payload", snap.payload);
                    break;
                }
                case M_SET_VIRTUAL_CONFIG:
                    out.putAll(setVirtualConfig(extras));
                    break;
                case M_CLEAR_LOCATION_PROFILE:
                    out.putAll(clearLocationProfile(extras));
                    break;
                case M_AUTH_HOST_CONTROL:
                    out.putAll(authHostControl(extras));
                    out.putBoolean("ok", true);
                    break;
                case M_BOOTSTRAP_SLOT_AUTH:
                    out.putAll(bootstrapSlotAuth(extras));
                    out.putBoolean("ok", true);
                    break;
                case M_REDEEM_DISPATCH:
                    out.putAll(redeemDispatch(extras));
                    break;
                case M_FORWARD_LOCATION_SNAPSHOT:
                    out.putAll(forwardSlotProbe(
                            com.elegy.container.stub.BaseStubProvider.M_LOCATION_SNAPSHOT,
                            "forwardLocationSnapshot", extras));
                    break;
                case M_FORWARD_LOCATION_PROBE:
                    out.putAll(forwardSlotProbe(
                            com.elegy.container.stub.BaseStubProvider.M_RUN_LOCATION_PROBE,
                            "forwardLocationProbe", extras));
                    break;
                default:
                    // P5-REG-4：任意传入的 method 绝不进入回执或日志。
                    out.putBoolean("ok", false);
                    out.putString("error", "ERR_UNKNOWN:method");
            }
        } catch (Throwable t) {
            // P5-REG-4：日志只记录白名单方法名与固定错误码，绝不回显原始 method 名
            // 或 SecurityException.getMessage()。
            callFailure = t;
            final String logErr = sanitizeError(t);
            Log.e(TAG, "REGISTRY_CALL_FAIL method=" + whitelistMethod(method)
                    + " err=" + logErr);
            out.putBoolean("ok", false);
            // 回执同样只允许固定码；唯一的例外是控制入口的 4 条"规范拒绝串"——
            // 它们由本类常量精确拼出、逐字全等匹配（不是 t.getMessage() 透传），
            // 且被既有探针/门禁当作协议固定值消费。
            out.putString("error", receiptError(t));
        }
        if ((M_LOAD_GUEST_IN_SLOT.equals(method) || M_LAUNCH_GUEST_IN_SLOT.equals(method))
                && !out.getBoolean("ok") && isTrustedHostMainCaller()) {
            // Failure metadata is for the trusted frontend. Only fixed text crosses this boundary.
            DiagStage stage = M_LOAD_GUEST_IN_SLOT.equals(method) ? DiagStage.REGISTRY_ALLOC
                    : DiagStage.ACTIVITY_LAUNCH;
            String code = out.getString("error", "ERR_RECEIPT:slot");
            if (callFailure instanceof SlotLoadFailure) {
                SlotLoadFailure failed = (SlotLoadFailure) callFailure;
                copyDiagnosticReference(failed.reference, out);
            }
            if (!out.containsKey("err_report_id")) {
                if ("ERR_UNAVAILABLE:slot".equals(code)) stage = DiagStage.SLOT_BIND;
                String pkg = null;
                try {
                    if (extras != null) pkg = extras.getString("pkg");
                } catch (RuntimeException ignored) {
                    // Invalid parcel data can itself have caused the launch failure.
                }
                DiagReport report = DiagRecorder.capture(getContext(), stage, code,
                        callFailure != null ? callFailure : new IllegalStateException(code),
                        pkg, out.getInt("slot", -1), out.getInt("generation", -1), Process.myPid());
                putDiagnosticReference(out, report.reportId, stage);
            }
            out.putString("err", code);
        }
        out.putLong("costMs", System.currentTimeMillis() - begin);
        boolean quietCrossGuest = M_QUERY_CROSS_GUEST_PACKAGE.equals(method)
                || (M_RESOLVE_CROSS_GUEST_ACTIVITY.equals(method) && !out.getBoolean("matched"));
        if (!quietCrossGuest || !out.getBoolean("ok")) {
            Log.i(TAG, "REGISTRY_CALL method=" + whitelistMethod(method)
                    + " ok=" + out.getBoolean("ok")
                    + " costMs=" + out.getLong("costMs") + " bytes~" + out.toString().length());
        }
        return out;
    }

    // ------------------------------------------------------------ 槽位调度

    /**
     * P5-REG-3：在 sStateLock 内签发一次性派发票据。调用方必须已通过
     * {@link #requireCallerReservationLocked}，票据因此严格绑定当时的调用者预留、
     * 目标槽位与代际；任何一轮预留在派发前失效，核销都会失败并拒绝执行。
     */
    private static String issueDispatchLocked(String operation, SlotRecord rec,
                                              CallerReservation caller) {
        long now = System.currentTimeMillis();
        pruneDispatchLocked(now);
        int seq = ++sDispatchSeq > Integer.MAX_VALUE ? 1 : (int) sDispatchSeq;
        byte[] raw = new byte[16];
        new java.security.SecureRandom().nextBytes(raw);
        String id = seq + "-" + hex(raw);
        sDispatch.put(id, new DispatchTicket(id, operation, rec, caller, now));
        return id;
    }

    private static void pruneDispatchLocked(long now) {
        java.util.Iterator<DispatchTicket> it = sDispatch.values().iterator();
        while (it.hasNext()) {
            DispatchTicket t = it.next();
            if (now - t.createdMs > DISPATCH_TTL_MS) {
                it.remove();
            }
        }
    }

    /**
     * P5-REG-3：槽位在产生任何副作用前原子核销派发票据。
     *
     * <p>核销在 {@link #sStateLock} 内完成，且<b>全部</b>校验通过后才真正消费票据：
     * <ol>
     *   <li>票据存在、未过期，且 {@code operation} 与本次调用完全一致；</li>
     *   <li>调用者身份只取内核 {@link Binder#getCallingPid()} /
     *       {@link Binder#getCallingUid()}——<b>绝不</b>读取 Bundle 里可选的 PID；
     *       调用 PID 经 AMS 解析出的进程名必须就是目标槽位；</li>
     *   <li>目标预留仍是签发时的同一 {@link SlotRecord} 对象、同一 slot/代次/包/摘要，
     *       且控制 Binder 存活；</li>
     *   <li>目标槽位状态合法：拒绝 RECYCLING，拒绝任何已切换发布摘要的 LOADING；</li>
     *   <li>调用者预留（{@link #requireCallerReservationLocked}）依然有效。</li>
     * </ol>
     */
    private Bundle redeemDispatch(Bundle extras) {
        Bundle out = new Bundle();
        out.putBoolean("ok", false);
        final int callingPid = Binder.getCallingPid();
        final int callingUid = Binder.getCallingUid();
        final String id = extras != null ? extras.getString(EXTRA_DISPATCH_ID) : null;
        final String operation = extras != null ? extras.getString("operation") : null;
        final int reqSlot = extras != null ? extras.getInt("slot", -1) : -1;
        final int reqGen = extras != null ? extras.getInt("generation", -1) : -1;
        if (id == null || id.isEmpty()) {
            out.putString("error", "ERR_REQUIRED:dispatch");
            return out;
        }
        if (operation == null || operation.isEmpty()) {
            out.putString("error", "ERR_REQUIRED:operation");
            return out;
        }
        // P5-REG-3：核销入口只信任内核 Binder 身份，彻底移除对 Bundle PID 的信任。
        if (callingPid <= 0 || callingPid == Process.myPid()) {
            out.putString("error", "ERR_DENIED:pid");
            return out;
        }
        if (callingUid != Process.myUid()) {
            out.putString("error", "ERR_DENIED:uid");
            return out;
        }
        // AMS 进程名解析在锁外完成（避免持锁做跨进程查询）；不可判定即 fail-closed。
        final int callerSlot = slotFromProcessName(amsProcessName(callingPid));
        if (callerSlot < 0) {
            out.putString("error", "ERR_DENIED:process");
            return out;
        }
        synchronized (sStateLock) {
            long now = System.currentTimeMillis();
            pruneDispatchLocked(now);
            final DispatchTicket t = sDispatch.get(id);
            if (t == null) {
                out.putString("error", "ERR_STALE:dispatch");
                return out;
            }
            final SlotRecord rec = t.target;
            boolean valid = t.operation.equals(operation)
                    && callerSlot == t.slot
                    && reqSlot == t.slot
                    && reqGen == t.generation
                    && rec != null
                    && sRecords.get(t.key) == rec
                    && sSlots.get(t.slot) == rec
                    && rec.generation == t.generation
                    && rec.slot == t.slot
                    && rec.pkg.equals(t.pkg)
                    && rec.digest.equals(t.digest)
                    && !rec.expired
                    && (rec.pid <= 0 || rec.pid == callingPid)
                    && rec.controlBinder != null
                    && rec.controlBinder.isBinderAlive();
            if (valid) {
                // 目标槽位状态：只接受 LOADING（装载握手）与 READY（启动派发）。
                if (rec.state == LOADING) {
                    // 在途 LOADING 期间主包可能已换版：发布摘要一旦切换，旧票据作废。
                    ContentVersion current = sPublished.get(rec.pkg);
                    if (current == null || !current.digest.equals(t.digest)) {
                        valid = false;
                    }
                } else if (rec.state != READY) {
                    valid = false;
                }
            }
            if (valid && t.caller != null) {
                try {
                    requireCallerReservationLocked(t.caller);
                } catch (Throwable denied) {
                    valid = false;
                }
            }
            if (t.broadcast != null && t.broadcast.revoked) valid = false;
            if (!valid) {
                // 校验失败不消费票据：状态在此后可能恢复，票据仍受 TTL 约束。
                out.putString("error", "ERR_STALE:dispatch");
                return out;
            }
            // 全部校验通过后才原子消费（一次性）。
            sDispatch.remove(id);
            if (t.broadcast != null) {
                out.putString("cls", t.broadcast.receiver);
                out.putBoolean("implicit", t.broadcast.implicit);
            }
            if (com.elegy.container.stub.BaseStubProvider.M_LOAD_GUEST.equals(operation)) {
                rec.loadRedeemed = true;
            }
            out.putBoolean("ok", true);
            out.putInt("slot", t.slot);
            out.putInt("generation", t.generation);
            Log.i(TAG, "REGISTRY_DISPATCH_REDEEM op=" + t.operation
                    + " slot=" + t.slot + " gen=" + t.generation
                    + " pid=" + callingPid + " consumed=true");
            return out;
        }
    }

    /**
     * explicitLoad=true 只由 M_LOAD_GUEST_IN_SLOT 显式装载接口进入，只有它可以发布/更新包版本；
     * ensureGuestProcess 走 explicitLoad=false，只复用当前已发布版本，绝不把此前读到的旧版本
     * 重新发布覆盖并发换版，并在调度与提交 READY 两个阶段都在锁内复核版本仍然最新。
     */
    private Bundle loadGuestInSlot(Bundle extras, boolean explicitLoad) throws Exception {
        return loadGuestInSlot(extras, explicitLoad, null);
    }

    /**
     * P5-REG-5/P0-04：显式装载的鉴权、base FD、legacy split FD 与整个 split 数组
     * 遍历全部收进同一个最外层 try/finally。
     *
     * <p>数组遍历先把每一个 {@link android.os.ParcelFileDescriptor} 元素第一时间
     * 加入 owned，全部扫描完才做畸形类型检查；这样即使中间夹着畸形元素，后续
     * 合法 FD 也一定会被关闭，绝不泄漏。</p>
     */
    private Bundle loadGuestInSlot(Bundle extras, boolean explicitLoad,
                                   CallerReservation caller) throws Exception {
        // P5-REG-5/P0-04：Binder 已经把 FD 反序列化到本进程，任何鉴权失败、类型
        // 错误或业务拒绝的早退都不得让这些描述符泄漏。所有权容器先建立，收集动作
        // 放进最外层 try：即使扫描中途抛异常，已收进容器的描述符也一定被关闭。
        final java.util.List<Object> owned = new java.util.ArrayList<>();
        try {
            collectAllDescriptors(extras, owned);
            if (extras == null) {
                throw new IllegalArgumentException("ERR_REQUIRED:extras");
            }
            if (explicitLoad) {
                requireHostWrite("loadGuestInSlot", extras);
            }
            final android.os.ParcelFileDescriptor apkPfd = descriptorAt(extras, "apk_pfd");
            // 兼容旧 split_pfd 键：即使本次优先使用数组，也要纳入所有权并关闭。
            final android.os.ParcelFileDescriptor legacySplit =
                    descriptorAt(extras, "split_pfd");
            final java.util.List<android.os.ParcelFileDescriptor> splitPfds =
                    new java.util.ArrayList<>();
            boolean malformed = false;
            boolean hadSplitArray = false;
            final Object raw = extras.get("split_pfds");
            if (raw instanceof android.os.Parcelable[]) {
                hadSplitArray = true;
                for (android.os.Parcelable pp : (android.os.Parcelable[]) raw) {
                    if (pp instanceof android.os.ParcelFileDescriptor) {
                        splitPfds.add((android.os.ParcelFileDescriptor) pp);
                    } else {
                        // 畸形元素不中断遍历：后续合法 FD 仍需进入 owned 并被关闭。
                        malformed = true;
                    }
                }
            } else if (raw instanceof java.util.List) {
                hadSplitArray = true;
                for (Object o : (java.util.List<?>) raw) {
                    if (o instanceof android.os.ParcelFileDescriptor) {
                        splitPfds.add((android.os.ParcelFileDescriptor) o);
                    } else {
                        malformed = true;
                    }
                }
            } else if (raw != null) {
                malformed = true;
            }
            if (malformed) {
                throw new IllegalArgumentException("ERR_INVALID_TYPE:split_pfds");
            }
            if (!hadSplitArray && legacySplit != null) {
                splitPfds.add(legacySplit);
            }
            return loadGuestInSlotInner(extras, explicitLoad, apkPfd,
                    splitPfds.toArray(new android.os.ParcelFileDescriptor[0]), caller, false);
        } finally {
            closeAllOwned(owned);
        }
    }

    /**
     * P5-REG-5：统一 FD 所有权遍历器（{@code BaseStubProvider} 也复用本实现）。
     *
     * <p>已知键先无条件纳入所有权（<b>不论其容器形状是否合法</b>），随后逐键扫描
     * 整个 Bundle。整棵容器树用显式工作栈遍历，没有递归深度上限；
     * IdentityHashMap 只用于阻断重复与自引用。</p>
     *
     * <p>合法 null key 同样参与遍历，绝不跳过；每个 key/元素的读取异常单独隔离，
     * 某个键反序列化失败不得中止同级其它键的 FD 收集。{@link
     * android.os.ParcelFileDescriptor}、{@link android.content.res.AssetFileDescriptor}
     * 以及 Intent/Bundle 容器中的描述符全部进入 owned，由 finally 统一关闭。</p>
     */
    public static void collectAllDescriptors(
            Bundle extras, final java.util.List<Object> owned) {
        if (extras == null || owned == null) {
            return;
        }
        final java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<>();
        final java.util.IdentityHashMap<Object, Boolean> visited =
                new java.util.IdentityHashMap<>();
        // 已知键优先：标量、数组、List、Bundle 及其任意嵌套组合都先收所有权。
        for (String key : new String[]{"apk_pfd", "split_pfd", "split_pfds"}) {
            try {
                addDescriptorContainer(extras.get(key), owned, seen, visited);
            } catch (Throwable t) {
                Log.w(TAG, "REGISTRY_DESCRIPTOR_SCAN_FAIL key=" + key);
            }
        }
        // 再全键扫描：任何 _c_* / 未来新增键里的 FD（含嵌套容器）都同样归本进程。
        java.util.List<String> keys = null;
        try {
            keys = new java.util.ArrayList<>(extras.keySet());
        } catch (Throwable t) {
            Log.w(TAG, "REGISTRY_DESCRIPTOR_KEYSCAN_FAIL");
        }
        if (keys == null) {
            return;
        }
        for (String key : keys) {
            Object v;
            try {
                // null 是合法 Bundle key，必须照常读取，绝不跳过。
                v = extras.get(key);
            } catch (Throwable t) {
                // 单键反序列化失败绝不影响其余键的所有权收集。
                Log.w(TAG, "REGISTRY_DESCRIPTOR_SCAN_FAIL key=" + key);
                continue;
            }
            addDescriptorContainer(v, owned, seen, visited);
        }
    }

    /** 只登记可关闭的 FD 载体；PFD 与 AssetFileDescriptor 各自保持独立身份。 */
    private static void addOwnedDescriptor(Object v,
                                           java.util.List<Object> owned,
                                           java.util.IdentityHashMap<Object, Boolean> seen) {
        if (v instanceof android.os.ParcelFileDescriptor
                || v instanceof android.content.res.AssetFileDescriptor) {
            if (seen.put(v, Boolean.TRUE) == null) {
                owned.add(v);
            }
        }
    }

    /**
     * P5-REG-5：用显式工作栈收集容器中的 FD，不设深度上限。
     *
     * <p>覆盖 Bundle / Parcelable[] / Object[] / Collection / Map /
     * SparseArray / LongSparseArray / Intent 的任意嵌套；Bundle 的 null key
     * 也会读取，每个 key/槽位/元素的读取异常只影响该项，不中止其余项。</p>
     */
    private static void addDescriptorContainer(
            Object root,
            java.util.List<Object> owned,
            java.util.IdentityHashMap<Object, Boolean> seen,
            java.util.IdentityHashMap<Object, Boolean> visited) {
        if (root == null) {
            return;
        }
        final java.util.ArrayDeque<Object> work = new java.util.ArrayDeque<>();
        work.push(root);
        while (!work.isEmpty()) {
            final Object v = work.pop();
            if (v == null) {
                continue;
            }
            if (v instanceof android.os.ParcelFileDescriptor
                    || v instanceof android.content.res.AssetFileDescriptor) {
                addOwnedDescriptor(v, owned, seen);
                continue;
            }
            if (v instanceof android.os.Parcelable[]) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                final android.os.Parcelable[] arr = (android.os.Parcelable[]) v;
                for (int i = 0; i < arr.length; i++) {
                    try {
                        final Object child = arr[i];
                        if (child != null) {
                            work.push(child);
                        }
                    } catch (Throwable t) {
                        // 单个元素读取失败不影响其余元素的所有权收集。
                    }
                }
                continue;
            }
            if (v instanceof Object[]) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                final Object[] arr = (Object[]) v;
                for (int i = 0; i < arr.length; i++) {
                    try {
                        final Object child = arr[i];
                        if (child != null) {
                            work.push(child);
                        }
                    } catch (Throwable t) {
                        // 单个元素读取失败不影响其余元素的所有权收集。
                    }
                }
                continue;
            }
            if (v instanceof Bundle) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                final Bundle b = (Bundle) v;
                java.util.List<String> keys = null;
                try {
                    keys = new java.util.ArrayList<>(b.keySet());
                } catch (Throwable t) {
                    // 键集合本身不可读时只能放弃这一层，不能影响其它容器。
                }
                if (keys == null) {
                    continue;
                }
                for (String k : keys) {
                    try {
                        // null key 是合法键，照常读取。
                        final Object child = b.get(k);
                        if (child != null) {
                            work.push(child);
                        }
                    } catch (Throwable t) {
                        // 单键反序列化失败不影响其余键的 FD 所有权收集。
                    }
                }
                continue;
            }
            if (v instanceof android.util.SparseArray) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                final android.util.SparseArray<?> sa = (android.util.SparseArray<?>) v;
                final int size;
                try {
                    size = sa.size();
                } catch (Throwable t) {
                    continue;
                }
                for (int i = 0; i < size; i++) {
                    try {
                        final Object child = sa.valueAt(i);
                        if (child != null) {
                            work.push(child);
                        }
                    } catch (Throwable t) {
                        // 单个槽位取值失败不影响其余槽位的 FD 所有权收集。
                    }
                }
                continue;
            }
            if (v instanceof android.util.LongSparseArray) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                final android.util.LongSparseArray<?> sa =
                        (android.util.LongSparseArray<?>) v;
                final int size;
                try {
                    size = sa.size();
                } catch (Throwable t) {
                    continue;
                }
                for (int i = 0; i < size; i++) {
                    try {
                        final Object child = sa.valueAt(i);
                        if (child != null) {
                            work.push(child);
                        }
                    } catch (Throwable t) {
                        // 单个槽位取值失败不影响其余槽位的 FD 所有权收集。
                    }
                }
                continue;
            }
            if (v instanceof android.content.Intent) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                try {
                    final Bundle inner = ((android.content.Intent) v).getExtras();
                    if (inner != null) {
                        work.push(inner);
                    }
                } catch (Throwable t) {
                    // extras 不可读时不影响其它容器。
                }
                continue;
            }
            if (v instanceof java.util.Map) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                final java.util.Map<?, ?> map = (java.util.Map<?, ?>) v;
                java.util.List<?> keys = null;
                try {
                    keys = new java.util.ArrayList<>(map.keySet());
                } catch (Throwable t) {
                    // Map 的键集合不可读时放弃这一层。
                }
                if (keys == null) {
                    continue;
                }
                for (Object k : keys) {
                    try {
                        if (k != null) {
                            work.push(k);
                        }
                        final Object child = map.get(k);
                        if (child != null) {
                            work.push(child);
                        }
                    } catch (Throwable t) {
                        // 单个条目的键/值读取失败不影响其余条目。
                    }
                }
                continue;
            }
            if (v instanceof java.util.Collection) {
                if (visited.put(v, Boolean.TRUE) != null) {
                    continue;
                }
                final java.util.Collection<?> collection = (java.util.Collection<?>) v;
                // P5-REG-5：不整体 bulk-copy，避免单个元素读取异常丢掉整个集合。
                if (collection instanceof java.util.List) {
                    final java.util.List<?> list = (java.util.List<?>) collection;
                    final int size;
                    try {
                        size = list.size();
                    } catch (Throwable t) {
                        continue;
                    }
                    for (int i = 0; i < size; i++) {
                        try {
                            final Object o = list.get(i);
                            if (o != null) {
                                work.push(o);
                            }
                        } catch (Throwable t) {
                            // 单个槽位读取失败不影响其余槽位。
                        }
                    }
                } else {
                    final java.util.Iterator<?> it;
                    try {
                        it = collection.iterator();
                    } catch (Throwable t) {
                        continue;
                    }
                    // P5-REG-5：单次 next() 异常不代表剩余元素不可读——隔离该次
                    // 失败继续迭代；连续失败达到上限才停止，避免无法前进的
                    // 迭代器死循环。
                    int consecutiveFailures = 0;
                    while (true) {
                        final boolean hasNext;
                        try {
                            hasNext = it.hasNext();
                        } catch (Throwable t) {
                            break;
                        }
                        if (!hasNext) {
                            break;
                        }
                        try {
                            final Object o = it.next();
                            consecutiveFailures = 0;
                            if (o != null) {
                                work.push(o);
                            }
                        } catch (Throwable t) {
                            if (++consecutiveFailures >= 16) {
                                // 连续失败到上限：保留已获取的元素并结束本集合。
                                break;
                            }
                        }
                    }
                }
            }
        }
    }

    /** 已知键的类型化读取：非 PFD 的非空值一律按畸形类型拒绝（所有权已先行收妥）。 */
    private static android.os.ParcelFileDescriptor descriptorAt(Bundle extras, String key) {
        Object v = extras != null ? extras.get(key) : null;
        if (v == null) {
            return null;
        }
        if (!(v instanceof android.os.ParcelFileDescriptor)) {
            throw new IllegalArgumentException("ERR_INVALID_TYPE:" + key);
        }
        return (android.os.ParcelFileDescriptor) v;
    }

    private static void closeAllOwned(java.util.List<?> owned) {
        if (owned == null) {
            return;
        }
        final java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<>();
        for (Object o : owned) {
            if (o == null || seen.put(o, Boolean.TRUE) != null) {
                continue;
            }
            if (o instanceof android.os.ParcelFileDescriptor) {
                closePfdQuietly((android.os.ParcelFileDescriptor) o);
            } else if (o instanceof android.content.res.AssetFileDescriptor) {
                try {
                    ((android.content.res.AssetFileDescriptor) o).close();
                } catch (Throwable ignored) {
                    // 单个描述符关闭失败不能阻止其余描述符被关闭。
                }
            }
        }
    }

    private Bundle loadGuestInSlotInner(Bundle extras, boolean explicitLoad,
                                        android.os.ParcelFileDescriptor apkPfd,
                                        android.os.ParcelFileDescriptor[] splitPfds,
                                        CallerReservation caller, boolean registeredLoad)
            throws Exception {
        String apk = extras.getString("apk");
        String pkg = extras.getString("pkg");
        if (apk == null || pkg == null) {
            throw new IllegalArgumentException("ERR_REQUIRED:apk");
        }
        final String process = normProcess(pkg, extras.getString("process"));
        final long loadRegistryVersion = extras.getLong("registryVersion", 0L);
        DiagRecorder.step(DiagStage.REGISTRY_ALLOC, "ALLOC_START", pkg, true);
        String[] splits = extras.getStringArray("splits");
        final int splitCount = splits == null ? 0 : splits.length;
        // P5-REG-6：显式装载必须为 base 与每一个有序 split 提供固定只读 FD 和
        // 完整 (sha256, dev, ino, size)；ensure 路径使用已发布路径自行固定。
        if (explicitLoad) {
            if (apkPfd == null) {
                throw new IllegalArgumentException("ERR_REQUIRED:apk_pfd");
            }
            if (splitPfds.length != splitCount) {
                throw new IllegalArgumentException("ERR_INVALID_LENGTH:split_pfds");
            }
            for (int i = 0; i < splitCount; i++) {
                if (splitPfds[i] == null || splits[i] == null || splits[i].isEmpty()) {
                    throw new IllegalArgumentException("ERR_REQUIRED:split_pfds");
                }
            }
        } else if (apkPfd != null || splitPfds.length > 0) {
            throw new IllegalArgumentException("ERR_UNEXPECTED_FIELD:apk_pfd");
        }
        final String digest;
        // P5-REG-6：先完成全部快照期望校验，再发布版本/回收槽位。
        final Bundle snapshotExpectations = new Bundle();
        if (explicitLoad) {
            digest = verifyPinnedSnapshotChain(apk, splits, apkPfd, splitPfds, extras);
            copyExpectation(extras, snapshotExpectations, "expect_apk_digest",
                    "expect_apk_dev", "expect_apk_ino", "expect_apk_size");
            copyExpectation(extras, snapshotExpectations, "expect_split_digest",
                    "expect_split_dev", "expect_split_ino", "expect_split_size");
            copyArray(extras, snapshotExpectations, "expect_split_digests", String[].class);
            copyArray(extras, snapshotExpectations, "expect_split_devs", long[].class);
            copyArray(extras, snapshotExpectations, "expect_split_inos", long[].class);
            copyArray(extras, snapshotExpectations, "expect_split_sizes", long[].class);
        } else {
            // P5-REG-5：ensure 路径也必须对 base 与全部有序 split 逐个做完整 FD
            // 校验（pin + F_GETFL + fstat + 同 FD SHA-256），并据此生成全部期望；
            // 绝不允许仅凭 staged 名称与“只校验第一个 split”的部分元数据放行。
            digest = verifyEnsureSnapshotChain(apk, splits, snapshotExpectations);
        }
        final String id = slotId(pkg, process);
        final String key = id + "#" + digest;
        // Cold cross-guest starts may publish a host-registered package once, including
        // when its first Activity lives in a secondary process. They cannot replace it.
        final boolean publishVersion = explicitLoad && (process.equals(pkg) || registeredLoad);
        final boolean verifyPublished = !explicitLoad || registeredLoad;
        java.util.Map<String, ActivityInfo> activities = new java.util.HashMap<>();
        java.util.Map<String, ActivityInfo> receivers = new java.util.HashMap<>();
        boolean packageVerified = false;
        if (publishVersion) {
            // Parse the same pinned inode that supplied the verified digest.
            PackageInfo info = getContext().getPackageManager().getPackageArchiveInfo(
                    "/proc/self/fd/" + apkPfd.getFd(), PackageManager.GET_ACTIVITIES | PackageManager.GET_RECEIVERS
                            | PackageManager.MATCH_DISABLED_COMPONENTS);
            packageVerified = info != null && pkg.equals(info.packageName);
            if (registeredLoad && !packageVerified) {
                throw new SecurityException("ERR_DENIED:pkg");
            }
            if (packageVerified && info.receivers != null) {
                for (ActivityInfo receiver : info.receivers) receivers.put(receiver.name, receiver);
            }
            if (packageVerified && info.activities != null) {
                for (ActivityInfo activity : info.activities) activities.put(activity.name, activity);
            }
        }
        SlotRecord stale = null;
        java.util.List<SlotRecord> versionStale = new java.util.ArrayList<>();
        synchronized (sStateLock) {
            // P5-REG-3：调用者预留身份必须在锁内复核，且早于任何槽位状态变更。
            requireCallerReservationLocked(caller);
            // P0-01: 过期 ensure 绝不允许先回收/复用新版 READY 槽——任何槽位状态变更
            // 之前必须先在锁内复核所读版本仍是当前最新发布版本。
            ContentVersion prev = sPublished.get(pkg);
            if (verifyPublished && (!registeredLoad || prev != null)) {
                requirePublishedUnchangedLocked(pkg, digest);
            }
            // Only the trusted publication path records an install or update. Ensured
            // processes get the same wall-clock times, even after the registry restarts.
            GuestInstallTimes.forLoad(getContext().getSharedPreferences("guest_install_times", 0),
                    pkg, digest, packageVerified, System.currentTimeMillis()).write(snapshotExpectations);
            boolean changed = publishVersion && (prev == null || !prev.digest.equals(digest));
            if (publishVersion && (!registeredLoad || prev == null)) {
                ContentVersion version = new ContentVersion(apk, splits, digest, activities);
                version.receivers.putAll(receivers);
                if (!changed) {
                    version.tickets.putAll(prev.tickets);
                    version.broadcastTickets = prev.broadcastTickets;
                }
                sPublished.put(pkg, version);
            }
            for (SlotRecord r : sRecords.values()) {
                // Mark old in-flight reservations before another version may replace the
                // shared libraries. Keep unbound slots reserved until their handshake unwinds.
                if (r.state != READY) {
                    if (changed && r.pkg.equals(pkg) && !r.digest.equals(digest)) {
                        r.expired = true;
                        versionStale.add(r);
                    }
                    continue;
                }
                if (r.id.equals(id) && !r.key.equals(key)) {
                    r.state = RECYCLING;
                    stale = r;
                } else if (changed && r.pkg.equals(pkg) && !r.digest.equals(digest)) {
                    Log.i(TAG, "SLOT_VERSION_RECYCLE pkg=" + pkg + " oldDigest="
                            + r.digest + " newDigest=" + digest + " slot=" + r.slot);
                    versionStale.add(r);
                }
            }
            for (SlotRecord r : versionStale) {
                killRecordLocked(r);
            }
        }
        if (stale != null) {
            if (stale.pid > 0) {
                try {
                    android.os.Process.killProcess(stale.pid);
                } catch (Throwable ignored) {
                }
            }
            Object sm = monitorFor(id);
            long end = System.currentTimeMillis() + 5000;
            synchronized (sm) {
                while (sRecords.get(stale.key) == stale
                        && binderAlive(stale)
                        && System.currentTimeMillis() < end) {
                    try {
                        sm.wait(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            synchronized (sStateLock) {
                if (sRecords.get(stale.key) == stale) {
                    if (binderAlive(stale)) {
                        throw new IllegalStateException("ERR_STALE:slot");
                    }
                    sSlots.remove(stale.slot);
                    sRecords.remove(stale.key);
                }
            }
        }
        SlotLoadRequest request = new SlotLoadRequest(apk, pkg, process, digest, splits,
                apkPfd, splitPfds, snapshotExpectations, caller, explicitLoad, publishVersion,
                loadRegistryVersion);
        try {
            return loadReservedSlot(request, verifyPublished);
        } catch (SlotAuthUnavailable e) {
            if (Thread.currentThread().isInterrupted()) {
                throw e;
            }
            // A surviving slot retains the dead registry's credentials and must not be
            // reauthenticated in place. Its failed attempt already initiated recycling.
            // No load ticket or FD has been sent. Reserve again after death, using the
            // same pinned snapshot without republishing over a concurrent version change.
            Log.i(TAG, "SLOT_LOAD_RETRY reason=auth_before_dispatch");
            return loadReservedSlot(request, publishVersion || verifyPublished);
        }
    }

    private static final class SlotAuthUnavailable extends IllegalStateException {
        SlotAuthUnavailable() {
            super("ERR_AUTH:slot");
        }
    }

    private record SlotLoadRequest(String apk, String pkg, String process, String digest,
                                   String[] splits, android.os.ParcelFileDescriptor apkPfd,
                                   android.os.ParcelFileDescriptor[] splitPfds,
                                   Bundle snapshotExpectations, CallerReservation caller,
                                   boolean explicitLoad, boolean publishVersion,
                                   long loadRegistryVersion) {}

    private Bundle loadReservedSlot(SlotLoadRequest request, boolean verifyPublished)
            throws Exception {
        String pkg = request.pkg;
        String process = request.process;
        String digest = request.digest;
        String id = slotId(pkg, process);
        String key = id + "#" + digest;
        CallerReservation caller = request.caller;
        SlotRecord rec;
        final Object mon = monitorFor(id);
        int waitMs = 0;
        synchronized (mon) {
            while (true) {
                synchronized (sStateLock) {
                    // P5-REG-3：每一轮重新加锁都先复核调用者预留身份仍然活体。
                    requireCallerReservationLocked(caller);
                    // P0-01: 每一轮重新加锁后都先复核已发布版本仍是 ensure 所读版本，
                    // 通过后才允许复用 READY 槽（消除重加锁后漏验版本直接复用的窗口）。
                    if (verifyPublished) {
                        requirePublishedUnchangedLocked(pkg, digest);
                    }
                    rec = sRecords.get(key);
                    if (rec != null && rec.state == READY && binderAlive(rec)) {
                        DiagRecorder.step(DiagStage.REGISTRY_ALLOC, "ALLOC_REUSE", pkg + " slot=" + rec.slot, true);
                        Bundle reused = new Bundle(rec.result);
                        reused.putBoolean("already", true);
                        return reused;
                    }
                    if (rec == null) {
                        // 版本已在锁段首部复核；这里直接进入建槽流程。
                        for (SlotRecord old : new java.util.ArrayList<>(sRecords.values())) {
                            if (old.id.equals(id)) {
                                if (old.state != READY && old.pid <= 0
                                        && old.controlBinder == null) {
                                    // 尚无 PID 的在途握手槽：不提前释槽，标记过期，
                                    // 让原 loadGuestInSlot 线程在绑定/提交时自行收尾。
                                    old.expired = true;
                                    old.state = RECYCLING;
                                    Log.i(TAG, "SLOT_EXPIRE_INFLIGHT old=" + old.key
                                            + " slot=" + old.slot);
                                    continue;
                                }
                                Log.i(TAG, "SLOT_RECYCLE old=" + old.key + " slot="
                                        + old.slot + " pid=" + old.pid);
                                killRecordLocked(old);
                            }
                        }
                        long deadline = System.currentTimeMillis() + 5000;
                        while (sSlots.size() >= SLOT_COUNT
                                && System.currentTimeMillis() < deadline) {
                            try {
                                sStateLock.wait(100);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("ERR_INTERRUPTED:load", ie);
                            }
                        }
                        // P0-01: 等待期间可能已换版，预留旧版槽位之前必须再复核一次。
                        if (verifyPublished) {
                            requirePublishedUnchangedLocked(pkg, digest);
                        }
                        // P5-REG-3：容量等待（sStateLock.wait）恢复后，调用者预留可能
                        // 已被回收/换版/失效；必须在同一把锁内完整重检
                        // (slot, generation, version, liveBinder)，绝不仅重检 published digest。
                        requireCallerReservationLocked(caller);
                        int slot = freeSlotLocked();
                        Integer prev = sSlotGen.get(slot);
                        int gen = (prev == null ? 0 : prev) + 1;
                        sSlotGen.put(slot, gen);
                        sRestartDeaths[slot] = null;
                        rec = new SlotRecord(key, id, pkg, process, digest, slot, gen);
                        rec.state = RESERVED;
                        sRecords.put(key, rec);
                        sSlots.put(slot, rec);
                        break;
                    }
                }
                try {
                    mon.wait(1000);
                    waitMs += 1000;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("ERR_INTERRUPTED:load", e);
                }
                if (waitMs > 120000) {
                    throw new IllegalStateException("ERR_TIMEOUT:load");
                }
            }
        }

        final int slot = rec.slot;
        final int gen = rec.generation;
        Uri slotUri = Uri.parse("content://com.elegy.container.slot.p" + slot);
        Bundle out = new Bundle();
        try {
            DiagRecorder.step(DiagStage.REGISTRY_ALLOC, "ALLOC_OK", pkg + " slot=" + slot + " gen=" + gen, true);
            DiagRecorder.step(DiagStage.SLOT_BIND, "BIND_START", pkg, true);
            bindSlotProcess(rec, slotUri);
            DiagRecorder.step(DiagStage.SLOT_BIND, "BIND_OK", "pid=" + rec.pid, true);
            synchronized (sStateLock) {
                // P5-REG-3：派发到槽位之前再次在锁内验证调用者预留。
                requireCallerReservationLocked(caller);
                if (sRecords.get(key) != rec || rec.generation != gen
                        || rec.state == RECYCLING || rec.expired) {
                    throw new IllegalStateException("ERR_STALE:slot");
                }
                rec.state = LOADING;
            }
            Bundle in = new Bundle();
            in.putString("apk", request.apk);
            in.putString("pkg", pkg);
            in.putInt("slot", slot);
            in.putInt("generation", gen);
            in.putString("contentDigest", digest);
            in.putString(GuestRestart.PROOF, rec.restartProof);
            in.putBoolean("explicitLoad", request.explicitLoad);
            // P5-REG-2：期望元数据已在任何发布/回收之前完成校验，这里只下发。
            in.putAll(request.snapshotExpectations);
            if (request.splits != null) {
                in.putStringArray("splits", request.splits);
            }
            if (process != null && !process.isEmpty()) {
                in.putString("process", process);
            }
            // 装载握手期间 :hs 正同步等待槽位返回，槽位进程不能反向 call 回来；
            // 因此把该客体的 profile 随 load Bundle 一次性下传，供同源引擎立刻生效。
            ProfileSnapshot loadProfile = snapshotProfile(pkg);
            if (loadProfile.profile != null) {
                in.putBundle("location_profile", loadProfile.profile.toBundle());
            }
            in.putLong("registryVersion", loadProfile.version);
            // 显式装载方（如 ReloadActivity）携带的已验证快照预期摘要/inode 原样下传，
            // 由装载端在打开/装载完成时复核仍是同一对象。
            // P5-REG-2：特权 call() 必须携带该槽位自己的原始能力令牌。
            // 槽位进程的 bootstrapSlotAuth 与 handshake 是并发到达的；此处必须在
            // 有限时间内等待登记完成，避免 Reload 快速路径在 auth 之前误报失败。
            String slotToken = slotTokenForPid(rec.pid);
            long authDeadline = System.currentTimeMillis() + 3000L;
            while (slotToken == null && System.currentTimeMillis() < authDeadline) {
                synchronized (sSlotAuthLock) {
                    try {
                        sSlotAuthLock.wait(20L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                slotToken = slotTokenForPid(rec.pid);
            }
            if (slotToken == null) {
                // P5-REG P1：绝不向槽位发起未鉴权的强制重登记。能力令牌是唯一凭据，
                // 缺失即 fail-closed；上层回收槽位进程后由 onCreate 的 bootstrap 重建。
                Log.w(TAG, "REGISTRY_SLOT_TOKEN_MISSING slot=" + slot + " pid=" + rec.pid);
                throw new SlotAuthUnavailable();
            }
            in.putString(EXTRA_SLOT_TOKEN, slotToken);
            // P5-REG-3：等待槽位授权恢复后必须重新在锁内复核调用者预留，并在同一
            // 临界区内签发一次性派发票据；槽位在产生任何副作用前向 :hs 核销它。
            synchronized (sStateLock) {
                requireCallerReservationLocked(caller);
                if (sRecords.get(key) != rec || rec.generation != gen
                        || rec.state == RECYCLING || rec.expired
                        || rec.controlBinder == null || !rec.controlBinder.isBinderAlive()) {
                    throw new IllegalStateException("ERR_STALE:slot");
                }
                in.putString(EXTRA_DISPATCH_ID, issueDispatchLocked(
                        com.elegy.container.stub.BaseStubProvider.M_LOAD_GUEST, rec, caller));
            }
            // 只读 FD 原样下传：装载端拿到的副本必须与校验时是同一个 inode。
            if (request.apkPfd != null) {
                in.putParcelable("apk_pfd", request.apkPfd);
            }
            if (request.splitPfds.length > 0) {
                in.putParcelableArray("split_pfds", request.splitPfds);
            }
            long t0 = System.currentTimeMillis();
            Bundle res = callSlot(slotUri,
                    com.elegy.container.stub.BaseStubProvider.M_LOAD_GUEST, null, in);
            if (res == null) {
                throw new IllegalStateException("ERR_RECEIPT:slot");
            }
            // 直接核验子进程原始回执，严禁先覆盖回执字段再验。
            int rSlot = res.getInt("slot", -1);
            int rGen = res.getInt("generation", -1);
            int rPid = res.getInt("pid", -1);
            String rDigest = res.getString("contentDigest");
            if (!res.getBoolean("ok")) throw new SlotLoadFailure(res);
            if (rSlot != slot || rGen != gen || rPid <= 0
                    || rDigest == null || !digest.equals(rDigest)) {
                throw new IllegalStateException("ERR_RECEIPT:load");
            }
            out.putAll(res);
            out.remove("err_detail");
            out.remove("err_summary");
            out.remove("err_stage");
            out.remove("err_report_id");
            out.remove("err");
            sanitizeForwardedError(out);
            out.putInt("slot", slot);
            out.putInt("generation", gen);
            out.putString("contentDigest", digest);
            out.putString("process", process);
            out.putString("slotUri", slotUri.toString());
            out.putLong("dispatchMs", System.currentTimeMillis() - t0);
            // P5-PROXY-2：提交 READY 之前，必须把当前最新 profile 精确推给槽位，
            // 并收到 applied=true / appliedVersion==current / appliedActive==expected
            // 的同步回执；否则绝不进入 READY。
            final ProfileSnapshot readyProfile = reconcileSlotProfileBeforeReady(rec);
            for (int configAttempt = 0; ; configAttempt++) {
                final VirtualConfiguration config;
                synchronized (sConfigLock) {
                    VirtualConfigStore.Snapshot snap = configStore().read();
                    config = new VirtualConfiguration(snap.version, snap.payload);
                }
                Bundle configReceipt = pushSlotConfig(rec, config);
                // This is the same lock order as SET. Either the new slot is included in
                // the SET target snapshot, or it reconciles that version before READY.
                synchronized (sConfigLock) {
                    if (configStore().read().version != config.version()) {
                        if (configAttempt < 5) continue;
                        throw new IllegalStateException("ERR_STALE:configVersion");
                    }
                    if (!exactConfigReceipt(configReceipt, rec, config, true)) {
                        throw new IllegalStateException("ERR_RECEIPT:configVersion");
                    }
                    out.putLong("configVersion", config.version());
                    synchronized (sStateLock) {
                        // P5-REG-3：提交 READY 前再次在锁内复核调用者预留仍活体。
                        requireCallerReservationLocked(caller);
                        if (sRecords.get(key) != rec || rec.generation != gen
                                || rec.state == RECYCLING || rec.expired) {
                            throw new IllegalStateException("ERR_STALE:slot");
                        }
                        // 在途握手期间主包可能已换版：提交 READY 前必须在锁内
                        // 复核 digest 仍等于该包当前发布版本，旧版本一律拒绝并回收。
                        // 显式装载（刚发布自身版本）与 ensure（只读已发布版本）都必须过这一关。
                        if (request.publishVersion || verifyPublished) {
                            ContentVersion current = sPublished.get(pkg);
                            if (current == null || !current.digest.equals(rec.digest)) {
                                rec.expired = true;
                                rec.state = RECYCLING;
                                Log.w(TAG, "SLOT_READY_REJECT pkg=" + pkg + " slot=" + slot
                                        + " gen=" + gen + " code=ERR_STALE:pkg");
                                throw new IllegalStateException("ERR_STALE:pkg");
                            }
                        }
                        int loadedPid = rPid;
                        if (rec.controlBinder == null || !rec.controlBinder.isBinderAlive()
                                || (rec.pid > 0 && loadedPid != rec.pid)) {
                            throw new IllegalStateException("ERR_INVALID_PID:pid");
                        }
                        // 对账之后 set/clear 可能又推进了版本：锁内复核版本未变化，
                        // 变化则拒绝 READY（槽位已收到新版本的推送，重试装载即可）。
                        ProfileSnapshot currentProfile;
                        synchronized (sProfileLock) {
                            currentProfile = snapshotProfileLocked(pkg);
                        }
                        if (currentProfile.version != readyProfile.version) {
                            throw new IllegalStateException("ERR_STALE:registryVersion");
                        }
                        out.putLong("registryVersion", readyProfile.version);
                        if (readyProfile.version > request.loadRegistryVersion) {
                            Log.i(TAG, "SLOT_READY_REGISTRY_RECONCILE pkg=" + pkg
                                    + " slot=" + slot + " loaded=" + request.loadRegistryVersion
                                    + " current=" + readyProfile.version);
                        }
                        rec.state = READY;
                        rec.pid = loadedPid;
                        rec.result = new Bundle(out);
                        synchronized (sApk) {
                            String pk = pkgKey(pkg, process);
                            sApk.put(pk, request.apk);
                            if (request.splits != null) {
                                sSplits.put(pk, request.splits);
                            } else {
                                sSplits.remove(pk);
                            }
                        }
                    }
                }
                break;
            }
            synchronized (mon) {
                mon.notifyAll();
            }
            Log.i(TAG, "SLOT_LOAD pkg=" + pkg + " slot=" + slot + " gen=" + gen
                    + " ok=true pid=" + rec.pid);
            return out;
        } catch (Throwable t) {
            synchronized (sStateLock) {
                if (sRecords.get(key) == rec) {
                    killRecordLocked(rec, true);
                }
            }
            synchronized (mon) {
                mon.notifyAll();
            }
            throw t;
        }
    }

    private static void closePfdQuietly(android.os.ParcelFileDescriptor pfd) {
        if (pfd != null) {
            try {
                pfd.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * P5-REG-3：锁内复核调用者预留仍是同一 SlotRecord、同一活体 Binder、
     * 同一代次，且其内容版本仍等于该包当前发布版本。
     */
    private static void requireCallerReservationLocked(CallerReservation caller) {
        if (caller == null) {
            return;
        }
        SlotRecord r = caller.rec;
        if (r == null || sSlots.get(caller.slot) != r
                || sRecords.get(r.key) != r
                || r.generation != caller.generation
                || !r.pkg.equals(caller.pkg)
                || r.expired
                || (r.state != READY && !(caller.duringLoad && r.state == LOADING))
                || r.pid != caller.pid || r.controlBinder != caller.control
                || !authenticatedSlotLocked(r)) {
            throw new SecurityException("ERR_DENIED:reservation");
        }
        ContentVersion current = sPublished.get(caller.pkg);
        if (current == null || !current.digest.equals(caller.contentDigest)
                || !r.digest.equals(caller.contentDigest)) {
            throw new SecurityException("ERR_STALE:reservation");
        }
    }

    /** 锁内复核：ensure 读到的版本必须仍等于该包当前最新发布版本。 */
    private void requirePublishedUnchangedLocked(String pkg, String digest) {
        ContentVersion current = sPublished.get(pkg);
        if (current == null || !current.digest.equals(digest)) {
            throw new IllegalStateException("ERR_STALE:pkg");
        }
    }

    /** 单个快照 FD 的实际 (sha256, dev, ino, size)；由同一次打开/校验产生。 */
    private static final class SnapshotMeta {
        final String digest;
        final long dev;
        final long ino;
        final long size;

        SnapshotMeta(String digest, long dev, long ino, long size) {
            this.digest = digest;
            this.dev = dev;
            this.ino = ino;
            this.size = size;
        }
    }

    /**
     * P5-REG-5：ensure 路径的完整快照校验链——base 与全部有序 split 逐个
     * O_NOFOLLOW 打开、fstat（常规文件 / 精确 0400 / size）、F_GETFL 只读、
     * 同 FD SHA-256 并与 staged 名逐字相等；全部通过才返回组合摘要并写入期望。
     */
    private static String verifyEnsureSnapshotChain(String apk, String[] splits,
                                                    Bundle expect) throws Exception {
        final SnapshotMeta base = verifyEnsureSnapshot(apk, false);
        putSnapshotMeta(expect, "expect_apk", base);
        final StringBuilder sb = new StringBuilder(base.digest);
        if (splits == null || splits.length == 0) {
            return sb.toString();
        }
        final SnapshotMeta[] metas = new SnapshotMeta[splits.length];
        final String[] digests = new String[splits.length];
        final long[] devs = new long[splits.length];
        final long[] inos = new long[splits.length];
        final long[] sizes = new long[splits.length];
        for (int i = 0; i < splits.length; i++) {
            if (splits[i] == null || splits[i].isEmpty()) {
                throw new IllegalArgumentException("ERR_REQUIRED:split");
            }
            metas[i] = verifyEnsureSnapshot(splits[i], true);
            digests[i] = metas[i].digest;
            devs[i] = metas[i].dev;
            inos[i] = metas[i].ino;
            sizes[i] = metas[i].size;
            sb.append(':').append(metas[i].digest);
        }
        if (metas.length == 1) {
            putSnapshotMeta(expect, "expect_split", metas[0]);
        } else {
            expect.putStringArray("expect_split_digests", digests);
            expect.putLongArray("expect_split_devs", devs);
            expect.putLongArray("expect_split_inos", inos);
            expect.putLongArray("expect_split_sizes", sizes);
        }
        return sb.toString();
    }

    private static SnapshotMeta verifyEnsureSnapshot(String path, boolean split)
            throws Exception {
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException("ERR_REQUIRED:path");
        }
        final String name = snapshotDigest(path);
        if (name == null) {
            throw new IllegalArgumentException("ERR_INVALID_FIELD:path");
        }
        java.io.FileDescriptor fd = null;
        try {
            fd = android.system.Os.open(path, android.system.OsConstants.O_RDONLY
                    | android.system.OsConstants.O_CLOEXEC
                    | android.system.OsConstants.O_NOFOLLOW, 0);
            final android.system.StructStat st = android.system.Os.fstat(fd);
            requireExactReadOnlyRegular(st, split ? "split" : "apk");
            int openFlags;
            try {
                openFlags = android.system.Os.fcntlInt(fd,
                        android.system.OsConstants.F_GETFL, 0);
            } catch (Throwable t) {
                throw new IllegalArgumentException("ERR_INVALID_FD:apk_pfd_access");
            }
            if ((openFlags & android.system.OsConstants.O_ACCMODE)
                    != android.system.OsConstants.O_RDONLY) {
                throw new IllegalArgumentException("ERR_INVALID_FD:apk_pfd_access");
            }
            android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET);
            final java.security.MessageDigest md =
                    java.security.MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[128 * 1024];
            int r;
            while ((r = android.system.Os.read(fd, buf, 0, buf.length)) > 0) {
                md.update(buf, 0, r);
            }
            final String actual = hex(md.digest());
            if (!name.equalsIgnoreCase(actual)) {
                throw new IllegalArgumentException("ERR_INVALID_DIGEST:apk");
            }
            return new SnapshotMeta(actual, st.st_dev, st.st_ino, st.st_size);
        } finally {
            if (fd != null) {
                try {
                    android.system.Os.close(fd);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void putSnapshotMeta(Bundle to, String prefix, SnapshotMeta m) {
        to.putString(prefix + "_digest", m.digest);
        to.putLong(prefix + "_dev", m.dev);
        to.putLong(prefix + "_ino", m.ino);
        to.putLong(prefix + "_size", m.size);
    }

    private static void requireExactReadOnlyRegular(android.system.StructStat st, String field) {
        if (!android.system.OsConstants.S_ISREG(st.st_mode)
                || (st.st_mode & 07777) != 0400 || st.st_size <= 0) {
            throw new IllegalArgumentException("ERR_INVALID_FD:" + field);
        }
    }

    /**
     * P5-REG-6：显式装载的 base + 每一个有序 split 都必须在同一 FD 上完成
     * fstat（常规文件/精确 0400/size）→ dev/ino/size 精确匹配 → SHA-256 复算。
     * 全部通过前不会发布版本或回收槽位。
     */
    private static String verifyPinnedSnapshotChain(String apk, String[] splits,
                                                    android.os.ParcelFileDescriptor apkPfd,
                                                    android.os.ParcelFileDescriptor[] splitPfds,
                                                    Bundle extras) throws Exception {
        StringBuilder out = new StringBuilder();
        out.append(verifyPinnedSnapshot(apkPfd, apk, extras, "expect_apk"));
        if (splits == null || splits.length == 0) {
            return out.toString();
        }
        if (splits.length == 1) {
            out.append(':').append(verifyPinnedSnapshot(splitPfds[0], splits[0],
                    extras, "expect_split"));
            return out.toString();
        }
        String[] digests = requiredStringArray(extras, "expect_split_digests", splits.length);
        long[] devs = requiredLongArray(extras, "expect_split_devs", splits.length);
        long[] inos = requiredLongArray(extras, "expect_split_inos", splits.length);
        long[] sizes = requiredLongArray(extras, "expect_split_sizes", splits.length);
        for (int i = 0; i < splits.length; i++) {
            out.append(':').append(verifyPinnedSnapshot(splitPfds[i], splits[i],
                    digests[i], devs[i], inos[i], sizes[i]));
        }
        return out.toString();
    }

    private static String verifyPinnedSnapshot(android.os.ParcelFileDescriptor pfd,
                                               String path, Bundle extras, String prefix)
            throws Exception {
        String digest = requiredString(extras, prefix + "_digest");
        long dev = requiredLong(extras, prefix + "_dev");
        long ino = requiredLong(extras, prefix + "_ino");
        long size = requiredLong(extras, prefix + "_size");
        return verifyPinnedSnapshot(pfd, path, digest, dev, ino, size);
    }

    /**
     * 单 FD 校验：fstat + 精确 0400 + dev/ino/size 全等 + 同 FD SHA-256；
     * 期望元数据缺项或非 64 位十六进制摘要一律拒绝，绝不留“可选”回退。
     */
    private static String verifyPinnedSnapshot(android.os.ParcelFileDescriptor pfd,
                                               String path, String expectDigest,
                                               long expectDev, long expectIno,
                                               long expectSize)
            throws Exception {
        if (pfd == null) {
            throw new IllegalArgumentException("ERR_REQUIRED:apk_pfd");
        }
        String name = snapshotDigest(path);
        if (name == null) {
            throw new IllegalArgumentException("ERR_INVALID_FIELD:path");
        }
        if (expectDigest == null || !expectDigest.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("ERR_INVALID_DIGEST:expect_digest");
        }
        if (expectDev < 0 || expectIno <= 0 || expectSize <= 0) {
            throw new IllegalArgumentException("ERR_INVALID_ENVELOPE:expect_metadata");
        }
        java.io.FileDescriptor fd = pfd.getFileDescriptor();
        android.system.StructStat st = android.system.Os.fstat(fd);
        requireExactReadOnlyRegular(st, "apk_pfd");
        // P5-REG-6：除 fstat 权限位外，必须直接读取该 FD 的打开标志，
        // 拒绝 O_WRONLY/O_RDWR；fcntl 异常同样 fail-closed。
        int openFlags;
        try {
            openFlags = android.system.Os.fcntlInt(fd,
                    android.system.OsConstants.F_GETFL, 0);
        } catch (Throwable t) {
            throw new IllegalArgumentException("ERR_INVALID_FD:apk_pfd_access");
        }
        if ((openFlags & android.system.OsConstants.O_ACCMODE)
                != android.system.OsConstants.O_RDONLY) {
            throw new IllegalArgumentException("ERR_INVALID_FD:apk_pfd_access");
        }
        if (expectDev != st.st_dev) {
            throw new IllegalArgumentException("ERR_INVALID_ENVELOPE:expect_dev");
        }
        if (expectIno != st.st_ino) {
            throw new IllegalArgumentException("ERR_INVALID_ENVELOPE:expect_ino");
        }
        if (expectSize != st.st_size) {
            throw new IllegalArgumentException("ERR_INVALID_ENVELOPE:expect_size");
        }
        android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET);
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        byte[] buf = new byte[128 * 1024];
        int r;
        while ((r = android.system.Os.read(fd, buf, 0, buf.length)) > 0) {
            md.update(buf, 0, r);
        }
        android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET);
        String actual = hex(md.digest());
        if (!name.equalsIgnoreCase(actual)) {
            throw new IllegalArgumentException("ERR_INVALID_DIGEST:apk_pfd");
        }
        if (!expectDigest.equalsIgnoreCase(actual)) {
            throw new IllegalArgumentException("ERR_INVALID_DIGEST:expect_digest");
        }
        if (!StagedApkPath.matches(path, st)) {
            throw new IllegalArgumentException("ERR_INVALID_FIELD:path");
        }
        return actual;
    }

    private static String requiredString(Bundle b, String key) {
        Object v = b != null ? b.get(key) : null;
        if (!(v instanceof String) || ((String) v).isEmpty()) {
            throw new IllegalArgumentException("ERR_REQUIRED:" + key);
        }
        return (String) v;
    }

    private static long requiredLong(Bundle b, String key) {
        Object v = b != null ? b.get(key) : null;
        if (!(v instanceof Long) && !(v instanceof Integer)) {
            throw new IllegalArgumentException("ERR_REQUIRED:" + key);
        }
        return ((Number) v).longValue();
    }

    private static String[] requiredStringArray(Bundle b, String key, int len) {
        Object v = b != null ? b.get(key) : null;
        if (!(v instanceof String[])) {
            throw new IllegalArgumentException("ERR_REQUIRED:" + key);
        }
        String[] arr = (String[]) v;
        if (arr.length != len) {
            throw new IllegalArgumentException("ERR_INVALID_LENGTH:" + key);
        }
        return arr;
    }

    private static long[] requiredLongArray(Bundle b, String key, int len) {
        Object v = b != null ? b.get(key) : null;
        if (!(v instanceof long[])) {
            throw new IllegalArgumentException("ERR_REQUIRED:" + key);
        }
        long[] arr = (long[]) v;
        if (arr.length != len) {
            throw new IllegalArgumentException("ERR_INVALID_LENGTH:" + key);
        }
        return arr;
    }

    private static void copyArray(Bundle from, Bundle to, String key, Class<?> type) {
        if (from == null || !from.containsKey(key)) {
            return;
        }
        Object v = from.get(key);
        if (!type.isInstance(v)) {
            throw new IllegalArgumentException("ERR_INVALID_TYPE:" + key);
        }
        if (v instanceof String[]) {
            to.putStringArray(key, (String[]) v);
        } else if (v instanceof long[]) {
            to.putLongArray(key, (long[]) v);
        }
    }

    /** 把显式装载方提供的快照预期 (digest/dev/ino/size) 原样下传给槽位复核。 */
    private static void copyExpectation(Bundle from, Bundle to, String digestKey,
                                        String devKey, String inoKey, String sizeKey) {
        if (from == null) {
            return;
        }
        if (from.containsKey(digestKey)) {
            to.putString(digestKey, from.getString(digestKey));
        }
        if (from.containsKey(devKey)) {
            to.putLong(devKey, from.getLong(devKey, -1));
        }
        if (from.containsKey(inoKey)) {
            to.putLong(inoKey, from.getLong(inoKey, -1));
        }
        if (from.containsKey(sizeKey)) {
            to.putLong(sizeKey, from.getLong(sizeKey, -1));
        }
    }

    /** Bootstrap and handshake can arrive in either order. Publish only a death-linked owner. */
    private void bindSlotControlLocked(SlotRecord rec, int pid, android.os.IBinder control)
            throws android.os.RemoteException {
        if (pid <= 0 || sSlots.get(rec.slot) != rec || sRecords.get(rec.key) != rec) {
            throw new IllegalStateException("ERR_STALE:slot");
        }
        if (rec.controlBinder != null) {
            if (rec.pid != pid || rec.controlBinder != control || !control.isBinderAlive()) {
                throw new SecurityException("ERR_DENIED:slotControl");
            }
            return;
        }
        long boundAt = System.currentTimeMillis();
        control.linkToDeath(() -> slotControlDied(rec, pid, control, boundAt), 0);
        rec.pid = pid;
        rec.controlBinder = control;
    }

    private void slotControlDied(SlotRecord rec, int pid, android.os.IBinder control, long boundAt) {
        synchronized (sStateLock) {
            synchronized (sSlotAuthLock) {
                SlotAuth auth = sSlotAuth.get(pid);
                if (auth != null && auth.slot == rec.slot && auth.generation == rec.generation
                        && auth.controlBinder == control) sSlotAuth.remove(pid);
            }
            if (sSlots.get(rec.slot) != rec || rec.controlBinder != control) return;
            if (rec.state == READY && !rec.expired && !rec.recoveryLaunch) {
                sRestartDeaths[rec.slot] = new GuestRestart.Death(rec.slot, rec.generation, pid,
                        rec.pkg, rec.process, rec.digest, rec.restartProof, boundAt,
                        System.currentTimeMillis(), SystemClock.elapsedRealtime());
            }
            rec.state = RECYCLING;
            sSlots.remove(rec.slot);
            sRecords.remove(rec.key, rec);
            sStateLock.notifyAll();
        }
        Object monitor = monitorFor(rec.id);
        synchronized (monitor) {
            monitor.notifyAll();
        }
        Log.w(TAG, "SLOT_DEATH pkg=" + rec.pkg + " key=" + rec.key + " slot="
                + rec.slot + " gen=" + rec.generation + " pid=" + pid + " recycled");
        DiagRecorder.slotDied(getContext(), rec.pkg, rec.slot, rec.generation, pid, boundAt);
    }

    private void bindSlotProcess(final SlotRecord rec, Uri slotUri) {
        try {
            Bundle hs = callSlot(slotUri,
                    com.elegy.container.stub.BaseStubProvider.M_HANDSHAKE, null, null);
            android.os.IBinder token = hs != null ? hs.getBinder("control") : null;
            if (token == null) {
                throw new IllegalStateException("ERR_UNAVAILABLE:control");
            }
            final int slot = rec.slot;
            final int gen = rec.generation;
            final int hsPid = hs.getInt("pid", 0);
            synchronized (sStateLock) {
                bindSlotControlLocked(rec, hsPid, token);
                rec.liveness = hs.getBinder("liveness");
            }
            // P5-REG-P1 热修：onCreate 的 bootstrap 可能早于槽位预留而遭拒；此处的
            // M_HANDSHAKE 已完成 (pid, slot, gen, controlBinder) 绑定并 linkToDeath，
            // 只对“尚未装载任何客体”的干净槽位补一次授权握手。
            ensureSlotAuthAfterHandshake(slotUri, hsPid, slot, gen);
            Log.i(TAG, "SLOT_BIND pkg=" + rec.pkg + " slot=" + rec.slot + " gen="
                    + gen + " pid=" + hsPid + " token=" + token);
        } catch (Throwable t) {
            Log.w(TAG, "SLOT_BIND_FAIL slot=" + rec.slot, t);
            throw new IllegalStateException("ERR_UNAVAILABLE:slot", t);
        }
    }

    /**
     * P5-REG-P1 热修：M_HANDSHAKE 已把 (pid, slot, gen, controlBinder) 绑定并成功
     * linkToDeath，但槽位冷启动的 onCreate bootstrap 早于本次预留而被拒，导致
     * sSlotAuth 中没有该 PID 的令牌。此时只允许对该槽位发起一次“补授权”握手：
     * 槽位侧仅在 GuestRuntime == null && !sBootstrapped 时响应，并主动回连
     * {@link #bootstrapSlotAuth(Bundle)}；:hs 会再次校验 callingPid、槽位进程名与
     * 同一个已 linkToDeath 的 controlBinder，之后才签发令牌。
     *
     * <p>绝不向已装载客体的槽位重初始化，也绝不在未完成活体 Binder 绑定时调用。</p>
     */
    private void ensureSlotAuthAfterHandshake(Uri slotUri, int hsPid, int slot, int gen) {
        if (hsPid <= 0 || slotTokenForPid(hsPid) != null) {
            return;
        }
        try {
            Bundle res = callSlot(slotUri,
                    com.elegy.container.stub.BaseStubProvider.M_HANDSHAKE_AUTH, null, null);
            boolean ok = res != null && res.getBoolean("ok")
                    && slotTokenForPid(hsPid) != null;
            if (ok) {
                Log.i(TAG, "SLOT_AUTH_RECOVER slot=" + slot + " gen=" + gen
                        + " pid=" + hsPid + " linkToDeath=true");
            } else {
                Log.w(TAG, "SLOT_AUTH_RECOVER_FAIL slot=" + slot + " gen=" + gen
                        + " pid=" + hsPid);
            }
        } catch (Throwable t) {
            Log.w(TAG, "SLOT_AUTH_RECOVER_FAIL slot=" + slot + " gen=" + gen
                    + " pid=" + hsPid + " err=" + t.getClass().getSimpleName());
        }
    }

    private void cleanupStaleTasks(int slot) {
        // 不在 :hs 里按 baseIntent 整任务删除：同任务可能混有 P2 等其它槽位的 Activity。
        // 失效路由只由对应 BaseStubActivity 在自身生命周期内 finish()。
        Log.i(TAG, "SLOT_TASK_CLEAN slot=" + slot + " finish_only=true");
    }

    private static final Binder REGISTRY_LIVENESS = new Binder();
    private static final ConcurrentMap<String, FutureTask<Bundle>>
            sEnsures = new ConcurrentHashMap<>();

    private Bundle broadcastRoute(String method, Bundle args) throws Exception {
        boolean fromSlot = !M_BROADCAST_ROUTE.equals(method);
        String pkg = args.getString("pkg");
        String cls = args.getString("cls");
        boolean implicit = args.getBoolean("implicit");
        CallerReservation caller = null;
        if (fromSlot) caller = requireProcessCaller(pkg, args.getString("process"), args, false);
        else requireHostWrite(method, args);
        String process;
        String digest;
        BroadcastTickets tickets;
        BroadcastTickets.Grant grant;
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            ContentVersion version = sPublished.get(pkg);
            if (version == null) throw new SecurityException("ERR_DENIED:pkg");
            tickets = version.broadcastTickets;
            if (M_BROADCAST_REVOKE.equals(method)) {
                tickets.revoke(args.getBinder("sender"));
                Bundle out = new Bundle();
                out.putBoolean("ok", true);
                return out;
            }
            ActivityInfo receiver = version.receivers.get(cls);
            if (receiver == null) throw new SecurityException("ERR_DENIED:target");
            process = normProcess(pkg, receiver.processName);
            digest = version.digest;
            if (fromSlot) {
                tickets.register(args.getBinder("sender"), args.getString("ticket"), cls, implicit, args.getInt("flags"));
                Bundle out = new Bundle();
                out.putBoolean("ok", true);
                return out;
            }
            if (args.containsKey("contentDigest") && !digest.equals(args.getString("contentDigest")))
                throw new SecurityException("ERR_DENIED:reservation");
            grant = tickets.verify(args.getString("ticket"), cls, implicit, args.getBinder("activeSender"));
        }
        Bundle in = new Bundle();
        in.putString("pkg", pkg);
        in.putString("process", process);
        Bundle ready = readyOrEnsure(in, digest, null);
        synchronized (sStateLock) {
            SlotRecord target = sSlots.get(ready.getInt("slot", -1));
            if (target == null || !target.pkg.equals(pkg) || !target.process.equals(process)
                    || !target.digest.equals(digest) || target.generation != ready.getInt("generation")
                    || target.pid != ready.getInt("pid")) throw new SecurityException("ERR_STALE:reservation");
            requireCallerReservationLocked(new CallerReservation(target));
            if (sPublished.get(pkg).broadcastTickets != tickets) throw new SecurityException("ERR_STALE:reservation");
            tickets.dispatched(grant);
            String id = issueDispatchLocked(M_BROADCAST_ROUTE, target, new CallerReservation(target));
            sDispatch.get(id).broadcast = grant;
            ready.putString(EXTRA_DISPATCH_ID, id);
            return ready;
        }
    }

    private Bundle notificationRoute(String method, Bundle args) throws Exception {
        String pkg = args.getString("pkg");
        String cls = args.getString("cls");
        boolean mint = M_NOTIFICATION_TICKET.equals(method);
        CallerReservation caller = null;
        if (mint) caller = requireProcessCaller(pkg, args.getString("process"), args, false);
        else requireHostWrite(method, args);
        String process;
        String digest;
        Bundle out = new Bundle();
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            ContentVersion version = sPublished.get(pkg);
            ActivityInfo activity = version == null ? null : version.activities.get(cls);
            if (activity == null) throw new SecurityException("ERR_DENIED:pkg");
            if (mint) {
                out.putString("contentDigest", version.digest);
                out.putString("ticket", version.tickets.computeIfAbsent(cls,
                        unused -> java.util.UUID.randomUUID().toString()));
                out.putBoolean("ok", true);
                return out;
            }
            String ticket = version.tickets.get(cls);
            if (ticket == null || !ticket.equals(args.getString("ticket"))
                    || !version.digest.equals(args.getString("contentDigest"))) {
                throw new SecurityException("ERR_DENIED:reservation");
            }
            process = normProcess(pkg, activity.processName);
            digest = version.digest;
        }
        Bundle in = new Bundle();
        in.putString("pkg", pkg);
        in.putString("process", process);
        Bundle ready = readyOrEnsure(in, digest, null);
        synchronized (sStateLock) {
            requirePublishedUnchangedLocked(pkg, digest);
            SlotRecord rec = requireActivitySlotLocked(pkg, process, digest, ready, null);
            ActivityInfo activity = sPublished.get(pkg).activities.get(cls);
            ready.putInt("launchMode", activity.launchMode);
            if (activity.launchMode == ActivityInfo.LAUNCH_SINGLE_TASK) {
                ready.putInt("singleTaskIndex", rec.activityStubs.assign(activity.taskAffinity));
            }
            return ready;
        }
    }

    /** Only an authenticated guest can reserve a physical identity for its own declared Activity. */
    private Bundle activityStub(Bundle args) {
        String pkg = args.getString("pkg");
        String process = args.getString("process");
        CallerReservation caller = requireProcessCaller(pkg, process, args, false);
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            ActivityInfo activity = sPublished.get(pkg).activities.get(args.getString("cls"));
            if (activity == null || activity.launchMode != ActivityInfo.LAUNCH_SINGLE_TASK
                    || !process.equals(normProcess(pkg, activity.processName))) {
                throw new SecurityException("ERR_DENIED:reservation");
            }
            SlotRecord rec = requireActivitySlotLocked(pkg, process, caller.contentDigest, args, caller);
            Bundle out = new Bundle();
            out.putInt("singleTaskIndex", rec.activityStubs.assign(activity.taskAffinity));
            out.putBoolean("ok", true);
            return out;
        }
    }

    private static SlotRecord requireActivitySlotLocked(String pkg, String process, String digest,
                                                        Bundle route, CallerReservation caller) {
        SlotRecord rec = sSlots.get(route.getInt("slot", -1));
        if (rec == null || rec.expired || sRecords.get(rec.key) != rec
                || (rec.state != READY && !(caller != null && caller.rec == rec && caller.duringLoad
                && rec.state == LOADING && rec.loadRedeemed))
                || !rec.pkg.equals(pkg) || !rec.process.equals(process) || !rec.digest.equals(digest)
                || !digest.equals(route.getString("contentDigest"))
                || rec.generation != route.getInt("generation") || rec.pid != route.getInt("pid")
                || !authenticatedSlotLocked(rec)) {
            throw new SecurityException("ERR_STALE:reservation");
        }
        return rec;
    }

    private record CrossGuestSource(String pkg, String apk, String[] splits, ContentVersion version) {}
    private record CrossGuestFile(String path, long dev, long ino, long size, long modified, long changed) {}
    private record CrossGuestArchive(String pkg, CrossGuestFile file, String digest, List<String> splits,
                                     long flags) {}
    private record CrossGuestIndex(PackageInfo info, BinaryManifest.Manifest manifest,
                                   Map<String, List<IntentFilter>> filters) {}
    private record CrossGuestMatch(CrossGuestSource source, ResolveInfo result) {}

    private static final android.util.LruCache<CrossGuestFile, CrossGuestIndex> crossGuestIndexes =
            new android.util.LruCache<>(32);
    private static final android.util.LruCache<CrossGuestArchive, PackageInfo> crossGuestPackageInfos =
            new android.util.LruCache<>(32);

    private CallerReservation requireCrossGuestCaller(boolean readOnly) {
        if (Binder.getCallingUid() != Process.myUid()) throw new SecurityException("ERR_DENIED:uid");
        synchronized (sStateLock) {
            SlotRecord rec = slotForCallerLocked(readOnly);
            if (rec == null) throw new SecurityException("ERR_DENIED:reservation");
            CallerReservation caller = new CallerReservation(rec, readOnly);
            requireCallerReservationLocked(caller);
            return caller;
        }
    }

    private boolean isCrossGuestPackage(String pkg, CallerReservation caller) {
        return pkg != null && !pkg.equals(caller.pkg) && !pkg.equals(getContext().getPackageName())
                && !pkg.equals("android");
    }

    @SuppressWarnings("deprecation")
    private Map<String, CrossGuestSource> crossGuestSources(String target, CallerReservation caller) {
        Map<String, CrossGuestSource> sources = new TreeMap<>();
        if (target != null && !isCrossGuestPackage(target, caller)) return sources;
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            for (Map.Entry<String, ContentVersion> e : sPublished.entrySet()) {
                String pkg = e.getKey();
                if ((target == null || target.equals(pkg)) && isCrossGuestPackage(pkg, caller)) {
                    ContentVersion v = e.getValue();
                    sources.put(pkg, new CrossGuestSource(pkg, v.apk, v.splits, v));
                }
            }
        }
        if (target != null && sources.containsKey(target)) return sources;
        // The host UI writes in another process. Reload the registration instead of
        // using :hs's cached SharedPreferences instance after an add/remove operation.
        Context registrations = new ContextWrapper(getContext()) {
            @Override
            public android.content.SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(name, mode | Context.MODE_MULTI_PROCESS);
            }
        };
        for (SpaceAppStore.SpaceApp app : SpaceAppStore.loadAll(registrations)) {
            if ((target != null && !target.equals(app.pkg)) || !isCrossGuestPackage(app.pkg, caller)
                    || sources.containsKey(app.pkg)) continue;
            try {
                if (app.clonedFromInstalled) {
                    ApplicationInfo installed = getContext().getPackageManager().getApplicationInfo(app.pkg, 0);
                    if ((installed.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
                    sources.put(app.pkg, new CrossGuestSource(app.pkg, installed.sourceDir,
                            installed.splitSourceDirs, null));
                } else {
                    String apk = registeredApkPath(app.apkPath);
                    String[] splits = new String[app.splitPaths.length];
                    for (int i = 0; i < splits.length; i++) splits[i] = registeredApkPath(app.splitPaths[i]);
                    sources.put(app.pkg, new CrossGuestSource(app.pkg, apk, splits, null));
                }
            } catch (java.io.IOException | PackageManager.NameNotFoundException ignored) {
                // Removed or no longer installed.
            }
        }
        return sources;
    }

    private String registeredApkPath(String path) throws java.io.IOException {
        File apk = new File(path).getCanonicalFile();
        File imports = new File(getContext().getFilesDir(), "imported_apks").getCanonicalFile();
        File staged = new File(getContext().getFilesDir(), "staged").getCanonicalFile();
        if (imports.equals(apk.getParentFile())
                || (staged.equals(apk.getParentFile()) && snapshotDigest(apk.getPath()) != null)) {
            return apk.getPath();
        }
        throw new java.io.IOException("ERR_INVALID_FIELD:path");
    }

    private static ParcelFileDescriptor openCrossGuestApk(String path) throws Exception {
        java.io.FileDescriptor fd = Os.open(path, OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
                | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
        try {
            if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) {
                throw new IllegalArgumentException("ERR_INVALID_FIELD:path");
            }
            return ParcelFileDescriptor.dup(fd);
        } finally {
            Os.close(fd);
        }
    }

    private PackageInfo readCrossGuestArchive(String pkg, ParcelFileDescriptor fd, long flags) {
        PackageManager pm = getContext().getPackageManager();
        String path = "/proc/self/fd/" + fd.getFd();
        // API 33 gates archive certificate collection on the legacy flag.
        long parseFlags = flags;
        if ((flags & PackageManager.GET_SIGNING_CERTIFICATES) != 0) parseFlags |= PackageManager.GET_SIGNATURES;
        PackageInfo info = android.os.Build.VERSION.SDK_INT >= 33
                ? pm.getPackageArchiveInfo(path, PackageManager.PackageInfoFlags.of(parseFlags))
                : pm.getPackageArchiveInfo(path, (int) parseFlags);
        if (info != null && (flags & PackageManager.GET_SIGNATURES) == 0) info.signatures = null;
        return info != null && pkg.equals(info.packageName) && info.applicationInfo != null ? info : null;
    }

    private CrossGuestIndex readCrossGuestIndex(String pkg, ParcelFileDescriptor fd) throws Exception {
        PackageInfo info = readCrossGuestArchive(pkg, fd, PackageManager.GET_ACTIVITIES
                | PackageManager.GET_META_DATA | PackageManager.MATCH_DISABLED_COMPONENTS);
        if (info == null) throw new SecurityException("ERR_DENIED:pkg");
        BinaryManifest.Manifest manifest = BinaryManifest.parseApkFd(fd);
        if (!pkg.equals(manifest.packageName)) throw new SecurityException("ERR_DENIED:pkg");
        Map<String, List<IntentFilter>> filters = new java.util.HashMap<>();
        for (BinaryManifest.Component c : manifest.ofType("activity")) {
            List<IntentFilter> registered = new ArrayList<>();
            for (BinaryManifest.Filter filter : c.filters) {
                IntentFilter parsed = crossGuestFilter(filter);
                if (parsed != null) registered.add(parsed);
            }
            filters.put(c.name, registered);
        }
        return new CrossGuestIndex(info, manifest, filters);
    }

    private static IntentFilter crossGuestFilter(BinaryManifest.Filter source) {
        if (source.actions.isEmpty()) return null;
        IntentFilter filter = new IntentFilter();
        try {
            for (String action : source.actions) filter.addAction(action);
            for (String category : source.categories) filter.addCategory(category);
            for (BinaryManifest.Data data : source.data) {
                if (data.mimeType != null) filter.addDataType(data.mimeType);
                if (data.scheme != null) filter.addDataScheme(data.scheme);
                if (data.host != null) filter.addDataAuthority(data.host, data.port);
                if (data.path != null) filter.addDataPath(data.path, PatternMatcher.PATTERN_LITERAL);
                if (data.pathPrefix != null) filter.addDataPath(data.pathPrefix, PatternMatcher.PATTERN_PREFIX);
                if (data.pathPattern != null) filter.addDataPath(data.pathPattern, PatternMatcher.PATTERN_SIMPLE_GLOB);
            }
            return filter;
        } catch (IntentFilter.MalformedMimeTypeException | IllegalArgumentException ignored) {
            return null;
        }
    }

    private void verifyPublishedBase(CrossGuestSource source, ParcelFileDescriptor fd, StructStat stat)
            throws Exception {
        if (source.version != null) {
            String expected = source.version.digest.split(":", 2)[0];
            verifyPinnedSnapshot(fd, source.apk, expected, stat.st_dev, stat.st_ino, stat.st_size);
        }
    }

    private CrossGuestIndex crossGuestIndex(CrossGuestSource source) throws Exception {
        ContentVersion version = source.version;
        if (version != null && version.crossIndex != null) return version.crossIndex;
        try (ParcelFileDescriptor fd = openCrossGuestApk(source.apk)) {
            StructStat stat = Os.fstat(fd.getFileDescriptor());
            if (version != null) {
                verifyPublishedBase(source, fd, stat);
                return version.crossIndex = readCrossGuestIndex(source.pkg, fd);
            }
            CrossGuestFile key = crossGuestFile(source.apk, stat);
            CrossGuestIndex index = crossGuestIndexes.get(key);
            if (index == null || !source.pkg.equals(index.info.packageName)) {
                index = readCrossGuestIndex(source.pkg, fd);
                crossGuestIndexes.put(key, index);
            }
            return index;
        }
    }

    private static CrossGuestFile crossGuestFile(String path, StructStat stat) {
        return new CrossGuestFile(path, stat.st_dev, stat.st_ino, stat.st_size,
                stat.st_mtim.tv_sec * 1_000_000_000L + stat.st_mtim.tv_nsec,
                stat.st_ctim.tv_sec * 1_000_000_000L + stat.st_ctim.tv_nsec);
    }

    private void setCrossGuestApplicationInfo(ApplicationInfo info, CrossGuestSource source) {
        info.uid = Process.myUid();
        info.sourceDir = info.publicSourceDir = source.apk;
        info.splitSourceDirs = info.splitPublicSourceDirs = source.splits;
    }

    private PackageInfo crossGuestPackageInfo(CrossGuestSource source, long flags) throws Exception {
        try (ParcelFileDescriptor fd = openCrossGuestApk(source.apk)) {
            StructStat stat = Os.fstat(fd.getFileDescriptor());
            CrossGuestArchive key = new CrossGuestArchive(source.pkg, crossGuestFile(source.apk, stat),
                    source.version == null ? null : source.version.digest,
                    source.splits == null ? List.of() : java.util.Arrays.asList(source.splits), flags);
            PackageInfo cached = crossGuestPackageInfos.get(key);
            if (cached != null) return cached;
            verifyPublishedBase(source, fd, stat);
            PackageInfo info = readCrossGuestArchive(source.pkg, fd, flags);
            if (info == null) return null;
            setCrossGuestApplicationInfo(info.applicationInfo, source);
            android.content.pm.ComponentInfo[][] groups = {
                    info.activities, info.receivers, info.services, info.providers
            };
            for (android.content.pm.ComponentInfo[] group : groups) {
                if (group != null) for (android.content.pm.ComponentInfo item : group) {
                    item.applicationInfo = info.applicationInfo;
                }
            }
            if (source.version != null) {
                var times = getContext().getSharedPreferences("guest_install_times", Context.MODE_PRIVATE);
                info.firstInstallTime = times.getLong(source.pkg + ":first", 0);
                info.lastUpdateTime = times.getLong(source.pkg + ":last", 0);
            }
            crossGuestPackageInfos.put(key, info);
            return info;
        }
    }

    private static String activityTargetPackage(Intent intent) {
        ComponentName cn = intent.getComponent();
        return cn == null ? intent.getPackage() : cn.getPackageName();
    }

    private static boolean matchCrossGuestActivity(ActivityInfo activity, long flags) {
        if ((flags & PackageManager.MATCH_DISABLED_COMPONENTS) == 0
                && (!activity.enabled || !activity.applicationInfo.enabled)) return false;
        long directBoot = flags & (PackageManager.MATCH_DIRECT_BOOT_AWARE
                | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
        return directBoot == 0 || (directBoot & (activity.directBootAware
                ? PackageManager.MATCH_DIRECT_BOOT_AWARE : PackageManager.MATCH_DIRECT_BOOT_UNAWARE)) != 0;
    }

    private static void findCrossGuestMatches(List<CrossGuestMatch> matches, CrossGuestSource source,
                                             CrossGuestIndex index, Intent intent, long flags) {
        if (index.info.activities == null) return;
        ComponentName component = intent.getComponent();
        for (ActivityInfo activity : index.info.activities) {
            if (!matchCrossGuestActivity(activity, flags)) continue;
            IntentFilter best = null;
            int match = 0;
            if (component != null) {
                if (!activity.name.equals(component.getClassName())) continue;
            } else {
                if (intent.getAction() == null) continue;
                for (IntentFilter filter : index.filters.getOrDefault(activity.name, List.of())) {
                    if ((flags & PackageManager.MATCH_DEFAULT_ONLY) != 0
                            && !filter.hasCategory(Intent.CATEGORY_DEFAULT)) continue;
                    int score = filter.match(intent.getAction(), intent.getType(), intent.getScheme(),
                            intent.getData(), intent.getCategories(), TAG);
                    if (score >= 0 && (best == null || score > match)) {
                        best = filter;
                        match = score;
                    }
                }
                if (best == null) continue;
            }
            ResolveInfo result = new ResolveInfo();
            result.activityInfo = new ActivityInfo(activity);
            result.activityInfo.applicationInfo = new ApplicationInfo(index.info.applicationInfo);
            result.match = match;
            result.isDefault = best != null && best.hasCategory(Intent.CATEGORY_DEFAULT);
            if ((flags & PackageManager.GET_RESOLVED_FILTER) != 0 && best != null) {
                result.filter = new IntentFilter(best);
            }
            if ((flags & PackageManager.GET_META_DATA) == 0) {
                result.activityInfo.metaData = null;
                result.activityInfo.applicationInfo.metaData = null;
            }
            matches.add(new CrossGuestMatch(source, result));
        }
    }

    private List<CrossGuestMatch> crossGuestMatches(Map<String, CrossGuestSource> sources,
                                                    Intent intent, long flags) {
        List<CrossGuestMatch> matches = new ArrayList<>();
        if (intent.getComponent() == null && intent.getAction() == null) return matches;
        for (CrossGuestSource source : sources.values()) {
            try {
                int first = matches.size();
                findCrossGuestMatches(matches, source, crossGuestIndex(source), intent, flags);
                for (int i = first; i < matches.size(); i++) {
                    setCrossGuestApplicationInfo(matches.get(i).result.activityInfo.applicationInfo, source);
                }
            } catch (Exception ignored) {
                // One missing or corrupt archive must not block other matches or Android fallback.
            }
        }
        matches.sort(Comparator.comparing((CrossGuestMatch match) -> match.result.isDefault).reversed()
                .thenComparing(Comparator.comparingInt((CrossGuestMatch match) -> match.result.match).reversed()));
        return matches;
    }

    private Bundle queryCrossGuestPackage(String pkg, Bundle args) throws Exception {
        CallerReservation caller = requireCrossGuestCaller(true);
        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        long flags = args.getLong("flags");
        if ((flags & PackageManager.MATCH_SYSTEM_ONLY) != 0) return out;
        if (pkg != null) {
            CrossGuestSource source = crossGuestSources(pkg, caller).get(pkg);
            if (source != null) {
                PackageInfo info = crossGuestPackageInfo(source, flags);
                out.putBoolean("matched", true);
                if (info != null) out.putParcelable("packageInfo", info);
            }
        } else {
            Intent intent = args.getParcelable("intent");
            if (intent == null) {
                // Send names first. Component and signing metadata for all peers may exceed
                // the Binder transaction limit, so callers fetch PackageInfo per package.
                out.putStringArrayList("packages", new ArrayList<>(crossGuestSources(null, caller).keySet()));
            } else {
                String target = activityTargetPackage(intent);
                Map<String, CrossGuestSource> sources = crossGuestSources(target, caller);
                ArrayList<ResolveInfo> results = new ArrayList<>();
                for (CrossGuestMatch match : crossGuestMatches(sources, intent, flags)) {
                    if (match.result.activityInfo.exported) results.add(match.result);
                }
                out.putBoolean("matched", !results.isEmpty() || target != null && sources.containsKey(target));
                out.putParcelableArrayList("activities", results);
            }
        }
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
        }
        return out;
    }

    private boolean mayStartCrossGuestActivity(CallerReservation caller, ActivityInfo activity) throws Exception {
        String permission = activity.permission;
        if (permission == null) return true;
        // AMS will see the host stub, not this manifest permission. A host grant
        // alone must not turn into a grant to every guest, especially for signatures.
        PackageManager pm = getContext().getPackageManager();
        try {
            int protection = pm.getPermissionInfo(permission, 0).getProtection();
            if (protection != PermissionInfo.PROTECTION_NORMAL
                    && protection != PermissionInfo.PROTECTION_DANGEROUS) return false;
        } catch (PackageManager.NameNotFoundException ignored) {
            return false;
        }
        CrossGuestSource own;
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            ContentVersion version = sPublished.get(caller.pkg);
            own = new CrossGuestSource(caller.pkg, version.apk, version.splits, version);
        }
        return getContext().checkPermission(permission, caller.pid, Process.myUid())
                == PackageManager.PERMISSION_GRANTED
                && crossGuestIndex(own).manifest.usesPermissions.contains(permission);
    }

    private void resolveCrossGuestActivity(Bundle args, Bundle out) throws Exception {
        CallerReservation caller = requireCrossGuestCaller(false);
        Intent intent = args.getParcelable("intent");
        String pkg = intent == null ? null : activityTargetPackage(intent);
        out.putBoolean("matched", false);
        if (intent == null || (intent.getComponent() == null && intent.getAction() == null)) {
            out.putBoolean("ok", true);
            return;
        }
        Map<String, CrossGuestSource> sources = crossGuestSources(pkg, caller);
        // Explicitly scoped container requests must not launch a separate system
        // installation of the same package when the virtual target is unavailable.
        if (pkg != null && sources.containsKey(pkg)) out.putBoolean("matched", true);
        String error = "ERR_NOT_FOUND:target";
        for (CrossGuestMatch match : crossGuestMatches(sources, intent, PackageManager.MATCH_DEFAULT_ONLY)) {
            if (!match.result.activityInfo.exported) {
                if (pkg != null && !"ERR_DENIED:permission".equals(error)) error = "ERR_DENIED:not_exported";
                continue;
            }
            out.putBoolean("matched", true);
            if (!mayStartCrossGuestActivity(caller, match.result.activityInfo)) {
                error = "ERR_DENIED:permission";
                continue;
            }
            out.putAll(loadCrossGuestActivity(caller, match, intent));
            return;
        }
        if (out.getBoolean("matched")) {
            out.putBoolean("ok", false);
            out.putString("error", error);
            return;
        }
        out.putBoolean("ok", true);
    }

    private Bundle loadCrossGuestActivity(CallerReservation caller, CrossGuestMatch match, Intent intent)
            throws Exception {
        CrossGuestSource source = match.source;
        ActivityInfo activity = match.result.activityInfo;
        String process = normProcess(source.pkg, activity.processName);
        String digest;
        Bundle ready;
        if (source.version == null) {
            ready = loadRegisteredCrossGuest(caller, source, intent, activity.name);
            process = ready.getString("process");
            digest = ready.getString("contentDigest");
        } else {
            digest = source.version.digest;
            Bundle request = new Bundle();
            request.putString("pkg", source.pkg);
            request.putString("process", process);
            ready = readyActivityProcess(request, digest, caller);
            if (ready == null) ready = ensureGuestProcess(request, digest, caller);
        }
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            requirePublishedUnchangedLocked(source.pkg, digest);
            SlotRecord rec = requireActivitySlotLocked(source.pkg, process, digest, ready, null);
            ContentVersion version = sPublished.get(source.pkg);
            activity = version.activities.get(activity.name);
            if (activity == null || !activity.exported || !matchCrossGuestActivity(activity, 0)
                    || !process.equals(normProcess(source.pkg, activity.processName))) {
                throw new SecurityException("ERR_STALE:reservation");
            }
            String suffix = switch (activity.launchMode) {
                case ActivityInfo.LAUNCH_SINGLE_TASK ->
                        ActivityStubPool.singleTaskSuffix(rec.activityStubs.assign(activity.taskAffinity));
                case ActivityInfo.LAUNCH_SINGLE_INSTANCE -> "SingleInstance";
                case ActivityInfo.LAUNCH_SINGLE_TOP -> crossGuestSingleTopSuffix(version, rec, activity);
                default -> "Standard";
            };
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putString("pkg", rec.pkg);
            out.putString("cls", activity.name);
            out.putString("stub", ActivityStubPool.slotPrefix(getContext().getPackageName(), rec.slot) + suffix);
            out.putBoolean("singleTopFallback", activity.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP
                    && "Standard".equals(suffix));
            out.putInt("slot", rec.slot);
            out.putInt("gen", rec.generation);
            out.putInt("pid", rec.pid);
            out.putString("process", rec.process);
            out.putString("contentDigest", rec.digest);
            out.putInt("documentLaunchMode", activity.documentLaunchMode);
            return out;
        }
    }

    private static String crossGuestSingleTopSuffix(ContentVersion version, SlotRecord rec, ActivityInfo target) {
        // Intra-guest launches can already own SingleTop. Reuse it only when its
        // logical identity is unambiguous for every launch into this process.
        for (ActivityInfo other : version.activities.values()) {
            if (other.launchMode == ActivityInfo.LAUNCH_SINGLE_TOP && !target.name.equals(other.name)
                    && rec.process.equals(normProcess(rec.pkg, other.processName))) return "Standard";
        }
        return "SingleTop";
    }

    private Bundle loadRegisteredCrossGuest(CallerReservation caller, CrossGuestSource source,
                                            Intent intent, String cls) throws Exception {
        try (SpaceStagingHelper.PinnedSnapshot base = SpaceStagingHelper.pinApk(getContext(), source.apk)) {
            List<CrossGuestMatch> pinnedMatches = new ArrayList<>();
            findCrossGuestMatches(pinnedMatches, source, readCrossGuestIndex(source.pkg, base.pfd),
                    intent, PackageManager.MATCH_DEFAULT_ONLY);
            ActivityInfo activity = null;
            for (CrossGuestMatch candidate : pinnedMatches) {
                if (cls.equals(candidate.result.activityInfo.name)) {
                    activity = candidate.result.activityInfo;
                    break;
                }
            }
            if (activity == null) throw new IllegalStateException("ERR_NOT_FOUND:target");
            if (!activity.exported) throw new SecurityException("ERR_DENIED:not_exported");
            if (!mayStartCrossGuestActivity(caller, activity)) throw new SecurityException("ERR_DENIED:permission");
            List<SpaceStagingHelper.PinnedSnapshot> splits = new ArrayList<>();
            try {
                if (source.splits != null) {
                    for (String path : source.splits) splits.add(SpaceStagingHelper.pinApk(getContext(), path));
                }
                Bundle request = new Bundle();
                request.putString("pkg", source.pkg);
                request.putString("process", normProcess(source.pkg, activity.processName));
                request.putString("apk", base.path);
                putSnapshotMeta(request, "expect_apk", new SnapshotMeta(base.sha256, base.dev, base.ino, base.size));
                int count = splits.size();
                String[] paths = new String[count];
                String[] digests = new String[count];
                long[] devs = new long[count], inos = new long[count], sizes = new long[count];
                ParcelFileDescriptor[] fds = new ParcelFileDescriptor[count];
                for (int i = 0; i < count; i++) {
                    SpaceStagingHelper.PinnedSnapshot split = splits.get(i);
                    paths[i] = split.path;
                    digests[i] = split.sha256;
                    devs[i] = split.dev;
                    inos[i] = split.ino;
                    sizes[i] = split.size;
                    fds[i] = split.pfd;
                }
                request.putStringArray("splits", paths);
                if (count == 1) {
                    putSnapshotMeta(request, "expect_split", new SnapshotMeta(digests[0], devs[0], inos[0], sizes[0]));
                } else if (count > 1) {
                    request.putStringArray("expect_split_digests", digests);
                    request.putLongArray("expect_split_devs", devs);
                    request.putLongArray("expect_split_inos", inos);
                    request.putLongArray("expect_split_sizes", sizes);
                }
                return loadGuestInSlotInner(request, true, base.pfd, fds, caller, true);
            } finally {
                for (SpaceStagingHelper.PinnedSnapshot split : splits) split.close();
            }
        }
    }

    /** Consumers that only need a route can reuse a live, authenticated target without reloading its APK. */
    private Bundle readyOrEnsure(Bundle request, String digest, CallerReservation caller) throws Exception {
        Bundle ready = readyActivityProcess(request, digest, caller);
        return ready != null ? ready : ensureGuestProcess(request, digest);
    }

    private Bundle readyActivityProcess(Bundle request, String digest, CallerReservation caller) {
        String pkg = request.getString("pkg");
        String process = request.getString("process");
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            requirePublishedUnchangedLocked(pkg, digest);
            SlotRecord target = sRecords.get(slotId(pkg, process) + "#" + digest);
            if (target != null && target.state == READY && !target.expired && sSlots.get(target.slot) == target
                    && authenticatedSlotLocked(target)) {
                Bundle out = new Bundle();
                out.putBoolean("ok", true);
                out.putInt("slot", target.slot);
                out.putInt("generation", target.generation);
                out.putInt("pid", target.pid);
                out.putString("process", target.process);
                out.putString("contentDigest", target.digest);
                return out;
            }
        }
        return null;
    }

    private Bundle ensureGuestProcess(Bundle extras) throws Exception {
        if (extras != null && extras.getBoolean("readyOnly")) {
            CallerReservation caller = requireProcessCaller(extras.getString("pkg"),
                    extras.getString("process"), extras, false);
            Bundle ready = readyActivityProcess(extras, caller.contentDigest, caller);
            return ready != null ? ready : new Bundle();
        }
        return ensureGuestProcess(extras, null);
    }

    private Bundle ensureGuestProcess(Bundle extras, String expectedDigest) throws Exception {
        String pkg = extras != null ? extras.getString("pkg") : null;
        String process = extras != null ? extras.getString("process") : null;
        if (pkg == null || process == null) {
            throw new IllegalArgumentException("ERR_REQUIRED:pkg");
        }
        return ensureGuestProcess(extras, expectedDigest, requireProcessCaller(pkg, process, extras, true));
    }

    /** Internal callers have already established the authority to load this exact target. */
    private Bundle ensureGuestProcess(Bundle extras, String expectedDigest, CallerReservation caller) throws Exception {
        String pkg = extras.getString("pkg");
        String process = extras.getString("process");
        String logical = normProcess(pkg, process);
        final ContentVersion version;
        final String key;
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            version = sPublished.get(pkg);
            if (version == null || expectedDigest != null && !expectedDigest.equals(version.digest)) {
                throw new IllegalStateException("ERR_STALE:apk");
            }
            key = slotId(pkg, logical) + "#" + version.digest;
            // An initializer cannot wait for its own load, or for a peer waiting on it.
            SlotRecord target = sRecords.get(key);
            if (caller != null && caller.rec.state == LOADING && target != null && target.state != READY) {
                throw new IllegalStateException("ERR_BUSY:process");
            }
        }
        FutureTask<Bundle> mine = new FutureTask<>(() -> {
            Bundle in = new Bundle();
            in.putString("pkg", pkg);
            in.putString("process", logical);
            in.putString("apk", version.apk);
            in.putStringArray("splits", version.splits);
            return loadGuestInSlot(in, false, caller);
        });
        FutureTask<Bundle> flight = sEnsures.putIfAbsent(key, mine);
        if (flight == null) flight = mine;
        else if (caller != null && caller.duringLoad && !flight.isDone()) {
            throw new IllegalStateException("ERR_BUSY:process");
        }
        try {
            if (flight == mine) mine.run(); // Keep the authenticated Binder caller on this thread.
            Bundle result = flight.get();
            synchronized (sStateLock) {
                requireCallerReservationLocked(caller); // Each waiter owns its own reservation.
                requirePublishedUnchangedLocked(pkg, version.digest);
                SlotRecord target = sRecords.get(key);
                if (!result.getBoolean("ok") || !binderAlive(target) || target.expired
                        || target.state != READY || target.generation != result.getInt("generation")
                        || target.pid != result.getInt("pid")) {
                    throw new IllegalStateException("ERR_STALE:slot");
                }
                Bundle out = new Bundle(result);
                out.putBinder("targetLiveness", target.liveness);
                out.putBinder("registryLiveness", REGISTRY_LIVENESS);
                return out;
            }
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) throw (Exception) cause;
            throw new IllegalStateException("ERR_INTERNAL:load", cause);
        } finally {
            if (flight == mine) sEnsures.remove(key, mine);
        }
    }

    private Bundle recoverGuest(Bundle args) throws Exception {
        requireHostWrite(M_RECOVER_GUEST, args);
        GuestRestart.Route old = GuestRestart.Route.from(args);
        if (old == null) throw new SecurityException("ERR_DENIED:reservation");
        GuestRestart.Death death;
        synchronized (sStateLock) {
            // Android can report the exit before the registry death recipient runs.
            long deadline = SystemClock.elapsedRealtime() + 250;
            for (SlotRecord retiring = sSlots.get(old.slot());
                 retiring != null && retiring.pid == old.pid() && retiring.generation == old.generation()
                         && !binderAlive(retiring); retiring = sSlots.get(old.slot())) {
                long remaining = deadline - SystemClock.elapsedRealtime();
                if (remaining <= 0) break;
                sStateLock.wait(remaining);
            }
            death = requireRestartDeathLocked(old);
        }
        // Binder death can precede exit history. Poll without blocking registry state changes.
        if (!SlotExitInfo.isSelfKill(SlotExitInfo.findForRecovery(getContext(), old.slot(), old.pid(),
                death.boundAt, death.diedAt), Process.myUid())) {
            throw new SecurityException("ERR_DENIED:reservation");
        }
        synchronized (sStateLock) {
            if (requireRestartDeathLocked(old) != death) throw new SecurityException("ERR_STALE:reservation");
            // Consume before any load. Neither failure nor a second stale Activity can retry it.
            death.consume();
        }
        Bundle in = new Bundle();
        in.putString("pkg", death.pkg);
        in.putString("process", death.process);
        Bundle ready = readyOrEnsure(in, death.digest, null);
        in.putInt("slot", ready.getInt("slot", -1));
        in.putInt("generation", ready.getInt("generation"));
        return launchGuestInSlot(in, death.digest);
    }

    private static GuestRestart.Death requireRestartDeathLocked(GuestRestart.Route old) {
        GuestRestart.Death death = sRestartDeaths[old.slot()];
        ContentVersion version = sPublished.get(old.pkg());
        ActivityInfo activity = version == null ? null : version.activities.get(old.cls());
        if (death == null || activity == null || !old.process().equals(normProcess(old.pkg(), activity.processName))
                || !version.digest.equals(death.digest)
                || sRecords.containsKey(slotId(death.pkg, death.process) + "#" + death.digest)
                || !death.matches(old, sSlotGen.getOrDefault(old.slot(), 0),
                        !sSlots.containsKey(old.slot()), SystemClock.elapsedRealtime())) {
            throw new SecurityException("ERR_STALE:reservation");
        }
        return death;
    }

    private Bundle launchGuestInSlot(Bundle extras, String recoveryDigest) throws Exception {
        String pkg = extras != null ? extras.getString("pkg") : null;
        if (pkg == null || pkg.isEmpty()) {
            throw new IllegalArgumentException("ERR_REQUIRED:pkg");
        }
        CallerReservation caller = requireLaunchAllowed(pkg);
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DISPATCH_START", pkg, true);
        int gen = extras != null ? extras.getInt("generation", 0) : 0;
        int reqSlot = extras != null ? extras.getInt("slot", -1) : -1;
        SlotRecord rec = null;
        SlotRecord fallback = null;
        synchronized (sStateLock) {
            // P5-REG-3：选择目标之前先复核调用者自己的预留仍是活体且版本未变。
            requireCallerReservationLocked(caller);
            for (SlotRecord r : sRecords.values()) {
                if (r.pkg.equals(pkg) && r.state == READY
                        && !r.expired && r.pid > 0
                        && sSlots.get(r.slot) == r
                        && r.controlBinder != null && r.controlBinder.isBinderAlive()
                        && currentPublishedVersion(r.pkg) != null
                        && currentPublishedVersion(r.pkg).equals(r.digest)
                        && (recoveryDigest == null || recoveryDigest.equals(r.digest))
                        && (reqSlot < 0 || r.slot == reqSlot)
                        && (gen <= 0 || r.generation == gen)) {
                    if (r.id.equals(slotId(pkg, pkg))) {
                        rec = r;
                        break;
                    }
                    if (fallback == null) {
                        fallback = r;
                    }
                }
            }
        }
        if (rec == null) {
            rec = fallback;
        }
        if (rec == null) {
            throw new IllegalStateException("ERR_STALE:pkg");
        }
        Uri slotUri = Uri.parse("content://com.elegy.container.slot.p" + rec.slot);
        String launchToken = slotTokenForPid(rec.pid);
        if (launchToken == null) {
            throw new IllegalStateException("ERR_AUTH:slot");
        }
        Bundle launch = new Bundle();
        launch.putInt("slot", rec.slot);
        launch.putInt("generation", rec.generation);
        launch.putInt("pid", rec.pid);
        launch.putString("contentDigest", rec.digest);
        launch.putString(EXTRA_SLOT_TOKEN, launchToken);
        if (recoveryDigest != null) launch.putBoolean(GuestRestart.PREPARE, true);
        // P5-REG-3：真正派发前最后一次在 sStateLock 内复核调用者预留，并在同一
        // 临界区签发一次性派发票据（绑定调用者预留 + 目标槽位 + 代际）。
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            if (sRecords.get(rec.key) != rec || sSlots.get(rec.slot) != rec
                    || rec.state != READY || rec.expired
                    || rec.controlBinder == null
                    || !rec.controlBinder.isBinderAlive()) {
                throw new IllegalStateException("ERR_STALE:slot");
            }
            // A recovery-created launcher may itself self-kill. Only a normal host launch
            // re-arms recovery for this incarnation, never a guest-issued launch.
            if (caller == null) rec.recoveryLaunch = recoveryDigest != null;
            String targetClass = extras != null ? extras.getString("target_class") : null;
            if (targetClass != null) {
                ContentVersion version = sPublished.get(pkg);
                if (version == null || !version.activities.containsKey(targetClass)) {
                    throw new SecurityException("ERR_TARGET_CLASS");
                }
                launch.putString("target_class", targetClass);
            }
            if (extras != null) {
                String linkUri = extras.getString("link_uri");
                if (linkUri != null) launch.putString("link_uri", linkUri);
                String callerPkg = extras.getString("caller_pkg");
                if (callerPkg != null) launch.putString("caller_pkg", callerPkg);
            }
            launch.putString(EXTRA_DISPATCH_ID, issueDispatchLocked(
                    com.elegy.container.stub.BaseStubProvider.M_LAUNCH_GUEST, rec, caller));
        }
        Bundle res = callSlot(slotUri,
                com.elegy.container.stub.BaseStubProvider.M_LAUNCH_GUEST, null, launch);
        if (recoveryDigest != null) return freshRestartTarget(rec, res);
        Bundle out = new Bundle();
        if (res != null) {
            out.putAll(res);
            out.remove("err_detail");
            out.remove("err_summary");
            out.remove("err_stage");
            out.remove("err_report_id");
            out.remove("err");
            sanitizeForwardedError(out);
        }
        if (res != null && !out.getBoolean("ok") && caller == null) copyDiagnosticReference(res, out);
        out.putInt("slot", rec.slot);
        out.putInt("generation", rec.generation);
        out.putInt("pid", rec.pid);
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DISPATCH_RESULT", pkg + " slot=" + rec.slot, out.getBoolean("ok"));
        Log.i(TAG, "SLOT_LAUNCH pkg=" + pkg + " slot=" + rec.slot + " gen="
                + rec.generation + " ok=" + out.getBoolean("ok"));
        return out;
    }

    private Bundle freshRestartTarget(SlotRecord target, Bundle prepared) {
        String cls = prepared != null && prepared.getBoolean("ok")
                ? prepared.getString(GuestRestart.LAUNCHER) : null;
        synchronized (sStateLock) {
            ContentVersion version = sPublished.get(target.pkg);
            ActivityInfo activity = version == null ? null : version.activities.get(cls);
            if (activity == null || !target.process.equals(normProcess(target.pkg, activity.processName))
                    || !target.digest.equals(version.digest) || sSlots.get(target.slot) != target
                    || sRecords.get(target.key) != target || target.expired || target.state != READY
                    || !authenticatedSlotLocked(target)) {
                throw new SecurityException("ERR_STALE:reservation");
            }
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putParcelable(GuestRestart.TARGET, GuestRestart.freshTarget(getContext().getPackageName(),
                    target.slot, target.generation, target.pid, target.pkg, cls, target.process, target.digest));
            return out;
        }
    }

    // ------------------------------------------------------------ 虚拟定位 profile

    /**
     * P5-REG-2：槽位进程冷启动时的一次性能力握手。
     *
     * <p>:hs 为调用 PID 生成 256-bit 随机令牌，仅在 :hs 内存按 PID 保留原始令牌；
     * 回执只包含 sha256(token) 与 registryPid。拒绝同一 PID 重复 bootstrap，
     * 也拒绝已装载客体的 PID 再次 bootstrap。</p>
     */
    private Bundle bootstrapSlotAuth(Bundle extras) {
        final int pid = Binder.getCallingPid();
        final int uid = Binder.getCallingUid();
        if (pid <= 0 || pid == Process.myPid()) {
            throw new SecurityException("ERR_DENIED:pid");
        }
        if (uid != Process.myUid()) {
            throw new SecurityException("ERR_DENIED:uid");
        }
        final String proc = amsProcessName(pid);
        final int slot = slotFromProcessName(proc);
        if (slot < 0 || slot >= SLOT_COUNT) {
            throw new SecurityException("ERR_DENIED:process");
        }
        // P5-REG P1：调用槽位必须携带自己的控制 Binder，且必须仍然存活。
        // 凭据只能发给一个可被 :hs 直接观测生死的活体槽位进程。
        final Object controlObj = extras != null
                ? extras.get(EXTRA_SLOT_CONTROL) : null;
        if (!(controlObj instanceof android.os.IBinder)) {
            throw new SecurityException("slot bootstrap denied: control binder required");
        }
        final android.os.IBinder control = (android.os.IBinder) controlObj;
        if (!control.isBinderAlive()) {
            throw new SecurityException("slot bootstrap denied: control binder dead");
        }
        SlotRecord rec;
        synchronized (sStateLock) {
            rec = sSlots.get(slot);
            if (rec == null || rec.expired || rec.state == RECYCLING) {
                throw new SecurityException("ERR_DENIED:slot");
            }
            if (rec.pid != 0 && rec.pid != pid) {
                throw new SecurityException("ERR_DENIED:slotPid");
            }
            // P5-REG-P1：M_HANDSHAKE 已绑定活体 controlBinder 后，补授权必须回调
            // 同一个已 linkToDeath 的 Binder；绝不允许换一个同进程 Binder 重签。
            if (rec.controlBinder != null
                    && rec.controlBinder != control
                    && !rec.controlBinder.equals(control)) {
                throw new SecurityException(
                        "slot bootstrap denied: control binder mismatch");
            }
            synchronized (sSlotAuthLock) {
                SlotAuth existing = sSlotAuth.get(pid);
                // P5-REG P1：同一已验证活体预留（pid + slot + generation + 活体控制
                // Binder）的重复 bootstrap 幂等返回现有回执，绝不二次签发/覆盖凭据。
                if (existing != null
                        && existing.slot == slot
                        && existing.generation == rec.generation
                        && existing.controlBinder != null
                        && existing.controlBinder.isBinderAlive()
                        && control.isBinderAlive()) {
                    Log.i(TAG, "REGISTRY_SLOT_AUTH_IDEMPOTENT pid=" + pid + " slot=" + slot
                            + " gen=" + rec.generation);
                    return slotAuthReceipt(existing, pid, slot, rec.generation);
                }
                byte[] raw = new byte[32];
                new java.security.SecureRandom().nextBytes(raw);
                String token = hex(raw);
                byte[] hash = sha256(token);
                final SlotAuth auth = new SlotAuth(token, hash, System.currentTimeMillis(),
                        slot, rec.generation);
                // P5-REG P1：必须先对控制 Binder 成功建立 linkToDeath，之后才允许
                // 提交新凭据；link 失败或 link 后瞬时死亡时不签发令牌。
                try {
                    bindSlotControlLocked(rec, pid, control);
                } catch (Throwable t) {
                    throw new SecurityException(
                            "slot bootstrap denied: death link failed", t);
                }
                if (!control.isBinderAlive()) {
                    throw new SecurityException(
                            "slot bootstrap denied: control binder dead");
                }
                auth.controlBinder = control;
                sSlotAuth.put(pid, auth);
                sSlotAuthLock.notifyAll();
                Log.i(TAG, "REGISTRY_SLOT_AUTH pid=" + pid + " slot=" + slot
                        + " gen=" + rec.generation + " hashSet=true linkToDeath=true");
                return slotAuthReceipt(auth, pid, slot, rec.generation);
            }
        }
    }

    /** 只回哈希与 registryPid；原始令牌绝不离开 :hs。 */
    private static Bundle slotAuthReceipt(SlotAuth auth, int pid, int slot, int generation) {
        Bundle out = new Bundle();
        out.putString(EXTRA_SLOT_HASH, hex(auth.hash));
        out.putInt(EXTRA_REGISTRY_PID, Process.myPid());
        out.putInt("slotPid", pid);
        out.putInt("slot", slot);
        out.putInt("generation", generation);
        return out;
    }

    /** 从 AMS 进程名 {@code pkg:p0} 解析槽位号；非槽位进程返回 -1。 */
    private int slotFromProcessName(String proc) {
        String prefix = getContext().getPackageName() + ":p";
        for (int slot = 0; slot < SLOT_COUNT; slot++) {
            if ((prefix + slot).equals(proc)) return slot;
        }
        return -1;
    }

    /** 经 AMS RunningAppProcessInfo 精确取进程名；无结果/异常返回 null。 */
    private String amsProcessName(int pid) {
        try {
            Object am = getContext().getSystemService(android.content.Context.ACTIVITY_SERVICE);
            if (!(am instanceof android.app.ActivityManager)) {
                return null;
            }
            java.util.List<android.app.ActivityManager.RunningAppProcessInfo> list =
                    ((android.app.ActivityManager) am).getRunningAppProcesses();
            if (list == null) {
                return null;
            }
            for (android.app.ActivityManager.RunningAppProcessInfo p : list) {
                if (p != null && p.pid == pid && p.uid == Process.myUid()) {
                    return p.processName;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "REGISTRY_AMS_PROCESS_QUERY_FAIL pid=" + pid + " " + t);
        }
        return null;
    }

    private static void dropSlotAuthForPid(int pid) {
        if (pid <= 0) {
            return;
        }
        synchronized (sSlotAuthLock) {
            sSlotAuth.remove(pid);
        }
    }

    /** 仅 :hs 内部使用：取活体槽位的原始能力令牌（用于特权 call() 转发）。 */
    private static String slotTokenForPid(int pid) {
        if (pid <= 0) {
            return null;
        }
        synchronized (sSlotAuthLock) {
            SlotAuth a = sSlotAuth.get(pid);
            return a != null ? a.rawToken : null;
        }
    }

    /**
     * 通过 AMS 的 RunningAppProcessInfo 判定调用 PID 是否为宿主主进程。
     *
     * <p>P5-REG-3：查询为空、异常、或结果矛盾一律 fail-closed；绝不读
     * /proc/&lt;pid&gt;/cmdline，也绝不因为“两者都不可判定”而放行。</p>
     */
    private boolean isAmsHostMainExact(int pid, String mainName) {
        try {
            Object am = getContext().getSystemService(android.content.Context.ACTIVITY_SERVICE);
            if (!(am instanceof android.app.ActivityManager)) {
                Log.w(TAG, "REGISTRY_AMS_UNAVAILABLE");
                return false;
            }
            java.util.List<android.app.ActivityManager.RunningAppProcessInfo> list =
                    ((android.app.ActivityManager) am).getRunningAppProcesses();
            if (list == null) {
                Log.w(TAG, "REGISTRY_AMS_NULL pid=" + pid);
                return false;
            }
            boolean found = false;
            for (android.app.ActivityManager.RunningAppProcessInfo p : list) {
                if (p == null || p.pid != pid) {
                    continue;
                }
                if (p.uid != Process.myUid() || !mainName.equals(p.processName)) {
                    Log.w(TAG, "REGISTRY_AMS_MISMATCH pid=" + pid + " uid=" + p.uid
                            + " proc=" + p.processName);
                    return false;
                }
                found = true;
            }
            if (!found) {
                Log.w(TAG, "REGISTRY_AMS_NOT_FOUND pid=" + pid);
            }
            return found;
        } catch (Throwable t) {
            Log.w(TAG, "REGISTRY_AMS_QUERY_FAIL pid=" + pid + " " + t);
            return false;
        }
    }

    /** 调用 PID 是否仍是宿主主进程，且从未出现在槽位表里。 */
    private boolean isTrustedHostMainCaller() {
        if (getContext() == null) {
            return false;
        }
        final int pid = Binder.getCallingPid();
        if (pid <= 0 || pid == Process.myPid()) {
            return false;
        }
        if (Binder.getCallingUid() != Process.myUid()) {
            return false;
        }
        String mainName = getContext().getPackageName();
        if (!isAmsHostMainExact(pid, mainName)) {
            Log.w(TAG, "REGISTRY_HOST_ID_REJECT pid=" + pid + " main=" + mainName);
            return false;
        }
        synchronized (sStateLock) {
            for (SlotRecord r : sRecords.values()) {
                if (r.pid == pid) {
                    return false;
                }
            }
            for (SlotRecord r : sSlots.values()) {
                if (r.pid == pid) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * P5-REG-4：按调用 PID 反查“活体预留”。四项必须同时成立：
     * <ol>
     *   <li>{@code sSlots[slot]} 就是该记录，且记录 pid 属于调用者；</li>
     *   <li>状态严格为 READY（LOADING/陈旧记录绝不能走读接口）；</li>
     *   <li>槽位控制 Binder 非空且 {@link android.os.IBinder#isBinderAlive()}；</li>
     *   <li>记录摘要仍等于该包当前发布版本。</li>
     * </ol>
     * 任一不满足返回 null，调用方 fail-closed。
     */
    private SlotRecord slotForCallerLocked() {
        return slotForCallerLocked(false);
    }

    private SlotRecord slotForCallerLocked(boolean allowLoading) {
        final int pid = Binder.getCallingPid();
        if (pid <= 0) {
            return null;
        }
        for (SlotRecord r : sRecords.values()) {
            if (r.pid != pid || r.expired) {
                continue;
            }
            if (sSlots.get(r.slot) != r) {
                continue;
            }
            if (r.state != READY && !(allowLoading && r.state == LOADING)) {
                continue;
            }
            if (r.controlBinder == null || !r.controlBinder.isBinderAlive()) {
                continue;
            }
            String current = currentPublishedVersion(r.pkg);
            if (current == null || !current.equals(r.digest)) {
                continue;
            }
            return r;
        }
        return null;
    }

    /** 调用 PID 是否仍出现在任意未过期的槽位记录中（不论状态是否 READY）。 */
    private static boolean callerIsKnownSlotPid() {
        final int pid = Binder.getCallingPid();
        if (pid <= 0) {
            return false;
        }
        synchronized (sStateLock) {
            for (SlotRecord r : sRecords.values()) {
                if (r.pid == pid && !r.expired) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 当前已发布的不可变内容版本；不存在返回 null。 */
    private static String currentPublishedVersion(String pkg) {
        ContentVersion v = sPublished.get(pkg);
        return v != null ? v.digest : null;
    }

    /** 仅供诊断门户查询：PID 是否仍是某个活体槽位记录。 */
    public static boolean isLiveSlotPid(int pid) {
        if (pid <= 0) {
            return false;
        }
        synchronized (sStateLock) {
            for (SlotRecord r : sRecords.values()) {
                if (r.pid == pid && !r.expired) {
                    return true;
                }
            }
            return false;
        }
    }

    private static byte[] sha256(String s) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            return md.digest(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            throw new IllegalStateException("ERR_UNAVAILABLE:sha256", t);
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(java.util.Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    /** 管理入口鉴权：可信主进程 PID + 非槽位 + 有效令牌，三者缺一不可。 */
    private void requireHostWrite(String op, Bundle extras) {
        final int pid = Binder.getCallingPid();
        // 按 auth 时钉住的 PID 复核；isTrustedHostMainCaller() 只在 auth 入口更新钉住值，
        // 管理入口不得自行重钉。
        if (sHostMainPid != 0 && pid != sHostMainPid) {
            throw new SecurityException(op + " denied: not pinned host main pid");
        }
        if (!isTrustedHostMainCaller()) {
            throw new SecurityException(op + " denied: caller is not host main process");
        }
        String token = extras != null ? extras.getString(EXTRA_HOST_TOKEN) : null;
        synchronized (sAuthLock) {
            if (sHostTokenHash == null) {
                throw new SecurityException(op + " denied: host token not registered");
            }
            if (token == null || token.isEmpty()
                    || !java.security.MessageDigest.isEqual(sha256(token), sHostTokenHash)) {
                throw new SecurityException(op + " denied: invalid host token");
            }
        }
    }

    /**
     * 宿主主进程第一次管理调用时登记一次性随机令牌；:hs 只保存哈希并原样回给
     * Binder 调用方。槽位/其它进程在生成令牌之前就被 AMS 进程表与槽位表校验拒绝。
     */
    private Bundle authHostControl(Bundle extras) {
        final android.os.IBinder control = extras != null
                ? extras.getBinder(EXTRA_HOST_CONTROL) : null;
        if (control == null) {
            throw new SecurityException("host control auth denied: control binder required");
        }
        if (!isTrustedHostMainCaller()) {
            throw new SecurityException("host control auth denied: caller is not host main process");
        }
        final int callerPid = Binder.getCallingPid();
        final String previousToken = extras.getString(EXTRA_HOST_TOKEN);
        synchronized (sAuthLock) {
            if (sHostMainPid != 0 && sHostMainPid != callerPid) {
                // 旧主进程仍活着时绝不允许第二个 PID 抢注；只有控制 Binder
                // 已确认死亡且新 PID 通过 AMS 主进程校验后才允许接替。
                if (sHostControlBinder != null && sHostControlBinder.isBinderAlive()) {
                    throw new SecurityException(
                            "host control auth denied: host main already pinned");
                }
                sHostMainPid = 0;
                sHostTokenHash = null;
                sHostControlBinder = null;
            }
            // Idempotent preflight for an already authenticated host. On a new :hs instance
            // there is no hash, so the normal PID pinning and death-link registration run below.
            if (sHostMainPid == callerPid && sHostControlBinder == control
                    && sHostTokenHash != null && previousToken != null && !previousToken.isEmpty()
                    && java.security.MessageDigest.isEqual(sha256(previousToken), sHostTokenHash)) {
                return hostAuthReceipt(callerPid, previousToken);
            }
            sHostMainPid = callerPid;
            sHostControlBinder = control;
            byte[] raw = new byte[32];
            new java.security.SecureRandom().nextBytes(raw);
            String token = hex(raw);
            sHostTokenHash = sha256(token);
            try {
                control.linkToDeath(() -> {
                    synchronized (sAuthLock) {
                        if (sHostMainPid == callerPid && sHostControlBinder == control) {
                            sHostMainPid = 0;
                            sHostTokenHash = null;
                            sHostControlBinder = null;
                            Log.i(TAG, "REGISTRY_HOST_DEATH pid=" + callerPid);
                        }
                    }
                }, 0);
            } catch (Throwable t) {
                sHostMainPid = 0;
                sHostTokenHash = null;
                sHostControlBinder = null;
                throw new SecurityException("host control auth denied: death link failed", t);
            }
            Log.i(TAG, "REGISTRY_HOST_AUTH pid=" + callerPid + " tokenSet=true");
            return hostAuthReceipt(callerPid, token);
        }
    }

    private static Bundle hostAuthReceipt(int callerPid, String token) {
        Bundle out = new Bundle();
        out.putString(EXTRA_HOST_TOKEN, token);
        out.putBoolean("registered", true);
        out.putInt("hostMainPid", callerPid);
        return out;
    }

    // ------------------------------------------------------------ 特权调度门禁

    /**
     * M_ENSURE_GUEST_PROCESS：宿主主进程可直接调度；槽位进程只能确保**自己 pkg**
     * 的子进程，且绝不发布/改写包路径（ensure 路径本身只读已发布版本）。
     */
    private CallerReservation requireProcessCaller(String pkg, String process, Bundle extras,
                                                    boolean allowHost) {
        int pid = Binder.getCallingPid();
        if (pid <= 0 || pid == Process.myPid() || Binder.getCallingUid() != Process.myUid()) {
            throw new SecurityException("ERR_DENIED:pid");
        }
        synchronized (sStateLock) {
            for (SlotRecord rec : sSlots.values()) {
                if (rec.pid != pid) continue;
                if (!rec.pkg.equals(pkg)) throw new SecurityException("ERR_DENIED:pkg");
                if (process == null || !(process.equals(pkg)
                        || (process.startsWith(pkg + ":") && process.length() > pkg.length() + 1))) {
                    throw new SecurityException("ERR_DENIED:process");
                }
                // The original READY-only ensure protocol sent just pkg/process. Its kernel
                // PID still has to own the exact live, authenticated, published reservation.
                boolean legacyEnsure = allowHost && rec.state == READY
                        && !extras.containsKey("callerSlot") && !extras.containsKey("callerGeneration");
                if (!legacyEnsure && (extras.getInt("callerSlot", -1) != rec.slot
                        || extras.getInt("callerGeneration", -1) != rec.generation)) {
                    throw new SecurityException("ERR_DENIED:reservation");
                }
                CallerReservation caller = new CallerReservation(rec, rec.loadRedeemed);
                requireCallerReservationLocked(caller);
                return caller;
            }
        }
        if (allowHost && !extras.containsKey("callerSlot") && isTrustedHostMainCaller()) return null;
        throw new SecurityException("ERR_DENIED:reservation");
    }

    private static boolean authenticatedSlotLocked(SlotRecord rec) {
        synchronized (sSlotAuthLock) {
            SlotAuth auth = sSlotAuth.get(rec.pid);
            return auth != null && auth.slot == rec.slot && auth.generation == rec.generation
                    && auth.controlBinder == rec.controlBinder && binderAlive(rec);
        }
    }

    private static final ProviderWaitGraph providerWaits = new ProviderWaitGraph();

    private Bundle acquireGuestProvider(String authority, Bundle extras) throws Exception {
        if (extras == null || authority == null || authority.isEmpty()
                || com.elegy.container.guest.GuestRuntime.isHostAuthority(getContext().getPackageName(), authority)) {
            throw new SecurityException("ERR_DENIED:authority");
        }
        String pkg = extras.getString("pkg");
        String process = extras.getString("process");
        CallerReservation caller = requireProcessCaller(pkg, process, extras, false);
        String from = caller.rec.key;
        String to = slotId(pkg, process) + "#" + caller.contentDigest;
        providerWaits.enter(from, to);
        try {
            Bundle receipt = extras;
            if (!extras.containsKey("slot") && !extras.containsKey("pid") && !extras.containsKey("generation")) {
                receipt = readyOrEnsure(extras, caller.contentDigest, caller);
            }
            return acquireReadyProvider(authority, pkg, process, caller, receipt);
        } finally {
            providerWaits.leave(from, to);
        }
    }

    private Bundle acquireReadyProvider(String authority, String pkg, String process,
                                        CallerReservation caller, Bundle extras) {
        SlotRecord target;
        CallerReservation targetReservation;
        Bundle request = new Bundle();
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            target = sSlots.get(extras.getInt("slot", -1));
            if (target == null || target == caller.rec || target.state != READY || !pkg.equals(target.pkg)
                    || !process.equals(target.process) || !caller.contentDigest.equals(target.digest)
                    || target.generation != extras.getInt("generation", -1)
                    || target.pid != extras.getInt("pid", -1)) {
                throw new SecurityException("ERR_DENIED:target");
            }
            targetReservation = new CallerReservation(target);
            requireCallerReservationLocked(targetReservation);
            request.putString(EXTRA_SLOT_TOKEN, slotTokenForPid(target.pid));
            request.putString(EXTRA_DISPATCH_ID, issueDispatchLocked(M_ACQUIRE_GUEST_PROVIDER, target, caller));
            request.putString("pkg", target.pkg);
            request.putString("process", target.process);
            request.putString("contentDigest", target.digest);
            request.putInt("slot", target.slot);
            request.putInt("generation", target.generation);
        }
        Bundle reply = callSlot(slotUri(target.slot),
                M_ACQUIRE_GUEST_PROVIDER, authority, request);
        synchronized (sStateLock) {
            requireCallerReservationLocked(caller);
            requireCallerReservationLocked(targetReservation);
            if (reply == null || !reply.getBoolean("ok") || !binderAlive(reply.getBinder("provider"))) {
                throw new IllegalStateException("ERR_UNAVAILABLE:provider");
            }
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putBinder("provider", reply.getBinder("provider"));
            out.putParcelable("info", (ProviderInfo) reply.getParcelable("info"));
            return out;
        }
    }

    /** M_LAUNCH_GUEST_IN_SLOT：宿主主进程，或该 pkg 自己的活体槽位。 */
    private CallerReservation requireLaunchAllowed(String pkg) {
        if (isTrustedHostMainCaller()) {
            return null;
        }
        synchronized (sStateLock) {
            SlotRecord rec = slotForCallerLocked();
            if (rec == null || !rec.pkg.equals(pkg)) {
                throw new SecurityException("ERR_DENIED:pkg");
            }
            return new CallerReservation(rec);
        }
    }

    /**
     * P5-REG-2：宿主主进程 -> :hs -> 活体槽位的探针转发。
     *
     * <p>:hs 先做主机令牌+PID 校验，再复核活体预留 (slot, processName, generation, pkg)，
     * 最后附带该槽位自己的 {@code _c_slot_token} 调用槽位 Provider；槽位只接受
     * 来自 registryPid 且令牌哈希匹配的调用。</p>
     */
    private Bundle forwardSlotProbe(String slotMethod, String op, Bundle extras) {
        requireHostWrite(op, extras);
        if (extras == null) {
            throw new IllegalArgumentException("ERR_REQUIRED:extras");
        }
        String pkg = extras.getString("pkg");
        String process = extras.getString("process");
        int slot = extras.getInt("slot", Integer.MIN_VALUE);
        int generation = extras.getInt("generation", Integer.MIN_VALUE);
        if (pkg == null || process == null || slot < 0 || generation <= 0) {
            throw new IllegalArgumentException("ERR_REQUIRED:pkg");
        }
        SlotRecord rec = null;
        synchronized (sStateLock) {
            for (SlotRecord r : sRecords.values()) {
                if (r.state != READY || r.expired || r.pid <= 0
                        || sSlots.get(r.slot) != r
                        || r.controlBinder == null || !r.controlBinder.isBinderAlive()) {
                    continue;
                }
                String current = currentPublishedVersion(r.pkg);
                if (current == null || !current.equals(r.digest)) {
                    continue;
                }
                if (r.slot == slot && r.generation == generation
                        && r.pkg.equals(pkg)
                        && normProcess(pkg, process).equals(r.process)) {
                    rec = r;
                    break;
                }
            }
        }
        if (rec == null) {
            throw new SecurityException(op + " denied: ERR_DENIED:reservation");
        }
        if (!binderAlive(rec)) {
            throw new SecurityException(op + " denied: ERR_DENIED:binder");
        }
        String token = slotTokenForPid(rec.pid);
        if (token == null) {
            throw new SecurityException(op + " denied: ERR_DENIED:slotToken");
        }
        // P5-REG-3：绝不原样转发调用方 Bundle（其中可能含 _c_host_token）。
        // 只拷贝探针业务白名单，再单独附加该槽位的 _c_slot_token。
        Bundle in = copyProbeWhitelist(extras);
        in.putString(EXTRA_SLOT_TOKEN, token);
        Bundle res = callSlot(
                slotUri(rec.slot), slotMethod, null, in);
        boolean dispatchOk = res != null;
        boolean slotOk = dispatchOk && res.containsKey("ok") && res.getBoolean("ok");
        Bundle out = new Bundle();
        if (res != null) {
            out.putAll(res);
            out.remove("err_detail");
            out.remove("err_summary");
            out.remove("err_stage");
            out.remove("err_report_id");
            out.remove("err");
            sanitizeForwardedError(out);
        } else {
            out.putString("error", "ERR_RECEIPT:slot");
        }
        out.putBoolean("dispatchOk", dispatchOk);
        out.putBoolean("slotOk", slotOk);
        // 槽位明确返回 ok=false 或缺少回执时，顶层 ok 必须是 false，绝不覆写。
        out.putBoolean("ok", slotOk);
        out.putInt("slot", rec.slot);
        out.putInt("generation", rec.generation);
        out.putInt("pid", rec.pid);
        out.putString("process", rec.process);
        Log.i(TAG, "REGISTRY_PROBE_FORWARD op=" + op + " pkg=" + pkg
                + " slot=" + rec.slot + " gen=" + rec.generation + " pid=" + rec.pid
                + " dispatchOk=" + dispatchOk + " slotOk=" + slotOk);
        return out;
    }

    /** 探针业务字段白名单；任何 _c_* 控制键（含 host token）都不会离开 :hs。 */
    private static Bundle copyProbeWhitelist(Bundle from) {
        Bundle out = new Bundle();
        if (from == null) {
            return out;
        }
        copyString(from, out, "run_id");
        copyString(from, out, "scene");
        copyString(from, out, "role");
        copyString(from, out, "pkg");
        copyString(from, out, "process");
        copyString(from, out, "fault_mode");
        copyString(from, out, "expected_ssid");
        copyString(from, out, "expected_bssid");
        copyInt(from, out, "slot");
        copyInt(from, out, "generation");
        copyInt(from, out, "expected_mcc");
        copyInt(from, out, "expected_mnc");
        copyInt(from, out, "expected_tac");
        copyInt(from, out, "expected_ci");
        copyInt(from, out, "expected_pci");
        copyInt(from, out, "expected_rsrp");
        copyInt(from, out, "expected_earfcn");
        copyInt(from, out, "expected_wifi_freq");
        copyInt(from, out, "expected_wifi_rssi");
        copyStringArray(from, out, "expected_neighbor_ssid");
        copyStringArray(from, out, "expected_neighbor_bssid");
        copyIntArray(from, out, "expected_neighbor_freq");
        copyIntArray(from, out, "expected_neighbor_rssi");
        copyLong(from, out, "peer_elapsed_ns");
        copyDouble(from, out, "expected_lat");
        copyDouble(from, out, "expected_lon");
        copyDouble(from, out, "expected_alt");
        copyDouble(from, out, "peer_lat");
        copyDouble(from, out, "peer_lon");
        copyBoolean(from, out, "diagLog");
        return out;
    }

    private static void copyString(Bundle from, Bundle to, String key) {
        Object v = from.get(key);
        if (v instanceof String) {
            to.putString(key, (String) v);
        }
    }

    private static void copyInt(Bundle from, Bundle to, String key) {
        Object v = from.get(key);
        if (v instanceof Integer) {
            to.putInt(key, (Integer) v);
        }
    }

    private static void copyLong(Bundle from, Bundle to, String key) {
        Object v = from.get(key);
        if (v instanceof Long) {
            to.putLong(key, (Long) v);
        }
    }

    private static void copyDouble(Bundle from, Bundle to, String key) {
        Object v = from.get(key);
        if (v instanceof Double) {
            to.putDouble(key, (Double) v);
        }
    }

    private static void copyStringArray(Bundle from, Bundle to, String key) {
        Object v = from.get(key);
        if (v instanceof String[]) {
            to.putStringArray(key, (String[]) v);
        }
    }

    private static void copyIntArray(Bundle from, Bundle to, String key) {
        Object v = from.get(key);
        if (v instanceof int[]) {
            to.putIntArray(key, (int[]) v);
        }
    }

    private static void copyBoolean(Bundle from, Bundle to, String key) {
        Object v = from.get(key);
        if (v instanceof Boolean) {
            to.putBoolean(key, (Boolean) v);
        }
    }

    private static Uri slotUri(int slot) {
        return Uri.parse("content://com.elegy.container.slot.p" + slot);
    }

    /**
     * P5-PROXY-2：向该 pkg 的全部活体槽位同步派发 M_REFRESH_LOCATION_PROFILE。
     *
     * <p>回执必须精确满足 {@code applied=true、appliedVersion==requested、
     * appliedActive==expected}；clear 还必须是 {@code teardownOk=true}。绝不接受
     * “槽位已推进到更高版本”来把被新 profile 覆盖的旧 clear 判成功。</p>
     */
    private Bundle pushProfileToSlots(String pkg,
                                      com.elegy.container.location.VirtualLocationProfile p,
                                      long registryVersion) {
        return pushProfileToSlots(pkg, p, registryVersion, null);
    }

    /**
     * P5-PROBE-7：可选的 {@code expectedSlots} 是调用方本场景实际装载的槽位清单。
     * 一旦提供，本次 clear 必须逐槽覆盖（同一 slot/pid/generation，appliedVersion
     * 精确等于本次版本，appliedActive=false，teardownOk=true），任何缺漏都
     * fail-closed——绝不接受“目标数为 0 或缺漏槽位”的聚合 ok=true。
     */
    private Bundle pushProfileToSlots(String pkg,
                                      com.elegy.container.location.VirtualLocationProfile p,
                                      long registryVersion,
                                      int[] expectedSlots) {
        final boolean expectedActive = p != null && p.isEnabled();
        final boolean clearRequest = !expectedActive;
        java.util.List<SlotRecord> targets = new java.util.ArrayList<>();
        synchronized (sStateLock) {
            for (SlotRecord r : sRecords.values()) {
                if (r.expired || r.pid <= 0 || r.controlBinder == null
                        || !r.controlBinder.isBinderAlive()
                        || r.state != READY && r.state != LOADING) {
                    continue;
                }
                if (r.pkg.equals(pkg)) {
                    targets.add(r);
                }
            }
        }
        int ok = 0;
        java.util.List<String> failures = new java.util.ArrayList<>();
        java.util.List<Bundle> perSlot = new java.util.ArrayList<>();
        for (SlotRecord r : targets) {
            Bundle res = pushOneSlot(r, p, registryVersion);
            final boolean exact = receiptExact(res, r, registryVersion,
                    expectedActive, clearRequest);
            if (exact) {
                ok++;
            } else {
                failures.add("ERR_RECEIPT:appliedVersion");
            }
            // P5-PROBE-7：逐槽回执（槽位/pid/代际/版本/生效态/teardown），
            // 供宿主按本场景实际装载的槽位逐项核对。
            Bundle one = new Bundle();
            one.putString("pkg", r.pkg);
            one.putInt("slot", r.slot);
            one.putInt("pid", r.pid);
            one.putInt("generation", r.generation);
            one.putBoolean("ok", exact);
            one.putLong("appliedVersion", res != null
                    ? res.getLong("appliedVersion", -1L) : -1L);
            one.putBoolean("appliedActive", res != null
                    && res.getBoolean("appliedActive", false));
            one.putBoolean("teardownOk", res != null
                    && res.getBoolean("teardownOk", false));
            if (!exact) {
                one.putString("error", "ERR_RECEIPT:appliedVersion");
            }
            perSlot.add(one);
        }
        Bundle out = new Bundle();
        out.putInt("pushed", ok);
        out.putInt("targets", targets.size());
        out.putParcelableArray("clearedSlots", perSlot.toArray(new Bundle[0]));
        boolean covered = true;
        int[] missing = null;
        if (expectedSlots != null) {
            java.util.List<Integer> miss = new java.util.ArrayList<>();
            for (int want : expectedSlots) {
                boolean found = false;
                for (Bundle e : perSlot) {
                    if (e.getInt("slot", -1) == want
                            && e.getInt("pid", -1) > 0
                            && e.getBoolean("ok")
                            && !e.getBoolean("appliedActive", true)
                            && e.getBoolean("teardownOk")
                            && e.getLong("appliedVersion", -1L) == registryVersion) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    miss.add(want);
                }
            }
            covered = miss.isEmpty();
            if (!covered) {
                missing = new int[miss.size()];
                for (int i = 0; i < missing.length; i++) {
                    missing[i] = miss.get(i);
                }
            }
        }
        out.putBoolean("ok", covered && ok == targets.size() && failures.isEmpty());
        if (!failures.isEmpty()) {
            out.putStringArray("failedSlots", failures.toArray(new String[0]));
            out.putString("error", "ERR_RECEIPT:appliedVersion");
        } else if (!covered) {
            out.putIntArray("missingSlots", missing);
            out.putString("error", "ERR_MISSING:slot");
        }
        return out;
    }

    /** 单个槽位的 profile 推送；失败返回 null，调用方只按固定错误码判定。 */
    private Bundle pushOneSlot(SlotRecord r,
                               com.elegy.container.location.VirtualLocationProfile p,
                               long registryVersion) {
        String token = slotTokenForPid(r.pid);
        if (token == null) {
            return null;
        }
        Bundle in = new Bundle();
        in.putString("pkg", r.pkg);
        in.putBoolean("clear", p == null || !p.isEnabled());
        in.putLong("registryVersion", registryVersion);
        // 身份字段由槽位原样回显，供 :hs 精确比对本次触达的预留。
        in.putInt("pid", r.pid);
        in.putInt("slot", r.slot);
        in.putInt("generation", r.generation);
        if (p != null) {
            Bundle pb = p.toBundle();
            pb.putLong("registryVersion", registryVersion);
            in.putBundle("profile", pb);
        }
        in.putString(EXTRA_SLOT_TOKEN, token);
        try {
            return callSlot(
                    slotUri(r.slot),
                    com.elegy.container.stub.BaseStubProvider.M_REFRESH_LOCATION_PROFILE,
                    null, in);
        } catch (Throwable t) {
            return null;
        }
    }

    /** P5-PROXY-2 / P5-PROBE #5：严格精确回执，任何一跳缺失都拒绝。 */
    private static boolean receiptExact(Bundle res, SlotRecord r, long requestedVersion,
                                        boolean expectedActive, boolean requireTeardown) {
        if (res == null || !res.containsKey("ok") || !Boolean.TRUE.equals(res.get("ok"))) {
            return false;
        }
        if (!res.containsKey("applied") || !Boolean.TRUE.equals(res.get("applied"))) {
            return false;
        }
        if (res.getInt("pid", -1) != r.pid
                || res.getInt("slot", -1) != r.slot
                || res.getInt("generation", -1) != r.generation
                || !r.pkg.equals(res.getString("pkg"))) {
            return false;
        }
        if (!res.containsKey("appliedVersion")
                || res.getLong("appliedVersion", Long.MIN_VALUE) != requestedVersion) {
            return false;
        }
        if (!res.containsKey("appliedActive")
                || res.getBoolean("appliedActive", !expectedActive) != expectedActive) {
            return false;
        }
        return !requireTeardown
                || (res.containsKey("teardownOk") && Boolean.TRUE.equals(res.get("teardownOk")));
    }

    /**
     * P5-PROXY-2：READY 之前把当前最新 profile 精确推给该槽位并等待回执。
     * 版本在推送期间被 set/clear 推进时重试，最终版本仍不一致则拒绝 READY。
     */
    private ProfileSnapshot reconcileSlotProfileBeforeReady(SlotRecord rec) {
        ProfileSnapshot last = null;
        for (int attempt = 0; attempt < 6; attempt++) {
            last = snapshotProfile(rec.pkg);
            // P5-PROXY-2：即使该客体的版本为 0 且从未配置，READY 提交前也必须拿到
            // 槽位的真实应用回执（applied=true / appliedVersion=0 / appliedActive=false），
            // 绝不因为“无 profile”跳过对账、把未知状态当成功。
            boolean active = last.profile != null && last.profile.isEnabled();
            boolean clear = !active;
            Bundle res = pushOneSlot(rec, last.profile, last.version);
            if (receiptExact(res, rec, last.version, active, clear)) {
                return last;
            }
            ProfileSnapshot now = snapshotProfile(rec.pkg);
            if (now.version != last.version) {
                continue;
            }
            break;
        }
        throw new IllegalStateException("ERR_RECEIPT:appliedVersion");
    }

    /** 同一把 sProfileLock 下读取的不可变 profile 快照。 */
    private static final class ProfileSnapshot {
        final com.elegy.container.location.VirtualLocationProfile profile;
        final long version;
        final long gen;

        ProfileSnapshot(com.elegy.container.location.VirtualLocationProfile profile,
                        long version, long gen) {
            this.profile = profile;
            this.version = version;
            this.gen = gen;
        }

        boolean expectedActive() {
            return profile != null && profile.isEnabled();
        }
    }

    /** 调用方必须持有 sProfileLock。 */
    private static ProfileSnapshot snapshotProfileLocked(String pkg) {
        com.elegy.container.location.VirtualLocationProfile p = sLocationProfiles.get(pkg);
        Long v = sProfileVersions.get(pkg);
        Long g = sProfileGen.get(pkg);
        return new ProfileSnapshot(p, v == null ? 0L : v, g == null ? 0L : g);
    }

    private static ProfileSnapshot snapshotProfile(String pkg) {
        synchronized (sProfileLock) {
            return snapshotProfileLocked(pkg);
        }
    }

    // ------------------------------------------------------------ profile 版本高水位

    /**
     * P5-PROXY-1：分配与发布必须在同一把 sProfileLock 内完成；高水位先持久化，
     * 再允许调用方发布，:hs 冷启动后从私有文件读回并严格递增。
     */
    private long nextProfileVersionLocked() {
        if (!sProfileSeqLoaded) {
            loadProfileSeqLocked();
        }
        long nowUs = System.currentTimeMillis() * 1000L;
        // P5-PROXY-1：高水位耗尽时必须 fail-closed，绝不回退 wall-clock（时钟回拨
        // 会让新版本小于已下发版本，导致槽位拒绝或静默丢弃）。
        if (sProfileSeq >= Long.MAX_VALUE - 1L) {
            throw new IllegalStateException("ERR_PERSIST:profile_seq_exhausted");
        }
        long next = Math.max(sProfileSeq + 1L, nowUs);
        // 先落盘成功，再推进内存高水位：任一失败都不产生版本空洞。
        persistProfileSeqLocked(next);
        sProfileSeq = next;
        return next;
    }

    /**
     * P5-PROXY-1：冷启动读回高水位。文件已存在但不可读、内容非法、含多余行或已
     * 耗尽，一律 fail-closed 抛出（写操作返回 ok=false），绝不回退 wall-clock 造出
     * 可能倒退的版本号。只有文件确实不存在（首次运行）才允许初始化。
     */
    private void loadProfileSeqLocked() {
        long nowUs = System.currentTimeMillis() * 1000L;
        long persisted = 0L;
        java.io.File f = new java.io.File(getContext().getFilesDir(), PROFILE_SEQ_FILE);
        if (f.exists()) {
            persisted = readProfileSeqFileLocked(f);
        }
        long init = Math.max(persisted + 1L, nowUs);
        // 先把初始化高水位落盘，再允许任何调用方分配，避免首次冷启动后倒退。
        persistProfileSeqLocked(init);
        sProfileSeq = init;
        sProfileSeqLoaded = true;
    }

    /**
     * 读回并校验序列文件：必须是单行十进制、无多余行、未耗尽。
     * 任何异常都 fail-closed，调用方绝不允许用“默认值”继续覆写。
     */
    private static long readProfileSeqFileLocked(java.io.File f) {
        if (!f.isFile() || !f.canRead()) {
            throw new IllegalStateException("ERR_PERSIST:profile_seq_unreadable");
        }
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(
                        new java.io.FileInputStream(f),
                        java.nio.charset.StandardCharsets.US_ASCII))) {
            String line = r.readLine();
            String extra = r.readLine();
            if (line == null || !line.matches("[0-9]{1,19}") || extra != null) {
                throw new IllegalStateException("ERR_PERSIST:profile_seq_corrupt");
            }
            long persisted = Long.parseLong(line);
            // P5-PROXY-1：非正（<= 0）持久化序号一律视为损坏；它既不能作为高水位，
            // 也不允许被后续分配“覆盖修正”——必须由人工确认后重建序列文件。
            if (persisted <= 0L) {
                throw new IllegalStateException("ERR_PERSIST:profile_seq_corrupt");
            }
            if (persisted >= Long.MAX_VALUE - 1L) {
                throw new IllegalStateException("ERR_PERSIST:profile_seq_exhausted");
            }
            return persisted;
        } catch (IllegalStateException ise) {
            throw ise;
        } catch (Throwable t) {
            throw new IllegalStateException("ERR_PERSIST:profile_seq_unreadable", t);
        }
    }

    /**
     * 同目录临时文件 + fsync + 原子 rename，最后<b>强制</b> fsync 目录。
     *
     * <p>P5-PROXY-1：父目录 fsync 失败绝不吞掉——rename 之后目录项本身可能未落盘，
     * 若静默成功返回，重启后高水位可能回退。因此目录 fsync 抛错直接中止本次提交
     * 并向上抛出；内存高水位保持旧值，下一次分配必然使用更大的值重试。</p>
     *
     * <p>P5-PROXY-1：写新版本号前若序列文件已存在，先读回校验完整性
     * （单行十进制、无多余行、未耗尽）与单调性（必须严格小于新版本号）。
     * 损坏/耗尽/倒退一律 fail-closed，绝不盲目覆写已损坏的序列文件。</p>
     */
    private void persistProfileSeqLocked(long value) {
        if (value <= 0L || value >= Long.MAX_VALUE - 1L) {
            throw new IllegalStateException("ERR_PERSIST:profile_seq_exhausted");
        }
        java.io.File dir = getContext().getFilesDir();
        if (!dir.isDirectory() && !dir.mkdirs()) {
            throw new IllegalStateException("ERR_PERSIST:loc_profile_seq.dat");
        }
        java.io.File dst = new java.io.File(dir, PROFILE_SEQ_FILE);
        java.io.File tmp = new java.io.File(dir, PROFILE_SEQ_FILE + ".tmp");
        if (dst.exists()) {
            final long persisted = readProfileSeqFileLocked(dst);
            if (persisted >= value) {
                // 既有文件不合法地领先/等于新版本：拒绝覆写，绝不让高水位倒退。
                throw new IllegalStateException("ERR_PERSIST:profile_seq_regress");
            }
        }
        try {
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                fos.write((Long.toString(value) + "\n")
                        .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                fos.flush();
                fos.getFD().sync();
            }
            try {
                java.nio.file.Files.move(tmp.toPath(), dst.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                java.nio.file.Files.move(tmp.toPath(), dst.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
            // 绝不吞掉父目录 fsync：失败即中止提交（不再推进 sProfileSeq）。
            fsyncDir(dir);
        } catch (Throwable t) {
            try {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            } catch (Throwable ignored) {
            }
            if (t instanceof IllegalStateException) {
                throw (IllegalStateException) t;
            }
            throw new IllegalStateException("ERR_PERSIST:loc_profile_seq.dat");
        }
    }

    /** 强制 fsync 目录（O_RDONLY|O_CLOEXEC）；任何失败都抛出，绝不静默。 */
    private static void fsyncDir(java.io.File dir) {
        java.io.FileDescriptor fd = null;
        try {
            fd = android.system.Os.open(dir.getAbsolutePath(),
                    android.system.OsConstants.O_RDONLY
                            | android.system.OsConstants.O_CLOEXEC, 0);
            android.system.Os.fsync(fd);
        } catch (Throwable t) {
            throw new IllegalStateException("ERR_PERSIST:loc_profile_seq_dir");
        } finally {
            if (fd != null) {
                try {
                    android.system.Os.close(fd);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private Bundle setLocationProfile(Bundle extras) {
        requireHostWrite("setLocationProfile", extras);
        String pkg = extras != null ? extras.getString("pkg") : null;
        Bundle profileBundle = extras != null ? extras.getBundle("profile") : null;
        if (pkg == null || pkg.isEmpty() || profileBundle == null) {
            throw new IllegalArgumentException("ERR_REQUIRED:pkg");
        }
        com.elegy.container.location.VirtualLocationProfile profile =
                com.elegy.container.location.VirtualLocationProfile.fromBundle(profileBundle);
        if (!pkg.equals(profile.pkg())) {
            throw new IllegalArgumentException("ERR_INVALID_FIELD:pkg");
        }
        final long gen;
        final long registryVersion;
        final com.elegy.container.location.VirtualLocationProfile published;
        // 顺序固定为 sStateLock -> sProfileLock：READY 提交也走同一顺序，
        // 因此 set/clear 的“分配 + 发布”与 READY 对账之间不会出现版本倒退。
        synchronized (sStateLock) {
            synchronized (sProfileLock) {
                registryVersion = nextProfileVersionLocked();
                published = profile.withRegistryVersion(registryVersion);
                sLocationProfiles.put(pkg, published);
                Long prev = sProfileGen.get(pkg);
                gen = (prev == null ? 0L : prev) + 1L;
                sProfileGen.put(pkg, gen);
                sProfileVersions.put(pkg, registryVersion);
            }
        }
        // P5-REG-4：只输出脱敏结构元数据，绝不打印 profile.describe()。
        Log.i(TAG, "LOC_PROFILE_SET pkg=" + pkg + " enabled=" + published.isEnabled()
                + " gen=" + gen + " registryVersion=" + registryVersion
                + " profileHash=" + published.profileHash12()
                + " faultMask=" + published.faultMask() + " found=true");
        // P5-GATE-3：registry 内存表一经发布，必须立刻发射与本次运行绑定的发布
        // 回执（runId/scene/hostPid/version）。之后即使槽位推送失败/抛异常，
        // runner 也能凭这条回执确认“本轮确实发生过该变更”。
        final String receiptRunId = safeToken(extras != null
                ? extras.getString("run_id") : null);
        final String receiptScene = safeToken(extras != null
                ? extras.getString("scene") : null);
        Log.i(TAG, "LOC_PROFILE_PUBLISH pkg=" + pkg + " gen=" + gen
                + " registryVersion=" + registryVersion
                + " enabled=" + published.isEnabled()
                + " hostPid=" + Process.myPid()
                + " runId=" + receiptRunId + " scene=" + receiptScene
                + " profileHash=" + published.profileHash12()
                + " faultMask=" + published.faultMask() + " applied=true");
        Bundle push;
        try {
            push = pushProfileToSlots(pkg, published, registryVersion);
        } catch (Throwable t) {
            Log.w(TAG, "LOC_PROFILE_PUSH_FAIL pkg=" + pkg
                    + " registryVersion=" + registryVersion
                    + " hostPid=" + Process.myPid()
                    + " runId=" + receiptRunId + " scene=" + receiptScene);
            throw t;
        }
        Bundle out = new Bundle();
        out.putAll(push);
        out.putString("pkg", pkg);
        out.putBoolean("found", true);
        out.putBundle("profile", published.toBundle());
        out.putLong("gen", gen);
        out.putLong("registryVersion", registryVersion);
        return out;
    }

    /**
     * 读取入口的隔离规则：
     * <ul>
     *   <li>宿主主进程：必须携带有效的 HostControl 令牌 + PID；允许显式 pkg（调试读取）；</li>
     *   <li>活体槽位进程（READY 且 pid 与调用方一致）：只按自身记录读取，
     *       来参 pkg 与自身不一致直接拒绝，绝不跨客体读取；</li>
     *   <li>其它未绑定进程：返回 ok=true / found=false / enabled=false（禁用/空），
     *       绝不回退到任何其它客体配置。</li>
     * </ul>
     */
    private Bundle getLocationProfile(Bundle extras) {
        String requested = extras != null ? extras.getString("pkg") : null;
        final String pkg;
        final String scope;
        final ProfileSnapshot snap;
        final boolean knownSlot = callerIsKnownSlotPid();
        if (!knownSlot && isTrustedHostMainCaller()) {
            // P5-REG-3：主机按 pkg 查询同样必须过完整令牌校验，不得跳过。
            requireHostWrite("getLocationProfile", extras);
            if (requested == null || requested.isEmpty()) {
                throw new IllegalArgumentException("ERR_REQUIRED:pkg");
            }
            pkg = requested;
            scope = "host-main";
            snap = snapshotProfile(pkg);
        } else {
            synchronized (sStateLock) {
                SlotRecord rec = slotForCallerLocked();
                if (rec == null) {
                    // 属于某个槽位记录但尚未 READY / 控制 Binder 已死 / 版本陈旧：
                    // 必须明确拒绝，绝不以“未绑定空配置”掩盖无效预留。
                    if (knownSlot || callerIsKnownSlotPid()) {
                        throw new SecurityException(
                                "location profile denied: slot reservation is not live");
                    }
                    Bundle empty = new Bundle();
                    empty.putBoolean("found", false);
                    empty.putBoolean("enabled", false);
                    empty.putString("scope", "unbound");
                    // P5-REG-4：来参包名同样只记录协议内合法形态，绝不回显任意串。
                    Log.i(TAG, "LOC_PROFILE_GET_UNBOUND pid=" + Binder.getCallingPid()
                            + " requested=" + safePackageLabel(requested));
                    return empty;
                }
                if (requested != null && !requested.isEmpty()
                        && !requested.equals(rec.pkg)) {
                    throw new SecurityException("cross-package profile read denied");
                }
                pkg = rec.pkg;
                scope = "slot:" + rec.slot + ":" + rec.generation;
                // P5-REG-3：在持有 sStateLock、活体槽位校验成功的同一临界区内
                // 捕获该版本对应的 profile 快照，之后不再重读配置。
                synchronized (sProfileLock) {
                    snap = snapshotProfileLocked(pkg);
                }
            }
        }
        Bundle out = new Bundle();
        out.putString("pkg", pkg);
        out.putString("scope", scope);
        out.putBoolean("found", snap.profile != null);
        out.putLong("gen", snap.gen);
        out.putLong("registryVersion", snap.version);
        if (snap.profile != null) {
            out.putBundle("profile", snap.profile.toBundle());
            out.putBoolean("enabled", snap.profile.isEnabled());
        } else {
            out.putBoolean("enabled", false);
        }
        return out;
    }

    private Bundle clearLocationProfile(Bundle extras) {
        requireHostWrite("clearLocationProfile", extras);
        String pkg = extras != null ? extras.getString("pkg") : null;
        if (pkg == null || pkg.isEmpty()) {
            throw new IllegalArgumentException("ERR_REQUIRED:pkg");
        }
        final com.elegy.container.location.VirtualLocationProfile old;
        final long gen;
        final long registryVersion;
        synchronized (sStateLock) {
            synchronized (sProfileLock) {
                // P5-PROXY-1：必须先原子持久化新版本号，成功后才允许改动内存表。
                // 持久化失败直接抛出（调用方回 ok=false），绝不留“已清理但未版本化”
                // 的中间态——否则重启后槽位会以旧版本继续生效。
                registryVersion = nextProfileVersionLocked();
                old = sLocationProfiles.remove(pkg);
                Long prev = sProfileGen.get(pkg);
                gen = (prev == null ? 0L : prev) + 1L;
                sProfileGen.put(pkg, gen);
                sProfileVersions.put(pkg, registryVersion);
            }
        }
        // P5-GATE-3：clear 同样是权威 commit；在 fan-out 之前先发射带
        // runId/scene/pkg/version/hostPid 的绑定回执，后续槽位推送失败也不丢证据。
        final String clearRunId = safeToken(extras != null
                ? extras.getString("run_id") : null);
        final String clearScene = safeToken(extras != null
                ? extras.getString("scene") : null);
        Log.i(TAG, "LOC_PROFILE_CLEAR pkg=" + pkg + " enabled=false gen=" + gen
                + " registryVersion=" + registryVersion
                + " hostPid=" + Process.myPid()
                + " runId=" + clearRunId + " scene=" + clearScene
                + " appliedActive=false"
                + " profileHash=" + (old != null ? old.profileHash12() : "none")
                + " faultMask=" + (old != null ? old.faultMask() : 0)
                + " found=" + (old != null));
        // P5-PROBE-7：调用方（场景编排）可下发本场景实际装载的槽位清单，
        // 清理必须逐槽覆盖，缺一即 fail-closed。
        int[] expectedSlots = extras != null ? extras.getIntArray("expected_slots") : null;
        Bundle push = pushProfileToSlots(pkg, null, registryVersion, expectedSlots);
        Bundle out = new Bundle();
        out.putAll(push);
        out.putString("pkg", pkg);
        out.putBoolean("found", old != null);
        out.putLong("gen", gen);
        out.putLong("registryVersion", registryVersion);
        return out;
    }

    /** 日志用固定 token：只允许协议内的 run_id/scene 形态，其余折叠为 none。 */
    private static String safeToken(String s) {
        return s != null && s.matches("[A-Za-z0-9_.-]{1,80}") ? s : "none";
    }

    /** P5-REG-4：控制入口的固定 op 名（回执里的规范拒绝串只能由这些 op 拼出）。 */
    private static final String[] CONTROL_OPS = {
            "setLocationProfile", "clearLocationProfile", "loadGuestInSlot",
            "launchGuestInSlot", "ensureGuestProcess", "authHostControl", M_NOTIFICATION_ROUTE, M_BROADCAST_ROUTE,
            M_RECOVER_GUEST,
            "bootstrapSlotAuth", "forwardLocationSnapshot", "forwardLocationProbe",
    };

    /** P5-REG-4：控制入口的固定拒绝原因（逐字全等匹配，绝不接受任意文案）。 */
    private static final String[] DENIAL_REASONS = {
            "not pinned host main pid",
            "caller is not host main process",
            "host token not registered",
            "invalid host token",
    };

    /**
     * 跨进程回执错误：固定码优先；只有"规范拒绝串"（由 {@link #CONTROL_OPS} 与
     * {@link #DENIAL_REASONS} 精确拼接、逐字全等）才允许原样回执——绝不透传
     * 任意 {@code SecurityException.getMessage()}。
     */
    private static String receiptError(Throwable t) {
        if (t instanceof SecurityException) {
            final String m = t.getMessage();
            if (m != null) {
                for (String op : CONTROL_OPS) {
                    for (String reason : DENIAL_REASONS) {
                        final String canonical = op + " denied: " + reason;
                        if (canonical.equals(m)) {
                            return canonical;
                        }
                    }
                }
            }
        }
        return sanitizeError(t);
    }

    /**
     * P5-REG-4：调用方法名白名单。只有协议内固定的方法名可以进入日志/回执，
     * 任何外部传入的字符串（含超长、含控制字符、含坐标/标识的构造串）一律折叠为
     * {@code <unknown>}。
     */
    private static String whitelistMethod(String method) {
        if (method == null) {
            return "<unknown>";
        }
        switch (method) {
            case M_PING:
            case M_GET_VIRTUAL_CONFIG:
            case M_SET_VIRTUAL_CONFIG:
            case M_BROADCAST_REVOKE:
            case M_BROADCAST_TICKET:
            case M_BROADCAST_ROUTE:
            case M_NOTIFICATION_TICKET:
            case M_NOTIFICATION_ROUTE:
            case M_RECOVER_GUEST:
            case M_ACTIVITY_STUB:
            case M_RESOLVE_CROSS_GUEST_ACTIVITY:
            case M_QUERY_CROSS_GUEST_PACKAGE:
            case M_PACKAGE_META:
            case M_LIST_PACKAGES:
            case M_LOAD_GUEST_IN_SLOT:
            case M_LAUNCH_GUEST_IN_SLOT:
            case M_ENSURE_GUEST_PROCESS:
            case M_ACQUIRE_GUEST_PROVIDER:
            case M_SET_LOCATION_PROFILE:
            case M_GET_LOCATION_PROFILE:
            case M_CLEAR_LOCATION_PROFILE:
            case M_AUTH_HOST_CONTROL:
            case M_BOOTSTRAP_SLOT_AUTH:
            case M_REDEEM_DISPATCH:
            case M_FORWARD_LOCATION_SNAPSHOT:
            case M_FORWARD_LOCATION_PROBE:
                return method;
            default:
                return "<unknown>";
        }
    }

    /**
     * P5-REG-4：只允许固定错误码 + 字段名进入 logd / 跨进程回执。
     *
     * <p>内部异常消息本身就是 {@code ERR_*:field} 形式的协议码时原样返回；鉴权
     * 拒绝只把内部文案映射为固定的 {@code ERR_DENIED:*} 码，<b>绝不</b>回显
     * {@code SecurityException.getMessage()} 原文；其余一律折叠为
     * {@code ERR_INTERNAL:call}，不输出异常类名。</p>
     */
    private static String sanitizeError(Throwable t) {
        if (t == null) {
            return "ERR_INTERNAL:call";
        }
        String m = t.getMessage();
        // P5-REG-4：只有 (code, field) 都在固定白名单枚举内的异常消息才允许回显；
        // 任何“恰好长得像错误码”的任意异常文本一律折叠为固定内部错误。
        if (isAllowlistedError(m)) {
            return m;
        }
        if (t instanceof SecurityException && m != null) {
            if (m.contains("not pinned host main pid")) {
                return "ERR_DENIED:host_main_pid";
            }
            if (m.contains("host token not registered")) {
                return "ERR_DENIED:host_token_missing";
            }
            if (m.contains("invalid host token")) {
                return "ERR_DENIED:host_token_invalid";
            }
            if (m.contains("host main process")) {
                return "ERR_DENIED:host_main_process";
            }
            return "ERR_DENIED:security";
        }
        return "ERR_INTERNAL:call";
    }

    /**
     * P5-REG-4：固定 (code → 允许字段集合) 白名单。
     *
     * <p>绝不允许“任意允许码 × 任意允许字段”的笛卡尔积：每个错误码只接受其
     * 真实产生点精确枚举过的字段名。未列出的组合一律折叠为
     * {@code ERR_INTERNAL:call}，动态拼接的索引（如 {@code neighborBssid[0]}）
     * 也绝不进入白名单。</p>
     */
    private static final java.util.Map<String, java.util.Set<String>> ERROR_ALLOWLIST =
            buildErrorAllowlist();

    private static java.util.Map<String, java.util.Set<String>> buildErrorAllowlist() {
        final java.util.Map<String, java.util.Set<String>> m = new java.util.HashMap<>();
        allow(m, "ERR_REQUIRED",
                "extras", "apk", "pkg", "apk_pfd", "split", "split_pfds", "path",
                "dispatch", "operation",
                "expect_apk_digest", "expect_apk_dev", "expect_apk_ino", "expect_apk_size",
                "expect_split_digest", "expect_split_dev", "expect_split_ino",
                "expect_split_size", "expect_split_digests", "expect_split_devs",
                "expect_split_inos", "expect_split_sizes");
        allow(m, "ERR_INVALID_TYPE",
                "split_pfds", "split_pfd", "apk_pfd",
                "expect_split_digests", "expect_split_devs",
                "expect_split_inos", "expect_split_sizes");
        allow(m, "ERR_INVALID_FIELD",
                "path", "pkg", "profile", "registryVersion", "generation", "slot",
                "baseLat", "baseLon", "baseAltM", "geoidUndulationM",
                "wifiSsid", "wifiBssid", "wifiFreqMhz", "wifiRssi", "neighborSsid",
                "mcc", "mnc", "tac", "ci", "pci", "earfcn", "rsrp",
                "speedMps", "bearingDeg", "baseAccuracyM", "faultMode");
        allow(m, "ERR_INVALID_LENGTH",
                "split_pfds", "expect_split_digests", "expect_split_devs",
                "expect_split_inos", "expect_split_sizes");
        allow(m, "ERR_INVALID_DIGEST", "apk", "apk_pfd", "expect_digest");
        allow(m, "ERR_INVALID_ENVELOPE",
                "expect_metadata", "expect_dev", "expect_ino", "expect_size");
        allow(m, "ERR_INVALID_FD", "apk", "split", "apk_pfd", "apk_pfd_access", "reuse");
        allow(m, "ERR_INVALID_PID", "pid");
        allow(m, "ERR_INVALID_ANCHOR",
                "anchorWallMs", "anchorElapsedNanos", "baseElapsedNanos");
        allow(m, "ERR_INVALID_BSSID", "wifiBssid");
        allow(m, "ERR_INVALID_SSID", "wifiSsid", "neighborSsid");
        allow(m, "ERR_STALE",
                "slot", "pkg", "apk", "dispatch", "reservation", "registryVersion");
        allow(m, "ERR_NOT_FOUND", "target");
        allow(m, "ERR_DENIED", "not_exported", "permission",
                "pid", "uid", "process", "pkg", "apk", "slot", "slotPid",
                "reservation", "bootstrap", "state", "security", "target", "authority",
                "host_main_pid", "host_main_process",
                "host_token_missing", "host_token_invalid");
        allow(m, "ERR_BUSY", "process", "provider_cycle", "provider_limit");
        allow(m, "ERR_AUTH", "slot");
        allow(m, "ERR_RECEIPT", "slot", "load", "appliedVersion", "probe");
        allow(m, "ERR_UNAVAILABLE", "control", "slot", "sha256", "engine", "cancellation", "provider");
        allow(m, "ERR_TIMEOUT", "load");
        allow(m, "ERR_INTERRUPTED", "load");
        allow(m, "ERR_NO_FREE_SLOT", "slot");
        allow(m, "ERR_PERSIST",
                "profile_seq_exhausted", "profile_seq_unreadable",
                "profile_seq_corrupt", "profile_seq_regress",
                "loc_profile_seq.dat", "loc_profile_seq_dir", "guest_install_times");
        allow(m, "ERR_UNKNOWN", "method");
        allow(m, "ERR_INTERNAL", "call", "load", "slot", "profile_push");
        allow(m, "ERR_BUDGET", "location");
        allow(m, "ERR_MISSING", "slot");
        allow(m, "ERR_UNEXPECTED_FIELD", "apk_pfd", "descriptor");
        allow(m, "ERR_CAPACITY", "diag");
        return java.util.Collections.unmodifiableMap(m);
    }

    private static void allow(java.util.Map<String, java.util.Set<String>> m,
                              String code, String... fields) {
        m.put(code, java.util.Collections.unmodifiableSet(
                new java.util.HashSet<>(java.util.Arrays.asList(fields))));
    }

    /** 单条消息必须精确等于 {@code <白名单码>:<该码允许的精确字段>}。 */
    private static boolean isAllowlistedError(String m) {
        if (m == null || m.isEmpty() || m.length() > 96) {
            return false;
        }
        final int c = m.indexOf(':');
        if (c <= 0 || c != m.lastIndexOf(':')) {
            return false;
        }
        final java.util.Set<String> fields = ERROR_ALLOWLIST.get(m.substring(0, c));
        return fields != null && fields.contains(m.substring(c + 1));
    }

    /** Keep the fixed legacy exception message through slot rollback. */
    private static final class SlotLoadFailure extends IllegalStateException {
        final Bundle reference = new Bundle();
        SlotLoadFailure(Bundle receipt) {
            super("ERR_RECEIPT:load");
            copyDiagnosticReference(receipt, reference);
        }
    }

    private static void putDiagnosticReference(Bundle out, String id, DiagStage stage) {
        out.putString("err_report_id", id);
        out.putString("err_stage", stage.name());
        out.putString("err_summary", stage.label + "失败");
    }

    private static void copyDiagnosticReference(Bundle source, Bundle target) {
        try {
            String id = source.getString("err_report_id", "");
            if (!java.util.UUID.fromString(id).toString().equals(id)) return;
            putDiagnosticReference(target, id, DiagStage.valueOf(source.getString("err_stage", "")));
        } catch (IllegalArgumentException ignored) {
            // A malformed slot response still produces the original fixed error code.
        }
    }

    /**
     * P5-REG-4：转发自槽位的 {@code error} 字段同样必须过白名单脱敏；槽位内部
     * 可能带着任意异常文本/堆栈，绝不允许原样进入 :hs 回执与上游解析器。
     */
    private static void sanitizeForwardedError(Bundle out) {
        if (out == null || !out.containsKey("error")) {
            return;
        }
        Object v = out.get("error");
        if (!(v instanceof String) || !isAllowlistedError((String) v)) {
            out.putString("error", "ERR_INTERNAL:slot");
        }
    }

    // ------------------------------------------------------------ 元数据查询

    private Bundle packageMeta(Bundle extras) throws Exception {
        Bundle out = new Bundle();
        String path = extras != null ? extras.getString("path") : null;
        String pkg = extras != null ? extras.getString("pkg") : null;

        PackageManager pm = getContext().getPackageManager();
        int flags = PackageManager.GET_ACTIVITIES
                | PackageManager.GET_SERVICES
                | PackageManager.GET_PROVIDERS
                | PackageManager.GET_RECEIVERS
                | PackageManager.GET_META_DATA
                | PackageManager.GET_PERMISSIONS;

        PackageInfo pi;
        com.elegy.container.debug.StagingValidator.Snapshot snap = null;
        try {
            if (path != null && !path.isEmpty()) {
                // P0-04：诊断元数据只认 StagingValidator 固定的只读 FD（O_NOFOLLOW + fstat），
                // PackageInfo 与 AXML 都在这一个 FD 上解析，绝不按外部路径重开。
                snap = com.elegy.container.debug.StagingValidator.validateSnapshot(getContext(),
                        path, extras.getString("sha256"));
                if (snap == null) {
                    throw new IllegalStateException("ERR_INVALID_FIELD:path");
                }
                pi = pm.getPackageArchiveInfo("/proc/self/fd/" + snap.pfd.getFd(), flags);
                if (pi == null) {
                    throw new IllegalStateException("ERR_INVALID_FIELD:path");
                }
            } else if (pkg != null) {
                pi = pm.getPackageInfo(pkg, flags);
            } else {
                throw new IllegalArgumentException("ERR_REQUIRED:path");
            }

            ApplicationInfo ai = pi.applicationInfo;
            out.putString("packageName", pi.packageName);
            out.putString("versionName", pi.versionName);
            out.putLong("versionCode", pi.getLongVersionCode());
            out.putInt("targetSdk", ai != null ? ai.targetSdkVersion : -1);
            out.putInt("minSdk", ai != null ? ai.minSdkVersion : -1);
            if (ai != null) {
                out.putString("sourceDir", ai.sourceDir);
                out.putString("publicSourceDir", ai.publicSourceDir);
                out.putStringArray("splitSourceDirs", ai.splitSourceDirs);
                out.putStringArray("splitPublicSourceDirs", ai.splitPublicSourceDirs);
                out.putString("nativeLibraryDir", ai.nativeLibraryDir);
                out.putString("dataDir", ai.dataDir);
                out.putString("className", ai.className);
                out.putInt("uid", ai.uid);
                out.putInt("flags", ai.flags);
                out.putString("processName", ai.processName);
            }
            String manifestJson = null;
            if (snap != null) {
                try {
                    manifestJson = com.elegy.container.manifest.BinaryManifest
                            .parseApkFd(snap.pfd).toJson();
                } catch (Throwable t) {
                    Log.w(TAG, "BINARY_MANIFEST parse failed: " + t);
                }
            }
            out.putString("manifestJson",
                    manifestJson != null ? manifestJson : buildManifestJson(pi));
            return out;
        } finally {
            if (snap != null) {
                snap.close();
            }
        }
    }

    /** 用 PackageInfo 组装结构化清单；intent-filter 细节由代理层的 BinaryManifest 解析。 */
    private String buildManifestJson(PackageInfo pi) {
        try {
            JSONObject root = new JSONObject();
            root.put("package", pi.packageName);
            root.put("versionCode", pi.getLongVersionCode());
            root.put("versionName", pi.versionName);

            JSONArray activities = new JSONArray();
            if (pi.activities != null) {
                for (ActivityInfo a : pi.activities) {
                    JSONObject o = new JSONObject();
                    o.put("name", a.name);
                    o.put("exported", a.exported);
                    o.put("process", a.processName);
                    o.put("launchMode", a.launchMode);
                    o.put("theme", a.theme);
                    activities.put(o);
                }
            }
            root.put("activities", activities);

            JSONArray services = new JSONArray();
            if (pi.services != null) {
                for (ServiceInfo s : pi.services) {
                    JSONObject o = new JSONObject();
                    o.put("name", s.name);
                    o.put("exported", s.exported);
                    o.put("process", s.processName);
                    services.put(o);
                }
            }
            root.put("services", services);

            JSONArray providers = new JSONArray();
            if (pi.providers != null) {
                for (ProviderInfo p : pi.providers) {
                    JSONObject o = new JSONObject();
                    o.put("name", p.name);
                    o.put("authority", p.authority);
                    o.put("exported", p.exported);
                    o.put("process", p.processName);
                    providers.put(o);
                }
            }
            root.put("providers", providers);

            JSONArray receivers = new JSONArray();
            if (pi.receivers != null) {
                for (ActivityInfo r : pi.receivers) {
                    JSONObject o = new JSONObject();
                    o.put("name", r.name);
                    o.put("exported", r.exported);
                    o.put("process", r.processName);
                    receivers.put(o);
                }
            }
            root.put("receivers", receivers);
            return root.toString();
        } catch (Throwable t) {
            Log.w(TAG, "buildManifestJson failed", t);
            return "{}";
        }
    }

    private String[] listPackages() {
        PackageManager pm = getContext().getPackageManager();
        java.util.List<android.content.pm.PackageInfo> list =
                pm.getInstalledPackages(0);
        java.util.ArrayList<String> out = new java.util.ArrayList<>();
        for (PackageInfo pi : list) {
            if (pi.applicationInfo != null
                    && (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) {
                out.add(pi.packageName);
            }
        }
        java.util.Collections.sort(out);
        return out.toArray(new String[0]);
    }

    // ------------------------------------------------------------ 其余接口

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("registry is read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("registry is read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("registry is read-only");
    }
}
