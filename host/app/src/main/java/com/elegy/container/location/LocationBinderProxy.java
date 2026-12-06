package com.elegy.container.location;

import com.elegy.container.diag.DiagRecorder;

import android.content.Context;
import android.location.Criteria;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationRequest;
import android.location.provider.ProviderProperties;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.proxy.BinderProxies;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ILocationManager 的 API 31–36 适配代理。
 *
 * <p>disabled（无 profile 或 enabled=false）时所有方法原样透传；
 * enabled 时才接管：getLastLocation / getCurrentLocation / 监听注册 /
 * GNSS 状态与 NMEA 回调 / provider 查询。</p>
 *
 * <p>P5-PROXY：注册状态用单一状态机
 * {@code NATIVE_REGISTERING -> NATIVE_ACTIVE <-> SYNTH_ACTIVE -> UNREGISTERING -> REMOVED}
 * 统一管理，注册/注销/启停迁移串行化：原生注册仍在飞行中时若发生启用或注销，
 * 待原生注册返回后立即补发原生注销，杜绝孤儿原生监听或复活。</p>
 *
 * <p>位置监听按 {@code (binderKey, provider)} 建键，同一 Binder 同时监听 gps 与
 * network 互不覆盖；{@code unregisterLocationListener(cb)} 移除该 binderKey 下全部
 * provider 注册。解析并遵守 {@code LocationRequest.maxUpdates/durationMillis}。</p>
 */
public final class LocationBinderProxy {

    private static final String TAG = "Container";
    private static final String IFACE = "android.location.ILocationManager";
    private static final String DESCRIPTOR = "android.location.ILocationManager";

    private static final long PUSH_INTERVAL_MS = 1000L;
    private static final long CURRENT_DELAY_MS = 250L;
    /** P5-PROXY P1：每次 IRemoteCallback 完成追踪的绝对退休时限。 */
    private static final long CALLBACK_RETIRE_MS = 5000L;

