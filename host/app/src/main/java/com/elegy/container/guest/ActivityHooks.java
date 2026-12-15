package com.elegy.container.guest;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Message;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.ActivityStubPool;
import com.elegy.container.core.DocumentLaunchRoute;
import com.elegy.container.core.GuestRestart;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 槽位进程内的 ActivityThread 接线：
 * 1) 重写 mBoundApplication，让 currentPackageName()/Process 语义指向客体；
 * 2) 把客体 LoadedApk 放进 mPackages；
 * 3) 把客体 Application 预置进 LoadedApk.sApplications（避免 makeApplication 二次创建）；
 * 4) 挂 mH 的 EXECUTE_TRANSACTION(159) 回调，把占坑壳换回客体真实组件。
 */
public final class ActivityHooks {

    private static final String TAG = "Container";
    private static final int EXECUTE_TRANSACTION = 159;
    private static final String LAI = "android.app.servertransaction.LaunchActivityItem";
    private static final String RELAUNCH = "android.app.servertransaction.ActivityRelaunchItem";
    private static final String NEW_INTENT =
            "android.app.servertransaction.NewIntentItem";

    private ActivityHooks() {
    }

    public static void install(Object at, GuestRuntime rt) throws Exception {
        rewriteBoundApplication(at, rt);
        seedApplication(rt);
        installInstrumentation(at, rt);
        installHandlerCallback(at, rt);
        GuestRuntime.log("ACTIVITY_HOOKS installed pkg=" + rt.pkg + " slot=" + rt.slot);
    }

    private static void rewriteBoundApplication(Object at, GuestRuntime rt) throws Exception {
        Object bind = HiddenApi.getField(at, "mBoundApplication");
        if (bind == null) {
            throw new IllegalStateException("mBoundApplication is null");
        }
        HiddenApi.setField(bind, "appInfo", rt.ai);
        HiddenApi.setField(bind, "info", rt.loadedApk);
        HiddenApi.setField(bind, "processName", rt.ai.processName);
        GuestRuntime.log("ACTIVITY_HOOKS boundApplication pkg="
                + ((android.content.pm.ApplicationInfo) HiddenApi.getField(bind, "appInfo")).packageName);
    }

    @SuppressWarnings("unchecked")
    static void putLoadedApk(Object at, GuestRuntime rt) throws Exception {
        WeakReference<Object> ref = new WeakReference<>(rt.loadedApk);
        // peekPackageInfo chooses between the two maps under this same framework lock.
        synchronized (HiddenApi.getField(at, "mResourcesManager")) {
            for (String field : new String[]{"mPackages", "mResourcePackages"}) {
                java.util.Map<String, WeakReference<Object>> packages =
                        (java.util.Map<String, WeakReference<Object>>) HiddenApi.getField(at, field);
                packages.put(rt.pkg, ref);
            }
        }
    }

    /** API 33+ 有 sApplications 全局缓存；31/32 没有，靠 GuestInstrumentation 去重。 */
    private static void seedApplication(GuestRuntime rt) throws Exception {
        Class<?> lp = Class.forName("android.app.LoadedApk");
        try {
            Field f = lp.getDeclaredField("sApplications");
            f.setAccessible(true);
            Object map = f.get(null);
            Method put = map.getClass().getMethod("put", Object.class, Object.class);
            put.invoke(map, rt.pkg, rt.app);
            GuestRuntime.log("ACTIVITY_HOOKS sApplications seeded");
        } catch (NoSuchFieldException e) {
            GuestRuntime.log("ACTIVITY_HOOKS sApplications absent (API<=32), rely on instrumentation");
        }
    }

    private static void installInstrumentation(Object at, GuestRuntime rt) throws Exception {
        Object host = HiddenApi.getField(at, "mInstrumentation");
        GuestInstrumentation guest = new GuestInstrumentation();
        copyInstrumentationFields(host, guest);
        guest.bind(rt);
        HiddenApi.setField(at, "mInstrumentation", guest);
        GuestRuntime.log("ACTIVITY_HOOKS instrumentation replaced host=" + host.getClass().getName());
    }

