package com.elegy.container.location;

import android.app.Application;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import com.elegy.container.core.RegistryProvider;
import com.elegy.container.guest.GuestRuntime;

import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 槽位进程内的 profile 缓存。
 *
 * <p>装载时 :hs 会把该客体的 profile 作为 loadGuest 的附加 Bundle 下传，
 * 这里先直接采用，保证客体 Application.onCreate 里第一次取定位就已经同源；
 * 装载完成后才启动后台刷新。</p>
 *
 * <p>P5-PROXY-3：{@code (generation, profile, engine)} 被封装为单个不可变
 * {@link StateSnapshot}，用 volatile 原子发布；调用方一次读取即可同时拿到配套的
 * generation 与 engine，绝不会把旧 profile 配到新引擎上。</p>
 *
 * <p>刷新失败只保留上一次已知配置，绝不跨包回退。P5-REG-4：所有日志只输出脱敏
 * 结构元数据（pkg/enabled/gen/profileHash/faultMask/found），绝不打印基准经纬度、
 * 时间锚点、seed、基站 ID 或 Wi-Fi BSSID。</p>
 */
public final class LocationProfileStore {

    private static final String TAG = "Container";
    private static final long REFRESH_MS = 2000L;

    private static final Object sLock = new Object();
    private static LocationProfileStore sStore;

    /** 装载线程 -> 本次下发的 profile Bundle（BaseStubProvider 设置，GuestLoader 消费）。 */
    private static final ThreadLocal<Bundle> sPending = new ThreadLocal<>();
    private static final ThreadLocal<Long> sPendingVersion = new ThreadLocal<>();

    private static final ThreadPoolExecutor sRefreshExecutor = new ThreadPoolExecutor(
            0, 1, 2L, TimeUnit.SECONDS,
            new LinkedBlockingQueue<Runnable>(),
            r -> {
                Thread t = new Thread(r, "container-loc-profile");
                t.setDaemon(true);
                return t;
            });

    /**
     * 配置代次变化/启停回调；代理层据此原子地启停拦截，绝不保留旧快照。
     *
     * <p>P5-PROXY-2：回调必须如实报告“原生迁移 / 无线切换”是否完成：
     * 只有 {@link Ack#CONFIRMED} 才算完成；{@link Ack#FAILED} 或抛异常都视为失败，
     * {@code appliedVersion} 与 {@code teardownOk} 绝不推进。</p>
     *
     * <p>P5-PROXY-4：dispatch 可能先取得监听器引用、随后才移除该监听器。
     * 已退休监听器必须返回 {@link Ack#SKIPPED}：既不能冒充确认，也不能否决同一轮
     * 的其他有效监听器；角色确认必须来自当前代监听器。</p>
     */
    public interface Listener {
        /** P5-PROXY-2：位置原生桥角色（启动拦截/监听迁移）。 */
        String ROLE_LOCATION = "location";
        /** P5-PROXY-2：无线桥角色（phone + wifi 切换）。 */
        String ROLE_WIRELESS = "wireless";

        /** P5-PROXY-4：一次派发的明确结果；已退休跳过不得冒充确认。 */
        enum Ack {
            /** 当前代监听器确认该精确版本已全部迁移完成。 */
            CONFIRMED,
            /** 监听器已退休：不计入角色确认，也不否决其他有效监听器。 */
            SKIPPED,
            /** 当前代监听器明确失败。 */
            FAILED
        }

        /** 固定角色标签；启用态下两个必需角色缺一即视为未应用。 */
        String role();

        /**
         * @param active 目标生效状态
         * @param registryVersion 本次必须被确认的精确配置版本
         * @return 当前代确认、已退休跳过或明确失败
         */
        Ack onProfileChanged(boolean active, long registryVersion) throws Exception;
    }

    /** 不可变状态快照：generation / 生效 profile / 其配套引擎 三者严格同代。 */
    public static final class StateSnapshot {
        public final long generation;
        public final long registryVersion;
        public final VirtualLocationProfile profile;
        public final VirtualLocationEngine engine;

        StateSnapshot(long generation, long registryVersion,
                      VirtualLocationProfile profile, VirtualLocationEngine engine) {
            this.generation = generation;
            this.registryVersion = registryVersion;
            this.profile = profile;
            this.engine = engine;
        }

