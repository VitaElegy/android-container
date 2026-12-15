package com.elegy.container.stub;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;

import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.elegy.container.core.RegistryProvider;
import com.elegy.container.core.GuestRestart;
import com.elegy.container.guest.GuestLoader;

import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 占坑 ContentProvider 基类：:hs 通过 call() 拉起 :pK 进程并完成控制通道握手。
 *
 * <p>P5-REG-2：本进程 onCreate 时先向 :hs 完成一次性能力握手（只保存
 * sha256(slotControlToken) 与 registryPid）。全部特权 call()（loadGuest /
 * launchGuest / 定位探针 / profile 推送）必须同时满足：
 * 调用 PID == 登记的 registryPid，且 extras 里的 {@code _c_slot_token} 的
 * SHA-256 与登记哈希一致。客体代码即使与本 Provider 同进程，也拿不到原始令牌，
 * 更不可能以 registryPid 发起 Binder 调用。</p>
 *
 * <p>P5-REG-3：绝不读 /proc/pid/cmdline，也绝不在 AMS 不可判定时 fail-open。</p>
 */
public class BaseStubProvider extends ContentProvider {

    public static final String M_HANDSHAKE = "handshake";
    /** :hs 在令牌缺失时要求槽位强制重新登记（进程可能存活但旧的 :hs 记录已回收）。 */
    public static final String M_REBOOTSTRAP_AUTH = "rebootstrapSlotAuth";
    /**
     * P5-REG-P1 热修：:hs 完成 M_HANDSHAKE 的 (pid, slot, gen, controlBinder) 绑定
     * 与 linkToDeath 后，令牌仍缺失时要求“从未装载任何客体”的干净槽位回连 :hs
     * 补做一次 bootstrapSlotAuth。已装载/已持有凭据的槽位一律拒绝。
     */
    public static final String M_HANDSHAKE_AUTH = "handshakeAuth";
    public static final String M_LOAD_GUEST = "loadGuest";
    public static final String M_LAUNCH_GUEST = "launchGuest";
    /** Phase 5：由专用 debug 活动经 :hs 显式触发，正常冒烟不调用。 */
    public static final String M_RUN_LOCATION_PROBE = "runLocationProbe";
    public static final String M_LOCATION_SNAPSHOT = "locationSnapshot";
    /** P5-PROXY-3：:hs 在 set/clear 返回前同步推送 profile 变更。 */
    public static final String M_REFRESH_VIRTUAL_CONFIG = "refreshVirtualConfig";
    public static final String M_REFRESH_LOCATION_PROFILE = "refreshLocationProfile";

    /** 进程级控制 Binder：:hs 用 linkToDeath 感知槽位进程死亡。 */
    private static final android.os.Binder sControl = new android.os.Binder();

