package com.elegy.container.core;

import android.app.Activity;
import android.app.Application;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import com.elegy.container.BuildConfig;
import com.elegy.container.debug.DiagGateProvider;

/**
 * 宿主主进程侧的 :hs 管理入口客户端 + 调试 UI 的内核可信启动源校验。
 *
 * <p>P5-REG：`setLocationProfile` / `clearLocationProfile` / 注错 / 装载入口只接受宿主
 * 主进程。:hs 通过 AMS 的同 UID 进程表判定身份（绝不读 /proc/pid/cmdline），并校验
 * 一次性随机令牌；令牌只通过主进程发起的 Binder 同步回执返回，槽位进程（客体）
 * 无法读取或伪造。</p>
 *
 * <p>令牌只保存在本进程静态字段，绝不落盘、绝不写日志。若 :hs 重启导致令牌失效，
 * 管理调用会失败一次，本类自动重新登记并重试一次。</p>
 */
public final class HostControl {

    private static final String TAG = "Container";

    private static final Object sLock = new Object();
    private static volatile String sToken;
    /** host-main 的控制 Binder：:hs 据此判断旧主进程是否真的死亡，再允许重新登记。 */
    private static final IBinder sHostControl = new Binder();

    /** 内核可信启动源：只有 root(0) 与 ADB shell(2000) 可以拉起调试 UI。 */
    public static final int UID_ROOT = 0;
    public static final int UID_SHELL = 2000;
    public static final String SHELL_PACKAGE = "com.android.shell";

    private HostControl() {
    }

    /** 只有宿主主进程可以成为管理入口；:hs / 槽位 / :locprobe 一律返回 false。 */
    public static boolean isHostMainProcess(Context ctx) {
        if (ctx == null) {
            return false;
        }
        String proc = Application.getProcessName();
        return proc != null && proc.equals(ctx.getPackageName());
    }

    public static void invalidate() {
        synchronized (sLock) {
            sToken = null;
        }
    }

    public static String token(Context ctx) {
        String cached = sToken;
        if (cached != null) {
            return cached;
        }
        synchronized (sLock) {
            if (sToken != null) {
                return sToken;
            }
            if (!isHostMainProcess(ctx)) {
                throw new SecurityException("host control only available in host main process");
            }
            Bundle in = new Bundle();
            in.putBinder(RegistryProvider.EXTRA_HOST_CONTROL, sHostControl);
            Bundle out = ctx.getContentResolver().call(RegistryProvider.URI,
                    RegistryProvider.M_AUTH_HOST_CONTROL, null, in);
            String token = out != null ? out.getString(RegistryProvider.EXTRA_HOST_TOKEN) : null;
            if (token == null || token.isEmpty()) {
                throw new SecurityException("host control auth failed: no token");
            }
            sToken = token;
            return token;
        }
    }

    /**
     * 把宿主主进程的管理令牌附加到出站 Bundle（不发起调用）。
     * 非主进程直接抛 SecurityException，绝不静默降级。
     */
    public static Bundle attachHostAuth(Context ctx, Bundle extras) {
        if (!isHostMainProcess(ctx)) {
            throw new SecurityException("host control auth denied: not host main process");
        }
        Bundle in = extras != null ? new Bundle(extras) : new Bundle();
        in.putString(RegistryProvider.EXTRA_HOST_TOKEN, token(ctx));
        return in;
    }

    /**
     * 以宿主主进程身份调用 :hs 管理方法。令牌失效（:hs 重启）时重新登记并重试一次。
     * 其它进程调用会直接抛出 SecurityException，绝不静默降级。
     */
    public static Bundle call(Context ctx, String method, Bundle extras) {
        if (!isHostMainProcess(ctx)) {
            throw new SecurityException("host control call denied: not host main process");
        }
        Bundle first = callOnce(ctx, method, extras, token(ctx));
        if (first != null && first.getBoolean("ok")) {
            return first;
        }
        String err = first != null ? first.getString("error") : null;
        // P5-REG-4：:hs 回执只含固定错误码或本文件已知的“规范拒绝串”（逐字常量）。
        // 这里按这些固定串判定 :hs 重启后的重新登记，绝不再匹配任何自由文本。
        if (err != null && (err.contains("ERR_DENIED:host_token_missing")
                || err.contains("ERR_DENIED:host_token_invalid")
                || err.contains("ERR_DENIED:host_main_pid")
                || err.contains("ERR_DENIED:host_main_process")
                || err.contains("denied: invalid host token")
                || err.contains("denied: host token not registered")
                || err.contains("denied: not pinned host main pid")
                || err.contains("denied: caller is not host main process"))) {
            invalidate();
            Bundle retry = callOnce(ctx, method, extras, token(ctx));
            if (retry != null && retry.getBoolean("ok")) {
                return retry;
            }
            if (retry != null && retry.containsKey("err_report_id") && first != null
                    && (RegistryProvider.M_LOAD_GUEST_IN_SLOT.equals(method)
                    || RegistryProvider.M_LAUNCH_GUEST_IN_SLOT.equals(method))) {
                // Keep the original protocol receipt, but show the actual failure after re-authentication.
                for (String key : new String[]{"err_report_id", "err_stage", "err_summary"}) {
                    first.putString(key, retry.getString(key));
                }
            }
        }
        return first != null ? first : new Bundle();
    }