        public boolean isActive() {
            return profile != null && engine != null;
        }
    }

    /**
     * P5-PROXY-2：一次推送/清除的最终回执。三个版本严格分离：
     * {@code pendingVersion}（已受理）→ {@code publishedVersion}（快照已发布）→
     * {@code appliedVersion}（全部 Listener 成功切换完毕）。只有 appliedVersion
     * 追平请求版本时 {@code applied} 才为真，teardownOk 才可能为真。
     */
    public static final class ApplyReceipt {
        public final boolean changed;
        public final boolean applied;
        public final long appliedVersion;
        public final boolean appliedActive;
        public final boolean teardownOk;

        ApplyReceipt(boolean changed, boolean applied, long appliedVersion,
                     boolean appliedActive, boolean teardownOk) {
            this.changed = changed;
            this.applied = applied;
            this.appliedVersion = appliedVersion;
            this.appliedActive = appliedActive;
            this.teardownOk = teardownOk;
        }
    }

    private final GuestRuntime mRt;
    private final Object mEngineLock = new Object();
    private final AtomicBoolean mRefreshing = new AtomicBoolean(false);
    private final java.util.List<Listener> mListeners =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private volatile StateSnapshot mSnapshot = new StateSnapshot(0L, 0L, null, null);
    /** P5-PROXY-2：已受理 / 已发布 / 已应用的三个版本水位。 */
    private volatile long mPendingVersion;
    private volatile long mPublishedVersion;
    private volatile long mAppliedVersion;
    private volatile boolean mLastTeardownOk;
    /** 监听器切换的串行门：同版本并发推送必须 join，绝不能提前返回成功。 */
    private final Object mApplyLock = new Object();
    private boolean mApplying;
    private long mApplyingVersion;
    private volatile long mLastAttemptMs;
    private volatile boolean mClosed;

    private LocationProfileStore(GuestRuntime rt) {
        mRt = rt;
        mLastAttemptMs = SystemClock.elapsedRealtime();
        Bundle seed = sPending.get();
        sPending.remove();
        Long seedVersion = sPendingVersion.get();
        sPendingVersion.remove();
        long carriedVersion = seedVersion == null ? 0L : seedVersion;
        // P5-PROXY-2：seed 与后台 refresh()、显式 applyPush() 共用同一把 mApplyLock，
        // 串行完成“安装快照 + 派发监听器”，绝不与并发推送交错发布。
        synchronized (mApplyLock) {
            mApplying = true;
            mApplyingVersion = carriedVersion;
            boolean seedDispatchOk = false;
            try {
                if (seed != null) {
                    try {
                        VirtualLocationProfile p = VirtualLocationProfile.fromBundle(seed);
                        long version = Math.max(carriedVersion, p.registryVersion());
                        if (rt.pkg.equals(p.pkg())) {
                            if (installLocked(p, version)) {
                                Log.i(TAG, "LOC_PROFILE_SEED process="
                                        + Application.getProcessName()
                                        + " pkg=" + p.pkg() + " enabled=" + p.isEnabled()
                                        + " gen=" + generation()
                                        + " profileHash=" + p.profileHash12()
                                        + " faultMask=" + p.faultMask());
                                // P5-PROXY-2：正版本 seed（含 enabled=false）必须在两个
                                // 代理监听器都已安装并确认后才算 applied。
                                seedDispatchOk = dispatchLockedStrict(version > 0L);
                            }
                        } else {
                            Log.e(TAG, "LOC_PROFILE_SEED_REJECT pkg_mismatch=true");
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "LOC_PROFILE_SEED_FAIL code=ERR_INVALID_FIELD:profile");
                    }
                } else if (carriedVersion > 0L) {
                    // P5-PROXY-2：clear-only seed（profile Bundle 为 null）也必须把
                    // 版本号与 active=false 墓碑落入快照，绝不能因为“没有 profile”丢掉版本。
                    try {
                        if (installLocked(null, carriedVersion)) {
                            // P5-GATE-6：slot clear 回执必须显式携带真实 appliedActive。
                            Log.i(TAG, "LOC_PROFILE_SEED_CLEAR pkg=" + rt.pkg
                                    + " gen=" + generation()
                                    + " registryVersion=" + carriedVersion
                                    + " appliedActive=" + (mSnapshot.profile != null));
                            // P5-PROXY-2：clear seed 同样是正版本，必须两个代理共同确认。
                            seedDispatchOk = dispatchLockedStrict(carriedVersion > 0L);
                        }
                    } catch (Throwable t) {
                        Log.e(TAG, "LOC_PROFILE_SEED_CLEAR_FAIL code=ERR_INVALID_FIELD:profile");
                    }
                } else {
                    Log.i(TAG, "LOC_PROFILE_SEED none pkg=" + rt.pkg
                            + " process=" + Application.getProcessName());
                }
                // P5-PROXY-2：seed 只有在两个必需代理都安装并确认该精确版本后
                // 才算 applied；绝不因为“快照已写入”提前推进水位。
                long seeded = mSnapshot.registryVersion;
                if (seeded > 0L) {
                    mPendingVersion = Math.max(mPendingVersion, seeded);
                    mPublishedVersion = seeded;
                    if (seedDispatchOk && mSnapshot.registryVersion == seeded) {
                        mAppliedVersion = Math.max(mAppliedVersion, seeded);
                        Log.i(TAG, "LOC_PROFILE_SEED_APPLIED process="
                                + Application.getProcessName() + " pkg=" + rt.pkg
                                + " appliedVersion=" + mAppliedVersion);
                    } else {
                        Log.w(TAG, "LOC_PROFILE_SEED_NOT_APPLIED process="
                                + Application.getProcessName() + " pkg=" + rt.pkg
                                + " publishedVersion=" + seeded
                                + " appliedVersion=" + mAppliedVersion);
                    }
                }
            } finally {
                mApplying = false;
                mApplyingVersion = 0L;
                mApplyLock.notifyAll();
            }
        }
        // 启动阶段已由 seedPending 下发初始快照，避免在槽位进入 READY 前触发多余的 getLocationProfile 拉取。
        mLastAttemptMs = SystemClock.elapsedRealtime();
    }