    private static final java.util.concurrent.ExecutorService LOAD_WORKER =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "slot-apk-prepare"));

    private static final Binder LIVENESS = new Binder();

    private static final Object sAuthLock = new Object();
    private static final AtomicReference<byte[]> sSlotTokenHash = new AtomicReference<>();
    private static final AtomicBoolean sBootstrapping = new AtomicBoolean(false);
    private static volatile int sRegistryPid = -1;
    private static volatile boolean sBootstrapped;

    /** LOADING 槽位的推送若早于 GuestRuntime 创建，按最高版本暂存并在装载后应用。 */
    private static final Object sPendingPushLock = new Object();
    private static Bundle sPendingPushProfile;
    private static long sPendingPushVersion = -1L;
    private static boolean sPendingPushClear;

    /** 本次 loadGuest 预留身份：用于 LOADING 期间推送回执的 pid/slot/generation/pkg 对账。 */
    private static volatile int sLoadSlot = -1;
    private static volatile int sLoadGeneration = -1;
    private static volatile String sLoadPkg;

    @Override
    public boolean onCreate() {
        Log.i("Container", "STUB_PROVIDER_ONCREATE class=" + getClass().getName()
                + " process=" + Application.getProcessName()
                + " pid=" + Process.myPid() + " uid=" + Process.myUid());
        // 必须早于任何 call() 与客体装载：先拿到 :hs 下发的能力令牌哈希。
        bootstrapSlotAuth();
        return true;
    }

    // ------------------------------------------------------------ 槽位能力握手

    /**
     * 与 :hs 的一次性握手。:hs 只回 (slotTokenHash, registryPid)，原始令牌留在 :hs；
     * 本进程只保存哈希。失败不抛异常（保持 provider 可创建），特权 call() 会
     * fail-closed 拒绝，并在下一次调用时重试一次。
     */
    private void bootstrapSlotAuth() {
        bootstrapSlotAuth(false);
    }

    /**
     * @return 仅当<b>本次</b>握手真正成功换入新凭据时为 {@code true}。force=true 失败时
     *         既有凭据保持不变（继续透传），但本次调用必须如实返回 false。
     */
    private boolean bootstrapSlotAuth(boolean force) {
        if (sBootstrapped && !force) {
            return true;
        }
        if (!sBootstrapping.compareAndSet(false, true)) {
            // 幂等：已有一次握手在飞行时等待它收尾，绝不并发清空本地有效凭据。
            long deadline = System.currentTimeMillis() + 3000L;
            while (sBootstrapping.get() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(10L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return false;
        }
        boolean refreshed = false;
        try {
            // P5-REG P1：bootstrap 必须携带本槽位自己的控制 Binder：:hs 先对其实施
            // linkToDeath 成功后才签发凭据，凭据因此与一个可观测生死的活体进程绑定。
            Bundle req = new Bundle();
            req.putBinder(RegistryProvider.EXTRA_SLOT_CONTROL, sControl);
            Bundle out = RegistryProvider.callFromSlot(getContext(),
                    RegistryProvider.M_BOOTSTRAP_SLOT_AUTH, null, req);
            String hashHex = out != null
                    ? out.getString(RegistryProvider.EXTRA_SLOT_HASH) : null;
            int rpid = out != null
                    ? out.getInt(RegistryProvider.EXTRA_REGISTRY_PID, -1) : -1;
            if (hashHex == null || hashHex.length() != 64 || rpid <= 0) {
                throw new IllegalStateException("slot auth rejected");
            }
            byte[] hash = new byte[32];
            for (int i = 0; i < 32; i++) {
                hash[i] = (byte) Integer.parseInt(hashHex.substring(i * 2, i * 2 + 2), 16);
            }
            // 新凭据完整解析成功后才原子换入；force 失败时保留旧凭据继续透传。
            synchronized (sAuthLock) {
                sSlotTokenHash.set(hash);
                sRegistryPid = rpid;
                sBootstrapped = true;
            }
            refreshed = true;
            Log.i("Container", "STUB_SLOT_AUTH ok process=" + Application.getProcessName()
                    + " pid=" + Process.myPid() + " registryPid=" + rpid);
        } catch (Throwable t) {
            Log.e("Container", "STUB_SLOT_AUTH_FAIL process=" + Application.getProcessName()
                    + " pid=" + Process.myPid()
                    + " bootstrapped=" + sBootstrapped + " refreshed=false");
        } finally {
            sBootstrapping.set(false);
        }
        return refreshed;
    }

    /**
     * P5-REG-P1 热修：在 :hs 完成 M_HANDSHAKE 绑定后，为“冷启动早于槽位预留、
     * 首次 bootstrap 被拒”的干净槽位补一次授权握手。
     *
     * <p>只在 {@code GuestRuntime == null && !sBootstrapped} 时响应：一旦槽位装载过
     * 任何客体或已持有能力凭据，就绝不接受任何重初始化请求。真正的令牌签发仍由
     * :hs 的 {@code bootstrapSlotAuth} 校验 callingPid 与同一个已 linkToDeath 的
     * controlBinder 后完成，本方法只负责发起回连。</p>
     */
    private Bundle handshakeAuth() {
        Bundle out = new Bundle();
        out.putInt("pid", Process.myPid());
        out.putString("process", Application.getProcessName());
        final int caller = Binder.getCallingPid();
        final int callerUid = Binder.getCallingUid();
        if (caller == Process.myPid() || callerUid != Process.myUid()
                || com.elegy.container.guest.GuestRuntime.get() != null
                || sBootstrapped) {
            out.putBoolean("ok", false);
            out.putString("error", "ERR_DENIED:state");
            Log.w("Container", "STUB_HANDSHAKE_AUTH_REJECT pid=" + Process.myPid()
                    + " caller=" + caller
                    + " runtime=" + (com.elegy.container.guest.GuestRuntime.get() != null)
                    + " bootstrapped=" + sBootstrapped);
            return out;
        }
        // onCreate 的 bootstrap 可能与本次补登记并发；等待在飞握手收尾后重试，
        // 绝不在 sBootstrapping 未释放时伪造成功。
        for (int i = 0; i < 3 && !sBootstrapped
                && com.elegy.container.guest.GuestRuntime.get() == null; i++) {
            bootstrapSlotAuth(false);
            if (sBootstrapped) {
                break;
            }
            try {
                Thread.sleep(20L);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        out.putBoolean("ok", sBootstrapped);
        if (!sBootstrapped) {
            out.putString("error", "ERR_DENIED:bootstrap");
        }
        Log.i("Container", "STUB_HANDSHAKE_AUTH pid=" + Process.myPid()
                + " caller=" + caller + " ok=" + sBootstrapped);
        return out;
    }

    /**
     * 特权 call() 的唯一入口门禁：调用 PID 必须是登记的 :hs，UID 必须同 UID，
     * 且携带的原始令牌 SHA-256 必须与登记哈希完全一致。任何一项缺失都拒绝。
     */
    private void requireSlotAuth(Bundle extras) {
        if (!sBootstrapped) {
            bootstrapSlotAuth();
        }
        final int registryPid;
        final byte[] expected;
        synchronized (sAuthLock) {
            if (!sBootstrapped) {
                throw new SecurityException("slot privileged call denied: not bootstrapped");
            }
            registryPid = sRegistryPid;
            expected = sSlotTokenHash.get();
        }
        final int pid = Binder.getCallingPid();
        final int uid = Binder.getCallingUid();
        if (pid != registryPid) {
            throw new SecurityException("slot privileged call denied: caller pid=" + pid
                    + " expected=" + registryPid);
        }
        if (uid != Process.myUid()) {
            throw new SecurityException("slot privileged call denied: caller uid=" + uid);
        }
        String token = extras != null
                ? extras.getString(RegistryProvider.EXTRA_SLOT_TOKEN) : null;
        if (expected == null || token == null || token.isEmpty()) {
            throw new SecurityException("slot privileged call denied: missing slot token");
        }
        byte[] actual;
        try {
            actual = MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            throw new SecurityException("slot privileged call denied: sha256 unavailable", t);
        }
        if (!MessageDigest.isEqual(expected, actual)) {
            throw new SecurityException("slot privileged call denied: invalid slot token");
        }
    }

    /** 本 Provider 对应的槽位号（P0Provider -> 0）；无法判定返回 -1。 */
    private int mySlot() {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("P(\\d+)Provider$").matcher(getClass().getName());
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if (RegistryProvider.M_ACQUIRE_GUEST_PROVIDER.equals(method)) {
            return acquireGuestProvider(arg, extras);
        }
        Log.i("Container", "STUB_PROVIDER_CALL class=" + getClass().getName()
                + " method=" + method + " arg=" + arg);
        if (M_REBOOTSTRAP_AUTH.equals(method)) {
            // P5-REG P1：强制重登记同样是特权操作，必须先过 :hs PID + 令牌校验；
            // 绝不允许任何未鉴权调用把本进程推进“强制重建凭据”的路径。
            requireSlotAuth(extras);
            // P5-REG P1：回执必须是“本次刷新”的真实结果。失败时既有凭据保留用于
            // 继续透传，但绝不允许把旧 sBootstrapped=true 当成这次握手成功回传。
            final boolean refreshed = bootstrapSlotAuth(true);
            Bundle re = new Bundle();
            re.putBoolean("ok", refreshed);
            re.putInt("pid", Process.myPid());
            re.putString("process", Application.getProcessName());
            Log.i("Container", "STUB_REBOOTSTRAP_AUTH pid=" + Process.myPid()
                    + " refreshed=" + refreshed + " credentialRetained=" + sBootstrapped);
            return re;
        }
        if (M_HANDSHAKE_AUTH.equals(method)) {
            return handshakeAuth();
        }
        if (M_LOAD_GUEST.equals(method)) {
            return dispatchLoadGuest(extras);
        }
        if (M_LAUNCH_GUEST.equals(method)) {
            return dispatchLaunchGuest(extras);
        }
        if (M_RUN_LOCATION_PROBE.equals(method)) {
            requireSlotAuth(extras);
            return runGuestLocationProbe(cleanProbeExtras(extras), false);
        }
        if (M_LOCATION_SNAPSHOT.equals(method)) {
            requireSlotAuth(extras);
            return runGuestLocationProbe(cleanProbeExtras(extras), true);
        }
        if (M_REFRESH_VIRTUAL_CONFIG.equals(method)) {
            requireSlotAuth(extras);
            return applyConfigPush(extras);
        }
        if (M_REFRESH_LOCATION_PROFILE.equals(method)) {
            requireSlotAuth(extras);
            return applyProfilePush(extras);
        }
        Bundle out = new Bundle();
        out.putString("process", Application.getProcessName());
        out.putString("component", getClass().getName());
        out.putInt("pid", Process.myPid());
        out.putInt("uid", Process.myUid());
        out.putBinder("control", sControl);
        out.putBinder("liveness", LIVENESS);
        out.putBoolean("ok", M_HANDSHAKE.equals(method));
        out.putInt("slot", mySlot());
        return out;
    }

    private Bundle applyConfigPush(Bundle request) {
        var rt = com.elegy.container.guest.GuestRuntime.get();
        if (rt == null || rt.slot != mySlot() || rt.slot != request.getInt("slot", -1)
                || rt.generation != request.getInt("generation", -1)
                || Process.myPid() != request.getInt("pid", -1)
                || !rt.pkg.equals(request.getString("pkg"))
                || rt.contentDigest == null || !rt.contentDigest.equals(request.getString("digest"))) {
            return reject("ERR_STALE:slot");
        }
        long version = request.getLong("version", -1);
        if (version <= 0) return reject("ERR_INVALID_FIELD:configVersion");
        try {
            var config = new com.elegy.container.core.VirtualConfiguration(
                    version, request.getString("payload", ""));
            var receipt = rt.applyConfiguration(config);
            if (receipt == null) return reject("ERR_STALE:configVersion");
            Bundle result = new Bundle();
            result.putBoolean("ok", true);
            result.putInt("slot", rt.slot);
            result.putInt("generation", rt.generation);
            result.putInt("pid", Process.myPid());
            result.putString("pkg", rt.pkg);
            result.putLong("version", receipt.version());
            result.putString("model", receipt.model());
            Log.i("Container", "CONFIG_READBACK slot=" + rt.slot + " gen=" + rt.generation
                    + " version=" + receipt.version() + " model=" + receipt.model());
            return result;
        } catch (RuntimeException | LinkageError e) {
            Log.w("Container", "CONFIG_APPLY_FAILED", e);
            return reject("ERR_RECEIPT:configVersion");
        }
    }

    private Bundle acquireGuestProvider(String authority, Bundle extras) {
        java.util.List<Object> owned = new java.util.ArrayList<>();
        try {
            collectAllDescriptors(extras, owned);
            requireSlotAuth(extras);
            if (!owned.isEmpty()) return reject("ERR_DENIED:descriptor");
            redeemDispatch(extras, RegistryProvider.M_ACQUIRE_GUEST_PROVIDER);
            com.elegy.container.guest.GuestRuntime rt = com.elegy.container.guest.GuestRuntime.get();
            if (rt == null || rt.slot != mySlot() || rt.slot != extras.getInt("slot", -1)
                    || rt.generation != extras.getInt("generation", -1)
                    || !rt.pkg.equals(extras.getString("pkg"))
                    || !rt.ai.processName.equals(extras.getString("process"))
                    || rt.contentDigest == null || !rt.contentDigest.equals(extras.getString("contentDigest"))) {
                return reject("ERR_DENIED:reservation");
            }
            android.content.pm.ProviderInfo info = rt.declaredProvider(authority);
            if (info == null || !rt.ai.processName.equals(info.processName)) return reject("ERR_DENIED:authority");
            ContentProvider provider = rt.providerFor(authority);
            if (provider == null || !provider.getClass().getName().equals(info.name)) {
                return reject("ERR_UNAVAILABLE:provider");
            }
            android.os.IInterface transport = (android.os.IInterface) com.elegy.container.core.HiddenApi.call(
                    provider, null, "getIContentProvider", new Class<?>[0]);
            Bundle out = new Bundle();
            out.putBinder("provider", transport.asBinder());
            out.putParcelable("info", info);
            out.putBoolean("ok", true);
            return out;
        } catch (SecurityException e) {
            return reject("ERR_DENIED:provider");
        } catch (Exception e) {
            return reject("ERR_UNAVAILABLE:provider");
        } finally {
            closeAllDescriptors(owned);
        }
    }

    /**
     * P5-REG-3：验完 _c_slot_token 后，交给客体 ClassLoader 的 Bundle 必须是
     * 零凭据的干净副本：移除 _c_slot_token、host token 与全部 _c_* 控制键。
     */
    private static Bundle cleanProbeExtras(Bundle extras) {
        Bundle clean = new Bundle();
        if (extras != null) {
            clean.putAll(extras);
            for (String key : new java.util.ArrayList<>(clean.keySet())) {
                if (key == null || key.startsWith("_c_")
                        || RegistryProvider.EXTRA_HOST_TOKEN.equals(key)) {
                    clean.remove(key);
                }
            }
        }
        clean.remove(RegistryProvider.EXTRA_SLOT_TOKEN);
        return clean;
    }

    // ------------------------------------------------------------ profile 同步推送

    /**
     * :hs 在 set/clear 返回前同步推送；本方法在返回前完成状态切换，保证槽位已观测到。
     */
    private Bundle applyProfilePush(Bundle extras) {
        Bundle out = new Bundle();
        try {
            com.elegy.container.guest.GuestRuntime rt =
                    com.elegy.container.guest.GuestRuntime.get();
            String pkg = extras != null ? extras.getString("pkg") : null;
            Bundle pb = extras != null ? extras.getBundle("profile") : null;
            long registryVersion = extras != null
                    ? extras.getLong("registryVersion", 0L) : 0L;
            boolean clear = extras != null && extras.getBoolean("clear", pb == null);
            final int actualSlot = mySlot();
            final int actualGen = rt != null ? rt.generation : sLoadGeneration;
            final String actualPkg = rt != null ? rt.pkg : sLoadPkg;
            final int actualPid = Process.myPid();
            // P5-PROXY-2：回执必须原样带上本次触达的预留身份，供 :hs 精确比对。
            out.putInt("pid", actualPid);
            out.putInt("slot", actualSlot);
            out.putInt("generation", actualGen);
            out.putString("pkg", actualPkg);
            if (extras != null) {
                if (extras.containsKey("pid") && extras.getInt("pid", -1) != actualPid) {
                    out.putBoolean("ok", false);
                    out.putBoolean("applied", false);
                    out.putString("error", "ERR_INVALID_PID:pid");
                    return out;
                }
                if (extras.containsKey("slot") && extras.getInt("slot", -1) != actualSlot) {
                    out.putBoolean("ok", false);
                    out.putBoolean("applied", false);
                    out.putString("error", "ERR_INVALID_FIELD:slot");
                    return out;
                }
                if (extras.containsKey("generation") && actualGen > 0
                        && extras.getInt("generation", -1) != actualGen) {
                    out.putBoolean("ok", false);
                    out.putBoolean("applied", false);
                    out.putString("error", "ERR_INVALID_FIELD:generation");
                    return out;
                }
            }
            if (rt == null) {
                // LOADING 槽位尚无 GuestRuntime：只按最高 registryVersion 暂存。
                // 未真正写入 LocationProfileStore 前 applied 恒为 false，绝不伪报成功。
                long keptVersion;
                boolean keptActive;
                synchronized (sPendingPushLock) {
                    if (registryVersion < sPendingPushVersion) {
                        keptVersion = sPendingPushVersion;
                        keptActive = !sPendingPushClear;
                    } else {
                        sPendingPushProfile = pb;
                        sPendingPushVersion = registryVersion;
                        sPendingPushClear = clear;
                        keptVersion = registryVersion;
                        keptActive = !clear;
                    }
                }
                // P5-PROXY-2：无 runtime 时只有 pending，绝无 applied；
                // 回执里 appliedVersion 恒为 0，绝不把暂存版本伪标成已应用。
                out.putBoolean("ok", true);
                out.putBoolean("applied", false);
                out.putBoolean("changed", false);
                out.putBoolean("deferred", true);
                out.putLong("pendingVersion", keptVersion);
                out.putLong("appliedVersion", 0L);
                out.putBoolean("appliedActive", keptActive);
                out.putLong("registryVersion", keptVersion);
                out.putBoolean("teardownOk", false);
                return out;
            }
            if (pkg == null || !pkg.equals(rt.pkg)) {
                out.putBoolean("ok", false);
                out.putBoolean("applied", false);
                out.putString("error", "ERR_INVALID_FIELD:pkg");
                return out;
            }
            com.elegy.container.location.LocationProfileStore store =
                    com.elegy.container.location.LocationProfileStore.get(rt);
            // P5-PROXY-2：等待正在进行的监听器切换结束，再按真实水位回报。
            // applied/teardownOk 只在“全部 Listener 成功切换且版本追平”后为真。
            com.elegy.container.location.LocationProfileStore.ApplyReceipt receipt =
                    store.applyPushedVerified(pkg, pb, registryVersion, clear);
            com.elegy.container.location.LocationProfileStore.StateSnapshot snap =
                    store.snapshot();
            out.putBoolean("ok", true);
            out.putBoolean("applied", receipt.applied);
            out.putBoolean("changed", receipt.changed);
            out.putLong("appliedVersion", receipt.appliedVersion);
            out.putBoolean("appliedActive", receipt.appliedActive);
            out.putBoolean("teardownOk", receipt.teardownOk);
            out.putString("pkg", pkg);
            out.putLong("gen", snap.generation);
            out.putLong("registryVersion", snap.registryVersion);
        } catch (Throwable t) {
            Log.e("Container", "LOC_PROFILE_PUSH_APPLY_FAIL");
            out.putBoolean("ok", false);
            out.putBoolean("applied", false);
            out.putString("error", "ERR_INTERNAL:profile_push");
        }
        return out;
    }

    /**
     * 在槽位进程内通过客体自己的 ClassLoader 调起 LocationConsistencyProbe。
     *
     * <p>P5-REG：优先以槽位进程自己的 GuestRuntime 为唯一事实源，逐项核对
     * {@code (slot, processName, generation, pkg)}；缺项、错包、错代次或跨进程
     * 复用一律直接拒绝。调用方身份由 {@link #requireSlotAuth(Bundle)} 保证是 :hs。</p>
     */
    private Bundle runGuestLocationProbe(Bundle extras, boolean snapshot) {
        Bundle out = new Bundle();
        try {
            com.elegy.container.guest.GuestRuntime rt =
                    com.elegy.container.guest.GuestRuntime.get();
            if (rt == null || rt.cl == null || rt.appContext == null) {
                throw new IllegalStateException("guest runtime unavailable");
            }
            String reqPkg = extras != null ? extras.getString("pkg") : null;
            String reqProcess = extras != null ? extras.getString("process") : null;
            int reqSlot = extras != null ? extras.getInt("slot", Integer.MIN_VALUE)
                    : Integer.MIN_VALUE;
            int reqGen = extras != null ? extras.getInt("generation", Integer.MIN_VALUE)
                    : Integer.MIN_VALUE;
            String actualProcess = Application.getProcessName();
            if (reqPkg == null || reqProcess == null
                    || reqSlot == Integer.MIN_VALUE || reqGen == Integer.MIN_VALUE
                    || reqSlot != mySlot()
                    || !reqPkg.equals(rt.pkg)
                    || reqSlot != rt.slot
                    || reqGen != rt.generation
                    || !reqProcess.equals(actualProcess)) {
                Log.e("Container", "LOC_PROBE_REJECT snapshot=" + snapshot
                        + " reqPkg=" + reqPkg + "/" + rt.pkg
                        + " reqSlot=" + reqSlot + "/" + rt.slot + "/" + mySlot()
                        + " reqGen=" + reqGen + "/" + rt.generation
                        + " reqProcess=" + reqProcess + "/" + actualProcess
                        + " callerPid=" + Binder.getCallingPid());
                out.putBoolean("ok", false);
                out.putString("error", "probe binding mismatch");
                return out;
            }
            Class<?> cls = Class.forName("com.elegy.guestapp.LocationConsistencyProbe",
                    true, rt.cl);
            java.lang.reflect.Method method = cls.getMethod(
                    snapshot ? "snapshot" : "run",
                    android.content.Context.class, android.os.Bundle.class);
            // P5-PROBE-8：把已验证的 slot/generation 一并传给探针，供 LOC_SNAPSHOT
            // 输出完整绑定身份；同时保持 _c_* 控制键不进入客体。
            Bundle probeArgs = cleanProbeExtras(extras);
            probeArgs.putInt("slot", reqSlot);
            probeArgs.putInt("generation", reqGen);
            Object res = method.invoke(null, rt.appContext, probeArgs);
            if (res instanceof Bundle) {
                Bundle rb = (Bundle) res;
                out.putAll(rb);
                out.putInt("slot", reqSlot);
                out.putInt("generation", reqGen);
                // P5-REG P1：缺失 ok 绝不能默认成功；必须显式 containsKey + TRUE。
                boolean ok = rb.containsKey("ok") && Boolean.TRUE.equals(rb.get("ok"));
                out.putBoolean("ok", ok);
                if (!ok) {
                    out.putString("error", "ERR_RECEIPT:probe");
                }
            } else {
                out.putBoolean("ok", false);
                out.putString("error", "ERR_RECEIPT:probe");
            }
        } catch (Throwable t) {
            Log.e("Container", "LOC_PROBE_HOST_FAIL snapshot=" + snapshot, t);
            out.putBoolean("ok", false);
            out.putString("error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return out;
    }

    private static final int PENDING = 0;
    private static final int RUNNING = 1;
    private static final int CANCELLED = 2;

    /** 由客体自己的 Context 发起 startActivity，走真实的 Instrumentation 链路。 */
    private Bundle launchGuest(Bundle extras) {
        com.elegy.container.guest.GuestRuntime rt =
                com.elegy.container.guest.GuestRuntime.get();
        int reqSlot = extras != null ? extras.getInt("slot", -1) : -1;
        int reqGen = extras != null ? extras.getInt("generation", -1) : -1;
        int reqPid = extras != null ? extras.getInt("pid", -1) : -1;
        String reqDigest = extras != null ? extras.getString("contentDigest") : null;
        if (rt == null || reqSlot != rt.slot || reqSlot != mySlot()
                || reqGen != rt.generation
                || reqPid != Process.myPid() || reqDigest == null
                || !reqDigest.equals(rt.contentDigest)) {
            Log.e("Container", "LAUNCH_REJECT slot=" + reqSlot + "/" + (rt != null
                    ? rt.slot : -1) + " gen=" + reqGen + "/" + (rt != null
                    ? rt.generation : -1) + " pid=" + reqPid + "/" + Process.myPid()
                    + " digest=" + reqDigest);
            Bundle reject = new Bundle();
            reject.putBoolean("ok", false);
            reject.putString("error", "target binding mismatch");
            return reject;
        }
        if (extras.getBoolean(GuestRestart.PREPARE)) {
            android.content.pm.ActivityInfo launcher = rt.launcherActivity();
            Bundle prepared = new Bundle();
            if (launcher != null && rt.ai.processName.equals(
                    rt.rawProcess(new android.content.ComponentName(rt.pkg, launcher.name)))) {
                prepared.putString(GuestRestart.LAUNCHER, launcher.name);
                prepared.putBoolean("ok", true);
            }
            return prepared;
        }
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicReference<Throwable> err = new AtomicReference<>();
        final Handler handler = new Handler(Looper.getMainLooper());
        final AtomicInteger state = new AtomicInteger(PENDING);
        Runnable task = () -> {
            if (!state.compareAndSet(PENDING, RUNNING)) {
                latch.countDown();
                return;
            }
            try {
                com.elegy.container.guest.GuestRuntime runRt =
                        com.elegy.container.guest.GuestRuntime.get();
                if (runRt == null) {
                    throw new IllegalStateException("guest not loaded");
                }
                String targetCls = extras.getString("target_class");
                android.content.pm.ActivityInfo info = null;
                if (targetCls != null) {
                    if (runRt.pi.activities != null) {
                        for (android.content.pm.ActivityInfo a : runRt.pi.activities) {
                            if (targetCls.equals(a.name) && runRt.components.enabled(a.name)) {
                                info = a;
                                break;
                            }
                        }
                    }
                    if (info == null) {
                        throw new IllegalStateException("target class not declared/enabled: " + targetCls);
                    }
                } else {
                    info = runRt.launcherActivity();
                }
                android.content.Intent i = new android.content.Intent();
                if (info == null) throw new IllegalStateException("未找到可启动的 Activity");
                i.setClassName(runRt.pkg, info.name);
                String linkUri = extras.getString("link_uri");
                if (linkUri != null) {
                    i.setAction(android.content.Intent.ACTION_VIEW);
                    i.setData(android.net.Uri.parse(linkUri));
                    i.putExtra("_c_link_uri", linkUri);
                }
                String callerPkg = extras.getString("caller_pkg");
                if (callerPkg != null) i.putExtra("_c_link_caller", callerPkg);
                i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                Log.i("Container", "GUEST_START_ACTIVITY " + i);
                DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "START_ACTIVITY", info.name, true);
                runRt.appContext.startActivity(i);
                DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "START_ACTIVITY_OK", info.name, true);
            } catch (Throwable t) {
                Log.e("Container", "GUEST_START_ACTIVITY_FAIL", t);
                err.set(t);
            } finally {
                latch.countDown();
            }
        };
        handler.post(task);
        try {
            if (!latch.await(20, TimeUnit.SECONDS)) {
                if (state.compareAndSet(PENDING, CANCELLED)) {
                    handler.removeCallbacks(task);
                } else {
                    state.compareAndSet(RUNNING, CANCELLED);
                }
                Bundle out = new Bundle();
                out.putBoolean("ok", false);
                out.putString("error", "launch timeout");
                return out;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (state.compareAndSet(PENDING, CANCELLED)) {
                handler.removeCallbacks(task);
            } else {
                state.compareAndSet(RUNNING, CANCELLED);
            }
            Bundle out = new Bundle();
            out.putBoolean("ok", false);
            out.putString("error", "interrupted");
            return out;
        }
        Bundle out = new Bundle();
        out.putBoolean("ok", err.get() == null);
        if (err.get() != null) {
            out.putString("error", Log.getStackTraceString(err.get()));
            DiagRecorder.failure(getContext(), out, DiagStage.ACTIVITY_LAUNCH, err.get(), rt.pkg, reqSlot, reqGen);
        }
        return out;
    }

    /**
     * 已固定的只读快照：FD 可来自跨 Binder 收到的 PFD，也可由本进程按路径 O_NOFOLLOW 打开；
     * 摘要、dev/ino 全部来自这个打开着的 FD，装载结束前绝不关闭。
     */
    private static final class SnapshotPin {
        final String path;
        final String digest;
        final long dev;
        final long ino;
        final long size;
        java.io.FileDescriptor fd;
        final boolean closeFd;

        SnapshotPin(String path, String digest, long dev, long ino, long size,
                    java.io.FileDescriptor fd, boolean closeFd) {
            this.path = path;
            this.digest = digest;
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.fd = fd;
            this.closeFd = closeFd;
        }
    }

    private static SnapshotPin pinSnapshot(String path, android.os.ParcelFileDescriptor pfd,
                                           Bundle extras, String prefix,
                                           boolean requireComplete)
            throws Exception {
        if (path == null) {
            throw new IllegalArgumentException("snapshot path required");
        }
        java.io.File f = new java.io.File(path);
        java.io.File parent = f.getParentFile();
        String name = f.getName();
        if (parent == null || !"staged".equals(parent.getName())
                || !name.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("not a staged snapshot: " + path);
        }
        String expectDigest = null;
        long expectDev = -1;
        long expectIno = -1;
        long expectSize = -1;
        if (extras != null) {
            Object vd = extras.get(prefix + "_digest");
            if (vd instanceof String) {
                expectDigest = (String) vd;
            } else if (vd != null) {
                throw new IllegalArgumentException(prefix + "_digest must be String");
            }
            expectDev = optionalLong(extras, prefix + "_dev");
            expectIno = optionalLong(extras, prefix + "_ino");
            expectSize = optionalLong(extras, prefix + "_size");
        }
        if (requireComplete) {
            if (expectDigest == null || !expectDigest.matches("[0-9a-fA-F]{64}")
                    || expectDev < 0 || expectIno <= 0 || expectSize <= 0) {
                throw new IllegalArgumentException("complete snapshot metadata required: "
                        + path);
            }
        }
        java.io.FileDescriptor fd = null;
        boolean openedHere = false;
        try {
            if (pfd != null) {
                fd = pfd.getFileDescriptor();
            } else {
                fd = android.system.Os.open(path, android.system.OsConstants.O_RDONLY
                        | android.system.OsConstants.O_CLOEXEC
                        | android.system.OsConstants.O_NOFOLLOW, 0);
                openedHere = true;
            }
            android.system.StructStat st = android.system.Os.fstat(fd);
            if (!android.system.OsConstants.S_ISREG(st.st_mode)
                    || (st.st_mode & 07777) != 0400 || st.st_size <= 0) {
                throw new IllegalArgumentException("not exact-0400 regular snapshot: " + path);
            }
            // P5-REG-5：同一 FD 的完整校验必须包含 F_GETFL；拒绝任何写打开。
            requireReadOnlyOpenFlags(fd, path);
            if (requireComplete && expectSize != st.st_size) {
                throw new IllegalArgumentException("snapshot size " + st.st_size
                        + " != " + expectSize + " path=" + path);
            }
            if (expectDev >= 0 && expectDev != st.st_dev) {
                throw new IllegalArgumentException("snapshot dev " + st.st_dev
                        + " != " + expectDev + " path=" + path);
            }
            if (expectIno >= 0 && expectIno != st.st_ino) {
                throw new IllegalArgumentException("snapshot ino " + st.st_ino
                        + " != " + expectIno + " path=" + path);
            }
            android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[128 * 1024];
            int r;
            while ((r = android.system.Os.read(fd, buf, 0, buf.length)) > 0) {
                md.update(buf, 0, r);
            }
            String digest = hexSha(md.digest());
            if (!name.equals(digest)) {
                throw new IllegalArgumentException("snapshot digest != staged name: "
                        + name + " actual=" + digest);
            }
            if (expectDigest != null && !expectDigest.equalsIgnoreCase(digest)) {
                throw new IllegalArgumentException("snapshot digest " + digest
                        + " != " + expectDigest + " path=" + path);
            }
            android.system.Os.lseek(fd, 0, android.system.OsConstants.SEEK_SET);
            if (!com.elegy.container.core.StagedApkPath.matches(path, st)) {
                throw new IllegalArgumentException("snapshot path does not name the pinned APK");
            }
            return new SnapshotPin(path, digest, st.st_dev, st.st_ino, st.st_size,
                    fd, openedHere);
        } catch (Throwable t) {
            if (openedHere && fd != null) {
                try {
                    android.system.Os.close(fd);
                } catch (Throwable ignored) {
                }
            }
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new IllegalStateException(t);
        }
    }

    private static long optionalLong(Bundle b, String key) {
        Object v = b != null ? b.get(key) : null;
        if (v == null) {
            return -1L;
        }
        if (!(v instanceof Long) && !(v instanceof Integer)) {
            throw new IllegalArgumentException(key + " must be integer");
        }
        return ((Number) v).longValue();
    }

    private static void flushPendingProfilePush() {
        Bundle pb;
        long version;
        boolean clear;
        synchronized (sPendingPushLock) {
            if (sPendingPushVersion < 0L) {
                return;
            }
            pb = sPendingPushProfile;
            version = sPendingPushVersion;
            clear = sPendingPushClear;
        }
        try {
            com.elegy.container.guest.GuestRuntime rt =
                    com.elegy.container.guest.GuestRuntime.get();
            if (rt == null) {
                return;
            }
            com.elegy.container.location.LocationProfileStore store =
                    com.elegy.container.location.LocationProfileStore.get(rt);
            store.applyPushed(rt.pkg, pb, version, clear);
            // 只有实际应用/被更高版本覆盖后才清空这一版暂存，失败保留待重试。
            synchronized (sPendingPushLock) {
                if (sPendingPushVersion <= version) {
                    sPendingPushProfile = null;
                    sPendingPushVersion = -1L;
                    sPendingPushClear = false;
                }
            }
        } catch (Throwable t) {
            Log.w("Container", "STUB_PENDING_PUSH_APPLY_FAIL code=ERR_INTERNAL:profile_push");
        }
    }

    private static void closePin(SnapshotPin pin) {
        if (pin == null || pin.fd == null || !pin.closeFd) {
            return;
        }
        try {
            android.system.Os.close(pin.fd);
        } catch (Throwable ignored) {
        }
        pin.fd = null;
    }

    /** 装载结束后复核固定 FD，并确认发布给客体的路径仍指向同一快照。 */
    private static boolean pinStillSame(SnapshotPin pin) {
        if (pin == null || pin.fd == null) {
            return false;
        }
        try {
            android.system.StructStat now = android.system.Os.fstat(pin.fd);
            if (!android.system.OsConstants.S_ISREG(now.st_mode)
                    || (now.st_mode & 07777) != 0400
                    || now.st_dev != pin.dev || now.st_ino != pin.ino
                    || now.st_size != pin.size
                    || !com.elegy.container.core.StagedApkPath.matches(pin.path, now)) {
                Log.e("Container", "STUB_SNAPSHOT_CHANGED ino=" + now.st_ino
                        + " expect=" + pin.ino);
                return false;
            }
            // P5-REG-5：装载结束后的围栏同样复核 F_GETFL，绝不跳过。
            try {
                requireReadOnlyOpenFlags(pin.fd, pin.path);
            } catch (Throwable t) {
                Log.e("Container", "STUB_SNAPSHOT_FLAGS_FAIL path=" + pin.path);
                return false;
            }
            return true;
        } catch (Throwable t) {
            Log.e("Container", "STUB_SNAPSHOT_FSTAT_FAIL path=" + pin.path, t);
            return false;
        }
    }

    private static String hexSha(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    /** ensure 路径没有校验端 FD 时，由装载进程按 O_NOFOLLOW 自行固定快照 FD。 */
    private static java.util.List<android.os.ParcelFileDescriptor> openSnapshotPfds(
            String apk, String[] splits) {
        java.util.List<android.os.ParcelFileDescriptor> out = new java.util.ArrayList<>();
        try {
            out.add(openReadOnlyNoFollow(apk));
            if (splits != null) {
                for (String sp : splits) {
                    if (sp != null) {
                        out.add(openReadOnlyNoFollow(sp));
                    }
                }
            }
            return out;
        } catch (RuntimeException t) {
            // P5-REG-5：中途任一次打开失败都必须关闭已打开的描述符，绝不半泄漏。
            closeAllDescriptors(out);
            throw t;
        } catch (Error t) {
            closeAllDescriptors(out);
            throw t;
        }
    }

    private static android.os.ParcelFileDescriptor openReadOnlyNoFollow(String path) {
        java.io.FileDescriptor fd = null;
        try {
            fd = android.system.Os.open(path,
                    android.system.OsConstants.O_RDONLY
                            | android.system.OsConstants.O_CLOEXEC
                            | android.system.OsConstants.O_NOFOLLOW, 0);
            // P5-REG-5：dup() 失败时原始 FD 必须由本方法的 finally 关闭，
            // 绝不在异常路径上泄漏调用方刚打开的只读描述符。
            return android.os.ParcelFileDescriptor.dup(fd);
        } catch (Throwable t) {
            throw new IllegalStateException("open snapshot failed: " + path, t);
        } finally {
            if (fd != null) {
                try {
                    android.system.Os.close(fd);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 摘要只由固定的只读 FD（或本进程按路径 O_NOFOLLOW 打开的 FD）计算；
     * pins 收集这些 FD，供装载结束后复核 inode 未被替换。
     */
    private static String contentDigest(String apk, String[] splits,
                                        java.util.List<SnapshotPin> pins,
                                        java.util.List<android.os.ParcelFileDescriptor> pfds,
                                        Bundle extras) throws Exception {
        final boolean explicit = extras != null && extras.getBoolean("explicitLoad", false);
        final int splitCount = splits == null ? 0 : splits.length;
        if (explicit && pfds.size() != 1 + splitCount) {
            throw new IllegalArgumentException("pinned FD count " + pfds.size()
                    + " != base+split " + (1 + splitCount));
        }
        android.os.ParcelFileDescriptor basePfd = pfds.isEmpty() ? null : pfds.get(0);
        SnapshotPin base = pinSnapshot(apk, basePfd, extras, "expect_apk", explicit);
        pins.add(base);
        StringBuilder sb = new StringBuilder(base.digest);
        if (splits == null || splits.length == 0) {
            return sb.toString();
        }
        if (explicit) {
            for (int i = 0; i < splits.length; i++) {
                if (splits[i] == null || splits[i].isEmpty()) {
                    throw new IllegalArgumentException("split[" + i + "] path required");
                }
            }
        }
        if (splits.length == 1) {
            android.os.ParcelFileDescriptor spPfd =
                    pfds.size() > 1 ? pfds.get(1) : null;
            SnapshotPin pin = pinSnapshot(splits[0], spPfd, extras,
                    "expect_split", explicit);
            pins.add(pin);
            sb.append(':').append(pin.digest);
            return sb.toString();
        }
        String[] digests = explicit
                ? requiredStringArray(extras, "expect_split_digests", splits.length) : null;
        long[] devs = explicit
                ? requiredLongArray(extras, "expect_split_devs", splits.length) : null;
        long[] inos = explicit
                ? requiredLongArray(extras, "expect_split_inos", splits.length) : null;
        long[] sizes = explicit
                ? requiredLongArray(extras, "expect_split_sizes", splits.length) : null;
        for (int i = 0; i < splits.length; i++) {
            android.os.ParcelFileDescriptor spPfd =
                    (i + 1) < pfds.size() ? pfds.get(i + 1) : null;
            Bundle meta = new Bundle();
            if (explicit) {
                meta.putString("expect_split_digest", digests[i]);
                meta.putLong("expect_split_dev", devs[i]);
                meta.putLong("expect_split_ino", inos[i]);
                meta.putLong("expect_split_size", sizes[i]);
            }
            SnapshotPin pin = pinSnapshot(splits[i], spPfd, meta,
                    "expect_split", explicit);
            pins.add(pin);
            sb.append(':').append(pin.digest);
        }
        return sb.toString();
    }

    private static String[] requiredStringArray(Bundle b, String key, int len) {
        Object v = b != null ? b.get(key) : null;
        if (!(v instanceof String[])) {
            throw new IllegalArgumentException(key + " required");
        }
        String[] arr = (String[]) v;
        if (arr.length != len) {
            throw new IllegalArgumentException(key + " length mismatch");
        }
        return arr;
    }

    private static long[] requiredLongArray(Bundle b, String key, int len) {
        Object v = b != null ? b.get(key) : null;
        if (!(v instanceof long[])) {
            throw new IllegalArgumentException(key + " required");
        }
        long[] arr = (long[]) v;
        if (arr.length != len) {
            throw new IllegalArgumentException(key + " length mismatch");
        }
        return arr;
    }

    /**
     * 显式装载在 READY 快路径之前先做 FD 信封校验：数量、完整元数据、精确
     * 0400 与 size。真正的 SHA-256 在 contentDigest 中按同一 FD 复算。
     */
    private static void validateExplicitEnvelope(String apk, String[] splits,
                                                 java.util.List<android.os.ParcelFileDescriptor> pfds,
                                                 Bundle extras) throws Exception {
        int splitCount = splits == null ? 0 : splits.length;
        if (pfds.size() != 1 + splitCount) {
            throw new IllegalArgumentException("pinned FD count " + pfds.size()
                    + " != " + (1 + splitCount));
        }
        validateOneEnvelope(apk, pfds.get(0), extras, "expect_apk");
        // 无 split 的显式装载只需校验 base APK 信封；空数组不是协议要求。
        if (splitCount == 0) {
            return;
        }
        if (splitCount == 1) {
            if (splits[0] == null || splits[0].isEmpty()) {
                throw new IllegalArgumentException("split[0] path required");
            }
            validateOneEnvelope(splits[0], pfds.get(1), extras, "expect_split");
            return;
        }
        String[] digests = requiredStringArray(extras, "expect_split_digests", splitCount);
        long[] devs = requiredLongArray(extras, "expect_split_devs", splitCount);
        long[] inos = requiredLongArray(extras, "expect_split_inos", splitCount);
        long[] sizes = requiredLongArray(extras, "expect_split_sizes", splitCount);
        for (int i = 0; i < splitCount; i++) {
            if (splits[i] == null || splits[i].isEmpty()) {
                throw new IllegalArgumentException("split[" + i + "] path required");
            }
            validateOneEnvelope(splits[i], pfds.get(i + 1),
                    digests[i], devs[i], inos[i], sizes[i]);
        }
    }

    private static void validateOneEnvelope(String path,
                                             android.os.ParcelFileDescriptor pfd,
                                             Bundle extras, String prefix) throws Exception {
        if (pfd == null) {
            throw new IllegalArgumentException("pinned FD required: " + path);
        }
        Object d = extras != null ? extras.get(prefix + "_digest") : null;
        if (!(d instanceof String) || !((String) d).matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException(prefix + "_digest required");
        }
        long dev = optionalLong(extras, prefix + "_dev");
        long ino = optionalLong(extras, prefix + "_ino");
        long size = optionalLong(extras, prefix + "_size");
        validateOneEnvelope(path, pfd, (String) d, dev, ino, size);
    }

    /**
     * P5-REG-5：除 fstat 权限位与 (dev, ino, size) 之外，必须直接读取该 FD 的
     * 打开标志，拒绝 {@code O_WRONLY}/{@code O_RDWR}；fcntl 异常同样 fail-closed。
     * 任何入口（信封快检、装载复算、同代快速复用、装载后围栏）都复用这一个校验器。
     */
    private static void requireReadOnlyOpenFlags(java.io.FileDescriptor fd, String field)
            throws Exception {
        final int flags;
        try {
            flags = android.system.Os.fcntlInt(fd,
                    android.system.OsConstants.F_GETFL, 0);
        } catch (Throwable t) {
            throw new IllegalArgumentException("pinned FD flags unreadable: " + field);
        }
        if ((flags & android.system.OsConstants.O_ACCMODE)
                != android.system.OsConstants.O_RDONLY) {
            throw new IllegalArgumentException("pinned FD not O_RDONLY: " + field);
        }
    }

    private static void validateOneEnvelope(String path,
                                             android.os.ParcelFileDescriptor pfd,
                                             String digest, long dev, long ino, long size)
            throws Exception {
        if (pfd == null) {
            throw new IllegalArgumentException("pinned FD required: " + path);
        }
        if (digest == null || !digest.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("complete digest required: " + path);
        }
        if (dev < 0 || ino <= 0 || size <= 0) {
            throw new IllegalArgumentException("complete metadata required: " + path);
        }
        android.system.StructStat st = android.system.Os.fstat(pfd.getFileDescriptor());
        if (!android.system.OsConstants.S_ISREG(st.st_mode)
                || (st.st_mode & 07777) != 0400
                || st.st_size != size || st.st_dev != dev || st.st_ino != ino) {
            throw new IllegalArgumentException("pinned FD envelope mismatch: " + path);
        }
        // P5-REG-5：信封校验同样必须验证 F_GETFL，绝不只信 0400 权限位。
        requireReadOnlyOpenFlags(pfd.getFileDescriptor(), path);
    }

    private static Bundle reject(String error) {
        Log.e("Container", "STUB_LOAD_REJECT " + error);
        Bundle b = new Bundle();
        b.putBoolean("ok", false);
        b.putString("error", error);
        b.putInt("pid", Process.myPid());
        b.putString("process", Application.getProcessName());
        return b;
    }

    // ------------------------------------------------------------ FD 所有权

    /**
     * P5-REG-5：直接复用 {@link RegistryProvider#collectAllDescriptors} 的统一
     * 遍历器：显式工作栈、IdentityHashMap 去重、无深度上限；合法 null key 照常
     * 读取，单键/单元素读取异常彼此隔离，PFD 与 AssetFileDescriptor 全部进入 owned。
     */
    static void collectAllDescriptors(Bundle extras, java.util.List<Object> owned) {
        RegistryProvider.collectAllDescriptors(extras, owned);
    }

    /** 装载顺序：base，然后 split 数组；仅在没有数组时回退旧 split_pfd。 */
    private static java.util.List<android.os.ParcelFileDescriptor> orderedDescriptors(
            Bundle extras) {
        java.util.List<android.os.ParcelFileDescriptor> out = new java.util.ArrayList<>();
        Object base = extras != null ? extras.get("apk_pfd") : null;
        if (base instanceof android.os.ParcelFileDescriptor) {
            out.add((android.os.ParcelFileDescriptor) base);
        }
        Object raw = extras != null ? extras.get("split_pfds") : null;
        boolean array = false;
        if (raw instanceof android.os.Parcelable[]) {
            array = true;
            for (android.os.Parcelable pp : (android.os.Parcelable[]) raw) {
                if (pp instanceof android.os.ParcelFileDescriptor) {
                    out.add((android.os.ParcelFileDescriptor) pp);
                }
            }
        } else if (raw instanceof java.util.List) {
            array = true;
            for (Object o : (java.util.List<?>) raw) {
                if (o instanceof android.os.ParcelFileDescriptor) {
                    out.add((android.os.ParcelFileDescriptor) o);
                }
            }
        }
        if (!array) {
            Object legacy = extras != null ? extras.get("split_pfd") : null;
            if (legacy instanceof android.os.ParcelFileDescriptor) {
                out.add((android.os.ParcelFileDescriptor) legacy);
            }
        }
        return out;
    }

    /** 去重后逐个 close；PFD 与 AssetFileDescriptor 各自安全关闭。 */
    private static void closeAllDescriptors(java.util.List<?> owned) {
        if (owned == null) {
            return;
        }
        java.util.IdentityHashMap<Object, Boolean> seen =
                new java.util.IdentityHashMap<>();
        for (Object o : owned) {
            if (o == null || seen.put(o, Boolean.TRUE) != null) {
                continue;
            }
            try {
                if (o instanceof android.os.ParcelFileDescriptor) {
                    ((android.os.ParcelFileDescriptor) o).close();
                } else if (o instanceof android.content.res.AssetFileDescriptor) {
                    ((android.content.res.AssetFileDescriptor) o).close();
                }
            } catch (Throwable ignored) {
                // 单个描述符关闭失败不能阻止其余描述符被关闭。
            }
        }
    }

    // ------------------------------------------------------------ 派发入口

    /**
     * P5-REG-5 + P5-REG-3 的唯一装载入口：
     * <ol>
     *   <li>第一行收集全部描述符所有权（鉴权失败也必须关闭）；</li>
     *   <li>再验调用者身份；</li>
     *   <li>产生任何副作用之前向 :hs 原子核销一次性派发票据；</li>
     *   <li>最后才进入装载；所有权移交装载流程（其 finally 负责关闭）。</li>
     * </ol>
     */
    private Bundle dispatchLoadGuest(Bundle extras) {
        // P5-REG-5：FD 收集容器必须在最外层 try 之前建立，收集动作本身放进来，
        // 这样即使扫描中途抛异常，已收进容器的描述符也一定会被 finally 关闭。
        final java.util.List<Object> owned = new java.util.ArrayList<>();
        boolean transferred = false;
        try {
            collectAllDescriptors(extras, owned);
            final java.util.List<android.os.ParcelFileDescriptor> ordered =
                    orderedDescriptors(extras);
            requireSlotAuth(extras);
            redeemDispatch(extras, M_LOAD_GUEST);
            // 所有权移交 loadGuest：它保证 worker 接管与否都恰好关闭一次。
            transferred = true;
            return loadAuthenticatedGuest(extras, ordered, owned);
        } catch (SecurityException se) {
            Log.e("Container", "STUB_LOAD_DENIED");
            return reject("dispatch denied");
        } catch (Throwable t) {
            Log.e("Container", "STUB_LOAD_ENTRY_FAIL");
            return reject("ERR_INTERNAL:load");
        } finally {
            if (!transferred) {
                closeAllDescriptors(owned);
            }
        }
    }

    private Bundle loadAuthenticatedGuest(Bundle extras,
                                          java.util.List<android.os.ParcelFileDescriptor> ordered,
                                          java.util.List<Object> owned) {
        Bundle result = loadGuest(extras, ordered, owned);
        return DiagRecorder.failure(getContext(), result, DiagStage.APK_PARSE, null,
                extras.getString("pkg"), mySlot(), extras.getInt("generation", -1));
    }

    private Bundle dispatchLaunchGuest(Bundle extras) {
        // P5-REG-5：launch 不消费任何描述符，因此不转移所有权——无论成功失败都在
        // 本方法唯一的 finally 里关闭本进程收到的全部 FD，绝不留零路径泄漏。
        final java.util.List<Object> owned = new java.util.ArrayList<>();
        try {
            collectAllDescriptors(extras, owned);
            requireSlotAuth(extras);
            redeemDispatch(extras, M_LAUNCH_GUEST);
            return DiagRecorder.failure(getContext(), launchGuest(extras), DiagStage.ACTIVITY_LAUNCH,
                    null, null, mySlot(), extras.getInt("generation", -1));
        } catch (SecurityException se) {
            Log.e("Container", "STUB_LAUNCH_DENIED");
            Bundle out = new Bundle();
            out.putBoolean("ok", false);
            out.putString("error", "dispatch denied");
            return out;
        } finally {
            closeAllDescriptors(owned);
        }
    }

    /**
     * P5-REG-3：向 :hs 原子核销本批派发的一次性票据。:hs 在 sStateLock 内复核
     * 调用者预留仍是同一 slot/generation/活体 Binder/最新版本，预留失效则核销失败，
     * 本方法抛出 SecurityException——槽位绝不在未核销的情况下产生任何副作用。
     */
    private void redeemDispatch(Bundle extras, String op) {
        final String id = extras != null
                ? extras.getString(RegistryProvider.EXTRA_DISPATCH_ID) : null;
        if (id == null || id.isEmpty()) {
            throw new SecurityException("dispatch denied: missing dispatch ticket");
        }
        final int reqSlot = extras.getInt("slot", -1);
        final int reqGen = extras.getInt("generation", -1);
        Bundle req = new Bundle();
        req.putString(RegistryProvider.EXTRA_DISPATCH_ID, id);
        // P5-REG-3：票据强绑定 (operation, callerReservation, targetReservation,
        // targetDigest)。这里显式带上本次操作名与目标 slot/代次，:hs 在锁内逐项比对。
        req.putString("operation", op);
        req.putInt("slot", reqSlot);
        req.putInt("generation", reqGen);
        // 绝不携带可选的 Bundle PID：调用者身份只由 :hs 侧内核 Binder.getCallingPid()
        // 与 Binder.getCallingUid() 判定。
        Bundle out;
        try {
            out = RegistryProvider.callFromSlot(getContext(),
                    RegistryProvider.M_REDEEM_DISPATCH, null, req);
        } catch (Throwable t) {
            throw new SecurityException("dispatch denied: redeem unavailable", t);
        }
        if (out == null || !out.getBoolean("ok")) {
            throw new SecurityException("dispatch denied: ticket not redeemable");
        }
        // :hs 的回执是权威目标：必须与本注册请求的 slot/代次严格一致，绝不放行缺字段。
        if (out.getInt("slot", -1) != reqSlot
                || out.getInt("generation", -1) != reqGen) {
            throw new SecurityException("dispatch denied: target mismatch");
        }
        Log.i("Container", "STUB_DISPATCH_REDEEMED op=" + op
                + " slot=" + out.getInt("slot", -1)
                + " gen=" + out.getInt("generation", -1));
    }

    /**
     * P5-REG-5 + P5-REG-3 的装载入口。串行 worker 持有快照，GuestLoader 只把框架绑定发往主线程。
     *
     * <p>P5-REG-5/P0-04：本方法的<b>全部</b>路径——extras 读取、预留字段校验、
     * 陈旧 worker 早退、同代快速复用、worker 内新打开的 {@code usePfds}、post
     * 失败与超时取消——都收在同一个最外层 {@code try/finally} 里。FD 所有权只有
     * 两种终态：worker 接管（{@code workerOwns} 为真）时由 worker 的 finally 关闭
     * {@code owned} 与本进程新打开的 usePfds；否则由本方法的 finally 关闭。任何一条
     * 路径都不会泄漏描述符，也不会出现“关闭后仍被使用”。</p>
     */
    private Bundle loadGuest(final Bundle extras,
                             final java.util.List<android.os.ParcelFileDescriptor> ordered,
                             final java.util.List<Object> owned) {
        boolean workerOwns = false;
        try {
            if (extras == null) {
                return reject("extras required");
            }
            // FD 所有权从进入本方法起归槽位进程；装载顺序由 ordered（base + split
            // 数组）决定，所有权集合 owned 是它的超集。
            final java.util.List<android.os.ParcelFileDescriptor> pfds = ordered;
            final String apk = extras.getString("apk");
            final String pkg = extras.getString("pkg");
            final String[] splits = extras.getStringArray("splits");
            final boolean explicitLoad = extras.getBoolean("explicitLoad", false);
            final int slot = extras.getInt("slot", -1);
            final int generation = extras.getInt("generation", Integer.MIN_VALUE);
            final String process = extras.getString("process");
            // ---- P5-REG-2：预留字段 + generation + 固定 FD 期望元数据 全部先校验
            if (apk == null || apk.isEmpty() || pkg == null || pkg.isEmpty()) {
                return reject("apk/pkg required");
            }
            if (slot < 0 || slot != mySlot()) {
                return reject("slot mismatch: " + slot + " expected " + mySlot());
            }
            if (generation <= 0) {
                return reject("generation must be > 0: " + generation);
            }
            if (process == null || process.isEmpty()
                    || (!process.equals(pkg) && !process.startsWith(pkg + ":"))) {
                return reject("invalid reserved process: " + process);
            }
            // P5-PROXY-2：LOADING 期间的 profile 推送回执需要真实的预留身份。
            sLoadSlot = slot;
            sLoadGeneration = generation;
            sLoadPkg = pkg;
            final String expectDigest = extras.getString("contentDigest");
            final String restartProof = extras.getString(GuestRestart.PROOF);
            final String expectApkDigest = extras.getString("expect_apk_digest");
            final long expectDev = extras.getLong("expect_apk_dev", -1);
            final long expectIno = extras.getLong("expect_apk_ino", -1);
            if (expectDigest == null || expectDigest.isEmpty()) {
                return reject("reserved contentDigest required");
            }
            if (expectApkDigest == null || expectApkDigest.length() != 64
                    || expectDev <= 0 || expectIno <= 0) {
                return reject("expected snapshot metadata required");
            }
            if (explicitLoad) {
                // P5-REG-6：快路径之前也必须验证 base + 每个有序 split 的完整 FD 信封。
                try {
                    validateExplicitEnvelope(apk, splits, pfds, extras);
                } catch (Throwable t) {
                    return DiagRecorder.failure(getContext(), reject("explicit FD envelope rejected: " + t.getMessage()),
                            DiagStage.STAGING, t, pkg, slot, generation);
                }
            }
            com.elegy.container.guest.GuestRuntime current =
                    com.elegy.container.guest.GuestRuntime.get();
            if (current != null) {
                // 已提交过 (pkg, generation) 的槽位绝不允许换包，也绝不允许降代次。
                if (!current.pkg.equals(pkg)) {
                    return reject("slot already carries pkg=" + current.pkg + " req=" + pkg);
                }
                if (generation < current.generation) {
                    return reject("stale generation " + generation
                            + " < " + current.generation);
                }
                if (generation == current.generation) {
                    // 快路径只回放成功装载时缓存的摘要；缺缓存或与本次请求不符一律拒绝。
                    String cached = current.contentDigest;
                    if (cached == null) {
                        return reject("missing cached snapshot digest");
                    }
                    if (!cached.equals(expectDigest)) {
                        return reject("cached digest != requested digest");
                    }
                    // P5-REG-5：同代际快速复用同样必须复用完整 FD 校验器
                    // （0400 + F_GETFL & O_ACCMODE == O_RDONLY + (dev,ino,size) +
                    // 同 FD SHA-256），绝不只信缓存摘要、绝不跳过 F_GETFL。
                    final String actual;
                    final java.util.List<android.os.ParcelFileDescriptor> reopened =
                            new java.util.ArrayList<>();
                    final java.util.List<SnapshotPin> reusePins = new java.util.ArrayList<>();
                    try {
                        final java.util.List<android.os.ParcelFileDescriptor> use;
                        if (explicitLoad) {
                            use = pfds;
                        } else {
                            reopened.addAll(openSnapshotPfds(apk, splits));
                            use = reopened;
                        }
                        actual = contentDigest(apk, splits, reusePins, use, extras);
                        for (SnapshotPin pin : reusePins) {
                            if (!pinStillSame(pin)) {
                                throw new IllegalStateException(
                                        "snapshot replaced: " + pin.path);
                            }
                        }
                    } catch (Throwable t) {
                        // P5-REG-5：只回固定错误码，绝不回显路径/异常原文。
                        return DiagRecorder.failure(getContext(), reject("ERR_INVALID_FD:reuse"),
                                DiagStage.STAGING, t, pkg, slot, generation);
                    } finally {
                        for (SnapshotPin pin : reusePins) {
                            closePin(pin);
                        }
                        closeAllDescriptors(reopened);
                    }
                    if (!actual.equals(cached)) {
                        return reject("reused FD digest != cached digest");
                    }
                    Bundle exist = new Bundle();
                    exist.putBoolean("ok", true);
                    exist.putInt("pid", Process.myPid());
                    exist.putInt("slot", current.slot);
                    exist.putInt("generation", current.generation);
                    exist.putString("contentDigest", cached);
                    exist.putString("process", Application.getProcessName());
                    return exist;
                }
            }
            final AtomicReference<Bundle> ref = new AtomicReference<>();
            /*
             * 单一终态字段：0=PENDING，1=COMMITTED（worker 结果已定），2=TIMED_OUT。
             * 缓存提交与超时取消竞争同一把 stateLock：取消后绝不写缓存，
             * 已提交后也绝不再返回超时失败。
             */
            final Object stateLock = new Object();
            final int[] finish = {0};

            final AtomicInteger taskState = new AtomicInteger(PENDING);
            Runnable task = () -> {
                // PENDING 取消时调用方关闭 FD，只有 CAS 成功的 worker 能读取并关闭它们。
                if (!taskState.compareAndSet(PENDING, RUNNING)) return;
                final java.util.List<android.os.ParcelFileDescriptor> opened =
                        new java.util.ArrayList<>();
                final java.util.List<SnapshotPin> pins = new java.util.ArrayList<>();
                try {
                    com.elegy.container.guest.GuestRuntime pre =
                            com.elegy.container.guest.GuestRuntime.get();
                    if (pre != null && (!pre.pkg.equals(pkg)
                            || generation <= pre.generation)) {
                        Bundle stale = new Bundle();
                        stale.putBoolean("ok", false);
                        stale.putString("error",
                                "guest runtime replacement forbidden: current="
                                        + pre.pkg + "/" + pre.generation
                                        + " req=" + pkg + "/" + generation);
                        ref.set(stale);
                        synchronized (stateLock) {
                            if (finish[0] != 2) {
                                finish[0] = 1;
                            }
                            stateLock.notifyAll();
                        }
                        return;
                    }
                    DiagStage workerStage = DiagStage.STAGING;
                    java.util.List<android.os.ParcelFileDescriptor> usePfds = ordered;
                    try {
                        // ensure 路径无校验端 FD：由本进程 O_NOFOLLOW 固定，最终仍以 FD 装载。
                        if (usePfds.isEmpty()) {
                            opened.addAll(openSnapshotPfds(apk, splits));
                            usePfds = opened;
                        }
                        // 摘要由固定只读 FD（跨 Binder 收到或本进程 O_NOFOLLOW 打开）计算，
                        // FD 持有到 GuestLoader 装载结束。
                        final String digest = contentDigest(apk, splits, pins,
                                usePfds, extras);
                        if (!digest.equals(expectDigest)) {
                            throw new IllegalStateException(
                                    "reserved contentDigest mismatch: want="
                                            + expectDigest + " actual=" + digest);
                        }
                        final android.os.ParcelFileDescriptor basePfd =
                                usePfds.isEmpty() ? null : usePfds.get(0);
                        final android.os.ParcelFileDescriptor[] splitArr;
                        if (usePfds.size() > 1) {
                            splitArr = usePfds.subList(1, usePfds.size())
                                    .toArray(new android.os.ParcelFileDescriptor[0]);
                        } else {
                            splitArr = new android.os.ParcelFileDescriptor[0];
                        }
                        workerStage = DiagStage.APK_PARSE;
                        Bundle loaded = GuestLoader.load(getContext(), apk, pkg,
                                slot, splits, process, generation,
                                basePfd, splitArr, digest, extras, () -> taskState.get() == RUNNING);
                        boolean ok = loaded != null && loaded.getBoolean("ok");
                        if (ok) {
                            workerStage = DiagStage.PROXY_INSTALL;
                            flushPendingProfilePush();
                        }
                        if (ok) {
                            workerStage = DiagStage.STAGING;
                            for (SnapshotPin pin : pins) {
                                if (!pinStillSame(pin)) {
                                    ok = false;
                                    loaded.putBoolean("ok", false);
                                    loaded.putString("error",
                                            "snapshot replaced during load: " + pin.path);
                                    DiagRecorder.failure(getContext(), loaded, workerStage, null, pkg, slot, generation);
                                    break;
                                }
                            }
                        }
                        // P0-03：先把"最终回执"一次性构造并填齐（ok/contentDigest/
                        // generation/pid/process，以及 GuestLoader 回传的全部字段）。
                        // 此后绝不再做任何 putAll 或字段写入；构造/填充抛错就走 catch，
                        // 快路径缓存不会可见。
                        final Bundle finalResult;
                        if (ok) {
                            Bundle b = loaded != null ? new Bundle(loaded) : new Bundle();
                            b.putBoolean("ok", true);
                            b.putString("contentDigest", digest);
                            b.putInt("generation", generation);
                            b.putInt("pid", Process.myPid());
                            b.putString("process", Application.getProcessName());
                            finalResult = b;
                        } else {
                            Bundle b = loaded != null ? new Bundle(loaded) : new Bundle();
                            b.putBoolean("ok", false);
                            b.putInt("pid", Process.myPid());
                            b.putString("process", Application.getProcessName());
                            finalResult = b;
                        }
                        // P0-03：持同一把 stateLock 原子提交——同代快路径缓存、
                        // committedResult = finalResult、state = COMMITTED（finish[0]=1）、
                        // notifyAll()。持锁期间不构造、不填充任何 Bundle。
                        synchronized (stateLock) {
                            if (finish[0] == 2) {
                                // 已超时取消：后台装载即使稍后完成也绝不写快路径缓存。
                                ok = false;
                            } else {
                                if (ok) {
                                    // 只有本次 loadGuest 真正成功且未被取消才写快路径缓存。
                                    com.elegy.container.guest.GuestRuntime loadedRt =
                                            com.elegy.container.guest.GuestRuntime.get();
                                    if (loadedRt != null) {
                                        loadedRt.contentDigest = digest;
                                        loadedRt.restartProof = restartProof;
                                    }
                                }
                                ref.set(finalResult);
                                finish[0] = 1;
                            }
                            stateLock.notifyAll();
                        }
                    } catch (Throwable t) {
                        Log.e("Container", "STUB_LOAD_GUEST_ERROR", t);
                        // P0-03：失败回执同样在锁外填齐（含全部字段），锁内只做 COMMITTED。
                        Bundle b = new Bundle();
                        b.putBoolean("ok", false);
                        b.putString("error", Log.getStackTraceString(t));
                        DiagRecorder.failure(getContext(), b, workerStage, t, pkg, slot, generation);
                        b.putInt("pid", Process.myPid());
                        b.putString("process", Application.getProcessName());
                        synchronized (stateLock) {
                            if (finish[0] != 2) {
                                ref.set(b);
                                finish[0] = 1;
                            }
                            stateLock.notifyAll();
                        }
                    }
                } finally {
                    for (SnapshotPin pin : pins) {
                        closePin(pin);
                    }
                    // P5-REG-5：本进程为 ensure 路径新打开的 usePfds 必须单独关闭；
                    // 它们不在 owned 里（owned 只含跨 Binder 收到的描述符）。
                    closeAllDescriptors(opened);
                    // 跨 Binder 收到的 FD 副本由本进程关闭（装载已完成）。
                    closeAllDescriptors(owned);
                }
            };
            LOAD_WORKER.execute(task);
            workerOwns = true;

            boolean interrupted = false;
            boolean committed = false;
            Bundle committedResult = null;
            synchronized (stateLock) {
                long deadline = android.os.SystemClock.elapsedRealtime() + 120000L;
                while (finish[0] == 0) {
                    long left = deadline - android.os.SystemClock.elapsedRealtime();
                    if (left <= 0) {
                        break;
                    }
                    try {
                        stateLock.wait(Math.min(left, 1000L));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        interrupted = true;
                        break;
                    }
                }
                if (finish[0] == 1) {
                    // COMMITTED：直接取回 worker 提交的完整回执对象本身。
                    committed = true;
                    committedResult = ref.get();
                } else {
                    // finish[0] == 0：本次等待未拿到结果，置 TIMED_OUT 后再取消任务。
                    finish[0] = 2;
                }
            }
            if (committed) {
                // P0-03：提交后不再新建 Bundle、不 putAll、不写任何字段——
                // 直接返回提交时的那个对象，彻底消除"提交后抛错但缓存已可见"的窗口。
                return committedResult != null ? committedResult : Bundle.EMPTY;
            }
            boolean pendingCancelled = taskState.compareAndSet(PENDING, CANCELLED);
            if (pendingCancelled) {
                workerOwns = false;
            } else {
                taskState.compareAndSet(RUNNING, CANCELLED);
                new Thread(() -> {
                    try { Thread.sleep(300); } catch (InterruptedException ignored) { }
                    android.os.Process.killProcess(android.os.Process.myPid());
                }, "stub-slot-kill").start();
            }
            Bundle out = new Bundle();
            out.putBoolean("ok", false);
            out.putString("error", interrupted ? "interrupted" : "loadGuest timeout");
            return out;
        } finally {
            // P5-REG-5：唯一所有权出口。worker 已接管时由 worker 关闭，避免在装载
            // 线程仍读取 FD 时并发关闭。
            if (!workerOwns) {
                closeAllDescriptors(owned);
            }
        }
    }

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
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