    private static Bundle callOnce(Context ctx, String method, Bundle extras, String token) {
        Bundle in = extras != null ? new Bundle(extras) : new Bundle();
        in.putString(RegistryProvider.EXTRA_HOST_TOKEN, token);
        in.putBinder(RegistryProvider.EXTRA_HOST_CONTROL, sHostControl);
        ContentResolver cr = ctx.getContentResolver();
        return cr.call(RegistryProvider.URI, method, null, in);
    }

    // ------------------------------------------------------------ P5-REG-1：可信启动源

    /**
     * P5-REG-1：调试/管理 Activity 的唯一准入入口。
     *
     * <p>在 onCreate/onNewIntent 读任何 extras 或修改状态之前调用。规则：</p>
     * <ol>
     *   <li>{@link BuildConfig#ENABLE_LOC_DEBUG_UI} 必须为 true；</li>
     *   <li>优先读取内核 {@code launchedFromUid}：仅 root(0) / shell(2000) 且
     *       启动包不是本包时直接放行；</li>
     *   <li>其余情况（包括 API 34+ 身份共享导致的 {@code -1}、同 UID 启动、未知
     *       UID）必须携带 shell/root 通过 {@link DiagGateProvider} 铸造、绑定到
     *       当前 Activity 精确类名的一次性 nonce，并由 :hs 原子消费成功；</li>
     *   <li>任何 {@code -1} 且无有效 nonce、或 {@code myUid} 且无有效 nonce 一律
     *       fail-closed 拒绝并 finish()。</li>
     * </ol>
     *
     * <p>这里彻底删除 R39 的 “launchedUid==-1 + 非导出组件” 推断放行分支：
     * nonce 是唯一可接受的 -1 补偿证据。</p>
     */
    public static boolean requireTrustedActivityIngress(Activity act, String component) {
        if (act == null) {
            return false;
        }
        if (!BuildConfig.ENABLE_LOC_DEBUG_UI) {
            Log.e(TAG, "LOC_DEBUG_UI_DISABLED component=" + component
                    + " buildConfig=false");
            act.finish();
            return false;
        }
        final int launchedUid = getLaunchedFromUid(act);
        final String launchedPkg = getLaunchedFromPackage(act);
        final int selfUid = Process.myUid();
        final String ownPkg = act.getPackageName();
        final boolean pkgAllowed = launchedPkg == null || SHELL_PACKAGE.equals(launchedPkg);
        final boolean pkgSelf = launchedPkg != null && ownPkg.equals(launchedPkg);
        final boolean shellOrRoot = launchedUid == UID_ROOT || launchedUid == UID_SHELL;

        if (shellOrRoot && pkgAllowed && !pkgSelf) {
            Log.i(TAG, "LOC_DEBUG_LAUNCH_OK component=" + component
                    + " launchedUid=" + launchedUid + " launchedPkg=" + launchedPkg
                    + " mode=kernel-uid");
            return true;
        }

        String nonce = null;
        try {
            nonce = act.getIntent() != null
                    ? act.getIntent().getStringExtra(DiagGateProvider.EXTRA_LAUNCH_NONCE)
                    : null;
        } catch (Throwable ignored) {
        }
        boolean nonceOk = false;
        if (nonce != null && !nonce.isEmpty()) {
            nonceOk = DiagGateProvider.consumeLaunchNonce(
                    act, act.getClass().getName(), nonce);
        }
        if (nonceOk) {
            Log.i(TAG, "LOC_DEBUG_LAUNCH_OK component=" + component
                    + " launchedUid=" + launchedUid + " launchedPkg=" + launchedPkg
                    + " mode=nonce");
            return true;
        }

        boolean identityFiltered = launchedUid == Process.INVALID_UID;
        boolean selfForged = launchedUid == selfUid;
        Log.e(TAG, "LOC_DEBUG_LAUNCH_REJECT component=" + component
                + " launchedUid=" + launchedUid
                + " launchedPkg=" + launchedPkg
                + " selfUid=" + selfUid
                + " ownPkg=" + ownPkg
                + " uidAllowed=" + shellOrRoot
                + " pkgAllowed=" + pkgAllowed
                + " pkgSelf=" + pkgSelf
                + " identityFiltered=" + identityFiltered
                + " selfForged=" + selfForged
                + " noncePresent=" + (nonce != null && !nonce.isEmpty())
                + " nonceOk=false");
        act.finish();
        return false;
    }

    /** 兼容旧调用点；新代码必须使用 {@link #requireTrustedActivityIngress}。 */
    @Deprecated
    public static boolean requireTrustedDebugLaunch(Activity act, String component) {
        return requireTrustedActivityIngress(act, component);
    }