    /** 由 BaseStubProvider 在调用 GuestLoader.load 之前设置。 */
    public static void seedPending(Bundle profile) {
        seedPending(profile, 0L);
    }

    public static void seedPending(Bundle profile, long registryVersion) {
        // 即使 profile 为 null 也要覆盖 ThreadLocal：同一线程连续装载不同客体时，
        // 绝不能让上一次的 seed 被下一次 load 误消费。
        sPending.set(profile);
        sPendingVersion.set(registryVersion);
    }

    public static LocationProfileStore get(GuestRuntime rt) {
        synchronized (sLock) {
            if (sStore == null || sStore.mRt != rt) {
                sStore = new LocationProfileStore(rt);
            }
            return sStore;
        }
    }

    public String pkg() {
        return mRt.pkg;
    }

    /** 一次读取即得到严格同代的 (generation, profile, engine)。 */
    public StateSnapshot snapshot() {
        if (!mClosed) {
            long now = SystemClock.elapsedRealtime();
            if (now - mLastAttemptMs >= REFRESH_MS) {
                mLastAttemptMs = now;
                triggerRefresh();
            }
        }
        return mSnapshot;
    }

    /** 单调递增的配置代次：启停或替换配置都会改变它。 */
    public long generation() {
        return mSnapshot.generation;
    }

    /** 当前已发布快照的 registryVersion（seed 也计入，不代表已 applied）。 */
    public long publishedVersion() {
        return mSnapshot.registryVersion;
    }

    /** 当前是否处于 enabled=true 的接管状态。 */
    public boolean isActive() {
        return mSnapshot.profile != null;
    }

    public void addListener(Listener l) {
        if (l != null) {
            mListeners.add(l);
        }
    }

    public void removeListener(Listener l) {
        mListeners.remove(l);
    }

    /** 当前生效配置；null 表示没有配置或 enabled=false（必须原生透传）。 */
    public VirtualLocationProfile profile() {
        snapshot();
        return mSnapshot.profile;
    }

