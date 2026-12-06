package com.elegy.container.location;

import com.elegy.container.diag.DiagRecorder;

import android.content.Context;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiInfo;
import android.os.IBinder;
import android.os.IInterface;
import android.telephony.CellInfo;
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
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * phone（ITelephony）与 wifi（IWifiManager）的 API 31–36 代理。
 *
 * <p>P5-PROXY-2：安装时**先**捕获真正的原生 {@code IWifiManager}/{@code ITelephony}
 * 委托对象，之后才允许覆写 {@code ServiceManager.sCache} 或任何 Manager 字段。
 * 停用/清理 profile 时绝不把可能仍被旧 {@code WifiManager}/{@code TelephonyManager}
 * 持有的 wrapper 的原生 {@code mBase} 置空——wrapper 停用时干净透传到真实原生
 * {@code mBase}，并同步恢复原生缓存引用。</p>
 *
 * <p>Telephony 的 {@code sITelephony} 恢复/存活检测统一走
 * {@code ((IInterface) saved).asBinder().isBinderAlive()}，完整保留原生死亡通知与
 * 重连语义（绝不用 {@code saved instanceof IBinder}）。</p>
 *
 * <p>P5-PROXY-3：从槽位冷启动起常驻安装；无 profile 时走原生服务，只有已知的
 * Binder 调用方包名按真实 UID 修正。“先停用后启用”的 Wi-Fi/基站调用也能即时生效。</p>
 */
public final class WirelessBinderProxy {

    private static final String TAG = "Container";

    private static final Object sNativeLock = new Object();
    private static volatile NativeServices sNative;

    private WirelessBinderProxy() {
    }

    /**
     * 原生委托快照。必须在任何 ServiceManager.sCache 覆写之前捕获；任一系统服务
     * 瞬态缺失时整个快照返回 null，绝不缓存 null 委托或把半成品标记为已安装。
     *
     * <p>P5-PROXY-3：sCache / sITelephony / Manager.mService 的原始值不在本快照
     * 里缓存——每次安装尝试都由 PhoneControl/WifiControl 在写入前实时重读。</p>
     */
    private static final class NativeServices {
        final Object phoneRaw;
        final Object phoneBase;
        final Object wifiRaw;
        final Object wifiBase;

        NativeServices(Object phoneRaw, Object phoneBase, Object wifiRaw, Object wifiBase) {
            this.phoneRaw = phoneRaw;
            this.phoneBase = phoneBase;
            this.wifiRaw = wifiRaw;
            this.wifiBase = wifiBase;
        }
    }

    /**
     * P5-PROXY-4：一次重试请求的不可变快照。后到请求整体替换先前请求；worker
     * 只按入队时的 {@code (rt, store, gen)} 与当前代次判定有效性，绝不用共享
     * 布尔标记互相覆盖或误清。
     */
    private static final class PendingRetry {
        final GuestRuntime rt;
        final LocationProfileStore store;
        final long gen;

        PendingRetry(GuestRuntime rt, LocationProfileStore store, long gen) {
            this.rt = rt;
            this.store = store;
            this.gen = gen;
        }
    }

    private static final Object sInstallLock = new Object();
    private static GuestRuntime sInstalledRt;
    private static LocationProfileStore sInstalledStore;
    private static LocationProfileStore.Listener sInstalledListener;
    /** P5-PROXY-4：每次安装尝试与退休动作都推进，旧 listener 回调据此失效。 */
    private static long sInstallGen;
    private static long sInstalledGen = -1L;
    /** P5-PROXY-4：锁内交接的最新重试请求；null 表示没有待办。 */
    private static PendingRetry sPendingRetry;
    /** P5-PROXY-4：重试 worker 单飞标记。 */
    private static boolean sRetryInFlight;

    public static void install(GuestRuntime rt) {
        if (rt == null) {
            return;
        }
        synchronized (sInstallLock) {
            if (sInstalledRt == rt) {
                return;
            }
        }
        // 在 sInstallLock 之外取 Store：Store 构造可能进入 mApplyLock 并派发
        // seed，绝不能与等待 sInstallLock 的 listener 回调形成锁反转。
        LocationProfileStore store = LocationProfileStore.get(rt);
        synchronized (sInstallLock) {
            if (sInstalledRt == rt) {
                return;
            }
            if (sInstalledRt != null) {
                retireInstallationLocked(sInstalledRt);
            }
            NativeServices nativeSvc = captureNative(rt);
            if (nativeSvc == null) {
                // P5-PROXY-3：瞬态 null 不安装、不覆写缓存；后台持续重试直到成功。
                startCaptureRetryLocked(rt, store, sInstallGen);
                DiagRecorder.recordProxyFailureIfAbsent("WIRELESS", "native service unavailable");
                GuestRuntime.log("PROXY_WIRELESS deferred (native service unavailable)");
                return;
            }
            if (installLocked(rt, store, nativeSvc)) {
                return;
            }
            // P5-PROXY-3：部分发布已按 writtenByAttempt 精确回滚；快照同样作废，
            // 下一次重试必须重新获取存活原生接口与 Manager 字段。
            synchronized (sNativeLock) {
                sNative = null;
            }
            startCaptureRetryLocked(rt, store, sInstallGen);
        }
    }

    /** @return 该 GuestRuntime 的 phone/wifi 代理是否已真实安装完成。 */
    public static boolean isInstalled(GuestRuntime rt) {
        if (rt == null) {
            return false;
        }
        synchronized (sInstallLock) {
            return sInstalledRt == rt;
        }
    }

