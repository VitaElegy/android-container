package com.elegy.container.stub;

import android.app.Application;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * 占坑 Service 基类：
 * - 通过 BinderProxies.assetStubService 写入的 Intent.identifier 区分 AMS IntentBindRecord，
 *   避免多个客体 Service 绑定到同一 P*Service 时互相串台返回错误的 IBinder；
 * - 按 (pkg, cls) 独立分发 onStartCommand / onBind / onUnbind / onRebind；
 * - 孤儿重启（无 GuestRuntime）时立即 stopSelfResult(startId) + START_NOT_STICKY，杜绝崩溃循环；
 * - 透传物理壳的 mToken / mActivityManager，支持客体调用 startForeground / stopSelf。
 */
public class BaseStubService extends Service {

    private static final Map<ComponentName, BaseStubService> ROUTES =
            new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<String, Service> active = new HashMap<>(); // Main thread only.
    private volatile ComponentName foregroundGuest;

    private static BaseStubService findRoute(ComponentName logical, IBinder token) {
        BaseStubService stub = ROUTES.get(logical);
        return stub != null && token != null && getField(stub, "mToken") == token ? stub : null;
    }

    /** AMS requires both the physical ComponentName and the original ServiceRecord token. */
    public static ComponentName physicalComponent(ComponentName logical, IBinder token) {
        BaseStubService stub = findRoute(logical, token);
        return stub == null ? null : new ComponentName(stub, stub.getClass());
    }

    public static void foregroundChanged(ComponentName logical, IBinder token, boolean started) {
        BaseStubService stub = findRoute(logical, token);
        if (stub != null) stub.foregroundGuest = started ? logical : null;
    }