    /**
     * 当前引擎；profile 未启用时返回 null。
     * 引擎与 generation 来自同一快照，绝不拿锁外的旧 profile 重建。
     */
    public VirtualLocationEngine engine() {
        return snapshot().engine;
    }

    public long nowNanos() {
        return SystemClock.elapsedRealtimeNanos();
    }

    /** 强制下一次访问重新拉取 :hs 配置。 */
    public void invalidate() {
        mLastAttemptMs = 0L;
    }

    public void close() {
        mClosed = true;
        // P5-PROXY-2：停止拦截同样必须与 push/refresh/seed 串行，绝不在切换中途
        // 发布“已停用”快照。
        synchronized (mApplyLock) {
            boolean changed;
            synchronized (mEngineLock) {
                StateSnapshot cur = mSnapshot;
                changed = cur.profile != null;
                if (changed) {
                    mSnapshot = new StateSnapshot(cur.generation + 1,
                            cur.registryVersion, null, null);
                }
            }
            if (changed) {
                dispatchLockedStrict();
            }
        }
    }

    /**
     * P5-PROXY-2：同步执行全部 Listener 切换，返回是否全部成功。
     * 只有全部成功才允许把 appliedVersion 推进到该版本；任何异常都保持
     * appliedVersion 不变，调用方必须回报 applied=false。
     */
    private boolean dispatchLockedStrict() {
        return dispatchLockedStrict(false);
    }

    /**
     * P5-PROXY-2：正版本（含 clear/enabled=false）必须由两个已安装监听器共同确认。
     *
     * @param requireBothRoles true 时即使 active=false 也要求 location 与 wireless
     *                         两个角色都确认；缺任一角色一律未应用。
     */
    private boolean dispatchLockedStrict(boolean requireBothRoles) {
        final boolean active = mSnapshot.profile != null;
        final long version = mSnapshot.registryVersion;
        boolean allOk = true;
        boolean locationOk = false;
        boolean wirelessOk = false;
        for (Listener l : mListeners) {
            final String role;
            try {
                role = l.role();
            } catch (Throwable t) {
                allOk = false;
                Log.w(TAG, "LOC_PROFILE_LISTENER_FAIL code=ERR_MIGRATE:listener"
                        + " role=<unknown> registryVersion=" + version);
                continue;
            }
            final Listener.Ack ack;
            try {
                // P5-PROXY-2：监听器必须显式确认“该精确版本”已迁移完成；
                // 返回失败与抛异常同等对待，绝不当成“已应用”。
                ack = l.onProfileChanged(active, version);
            } catch (Throwable t) {
                allOk = false;
                Log.w(TAG, "LOC_PROFILE_LISTENER_FAIL code=ERR_MIGRATE:listener"
                        + " role=" + safeRole(role) + " registryVersion=" + version);
                continue;
            }
            if (ack == Listener.Ack.SKIPPED) {
                // P5-PROXY-4：已退休监听器的回调不是确认也不是失败；角色水位
                // 保持不变，必须由当前代监听器重新确认该精确版本。
                Log.i(TAG, "LOC_PROFILE_LISTENER_STALE role=" + safeRole(role)
                        + " registryVersion=" + version);
                continue;
            }
            if (ack != Listener.Ack.CONFIRMED) {
                allOk = false;
                Log.w(TAG, "LOC_PROFILE_LISTENER_FAIL code=ERR_MIGRATE:listener"
                        + " role=" + safeRole(role) + " registryVersion=" + version);
                continue;
            }
            if (Listener.ROLE_LOCATION.equals(role)) {
                locationOk = true;
            } else if (Listener.ROLE_WIRELESS.equals(role)) {
                wirelessOk = true;
            }
        }
        if ((active || requireBothRoles) && (!locationOk || !wirelessOk)) {
            // P5-PROXY-2：启用态以及任何正版本 seed/push（含 clear）都必须由两个
            // 代理真实安装并确认该版本；缺任一角色一律视为失败，绝不推进
            // appliedVersion，也绝不因为“快照已写入”提前伪造 applied。
            allOk = false;
            Log.w(TAG, "LOC_PROFILE_REQUIRED_LISTENER_MISSING location=" + locationOk
                    + " wireless=" + wirelessOk + " active=" + active
                    + " requireBothRoles=" + requireBothRoles
                    + " registryVersion=" + version);
        }
        return allOk;
    }