    /**
     * P5-REG-2：{@code onNewIntent} 的重新投递准入。
     *
     * <p>重新投递绝不复用首次启动时的 {@code launchedFromUid}：那是首次 onNewIntent
     * 之前的内核记录，攻击者只要先合法启动一次，后续任意 Intent 都会被错误放行。
     * 因此本方法只接受一个新的、绑定当前 Activity 精确类名的 {@code _c_diag_nonce}，
     * 由 :hs 原子消费后才放行；无 nonce、nonce 过期、绑定到其它 Activity 或已消费
     * 一律 fail-closed 并 finish。</p>
     */
    public static boolean requireRedeliveryNonce(Activity act, Intent intent) {
        if (act == null) {
            return false;
        }
        if (!BuildConfig.ENABLE_LOC_DEBUG_UI) {
            Log.e(TAG, "LOC_DEBUG_REDELIVERY_REJECT component=" + act.getClass().getName()
                    + " buildConfig=false");
            act.finish();
            return false;
        }
        final String target = act.getClass().getName();
        String nonce = null;
        try {
            nonce = intent != null
                    ? intent.getStringExtra(DiagGateProvider.EXTRA_LAUNCH_NONCE) : null;
        } catch (Throwable ignored) {
        }
        boolean ok = nonce != null && !nonce.isEmpty()
                && DiagGateProvider.consumeLaunchNonce(act, target, nonce);
        if (!ok) {
            Log.e(TAG, "LOC_DEBUG_REDELIVERY_REJECT component=" + target
                    + " noncePresent=" + (nonce != null && !nonce.isEmpty())
                    + " mode=nonce-required");
            act.finish();
            return false;
        }
        Log.i(TAG, "LOC_DEBUG_REDELIVERY_OK component=" + target + " mode=nonce");
        return true;
    }

    /**
     * 内核记录的启动方 UID。API 34+ 直接走公开 {@link Activity#getLaunchedFromUid()}；
     * API 31–33 经 HiddenApi 调 ActivityManager.getService().getLaunchedFromUid(token)
     * （ActivityTaskManager 无此 AIDL 方法，作为兜底），异常一律 fail-closed 返回 -1。
     */
    public static int getLaunchedFromUid(Activity act) {
        if (act == null) {
            return -1;
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                return act.getLaunchedFromUid();
            }
            Object value = callTaskManager(act, "getLaunchedFromUid");
            return value instanceof Integer ? (Integer) value : -1;
        } catch (Throwable t) {
            Log.w(TAG, "LOC_LAUNCHED_UID_UNAVAILABLE " + t);
            return -1;
        }
    }

    /**
     * 内核记录的启动方包名。API 34+ 走公开 API；31–33 走 ActivityManager。
     * 无法判定时返回 null（调用方按“null 或 com.android.shell”处理，UID 才是主门禁）。
     */
    public static String getLaunchedFromPackage(Activity act) {
        if (act == null) {
            return null;
        }
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                return act.getLaunchedFromPackage();
            }
        } catch (Throwable t) {
            Log.w(TAG, "LOC_LAUNCHED_PKG_PUBLIC_FAIL " + t);
        }
        try {
            Object value = callTaskManager(act, "getLaunchedFromPackage");
            return value instanceof String ? (String) value : null;
        } catch (Throwable t) {
            Log.w(TAG, "LOC_LAUNCHED_PKG_UNAVAILABLE " + t);
            return null;
        }
    }

    /** 经 ActivityTaskManager（失败再退 ActivityManager）调用 1 个 IBinder 参数的查询。 */
    private static Object callTaskManager(Activity act, String method) throws Exception {
        HiddenApi.ensureExempt();
        Object token;
        try {
            java.lang.reflect.Method m = Activity.class.getDeclaredMethod("getActivityToken");
            m.setAccessible(true);
            token = m.invoke(act);
        } catch (Throwable t) {
            Log.w(TAG, "LOC_ACTIVITY_TOKEN_FAIL " + t);
            return null;
        }
        if (!(token instanceof IBinder)) {
            return null;
        }
        Object atm = null;
        try {
            atm = HiddenApi.callStatic("android.app.ActivityTaskManager", "getService",
                    new Class<?>[0]);
        } catch (Throwable t) {
            Log.w(TAG, "LOC_ATM_SERVICE_FAIL " + t);
        }
        Object out = invokeOneArg(atm, method, token);
        if (out != null) {
            return out;
        }

        Object am = null;
        try {
            am = HiddenApi.callStatic("android.app.ActivityManager", "getService",
                    new Class<?>[0]);
        } catch (Throwable t) {
            Log.w(TAG, "LOC_AM_SERVICE_FAIL " + t);
        }
        return invokeOneArg(am, method, token);
    }

    private static Object invokeOneArg(Object service, String method, Object arg) {
        if (service == null) {
            return null;
        }
        for (java.lang.reflect.Method m : service.getClass().getMethods()) {
            if (!m.getName().equals(method) || m.getParameterCount() != 1) {
                continue;
            }
            if (m.getParameterTypes()[0] != IBinder.class) {
                continue;
            }
            try {
                m.setAccessible(true);
                return m.invoke(service, arg);
            } catch (Throwable t) {
                Log.w(TAG, "LOC_" + method + "_FAIL " + t);
                return null;
            }
        }
        return null;
    }
}