    private static String key(Intent intent) {
        GuestRuntime rt = GuestRuntime.get();
        if (rt == null || intent == null) return null;
        try {
            intent.setExtrasClassLoader(rt.cl);
            String pkg = intent.getStringExtra("_c_svc_pkg");
            String cls = intent.getStringExtra("_c_svc_cls");
            if (!rt.pkg.equals(pkg) || cls == null
                    || (intent.hasExtra("_c_pi_gen") && !rt.isPendingIntentTarget(intent))) {
                return null;
            }
            return pkg + "#" + cls;
        } catch (android.os.BadParcelableException e) {
            Log.w("Container", "Unreadable service route");
            return null;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i("Container", "STUB_SERVICE_ONCREATE class=" + getClass().getName()
                + " process=" + Application.getProcessName()
                + " pid=" + Process.myPid());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String k = key(intent);
        String cls = k != null ? intent.getStringExtra("_c_svc_cls") : null;
        Log.i("Container", "STUB_SERVICE_START class=" + getClass().getName()
                + " cls=" + cls + " startId=" + startId);
        if (k == null || !GuestRuntime.get().components.enabled(cls)) {
            // 孤儿重启或无效路由：立即停止本次 startId，不向 AMS 交出重启权。
            Log.w("Container", "STUB_SERVICE_ORPHAN_STOP cls=" + cls + " startId=" + startId);
            if (active.isEmpty()) stopSelfResult(startId);
            return START_NOT_STICKY;
        }
        try {
            Service guest = obtain(k);
            int r = guest.onStartCommand(rebuild(intent), flags, startId);
            Log.i("Container", "GUEST_SERVICE_START cls=" + cls + " result=" + r);
            // 始终向 AMS 返回 START_NOT_STICKY，由容器台账控制恢复，避免槽位死亡后孤儿重启风暴。
            return START_NOT_STICKY;
        } catch (Throwable t) {
            Log.e("Container", "STUB_SERVICE_START_FAIL", t);
            return START_NOT_STICKY;
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        String k = key(intent);
        String cls = k != null ? intent.getStringExtra("_c_svc_cls") : null;
        Log.i("Container", "STUB_SERVICE_BIND cls=" + cls);
        if (k == null || !GuestRuntime.get().components.enabled(cls)) {
            Log.w("Container", "STUB_SERVICE_BIND_ORPHAN cls=" + cls);
            return null;
        }
        try {
            Service guest = obtain(k);
            IBinder binder = guest.onBind(rebuild(intent));
            Log.i("Container", "GUEST_SERVICE_ONBIND cls=" + cls + " binder=" + binder);
            return binder;
        } catch (Throwable t) {
            Log.e("Container", "STUB_SERVICE_BIND_FAIL", t);
            return null;
        }
    }

    @Override
    public boolean onUnbind(Intent intent) {
        String k = key(intent);
        if (k != null) {
            Service target = active.get(k);
            if (target != null) {
                try {
                    boolean rebind = target.onUnbind(rebuild(intent));
                    Log.i("Container", "GUEST_SERVICE_UNBIND cls=" + target.getClass().getName()
                            + " rebind=" + rebind);
                    return rebind;
                } catch (Throwable t) {
                    Log.e("Container", "STUB_SERVICE_UNBIND_FAIL", t);
                }
            }
            return false;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onRebind(Intent intent) {
        String k = key(intent);
        if (k != null) {
            Service target = active.get(k);
            if (target != null) {
                try {
                    target.onRebind(rebuild(intent));
                    Log.i("Container", "GUEST_SERVICE_REBIND cls=" + target.getClass().getName());
                } catch (Throwable t) {
                    Log.e("Container", "STUB_SERVICE_REBIND_FAIL", t);
                }
            }
        }
    }

    @Override
    public void onTimeout(int startId) {
        Service guest = stopTimedOutService(startId, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE);
        if (guest != null) {
            try {
                guest.onTimeout(startId);
            } catch (Throwable t) {
                Log.w("Container", "GUEST_FGS_TIMEOUT_CALLBACK_FAIL", t);
            }
        }
    }

    @Override
    public void onTimeout(int startId, int fgsType) {
        Service guest = stopTimedOutService(startId, fgsType);
        if (guest != null) {
            try {
                guest.onTimeout(startId, fgsType);
            } catch (Throwable t) {
                Log.w("Container", "GUEST_FGS_TIMEOUT_CALLBACK_FAIL", t);
            }
        }
    }

    private Service stopTimedOutService(int startId, int type) {
        ComponentName logical = foregroundGuest;
        Log.w("Container", "GUEST_FGS_TIMEOUT component=" + logical + " startId=" + startId + " type=" + type);
        // A bound stub may outlive stopSelf(). Release foreground state before calling guest code.
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (RuntimeException e) {
            Log.w("Container", "GUEST_FGS_DEMOTION_FAIL", e);
        }
        stopSelf();
        return logical == null ? null : active.get(logical.getPackageName() + "#" + logical.getClassName());
    }

    @Override
    public void onDestroy() {
        for (Service s : snapshot()) {
            try {
                s.onDestroy();
                Log.i("Container", "GUEST_SERVICE_ONDESTROY cls=" + s.getClass().getName());
            } catch (Throwable t) {
                Log.e("Container", "STUB_SERVICE_DESTROY_FAIL", t);
            }
        }
        ROUTES.values().removeIf(stub -> stub == this);
        active.clear();
        super.onDestroy();
    }

    private Service[] snapshot() {
        return active.values().toArray(new Service[0]);
    }

    private Service obtain(String key) throws Throwable {
        Service cached = active.get(key);
        if (cached != null) return cached;
        GuestRuntime rt = GuestRuntime.get();
        if (rt == null) {
            throw new IllegalStateException("no guest runtime");
        }
        String cls = key.substring(key.indexOf('#') + 1);
        Service guest = (Service) Class.forName(cls, true, rt.cl)
                .getDeclaredConstructor().newInstance();
        Method attach = findMethod(guest.getClass(), "attachBaseContext", Context.class);
        attach.setAccessible(true);
        attach.invoke(guest, rt.appContext);
        setField(guest, "mApplication", rt.app);
        setField(guest, "mClassName", cls);
        // 透传物理壳的 mToken / mActivityManager / mThread，支持客体调用 startForeground 等框架方法
        copyField(this, guest, "mToken");
        // The stub may have captured AMS before the slot installed its proxy.
        setField(guest, "mActivityManager",
                HiddenApi.callStatic("android.app.ActivityManager", "getService", new Class<?>[0]));
        copyField(this, guest, "mThread");
        ComponentName logical = new ComponentName(rt.pkg, cls);
        ROUTES.put(logical, this); // onCreate can already call startForeground/stopSelf.
        try {
            guest.onCreate();
        } catch (Throwable t) {
            ROUTES.remove(logical, this);
            throw t;
        }
        active.put(key, guest);
        Log.i("Container", "GUEST_SERVICE_ONCREATE cls=" + cls);
        return guest;
    }

    private static Intent rebuild(Intent src) {
        Intent i = new Intent();
        String pkg = src.getStringExtra("_c_svc_pkg");
        String cls = src.getStringExtra("_c_svc_cls");
        if (pkg != null && cls != null) {
            i.setComponent(new ComponentName(pkg, cls));
        }
        i.setAction(src.getAction());
        i.setDataAndType(src.getData(), src.getType());
        i.setClipData(src.getClipData());
        if (src.getCategories() != null) {
            for (String category : src.getCategories()) i.addCategory(category);
        }
        i.setFlags(src.getFlags());
        String origId = src.getStringExtra("_c_svc_orig_id");
        i.setIdentifier(origId);
        android.os.Bundle extras = src.getExtras();
        if (extras != null) {
            android.os.Bundle copy = new android.os.Bundle(extras);
            copy.remove("_c_svc_pkg");
            copy.remove("_c_svc_cls");
            copy.remove("_c_svc_orig_id");
            copy.remove("_c_pi_gen");
            copy.remove("_c_pi_pid");
            copy.remove("_c_pi_digest");
            i.putExtras(copy);
        }
        return i;
    }

    private static void copyField(Object from, Object to, String name) {
        Object val = getField(from, name);
        if (val != null) {
            setField(to, name, val);
        }
    }

    private static Object getField(Object target, String name) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void setField(Object target, String name, Object value) {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                Log.w("Container", "STUB_SERVICE set " + name + " failed: " + t);
                return;
            }
        }
    }

    private static Method findMethod(Class<?> c, String name, Class<?>... sig)
            throws NoSuchMethodException {
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, sig);
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchMethodException(name);
    }
}