    private static String safeRole(String role) {
        return Listener.ROLE_LOCATION.equals(role) || Listener.ROLE_WIRELESS.equals(role)
                ? role : "other";
    }

    // ------------------------------------------------------------ :hs 同步推送

    /**
     * P5-PROXY-3：由 :hs 在 set/clear 返回前同步推送，本进程在调用返回前完成状态切换，
     * 保证“清理/启用在返回前已被槽位观测到”。
     *
     * @param profileBundle null 表示清除；enabled=false 的 profile 同样等价于清除。
     * @return true 表示生效状态/代次发生变化，代理层已收到通知。
     */
    public boolean applyPushed(String pkg, Bundle profileBundle) {
        return applyPushed(pkg, profileBundle, 0L, profileBundle == null);
    }

    public boolean applyPushed(String pkg, Bundle profileBundle, long registryVersion,
                               boolean clear) {
        return applyPushedVerified(pkg, profileBundle, registryVersion, clear).changed;
    }

    /**
     * P5-PROXY-2：带完整回执的同步推送。
     *
     * <p>同一版本的并发/重复推送必须 join 正在进行的监听器切换（{@link #mApplyLock}），
     * 切换结束后再按真实水位回报，绝不跳过切换提前返回 {@code teardownOk=true}。
     * 只有全部注册 Listener 成功执行完毕，appliedVersion 才推进；否则 applied=false。</p>
     */
    public ApplyReceipt applyPushedVerified(String pkg, Bundle profileBundle,
                                            long registryVersion, boolean clear) {
        if (mRt.localProfileOnly) {
            throw new SecurityException("local-profile-only process rejects pushed profile");
        }
        if (pkg == null || !mRt.pkg.equals(pkg)) {
            throw new SecurityException("pushed profile pkg mismatch: got=" + pkg
                    + " want=" + mRt.pkg);
        }
        VirtualLocationProfile next = null;
        if (profileBundle != null) {
            VirtualLocationProfile p = VirtualLocationProfile.fromBundle(profileBundle);
            if (!mRt.pkg.equals(p.pkg())) {
                throw new IllegalArgumentException("pushed profile pkg mismatch: "
                        + p.pkg() + " != " + mRt.pkg);
            }
            registryVersion = Math.max(registryVersion, p.registryVersion());
            if (p.isEnabled()) {
                next = p;
            } else {
                clear = true;
            }
        }
        if (clear) {
            next = null;
        }
        return applySerialized(pkg, next, next == null, registryVersion);
    }