    private static boolean installLocked(GuestRuntime rt, LocationProfileStore store,
                                         NativeServices nativeSvc) {
        final long installGen = ++sInstallGen;
        PhoneControl phone = new PhoneControl(rt, store, nativeSvc);
        WifiControl wifi = new WifiControl(rt, store, nativeSvc);
        // P5-PROXY-3：在 phone 或 Wi-Fi 执行任何写入之前，一次性捕获两个服务的
        // 完整原始快照；任一快照失败都中止在零写入状态。
        try {
            phone.prepareAttempt();
            wifi.prepareAttempt();
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_WIRELESS_ATTEMPT_SNAPSHOT_FAIL " + t);
            phone.rollbackAttempt();
            wifi.rollbackAttempt();
            retireInstallationLocked(rt);
            return false;
        }
        // 冷启动即常驻安装干净透传包装器（disabled 也安装）；运行期由 handler
        // 动态读取 store.snapshot().isActive() 决定透传/合成。
        boolean phoneOk;
        try {
            phoneOk = phone.activate();
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, DiagRecorder.describe(t));
            phoneOk = false;
        }
        if (!phoneOk) {
            // P5-PROXY-3：phone 激活失败同样必须精确回滚它本次已发布的部分状态
            // （sCache 条目 / TelephonyManager.mService / linkToDeath），
            // 绝不留半套代理等待重试叠加。
            try {
                phone.rollbackAttempt();
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIRELESS_ROLLBACK_FAIL phone=false-source");
            }
            retireInstallationLocked(rt);
            GuestRuntime.log("PROXY_WIRELESS install incomplete phone=false"
                    + " rollback=phone");
            return false;
        }
        boolean wifiOk;
        try {
            wifiOk = wifi.activate();
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, DiagRecorder.describe(t));
            wifiOk = false;
        }
        if (!wifiOk) {
            // P5-PROXY-3：一个服务激活失败必须只回滚双方本次实际写入的字段
            // （sCache / TelephonyManager.sITelephony / Manager.mService），
            // 绝不留半套代理，也绝不撤销先前已成功安装的写入。
            try {
                phone.rollbackAttempt();
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIRELESS_ROLLBACK_FAIL phone=true");
            }
            try {
                wifi.rollbackAttempt();
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIRELESS_ROLLBACK_FAIL wifi=true");
            }
            retireInstallationLocked(rt);
            GuestRuntime.log("PROXY_WIRELESS install incomplete phone=true wifi=false"
                    + " rollback=phone");
            return false;
        }
        // P5-PROXY-3：两个服务都完成发布后、提交安装之前，必须同时复核两个 binder
        // 仍然存活；任一已死即整体回滚，绝不留“phone 已发布 / wifi 已死”的半套。
        if (!phone.isReady() || !wifi.isReady()) {
            try {
                phone.rollbackAttempt();
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIRELESS_ROLLBACK_FAIL phone=true");
            }
            try {
                wifi.rollbackAttempt();
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIRELESS_ROLLBACK_FAIL wifi=true");
            }
            retireInstallationLocked(rt);
            DiagRecorder.recordProxyStatus("WIRELESS", false, "phoneAlive=" + phone.isReady() + " wifiAlive=" + wifi.isReady());
            GuestRuntime.log("PROXY_WIRELESS install incomplete commit-recheck"
                    + " phoneAlive=" + phone.isReady() + " wifiAlive=" + wifi.isReady());
            return false;
        }
        // P5-PROXY-4：listener 与本次 installGen 绑定；reset/回滚推进代次并注销
        // 旧 listener，旧代次回调直接忽略，绝不否决新安装的确认。
        WirelessListener listener = new WirelessListener(rt, store, phone, wifi, installGen);
        sInstalledRt = rt;
        sInstalledGen = installGen;
        sInstalledStore = store;
        sInstalledListener = listener;
        try {
            store.addListener(listener);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_WIRELESS_LISTENER_ADD_FAIL");
            sInstalledRt = null;
            sInstalledGen = -1L;
            sInstalledStore = null;
            sInstalledListener = null;
            phone.rollbackAttempt();
            wifi.rollbackAttempt();
            retireInstallationLocked(rt);
            return false;
        }
        DiagRecorder.recordProxyStatus("WIRELESS", true, "");
        GuestRuntime.log("PROXY_WIRELESS mode=" + (store.isActive() ? "enabled" : "disabled")
                + " nativePhone=" + (nativeSvc.phoneBase != null)
                + " nativeWifi=" + (nativeSvc.wifiBase != null));
        return true;
    }

    /** P5-PROXY-4：绑定 installGen 的无线切换监听器。 */
    private static final class WirelessListener implements LocationProfileStore.Listener {
        private final GuestRuntime mRt;
        private final LocationProfileStore mStore;
        private final PhoneControl mPhone;
        private final WifiControl mWifi;
        private final long mInstallGen;

        WirelessListener(GuestRuntime rt, LocationProfileStore store,
                         PhoneControl phone, WifiControl wifi, long installGen) {
            mRt = rt;
            mStore = store;
            mPhone = phone;
            mWifi = wifi;
            mInstallGen = installGen;
        }

        @Override
        public String role() {
            return LocationProfileStore.Listener.ROLE_WIRELESS;
        }

        @Override
        public LocationProfileStore.Listener.Ack onProfileChanged(boolean active,
                                                                  long registryVersion) {
            // P5-PROXY-4：整个切换都在安装锁内完成；reset 推进 installGen 后，
            // 旧 listener 既不能再发布退休 controller，也不能否决新安装确认。
            synchronized (sInstallLock) {
                if (mInstallGen != sInstallGen
                        || sInstalledGen != mInstallGen
                        || sInstalledRt != mRt
                        || sInstalledListener != this) {
                    // P5-PROXY-4：已退休代次绝不能返回确认——dispatch 可能先取得
                    // 本引用、随后才移除；此时必须由当前代重新确认，否则
                    // LocationProfileStore 会把退休回调误当成 wireless 确认。
                    return LocationProfileStore.Listener.Ack.SKIPPED;
                }
                final boolean phoneOk;
                final boolean wifiOk;
                boolean phoneSwitched = false;
                boolean wifiSwitched = false;
                try {
                    if (active) {
                        phoneSwitched = mPhone.activate();
                        wifiSwitched = mWifi.activate();
                    } else {
                        phoneSwitched = mPhone.deactivate();
                        wifiSwitched = mWifi.deactivate();
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "PROXY_WIRELESS_SWITCH_THROW active=" + active);
                }
                phoneOk = phoneSwitched;
                wifiOk = wifiSwitched;
                if (!phoneOk || !wifiOk) {
                    Log.e(TAG, "PROXY_WIRELESS_SWITCH_FAIL active=" + active
                            + " phone=" + phoneOk + " wifi=" + wifiOk);
                    // P5-PROXY-3：仅回退本次切换实际写入的字段；常驻切换没有
                    // 新写入时保持先前成功的安装与死亡监听原样。
                    try {
                        mPhone.rollbackAttempt();
                    } catch (Throwable t) {
                        Log.w(TAG, "PROXY_WIRELESS_ROLLBACK_FAIL phone=true");
                    }
                    try {
                        mWifi.rollbackAttempt();
                    } catch (Throwable t) {
                        Log.w(TAG, "PROXY_WIRELESS_ROLLBACK_FAIL wifi=true");
                    }
                    // P5-PROXY-4：退休本代 listener 并推进 installGen，随后由
                    // 重试 worker 重新成对安装。
                    resetInstallationLocked(mRt, mStore, mInstallGen);
                    return LocationProfileStore.Listener.Ack.FAILED;
                }
                // P5-PROXY-2：仅当两个服务都已切换且 store 仍停在该精确版本时才
                // 明确确认；任何并发推进都如实回报未确认。
                if (mStore.snapshot().registryVersion != registryVersion) {
                    Log.w(TAG, "PROXY_WIRELESS_SWITCH_STALE expected=" + registryVersion);
                    return LocationProfileStore.Listener.Ack.FAILED;
                }
                return LocationProfileStore.Listener.Ack.CONFIRMED;
            }
        }
    }

    /**
     * P5-PROXY-4：推进 installGen 并主动注销/退休旧 listener。调用方持有
     * sInstallLock；此后旧代次的任何回调都只能被忽略。
     */
    private static void retireInstallationLocked(GuestRuntime rt) {
        if (rt != null && sInstalledRt != null && sInstalledRt != rt) {
            return;
        }
        sInstallGen++;
        LocationProfileStore.Listener old = sInstalledListener;
        LocationProfileStore oldStore = sInstalledStore;
        sInstalledListener = null;
        sInstalledStore = null;
        sInstalledGen = -1L;
        if (old != null && oldStore != null) {
            try {
                oldStore.removeListener(old);
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIRELESS_LISTENER_REMOVE_FAIL");
            }
        }
        if (sInstalledRt == null || sInstalledRt == rt) {
            sInstalledRt = null;
        }
        synchronized (sNativeLock) {
            sNative = null;
        }
    }

    /** P5-PROXY-4：失败后退休本代 listener、推进代次并请求重试。 */
    private static void resetInstallationLocked(GuestRuntime rt, LocationProfileStore store,
                                                long installGen) {
        if (sInstalledRt != rt || sInstalledGen != installGen) {
            return;
        }
        retireInstallationLocked(rt);
        GuestRuntime.log("PROXY_WIRELESS reset installed=false");
        startCaptureRetryLocked(rt, store, sInstallGen);
    }

    /**
     * P5-PROXY-4：锁内原子登记重试请求。请求整体替换先前请求；worker 已存在时
     * 由它的锁内循环直接执行最新请求，绝不丢请求，也绝不互相覆盖或误清。
     */
    private static void startCaptureRetryLocked(GuestRuntime rt, LocationProfileStore store,
                                                long gen) {
        if (rt == null || store == null) {
            return;
        }
        sPendingRetry = new PendingRetry(rt, store, gen);
        if (sRetryInFlight) {
            return;
        }
        sRetryInFlight = true;
        spawnRetryWorker();
    }

    private static void spawnRetryWorker() {
        Thread t = new Thread(WirelessBinderProxy::retryLoop, "container-wireless-retry");
        t.setDaemon(true);
        t.start();
    }

    private static void retryLoop() {
        boolean interrupted = false;
        boolean handoff = false;
        try {
            while (true) {
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    interrupted = true;
                    return;
                }
                synchronized (sInstallLock) {
                    final PendingRetry req = sPendingRetry;
                    if (req == null) {
                        return;
                    }
                    // P5-PROXY-4：只按入队时的 (rt, store, gen) 与当前代次判定
                    // 有效性；绝不用进程级 GuestRuntime.get() 误判 :locprobe 等
                    // 非全局单例 runtime。请求已被更新安装/请求取代时只撤销
                    // 自己这一份，绝不误清后到的 PendingRetry。
                    if (req.gen != sInstallGen || sInstalledRt == req.rt) {
                        if (sPendingRetry == req) {
                            sPendingRetry = null;
                        }
                        continue;
                    }
                    // P5-PROXY-3：未提交成功的快照立即作废，下一次重试必须重新
                    // 发现原生 Binder 与 Manager 字段，绝不复用失败的那一份。
                    boolean installed = false;
                    NativeServices ns = captureNative(req.rt);
                    if (ns != null) {
                        try {
                            installed = installLocked(req.rt, req.store, ns);
                        } catch (Throwable t) {
                            Log.w(TAG, "PROXY_WIRELESS_RETRY_FAIL " + t);
                        }
                    }
                    if (installed) {
                        if (sPendingRetry == req) {
                            sPendingRetry = null;
                            GuestRuntime.log("PROXY_WIRELESS retry installed");
                            return;
                        }
                        // 安装成功但已有更新请求：继续执行最新请求。
                        continue;
                    }
                    synchronized (sNativeLock) {
                        sNative = null;
                    }
                    // 安装失败已推进代次；把待办刷新到最新代次，绝不覆盖并发
                    // 写入的更新请求。
                    if (sPendingRetry == req) {
                        sPendingRetry = new PendingRetry(req.rt, req.store, sInstallGen);
                    }
                }
            }
        } finally {
            synchronized (sInstallLock) {
                sRetryInFlight = false;
                final PendingRetry req = sPendingRetry;
                if (!interrupted && req != null
                        && req.gen == sInstallGen && sInstalledRt != req.rt) {
                    // worker 退出前在锁内检查 pending；有请求则原线程状态机
                    // 直接交接给新 worker，绝不在退出窗口丢 retry。
                    sRetryInFlight = true;
                    handoff = true;
                }
            }
            if (handoff) {
                spawnRetryWorker();
            }
        }
    }

    private static NativeServices captureNative(GuestRuntime rt) {
        synchronized (sNativeLock) {
            // P5-PROXY-3：每个安装尝试都重新读取原生委托，绝不复用上一次的静态
            // 快照；sCache / sITelephony / Manager 字段的原始值另由各 Control 在
            // 写入前实时捕获。
            sNative = null;
            Object phoneRaw = service("phone");
            Object wifiRaw = service("wifi");
            // P5-PROXY-4：绝不允许把本进程的稳定包装器当原生委托捕获；一旦命中
            // （上个 GuestRuntime 遗留的 sCache 包装器），改用严格无缓存的裸查询。
            if (BinderProxies.isOwnWrapper(phoneRaw)) {
                Log.w(TAG, "PROXY_WIRELESS_CAPTURE_WRAPPER phone=true");
                phoneRaw = rawGetService("phone");
            }
            if (BinderProxies.isOwnWrapper(wifiRaw)) {
                Log.w(TAG, "PROXY_WIRELESS_CAPTURE_WRAPPER wifi=true");
                wifiRaw = rawGetService("wifi");
            }
            Object phoneBase = asInterface("com.android.internal.telephony.ITelephony", phoneRaw);
            Object wifiBase = asInterface("android.net.wifi.IWifiManager", wifiRaw);
            if (phoneRaw == null || phoneBase == null
                    || wifiRaw == null || wifiBase == null
                    || !isAlive(phoneBase) || !isAlive(wifiBase)
                    || !(phoneRaw instanceof IBinder) || !((IBinder) phoneRaw).isBinderAlive()
                    || !(wifiRaw instanceof IBinder) || !((IBinder) wifiRaw).isBinderAlive()) {
                Log.w(TAG, "PROXY_WIRELESS_CAPTURE_PENDING phone="
                        + (phoneBase != null) + " wifi=" + (wifiBase != null));
                return null;
            }
            sNative = new NativeServices(phoneRaw, phoneBase, wifiRaw, wifiBase);
            Log.i(TAG, "PROXY_WIRELESS native captured phone=" + (phoneBase != null)
                    + " wifi=" + (wifiBase != null));
            return sNative;
        }
    }

    private static Object service(String name) {
        try {
            return HiddenApi.callStatic("android.os.ServiceManager", "getService",
                    new Class<?>[]{String.class}, name);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, name + " · " + DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_WIRELESS_GET_SERVICE_FAIL " + name);
            return null;
        }
    }

    private static Object asInterface(String ifaceName, Object binder) {
        if (binder == null) {
            return null;
        }
        // P5-PROXY-4：必须在 asInterface 之前拒绝本进程自己的稳定包装器；
        // 否则会把代理自身当成原生委托，重连后形成自引用死循环。
        if (BinderProxies.isOwnWrapper(binder)) {
            Log.w(TAG, "PROXY_WIRELESS_AS_INTERFACE_OWN_WRAPPER " + ifaceName);
            return null;
        }
        try {
            Class<?> binderCls = Class.forName("android.os.IBinder");
            Class<?> stub = Class.forName(ifaceName + "$Stub");
            return stub.getMethod("asInterface", binderCls).invoke(null, binder);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, ifaceName + " · " + DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_WIRELESS_AS_INTERFACE_FAIL " + ifaceName);
            return null;
        }
    }

    /**
     * P5-PROXY-4：不经过 {@code ServiceManager.sCache} 的裸查询。
     *
     * <p>通过隐藏的 {@code ServiceManager.getIServiceManager().getService(name)} 直接
     * 向 servicemanager 要一个全新的原生 IBinder。全程<b>不删除</b> sCache 里的稳定
     * 包装器——已有持有者在服务短暂缺失期间不会失去代理，重连成功后包装器的动态
     * 委托自动指向新真身。</p>
     */
    /** P5-PROXY-4：缓存“可访问的 ServiceManagerProxy.getService”方法对象。 */
    private static volatile Method sRawGetMethod;

    private static Object rawGetService(String name) {
        try {
            Object sm = HiddenApi.callStatic("android.os.ServiceManager",
                    "getIServiceManager", new Class<?>[0]);
            if (sm != null) {
                Method m = accessibleRawGetMethod(sm);
                if (m != null) {
                    Object raw = m.invoke(sm, name);
                    if (raw != null) {
                        return raw;
                    }
                }
            }
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, name + " · " + DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_WIRELESS_RAW_GET_FAIL " + name);
        }
        // P5-PROXY-4：重连路径严格不走缓存。绝不回退 ServiceManager.getService()
        // （它会命中 sCache 里我们自己的稳定包装器，导致自重入）。
        return null;
    }

    /**
     * P5-PROXY-4：Android 16 的 {@code ServiceManagerProxy} 是非公开类，
     * 直接 invoke 其 {@code getService} 会抛 IllegalAccessException。这里在其声明类
     * （及父类）上取方法后先 {@code setAccessible(true)} 再缓存，telephony 与
     * Wi-Fi 两条重连路径共用同一个可访问解析器。
     */
    private static Method accessibleRawGetMethod(Object sm) {
        Method cached = sRawGetMethod;
        if (cached != null) {
            return cached;
        }
        if (sm == null) {
            return null;
        }
        for (Class<?> c = sm.getClass(); c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod("getService", String.class);
                m.setAccessible(true);
                sRawGetMethod = m;
                return m;
            } catch (NoSuchMethodException ignored) {
                // 继续向父类查找。
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIRELESS_RAW_GET_ACCESS_FAIL " + c.getName());
            }
        }
        try {
            Method m = sm.getClass().getMethod("getService", String.class);
            m.setAccessible(true);
            sRawGetMethod = m;
            return m;
        } catch (Throwable t) {
            Log.w(TAG, "PROXY_WIRELESS_RAW_GET_METHOD_FAIL");
            return null;
        }
    }

    // ------------------------------------------------------------ phone

    /** P5-PROXY-4：phone 与 wifi 共用同一套死亡异常识别。 */
    private static boolean isDead(Throwable t) {
        for (int i = 0; i < 6 && t != null; i++) {
            if (t instanceof android.os.DeadObjectException
                    || t.getClass().getName().contains("DeadObjectException")) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    private static final class PhoneControl {
        private final GuestRuntime mRt;
        private final LocationProfileStore mStore;
        private final Object mLock = new Object();
        private final String mIface = "com.android.internal.telephony.ITelephony";

        private boolean mActive;
        private int mGen;
        private Object mCurrentRaw;
        private Object mCurrentBase;
        private Object mProxy;
        private Object mWrapper;
        /** P5-PROXY-3：本次安装尝试在任何写入之前实时捕获的原始快照。 */
        private PhoneAttemptSnapshot mAttempt;
        private boolean mWroteCache;
        private boolean mWroteSITelephony;
        private boolean mWroteManagerService;
        /** P5-PROXY-3：本次安装/切换尝试实际写入过任一字段。 */
        private boolean mWroteByAttempt;
        private IBinder.DeathRecipient mDeath;
        /** P5-PROXY-3：mDeath 实际 link 的 binder 身份（回滚按它 unlink）。 */
        private Object mDeathTarget;
        private CellHandler mHandler;
        /** 服务短暂缺失：保留 cache wrapper，下次调用时按需重连。 */
        private boolean mNeedsRebind;

        /** 只记录本次尝试写入前的原始值，回滚不得使用上一次尝试的快照。 */
        private static final class PhoneAttemptSnapshot {
            final Map<String, Object> cache;
            final boolean hadCache;
            final Object cacheOriginal;
            final Object siTelephony;
            final Object manager;
            final java.lang.reflect.Field managerField;
            final Object managerService;

            PhoneAttemptSnapshot(Map<String, Object> cache, boolean hadCache,
                                 Object cacheOriginal, Object siTelephony,
                                 Object manager, java.lang.reflect.Field managerField,
                                 Object managerService) {
                this.cache = cache;
                this.hadCache = hadCache;
                this.cacheOriginal = cacheOriginal;
                this.siTelephony = siTelephony;
                this.manager = manager;
                this.managerField = managerField;
                this.managerService = managerService;
            }
        }

        PhoneControl(GuestRuntime rt, LocationProfileStore store, NativeServices nativeSvc) {
            mRt = rt;
            mStore = store;
            mCurrentRaw = nativeSvc != null ? nativeSvc.phoneRaw : null;
            mCurrentBase = nativeSvc != null ? nativeSvc.phoneBase : null;
        }

        boolean activate() {
            synchronized (mLock) {
                resetAttemptWritesLocked();
                if (mWrapper != null) {
                    // P5-PROXY-3/4：已安装包装器时本次切换不写任何字段，清空
                    // attempt 身份，失败回滚绝不能撤销先前已成功安装的写入。
                    mAttempt = null;
                    // P5-PROXY-4：已安装包装器但原生委托被清空/已死时，必须主动
                    // 重连获取新的存活 delegate，绝不能直接返回 false。
                    if (!isReady()) {
                        resolveLiveBaseLocked();
                    }
                    mActive = isReady();
                    return mActive;
                }
                if (mAttempt == null) {
                    // 安装入口已一次性预捕获；此处仅作为直接调用 activate 的兜底。
                    mAttempt = captureAttemptSnapshot();
                }
                if (resolveLiveBaseLocked() == null) {
                    DiagRecorder.recordProxyStatus("WIRELESS", false, "phone service unavailable");
                    GuestRuntime.log("PROXY_PHONE skipped (no phone service)");
                    return false;
                }
                mActive = true;
                mGen++;
                try {
                    installLocked();
                    return isReady();
                } catch (Throwable t) {
                    mActive = false;
                    DiagRecorder.recordProxyStatus("WIRELESS", false, "phone: " + t);
                    Log.e(TAG, "PROXY_PHONE_ACTIVATE_FAIL");
                    return false;
                }
            }
        }

        /**
         * P5-PROXY-3：在任何写入之前一次性捕获本次安装尝试的完整原始快照。
         * 任一项读取失败直接抛出，调用方在零写入状态下中止本次尝试。
         */
        void prepareAttempt() {
            synchronized (mLock) {
                resetAttemptWritesLocked();
                if (mWrapper == null) {
                    mAttempt = captureAttemptSnapshot();
                } else {
                    mAttempt = null;
                }
            }
        }

        boolean deactivate() {
            synchronized (mLock) {
                // P5-PROXY-2/3：停用不拆除常驻 wrapper、不清空原生基座、不丢死亡监听；
                // handler 会按 store 状态动态走原生 mCurrentBase。
                resetAttemptWritesLocked();
                mAttempt = null;
                mActive = false;
                Log.i(TAG, "PROXY_PHONE passthrough resident=true");
                return true;
            }
        }

        private void resetAttemptWritesLocked() {
            mWroteCache = false;
            mWroteSITelephony = false;
            mWroteManagerService = false;
            mWroteByAttempt = false;
        }

        /**
         * P5-PROXY-3：每次安装尝试在改写 sCache / sITelephony / Manager 字段之前，
         * 实时重新读取全部原始值。任何一项读取失败都抛错中止本次尝试，绝不带着
         * 过期快照继续发布缓存。
         */
        @SuppressWarnings("unchecked")
        private PhoneAttemptSnapshot captureAttemptSnapshot() {
            final Map<String, Object> cache;
            try {
                Object rawCache = HiddenApi.getStaticField(
                        "android.os.ServiceManager", "sCache");
                if (!(rawCache instanceof Map)) {
                    throw new IllegalStateException("cache not a map");
                }
                cache = (Map<String, Object>) rawCache;
            } catch (Throwable t) {
                throw new IllegalStateException("phone cache snapshot failed", t);
            }
            final boolean hadCache = cache.containsKey("phone");
            final Object cacheOriginal = cache.get("phone");
            final Object siTelephony;
            try {
                siTelephony = HiddenApi.getStaticField(
                        "android.telephony.TelephonyManager", "sITelephony");
            } catch (Throwable t) {
                throw new IllegalStateException("sITelephony snapshot failed", t);
            }
            Object manager = null;
            java.lang.reflect.Field managerField = null;
            Object managerService = null;
            try {
                manager = mRt.appContext.getSystemService(Context.TELEPHONY_SERVICE);
                if (manager != null) {
                    managerField = findField(manager.getClass(), "mService");
                    if (managerField != null) {
                        managerField.setAccessible(true);
                        managerService = managerField.get(manager);
                    }
                }
            } catch (Throwable t) {
                throw new IllegalStateException("telephony manager snapshot failed", t);
            }
            return new PhoneAttemptSnapshot(cache, hadCache, cacheOriginal,
                    siTelephony, manager, managerField, managerService);
        }

        private void installLocked() throws Exception {
            // P5-PROXY-3：快照由安装入口创建两个 Control 后、任何写入之前统一
            // 预捕获；此处只在直接调用时兜底，绝不在写了一半后重拍快照。
            if (mAttempt == null) {
                mAttempt = captureAttemptSnapshot();
            }
            if (!isAlive(mCurrentBase) || !(mCurrentRaw instanceof IBinder)
                    || !((IBinder) mCurrentRaw).isBinderAlive()) {
                throw new IllegalStateException("phone service unavailable");
            }
            // P5-PROXY-4：先成功 linkToDeath，再发布基座/缓存。失败时 sCache 与
            // mProxy/mWrapper 均保持原状，调用方会继续重试。
            final int linkGen = mGen;
            final IBinder.DeathRecipient death = () -> onServiceDied(linkGen);
            // P5-PROXY-3：link 之前先登记待解绑的 recipient 与目标 binder；即使
            // 后续构造 wrapper 失败，rollback 也能精确 unlink，绝不丢死亡监听。
            mDeath = death;
            mDeathTarget = mCurrentRaw;
            try {
                ((IBinder) mCurrentRaw).linkToDeath(death, 0);
            } catch (Throwable t) {
                mDeath = null;
                mDeathTarget = null;
                throw t;
            }
            if (!((IBinder) mCurrentRaw).isBinderAlive()) {
                throw new IllegalStateException("phone binder dead after link");
            }
            Class<?> ifaceCls = Class.forName(mIface);
            if (mHandler == null) {
                mHandler = new CellHandler(this, mStore);
            }
            Object proxy = Proxy.newProxyInstance(ifaceCls.getClassLoader(),
                    new Class<?>[]{ifaceCls}, mHandler);
            // P5-PROXY-4：稳定包装器 + 动态委托——重连只更新 mCurrentRaw，包装器
            // 自身永远解析“当前最新存活”的原生 binder。
            Object wrapper = BinderProxies.wrapBinder(mCurrentRaw, proxy, mIface,
                    this::currentRawBinder);
            // P5-PROXY-3：先把这次安装的回滚身份（wrapper 身份 + death recipient）
            // 登记好，再改写任何 Manager/sCache——即使中途抛异常，rollback 也能
            // 精确识别并撤销“我们发布的那一份”，绝不误删原生条目。
            mProxy = proxy;
            mWrapper = wrapper;
            mDeath = death;
            mNeedsRebind = false;
            // 1) 已实例化 TelephonyManager 的 mService：只写本次快照捕获到的字段。
            if (mAttempt.managerField != null) {
                try {
                    mAttempt.managerField.set(mAttempt.manager, proxy);
                } catch (Throwable t) {
                    throw new IllegalStateException("phone manager patch failed", t);
                }
                mWroteManagerService = true;
                mWroteByAttempt = true;
            }
            // 2) ServiceManager.sCache 的 phone 条目。
            try {
                mAttempt.cache.put("phone", wrapper);
            } catch (Throwable t) {
                throw new IllegalStateException("phone cache publish failed", t);
            }
            mWroteCache = true;
            mWroteByAttempt = true;
            // 3) 只清空接口缓存，让 TelephonyManager 重新经 ServiceManager 解析到
            // 包装 binder；绝不把 Java Proxy 直接塞进原生静态字段。
            try {
                HiddenApi.setStaticField("android.telephony.TelephonyManager",
                        "sITelephony", null);
            } catch (Throwable t) {
                throw new IllegalStateException("sITelephony reset failed", t);
            }
            mWroteSITelephony = true;
            mWroteByAttempt = true;
            GuestRuntime.log("PROXY_PHONE installed linkToDeath=true");
        }

        /**
         * P5-PROXY-4：phone 服务死亡后，解析新 ITelephony 并校验 asBinder 存活，
         * 先成功 linkToDeath，才发布新的 mCurrentRaw/mCurrentBase。新服务短暂缺失
         * 时只保留 sCache 包装器等待重试，已死的旧 binder/delegate 立即清空。
         */
        private void onServiceDied(int gen) {
            synchronized (mLock) {
                if (gen != mGen) {
                    return;
                }
                Log.w(TAG, "PROXY_PHONE_SERVICE_DIED rebind begin");
                // P5-PROXY-4：旧 binder 与 interface delegate 已经死亡，先彻底清空；
                // 重连失败时绝不保留它，invokeBase / currentRawBinder 也就无法重新
                // 选中旧对象，只能使用新验证存活的 delegate。
                mCurrentRaw = null;
                mCurrentBase = null;
                Object newRaw = null;
                Object newBase = null;
                try {
                    newRaw = rawGetService("phone");
                    newBase = asInterface(mIface, newRaw);
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_PHONE_REBIND_LOOKUP_FAIL");
                }
                if (!isAlive(newBase) || !(newRaw instanceof IBinder)
                        || !((IBinder) newRaw).isBinderAlive()) {
                    mNeedsRebind = true;
                    Log.w(TAG, "PROXY_PHONE_REBIND_PENDING keepWrapper="
                            + (mWrapper != null));
                    return;
                }
                final int newGen = gen + 1;
                final IBinder.DeathRecipient death = () -> onServiceDied(newGen);
                // P5-PROXY-3：先登记 recipient 与目标 binder，再执行 link。
                mDeath = death;
                mDeathTarget = newRaw;
                try {
                    ((IBinder) newRaw).linkToDeath(death, 0);
                } catch (Throwable t) {
                    // linkToDeath 失败：中止发布，继续保留包装器等待重试。
                    mDeath = null;
                    mDeathTarget = null;
                    mNeedsRebind = true;
                    Log.w(TAG, "PROXY_PHONE_REBIND_LINK_FAIL keepWrapper="
                            + (mWrapper != null));
                    return;
                }
                if (!((IBinder) newRaw).isBinderAlive()) {
                    try {
                        ((IBinder) newRaw).unlinkToDeath(death, 0);
                    } catch (Throwable ignored) {
                    }
                    mDeath = null;
                    mDeathTarget = null;
                    mNeedsRebind = true;
                    return;
                }
                // 发布点：linkToDeath 已成功，且新委托仍存活。
                mCurrentRaw = newRaw;
                mCurrentBase = newBase;
                mGen = newGen;
                mDeath = death;
                mNeedsRebind = false;
                Log.i(TAG, "PROXY_PHONE_REBIND ok=true keepWrapper="
                        + (mWrapper != null));
            }
        }

        /**
         * P5-PROXY-4：activate()、invokeBase() 与动态委托解析共用的唯一存活
         * delegate 解析器。已清空/已死时主动重连；返回前必须再次校验
         * asBinder().isBinderAlive()，绝不把替换得到的死对象当成功。
         */
        private Object resolveLiveBaseLocked() {
            if (mNeedsRebind || mCurrentBase == null || !isAlive(mCurrentBase)
                    || !(mCurrentRaw instanceof IBinder)
                    || !((IBinder) mCurrentRaw).isBinderAlive()) {
                if (mWrapper != null) {
                    // 已有安装态：走完整的重连 + 新 death recipient 路径。
                    onServiceDied(mGen);
                } else {
                    // 首次安装前没有旧 death 需要替换：只解析存活 delegate，
                    // linkToDeath 统一交给 installLocked。
                    mCurrentRaw = null;
                    mCurrentBase = null;
                    Object newRaw = null;
                    Object newBase = null;
                    try {
                        newRaw = rawGetService("phone");
                        newBase = asInterface(mIface, newRaw);
                    } catch (Throwable t) {
                        Log.w(TAG, "PROXY_PHONE_RESOLVE_FAIL");
                    }
                    if (isAlive(newBase) && newRaw instanceof IBinder
                            && ((IBinder) newRaw).isBinderAlive()) {
                        mCurrentRaw = newRaw;
                        mCurrentBase = newBase;
                        mNeedsRebind = false;
                    } else {
                        mNeedsRebind = true;
                    }
                }
            }
            if (isAlive(mCurrentBase) && mCurrentRaw instanceof IBinder
                    && ((IBinder) mCurrentRaw).isBinderAlive()) {
                return mCurrentBase;
            }
            return null;
        }

        /** P5-PROXY-3：提交前复核 phone 原生基座仍然存活。 */
        boolean isReady() {
            synchronized (mLock) {
                return !mNeedsRebind && isAlive(mCurrentBase)
                        && (mCurrentRaw instanceof IBinder)
                        && ((IBinder) mCurrentRaw).isBinderAlive();
            }
        }

        /** 动态委托解析器：返回当前存活的原生 phone binder。 */
        private Object currentRawBinder() {
            synchronized (mLock) {
                if (resolveLiveBaseLocked() == null) {
                    return null;
                }
                return mCurrentRaw;
            }
        }

        /**
         * P5-PROXY-3：只撤销该次安装尝试实际写入的字段；每一项都做身份复核，
         * 已被其它路径替换的值绝不覆盖。常驻安装后的切换尝试没有写任何字段，
         * 失败时直接保留先前已成功安装的 wrapper 与死亡监听。
         */
        void rollbackAttempt() {
            synchronized (mLock) {
                rollbackLocked();
            }
        }

        private void rollbackLocked() {
            if (!mWroteByAttempt && mAttempt == null) {
                // 切换/停用没有发起安装写入：绝不拆除先前已成功安装的状态。
                return;
            }
            final PhoneAttemptSnapshot attempt = mAttempt;
            final Object proxy = mProxy;
            final Object wrapper = mWrapper;
            // P5-PROXY-3：精确回滚 linkToDeath——按“实际 link 的 binder 身份”
            // 撤销本次死亡监听，绝不留孤儿回调。
            if (mDeath != null && mDeathTarget instanceof IBinder) {
                try {
                    ((IBinder) mDeathTarget).unlinkToDeath(mDeath, 0);
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_PHONE_UNLINK_FAIL");
                }
                mDeath = null;
                mDeathTarget = null;
            }
            if (attempt != null && mWroteManagerService
                    && attempt.managerField != null) {
                try {
                    if (attempt.managerField.get(attempt.manager) == proxy) {
                        attempt.managerField.set(attempt.manager,
                                attempt.managerService);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_PHONE_MANAGER_ROLLBACK_FAIL");
                }
            }
            if (attempt != null && mWroteCache) {
                try {
                    Object now = attempt.cache.get("phone");
                    if (now == wrapper || now == proxy) {
                        if (attempt.hadCache) {
                            attempt.cache.put("phone", attempt.cacheOriginal);
                        } else {
                            attempt.cache.remove("phone");
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_PHONE_RESTORE_FAIL " + t);
                }
            }
            if (attempt != null && mWroteSITelephony) {
                try {
                    // 只有字段仍是本次写入的 null 才恢复，避免覆盖后来者。
                    Object now = HiddenApi.getStaticField(
                            "android.telephony.TelephonyManager", "sITelephony");
                    if (now == null) {
                        Object restore = null;
                        Object saved = attempt.siTelephony;
                        if (saved instanceof IInterface) {
                            IBinder binder = ((IInterface) saved).asBinder();
                            if (binder != null && binder.isBinderAlive()) {
                                restore = saved;
                            }
                        }
                        HiddenApi.setStaticField("android.telephony.TelephonyManager",
                                "sITelephony", restore);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_PHONE_SITEL_RESTORE_FAIL " + t);
                }
            }
            mProxy = null;
            mWrapper = null;
            mActive = false;
            mAttempt = null;
            mWroteCache = false;
            mWroteSITelephony = false;
            mWroteManagerService = false;
            mWroteByAttempt = false;
            GuestRuntime.log("PROXY_PHONE rollback resident=false");
        }

        Object invokeBase(Method method, Object[] args) throws Throwable {
            Object base;
            int gen;
            synchronized (mLock) {
                // P5-PROXY-4：调用重试与 activate 共用同一个解析器；返回的替换
                // delegate 已在解析器内部通过 isBinderAlive()/存活校验。
                base = resolveLiveBaseLocked();
                gen = mGen;
            }
            if (base == null) {
                throw new IllegalStateException("phone service unavailable");
            }
            switch (method.getName()) {
                case "getAllCellInfo":
                case "getCellLocation":
                case "requestCellInfoUpdate":
                case "getNetworkTypeForSubscriber":
                case "getDataNetworkTypeForSubscriber":
                case "getVoiceNetworkTypeForSubscriber":
                case "getServiceStateForSubscriber":
                    args = BinderProxies.callerPackageBeforeTag(mRt, method, args);
                    break;
            }
            try {
                return method.invoke(base, args);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (isDead(cause)) {
                    // 按需重试：死亡后重新解析；新服务未就绪时如实失败。
                    Object replacement;
                    synchronized (mLock) {
                        if (mCurrentBase == base) {
                            onServiceDied(gen);
                        }
                        replacement = resolveLiveBaseLocked();
                    }
                    if (replacement != null) {
                        try {
                            return method.invoke(replacement, args);
                        } catch (InvocationTargetException e2) {
                            throw e2.getCause() != null ? e2.getCause() : e2;
                        }
                    }
                }
                throw cause;
            }
        }
    }

    // ------------------------------------------------------------ wifi

    private static final class WifiControl {
        private final GuestRuntime mRt;
        private final LocationProfileStore mStore;
        private final Object mLock = new Object();
        private final String mIface = "android.net.wifi.IWifiManager";

        private boolean mActive;
        private int mGen;
        private Object mCurrentRaw;
        private Object mCurrentBase;
        private IBinder.DeathRecipient mDeath;
        /** P5-PROXY-3：mDeath 实际 link 的 binder 身份（回滚按它 unlink）。 */
        private Object mDeathTarget;
        /** P5-PROXY-4：服务死亡/入口复核时发现需要重连；重连成功前绝不发布新基座。 */
        private boolean mNeedsRebind;
        private Object mProxy;
        private Object mWrapper;
        /** P5-PROXY-3：本次安装尝试在任何写入之前实时捕获的原始快照。 */
        private WifiAttemptSnapshot mAttempt;
        private boolean mWroteCache;
        private boolean mWroteManagerService;
        /** P5-PROXY-3：本次安装/切换尝试实际写入过任一字段。 */
        private boolean mWroteByAttempt;

        private static final class WifiAttemptSnapshot {
            final Map<String, Object> cache;
            final boolean hadCache;
            final Object cacheOriginal;
            final Object manager;
            final java.lang.reflect.Field managerField;
            final Object managerService;

            WifiAttemptSnapshot(Map<String, Object> cache, boolean hadCache,
                                Object cacheOriginal, Object manager,
                                java.lang.reflect.Field managerField,
                                Object managerService) {
                this.cache = cache;
                this.hadCache = hadCache;
                this.cacheOriginal = cacheOriginal;
                this.manager = manager;
                this.managerField = managerField;
                this.managerService = managerService;
            }
        }

        WifiControl(GuestRuntime rt, LocationProfileStore store, NativeServices nativeSvc) {
            mRt = rt;
            mStore = store;
            mCurrentRaw = nativeSvc != null ? nativeSvc.wifiRaw : null;
            mCurrentBase = nativeSvc != null ? nativeSvc.wifiBase : null;
        }

        boolean activate() {
            synchronized (mLock) {
                resetAttemptWritesLocked();
                if (mWrapper != null) {
                    // P5-PROXY-3：常驻安装后的切换尝试不写字段；失败回滚绝不
                    // 撤销先前已成功安装的 Manager/cache 写入。
                    mAttempt = null;
                    // P5-PROXY-2/4：包装器已存在时也必须复核当前原生基座存活；
                    // 已清空/已死先主动重连，仍失败则如实回报未安装。
                    if (!isReady()) {
                        resolveLiveBaseLocked();
                    }
                    mActive = isReady();
                    return mActive;
                }
                if (mAttempt == null) {
                    // 安装入口已一次性预捕获；此处仅作为直接调用 activate 的兜底。
                    mAttempt = captureAttemptSnapshot();
                }
                if (resolveLiveBaseLocked() == null) {
                    DiagRecorder.recordProxyStatus("WIRELESS", false, "wifi service unavailable");
                    GuestRuntime.log("PROXY_WIFI skipped (no wifi service)");
                    return false;
                }
                try {
                    mActive = installLocked();
                    return mActive && isReady();
                } catch (Throwable t) {
                    mActive = false;
                    // P5-PROXY-3：安装中途失败必须立即回滚本次已发布的部分状态。
                    rollbackLocked();
                    DiagRecorder.recordProxyStatus("WIRELESS", false, "wifi: " + t);
                    Log.e(TAG, "PROXY_WIFI_ACTIVATE_FAIL");
                    return false;
                }
            }
        }

        /**
         * P5-PROXY-3：在任何写入之前一次性捕获本次安装尝试的完整原始快照。
         * 任一项读取失败直接抛出，调用方在零写入状态下中止本次尝试。
         */
        void prepareAttempt() {
            synchronized (mLock) {
                resetAttemptWritesLocked();
                if (mWrapper == null) {
                    mAttempt = captureAttemptSnapshot();
                } else {
                    mAttempt = null;
                }
            }
        }

        boolean deactivate() {
            synchronized (mLock) {
                // 常驻透传包装：停用只切 handler 分支，不撤销 Manager/cache 字段。
                resetAttemptWritesLocked();
                mAttempt = null;
                mActive = false;
                Log.i(TAG, "PROXY_WIFI passthrough resident=true");
                return true;
            }
        }

        private void resetAttemptWritesLocked() {
            mWroteCache = false;
            mWroteManagerService = false;
            mWroteByAttempt = false;
        }

        /**
         * P5-PROXY-3：本次尝试写入前的实时快照。sCache 与 WifiManager.mService
         * 都在这里重新读取，绝不复用 captureNative 的静态缓存值。
         */
        @SuppressWarnings("unchecked")
        private WifiAttemptSnapshot captureAttemptSnapshot() {
            final Map<String, Object> cache;
            try {
                Object rawCache = HiddenApi.getStaticField(
                        "android.os.ServiceManager", "sCache");
                if (!(rawCache instanceof Map)) {
                    throw new IllegalStateException("cache not a map");
                }
                cache = (Map<String, Object>) rawCache;
            } catch (Throwable t) {
                throw new IllegalStateException("wifi cache snapshot failed", t);
            }
            final boolean hadCache = cache.containsKey("wifi");
            final Object cacheOriginal = cache.get("wifi");
            final Object manager;
            final java.lang.reflect.Field managerField;
            final Object managerService;
            try {
                manager = mRt.appContext.getSystemService(Context.WIFI_SERVICE);
                if (manager == null) {
                    throw new IllegalStateException("wifi manager unavailable");
                }
                managerField = findField(manager.getClass(), "mService");
                if (managerField == null) {
                    throw new IllegalStateException("wifi manager field unavailable");
                }
                managerField.setAccessible(true);
                managerService = managerField.get(manager);
            } catch (Throwable t) {
                throw new IllegalStateException("wifi manager snapshot failed", t);
            }
            return new WifiAttemptSnapshot(cache, hadCache, cacheOriginal,
                    manager, managerField, managerService);
        }

        private boolean installLocked() throws Exception {
            // P5-PROXY-3：快照由安装入口创建两个 Control 后、任何写入之前统一
            // 预捕获；此处只在直接调用时兜底，绝不在写了一半后重拍快照。
            if (mAttempt == null) {
                mAttempt = captureAttemptSnapshot();
            }
            // P5-PROXY-3：提交前复验 Wi-Fi 原生 Binder 仍存活；已死立即中止，绝不发布。
            if (!(mCurrentRaw instanceof IBinder) || mCurrentBase == null
                    || !isAlive(mCurrentBase)
                    || !((IBinder) mCurrentRaw).isBinderAlive()) {
                Log.w(TAG, "PROXY_WIFI_NATIVE_DEAD");
                return false;
            }
            // P5-PROXY-3：先登记 death recipient 与目标 binder，再 link；这样即使
            // 后续 wrapper/Manager 发布失败，rollback 也能精确 unlink。
            final int linkGen = mGen;
            final IBinder.DeathRecipient death = () -> onServiceDied(linkGen);
            mDeath = death;
            mDeathTarget = mCurrentRaw;
            try {
                ((IBinder) mCurrentRaw).linkToDeath(death, 0);
            } catch (Throwable t) {
                mDeath = null;
                mDeathTarget = null;
                throw t;
            }
            if (!((IBinder) mCurrentRaw).isBinderAlive()) {
                throw new IllegalStateException("wifi binder dead after link");
            }
            Class<?> ifaceCls = Class.forName(mIface);
            Object proxy = Proxy.newProxyInstance(ifaceCls.getClassLoader(),
                    new Class<?>[]{ifaceCls}, new WifiHandler(this, mStore));
            // P5-PROXY-4：稳定包装器 + 动态委托——Wi-Fi 死亡/重连只更新
            // mCurrentRaw，包装器自身永远解析“当前最新存活”的原生 binder。
            Object wrapper = BinderProxies.wrapBinder(mCurrentRaw, proxy, mIface,
                    this::currentRawBinder);
            // P5-PROXY-3：回滚身份必须先登记，之后才允许改写 Manager 字段与 sCache。
            mProxy = proxy;
            mWrapper = wrapper;
            mDeath = death;
            mNeedsRebind = false;
            // 1) 已实例化 WifiManager 的 mService：只写本次实时捕获的字段。
            try {
                mAttempt.managerField.set(mAttempt.manager, proxy);
            } catch (Throwable t) {
                throw new IllegalStateException("wifi manager patch failed", t);
            }
            mWroteManagerService = true;
            mWroteByAttempt = true;
            // 2) ServiceManager.sCache 的 wifi 条目。
            try {
                mAttempt.cache.put("wifi", wrapper);
            } catch (Throwable t) {
                throw new IllegalStateException("wifi cache publish failed", t);
            }
            mWroteCache = true;
            mWroteByAttempt = true;
            // P5-PROXY-3：发布瞬间再复验一次存活；Wi-Fi Binder 若已死立即中止，
            // 由调用方的 rollback 精确恢复 Manager 字段与 sCache 条目。
            if (!isAlive(mCurrentBase)
                    || !(mCurrentRaw instanceof IBinder)
                    || !((IBinder) mCurrentRaw).isBinderAlive()) {
                throw new IllegalStateException("wifi binder died during install");
            }
            GuestRuntime.log("PROXY_WIFI installed nativeCaptured=true");
            return true;
        }

        /**
         * P5-PROXY-4：Wi-Fi 服务死亡后，用无缓存解析器取新 IBinder，先 linkToDeath
         * 成功再发布；短暂缺失时保留包装器等待下一次入口自动重连。
         */
        private void onServiceDied(int gen) {
            synchronized (mLock) {
                if (gen != mGen) {
                    return;
                }
                Log.w(TAG, "PROXY_WIFI_SERVICE_DIED rebind begin");
                Object newRaw = rawGetService("wifi");
                Object newBase = asInterface(mIface, newRaw);
                if (!isAlive(newBase) || !(newRaw instanceof IBinder)
                        || !((IBinder) newRaw).isBinderAlive()) {
                    // P5-PROXY-4：查找失败立即清空已死的旧 delegate，绝不让
                    // invokeBase 继续调用已死亡的旧对象；下一次入口会重新查找。
                    mCurrentRaw = null;
                    mCurrentBase = null;
                    mNeedsRebind = true;
                    Log.w(TAG, "PROXY_WIFI_REBIND_PENDING keepWrapper="
                            + (mWrapper != null));
                    return;
                }
                final int newGen = gen + 1;
                final IBinder.DeathRecipient death = () -> onServiceDied(newGen);
                // P5-PROXY-3：先登记 recipient 与目标 binder，再执行 link。
                mDeath = death;
                mDeathTarget = newRaw;
                try {
                    ((IBinder) newRaw).linkToDeath(death, 0);
                } catch (Throwable t) {
                    mDeath = null;
                    mDeathTarget = null;
                    mCurrentRaw = null;
                    mCurrentBase = null;
                    mNeedsRebind = true;
                    Log.w(TAG, "PROXY_WIFI_REBIND_LINK_FAIL keepWrapper="
                            + (mWrapper != null));
                    return;
                }
                if (!((IBinder) newRaw).isBinderAlive()) {
                    try {
                        ((IBinder) newRaw).unlinkToDeath(death, 0);
                    } catch (Throwable ignored) {
                    }
                    mDeath = null;
                    mDeathTarget = null;
                    mCurrentRaw = null;
                    mCurrentBase = null;
                    mNeedsRebind = true;
                    return;
                }
                mCurrentRaw = newRaw;
                mCurrentBase = newBase;
                mGen = newGen;
                mDeath = death;
                mNeedsRebind = false;
                Log.i(TAG, "PROXY_WIFI_REBIND ok=true keepWrapper="
                        + (mWrapper != null));
            }
        }

        /** P5-PROXY-4：与 activate/调用重试共用的唯一存活 delegate 解析器。 */
        private Object resolveLiveBaseLocked() {
            if (mNeedsRebind || mCurrentBase == null || !isAlive(mCurrentBase)
                    || !(mCurrentRaw instanceof IBinder)
                    || !((IBinder) mCurrentRaw).isBinderAlive()) {
                if (mWrapper != null) {
                    onServiceDied(mGen);
                } else {
                    mCurrentRaw = null;
                    mCurrentBase = null;
                    Object newRaw = null;
                    Object newBase = null;
                    try {
                        newRaw = rawGetService("wifi");
                        newBase = asInterface(mIface, newRaw);
                    } catch (Throwable t) {
                        Log.w(TAG, "PROXY_WIFI_RESOLVE_FAIL");
                    }
                    if (isAlive(newBase) && newRaw instanceof IBinder
                            && ((IBinder) newRaw).isBinderAlive()) {
                        mCurrentRaw = newRaw;
                        mCurrentBase = newBase;
                        mNeedsRebind = false;
                    } else {
                        mNeedsRebind = true;
                    }
                }
            }
            if (isAlive(mCurrentBase) && mCurrentRaw instanceof IBinder
                    && ((IBinder) mCurrentRaw).isBinderAlive()) {
                return mCurrentBase;
            }
            return null;
        }

        /** 动态委托解析：返回当前存活的原生 wifi binder。 */
        private Object currentRawBinder() {
            synchronized (mLock) {
                if (resolveLiveBaseLocked() == null) {
                    return null;
                }
                return mCurrentRaw;
            }
        }

        /** 是否仍有可用的原生 Wi-Fi 基座（提交前复核用）。 */
        boolean isReady() {
            synchronized (mLock) {
                return isAlive(mCurrentBase) && (mCurrentRaw instanceof IBinder)
                        && ((IBinder) mCurrentRaw).isBinderAlive();
            }
        }

        /**
         * P5-PROXY-3：只撤销本次安装尝试实际写入的字段。常驻安装后的切换
         * 没有写任何字段，失败时保留先前已成功安装的 Manager/cache 写入。
         */
        void rollbackAttempt() {
            synchronized (mLock) {
                rollbackLocked();
            }
        }

        private void rollbackLocked() {
            if (!mWroteByAttempt && mAttempt == null) {
                // 切换/停用没有发起安装写入：绝不拆除先前已成功安装的状态。
                return;
            }
            final WifiAttemptSnapshot attempt = mAttempt;
            final Object proxy = mProxy;
            final Object wrapper = mWrapper;
            // P5-PROXY-3：按实际 link 的 binder 身份精确回滚 linkToDeath，
            // 绝不留孤儿死亡回调。
            if (mDeath != null && mDeathTarget instanceof IBinder) {
                try {
                    ((IBinder) mDeathTarget).unlinkToDeath(mDeath, 0);
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_WIFI_UNLINK_FAIL");
                }
                mDeath = null;
                mDeathTarget = null;
            }
            if (attempt != null && mWroteManagerService) {
                try {
                    if (attempt.managerField.get(attempt.manager) == proxy) {
                        attempt.managerField.set(attempt.manager,
                                attempt.managerService);
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_WIFI_MANAGER_RESTORE_FAIL " + t);
                }
            }
            if (attempt != null && mWroteCache) {
                try {
                    Object now = attempt.cache.get("wifi");
                    if (now == wrapper || now == proxy) {
                        // 精确恢复原条目（原本不存在则删除）。
                        if (attempt.hadCache) {
                            attempt.cache.put("wifi", attempt.cacheOriginal);
                        } else {
                            attempt.cache.remove("wifi");
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_WIFI_RESTORE_FAIL " + t);
                }
            }
            mProxy = null;
            mWrapper = null;
            mActive = false;
            mAttempt = null;
            mWroteCache = false;
            mWroteManagerService = false;
            mWroteByAttempt = false;
            GuestRuntime.log("PROXY_WIFI rollback resident=false");
        }

        Object invokeBase(Method method, Object[] args) throws Throwable {
            Object base;
            int gen;
            synchronized (mLock) {
                base = resolveLiveBaseLocked();
                gen = mGen;
            }
            if (base == null) {
                throw new IllegalStateException("wifi service unavailable");
            }
            switch (method.getName()) {
                case "getConnectionInfo":
                case "getScanResults":
                case "startScan":
                case "getConfiguredNetworks":
                case "getDhcpInfo":
                case "getCountryCode":
                case "getNetworkSuggestions":
                    args = BinderProxies.callerPackageArgs(mRt, method, args, 0);
                    break;
            }
            try {
                return method.invoke(base, args);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                if (isDead(cause)) {
                    Object replacement;
                    synchronized (mLock) {
                        if (mCurrentBase == base) {
                            onServiceDied(gen);
                        }
                        replacement = resolveLiveBaseLocked();
                    }
                    if (replacement != null) {
                        try {
                            return method.invoke(replacement, args);
                        } catch (InvocationTargetException e2) {
                            throw e2.getCause() != null ? e2.getCause() : e2;
                        }
                    }
                }
                throw cause;
            }
        }
    }

    private static boolean isAlive(Object iface) {
        if (!(iface instanceof IInterface)) {
            return false;
        }
        try {
            IBinder b = ((IInterface) iface).asBinder();
            return b != null && b.isBinderAlive();
        } catch (Throwable t) {
            return false;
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

    // ------------------------------------------------------------ handlers

    private static final class CellHandler implements InvocationHandler {

        private final PhoneControl mControl;
        private final LocationProfileStore mStore;

        CellHandler(PhoneControl control, LocationProfileStore store) {
            mControl = control;
            mStore = store;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            VirtualLocationEngine engine = mStore.engine();
            if (engine == null) {
                return mControl.invokeBase(method, args);
            }
            String name = method.getName();
            if ("getAllCellInfo".equals(name)) {
                try {
                    CellInfo cell = engine.cellInfo(mStore.nowNanos());
                    if (cell == null) {
                        Log.w(TAG, "PROXY_PHONE_CELL_SYNTH_NULL -> passthrough");
                    } else {
                        List<CellInfo> list = Collections.singletonList(cell);
                        Object adapted = adaptList(list, method.getReturnType());
                        if (adapted != null) {
                            Log.i(TAG, "PROXY_PHONE getAllCellInfo cells=" + list.size()
                                    + " ret=" + method.getReturnType().getSimpleName());
                            return adapted;
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "PROXY_PHONE_CELL_SYNTH_FAIL " + t);
                }
            }
            return mControl.invokeBase(method, args);
        }
    }

    private static final class WifiHandler implements InvocationHandler {

        private final WifiControl mControl;
        private final LocationProfileStore mStore;

        WifiHandler(WifiControl control, LocationProfileStore store) {
            mControl = control;
            mStore = store;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            VirtualLocationEngine engine = mStore.engine();
            if (engine == null) {
                return mControl.invokeBase(method, args);
            }
            String name = method.getName();
            if (name.toLowerCase().contains("scan")) {
                Log.i(TAG, "PROXY_WIFI_SCAN_CALL " + name
                        + " ret=" + method.getReturnType().getName());
            }
            try {
                if ("getConnectionInfo".equals(name)) {
                    WifiInfo wi = engine.wifiInfo(mStore.nowNanos());
                    if (wi != null && method.getReturnType().isInstance(wi)) {
                        Log.i(TAG, "PROXY_WIFI getConnectionInfo present=true");
                        return wi;
                    }
                } else if ("getScanResults".equals(name)) {
                    List<ScanResult> results = engine.scanResults(mStore.nowNanos());
                    if (results == null) {
                        Log.w(TAG, "PROXY_WIFI getScanResults synth=null -> passthrough");
                    } else {
                        Object adapted = adaptList(results, method.getReturnType());
                        if (adapted != null) {
                            Log.i(TAG, "PROXY_WIFI getScanResults aps=" + results.size()
                                    + " ret=" + method.getReturnType().getSimpleName());
                            return adapted;
                        }
                        Log.w(TAG, "PROXY_WIFI getScanResults adapt=null ret="
                                + method.getReturnType().getName());
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "PROXY_WIFI_SYNTH_FAIL " + name + " " + t);
            }
            return mControl.invokeBase(method, args);
        }
    }

    /**
     * 按原始 Binder 方法返回类型严格包装：
     * <ul>
     *   <li>API 31–34：{@code List.class} 直接返回；</li>
     *   <li>API 35–36：{@code com.android.modules.utils.ParceledListSlice}
     *       （或 wifi 模块重打包类）用其单参构造生成，并用 getList() 回读校验。</li>
     * </ul>
     * 两者都不匹配时返回 null，由调用方透传。
     */
    private static Object adaptList(List<?> list, Class<?> ret) {
        if (ret == null) {
            return null;
        }
        if (List.class.isAssignableFrom(ret)) {
            if (ret.isInstance(list)) {
                return list;
            }
            if (ret.isAssignableFrom(ArrayList.class)) {
                return new ArrayList<>(list);
            }
            return null;
        }
        boolean sliceType = ret.getName().endsWith("ParceledListSlice")
                || ret.getName().contains(".ParceledListSlice");
        if (sliceType) {
            Object slice = newSlice(ret, list);
            if (slice != null) {
                return slice;
            }
        }
        if (ret.isInstance(list)) {
            return list;
        }
        return null;
    }

    private static Object newSlice(Class<?> ret, List<?> list) {
        try {
            for (Constructor<?> ctor : ret.getDeclaredConstructors()) {
                Class<?>[] pt = ctor.getParameterTypes();
                if (pt.length == 1 && pt[0].isAssignableFrom(list.getClass())) {
                    ctor.setAccessible(true);
                    Object slice = ctor.newInstance(list);
                    if (sliceMatches(slice, ret, list)) {
                        return slice;
                    }
                }
            }
            for (Constructor<?> ctor : ret.getDeclaredConstructors()) {
                Class<?>[] pt = ctor.getParameterTypes();
                if (pt.length == 2 && pt[0].isAssignableFrom(list.getClass())
                        && pt[1] == boolean.class) {
                    ctor.setAccessible(true);
                    Object slice = ctor.newInstance(list, true);
                    if (sliceMatches(slice, ret, list)) {
                        return slice;
                    }
                }
            }
            StringBuilder sig = new StringBuilder();
            for (Constructor<?> ctor : ret.getDeclaredConstructors()) {
                sig.append(java.util.Arrays.toString(ctor.getParameterTypes())).append(' ');
            }
            Log.w(TAG, "PROXY_WIRELESS_SLICE_CTOR_FAIL " + ret.getName() + " " + sig);
            return null;
        } catch (Throwable t) {
            Log.w(TAG, "PROXY_WIRELESS_SLICE_FAIL " + ret.getName() + " " + t);
            return null;
        }
    }

    private static boolean deepEquals(Object a, Object b) {
        if (a == b || Objects.equals(a, b)) {
            return true;
        }
        if (a == null || b == null) {
            return false;
        }
        if (a.getClass().isArray() && b.getClass().isArray()) {
            if (a instanceof byte[] && b instanceof byte[]) {
                return java.util.Arrays.equals((byte[]) a, (byte[]) b);
            }
            if (a instanceof int[] && b instanceof int[]) {
                return java.util.Arrays.equals((int[]) a, (int[]) b);
            }
            if (a instanceof long[] && b instanceof long[]) {
                return java.util.Arrays.equals((long[]) a, (long[]) b);
            }
            if (a instanceof Object[] && b instanceof Object[]) {
                return java.util.Arrays.deepEquals((Object[]) a, (Object[]) b);
            }
        }
        return false;
    }

    private static boolean sliceMatches(Object slice, Class<?> ret, List<?> list) {
        if (!ret.isInstance(slice)) {
            return false;
        }
        try {
            Method m = ret.getMethod("getList");
            Object got = m.invoke(slice);
            if (got instanceof List) {
                List<?> back = (List<?>) got;
                if (back.size() != list.size()) {
                    return false;
                }
                // P5-PROXY P1：逐项按序比较元素内容，绝不只比长度。
                for (int i = 0; i < list.size(); i++) {
                    if (!deepEquals(list.get(i), back.get(i))) {
                        return false;
                    }
                }
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "PROXY_WIRELESS_SLICE_READBACK_FAIL " + t);
            return false;
        }
        return false;
    }
}