    /**
     * 只负责完成回执超时退休的守护线程池：与定位推送线程池生命周期解耦，
     * 推送池停掉后仍能精确退休挂起的 IRemoteCallback。
     */
    private static final ScheduledThreadPoolExecutor sRetireExecutor =
            new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "container-loc-retire");
                t.setDaemon(true);
                return t;
            });

    static {
        sRetireExecutor.setRemoveOnCancelPolicy(true);
    }

    /** P5-PROXY P1：同进程 :locprobe 读取最近一次注册退休的原因/交付次数。 */
    private static volatile String sLastRegisterRetire = "none";
    private static final AtomicLong sRegisterRetireSeq = new AtomicLong();
    /** P5-PROBE-9：每条注册的唯一 regId 与按 regId 索引的退休回执。 */
    private static final AtomicLong sRegSeq = new AtomicLong();
    private static volatile long sLastRegisteredRegId = -1L;
    private static final java.util.Map<Long, String> sRetireReceipts =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<Long, String>() {
                        @Override
                        protected boolean removeEldestEntry(
                                java.util.Map.Entry<Long, String> e) {
                            return size() > 64;
                        }
                    });

    /**
     * P5-PROBE-8：调用作用域句柄。代理在发起调用的同一线程记录本次调用创建的
     * regId / (reqId, generation)，探针调用返回后立刻取走；绝不读进程全局“last”。
     */
    private static final ThreadLocal<Long> sCallRegId = new ThreadLocal<>();
    private static final ThreadLocal<long[]> sCallCurrentHandle = new ThreadLocal<>();

    /** 取走本线程最近一次 requestLocationUpdates 的 regId；无则 -1。 */
    public static long takeCallRegId() {
        Long v = sCallRegId.get();
        sCallRegId.remove();
        return v == null ? -1L : v;
    }

    /** 取走本线程最近一次 getCurrentLocation 的 {reqId, generation}；无则 null。 */
    public static long[] takeCallCurrentHandle() {
        long[] v = sCallCurrentHandle.get();
        sCallCurrentHandle.remove();
        return v;
    }

    /** P5-PROBE-8：一次 current 调用的精确回执，按 (reqId, generation) 类型化索引。 */
    public static final class CurrentReceipt {
        public final long reqId;
        public final long generation;
        public final String provider;
        public final boolean cancelled;
        public final String cancelCause;
        public final boolean delivered;
        public final boolean nonNull;

        CurrentReceipt(long reqId, long generation, String provider,
                       boolean cancelled, String cancelCause,
                       boolean delivered, boolean nonNull) {
            this.reqId = reqId;
            this.generation = generation;
            this.provider = provider == null ? "none" : provider;
            this.cancelled = cancelled;
            this.cancelCause = cancelCause == null ? "none" : cancelCause;
            this.delivered = delivered;
            this.nonNull = nonNull;
        }
    }

    /**
     * P5-PROBE-8：回执表的不可变双键。reqId 由进程唯一序号分配，generation 是
     * 受理该请求时的 profile 代际；同代或跨 handler 的回执都不可能互相覆盖。
     */
    public static final class ReqKey {
        public final long reqId;
        public final long generation;

        public ReqKey(long reqId, long generation) {
            this.reqId = reqId;
            this.generation = generation;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof ReqKey)) {
                return false;
            }
            ReqKey k = (ReqKey) o;
            return reqId == k.reqId && generation == k.generation;
        }

        @Override
        public int hashCode() {
            return 31 * Long.hashCode(reqId) + Long.hashCode(generation);
        }

        @Override
        public String toString() {
            return "ReqKey{" + reqId + "," + generation + "}";
        }
    }

    /** P5-PROBE-8：进程全局请求序号；跨 handler/重复安装也绝不从 1 重新计数。 */
    private static final AtomicLong sRequestSeq = new AtomicLong();

    /** 容量有界、按 (reqId, generation) 双键精确索引；绝不按单一 reqId 覆盖。 */
    private static final java.util.Map<ReqKey, CurrentReceipt> sCurrentReceipts =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<ReqKey, CurrentReceipt>() {
                        @Override
                        protected boolean removeEldestEntry(
                                java.util.Map.Entry<ReqKey, CurrentReceipt> e) {
                            return size() > 128;
                        }
                    });

    /**
     * P5-PROBE-8：按本次调用精确的 (reqId, generation) 取回执；不匹配或无记录返回
     * null。绝不再读取进程全局“最后一次”回执。
     */
    public static CurrentReceipt receiptFor(long reqId, long generation) {
        if (reqId <= 0L || generation < 0L) {
            return null;
        }
        synchronized (sCurrentReceipts) {
            return sCurrentReceipts.get(new ReqKey(reqId, generation));
        }
    }

    private static void publishCurrentReceipt(CurrentReceipt r) {
        if (r == null) {
            return;
        }
        synchronized (sCurrentReceipts) {
            sCurrentReceipts.put(new ReqKey(r.reqId, r.generation), r);
        }
    }

    /** P5-PROXY P1：同进程 :locprobe 读取最近一次注册退休的原因/交付次数。 */
    public static String lastRegisterRetireSummary() {
        return sLastRegisterRetire;
    }

    /** 单调递增的退休序号：探针据此断言“本次注册”的退休原因，绝不读到旧回执。 */
    public static long registerRetireSeq() {
        return sRegisterRetireSeq.get();
    }

    /** P5-PROBE-9：最近一次成功登记的注册 id（探针按它查询自己的退休回执）。 */
    public static long lastRegisteredRegId() {
        return sLastRegisteredRegId;
    }

    /** P5-PROBE-9：按 regId 精确取退休回执；未退休返回 null。 */
    public static String retireReceiptFor(long regId) {
        if (regId <= 0L) {
            return null;
        }
        return sRetireReceipts.get(regId);
    }

    private LocationBinderProxy() {
    }

    public static void install(GuestRuntime rt) throws Exception {
        LocationProfileStore store = LocationProfileStore.get(rt);
        Class<?> binderCls = Class.forName("android.os.IBinder");
        Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "location");
        if (binder == null) {
            throw new IllegalStateException("location service null");
        }
        Class<?> stub = Class.forName(IFACE + "$Stub");
        Object base = stub.getMethod("asInterface", binderCls).invoke(null, binder);
        Class<?> iface = Class.forName(IFACE);
        LocHandler handler = new LocHandler(rt, base, store);
        Object proxy = Proxy.newProxyInstance(iface.getClassLoader(),
                new Class<?>[]{iface}, handler);
        Object wrapped = BinderProxies.wrapBinder(binder, proxy, DESCRIPTOR);
        // P5-PROXY-2：LocationManager 必须在任何 ServiceManager.sCache 写入之前
        // 解析并快照 mService。否则冷上下文会在缓存发布后才创建 LocationManager，
        // 其构造器会把本次包装器（后续可能校验失败并被回滚）捕获为 mService。
        final ManagerPatch managerPatch = prepareManagerPatch(rt, proxy);
        if (managerPatch == null) {
            throw new IllegalStateException("location manager unavailable");
        }
        // P5-PROXY-2：ServiceManager 缓存与已实例化 LocationManager.mService 是
        // 两条独立的 guest 调用路径。二者必须全部发布并读回复核成功，才允许
        // 注册 listener 或确认版本；只在一条路径上命中不能证明代理已生效。
        final java.util.Map<String, Object> cache = serviceCacheMap();
        final boolean hadCache = cache != null && cache.containsKey("location");
        final Object cacheOriginal = cache != null ? cache.get("location") : null;
        final boolean cachePublished = cache != null
                && replaceServiceCache(cache, "location", wrapped);
        final boolean managerPatched = cachePublished && managerPatch.publish();
        if (!cachePublished || !managerPatched) {
            // 任一字段发布/回读失败：同时撤销缓存与 Manager 字段，整体失败，
            // 绝不注册 listener。
            managerPatch.rollback();
            restoreServiceCache(cache, "location", hadCache, cacheOriginal, wrapped);
            throw new IllegalStateException("location proxy not published"
                    + " cache=" + cachePublished + " manager=" + managerPatched);
        }
        store.addListener(new LocationProfileStore.Listener() {
            @Override
            public String role() {
                return LocationProfileStore.Listener.ROLE_LOCATION;
            }

            @Override
            public LocationProfileStore.Listener.Ack onProfileChanged(boolean active,
                                                                      long registryVersion) {
                return handler.onProfileChanged(active, registryVersion)
                        ? LocationProfileStore.Listener.Ack.CONFIRMED
                        : LocationProfileStore.Listener.Ack.FAILED;
            }
        });
        final boolean applied = handler.syncState();
        GuestRuntime.log("PROXY_LOCATION installed base=" + base.getClass().getName()
                + " active=" + store.isActive()
                + " publishedCache=" + cachePublished
                + " publishedManager=" + managerPatched
                + " applied=" + applied);
    }

    @SuppressWarnings("unchecked")
    private static java.util.Map<String, Object> serviceCacheMap() {
        try {
            Object cache = HiddenApi.getStaticField("android.os.ServiceManager", "sCache");
            if (cache instanceof Map) {
                return (Map<String, Object>) cache;
            }
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("LOCATION", false, DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_LOCATION_CACHE_FAIL " + t);
        }
        Log.w(TAG, "PROXY_LOCATION_CACHE_FAIL map unavailable");
        return null;
    }

    /**
     * P5-PROXY-2：发布 ServiceManager 缓存并读回复核。
     *
     * @return true 仅当 sCache 可写且 getService 读回的正是本次包装器
     */
    private static boolean replaceServiceCache(java.util.Map<String, Object> cache,
                                               String name, Object wrapped) {
        if (cache == null) {
            return false;
        }
        try {
            cache.put(name, wrapped);
            Object readBack = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                    new Class<?>[]{String.class}, name);
            if (readBack != wrapped) {
                Log.w(TAG, "PROXY_LOCATION_CACHE_FAIL readback mismatch");
                return false;
            }
            return true;
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("LOCATION", false, DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_LOCATION_CACHE_FAIL " + t);
            return false;
        }
    }

    /**
     * P5-PROXY-2：只撤销本次尝试实际写入且当前仍为本次包装器的缓存条目。
     * 若条目已被其它路径替换，绝不覆盖别人的值。
     */
    private static void restoreServiceCache(java.util.Map<String, Object> cache, String name,
                                            boolean had, Object original, Object written) {
        if (cache == null || written == null) {
            return;
        }
        try {
            if (cache.get(name) == written) {
                if (had) {
                    cache.put(name, original);
                } else {
                    cache.remove(name);
                }
            }
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("LOCATION", false, DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_LOCATION_CACHE_ROLLBACK_FAIL " + t);
        }
    }

    /** 一次 LocationManager.mService 写入的精确回滚身份。 */
    private static final class ManagerPatch {
        final Object manager;
        final java.lang.reflect.Field field;
        final Object original;
        final Object written;
        boolean patched;

        ManagerPatch(Object manager, java.lang.reflect.Field field,
                     Object original, Object written) {
            this.manager = manager;
            this.field = field;
            this.original = original;
            this.written = written;
        }

        /** 只回滚仍持有本次代理的字段；已被替换时不覆盖新值。 */
        void rollback() {
            try {
                // 即使 patched 尚未置位，也按身份复核：写入抛异常时字段可能已改变。
                if (field.get(manager) == written) {
                    field.set(manager, original);
                }
            } catch (Throwable t) {
                DiagRecorder.recordProxyStatus("LOCATION", false, DiagRecorder.describe(t));
                Log.w(TAG, "PROXY_LOCATION_MANAGER_ROLLBACK_FAIL " + t);
            } finally {
                patched = false;
            }
        }

        /**
         * 发布 mService 并读回复核；失败时立即按身份回滚本次字段。
         *
         * @return true 仅当字段可写且读回的正是本次代理
         */
        boolean publish() {
            patched = true;
            try {
                field.set(manager, written);
                if (field.get(manager) != written) {
                    rollback();
                    Log.w(TAG, "PROXY_LOCATION_MANAGER_PATCH_FAIL readback mismatch");
                    return false;
                }
            } catch (Throwable t) {
                // 写入后读回抛异常同样必须撤销，绝不把半发布留给安装失败路径。
                rollback();
                Log.w(TAG, "PROXY_LOCATION_MANAGER_PATCH_FAIL " + t);
                return false;
            }
            GuestRuntime.log("PROXY_LOCATION manager patched");
            return true;
        }
    }

    /**
     * P5-PROXY-2：在发布 ServiceManager 缓存之前解析已实例化的 LocationManager
     * 并快照其原始 mService，但绝不写入。调用方随后统一发布缓存与 Manager 字段，
     * 任一校验失败时由 {@link ManagerPatch#rollback()} 恢复原始字段。
     *
     * @return 已快照待发布的补丁；Manager/字段不可用返回 null
     */
    private static ManagerPatch prepareManagerPatch(GuestRuntime rt, Object proxy) {
        try {
            Object lm = rt.appContext.getSystemService(Context.LOCATION_SERVICE);
            if (lm == null) {
                Log.w(TAG, "PROXY_LOCATION_MANAGER_PATCH_FAIL manager unavailable");
                return null;
            }
            java.lang.reflect.Field f = findField(lm.getClass(), "mService");
            if (f == null) {
                Log.w(TAG, "PROXY_LOCATION_MANAGER_PATCH_FAIL field unavailable");
                return null;
            }
            f.setAccessible(true);
            return new ManagerPatch(lm, f, f.get(lm), proxy);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("LOCATION", false, DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_LOCATION_MANAGER_PATCH_FAIL " + t);
            return null;
        }
    }

    private static java.lang.reflect.Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /** 注册键：binder 身份 + 回调类型 + provider。 */
    private static final class Key {
        final Object binder;
        final String kind;
        final String provider;

        Key(Object binder, String kind, String provider) {
            this.binder = binder;
            this.kind = kind;
            this.provider = provider == null ? "" : provider;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Key)) {
                return false;
            }
            Key k = (Key) o;
            boolean sameBinder = binder == k.binder
                    || (binder != null && binder.equals(k.binder));
            return sameBinder && kind.equals(k.kind) && provider.equals(k.provider);
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(binder) * 31
                    + kind.hashCode() * 7 + provider.hashCode();
        }
    }

    private static final int NATIVE_REGISTERING = 0;
    private static final int NATIVE_ACTIVE = 1;
    private static final int SYNTH_ACTIVE = 2;
    private static final int UNREGISTERING = 3;
    private static final int REMOVED = 4;

    /**
     * 单注册状态对象：原生注册参数、合成推送参数、限额与定时任务全部挂在这里，
     * 注销/换代时只操作这一个对象，绝不跨代误减。
     */
    private static final class Reg {
        final Key key;
        final String kind;
        final String provider;
        final Object cb;
        final Method regMethod;
        final Object[] regArgs;
        final long maxUpdates;
        final long durationMs;

        /**
         * P5-PROXY-5：该 callback Binder 唯一的围栏锁（由 LocHandler.fenceFor 按
         * binder 身份共享）。注册发布、同 key 替换、代际变更、周期派发、显式注销与
         * 启停迁移全部串行在同一把锁上——同键新注册与被顶掉的旧注册因此共享同一
         * 把锁，替换过程不会与旧注册的 tick/过期交错。
         */
        final Object fence;
        /** P5-PROBE-9：注册级唯一 id，退休回执按它索引，绝不读进程全局最后一条。 */
        final long regId = sRegSeq.incrementAndGet();
        int state = REMOVED;
        long gen;
        long delivered;
        long samples;
        long startedMs;
        final long deadlineElapsedMs;
        long remainingUpdates;
        boolean announced;
        boolean unregisterRequested;
        ScheduledFuture<?> timeout;
        /** P5-PROXY-6：该 (binderKey, provider) 专属的原生转发目标。 */
        NativeTarget nativeListener;
        /** P5-PROXY-6：当前“在系统侧生效”的转发器；回调入口据此拒收旧转发器。 */
        NativeTarget activeForwarder;
        Object[] nativeArgs;

        Reg(Key key, String kind, String provider, Object cb,
            Method regMethod, Object[] regArgs, long maxUpdates, long durationMs,
            Object fence) {
            this.key = key;
            this.kind = kind;
            this.provider = provider;
            this.cb = cb;
            this.regMethod = regMethod;
            this.regArgs = regArgs;
            this.maxUpdates = maxUpdates;
            this.durationMs = durationMs;
            this.remainingUpdates = maxUpdates > 0L ? maxUpdates : Long.MAX_VALUE;
            this.fence = fence;
            long now = android.os.SystemClock.elapsedRealtime();
            long byDuration = durationMs > 0L && durationMs < Long.MAX_VALUE / 2
                    ? safeAdd(now, durationMs) : Long.MAX_VALUE;
            // P5-PROXY-7：API 31 起 LocationRequest 携带绝对到期时间（elapsedRealtime）。
            // 首次注册时反射读取，并与 durationMillis 推出的时刻取较早者，统一作为
            // 退休/重建 LocationRequest 的有效绝对截止时间。
            long byExpireAt = Long.MAX_VALUE;
            Object request = LocHandler.findLocationRequest(regArgs);
            if (request instanceof LocationRequest) {
                try {
                    Method m = LocationRequest.class.getMethod("getExpireAt");
                    Object v = m.invoke(request);
                    if (v instanceof Long) {
                        long expireAt = (Long) v;
                        // P5-PROXY-7：API 31 的 getExpireAt()==0 表示“立即到期”，
                        // 必须纳入 min(expireAt, now+durationMillis) 并立即判为过期；
                        // 旧实现要求 >0，把 0 静默丢弃成无限期请求。
                        if (expireAt >= 0L && expireAt < Long.MAX_VALUE) {
                            byExpireAt = expireAt;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            this.deadlineElapsedMs = Math.min(byDuration, byExpireAt);
        }

        private static long safeAdd(long a, long b) {
            try {
                return Math.addExact(a, b);
            } catch (ArithmeticException e) {
                return Long.MAX_VALUE;
            }
        }
    }

        // -------------------------------------------------------- 原生转发监听器

        /**
         * P5-PROXY-2/5：每次原生注册独享的转发目标。系统侧只持有该对象自己的
         * Binder；detach 前必须按对象身份确认它仍属于待注销的那条注册。
         */
        private interface NativeTarget {
            IBinder asBinder();

            Object iface();

            boolean ownedBy(Reg reg);
        }

        /**
         * P5-PROXY-6/7：每条逻辑 {@code (binderKey, provider)} 原生注册独有的
         * {@code ILocationListener} 转发 Binder。系统只看到这个对象；替换/注销
         * 某一个 provider 时只注销它自己的转发器，绝不连带误杀同 Binder 的兄弟。
         *
         * <p>因为 {@code android.location.ILocationListener} 是 @hide 接口，
         * 源码无法直接 {@code extends Stub}；这里用等价的 Binder + 动态接口代理
         * 实现同一个 AIDL 描述符与事务码（1=onLocationChanged，2=availability），
         * 对系统服务而言与 Stub 完全一致。</p>
         */
        private static final class NativeForwardingListener implements NativeTarget {
            static final String DESCRIPTOR = "android.location.ILocationListener";
            final LocHandler owner;
            final Reg reg;
            final android.os.Binder binder;
            final Object iface;

            NativeForwardingListener(LocHandler owner, Reg reg) throws Exception {
                this.owner = owner;
                this.reg = reg;
                this.binder = new android.os.Binder() {
                    @Override
                    protected boolean onTransact(int code, Parcel data, Parcel reply,
                                                 int flags)
                            throws android.os.RemoteException {
                        // ILocationListener AIDL 只有 1..3 三个方法与事务码；其余
                        // （含 INTERFACE_TRANSACTION/DUMP）交回 Binder 默认实现，
                        // 否则 getInterfaceDescriptor 会拿到空回执。
                        if (code < 1 || code > 3) {
                            return super.onTransact(code, data, reply, flags);
                        }
                        try {
                            data.enforceInterface(DESCRIPTOR);
                            if (code == 1) {
                                ArrayList<Location> list =
                                        data.createTypedArrayList(Location.CREATOR);
                                IBinder callback = data.readStrongBinder();
                                owner.onNativeLocation(NativeForwardingListener.this,
                                        reg, list, callback);
                                return true;
                            }
                            // P5-PROXY-6：完整实现 ILocationListener.Stub 的其余事务。
                            // onFlushComplete(int) 与 onProviderEnabledChanged(String,
                            // boolean) 的 AIDL 事务码在不同 API 上不同，因此按负载形状
                            // 判别（冲刷恰好 4 字节；provider 变更至少 8 字节），绝不
                            // 依赖固定编号猜平台顺序。
                            int avail = data.dataAvail();
                            if (avail == 4) {
                                int requestCode = data.readInt();
                                IBinder ack = data.dataAvail() >= 4
                                        ? data.readStrongBinder() : null;
                                owner.onNativeFlush(NativeForwardingListener.this,
                                        reg, requestCode, ack);
                                return true;
                            }
                            if (avail >= 8) {
                                String provider = data.readString();
                                boolean enabled = data.readInt() != 0;
                                owner.onNativeProviderEnabled(NativeForwardingListener.this,
                                        reg, provider, enabled);
                                return true;
                            }
                            return super.onTransact(code, data, reply, flags);
                        } catch (Throwable t) {
                            Log.w(TAG, "LOC_PROXY nativeForwardFail=true provider="
                                    + reg.provider);
                            return true;
                        }
                    }
                };
                binder.attachInterface(null, DESCRIPTOR);
                Class<?> ifaceCls = Class.forName("android.location.ILocationListener");
                this.iface = Proxy.newProxyInstance(ifaceCls.getClassLoader(),
                        new Class<?>[]{ifaceCls}, (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "asBinder":
                                    return binder;
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                case "equals":
                                    return args != null && args.length == 1
                                            && proxy == args[0];
                                case "toString":
                                    return "NativeForwardingListener";
                                default:
                                    return null;
                            }
                        });
            }

            @Override
            public IBinder asBinder() {
                return binder;
            }

            @Override
            public Object iface() {
                return iface;
            }

            @Override
            public boolean ownedBy(Reg target) {
                return reg == target;
            }

            Object[] buildArgs(LocationRequest budgetRequest) {
                Object[] src = reg.regArgs;
                Object[] out = new Object[src.length];
                for (int i = 0; i < src.length; i++) {
                    if (src[i] == reg.cb) {
                        out[i] = iface;
                    } else if (budgetRequest != null
                            && src[i] instanceof LocationRequest) {
                        out[i] = budgetRequest;
                    } else {
                        out[i] = src[i];
                    }
                }
                return out;
            }
        }

    /** P5-PROXY-2/5：GNSS/NMEA 每次原生注册独有的转发 Binder。 */
    private static final class NativeCallbackForwarder implements NativeTarget {
        static final String GNSS_DESCRIPTOR = "android.location.IGnssStatusListener";
        static final String NMEA_DESCRIPTOR = "android.location.IGnssNmeaListener";
        final LocHandler owner;
        final Reg reg;
        final String descriptor;
        final android.os.Binder binder;
        final Object iface;

        NativeCallbackForwarder(LocHandler owner, Reg reg) throws Exception {
            this.owner = owner;
            this.reg = reg;
            this.descriptor = "gnss".equals(reg.kind)
                    ? GNSS_DESCRIPTOR : NMEA_DESCRIPTOR;
            this.binder = new android.os.Binder() {
                @Override
                protected boolean onTransact(int code, Parcel data, Parcel reply,
                                             int flags)
                        throws android.os.RemoteException {
                    // P5-PROXY-2/5：控制事务（含 INTERFACE_TRANSACTION）必须在
                    // 解析回调 token 之前交回 Binder 默认实现，绝不吞掉
                    // getInterfaceDescriptor 等框架请求。
                    if (code < IBinder.FIRST_CALL_TRANSACTION
                            || code > IBinder.LAST_CALL_TRANSACTION
                            || code == IBinder.INTERFACE_TRANSACTION) {
                        return super.onTransact(code, data, reply, flags);
                    }
                    try {
                        data.enforceInterface(descriptor);
                        if ("gnss".equals(reg.kind)) {
                            switch (code) {
                                case 1:
                                    owner.onNativeGnss(NativeCallbackForwarder.this,
                                            reg, 1, null);
                                    return true;
                                case 2:
                                    owner.onNativeGnss(NativeCallbackForwarder.this,
                                            reg, 2, null);
                                    return true;
                                case 3:
                                    owner.onNativeGnss(NativeCallbackForwarder.this,
                                            reg, 3, data.readInt());
                                    return true;
                                case 4:
                                    owner.onNativeGnss(NativeCallbackForwarder.this,
                                            reg, 4,
                                            data.readTypedObject(GnssStatus.CREATOR));
                                    return true;
                                default:
                                    return super.onTransact(code, data, reply, flags);
                            }
                        }
                        if (code == 1) {
                            long timestamp = data.readLong();
                            String nmea = data.readString();
                            owner.onNativeNmea(NativeCallbackForwarder.this, reg,
                                    timestamp, nmea);
                            return true;
                        }
                        return super.onTransact(code, data, reply, flags);
                    } catch (Throwable t) {
                        Log.w(TAG, "LOC_PROXY nativeCallbackForwardFail=true kind="
                                + reg.kind);
                        return true;
                    }
                }
            };
            binder.attachInterface(null, descriptor);
            Class<?> ifaceCls = Class.forName(descriptor);
            this.iface = Proxy.newProxyInstance(ifaceCls.getClassLoader(),
                    new Class<?>[]{ifaceCls}, (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "asBinder":
                                return binder;
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return args != null && args.length == 1
                                        && proxy == args[0];
                            case "toString":
                                return "NativeCallbackForwarder:" + reg.kind;
                            default:
                                return null;
                        }
                    });
        }

        Object[] buildArgs() {
            Object[] src = reg.regArgs;
            Object[] out = new Object[src.length];
            for (int i = 0; i < src.length; i++) {
                out[i] = src[i] == reg.cb ? iface : src[i];
            }
            return out;
        }

        @Override
        public IBinder asBinder() {
            return binder;
        }

        @Override
        public Object iface() {
            return iface;
        }

        @Override
        public boolean ownedBy(Reg target) {
            return reg == target;
        }
    }

    // ------------------------------------------------------------ Handler

    private static final class LocHandler implements InvocationHandler {

        private final GuestRuntime mRt;
        private final Object mBase;
        private final LocationProfileStore mStore;

        private final Object mLock = new Object();
        /** P5-PROXY-4：所有注册/注销/迁移/派发围栏共用的 callback 串行门。 */
        private final Object mCallbackGate = new Object();
        private final Map<Key, Reg> mRegs = new HashMap<>();
        /**
         * P5-PROXY-5：callback Binder 身份 -> 唯一围栏锁。WeakHashMap 保证回调被
         * 回收后围栏也随之释放，不会无限增长。
         */
        private final Map<Object, Object> mFences = new java.util.WeakHashMap<>();
        private final List<CurrentRequest> mPending = new ArrayList<>();

        private ScheduledThreadPoolExecutor mExecutor;
        private ScheduledFuture<?> mTick;
        private long mGen = Long.MIN_VALUE;
        private boolean mActive;
        private volatile VirtualLocationEngine mEngine;
        private long mLastPushLogMs;
        private int mLastDelivered;

        /** P5-PROXY P1：每次 onLocationChanged 的有限容量完成追踪。 */
        private static final int MAX_COMPLETIONS = 128;
        private final Object mCompletionLock = new Object();
        private final AtomicLong mCompletionSeq = new AtomicLong();
        private final AtomicLong mCompletionCount = new AtomicLong();
        private final LinkedHashMap<Long, Completion> mCompletions =
                new LinkedHashMap<Long, Completion>(16, 0.75f, true) {
                    @Override
                    protected boolean removeEldestEntry(Map.Entry<Long, Completion> e) {
                        return size() > MAX_COMPLETIONS;
                    }
                };
        /**
         * P5-PROXY-2/5：原生注销失败、等待下一次同步重试的注册。
         *
         * <p>MIGRATION 表示“为迁移到合成态而注销原生监听”，成功即把该注册留在
         * mRegs 由 applyMode 继续收敛；REMOVAL 表示“显式/退休注销”，成功才允许
         * 删除记录。两类必须严格区分，否则重试迁移成功会误删活跃 listener。</p>
         */
        private static final int PENDING_MIGRATION = 0;
        private static final int PENDING_REMOVAL = 1;

        /** P5-PROXY-2/5：显式 detach 的三种结果。 */
        private static final int DETACH_PENDING = 0;
        private static final int DETACH_DONE = 1;
        private static final int DETACH_FAILED = 2;
        private final Map<Reg, Integer> mPendingNativeUnregisters = new LinkedHashMap<>();

        /** 取（必要时创建）该 callback Binder 的唯一围栏锁。 */
        private Object fenceFor(Object cb) {
            Object key = keyFor(cb);
            if (key == null) {
                key = cb;
            }
            if (key == null) {
                return new Object();
            }
            synchronized (mLock) {
                Object f = mFences.get(key);
                if (f == null) {
                    f = new Object();
                    mFences.put(key, f);
                }
                return f;
            }
        }

        LocHandler(GuestRuntime rt, Object base, LocationProfileStore store) {
            mRt = rt;
            mBase = base;
            mStore = store;
        }

        private void onNativeLocation(NativeForwardingListener from, Reg reg,
                                      List<Location> locations, IBinder remoteBinder) {
            final List<Location> list = locations == null
                    ? Collections.<Location>emptyList() : locations;
            final Object remote = remoteFromBinder(remoteBinder);
            synchronized (reg.fence) {
                // P5-PROXY-7：本次投递先建立唯一的 CAS 确认所有者。之后无论走
                // 陈旧抑制、到期、派发失败还是超时，都只能由它向平台回执一次。
                final Completion tracked = newCompletion(reg, remote);
                synchronized (mLock) {
                    // P5-PROXY-6：只认“当前 forwarder”，旧已换下转发器队列里延迟
                    // 到达的回调一律拒收，绝不把过期轨迹投给客体。
                    if (mRegs.get(reg.key) != reg || reg.state != NATIVE_ACTIVE
                            || reg.activeForwarder != from) {
                        retire(tracked, "stale", null);
                        return;
                    }
                }
                if (reg.remainingUpdates <= 0L
                        || android.os.SystemClock.elapsedRealtime()
                        >= reg.deadlineElapsedMs) {
                    // P5-PROXY-7：到期/预算耗尽的投递同样必须 ack，绝不悬空。
                    retire(tracked, "expired", null);
                    finishReg(reg, reg.remainingUpdates <= 0L
                            ? "maxUpdates" : "duration");
                    return;
                }
                boolean ok = false;
                // P5-PROXY-7：每一次原生交付先扣减预算，再转发给真实客体回调；
                // 耗尽/越过 deadline 时在本次交付后立即自动注销。
                if (reg.remainingUpdates > 0L) {
                    reg.remainingUpdates--;
                }
                // P5-PROXY P1：原生交付同样经过带完成追踪的 IRemoteCallback；
                // 追踪对象完成后把回执转发给系统原始 callback。
                final Object trackedIface = tracked != null ? tracked.iface : null;
                if (tracked == null || trackedIface == null) {
                    // P5-PROXY-7：callback-wrapper 创建失败时绝不把平台原始
                    // IRemoteCallback 透传给 guest；由同一个 CAS 所有者直接
                    // ack/退役本次 delivery，绝不让平台侧悬空。
                    retire(tracked, "wrapper-unavailable", null);
                    return;
                }
                try {
                    ok = dispatchLocation(reg.cb, list, trackedIface);
                } catch (CallbackDead dead) {
                    retire(tracked, "dispatch-failed", null);
                    finishReg(reg, "callback-dead");
                    return;
                } catch (Throwable t) {
                    retire(tracked, "dispatch-failed", null);
                    if (!dropIfDead(reg, t)) {
                        Log.w(TAG, "LOC_PROXY nativeForwardDeliverFail=true provider="
                                + reg.provider);
                    }
                }
                if (!ok) {
                    retire(tracked, "dispatch-failed", null);
                } else {
                    reg.delivered++;
                }
                if (reg.remainingUpdates <= 0L) {
                    finishReg(reg, "maxUpdates");
                } else if (android.os.SystemClock.elapsedRealtime()
                        >= reg.deadlineElapsedMs) {
                    finishReg(reg, "duration");
                }
            }
        }

        /**
         * P5-PROXY-2/5：GNSS 原生回调转发。callback fence 内确认当前活跃记录仍
         * 拥有该精确转发 Binder 后才投递；旧转发器的迟到回调一律丢弃。
         */
        private void onNativeGnss(NativeCallbackForwarder from, Reg reg, int code,
                                  Object payload) {
            synchronized (reg.fence) {
                synchronized (mLock) {
                    if (mRegs.get(reg.key) != reg || reg.state != NATIVE_ACTIVE
                            || reg.activeForwarder != from) {
                        return;
                    }
                }
                try {
                    switch (code) {
                        case 1:
                            call(reg.cb, "onGnssStarted", new Class<?>[0]);
                            break;
                        case 2:
                            call(reg.cb, "onGnssStopped", new Class<?>[0]);
                            break;
                        case 3:
                            call(reg.cb, "onFirstFix", new Class<?>[]{int.class},
                                    payload instanceof Integer ? (Integer) payload : 0);
                            break;
                        case 4:
                            deliverNativeGnssStatus(reg,
                                    payload instanceof GnssStatus
                                            ? (GnssStatus) payload : null);
                            break;
                        default:
                            break;
                    }
                } catch (CallbackDead dead) {
                    finishReg(reg, "callback-dead");
                } catch (Throwable t) {
                    if (!dropIfDead(reg, t)) {
                        Log.w(TAG, "LOC_PROXY nativeGnssDeliverFail=true kind="
                                + reg.kind);
                    }
                }
            }
        }

        private void deliverNativeGnssStatus(Reg reg, GnssStatus status) {
            if (status == null) {
                return;
            }
            boolean ok = call(reg.cb, "onSatelliteStatusChanged",
                    new Class<?>[]{GnssStatus.class}, status);
            if (!ok) {
                ok = call(reg.cb, "onSvStatusChanged",
                        new Class<?>[]{GnssStatus.class}, status);
            }
            if (!ok) {
                int n = status.getSatelliteCount();
                int[] svid = new int[n];
                float[] cn0 = new float[n];
                float[] elev = new float[n];
                float[] azim = new float[n];
                int[] eph = new int[n];
                int[] alm = new int[n];
                int[] used = new int[n];
                for (int i = 0; i < n; i++) {
                    svid[i] = status.getSvid(i);
                    cn0[i] = status.getCn0DbHz(i);
                    elev[i] = status.getElevationDegrees(i);
                    azim[i] = status.getAzimuthDegrees(i);
                    eph[i] = status.hasEphemerisData(i) ? 1 : 0;
                    alm[i] = status.hasAlmanacData(i) ? 1 : 0;
                    used[i] = status.usedInFix(i) ? 1 : 0;
                }
                ok = call(reg.cb, "onSvStatusChanged", new Class<?>[]{
                        int.class, int[].class, float[].class, float[].class,
                        float[].class, int[].class, int[].class, int[].class},
                        n, svid, cn0, elev, azim, eph, alm, used);
            }
            if (ok) {
                synchronized (mLock) {
                    reg.delivered++;
                }
            }
        }

        /**
         * P5-PROXY-2/5：NMEA 原生回调转发，时间戳保持 Android 传入的 Unix 纪元毫秒。
         */
        private void onNativeNmea(NativeCallbackForwarder from, Reg reg,
                                  long timestamp, String nmea) {
            synchronized (reg.fence) {
                synchronized (mLock) {
                    if (mRegs.get(reg.key) != reg || reg.state != NATIVE_ACTIVE
                            || reg.activeForwarder != from) {
                        return;
                    }
                }
                try {
                    if (call(reg.cb, "onNmeaReceived",
                            new Class<?>[]{long.class, String.class}, timestamp, nmea)) {
                        synchronized (mLock) {
                            reg.delivered++;
                        }
                    }
                } catch (CallbackDead dead) {
                    finishReg(reg, "callback-dead");
                } catch (Throwable t) {
                    if (!dropIfDead(reg, t)) {
                        Log.w(TAG, "LOC_PROXY nativeNmeaDeliverFail=true kind="
                                + reg.kind);
                    }
                }
            }
        }

        /**
         * P5-PROXY-6：provider 启用状态变化。转发给真实客体回调（若其实现了该回调），
         * 并严格校验当前 forwarder 身份。
         */
        private void onNativeProviderEnabled(NativeForwardingListener from, Reg reg,
                                             String provider, boolean enabled) {
            synchronized (reg.fence) {
                synchronized (mLock) {
                    if (mRegs.get(reg.key) != reg || reg.state != NATIVE_ACTIVE
                            || reg.activeForwarder != from) {
                        return;
                    }
                }
                call(reg.cb, "onProviderEnabledChanged",
                        new Class<?>[]{String.class, boolean.class}, provider, enabled);
                Log.i(TAG, "LOC_PROXY nativeProviderEnabled provider=" + reg.provider
                        + " enabled=" + enabled);
            }
        }

        /**
         * P5-PROXY-6：冲刷完成。转发 onFlushComplete(int) 给真实客体回调，并通过
         * 平台可能附带的 IRemoteCallback 正确回复完成确认（没有则只转发）。
         */
        private void onNativeFlush(NativeForwardingListener from, Reg reg,
                                   int requestCode, IBinder ackBinder) {
            synchronized (reg.fence) {
                synchronized (mLock) {
                    if (mRegs.get(reg.key) != reg || reg.state != NATIVE_ACTIVE
                            || reg.activeForwarder != from) {
                        return;
                    }
                }
                boolean ok = call(reg.cb, "onFlushComplete",
                        new Class<?>[]{int.class}, requestCode);
                replyRemote(ackBinder, ok);
                Log.i(TAG, "LOC_PROXY nativeFlush provider=" + reg.provider
                        + " requestCode=" + requestCode + " forwarded=" + ok);
            }
        }

        /** 向平台侧 IRemoteCallback 回复一次空结果（冲刷确认）。 */
        private void replyRemote(IBinder ackBinder, boolean ok) {
            if (ackBinder == null) {
                return;
            }
            Object cb = remoteFromBinder(ackBinder);
            if (cb == null) {
                return;
            }
            Bundle result = new Bundle();
            result.putBoolean("ok", ok);
            try {
                Method m = cb.getClass().getMethod("sendResult", Bundle.class);
                m.invoke(cb, result);
            } catch (Throwable ignored) {
            }
        }

        private Object remoteFromBinder(IBinder binder) {
            if (binder == null) {
                return null;
            }
            try {
                Class<?> stub = Class.forName("android.os.IRemoteCallback$Stub");
                return stub.getMethod("asInterface", IBinder.class).invoke(null, binder);
            } catch (Throwable t) {
                return null;
            }
        }

        private boolean dispatchLocation(Object cb, List<Location> list, Object remote) {
            Class<?> remoteCls = null;
            try {
                remoteCls = Class.forName("android.os.IRemoteCallback");
            } catch (Throwable ignored) {
            }
            if (remoteCls != null && remote != null) {
                return call(cb, "onLocationChanged",
                        new Class<?>[]{List.class, remoteCls}, list, remote);
            }
            return call(cb, "onLocationChanged", new Class<?>[]{List.class}, list);
        }

        // -------------------------------------------------------- 状态机

        /**
         * P5-PROXY-2：向 store 如实汇报“位置监听迁移是否全部成功”。
         */
        boolean onProfileChanged(boolean active, long registryVersion) {
            // P5-PROXY-2：只确认“该精确版本”的迁移；版本不符时如实回报未确认，
            // 由 store 的后续同步/重试推进，绝不把别的版本当成已应用。
            LocationProfileStore.StateSnapshot snap = mStore.snapshot();
            if (snap.registryVersion != registryVersion) {
                Log.w(TAG, "LOC_PROFILE_LISTENER_STALE expected=" + registryVersion
                        + " current=" + snap.registryVersion);
                return false;
            }
            return syncState();
        }

        /**
         * 与 store 的不可变快照对齐（单次读取），并把每个注册迁移到当前模式。
         * 既有“原生注册仍在飞行”的注册只被标记 desired，等注册返回后由 onRegister 收尾。
         *
         * <p>P5-PROXY-2：返回“本次迁移是否全部完成”。只有全部注册都收敛到当前模式
         * （启用态 = SYNTH_ACTIVE，停用态 = NATIVE_ACTIVE/已移除）才返回 true；
         * 原生注册失败或仍在飞行都返回 false，调用方据此拒绝推进 appliedVersion。</p>
         */
        boolean syncState() {
            final List<Reg> migrate;
            final List<CurrentRequest> cancel;
            // P5-PROXY-8：快照必须在进入 mCallbackGate 之后再读取——否则两个并发
            // syncState 可能用“先读到的新快照 + 后拿到的旧快照”互相覆写。
            synchronized (mCallbackGate) {
                LocationProfileStore.StateSnapshot snap = mStore.snapshot();
                final boolean active = snap.engine != null;
                final long gen = snap.generation;
                synchronized (mLock) {
                    // 严格拒绝滞后代际：绝不用旧代际覆写新代际，也绝不因此错误退休
                    // 新代际下已受理的 getCurrentLocation 请求。
                    final boolean sameGen = gen <= mGen;
                    if (!sameGen) {
                        mGen = gen;
                        mActive = active;
                        mEngine = snap.engine;
                    }
                    migrate = new ArrayList<>(mRegs.values());
                    cancel = new ArrayList<>();
                    if (!sameGen) {
                        if (!active) {
                            cancel.addAll(mPending);
                        } else {
                            // P5-PROXY-8：current 请求绑定捕获时代际，换 profile 时旧代立即退场。
                            for (CurrentRequest req : mPending) {
                                if (req.genSnapshot != gen) {
                                    cancel.add(req);
                                }
                            }
                        }
                    }
                    // P5-PROXY-2：同一代际的重复同步同样要复核迁移结果——安装期的
                    // syncState 可能失败，READY 对账/推送重试必须能真正重跑，
                    // 绝不能因为“代际没变”就伪报成功。
                }
                for (CurrentRequest req : cancel) {
                    req.cancel("profile_transition");
                }
            }
            // P5-PROXY-5：代际推进必须在该 callback Binder 自己的围栏内完成，
            // 与 tick/过期/注销串行。绝不在 gate 内取围栏（避免与回调内 syncState 反转）。
            for (Reg r : migrate) {
                synchronized (r.fence) {
                    synchronized (mLock) {
                        if (mRegs.get(r.key) != r || r.state != SYNTH_ACTIVE) {
                            continue;
                        }
                        if (mGen > r.gen) {
                            r.gen = mGen;
                        }
                    }
                }
            }
            // P5-PROXY-2/5：汇报收敛之前，必须先重试全部挂起的原生注销。
            boolean migratedOk = drainPendingNativeUnregisters();
            for (Reg r : migrate) {
                if (!applyMode(r)) {
                    migratedOk = false;
                }
            }
            if (mActive && !isIdle()) {
                ensureTicker();
            } else {
                stopIfIdle();
            }
            Log.i(TAG, "LOC_STATE_CHANGED active=" + mActive + " gen=" + mGen
                    + " regs=" + migrate.size() + " migratedOk=" + migratedOk);
            return migratedOk;
        }

        /**
         * 把一个注册收敛到当前模式（最多三轮：期间模式再次翻转时继续）。
         * P5-PROXY-5：整个迁移在 reg.fence 内完成，与 tick/过期/显式注销串行。
         *
         * @return true 仅当该注册已收敛到当前模式（或被移除/正在注销）
         */
        private boolean applyMode(Reg r) {
            for (int i = 0; i < 3; i++) {
                synchronized (r.fence) {
                    final boolean want;
                    final int state;
                    synchronized (mLock) {
                        if (mRegs.get(r.key) != r || r.state == REMOVED
                                || r.state == UNREGISTERING) {
                            return true;
                        }
                        want = mActive;
                        state = r.state;
                    }
                    if (want && state != SYNTH_ACTIVE) {
                        if (state == NATIVE_ACTIVE) {
                            // P5-PROXY-2/5：原生注销失败绝不当作完成——保留原生
                            // 注册与记录，等待下一次同步重试，并汇报未收敛。
                            if (!nativeUnregister(r)) {
                                deferNativeUnregister(r, PENDING_MIGRATION);
                                Log.w(TAG, "LOC_UNREG_RETRY_PENDING kind=" + r.kind
                                        + " provider=" + r.provider + " mode=synth");
                                return false;
                            }
                        }
                        synchronized (mLock) {
                            if (mRegs.get(r.key) != r || r.state == UNREGISTERING) {
                                return true;
                            }
                            if (mActive) {
                                r.state = SYNTH_ACTIVE;
                                r.gen = mGen;
                                // P5-PROXY-6：绝不重置 delivered/deadline/remainingUpdates。
                                startTimerLocked(r);
                                return true;
                            }
                            r.state = NATIVE_REGISTERING;
                        }
                        continue;
                    }
                    if (!want && state != NATIVE_ACTIVE) {
                        if (state == SYNTH_ACTIVE) {
                            synchronized (mLock) {
                                cancelTimerLocked(r);
                                r.state = NATIVE_REGISTERING;
                            }
                        }
                        // P5-PROXY-7：预算耗尽/过期直接退休，绝不重注册过期请求。
                        if (r.remainingUpdates <= 0L
                                || android.os.SystemClock.elapsedRealtime()
                                >= r.deadlineElapsedMs) {
                            finishReg(r, r.remainingUpdates <= 0L
                                    ? "maxUpdates" : "duration");
                            return true;
                        }
                        boolean ok;
                        try {
                            nativeRegister(r);
                            ok = true;
                        } catch (Throwable t) {
                            ok = false;
                        }
                        synchronized (mLock) {
                            if (mRegs.get(r.key) != r) {
                                if (ok) {
                                    // 注册返回时该注册已被注销：立即补发原生注销。
                                    r.state = UNREGISTERING;
                                }
                                break;
                            }
                            if (mActive) {
                                // P5-PROXY-5：迁回原生的注册调用返回后，必须与最新
                                // 模式对账。若期间已重新启用：
                                //  - 原生注册成功：先如实承认 NATIVE_ACTIVE，下一轮在
                                //    围栏内立即注销刚注册的 forwarder、推进代际并启动
                                //    合成定时器（绝不直接标 SYNTH_ACTIVE 漏停原生）；
                                //  - 原生注册失败：系统侧没有注册残留，直接切到合成
                                //    并启动定时器，绝不把有效注册标成 REMOVED。
                                if (ok) {
                                    r.state = NATIVE_ACTIVE;
                                    continue;
                                }
                                r.state = SYNTH_ACTIVE;
                                r.gen = mGen;
                                startTimerLocked(r);
                                return true;
                            }
                            if (!ok) {
                                // P5-PROXY-2/5：原生重注册失败绝不丢弃 listener。
                                // 保留注册记录（NATIVE_REGISTERING）并汇报未收敛，
                                // 下一次同步在同一围栏内重试。
                                r.state = NATIVE_REGISTERING;
                                Log.w(TAG, "LOC_NATIVE_REREGISTER_PENDING kind=" + r.kind
                                        + " provider=" + r.provider);
                                return false;
                            }
                            r.state = NATIVE_ACTIVE;
                            return true;
                        }
                    }
                    return true;
                }
            }
            // 注册在飞行中被注销：补发原生注销，杜绝孤儿监听。
            synchronized (r.fence) {
                boolean needUnregister;
                synchronized (mLock) {
                    needUnregister = mRegs.get(r.key) != r && r.state != REMOVED
                            && r.state != SYNTH_ACTIVE;
                    if (needUnregister) {
                        r.state = UNREGISTERING;
                    }
                }
                if (needUnregister) {
                    nativeUnregister(r);
                    synchronized (mLock) {
                        r.state = REMOVED;
                    }
                }
                synchronized (mLock) {
                    if (mRegs.get(r.key) != r) {
                        return true;
                    }
                    if (mActive) {
                        if (r.state != SYNTH_ACTIVE) {
                            // 三轮仍未收敛到合成模式：报告未完成，等待下一次同步。
                            return false;
                        }
                        r.gen = mGen;
                        startTimerLocked(r);
                        return true;
                    }
                    return r.state == NATIVE_ACTIVE || r.state == REMOVED;
                }
            }
        }

        // -------------------------------------------------------- invoke

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            // P5-PROBE-8：每个调用入口先清空线程作用域句柄，后续不设置句柄的
            // passthrough 调用绝不可能复用上一次调用遗留的 reqId/regId。
            sCallCurrentHandle.remove();
            sCallRegId.remove();
            syncState();
            VirtualLocationEngine engine = mEngine;
            if (engine == null) {
                return invokeDisabled(method, name, args);
            }
            switch (name) {
                case "getLastLocation": {
                    String provider = firstString(args);
                    requireProvider(engine, provider);
                    return engine.location(provider);
                }
                case "getCurrentLocation":
                    return currentLocation(engine, args);
                case "registerLocationListener":
                    onRegister("location", firstString(args),
                            findArg(args, "android.location.ILocationListener"), method, args);
                    return null;
                case "unregisterLocationListener":
                    onUnregister("location", method, args);
                    return null;
                case "registerGnssStatusCallback":
                    onRegister("gnss", null,
                            findArg(args, "android.location.IGnssStatusListener"), method, args);
                    return null;
                case "unregisterGnssStatusCallback":
                    onUnregister("gnss", method, args);
                    return null;
                case "registerGnssNmeaCallback":
                    onRegister("nmea", null,
                            findArg(args, "android.location.IGnssNmeaListener"), method, args);
                    return null;
                case "unregisterGnssNmeaCallback":
                    onUnregister("nmea", method, args);
                    return null;
                case "getAllProviders":
                    return new ArrayList<>(engine.providers());
                case "getProviders":
                    return providersForCriteria(engine, args);
                case "getBestProvider":
                    return bestProvider(engine, args);
                case "hasProvider":
                    return engine.hasProvider(firstString(args));
                case "isProviderEnabledForUser":
                    return isProviderEnabledForUser(engine, args);
                case "getProviderProperties": {
                    String provider = firstString(args);
                    requireProvider(engine, provider);
                    return providerProperties(provider);
                }
                case "isLocationEnabledForUser":
                    return isLocationEnabledForUser(engine, args);
                case "requestListenerFlush":
                    // P5-PROXY-6：冲刷必须打在系统侧真正注册的 NativeForwardingListener 上，
                    // 绝不能把客体原始回调 binder 交给系统（系统不认识它）。
                    return requestListenerFlush(method, args);
                default:
                    // 委托原生：异常原样抛出，绝不折叠成默认值。
                    return invokeBase(method, args);
            }
        }

        private Object invokeDisabled(Method method, String name, Object[] args)
                throws Throwable {
            switch (name) {
                case "registerLocationListener":
                    onRegister("location", firstString(args),
                            findArg(args, "android.location.ILocationListener"), method, args);
                    return null;
                case "registerGnssStatusCallback":
                    onRegister("gnss", null,
                            findArg(args, "android.location.IGnssStatusListener"), method, args);
                    return null;
                case "registerGnssNmeaCallback":
                    onRegister("nmea", null,
                            findArg(args, "android.location.IGnssNmeaListener"), method, args);
                    return null;
                case "unregisterLocationListener":
                case "unregisterGnssStatusCallback":
                case "unregisterGnssNmeaCallback":
                    // P5-PROXY-1：停用分支原样透传原始 method/args（含 null 回调），
                    // 原生异常原样抛出，仅在原生调用成功返回后更新本地记录。
                    onUnregisterPassthrough(name, method, args);
                    return null;
                case "requestListenerFlush":
                    // P5-PROXY-6：停用态同样按精确 (callback, provider) 解析注册记录，
                    // 把回调替换为已原生注册的 forwarder；绝不把客体 callback 直接下发。
                    return requestListenerFlush(method, args);
                default:
                    return invokeBase(method, args);
            }
        }

        private Object invokeBase(Method method, Object[] args) throws Throwable {
            // Only the native delegate sees the real UID's package. Registration records and
            // profile transitions keep their original arguments.
            switch (method.getName()) {
                case "getLastLocation":
                case "requestGeofence":
                case "addGnssMeasurementsListener":
                    args = BinderProxies.callerPackageArgs(mRt, method, args, 2);
                    break;
                case "getCurrentLocation":
                case "registerLocationListener":
                case "registerLocationPendingIntent":
                    args = BinderProxies.callerPackageArgs(mRt, method, args, 3);
                    break;
                case "registerGnssStatusCallback":
                case "registerGnssNmeaCallback":
                case "addGnssAntennaInfoListener":
                case "addGnssNavigationMessageListener":
                    args = BinderProxies.callerPackageArgs(mRt, method, args, 1);
                    break;
            }
            try {
                return method.invoke(mBase, args);
            } catch (InvocationTargetException e) {
                throw e.getCause() != null ? e.getCause() : e;
            }
        }

        private static void requireProvider(VirtualLocationEngine engine, String provider) {
            if (provider == null || !engine.hasProvider(provider)) {
                throw new IllegalArgumentException("invalid provider: " + provider);
            }
        }

        // -------------------------------------------------------- 注册/注销

        private void onRegister(String kind, String provider, Object cb,
                                Method method, Object[] args) throws Throwable {
            if (cb == null) {
                // 无回调时绝不吞掉：原样交给原生，让原生按 AOSP 语义报错。
                invokeBase(method, args);
                return;
            }
            if ("location".equals(kind)) {
                VirtualLocationEngine engine = mEngine;
                if (engine != null) {
                    requireProvider(engine, provider);
                }
            }
            long maxUpdates = 0L;
            long durationMs = 0L;
            Object request = findArgByType(args, "android.location.LocationRequest");
            if (request instanceof LocationRequest) {
                LocationRequest lr = (LocationRequest) request;
                maxUpdates = lr.getMaxUpdates();
                durationMs = lr.getDurationMillis();
            }
            Key key = new Key(keyFor(cb), kind, provider);
            // P5-PROXY-5：围栏按 callback Binder 身份共享——同键替换的新旧注册
            // 因此持有同一把锁，替换绝不会与旧注册的 tick/过期/注销交错。
            Reg reg = new Reg(key, kind, provider, cb, method, args, maxUpdates, durationMs,
                    fenceFor(cb));
            // 新注册从插入到首次原生下发全部串行在自己的注册围栏内；
            // syncState 的 applyMode/tick/注销都必须等这一小段完成。
            synchronized (reg.fence) {
                boolean synth;
                Reg displaced;
                int displacedState = REMOVED;
                synchronized (mLock) {
                    displaced = mRegs.put(key, reg);
                    sLastRegisteredRegId = reg.regId;
                    // P5-PROBE-8：调用作用域句柄——本次调用方线程可精确取走该 regId。
                    sCallRegId.set(reg.regId);
                    if (displaced != null) {
                        displacedState = displaced.state;
                        cancelTimerLocked(displaced);
                        displaced.state = REMOVED;
                    }
                    synth = mActive;
                    reg.state = synth ? SYNTH_ACTIVE : NATIVE_REGISTERING;
                    reg.gen = mGen;
                    reg.startedMs = android.os.SystemClock.elapsedRealtime();
                    if (synth) {
                        startTimerLocked(reg);
                    }
                }
                if (displaced != null
                        && (displacedState == NATIVE_ACTIVE
                        || displacedState == NATIVE_REGISTERING)) {
                    // 被同键新注册顶掉的旧监听如果还在原生侧，只注销它自己的
                    // provider 专属转发器，绝不影响同 Binder 的兄弟 provider。
                    synchronized (displaced.fence) {
                        if (!nativeUnregister(displaced)) {
                            deferNativeUnregister(displaced, PENDING_REMOVAL);
                        }
                    }
                }
                if (synth) {
                    ensureTicker();
                    Log.i(TAG, "LOC_REG_LISTENER kind=" + kind + " provider=" + provider
                            + " gen=" + mGen + " mode=synth");
                    return;
                }
                try {
                    nativeRegister(reg);
                } catch (Throwable t) {
                    // P5-PROXY-2/5：透传原生失败，但保留注册记录等待下一次同步
                    // 重试；绝不因为一次原生注册失败就丢弃 listener。
                    synchronized (mLock) {
                        if (mRegs.get(key) == reg) {
                            cancelTimerLocked(reg);
                            reg.state = NATIVE_REGISTERING;
                        }
                    }
                    Log.w(TAG, "LOC_NATIVE_REGISTER_PENDING kind=" + kind
                            + " provider=" + provider);
                    throw t;
                }
                boolean needUnregister = false;
                boolean migrateToSynth = false;
                synchronized (mLock) {
                    if (mRegs.get(key) != reg || reg.state == UNREGISTERING
                            || reg.unregisterRequested) {
                        // 原生注册返回前已被请求注销：保留活跃记录为 UNREGISTERING，
                        // 原生 detach 成功前绝不删除；已被替换的旧对象本就不在表内。
                        reg.state = UNREGISTERING;
                        needUnregister = true;
                    } else if (mActive) {
                        reg.state = SYNTH_ACTIVE;
                        reg.gen = mGen;
                        startTimerLocked(reg);
                        migrateToSynth = true;
                    } else {
                        reg.state = NATIVE_ACTIVE;
                    }
                }
                if (needUnregister) {
                    final boolean detachOk = nativeUnregister(reg);
                    if (!detachOk) {
                        deferNativeUnregister(reg, PENDING_REMOVAL);
                    }
                    synchronized (mLock) {
                        if (detachOk) {
                            reg.state = REMOVED;
                            mRegs.remove(key, reg);
                            cancelTimerLocked(reg);
                        } else if (mRegs.get(key) == reg) {
                            // 原生失败：保留 UNREGISTERING 记录，重复显式 unregister
                            // 仍能看到 pending removal 并如实失败。
                            reg.state = UNREGISTERING;
                        } else {
                            // 已被新注册替换的旧对象无法放回，由 pending 队列重试。
                            reg.state = REMOVED;
                        }
                    }
                    stopIfIdle();
                    return;
                }
                if (migrateToSynth) {
                    if (!nativeUnregister(reg)) {
                        // P5-PROXY-2/5：注销失败的注册仍由系统原生侧驱动；
                        // 回退为 NATIVE_ACTIVE 并挂起重试，绝不标记为合成态。
                        synchronized (mLock) {
                            if (mRegs.get(key) == reg) {
                                cancelTimerLocked(reg);
                                reg.state = NATIVE_ACTIVE;
                            }
                        }
                        deferNativeUnregister(reg, PENDING_MIGRATION);
                    } else {
                        ensureTicker();
                    }
                } else {
                    // 停用态：真实注册已下发到系统服务（P5-GATE-8 要求成对回执）。
                    Log.i(TAG, "LOC_REG_PASSTHROUGH kind=" + kind + " cb="
                            + cb.getClass().getName());
                }
                Log.i(TAG, "LOC_REG_LISTENER kind=" + kind + " provider=" + provider
                        + " gen=" + mGen
                        + " mode=" + (migrateToSynth ? "synth" : "native"));
            }
        }

        /**
         * 停用态注销：必须按该 provider 专属的 NativeForwardingListener 注销，
         * 绝不能拿客体原始回调去注销系统端（系统端持有的是转发器）。
         * 只有没有任何本地注册时才原样透传一次，保持对未知原生注册的兼容。
         */
        private void onUnregisterPassthrough(String name, Method method, Object[] args)
                throws Throwable {
            String kind = "location";
            String ifaceName = "android.location.ILocationListener";
            if ("unregisterGnssStatusCallback".equals(name)) {
                kind = "gnss";
                ifaceName = "android.location.IGnssStatusListener";
            } else if ("unregisterGnssNmeaCallback".equals(name)) {
                kind = "nmea";
                ifaceName = "android.location.IGnssNmeaListener";
            }
            Object cb = findArg(args, ifaceName);
            if (cb == null) {
                invokeBase(method, args);
                return;
            }
            List<Reg> matched = new ArrayList<>();
            synchronized (mLock) {
                for (Reg r : new ArrayList<>(mRegs.values())) {
                    if (r.kind.equals(kind) && sameCallback(r.cb, cb)) {
                        matched.add(r);
                    }
                }
            }
            // P5-PROXY-2/5：已从 mRegs 退休但原生 detach 失败的记录也必须进入
            // 本次显式 unregister 的重试范围，否则会静默返回成功。
            for (Reg r : pendingMatching(kind, cb)) {
                if (!matched.contains(r)) {
                    matched.add(r);
                }
            }
            if (matched.isEmpty()) {
                // 没有本地转发记录：可能由其它进程/旧版注册，保持原样透传。
                invokeBase(method, args);
                return;
            }
            boolean unregisterFailed = false;
            for (Reg r : matched) {
                synchronized (r.fence) {
                    final int detach = detachForRemoval(r);
                    if (detach == DETACH_FAILED) {
                        // P5-PROXY-2/5：显式 unregister 失败绝不能正常返回；
                        // 记录保留为 UNREGISTERING，原生失败如实抛给客体。
                        unregisterFailed = true;
                        Log.w(TAG, "LOC_UNREG_RETRY_PENDING kind=" + r.kind
                                + " mode=passthrough");
                    }
                }
            }
            stopIfIdle();
            Log.i(TAG, "LOC_UNREG_PASSTHROUGH kind=" + kind
                    + " cb=" + cb.getClass().getName()
                    + " count=" + matched.size()
                    + " nativeFail=" + unregisterFailed);
            if (unregisterFailed) {
                throw new IllegalStateException("ERR_MIGRATE:unregister");
            }
        }

        /**
         * 启用态注销：只清理合成注册；飞行中的原生注册标记为待注销。
         *
         * <p>P5-PROXY-5：{@code mRegs.values()} 的拷贝必须在 {@link #mLock} 内完成；
         * 每一轮都按 callback Binder 的围栏重新解析“当前注册”（{@code mRegs.get(key)}），
         * 绝不拿锁外快照里的对象直接注销。若注销过程中同键/同 callback 又被重新注册，
         * 有界循环会继续清理新注册，既不漏停原生也不误杀兄弟 provider。</p>
         */
        private void onUnregister(String kind, Method method, Object[] args) {
            String ifaceName = "location".equals(kind)
                    ? "android.location.ILocationListener"
                    : "gnss".equals(kind)
                    ? "android.location.IGnssStatusListener"
                    : "android.location.IGnssNmeaListener";
            Object cb = findArg(args, ifaceName);
            if (cb == null) {
                Log.w(TAG, "LOC_UNREG reason=no-callback kind=" + kind);
                return;
            }
            int synthRemoved = 0;
            int nativeRemoved = 0;
            boolean nativeFail = false;
            // 有界重扫：注销期间可能有新的同键注册插入，最多再处理 3 轮。
            for (int round = 0; round < 4; round++) {
                final List<Reg> snapshot;
                synchronized (mLock) {
                    // P5-PROXY-5：拷贝必须在 mLock 内完成。pending removal 的
                    // 记录即使已退休也要参与本次重试，绝不能静默成功。
                    snapshot = new ArrayList<>(mRegs.values());
                    for (Reg r : mPendingNativeUnregisters.keySet()) {
                        if (!snapshot.contains(r)) {
                            snapshot.add(r);
                        }
                    }
                }
                for (Reg r : snapshot) {
                    if (!r.kind.equals(kind) || !sameCallback(r.cb, cb)) {
                        continue;
                    }
                    // P5-PROXY-5：注销与 tick/过期/迁移使用同一注册围栏。
                    synchronized (r.fence) {
                        final int state;
                        synchronized (mLock) {
                            // 围栏内按 key 重新解析当前注册；只有仍挂着 pending
                            // removal 的退休对象才允许继续参与 detach 重试。
                            if (mRegs.get(r.key) != r) {
                                if (!mPendingNativeUnregisters.containsKey(r)) {
                                    continue;
                                }
                                state = REMOVED;
                            } else {
                                state = r.state;
                            }
                        }
                        if (state == SYNTH_ACTIVE) {
                            synchronized (mLock) {
                                cancelTimerLocked(r);
                                r.state = REMOVED;
                                mRegs.remove(r.key, r);
                            }
                            synthRemoved++;
                            continue;
                        }
                        // P5-PROXY-2/5：NATIVE_ACTIVE / NATIVE_REGISTERING /
                        // UNREGISTERING 统一走同一条 detach 路径。原生失败时记录
                        // 保留为 UNREGISTERING，重复 unregister 仍能看到并重试。
                        final int detach = detachForRemoval(r);
                        if (detach == DETACH_FAILED) {
                            nativeFail = true;
                            Log.w(TAG, "LOC_UNREG_RETRY_PENDING kind=" + r.kind
                                    + " mode=enabled");
                        } else if (detach == DETACH_DONE) {
                            nativeRemoved++;
                        }
                    }
                }
                if (nativeFail) {
                    // 原生失败必须先如实返回给调用方；同类注册的重试由下一次
                    // 显式 unregister / syncState 的 pending 队列承担。
                    break;
                }
                synchronized (mLock) {
                    boolean remaining = false;
                    for (Reg r : mRegs.values()) {
                        if (r.kind.equals(kind) && sameCallback(r.cb, cb)) {
                            remaining = true;
                            break;
                        }
                    }
                    if (!remaining) {
                        break;
                    }
                }
            }
            stopIfIdle();
            Log.i(TAG, "LOC_UNREG kind=" + kind + " synth=" + synthRemoved
                    + " native=" + nativeRemoved + " nativeFail=" + nativeFail);
            if (nativeFail) {
                // P5-PROXY-2/5：显式 unregister 失败必须透传原生失败，绝不静默成功。
                throw new IllegalStateException("ERR_MIGRATE:unregister");
            }
        }

        private void dropRegs(String kind, Object cb) {
            if (cb == null) {
                // 原生调用已按原始参数下发；没有回调身份时不猜测、不误删其它注册。
                Log.w(TAG, "LOC_UNREG reason=null-cb kind=" + kind);
                return;
            }
            final List<Reg> snapshot;
            synchronized (mLock) {
                snapshot = new ArrayList<>(mRegs.values());
            }
            for (Reg r : snapshot) {
                if (!r.kind.equals(kind) || !sameCallback(r.cb, cb)) {
                    continue;
                }
                synchronized (r.fence) {
                    synchronized (mLock) {
                        if (mRegs.get(r.key) != r) {
                            continue;
                        }
                        cancelTimerLocked(r);
                        r.state = REMOVED;
                        mRegs.remove(r.key, r);
                    }
                }
            }
        }

        private static boolean sameCallback(Object a, Object b) {
            if (a == b) {
                return true;
            }
            if (a == null || b == null) {
                return false;
            }
            Object ka = keyFor(a);
            Object kb = keyFor(b);
            return ka == kb || (ka != null && ka.equals(kb));
        }

        /**
         * P5-PROXY-6/7：为 provider 建立独立转发器；合成迁回原生时用真实
         * {@link LocationRequest.Builder} 复制属性并写入剩余预算。
         */
        private void nativeRegister(Reg r) throws Throwable {
            final NativeTarget listener;
            final Object[] args;
            if ("location".equals(r.kind)) {
                if (r.remainingUpdates <= 0L
                        || android.os.SystemClock.elapsedRealtime() >= r.deadlineElapsedMs) {
                    throw new IllegalStateException("ERR_BUDGET:location");
                }
                LocationRequest original = findLocationRequest(r.regArgs);
                LocationRequest budget = original == null ? null : buildBudgetRequest(r);
                if (original != null && budget == null) {
                    // 预算已耗尽/构造失败：绝不把过期 request 重新注册。
                    throw new IllegalStateException("ERR_BUDGET:location");
                }
                NativeForwardingListener fwd = new NativeForwardingListener(this, r);
                listener = fwd;
                args = fwd.buildArgs(budget);
            } else if ("gnss".equals(r.kind) || "nmea".equals(r.kind)) {
                // P5-PROXY-2/5：GNSS/NMEA 同样每次分配独立转发 Binder，绝不再把
                // 客体原始 callback Binder 直接注册到系统侧。否则旧注册的
                // pending detach 会按同一 Binder 把新注册一并注销。
                NativeCallbackForwarder fwd = new NativeCallbackForwarder(this, r);
                listener = fwd;
                args = fwd.buildArgs();
            } else {
                throw new IllegalStateException("ERR_KIND:" + r.kind);
            }
            invokeBase(r.regMethod, args);
            r.nativeListener = listener;
            r.nativeArgs = args;
            // P5-PROXY-6：只有原生注册真正返回成功后，该转发器才成为“当前 forwarder”。
            r.activeForwarder = listener;
        }

        private static LocationRequest findLocationRequest(Object[] args) {
            if (args == null) {
                return null;
            }
            for (Object a : args) {
                if (a instanceof LocationRequest) {
                    return (LocationRequest) a;
                }
            }
            return null;
        }

        /**
         * 使用 Android 31+ 标准 Builder 复制 quality/interval/minUpdate/
         * minDistance 等全部属性，只改写剩余 maxUpdates 与 duration。
         * 彻底删除对已不存在 setter 的反射调用。
         */
        private LocationRequest buildBudgetRequest(Reg r) {
            LocationRequest original = findLocationRequest(r.regArgs);
            if (original == null) {
                return null;
            }
            try {
                LocationRequest.Builder b = new LocationRequest.Builder(original);
                if (r.remainingUpdates != Long.MAX_VALUE) {
                    if (r.remainingUpdates <= 0L) {
                        return null;
                    }
                    b.setMaxUpdates((int) Math.min(Integer.MAX_VALUE, r.remainingUpdates));
                }
                if (r.deadlineElapsedMs != Long.MAX_VALUE) {
                    long left = r.deadlineElapsedMs
                            - android.os.SystemClock.elapsedRealtime();
                    if (left <= 0L) {
                        return null;
                    }
                    b.setDurationMillis(left);
                }
                return b.build();
            } catch (Throwable t) {
                Log.w(TAG, "LOC_PROXY requestBudgetRebuildFail=true provider=" + r.provider);
                return null;
            }
        }

        /**
         * 迁移/清理用的原生注销：按 AIDL 名 + 回调类型定位方法，参数里回调之后的
         * String 依次取原始注册参数中的 packageName/attributionTag。
         * （停用态的显式注销走 {@link #onUnregisterPassthrough}，绝不走这里。）
         *
         * <p>P5-PROXY-2/5：返回“原生注销是否确认完成”。只有原生调用成功（或系统
         * 明确表示该回调本来就不存在）才清空 forwarder；远端失败一律返回 false，
         * 由调用方保留记录并挂起重试，绝不把失败当作完成。</p>
         */
        private boolean nativeUnregister(Reg r) {
            // P5-PROXY-2/5：归属校验与 detach 必须在同一 callback fence 内完成。
            // 调用方通常已持有该围栏；这里显式再取一次（可重入），保证任何入口
            // 都不可能在锁外拿旧目标去注销新注册。
            synchronized (r.fence) {
                return nativeUnregisterFenced(r);
            }
        }

        private boolean nativeUnregisterFenced(Reg r) {
            String name;
            if ("location".equals(r.kind)) {
                name = "unregisterLocationListener";
            } else if ("gnss".equals(r.kind)) {
                name = "unregisterGnssStatusCallback";
            } else {
                name = "unregisterGnssNmeaCallback";
            }
            // P5-PROXY-2/5：detach 只接受该注册自己持有、且仍是其当前活跃目标的
            // 精确转发 Binder；绝不回退到 guest 原始 callback（同 Binder 的新注册
            // 会被旧 detach 误删）。
            final NativeTarget target;
            synchronized (mLock) {
                target = r.nativeListener;
                if (target == null) {
                    Log.w(TAG, "LOC_NATIVE_UNREG ok=false reason=no-target kind="
                            + r.kind);
                    return false;
                }
                if (!target.ownedBy(r) || r.activeForwarder != target) {
                    Log.w(TAG, "LOC_NATIVE_UNREG ok=false reason=stale-target kind="
                            + r.kind);
                    return false;
                }
            }
            Object callback = target.iface();
            List<String> strings = stringsAfterCallback(r.regArgs, r.cb);
            for (Method m : mBase.getClass().getMethods()) {
                if (!m.getName().equals(name)) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length < 1 || callback == null || !pt[0].isInstance(callback)) {
                    continue;
                }
                Object[] args = new Object[pt.length];
                args[0] = callback;
                int si = 0;
                for (int i = 1; i < pt.length; i++) {
                    if (pt[i] == String.class) {
                        args[i] = si < strings.size() ? strings.get(si++) : null;
                    } else if (pt[i] == int.class) {
                        args[i] = 0;
                    } else if (pt[i] == long.class) {
                        args[i] = 0L;
                    } else {
                        args[i] = null;
                    }
                }
                try {
                    m.invoke(mBase, args);
                    clearNativeRegistration(r);
                    Log.i(TAG, "LOC_NATIVE_UNREG ok=true kind=" + r.kind
                            + " provider=" + r.provider);
                    return true;
                } catch (InvocationTargetException e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    if (isRemoteFailure(cause)) {
                        Log.w(TAG, "LOC_NATIVE_UNREG ok=false reason=remote kind="
                                + r.kind);
                        return false;
                    }
                    // P5-PROXY-2/5：非 RemoteException 的注销异常同样不是成功；
                    // 保留原生注册与记录，等待下一次同步重试并如实回报未完成。
                    clearNativeRegistrationUnconfirmed(r);
                    Log.w(TAG, "LOC_NATIVE_UNREG ok=false reason=non_remote kind="
                            + r.kind + " ex=" + cause.getClass().getSimpleName());
                    return false;
                } catch (Throwable t) {
                    Log.w(TAG, "LOC_NATIVE_UNREG ok=false reason=fail kind=" + r.kind);
                    return false;
                }
            }
            // 该平台不存在对应注销方法：无法确认原生侧已解绑，fail-closed。
            Log.w(TAG, "LOC_NATIVE_UNREG ok=false reason=no-method kind=" + r.kind);
            return false;
        }

        /**
         * 注销异常后保留 forwarder 身份供重试，但绝不把“调用失败”当成“已清空”。
         * 仅当异常明确说明系统侧根本没有该注册时，才允许由调用方按空操作处理；
         * 当前实现选择保留身份，下一次 syncState 在同一围栏内重试。
         */
        private void clearNativeRegistrationUnconfirmed(Reg r) {
            // 身份保留：nativeListener/nativeArgs 不动，重试仍针对同一 forwarder。
            if (r.nativeListener != null) {
                Log.w(TAG, "LOC_NATIVE_UNREG keepForwarder=true kind=" + r.kind
                        + " provider=" + r.provider);
            }
        }

        private void clearNativeRegistration(Reg r) {
            if (r.activeForwarder == r.nativeListener) {
                r.activeForwarder = null;
            }
            r.nativeListener = null;
            r.nativeArgs = null;
        }

        private static boolean isRemoteFailure(Throwable t) {
            for (Throwable c = t; c != null; c = c.getCause()) {
                if (c instanceof android.os.RemoteException
                        || c instanceof android.os.DeadObjectException) {
                    return true;
                }
                String n = c.getClass().getName();
                if (n.contains("RemoteException") || n.contains("DeadObjectException")) {
                    return true;
                }
            }
            return false;
        }

        /**
         * P5-PROXY-2/5：在 callback fence 内把一条记录推进到“待原生 detach”并尽力
         * 完成本次 detach。调用方必须持有 {@code r.fence}。
         *
         * <p>只有原生调用确认成功才允许把活跃记录移出 mRegs；失败时记录保留为
         * UNREGISTERING 并挂起 PENDING_REMOVAL，重复的显式 unregister 仍能再次看到
         * 它并重试，直到真实解绑或再次如实失败。</p>
         *
         * @return {@link #DETACH_DONE}、{@link #DETACH_PENDING} 或 {@link #DETACH_FAILED}
         */
        private int detachForRemoval(Reg r) {
            final int state;
            synchronized (mLock) {
                state = r.state;
                if (mRegs.get(r.key) != r) {
                    // 已被同键新注册替换的旧对象：只按它自己的原生目标解绑，
                    // 绝不碰新注册；没有原生目标时无需任何动作。
                    if (r.nativeListener == null) {
                        mPendingNativeUnregisters.remove(r);
                        return DETACH_DONE;
                    }
                } else {
                    if (state != NATIVE_ACTIVE && state != NATIVE_REGISTERING
                            && state != UNREGISTERING) {
                        // 合成态/已移除：没有原生 detach，直接清记录。
                        cancelTimerLocked(r);
                        r.state = REMOVED;
                        mRegs.remove(r.key, r);
                        return DETACH_DONE;
                    }
                    r.state = UNREGISTERING;
                    if (state == NATIVE_REGISTERING) {
                        r.unregisterRequested = true;
                    }
                    if (r.nativeListener == null) {
                        if (state == NATIVE_REGISTERING) {
                            // 原生注册仍在飞行：onRegister 返回后按 unregisterRequested
                            // 补发注销，本记录不得提前删除。
                            return DETACH_PENDING;
                        }
                        // 之前的 detach 已经确认成功，只剩记录清理。
                        cancelTimerLocked(r);
                        r.state = REMOVED;
                        mRegs.remove(r.key, r);
                        return DETACH_DONE;
                    }
                }
            }
            if (!nativeUnregister(r)) {
                // 原生失败：绝不在这里移除活跃记录，交给重复 unregister / syncState 重试。
                deferNativeUnregister(r, PENDING_REMOVAL);
                return DETACH_FAILED;
            }
            synchronized (mLock) {
                if (mRegs.get(r.key) == r) {
                    mRegs.remove(r.key, r);
                }
                cancelTimerLocked(r);
                r.state = REMOVED;
                mPendingNativeUnregisters.remove(r);
            }
            return DETACH_DONE;
        }


        /**
         * P5-PROXY-2/5：找出仍挂着同 (kind, callback) pending removal 的记录；
         * 已从 mRegs 退休但原生 detach 未成功的记录也必须在重复 unregister 时可见。
         */
        private List<Reg> pendingMatching(String kind, Object cb) {
            final List<Reg> out = new ArrayList<>();
            synchronized (mLock) {
                for (Reg r : mPendingNativeUnregisters.keySet()) {
                    if (r.kind.equals(kind) && sameCallback(r.cb, cb)) {
                        out.add(r);
                    }
                }
            }
            return out;
        }

        /** 记录一次未完成的原生注销（默认按显式/退休移除处理）。 */
        private void deferNativeUnregister(Reg r) {
            deferNativeUnregister(r, PENDING_REMOVAL);
        }

        /**
         * P5-PROXY-2/5：记录未完成的原生注销及其精确语义（迁移 vs 移除）。
         * 同一注册若先挂起迁移、后又被显式移除，升级为 REMOVAL（更终态）。
         */
        private void deferNativeUnregister(Reg r, int kind) {
            synchronized (mLock) {
                Integer prev = mPendingNativeUnregisters.get(r);
                if (prev == null) {
                    mPendingNativeUnregisters.put(r, kind);
                } else if (kind == PENDING_REMOVAL) {
                    mPendingNativeUnregisters.put(r, PENDING_REMOVAL);
                }
            }
            Log.w(TAG, "LOC_UNREG_DEFERRED kind=" + r.kind + " provider=" + r.provider
                    + " cause=" + (kind == PENDING_MIGRATION ? "migration" : "removal"));
        }

        /**
         * P5-PROXY-2/5：在汇报收敛之前重试全部挂起的原生注销。
         *
         * <p>迁移成功的注册必须留在 mRegs 并交给 applyMode 收敛；只有 REMOVAL
         * 成功才允许删除记录。任何原生失败都透传为 false，绝不伪报收敛。</p>
         *
         * @return true 仅当所有挂起项都已确认完成
         */
        private boolean drainPendingNativeUnregisters() {
            final List<Reg> pending;
            synchronized (mLock) {
                pending = new ArrayList<>(mPendingNativeUnregisters.keySet());
            }
            boolean all = true;
            for (Reg r : pending) {
                synchronized (r.fence) {
                    // P5-PROXY-2/5：围栏内重新读取最新意图，绝不使用锁外快照。
                    // 等待围栏期间同一注册可能已升级为 REMOVAL，或模式已翻回原生。
                    final int kind;
                    final boolean migrationObsolete;
                    synchronized (mLock) {
                        final Integer latest = mPendingNativeUnregisters.get(r);
                        if (latest == null) {
                            continue;
                        }
                        kind = latest;
                        // 当前模式已是原生且该注册仍是活跃记录：挂起的迁移意图
                        // 已经失效，绝不能把此刻需要的原生注册注销掉。
                        migrationObsolete = kind == PENDING_MIGRATION && !mActive
                                && mRegs.get(r.key) == r;
                    }
                    if (migrationObsolete) {
                        synchronized (mLock) {
                            mPendingNativeUnregisters.remove(r);
                        }
                        Log.i(TAG, "LOC_UNREG_RETRY obsolete=migration kind=" + r.kind
                                + " provider=" + r.provider);
                        continue;
                    }
                    if (r.nativeListener == null) {
                        // 没有精确的原生目标：注册仍在飞行或已经解绑。不得调用
                        // 原生注销，也不得把仍活跃的记录误删。
                        synchronized (mLock) {
                            mPendingNativeUnregisters.remove(r);
                            if (mRegs.get(r.key) == r
                                    && (kind == PENDING_REMOVAL
                                    || r.state == UNREGISTERING)) {
                                cancelTimerLocked(r);
                                r.state = REMOVED;
                                mRegs.remove(r.key, r);
                            }
                        }
                        continue;
                    }
                    if (!nativeUnregister(r)) {
                        all = false;
                        continue;
                    }
                    synchronized (mLock) {
                        mPendingNativeUnregisters.remove(r);
                        if (kind == PENDING_MIGRATION) {
                            // 原生侧已解绑但 listener 仍然有效：只把状态退回
                            // “未注册”，由本轮 applyMode 在同一围栏内收敛到
                            // 合成态或重新原生注册，绝不删除活跃记录。
                            if (mRegs.get(r.key) == r && r.state == NATIVE_ACTIVE) {
                                r.state = NATIVE_REGISTERING;
                            }
                        } else {
                            final boolean current = mRegs.get(r.key) == r;
                            if (current) {
                                cancelTimerLocked(r);
                                mRegs.remove(r.key, r);
                            }
                            r.state = REMOVED;
                        }
                    }
                    Log.i(TAG, "LOC_UNREG_RETRY ok=true kind=" + r.kind
                            + " provider=" + r.provider
                            + " cause=" + (kind == PENDING_MIGRATION
                            ? "migration" : "removal"));
                }
            }
            return all;
        }

        private static List<String> stringsAfterCallback(Object[] args, Object cb) {
            List<String> out = new ArrayList<>();
            if (args == null) {
                return out;
            }
            int idx = -1;
            for (int i = 0; i < args.length; i++) {
                if (args[i] == cb) {
                    idx = i;
                    break;
                }
            }
            if (idx < 0) {
                for (int i = 0; i < args.length; i++) {
                    if (args[i] instanceof String) {
                        out.add((String) args[i]);
                    }
                }
                return out;
            }
            for (int i = idx + 1; i < args.length; i++) {
                if (args[i] instanceof String) {
                    out.add((String) args[i]);
                }
            }
            return out;
        }

        /**
         * P5-PROXY-6：{@code requestListenerFlush} 的精确双模式路由。
         *
         * <p>API 31–36 的 {@code ILocationManager.aidl} 声明为：
         * {@code void requestListenerFlush(String provider, in ILocationListener listener,
         * int requestCode)}——第 0 参是 <b>provider</b>，第 1 参是 listener，第 2 参是
         * requestCode。旧实现按“位置”塞参，把 provider 与 listener 顺序写反。</p>
         *
         * <p>停用态（原生模式）与启用态（合成模式）都必须按精确
         * {@code (callback Binder, provider)} 解析该 provider 的注册记录并保留
         * requestCode：原生模式把回调替换为 {@code reg.activeForwarder} 调原生
         * flush；合成模式在同一个注册围栏内直接完成 {@code onFlushComplete}
         * 回调（系统侧本来就没有该注册）。</p>
         */
        private Object requestListenerFlush(Method method, Object[] args) throws Throwable {
            // P5-PROXY-6：严格按 AIDL 声明读取 3 个类型化参数
            // (String provider, ILocationListener listener, int requestCode)。
            // requestCode 是完整 int 域（含 Integer.MIN_VALUE），绝不用哨兵值
            // 判断“缺失”，也绝不按位置猜测 provider/listener。
            final Class<?>[] pt = method.getParameterTypes();
            if (pt.length != 3 || pt[0] != String.class || pt[2] != int.class
                    || args == null || args.length != 3
                    || !(args[0] instanceof String)
                    || args[1] == null || !pt[1].isInstance(args[1])
                    || !(args[2] instanceof Integer)) {
                return invokeBase(method, args);
            }
            final String provider = (String) args[0];
            final Object cb = args[1];
            final int requestCode = (Integer) args[2];
            Reg target = null;
            synchronized (mLock) {
                for (Reg r : mRegs.values()) {
                    if ("location".equals(r.kind) && provider.equals(r.provider)
                            && sameCallback(r.cb, cb)) {
                        target = r;
                        break;
                    }
                }
            }
            if (target == null) {
                // MISMATCH: 没有本进程的 (callback, provider) 注册记录 → 保持原生语义。
                return invokeBase(method, args);
            }
            synchronized (target.fence) {
                int state;
                synchronized (mLock) {
                    state = mRegs.get(target.key) == target ? target.state : REMOVED;
                }
                if (state == NATIVE_ACTIVE) {
                    if (flushForwarder(method, target, provider, requestCode)) {
                        Log.i(TAG, "LOC_PROXY flushForwarded provider=" + provider
                                + " code=" + requestCode);
                        return null;
                    }
                } else if (state == SYNTH_ACTIVE) {
                    final boolean delivered = call(target.cb, "onFlushComplete",
                            new Class<?>[]{int.class}, requestCode);
                    Log.i(TAG, "LOC_PROXY flushSynthetic provider=" + provider
                            + " code=" + requestCode + " delivered=" + delivered);
                    return null;
                }
                // NATIVE_REGISTERING / REMOVED：交给原生（可能无注册，由框架报错）。
                return invokeBase(method, args);
            }
        }

        /**
         * 原生 flush：按 AIDL 声明类型（String provider / ILocationListener / int）
         * 构造参数，把监听器替换为该 provider 真正注册的 forwarder；参数个数或类型
         * 与协议不符时 fail-closed（绝不按位置猜）。
         */
        private boolean flushForwarder(Method method, Reg r, String provider,
                                       int requestCode) {
            final NativeTarget fwd = r.activeForwarder;
            if (fwd == null || fwd.iface() == null) {
                return false;
            }
            final Class<?>[] pt = method.getParameterTypes();
            if (pt.length != 3 || pt[0] != String.class || pt[2] != int.class
                    || !pt[1].isInstance(fwd.iface())) {
                Log.w(TAG, "LOC_PROXY flushSignatureUnsupported=true");
                return false;
            }
            final Object[] a = new Object[]{provider, fwd.iface(), requestCode};
            try {
                method.invoke(mBase, a);
                return true;
            } catch (Throwable t) {
                Log.w(TAG, "LOC_PROXY flushForwarderFail=true");
                return false;
            }
        }

        private static String firstString(Object[] args) {
            if (args == null) {
                return null;
            }
            for (Object a : args) {
                if (a instanceof String) {
                    return (String) a;
                }
            }
            return null;
        }

        // -------------------------------------------------------- 一次性定位

        private final class CurrentRequest {
            final String provider;
            final Object cb;
            final long reqId;
            final long genSnapshot;
            final LocationProfileStore.StateSnapshot snapshot;
            final AtomicBoolean done = new AtomicBoolean(false);
            volatile String cancelCause;
            volatile ScheduledFuture<?> future;

            CurrentRequest(String provider, Object cb, long reqId,
                           LocationProfileStore.StateSnapshot snapshot) {
                this.provider = provider;
                this.cb = cb;
                this.reqId = reqId;
                this.snapshot = snapshot;
                this.genSnapshot = snapshot.generation;
            }

            Object signal() {
                return newCancellationSignal(() -> cancel("explicit_cancel"));
            }

            /** P5-PROBE-8：以不可变回执替换本 reqId 的记录（精确 generation 绑定）。 */
            private void publish(boolean cancelled, String cause,
                                 boolean delivered, boolean nonNull) {
                publishCurrentReceipt(new CurrentReceipt(reqId, genSnapshot, provider,
                        cancelled, cause, delivered, nonNull));
            }

            void cancel() {
                cancel("explicit_cancel");
            }

            /**
             * P5-PROXY-8：与回调投递共用 mCallbackGate。clear/replacement 在
             * 持有 gate 时取消；任何正在投递的回调必须先完成退出，clear 才会返回。
             */
            void cancel(String cause) {
                synchronized (mCallbackGate) {
                    if (!done.compareAndSet(false, true)) {
                        return;
                    }
                    cancelCause = cause;
                    ScheduledFuture<?> f = future;
                    if (f != null) {
                        f.cancel(false);
                    }
                    synchronized (mLock) {
                        mPending.remove(this);
                    }
                    stopIfIdle();
                    publish(true, cause, false, false);
                    Log.i(TAG, "LOC_CURRENT_CANCELLED provider=" + provider
                            + " reqId=" + reqId + " generation=" + genSnapshot
                            + " cause=" + cause);
                }
            }

            void run() {
                synchronized (mCallbackGate) {
                    if (!done.compareAndSet(false, true)) {
                        return;   // 已取消：绝不投递
                    }
                    try {
                        final VirtualLocationEngine engine;
                        synchronized (mLock) {
                            LocationProfileStore.StateSnapshot now = mStore.snapshot();
                            if (!mActive || mGen != genSnapshot
                                    || now.generation != genSnapshot
                                    || snapshot.generation != genSnapshot
                                    || !mPending.contains(this) || mEngine == null) {
                                return;
                            }
                            engine = mEngine;
                        }
                        Location loc = engine.location(provider);
                        boolean nonNull = loc != null;
                        boolean ok = cb != null
                                && call(cb, "onLocation",
                                new Class<?>[]{Location.class}, loc);
                        if (!ok && cb != null) {
                            ok = call(cb, "onLocationChanged",
                                    new Class<?>[]{Location.class}, loc);
                        }
                        // P5-GATE-11：delivery 回执显式记录 nonNull/provider/
                        // reqId/generation，绝不只记一个“已交付”布尔。
                        publish(false, "none", ok, nonNull);
                        if (ok) {
                            Log.i(TAG, "LOC_CURRENT_DELIVERED provider=" + provider
                                    + " reqId=" + reqId
                                    + " generation=" + genSnapshot
                                    + " nonNull=" + nonNull);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "LOC_PROXY currentDeliverFail=true provider=" + provider
                                + " reqId=" + reqId);
                    } finally {
                        synchronized (mLock) {
                            mPending.remove(this);
                        }
                        stopIfIdle();
                    }
                }
            }
        }

        private Object currentLocation(VirtualLocationEngine engine, Object[] args) {
            String provider = firstString(args);
            requireProvider(engine, provider);
            Object cb = findArg(args, "android.location.ILocationCallback");
            final long reqId = sRequestSeq.incrementAndGet();
            final CurrentRequest req;
            final Object signal;
            // P5-PROXY-8：快照捕获、真实 CancellationSignal 校验与入队必须在
            // 同一个 mLock 临界区完成，杜绝 clear 插入后的半入队请求。
            synchronized (mLock) {
                LocationProfileStore.StateSnapshot snap = mStore.snapshot();
                if (!mActive || snap.engine == null || snap.generation != mGen) {
                    throw new IllegalStateException("ERR_UNAVAILABLE:engine");
                }
                req = new CurrentRequest(provider, cb, reqId, snap);
                publishCurrentReceipt(new CurrentReceipt(reqId, snap.generation,
                        provider, false, "none", false, false));
                signal = req.signal();
                if (!(signal instanceof IBinder)
                        || !((IBinder) signal).isBinderAlive()) {
                    // P5-PROXY-8：不可取消/不可传输的 current 请求绝不调度。
                    req.done.set(true);
                    req.cancelCause = "schedule_error";
                    req.publish(true, "schedule_error", false, false);
                    Log.i(TAG, "LOC_CURRENT_CANCELLED provider=" + provider
                            + " reqId=" + reqId
                            + " generation=" + snap.generation
                            + " cause=schedule_error");
                    throw new IllegalStateException("ERR_UNAVAILABLE:cancellation");
                }
                mPending.add(req);
                // P5-PROBE-8：调用作用域句柄——(reqId, generation) 与本次调用绑定，
                // 探针绝不读取进程全局“最后一个请求”。
                sCallCurrentHandle.set(new long[]{reqId, snap.generation});
                try {
                    req.future = schedule(req::run, CURRENT_DELAY_MS);
                } catch (Throwable t) {
                    req.done.set(true);
                    req.cancelCause = "schedule_error";
                    req.publish(true, "schedule_error", false, false);
                    mPending.remove(req);
                    Log.i(TAG, "LOC_CURRENT_CANCELLED provider=" + provider
                            + " reqId=" + reqId
                            + " generation=" + snap.generation
                            + " cause=schedule_error");
                    throw t;
                }
            }
            return signal;
        }

        /**
         * 返回真实的 ICancellationSignal.Stub：用 android.os.CancellationSignal 的
         * createTransport()/fromTransport() 生成 Binder 传输对象（asBinder() 非空，
         * 可跨 Binder 传输），并在本地信号上挂取消监听。
         */
        private Object newCancellationSignal(Runnable onCancel) {
            try {
                Class<?> csCls = Class.forName("android.os.CancellationSignal");
                Object transport = csCls.getMethod("createTransport").invoke(null);
                Object local = csCls.getMethod("fromTransport",
                        Class.forName("android.os.ICancellationSignal"))
                        .invoke(null, transport);
                if (local instanceof android.os.CancellationSignal
                        && transport instanceof IBinder
                        && ((IBinder) transport).isBinderAlive()) {
                    ((android.os.CancellationSignal) local)
                            .setOnCancelListener(() -> onCancel.run());
                    return transport;
                }
                Log.w(TAG, "LOC_PROXY cancelTransportNotBinder=true");
            } catch (Throwable t) {
                Log.w(TAG, "LOC_PROXY cancelStubFail=true");
            }
            return null;
        }

        // -------------------------------------------------------- ticker

        private void ensureTicker() {
            synchronized (mLock) {
                if (mExecutor == null || mExecutor.isShutdown()) {
                    mExecutor = newExecutorLocked();
                    mTick = null;
                }
                if (mTick == null || mTick.isCancelled()) {
                    mTick = mExecutor.scheduleWithFixedDelay(this::tick, 0L,
                            PUSH_INTERVAL_MS, TimeUnit.MILLISECONDS);
                }
            }
        }

        private ScheduledThreadPoolExecutor newExecutorLocked() {
            ScheduledThreadPoolExecutor ex = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "container-loc-push");
                t.setDaemon(true);
                return t;
            });
            ex.setRemoveOnCancelPolicy(true);
            return ex;
        }

        private ScheduledFuture<?> schedule(Runnable r, long delayMs) {
            ScheduledThreadPoolExecutor ex;
            synchronized (mLock) {
                if (mExecutor == null || mExecutor.isShutdown()) {
                    mExecutor = newExecutorLocked();
                }
                ex = mExecutor;
            }
            return ex.schedule(r, delayMs, TimeUnit.MILLISECONDS);
        }

        private void startTimerLocked(Reg reg) {
            cancelTimerLocked(reg);
            if (reg.deadlineElapsedMs == Long.MAX_VALUE) {
                return;
            }
            if (mExecutor == null || mExecutor.isShutdown()) {
                mExecutor = newExecutorLocked();
            }
            long delay = Math.max(0L, reg.deadlineElapsedMs
                    - android.os.SystemClock.elapsedRealtime());
            reg.timeout = mExecutor.schedule(() -> {
                // P5-PROXY-5：预算过期与 tick/注销共用注册围栏，
                // 避免“刚过期又投递一帧”的竞争。
                synchronized (reg.fence) {
                    synchronized (mLock) {
                        if (mRegs.get(reg.key) != reg
                                || reg.state != SYNTH_ACTIVE) {
                            return;
                        }
                    }
                    finishReg(reg, "duration");
                }
            }, delay, TimeUnit.MILLISECONDS);
        }

        private static void cancelTimerLocked(Reg reg) {
            if (reg.timeout != null) {
                reg.timeout.cancel(false);
                reg.timeout = null;
            }
        }

        private void stopTickerLocked() {
            if (mTick != null) {
                mTick.cancel(false);
                mTick = null;
            }
            if (mExecutor != null) {
                // 从推送线程自身调用时用 shutdown() 避免中断当前投递；
                // 代次/注册存活检查会阻止旧任务交付。
                if ("container-loc-push".equals(Thread.currentThread().getName())) {
                    mExecutor.shutdown();
                } else {
                    mExecutor.shutdownNow();
                }
                mExecutor = null;
            }
        }

        /** P5-PROXY-7：只有活跃合成注册/待完成 current 才需要推送线程。 */
        private int activeSynthCountLocked() {
            int n = 0;
            for (Reg r : mRegs.values()) {
                if (r.state == SYNTH_ACTIVE) {
                    n++;
                }
            }
            return n;
        }

        private boolean isIdle() {
            synchronized (mLock) {
                return activeSynthCountLocked() == 0 && mPending.isEmpty();
            }
        }

        private void stopIfIdle() {
            boolean stopped = false;
            synchronized (mLock) {
                if (activeSynthCountLocked() == 0 && mPending.isEmpty()) {
                    if (mTick != null || mExecutor != null) {
                        stopTickerLocked();
                        stopped = true;
                    }
                }
            }
            if (stopped) {
                Log.i(TAG, "LOC_PUSH_STOPPED synth=0 pending=0");
            }
        }

        private boolean isLive(Reg reg) {
            return isLive(reg, reg.gen);
        }

        private boolean isLive(Reg reg, long expectedGen) {
            synchronized (mLock) {
                return reg.state == SYNTH_ACTIVE && mActive
                        && reg.gen == mGen && reg.gen == expectedGen
                        && mRegs.get(reg.key) == reg
                        && mStore.isActive() && mStore.generation() == mGen;
            }
        }

        private void finishReg(Reg reg, String reason) {
            synchronized (reg.fence) {
                boolean nativeUnreg;
                synchronized (mLock) {
                    if (mRegs.get(reg.key) != reg) {
                        return;
                    }
                    mRegs.remove(reg.key, reg);
                    cancelTimerLocked(reg);
                    nativeUnreg = reg.state == NATIVE_ACTIVE
                            || reg.state == NATIVE_REGISTERING;
                    reg.state = REMOVED;
                }
                if (nativeUnreg) {
                    if (!nativeUnregister(reg)) {
                        deferNativeUnregister(reg);
                    }
                }
                retireCompletions(reg, "unregistered");
                // P5-GATE-12：退役回执必须自带精确 regId（探针按 regId 取回
                // 之后再压成单 token，解析器据此绑定 maxUpdates / duration）。
                final String receipt = "regId=" + reg.regId
                        + " kind=" + reg.kind + " provider=" + reg.provider
                        + " reason=" + reason + " deliveries=" + reg.delivered
                        + " gen=" + reg.gen;
                sRetireReceipts.put(reg.regId, receipt);
                sLastRegisterRetire = receipt;
                sRegisterRetireSeq.incrementAndGet();
                stopIfIdle();
                // P5-GATE-12：独立的原始退役事件（类型化 regId / reason /
                // deliveries / gen），解析器直接按 key=value 消费，不再从字符串
                // 回执里反解。
                Log.i(TAG, "LOC_RETIRE_RAW regId=" + reg.regId
                        + " reason=" + reason + " deliveries=" + reg.delivered
                        + " gen=" + reg.gen + " kind=" + reg.kind
                        + " provider=" + reg.provider);
                Log.i(TAG, "LOC_UNREG regId=" + reg.regId + " reason=" + reason
                        + " kind=" + reg.kind + " provider=" + reg.provider
                        + " deliveries=" + reg.delivered + " gen=" + reg.gen);
            }
        }

        private void tick() {
            LocationProfileStore.StateSnapshot snap = mStore.snapshot();
            VirtualLocationEngine engine = snap.engine;
            if (engine == null || snap.generation != mGen) {
                syncState();
                return;
            }
            List<Reg> regs;
            synchronized (mLock) {
                regs = new ArrayList<>(mRegs.values());
            }
            VirtualLocationEngine.Fix fix = engine.fixAt(mStore.nowNanos());
            int delivered = 0;
            for (Reg reg : regs) {
                // P5-PROXY-5：派发、预算过期、自动注销与迁移共用 reg.fence；
                // 派发前严格校验捕获快照代际 == 注册代际 == 当前代际。
                synchronized (reg.fence) {
                    if (!isLive(reg, snap.generation)) {
                        continue;
                    }
                    if ("location".equals(reg.kind) && reg.remainingUpdates <= 0L) {
                        finishReg(reg, "maxUpdates");
                        continue;
                    }
                    if (android.os.SystemClock.elapsedRealtime()
                            >= reg.deadlineElapsedMs) {
                        finishReg(reg, "duration");
                        continue;
                    }
                    try {
                        if (deliver(engine, reg, fix, snap.generation)) {
                            delivered++;
                        }
                    } catch (CallbackDead dead) {
                        finishReg(reg, "callback-dead");
                    } catch (Throwable t) {
                        if (!dropIfDead(reg, t)) {
                            Log.w(TAG, "LOC_PUSH pushFail=true kind=" + reg.kind);
                        }
                    }
                    if ("location".equals(reg.kind) && reg.remainingUpdates <= 0L) {
                        finishReg(reg, "maxUpdates");
                    }
                }
            }
            maybeLogPush(regs.size(), delivered);
            if (isIdle()) {
                stopIfIdle();
            }
        }

        private boolean deliver(VirtualLocationEngine engine, Reg reg, VirtualLocationEngine.Fix fix,
                                long expectedGen) {
            switch (reg.kind) {
                case "location":
                    return pushLocation(engine, reg, fix, expectedGen);
                case "gnss":
                    return pushGnss(engine, reg, fix.nowNanos, expectedGen);
                default:
                    return pushNmea(engine, reg, fix, expectedGen);
            }
        }

        private boolean pushLocation(VirtualLocationEngine engine, Reg reg, VirtualLocationEngine.Fix fix,
                                     long expectedGen) {
            final long sample;
            synchronized (mLock) {
                if (!isLive(reg, expectedGen)) {
                    return false;
                }
                sample = ++reg.samples;
            }
            Location loc = engine.locationForPush(reg.provider, fix, sample);
            if (!isLive(reg, expectedGen)) {
                return false;
            }
            // P5-PROXY P1：每次 onLocationChanged 派发都创建独立的、
            // 带完成追踪的 IRemoteCallback；容量有界，按真实回执计数。
            Completion tracked = newCompletion(reg, null);
            Object remote = tracked != null ? tracked.iface : null;
            Class<?> remoteCls = null;
            try {
                remoteCls = Class.forName("android.os.IRemoteCallback");
            } catch (Throwable ignored) {
            }
            List<Location> list = Collections.singletonList(loc);
            boolean ok = false;
            // 该参数在 AIDL 中 @nullable；拿不到真实 Stub 时仍走单参数回调，
            // 绝不能因此把回调整个吞掉。
            if (remoteCls != null && remote != null) {
                ok = call(reg.cb, "onLocationChanged",
                        new Class<?>[]{List.class, remoteCls}, list, remote);
            }
            if (!ok) {
                ok = call(reg.cb, "onLocationChanged", new Class<?>[]{List.class}, list);
            }
            if (!ok) {
                ok = call(reg.cb, "onLocationChanged",
                        new Class<?>[]{Location.class}, loc);
            }
            if (ok) {
                synchronized (mLock) {
                    reg.delivered++;
                    if (reg.remainingUpdates > 0L) {
                        reg.remainingUpdates--;
                    }
                }
            } else if (tracked != null) {
                retire(tracked, "dispatch-failed", null);
            }
            return ok;
        }

        private boolean pushGnss(VirtualLocationEngine engine, Reg reg, long now,
                                 long expectedGen) {
            GnssStatus status = engine.gnssStatus(now);
            if (!isLive(reg, expectedGen)) {
                return false;
            }
            if (!reg.announced) {
                call(reg.cb, "onGnssStarted", new Class<?>[0]);
                call(reg.cb, "onFirstFix", new Class<?>[]{int.class}, 800);
                reg.announced = true;
            }
            if (!isLive(reg, expectedGen)) {
                return false;
            }
            boolean ok = call(reg.cb, "onSvStatusChanged",
                    new Class<?>[]{GnssStatus.class}, status);
            if (!ok) {
                // 旧签名兜底：并行数组（API 30 之前）。
                int n = status.getSatelliteCount();
                int[] svid = new int[n];
                float[] cn0 = new float[n];
                float[] elev = new float[n];
                float[] azim = new float[n];
                int[] eph = new int[n];
                int[] alm = new int[n];
                int[] used = new int[n];
                for (int i = 0; i < n; i++) {
                    svid[i] = status.getSvid(i);
                    cn0[i] = status.getCn0DbHz(i);
                    elev[i] = status.getElevationDegrees(i);
                    azim[i] = status.getAzimuthDegrees(i);
                    eph[i] = status.hasEphemerisData(i) ? 1 : 0;
                    alm[i] = status.hasAlmanacData(i) ? 1 : 0;
                    used[i] = status.usedInFix(i) ? 1 : 0;
                }
                ok = call(reg.cb, "onSvStatusChanged", new Class<?>[]{
                        int.class, int[].class, float[].class, float[].class,
                        float[].class, int[].class, int[].class, int[].class},
                        n, svid, cn0, elev, azim, eph, alm, used);
            }
            if (ok) {
                synchronized (mLock) {
                    reg.delivered++;
                    if (reg.remainingUpdates > 0L) {
                        reg.remainingUpdates--;
                    }
                }
            }
            return ok;
        }

        private boolean pushNmea(VirtualLocationEngine engine, Reg reg, VirtualLocationEngine.Fix fix,
                                 long expectedGen) {
            List<String> lines = engine.nmea(fix);
            // NMEA-0183 回调时间戳是 Unix 纪元毫秒，与 Location.getTime() 同源。
            long wallMs = fix.timeMs;
            int sent = 0;
            for (String line : lines) {
                if (!isLive(reg, expectedGen)) {
                    break;
                }
                if (call(reg.cb, "onNmeaReceived",
                        new Class<?>[]{long.class, String.class}, wallMs, line)) {
                    sent++;
                }
            }
            if (sent > 0) {
                synchronized (mLock) {
                    reg.delivered++;
                }
            }
            return sent > 0;
        }

        /**
         * P5-PROXY P1：单个派发的完成追踪对象（容量受 MAX_COMPLETIONS 限制）。
         * 每次派发都带绝对退休时限，且只能被精确退休一次（CAS done）。
         */
        private final class Completion {
            final long id;
            final Reg reg;
            final Object forwardTo;
            final long deadlineElapsedMs;
            final AtomicBoolean done = new AtomicBoolean(false);
            Object holder;
            Object iface;
            ScheduledFuture<?> timeout;

            Completion(long id, Reg reg, Object forwardTo, long deadlineElapsedMs) {
                this.id = id;
                this.reg = reg;
                this.forwardTo = forwardTo;
                this.deadlineElapsedMs = deadlineElapsedMs;
            }
        }

        /**
         * 为一次 onLocationChanged 创建真实 IRemoteCallback（Binder），
         * 完成回执时计数并转发给系统原始 callback（原生路径）。
         */
        private Completion newCompletion(Reg reg, Object forwardTo) {
            // P5-PROXY-7：确认所有者必须在任何 IRemoteCallback 构造之前建立；
            // 构造失败时仍由同一个 CAS 所有者把回执直接转发给平台原始 callback，
            // 绝不在追踪初始化失败时绕过 CAS 直接 replyRemote。
            final Completion c = new Completion(
                    mCompletionSeq.incrementAndGet(), reg, forwardTo,
                    android.os.SystemClock.elapsedRealtime() + CALLBACK_RETIRE_MS);
            try {
                Class<?> rc = Class.forName("android.os.RemoteCallback");
                Class<?> listenerCls = Class.forName(
                        "android.os.RemoteCallback$OnResultListener");
                Object listener = Proxy.newProxyInstance(listenerCls.getClassLoader(),
                        new Class<?>[]{listenerCls}, (p, m, a) -> {
                            if ("onResult".equals(m.getName())) {
                                Bundle result = null;
                                if (a != null) {
                                    for (Object v : a) {
                                        if (v instanceof Bundle) {
                                            result = (Bundle) v;
                                            break;
                                        }
                                    }
                                }
                                complete(c, result);
                            }
                            return null;
                        });
                Object holder = null;
                Handler main = new Handler(Looper.getMainLooper());
                for (Constructor<?> ctor : rc.getDeclaredConstructors()) {
                    Class<?>[] pt = ctor.getParameterTypes();
                    if (pt.length == 2 && pt[0] == listenerCls
                            && pt[1] == Handler.class) {
                        ctor.setAccessible(true);
                        holder = ctor.newInstance(listener, main);
                        break;
                    }
                }
                if (holder == null) {
                    for (Constructor<?> ctor : rc.getDeclaredConstructors()) {
                        Class<?>[] pt = ctor.getParameterTypes();
                        if (pt.length == 1 && pt[0] == listenerCls) {
                            ctor.setAccessible(true);
                            holder = ctor.newInstance(listener);
                            break;
                        }
                    }
                }
                if (holder == null) {
                    Log.w(TAG, "LOC_PROXY remoteCallbackNoCtor=true");
                    return registerCompletion(c);
                }
                Object iface = null;
                try {
                    iface = rc.getMethod("getInterface").invoke(holder);
                } catch (NoSuchMethodException ignored) {
                }
                if (iface == null) {
                    java.lang.reflect.Field f = findField(rc, "mCallback");
                    if (f != null) {
                        f.setAccessible(true);
                        iface = f.get(holder);
                    }
                }
                if (!(iface instanceof IBinder) || !((IBinder) iface).isBinderAlive()) {
                    Log.w(TAG, "LOC_PROXY remoteCallbackNotBinder=true");
                    return registerCompletion(c);
                }
                c.holder = holder;
                c.iface = iface;
                return registerCompletion(c);
            } catch (Throwable t) {
                Log.w(TAG, "LOC_PROXY remoteCallbackCreateFail=true");
                return registerCompletion(c);
            }
        }

        /** 登记 CAS 所有者并挂绝对时限兜底；任何构造失败都必须走到这里。 */
        private Completion registerCompletion(Completion c) {
            synchronized (mCompletionLock) {
                mCompletions.put(c.id, c);
            }
            try {
                long delay = Math.max(0L, c.deadlineElapsedMs
                        - android.os.SystemClock.elapsedRealtime());
                c.timeout = sRetireExecutor.schedule(
                        () -> retire(c, "timeout", null), delay, TimeUnit.MILLISECONDS);
            } catch (Throwable ignored) {
            }
            return c;
        }

        /**
         * 精确退休一次：确认、派发失败、注销、超时四条路径共用同一个 CAS。
         *
         * <p>P5-PROXY P1：确认、被抑制的陈旧投递与超时路径全部由 <b>CAS 胜出的唯一
         * 终结者</b> 负责向系统原始 {@code IRemoteCallback} 发送且只发送一次确认；
         * 失败者直接返回，绝不重复发送，也绝不让平台侧回调悬空。合成模式的
         * {@code forwardTo == null} 没有原生确认可发。</p>
         */
        private void retire(Completion c, String reason, Bundle result) {
            if (c == null || !c.done.compareAndSet(false, true)) {
                return;
            }
            if (c.timeout != null) {
                c.timeout.cancel(false);
                c.timeout = null;
            }
            synchronized (mCompletionLock) {
                if (mCompletions.get(c.id) == c) {
                    mCompletions.remove(c.id);
                }
            }
            boolean acked = false;
            if (c.forwardTo != null) {
                try {
                    Method m = c.forwardTo.getClass().getMethod("sendResult", Bundle.class);
                    m.invoke(c.forwardTo, result);
                    acked = true;
                } catch (Throwable t) {
                    Log.w(TAG, "LOC_PUSH callbackAckFail=true id=" + c.id);
                }
            }
            long total = mCompletionCount.incrementAndGet();
            Log.i(TAG, "LOC_PUSH callbackRetire id=" + c.id + " reason=" + reason
                    + " acked=" + acked + " total=" + total);
        }

        /** 确认路径：客体回执最先到达时由 CAS 胜出者转发给系统原始 callback。 */
        private void complete(Completion c, Bundle result) {
            retire(c, "confirmed", result);
        }

        /** 注销/退休某个注册时，精确退休它名下所有仍在飞的完成追踪。 */
        private void retireCompletions(Reg reg, String reason) {
            java.util.List<Completion> doomed = new java.util.ArrayList<>();
            synchronized (mCompletionLock) {
                for (Completion c : mCompletions.values()) {
                    if (c.reg == reg) {
                        doomed.add(c);
                    }
                }
            }
            for (Completion c : doomed) {
                retire(c, reason, null);
            }
        }

        private void maybeLogPush(int regs, int delivered) {
            long now = System.currentTimeMillis();
            if (now - mLastPushLogMs < 15000L) {
                return;
            }
            mLastPushLogMs = now;
            mLastDelivered = delivered;
            Log.i(TAG, "LOC_PUSH regs=" + regs + " delivered=" + mLastDelivered);
        }

        private boolean dropIfDead(Reg reg, Throwable t) {
            Throwable cause = t;
            for (int i = 0; i < 8 && cause != null; i++) {
                if (cause instanceof DeadObjectException
                        || cause.getClass().getName().contains("DeadObjectException")) {
                    finishReg(reg, "callback-dead");
                    Log.i(TAG, "LOC_PUSH callbackDead=true kind=" + reg.kind);
                    return true;
                }
                cause = cause.getCause();
            }
            return false;
        }

        // -------------------------------------------------------- providers

        /**
         * P5-PROXY P1：唯一一份 provider 属性表。
         *
         * <p>{@code getProviders(Criteria)}、{@code getBestProvider} 与
         * {@code getProviderProperties} 全部从这张表推导，绝不各写一套硬编码分支：
         * 功耗（POWER_LOW 不选高功耗 gps/fused）、计费（costAllowed=false 保留免计费
         * network）、精度、能力（高度/速度/方向）因此永远一致。</p>
         */
        private final class ProviderAttr {
            final String name;
            final boolean fineAccuracy;
            final int powerUsage;
            final boolean monetaryCost;
            final boolean altitude;
            final boolean speed;
            final boolean bearing;
            final boolean satellite;
            final boolean cell;
            final boolean network;

            ProviderAttr(String name, boolean fineAccuracy, int powerUsage,
                         boolean monetaryCost, boolean altitude, boolean speed,
                         boolean bearing, boolean satellite, boolean cell,
                         boolean network) {
                this.name = name;
                this.fineAccuracy = fineAccuracy;
                this.powerUsage = powerUsage;
                this.monetaryCost = monetaryCost;
                this.altitude = altitude;
                this.speed = speed;
                this.bearing = bearing;
                this.satellite = satellite;
                this.cell = cell;
                this.network = network;
            }

            boolean meets(Criteria c) {
                if (c == null) {
                    return true;
                }
                final int reqAccuracy = c.getAccuracy();
                if (reqAccuracy == Criteria.ACCURACY_FINE && !fineAccuracy) {
                    return false;
                }
                // P5-PROXY P1：ACCURACY_COARSE 是“精度上限阈值”，符合 Android
                // LocationProvider 语义——高精度（fine）提供者同样满足粗精度请求，
                // 绝不再把 fine 提供者从 coarse 结果里剔除。
                final int reqPower = c.getPowerRequirement();
                // NO_REQUIREMENT/POWER_ANY 与 POWER_HIGH 都不额外约束功耗。
                if (reqPower > 0 && reqPower < ProviderProperties.POWER_USAGE_HIGH
                        && powerUsage > reqPower) {
                    return false;
                }
                if (!c.isCostAllowed() && monetaryCost) {
                    return false;
                }
                if (c.isAltitudeRequired() && !altitude) {
                    return false;
                }
                if (c.isSpeedRequired() && !speed) {
                    return false;
                }
                if (c.isBearingRequired() && !bearing) {
                    return false;
                }
                return true;
            }
        }

        /** 顺序即 getBestProvider 的优先级顺序。 */
        private final ProviderAttr[] mProviderTable = {
                new ProviderAttr(VirtualLocationEngine.PROVIDER_GPS, true,
                        ProviderProperties.POWER_USAGE_HIGH, false,
                        true, true, true, true, false, false),
                // POWER_LOW 请求绝不选 fused：它聚合 GNSS，属高功耗。
                new ProviderAttr(VirtualLocationEngine.PROVIDER_FUSED, true,
                        ProviderProperties.POWER_USAGE_HIGH, false,
                        true, true, true, false, false, false),
                // network 在属性表中免计费（monetaryCost=false），因此 costAllowed=false
                // 必须保留它；它在精度上是 coarse、功耗最低。
                new ProviderAttr(VirtualLocationEngine.PROVIDER_NETWORK, false,
                        ProviderProperties.POWER_USAGE_LOW, false,
                        false, false, false, false, true, true),
                new ProviderAttr(VirtualLocationEngine.PROVIDER_PASSIVE, false,
                        ProviderProperties.POWER_USAGE_LOW, false,
                        false, false, false, false, false, false),
        };

        private ProviderAttr attrFor(String provider) {
            for (ProviderAttr a : mProviderTable) {
                if (a.name.equals(provider)) {
                    return a;
                }
            }
            return null;
        }

        private List<String> providersForCriteria(VirtualLocationEngine engine, Object[] args) {
            Criteria c = null;
            for (Object a : args == null ? new Object[0] : args) {
                if (a instanceof Criteria) {
                    c = (Criteria) a;
                    break;
                }
            }
            List<String> out = new ArrayList<>();
            for (ProviderAttr attr : mProviderTable) {
                if (!engine.hasProvider(attr.name)) {
                    continue;
                }
                if (attr.meets(c)) {
                    out.add(attr.name);
                }
            }
            return out;
        }

        private boolean isProviderEnabledForUser(VirtualLocationEngine engine, Object[] args) {
            String provider = firstString(args);
            if (!isCurrentUserArg(args)) {
                return false;
            }
            return engine.hasProvider(provider);
        }

        /**
         * P5-PROXY P1：isLocationEnabledForUser 与 isProviderEnabledForUser 共用同一份
         * 用户解析校验（当前用户 / 当前进程用户 / USER_CURRENT），绝不一边校验一边放行。
         */
        private boolean isLocationEnabledForUser(VirtualLocationEngine engine, Object[] args) {
            return engine != null && isCurrentUserArg(args);
        }

        /**
         * P5-PROXY P1：{@code isLocationEnabledForUser} 与
         * {@code isProviderEnabledForUser} 共用同一份用户解析规则。
         *
         * <p>{@code USER_CURRENT} 不允许被当作“通配”直接放行：必须先解析<b>真实前台
         * 用户</b>（ActivityManager.getCurrentUser()），再套用与本进程用户相同的比较
         * 规则。前台用户不可判定时 fail-closed 拒绝。</p>
         */
        private boolean isCurrentUserArg(Object[] args) {
            int userId = Integer.MIN_VALUE;
            for (Object a : args == null ? new Object[0] : args) {
                if (a instanceof Integer) {
                    userId = (Integer) a;
                    break;
                }
            }
            if (userId == Integer.MIN_VALUE) {
                return true;
            }
            final int procUser = android.os.Process.myUserHandle().hashCode();
            final int uidUser = android.os.UserHandle
                    .getUserHandleForUid(android.os.Process.myUid()).hashCode();
            int resolved = userId;
            if (userId == userCurrent()) {
                resolved = foregroundUser();
                if (resolved == Integer.MIN_VALUE) {
                    Log.w(TAG, "LOC_PROXY userResolveFail=true code=ERR_UNKNOWN:current_user");
                    return false;
                }
            }
            return resolved == procUser || resolved == uidUser;
        }

        /**
         * 真实前台用户：ActivityManager.getCurrentUser()。任何失败/不可判定返回
         * {@link Integer#MIN_VALUE}，调用方必须 fail-closed，绝不用本进程用户冒充。
         */
        private static int foregroundUser() {
            try {
                Object v = HiddenApi.callStatic("android.app.ActivityManager",
                        "getCurrentUser", new Class<?>[0]);
                if (v instanceof Integer) {
                    return (Integer) v;
                }
            } catch (Throwable t) {
                Log.w(TAG, "LOC_PROXY foregroundUserUnavailable=true");
            }
            return Integer.MIN_VALUE;
        }

        /** 读取 UserHandle.USER_CURRENT（@hide 常量），失败时使用平台固定值 -2。 */
        private static int userCurrent() {
            try {
                Object v = HiddenApi.getStaticField(
                        "android.os.UserHandle", "USER_CURRENT");
                if (v instanceof Integer) {
                    return (Integer) v;
                }
            } catch (Throwable ignored) {
            }
            return -2;
        }

        private String bestProvider(VirtualLocationEngine engine, Object[] args) {
            Criteria c = null;
            for (Object a : args == null ? new Object[0] : args) {
                if (a instanceof Criteria) {
                    c = (Criteria) a;
                    break;
                }
            }
            // P5-PROXY P1：严格只从 getProviders(Criteria) 的结果集合里挑选，
            // 绝不返回该集合已被策略剔除的 provider。
            List<String> candidates = providersForCriteria(engine, new Object[]{c});
            for (String p : candidates) {
                return p;
            }
            return null;
        }

        private ProviderProperties providerProperties(String provider) {
            ProviderAttr attr = attrFor(provider);
            if (attr == null) {
                return null;
            }
            return new ProviderProperties.Builder()
                    .setHasAltitudeSupport(attr.altitude)
                    .setHasSpeedSupport(attr.speed)
                    .setHasBearingSupport(attr.bearing)
                    .setHasSatelliteRequirement(attr.satellite)
                    .setHasCellRequirement(attr.cell)
                    .setHasNetworkRequirement(attr.network)
                    .setHasMonetaryCost(attr.monetaryCost)
                    .setPowerUsage(attr.powerUsage)
                    .setAccuracy(attr.fineAccuracy
                            ? ProviderProperties.ACCURACY_FINE
                            : ProviderProperties.ACCURACY_COARSE)
                    .build();
        }
    }

    // ------------------------------------------------------------ 反射工具

    /** 以 listener.asBinder() 为稳定身份键；非 Binder 回调退化为对象本身。 */
    private static Object keyFor(Object cb) {
        if (cb == null) {
            return null;
        }
        try {
            Method m = cb.getClass().getMethod("asBinder");
            Object binder = m.invoke(cb);
            if (binder != null) {
                return binder;
            }
        } catch (Throwable ignored) {
        }
        return cb;
    }

    private static long readLong(Object target, String method) {
        try {
            Method m = target.getClass().getMethod(method);
            Object v = m.invoke(target);
            return v instanceof Number ? ((Number) v).longValue() : 0L;
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static boolean implementsInterface(Class<?> c, String interfaceName) {
        while (c != null) {
            for (Class<?> i : c.getInterfaces()) {
                if (interfaceName.equals(i.getName())
                        || implementsInterface(i, interfaceName)) {
                    return true;
                }
            }
            c = c.getSuperclass();
        }
        return false;
    }

    private static String firstString(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object a : args) {
            if (a instanceof String) {
                return (String) a;
            }
        }
        return null;
    }

    private static Object findArg(Object[] args, String interfaceName) {
        if (args == null) {
            return null;
        }
        for (Object a : args) {
            if (a != null && implementsInterface(a.getClass(), interfaceName)) {
                return a;
            }
        }
        return null;
    }

    private static Object findArgByType(Object[] args, String className) {
        if (args == null) {
            return null;
        }
        for (Object a : args) {
            if (a == null) {
                continue;
            }
            for (Class<?> c = a.getClass(); c != null; c = c.getSuperclass()) {
                if (className.equals(c.getName())) {
                    return a;
                }
            }
        }
        return null;
    }

    private static boolean call(Object target, String name, Class<?>[] sig, Object... args) {
        if (target == null) {
            return false;
        }
        Method m = null;
        try {
            m = target.getClass().getMethod(name, sig);
        } catch (NoSuchMethodException ignored) {
        }
        if (m == null) {
            for (Class<?> c = target.getClass(); c != null && m == null; c = c.getSuperclass()) {
                try {
                    m = c.getDeclaredMethod(name, sig);
                    m.setAccessible(true);
                } catch (NoSuchMethodException ignored) {
                }
            }
        }
        if (m == null) {
            return false;
        }
        try {
            m.invoke(target, args);
            return true;
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof DeadObjectException
                    || cause.getClass().getName().contains("DeadObjectException")) {
                throw new CallbackDead(cause);
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    private static final class CallbackDead extends RuntimeException {
        CallbackDead(Throwable cause) {
            super(cause);
        }
    }
}