    /**
     * 串行化的一次切换：join 在飞的切换 → 安装快照 → 严格派发监听器 → 回报回执。
     */
    private ApplyReceipt applySerialized(String pkg, VirtualLocationProfile next,
                                         boolean clear, long registryVersion) {
        synchronized (mApplyLock) {
            long deadline = SystemClock.elapsedRealtime() + 5000L;
            while (mApplying) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0L) {
                    break;
                }
                try {
                    mApplyLock.wait(Math.min(left, 100L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (mApplying) {
                // 切换超时未收尾：绝不伪报成功，明确返回未应用。
                Log.w(TAG, "LOC_PROFILE_APPLY_BUSY pkg=" + pkg
                        + " version=" + registryVersion);
                return new ApplyReceipt(false, false, mAppliedVersion,
                        mSnapshot.profile != null, false);
            }
            mApplying = true;
            mApplyingVersion = registryVersion;
        }
        boolean changed = false;
        boolean listenersOk = true;
        boolean appliedNow = false;
        try {
            // 保持单调：迟到的 0 版本刷新绝不能把已受理的更高版本回退。
            mPendingVersion = Math.max(mPendingVersion, registryVersion);
            changed = installLocked(next, registryVersion);
            if (changed) {
                // P5-PROXY-2：正版本的启用/清理都必须两个代理共同确认。
                listenersOk = dispatchLockedStrict(registryVersion > 0L);
                appliedNow = listenersOk;
            } else if (registryVersion > 0L && mAppliedVersion < registryVersion) {
                // P5-PROXY-2 热修：收到的版本已经发布（例如 seed 刚 Install），但
                // appliedVersion 尚未追平。这不是 stale：必须真正派发完全部 Listener
                // 后再推进 appliedVersion，否则 READY 对账会误报 applied=false。
                StateSnapshot cur = mSnapshot;
                if (cur.registryVersion == registryVersion
                        && profileStateMatches(cur.profile, next)) {
                    listenersOk = dispatchLockedStrict(registryVersion > 0L);
                    // 派发期间版本可能被并发刷新推进：只在仍为请求版本时推进水位，
                    // 绝不把已应用的新版本回退标记成旧版本。
                    appliedNow = listenersOk && mSnapshot.registryVersion == registryVersion;
                    if (appliedNow) {
                        Log.i(TAG, "PROFILE_SEED_RECONCILE process="
                                + Application.getProcessName() + " pkg=" + pkg
                                + " registryVersion=" + registryVersion
                                + " appliedActive=" + (next != null));
                    }
                }
            }
            if (appliedNow && registryVersion > mAppliedVersion) {
                mAppliedVersion = registryVersion;
            }
        } finally {
            synchronized (mApplyLock) {
                mApplying = false;
                mApplyingVersion = 0L;
                mApplyLock.notifyAll();
            }
        }
        StateSnapshot snap = mSnapshot;
        boolean activeNow = snap.profile != null;
        boolean applied = registryVersion <= mAppliedVersion
                && snap.registryVersion == registryVersion
                && activeNow == (next != null);
        boolean teardownOk = clear && applied && !activeNow;
        mLastTeardownOk = applied && clear && !activeNow;
        Log.i(TAG, "LOC_PROFILE_PUSH process=" + Application.getProcessName()
                + " pkg=" + pkg + " found=" + (next != null)
                + " enabled=" + (next != null)
                + " gen=" + generation() + " registryVersion=" + registryVersion
                + " pendingVersion=" + mPendingVersion
                + " publishedVersion=" + snap.registryVersion
                + " appliedVersion=" + mAppliedVersion
                + " appliedActive=" + activeNow
                + " profileHash=" + (next != null ? next.profileHash12() : "none")
                + " faultMask=" + (next != null ? next.faultMask() : 0)
                + " changed=" + changed + " applied=" + applied
                + " teardownOk=" + teardownOk);
        return new ApplyReceipt(changed, applied, mAppliedVersion, activeNow, teardownOk);
    }

    /** 快照中的生效状态是否与本次要应用的状态一致（不算 registryVersion）。 */
    private static boolean profileStateMatches(VirtualLocationProfile current,
                                               VirtualLocationProfile next) {
        if (current == null || next == null) {
            return current == null && next == null;
        }
        return current.sameAs(next);
    }

    /**
     * P5-PROXY-2 热修：LocationBinderProxy / WirelessBinderProxy 已按当前 seed
     * 真实安装生效后，由装载线程在锁内原子推进 appliedVersion。
     *
     * <p>只有 expectedPublishedVersion 与当前已发布版本一致、且没有在飞切换时
     * 才推进；绝不因为“seed 已写入快照”就提前伪造 applied。同步更新
     * appliedActive 语义（由快照 profile 判定）与 lastTeardownOk = !active。</p>
     */
    public boolean markSeedApplied(long expectedPublishedVersion) {
        synchronized (mApplyLock) {
            long deadline = SystemClock.elapsedRealtime() + 5000L;
            while (mApplying) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0L) {
                    Log.w(TAG, "PROFILE_SEED_APPLY_BUSY pkg=" + mRt.pkg
                            + " version=" + expectedPublishedVersion);
                    return false;
                }
                try {
                    mApplyLock.wait(Math.min(left, 100L));
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            final StateSnapshot snap = mSnapshot;
            final long published = snap.registryVersion;
            if (published <= 0L) {
                // 没有下发任何 profile 的槽位：没有需要迁移的精确版本，appliedVersion=0
                // 即已应用（与 READY 对账的 version=0 / appliedActive=false 语义一致）。
                return mAppliedVersion == 0L;
            }
            if (expectedPublishedVersion <= 0L) {
                return false;
            }
            if (expectedPublishedVersion != published) {
                // 安装期间被并发推送推进：只按真实水位回报，绝不伪造。
                Log.w(TAG, "PROFILE_SEED_APPLY_REJECT pkg=" + mRt.pkg
                        + " expected=" + expectedPublishedVersion
                        + " published=" + published);
                return mAppliedVersion >= published;
            }
            if (mAppliedVersion >= published) {
                return true;
            }
            mPendingVersion = Math.max(mPendingVersion, published);
            // P5-PROXY-2：只有该精确版本的安装、无线切换与位置监听迁移全部成功，
            // 才推进 appliedVersion 与 teardownOk。监听器失败时保持未应用水位，
            // 由后续同步推送/刷新重试，绝不伪报 applied=true。
            final boolean listenersOk = dispatchLockedStrict(true);
            if (!listenersOk) {
                Log.w(TAG, "LOC_PROFILE_PUSH_APPLY_FAIL pkg=" + mRt.pkg
                        + " registryVersion=" + published
                        + " appliedVersion=" + mAppliedVersion);
                return false;
            }
            mAppliedVersion = published;
            final boolean active = mSnapshot.profile != null;
            mLastTeardownOk = !active;
            Log.i(TAG, "PROFILE_SEED_APPLIED process=" + Application.getProcessName()
                    + " pkg=" + mRt.pkg + " registryVersion=" + published
                    + " appliedActive=" + active + " teardownOk=" + (!active));
            return true;
        }
    }

    /**
     * 仅宿主自检进程（:locprobe）可用的本进程状态覆盖；不参与 :hs 台账，
     * 用于同进程 启用 -> 清理 -> 再启用 的生命周期自测。
     */
    public boolean applyLocalProfile(VirtualLocationProfile p) {
        if (!mRt.localProfileOnly) {
            throw new SecurityException("applyLocalProfile only for local-profile-only process");
        }
        if (p != null && !mRt.pkg.equals(p.pkg())) {
            throw new IllegalArgumentException("local profile pkg mismatch: " + p.pkg());
        }
        long version = mSnapshot.registryVersion + 1L;
        // P5-PROXY-2：本进程覆盖同样走同一把 mApplyLock 的串行发布。
        synchronized (mApplyLock) {
            boolean changed = installLocked(p, version);
            if (changed) {
                // P5-PROXY-2：本进程覆盖同样是正版本，必须两个代理共同确认。
                dispatchLockedStrict(true);
            }
            Log.i(TAG, "LOC_PROFILE_LOCAL pkg=" + mRt.pkg + " active=" + (p != null)
                    + " gen=" + generation() + " registryVersion=" + version);
            return changed;
        }
    }

    // ------------------------------------------------------------ 刷新

    private void triggerRefresh() {
        if (!mRefreshing.compareAndSet(false, true)) {
            return;
        }
        try {
            sRefreshExecutor.execute(this::refreshOnce);
        } catch (Throwable t) {
            mRefreshing.set(false);
            Log.w(TAG, "LOC_PROFILE_REFRESH_SUBMIT_FAIL " + t);
        }
    }

    private void refreshOnce() {
        try {
            if (mClosed) {
                return;
            }
            if (mRt.localProfileOnly) {
                // :locprobe 等宿主调试进程不参与 :hs 台账，只使用本进程状态。
                return;
            }
            Bundle in = new Bundle();
            in.putString("pkg", mRt.pkg);
            Bundle out = RegistryProvider.callFromSlot(mRt.appContext, RegistryProvider.M_GET_LOCATION_PROFILE, null, in);
            if (out == null || !out.getBoolean("ok")) {
                // 查询失败（:hs 忙/异常）时保留已下发的 seed，绝不以失败当“已清除”。
                Log.w(TAG, "LOC_PROFILE_REFRESH_UNAVAILABLE pkg=" + mRt.pkg);
                return;
            }
            VirtualLocationProfile next = null;
            long registryVersion = out.getLong("registryVersion", 0L);
            boolean found = out.getBoolean("found");
            if (found) {
                Bundle pb = out.getBundle("profile");
                if (pb != null) {
                    VirtualLocationProfile p = VirtualLocationProfile.fromBundle(pb);
                    if (!mRt.pkg.equals(p.pkg())) {
                        Log.e(TAG, "LOC_PROFILE_REFRESH_PKG_REJECT got=" + p.pkg()
                                + " want=" + mRt.pkg);
                        return;
                    }
                    registryVersion = Math.max(registryVersion, p.registryVersion());
                    if (p.isEnabled()) {
                        next = p;
                    }
                }
            }
            // P5-PROXY-2：后台刷新与显式 applyPush/seed 共用同一把 mApplyLock，
            // 串行完成安装与监听器派发；监听器失败时 appliedVersion 不推进。
            ApplyReceipt receipt = applySerialized(mRt.pkg, next, next == null,
                    registryVersion);
            Log.i(TAG, "LOC_PROFILE_REFRESH process=" + Application.getProcessName()
                    + " pkg=" + mRt.pkg + " found=" + found
                    + " enabled=" + (next != null)
                    + " gen=" + generation() + " registryVersion=" + registryVersion
                    + " profileHash=" + (next != null ? next.profileHash12() : "none")
                    + " faultMask=" + (next != null ? next.faultMask() : 0)
                    + " changed=" + receipt.changed + " applied=" + receipt.applied
                    + " appliedVersion=" + receipt.appliedVersion);
        } catch (Throwable t) {
            Log.w(TAG, "LOC_PROFILE_REFRESH_FAIL pkg=" + mRt.pkg
                    + " err=" + t.getClass().getSimpleName());
        } finally {
            mRefreshing.set(false);
        }
    }

    /** @return true 表示生效配置/启停状态发生变化，调用方必须通知代理层。 */
    private boolean installLocked(VirtualLocationProfile next, long registryVersion) {
        VirtualLocationProfile effective = next != null && next.isEnabled() ? next : null;
        synchronized (mEngineLock) {
            StateSnapshot cur = mSnapshot;
            // P5-PROXY-1：registryVersion 必须严格单调；等于当前版本的重复 seed/push/pull
            // 一律忽略，低于当前版本的迟到下发一律拒绝。
            if (registryVersion > 0L && registryVersion <= cur.registryVersion) {
                Log.w(TAG, "LOC_PROFILE_STALE process=" + Application.getProcessName()
                        + " pkg=" + mRt.pkg + " got=" + registryVersion
                        + " current=" + cur.registryVersion);
                return false;
            }
            long effectiveVersion = registryVersion > 0L
                    ? registryVersion : cur.registryVersion;
            if (effective == null && registryVersion <= 0L && cur.profile != null) {
                // 无版本的“未找到”不是墓碑，不能用它清掉已 seed 的有效配置。
                return false;
            }
            if (effective == null) {
                if (cur.profile == null && effectiveVersion == cur.registryVersion) {
                    return false;
                }
                Log.i(TAG, "LOC_PROFILE_DISABLED process=" + Application.getProcessName()
                        + " pkg=" + mRt.pkg + " gen=" + (cur.generation + 1)
                        + " registryVersion=" + effectiveVersion);
                mSnapshot = new StateSnapshot(cur.generation + 1, effectiveVersion,
                        null, null);
                return true;
            }
            if (cur.profile != null && cur.profile.sameAs(effective)
                    && effectiveVersion == cur.registryVersion) {
                return false;
            }
            // 锁内一次性构造 (gen, profile, engine)，volatile 单次发布：
            // 读者不可能看到“新 profile + 旧引擎”或“旧代次 + 新引擎”。
            VirtualLocationEngine engine = cur.profile != null
                    && cur.profile.sameAs(effective) && cur.engine != null
                    ? cur.engine : new VirtualLocationEngine(effective);
            VirtualLocationProfile published = effective.withRegistryVersion(effectiveVersion);
            if (published != effective) {
                engine = new VirtualLocationEngine(published);
            }
            mSnapshot = new StateSnapshot(cur.generation + 1, effectiveVersion,
                    published, engine);
            Log.i(TAG, "LOC_PROFILE_ACTIVE process=" + Application.getProcessName()
                    + " pkg=" + mRt.pkg + " gen=" + mSnapshot.generation
                    + " registryVersion=" + mSnapshot.registryVersion
                    + " profileHash=" + published.profileHash12()
                    + " faultMask=" + published.faultMask());
            return true;
        }
    }
}