    private static void copyInstrumentationFields(Object from, Object to) {
        Class<?> c = android.app.Instrumentation.class;
        for (Field f : c.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                continue;
            }
            try {
                f.setAccessible(true);
                Object v = f.get(from);
                f.set(to, v);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void installHandlerCallback(Object at, GuestRuntime rt) throws Exception {
        Handler mH = (Handler) HiddenApi.getField(at, "mH");
        Field cbField = Handler.class.getDeclaredField("mCallback");
        cbField.setAccessible(true);
        final Handler.Callback prev = (Handler.Callback) cbField.get(mH);
        final int permWhat = permissionResultWhat();
        Handler.Callback hook = msg -> {
            if (permWhat >= 0 && msg.what == permWhat) {
                try {
                    rewritePermissionResult(msg.obj);
                } catch (Throwable t) {
                    Log.w(TAG, "PERM_RESULT_REWRITE_FAIL " + t);
                }
            }
            if (msg.what == EXECUTE_TRANSACTION) {
                try {
                    decode(at, rt, msg);
                } catch (Throwable t) {
                    recordDecodeFailure(rt, t);
                    Log.e(TAG, "ACTIVITY_DECODE_FAIL", t);
                }
            }
            return prev != null && prev.handleMessage(msg);
        };
        cbField.set(mH, hook);
        GuestRuntime.log("ACTIVITY_HOOKS mH callback installed");
    }

    static void copyPayload(GuestRuntime rt, Intent from, Intent to) {
        to.setDataAndType(DocumentLaunchRoute.data(from), from.getType());
        to.setClipData(DocumentLaunchRoute.clip(from));
        java.util.Set<String> cats = from.getCategories();
        if (cats != null) {
            for (String c : cats) {
                to.addCategory(c);
            }
        }
        ClassLoader loader = rt.effectiveClassLoader();
        from.setExtrasClassLoader(loader);
        android.os.Bundle payload = from.getBundleExtra("_c_payload");
        android.os.Bundle ex = from.getExtras();
        if (ex != null) {
            android.os.Bundle copy = new android.os.Bundle(ex);
            copy.remove("_c_payload");
            if (payload != null) {
                payload.setClassLoader(loader);
                // Existing extras take precedence over mutable PI fill-in extras.
                copy.putAll(payload);
            }
            for (String k : new java.util.ArrayList<>(copy.keySet())) {
                if (k != null && k.startsWith("_c_")) {
                    copy.remove(k);
                }
            }
            to.putExtras(copy);
            to.setExtrasClassLoader(loader);
        }
    }

    /** 完整目标三元组必须与本槽位/本进程/本代次严格一致；缺失或不等一律拒绝。 */
    private static boolean verifyTarget(GuestRuntime rt, Intent si) {
        if (si == null) {
            return false;
        }
        // 以当前进程实际运行时槽号为唯一权威；壳类名只做一致性核对，绝不反向覆盖实际槽号。
        int mySlot = rt.slot;
        ComponentName cn = si.getComponent();
        if (cn == null || !rt.hostPkg.equals(cn.getPackageName())
                || !ActivityStubPool.isActivityStub(rt.hostPkg, mySlot, cn.getClassName())) {
            return false;
        }
        int targetSlot;
        String targetProc;
        int targetGen;
        try {
            targetSlot = si.getIntExtra("_c_target_slot", -1);
            targetProc = si.getStringExtra("_c_target_proc");
            targetGen = si.getIntExtra("_c_target_gen", -1);
        } catch (android.os.BadParcelableException e) {
            Log.w(TAG, "ACTIVITY_TARGET_REJECT unreadable envelope");
            return false;
        }
        boolean ok = targetSlot == mySlot && targetProc != null
                && targetProc.equals(rt.ai.processName)
                && targetGen > 0 && targetGen == rt.generation;
        boolean notification = si.getBooleanExtra("_c_notification", false);
        if (ok && (notification || si.getBooleanExtra("_c_cross_guest", false)
                || si.getBooleanExtra(GuestRestart.PREPARE, false)
                || (si.getFlags() & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0
                || ActivityStubPool.isSingleTask(rt.hostPkg, mySlot, cn.getClassName()))) {
            String digest = notification ? rt.contentDigest : rt.activityRoutingDigest();
            ok = si.getIntExtra("_c_target_pid", -1) == android.os.Process.myPid()
                    && digest != null && digest.equals(si.getStringExtra("_c_target_digest"));
        }
        if (!ok) {
            Log.w(TAG, "ACTIVITY_TARGET_REJECT slot=" + targetSlot + "/" + mySlot
                    + " proc=" + targetProc + "/" + rt.ai.processName
                    + " gen=" + targetGen + "/" + rt.generation);
            // 目标三元组未通过：绝不消费/丢弃 token，留给合法目标或上限淘汰。
            return false;
        }
        return true;
    }

    private static Intent resolveStub(GuestRuntime rt, Intent stubIntent) {
        if (stubIntent == null) {
            return null;
        }
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DECODE", "解析占坑 Activity", true);
        if (!verifyTarget(rt, stubIntent)) {
            return null;
        }
        return resolveVerifiedStub(rt, stubIntent);
    }

    private static Intent resolveVerifiedStub(GuestRuntime rt, Intent stubIntent) {
        int reqGen = stubIntent.getIntExtra("_c_gen", 0);
        // 代次必须存在、为正且等于当前进程实际代次；全部校验通过后才允许 take 消费 token。
        if (reqGen <= 0 || rt.generation != reqGen) {
            GuestRuntime.log("ACTIVITY_GEN_REJECT req=" + reqGen
                    + " current=" + rt.generation);
            return null;
        }
        String remoteCls = stubIntent.getStringExtra("_c_cls");
        Intent real = null;
        if (remoteCls != null) {
            if (!rt.pkg.equals(stubIntent.getStringExtra("_c_pkg"))) return null;
            real = new Intent();
            real.setClassName(rt.pkg, remoteCls);
            real.setIdentifier(stubIntent.getIdentifier());
            real.setSourceBounds(stubIntent.getSourceBounds());
        } else {
            real = rt.take(stubIntent.getStringExtra("_c_token"));
            if (real == null && stubIntent.getStringExtra("_c_fb_cls") != null) {
                real = new Intent();
                real.setClassName(stubIntent.getStringExtra("_c_fb_pkg"),
                        stubIntent.getStringExtra("_c_fb_cls"));
            }
        }
        if (real == null) {
            return null;
        }
        String action = stubIntent.getStringExtra("_c_action");
        if (action != null) {
            real.setAction(action);
        } else if (real.getAction() == null) {
            real.setAction(stubIntent.getAction());
        }
        real.setFlags(stubIntent.hasExtra("_c_flags")
                ? stubIntent.getIntExtra("_c_flags", 0) : stubIntent.getFlags());
        copyPayload(rt, stubIntent, real);
        return rt.findActivity(real.getComponent()) != null ? real : null;
    }

    private static void mutateStub(Intent stub, Intent real) {
        stub.setComponent(real.getComponent());
        stub.setAction(real.getAction());
        stub.setDataAndType(real.getData(), real.getType());
        stub.setClipData(real.getClipData());
        stub.setFlags(real.getFlags());
        android.os.Bundle ex = real.getExtras();
        stub.replaceExtras(ex != null ? new android.os.Bundle(ex) : null);
        stub.removeExtra("_c_token");
        stub.removeExtra("_c_cls");
        stub.removeExtra("_c_pkg");
        stub.removeExtra("_c_action");
        stub.removeExtra("_c_data");
        stub.removeExtra("_c_flags");
        stub.removeExtra("_c_gen");
    }

    private static IBinder activityToken(Object transaction, Object item) throws Exception {
        try {
            return (IBinder) HiddenApi.call(item, null, "getActivityToken", new Class<?>[0]);
        } catch (NoSuchMethodException ignored) {
            // On older releases the token belongs to ClientTransaction, not each item.
            return (IBinder) HiddenApi.call(transaction, null, "getActivityToken", new Class<?>[0]);
        }
    }

    private static boolean sameActivity(Object at, Object transaction, Object item, ComponentName target,
                                        Map<IBinder, ComponentName> launches) {
        try {
            IBinder token = activityToken(transaction, item);
            if (token == null) return false;
            ComponentName launching = launches.get(token);
            if (launching != null) return launching.equals(target);
            android.app.Activity activity = (android.app.Activity) HiddenApi.call(
                    at, null, "getActivity", new Class<?>[]{android.os.IBinder.class}, token);
            return activity != null && target.equals(activity.getComponentName());
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    /** NewIntentItem 的列表元素可能是 Intent，也可能是内含 Intent 字段的包装对象。 */
    private static Intent intentOf(Object o) {
        if (o == null) {
            return null;
        }
        if (o instanceof Intent) {
            return (Intent) o;
        }
        for (Class<?> oc = o.getClass(); oc != null; oc = oc.getSuperclass()) {
            for (Field f : oc.getDeclaredFields()) {
                if (f.getType() == Intent.class) {
                    try {
                        f.setAccessible(true);
                        return (Intent) f.get(o);
                    } catch (Throwable ignored) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private static void recordDecodeFailure(GuestRuntime rt, Throwable error) {
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DECODE", DiagRecorder.describe(error), false);
        android.content.Context host = com.elegy.container.ContainerApp.get();
        if (host != null) {
            DiagRecorder.capture(host, DiagStage.ACTIVITY_LAUNCH, "ACTIVITY_DECODE", error,
                    rt.pkg, rt.slot, rt.generation, android.os.Process.myPid());
        }
    }

    private static void decode(Object at, GuestRuntime rt, Message msg) throws Exception {
        Object ct = msg.obj;
        if (ct == null) {
            return;
        }
        List<?> items = transactionItems(ct);
        if (items == null || items.isEmpty()) {
            return;
        }
        // 复制一份迭代：若 items 就是事务内部列表，边遍历边移除必触发 CME。
        Map<IBinder, ComponentName> launches = new HashMap<>();
        for (Object item : new ArrayList<>(items)) {
            if (item == null) continue;
            try {
                String type = item.getClass().getName();
                if (LAI.equals(type)) {
                    ComponentName target = decodeLaunch(at, ct, item, rt);
                    if (target != null) {
                        IBinder token = activityToken(ct, item);
                        if (token != null) launches.put(token, target);
                    }
                    List<?> pending = (List<?>) HiddenApi.getField(item, "mPendingNewIntents");
                    decodeIntentList(at, rt, ct, item, pending, launches, target == null);
                } else if (RELAUNCH.equals(type)) {
                    List<?> pending = (List<?>) HiddenApi.getField(item, "mPendingNewIntents");
                    decodeIntentList(at, rt, ct, item, pending, launches, false);
                    // preExecute may have merged another relaunch's queue into this record.
                    Object record = HiddenApi.getField(item, "mActivityClientRecord");
                    if (record != null) {
                        List<?> merged = (List<?>) HiddenApi.getField(record, "pendingIntents");
                        if (merged != pending) decodeIntentList(at, rt, ct, item, merged, launches, false);
                    }
                } else if (type.contains("RequestPermissionsResult")) {
                    rewritePermissionResult(item);
                } else if (NEW_INTENT.equals(type)) {
                    List<?> intents = (List<?>) HiddenApi.getField(item, "mIntents");
                    if (!decodeIntentList(at, rt, ct, item, intents, launches, false)) {
                        removeTransactionCallback(ct, items, item);
                    }
                }
            } catch (Exception | LinkageError e) {
                recordDecodeFailure(rt, e);
                Log.e(TAG, "ACTIVITY_DECODE_FAIL " + item.getClass().getName(), e);
            }
        }
    }

    private static boolean decodeIntentList(Object at, GuestRuntime rt, Object ct, Object item, List<?> list,
                                            Map<IBinder, ComponentName> launches, boolean rejectStubs) {
        if (list == null || list.isEmpty()) return false;
        int mutated = 0;
        for (Iterator<?> it = list.iterator(); it.hasNext();) {
            Object entry = it.next();
            try {
                Intent stub = intentOf(entry);
                ComponentName component = stub == null ? null : stub.getComponent();
                if (stub != null && (component == null || !rt.hostPkg.equals(component.getPackageName())
                        || !component.getClassName().startsWith(rt.hostPkg + ".stub.slot."))) {
                    continue; // Genuine platform delivery, already addressed by the Activity token.
                }
                Intent real = rejectStubs ? null : resolveStub(rt, stub);
                if (real != null) {
                    boolean fenced = stub.getBooleanExtra("_c_cross_guest", false)
                            || ActivityStubPool.isSingleTask(rt.hostPkg, rt.slot, component.getClassName())
                            || (stub.getFlags() & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0;
                    if (!fenced || sameActivity(at, ct, item, real.getComponent(), launches)) {
                        mutateStub(stub, real); // Keep the framework's ReferrerIntent and its referrer.
                        mutated++;
                        continue;
                    }
                }
            } catch (RuntimeException e) {
                recordDecodeFailure(rt, e);
            }
            it.remove();
        }
        if (mutated != 0) {
            DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "NEW_INTENT_DECODE", "count=" + mutated, true);
            DiagRecorder.checkpoint(com.elegy.container.ContainerApp.get());
            GuestRuntime.log("NEW_INTENT_MUTATED count=" + mutated);
        }
        return !list.isEmpty();
    }

    private static ComponentName decodeLaunch(Object at, Object ct, Object item, GuestRuntime rt) throws Exception {
        ActivityInfo info = (ActivityInfo) HiddenApi.getField(item, "mInfo");
        Intent stubIntent = (Intent) HiddenApi.getField(item, "mIntent");
        if (info == null || !rt.hostPkg.equals(info.packageName)) {
            return null;
        }
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DECODE", "解析占坑 Activity", true);
        if (!verifyTarget(rt, stubIntent)) {
            DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DECODE", "目标身份校验失败", false);
            return null;
        }
        if (!info.name.equals(stubIntent.getComponent().getClassName())) return null;
        if (stubIntent.getStringExtra("_c_cls") != null) {
            // Tokenless remote launches use the same decoder as onNewIntent.
            // Only replace the payload/info, leaving the Activity token and
            // Android's result routing to the original caller untouched.
            Intent real = resolveVerifiedStub(rt, stubIntent);
            if (real == null) return null;
            ActivityInfo remoteInfo = rt.findActivity(real.getComponent());
            if (remoteInfo == null) return null;
            HiddenApi.setField(item, "mIntent", real);
            HiddenApi.setField(item, "mInfo", remoteInfo);
            boolean rec = patchLaunchingRecord(at, ct, item, rt, real, remoteInfo);
            DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DECODE", remoteInfo.name, true);
            DiagRecorder.checkpoint(com.elegy.container.ContainerApp.get());
            GuestRuntime.log("REMOTE_DECODE stub=" + info.name
                    + " -> " + remoteInfo.name + " proc=" + rt.ai.processName
                    + " record=" + rec);
            return real.getComponent();
        }
        String token = stubIntent != null ? stubIntent.getStringExtra("_c_token") : null;
        int reqGen2 = stubIntent != null ? stubIntent.getIntExtra("_c_gen", 0) : 0;
        // 先完成全部校验（实际槽号/目标进程/目标代次，见 verifyTarget + 此处代次），
        // _c_gen 缺失或非正数同样拒绝；拒绝分支绝不先 take/drop。
        if (reqGen2 <= 0 || rt.generation != reqGen2) {
            GuestRuntime.log("ACTIVITY_GEN_REJECT req=" + reqGen2
                    + " current=" + rt.generation);
            return null;
        }
        Intent real = rt.take(token);
        if (real == null && stubIntent != null
                && stubIntent.getStringExtra("_c_fb_cls") != null) {
            // 进程重启后 token 表丢失：用 fallback 组件还原
            real = new Intent();
            real.setClassName(stubIntent.getStringExtra("_c_fb_pkg"),
                    stubIntent.getStringExtra("_c_fb_cls"));
            String fa = stubIntent.getStringExtra("_c_action");
            if (fa != null) {
                real.setAction(fa);
            }
            if (real.getAction() == null) {
                real.setAction(stubIntent.getAction());
            }
            real.setFlags(stubIntent.hasExtra("_c_flags")
                    ? stubIntent.getIntExtra("_c_flags", 0) : stubIntent.getFlags());
            copyPayload(rt, stubIntent, real);
            GuestRuntime.log("ACTIVITY_FALLBACK token=" + token
                    + " -> " + real.getComponent());
        }
        ActivityInfo guest = real != null
                ? rt.findActivity(real.getComponent()) : rt.launcherActivity();
        if (guest == null) {
            recordDecodeFailure(rt, new IllegalStateException("找不到目标 Activity"));
            Log.w(TAG, "ACTIVITY_DECODE no guest activity for token=" + token);
            return null;
        }
        if (real == null) {
            real = new Intent();
            real.setComponent(new ComponentName(rt.pkg, guest.name));
        }
        HiddenApi.setField(item, "mIntent", real);
        HiddenApi.setField(item, "mInfo", guest);
        rt.topActivityClass = guest.name;
        // API<=32：preExecute 在 scheduleTransaction() 里已按壳信息建好 ActivityClientRecord，
        // 光改 item 不够，必须同步改 mLaunchingActivities 里的记录。
        boolean record = patchLaunchingRecord(at, ct, item, rt, real, guest);
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "DECODE", guest.name, true);
        DiagRecorder.checkpoint(com.elegy.container.ContainerApp.get());
        GuestRuntime.log("ACTIVITY_DECODE stub=" + info.name + " token=" + token
                + " -> " + guest.name + " record=" + record + " intent=" + real);
        return real.getComponent();
    }

    private static boolean patchLaunchingRecord(Object at, Object ct, Object item,
                                                GuestRuntime rt, Intent real, ActivityInfo guest) {
        if (Build.VERSION.SDK_INT > 32) return false;
        try {
            Object token = null;
            try {
                token = HiddenApi.call(ct, null, "getActivityToken", new Class<?>[0]);
            } catch (NoSuchMethodException ignored) {
            }
            if (token == null) {
                token = HiddenApi.getField(item, "mActivityToken");
            }
            if (token == null) {
                return false;
            }
            Object map = HiddenApi.getField(at, "mLaunchingActivities");
            if (!(map instanceof java.util.Map)) {
                return false;
            }
            Object record = ((java.util.Map<?, ?>) map).get(token);
            if (record == null) {
                return false;
            }
            HiddenApi.setField(record, "intent", real);
            HiddenApi.setField(record, "activityInfo", guest);
            // 记录里的 packageInfo 是 preExecute 按壳 AI 预先建好的宿主 LoadedApk，
            // 必须换成客体，否则 Activity 的 Context/Resources 都是宿主身份。
            HiddenApi.setField(record, "packageInfo", rt.loadedApk);
            return true;
        } catch (Throwable t) {
            Log.i(TAG, "ACTIVITY_DECODE_RECORD_SKIP " + t);
            return false;
        }
    }

    /**
     * 把无效回调项从 ClientTransaction 的真实回调列表移除。
     * getTransactionItems() 在部分 API 返回副本，因此必须同时处理 mActivityCallbacks。
     */
    private static boolean removeTransactionCallback(Object ct, List<?> items, Object item) {
        boolean removed = false;
        Object callbacks = null;
        try {
            callbacks = HiddenApi.getField(ct, "mActivityCallbacks");
        } catch (Throwable ignored) {
        }
        if (callbacks instanceof List) {
            try {
                removed |= ((List<?>) callbacks).remove(item);
            } catch (Throwable ignored) {
            }
        }
        if (items != null && items != callbacks) {
            try {
                removed |= items.remove(item);
            } catch (Throwable ignored) {
            }
        }
        return removed;
    }

    @SuppressWarnings("unchecked")
    private static List<?> transactionItems(Object ct) {
        try {
            Object list = HiddenApi.call(ct, null, "getTransactionItems", new Class<?>[0]);
            if (list != null) return (List<?>) list;
        } catch (NoSuchMethodException ignored) {
            // API 31-34：mActivityCallbacks + mLifecycleStateRequest
        } catch (Throwable t) {
            Log.w(TAG, "getTransactionItems failed", t);
        }
        List<Object> out = new ArrayList<>();
        try {
            Object callbacks = HiddenApi.getField(ct, "mActivityCallbacks");
            if (callbacks instanceof List) {
                out.addAll((List<Object>) callbacks);
            }
        } catch (Throwable ignored) {
        }
        try {
            Object lifecycle = HiddenApi.getField(ct, "mLifecycleStateRequest");
            if (lifecycle != null) {
                out.add(lifecycle);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    /** ActivityThread.H 的 REQUEST_PERMISSIONS_RESULT，不同版本数值不同，按字段名取。 */
    private static int permissionResultWhat() {
        try {
            Class<?> h = Class.forName("android.app.ActivityThread$H");
            return h.getDeclaredField("REQUEST_PERMISSIONS_RESULT").getInt(null);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 把系统按 READ_MEDIA_* 回传的结果还原成客体请求的旧存储权限名。 */
    private static void rewritePermissionResult(Object obj) {
        if (obj == null) return;
        String[] names = null;
        int[] results = null;
        java.lang.reflect.Field namesField = null;
        java.lang.reflect.Field resultsField = null;
        if ("android.os.SomeArgs".equals(obj.getClass().getName())) {
            try {
                java.lang.reflect.Field a2 = obj.getClass().getDeclaredField("arg2");
                java.lang.reflect.Field a3 = obj.getClass().getDeclaredField("arg3");
                a2.setAccessible(true);
                a3.setAccessible(true);
                names = (String[]) a2.get(obj);
                results = (int[]) a3.get(obj);
                namesField = a2;
                resultsField = a3;
            } catch (Throwable t) {
                return;
            }
        } else {
            for (java.lang.reflect.Field f : obj.getClass().getDeclaredFields()) {
                f.setAccessible(true);
                try {
                    if (names == null && f.getType() == String[].class) {
                        names = (String[]) f.get(obj);
                        namesField = f;
                    } else if (results == null && f.getType() == int[].class) {
                        results = (int[]) f.get(obj);
                        resultsField = f;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        if (names == null || results == null) return;
        android.os.Bundle restored =
                com.elegy.container.proxy.LegacyStoragePermissions.restore(names, results);
        if (restored == null) return;
        try {
            namesField.set(obj, restored.getStringArray("permissions"));
            resultsField.set(obj, restored.getIntArray("results"));
            Log.i(TAG, "PERM_RESULT_REWRITTEN sent=" + java.util.Arrays.toString(names)
                    + " -> " + java.util.Arrays.toString(restored.getStringArray("permissions")));
        } catch (Throwable t) {
            Log.w(TAG, "PERM_RESULT_REWRITE_FAIL " + t);
        }
    }
}
