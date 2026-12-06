package com.elegy.container.proxy;

import android.content.Intent;
import android.os.Parcel;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.List;

final class ProxySupport {

    private static final String TAG = "Container";
    private ProxySupport() {}

    static boolean replaceCachedService(String name, Object binder, Object local, String descriptor)
            throws Exception {
        Class<?> type = Class.forName("android.os.IBinder");
        Object wrapped = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                new BinderWrapper(binder, local, descriptor, null));
        Object cache = HiddenApi.getStaticField("android.os.ServiceManager", "sCache");
        if (!(cache instanceof java.util.Map)) return false;
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> services = (java.util.Map<String, Object>) cache;
        services.put(name, wrapped);
        return true;
    }

    /** Network manager construction requires a populated ServiceManager cache. */
    @SuppressWarnings("unchecked")
    static void replaceRequiredCachedService(String name, Object binder, Object local,
                                             String descriptor) throws Exception {
        java.util.Map<String, Object> cache = (java.util.Map<String, Object>)
                HiddenApi.getStaticField("android.os.ServiceManager", "sCache");
        cache.put(name, wrapBinder(binder, local, descriptor, null));
    }

    static boolean rewriteCaller(GuestRuntime rt, Object[] args, int i) {
        Object arg = args[i];
        if (arg != null && "android.content.AttributionSourceState".equals(arg.getClass().getName())) {
            try {
                Object copy = GuestRuntime.copyAttributionState((android.os.Parcelable) arg);
                if (rewriteAttributionState(rt, copy, 0)) {
                    args[i] = copy;
                    return true;
                }
            } catch (Exception e) {
                Log.w(TAG, "Unable to copy attribution state", e);
            }
            return false;
        }
        if (arg != null && "android.content.AttributionSource".equals(arg.getClass().getName())) {
            Object replacement = rewriteAttribution(rt, arg);
            if (replacement != null) {
                args[i] = replacement;
                return true;
            }
        }
        return false;
    }

    static void logRewrite(GuestRuntime rt, String name, Object[] args) {
        Log.i(TAG, "PROXY_OUT " + name + " pkg->" + rt.hostPkg + " args=" + args.length);
    }

    static Object invoke(Object base, Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(base, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    static Object wrapBinder(Object binder, Object local, String descriptor,
                             java.util.function.Supplier<Object> resolver) {
        try {
            Class<?> binderCls = Class.forName("android.os.IBinder");
            BinderWrapper handler = new BinderWrapper(binder, local, descriptor, resolver);
            Object proxy = Proxy.newProxyInstance(binderCls.getClassLoader(),
                    new Class<?>[]{binderCls}, handler);
            // P5-PROXY-4：把稳定包装器自身交给 handler，动态委托解析必须显式拒绝
            // 解析回包装器本身（sCache 命中自重入）。
            handler.mSelf = proxy;
            return proxy;
        } catch (Throwable t) {
            throw new IllegalStateException("wrapBinder failed: " + t, t);
        }
    }

    /** Translate only a known AIDL caller-package slot. Payload strings and UID stay untouched. */
    static Object[] callerPackageArgs(GuestRuntime rt, Method method, Object[] args, int pkg) {
        if (args == null || pkg < 0 || pkg >= args.length || !rt.pkg.equals(args[pkg])
                || method.getParameterTypes()[pkg] != String.class) {
            return args;
        }
        Object[] out = args.clone();
        out[pkg] = rt.hostPkg;
        return out;
    }

    /** For AIDL methods ending in (callingPackageName, attributionTag), across SDK signatures. */
    static Object[] callerPackageBeforeTag(GuestRuntime rt, Method method, Object[] args) {
        Class<?>[] types = method.getParameterTypes();
        int pkg = types.length - 2;
        return pkg >= 0 && types[pkg + 1] == String.class
                ? callerPackageArgs(rt, method, args, pkg) : args;
    }

    static Object newProxy(String ifaceName, InvocationHandler handler)
            throws ClassNotFoundException {
        Class<?> iface = Class.forName(ifaceName);
        return Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[]{iface}, handler);
    }

    /** AttributionSourceState 递归改写（API 33+ 的 binder 参数常是 State）。 */
    private static boolean rewriteAttributionState(GuestRuntime rt, Object state, int depth) {
        if (state == null) {
            return false;
        }
        try {
            boolean changed = false;
            java.lang.reflect.Field pkgF = findField(state.getClass(), "packageName");
            if (pkgF != null) {
                Object pkg = pkgF.get(state);
                if (rt.pkg.equals(pkg) && state.getClass().getField("uid").getInt(state)
                        == android.os.Process.myUid()) {
                    pkgF.set(state, rt.hostPkg);
                    changed = true;
                }
            }
            java.lang.reflect.Field nextF = findField(state.getClass(), "next");
            if (nextF != null) {
                Object next = nextF.get(state);
                if (next instanceof Object[]) {
                    for (Object n : (Object[]) next) {
                        if (rewriteAttributionState(rt, n, depth + 1)) {
                            changed = true;
                        }
                    }
                }
            }
            if (changed) {
                Log.i(TAG, "ATTR_STATE rewritten depth=" + depth);
            }
            return changed;
        } catch (Throwable t) {
            Log.w(TAG, "ATTR_STATE_FAIL " + t);
            return false;
        }
    }

    private static java.lang.reflect.Field findField(Class<?> c, String name) {
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    /** AttributionSource 递归改写：顶层包名 + next 链（guest -> host）。 */
    static Object rewriteAttribution(GuestRuntime rt, Object src) {
        try {
            android.content.AttributionSource source = (android.content.AttributionSource) src;
            if (source.getNext() == null) {
                Object copy = rt.callerAttribution(source);
                return copy == src ? null : copy;
            }
            android.os.Parcelable state = (android.os.Parcelable) HiddenApi.call(
                    src, null, "asState", new Class<?>[0]);
            Object copy = GuestRuntime.copyAttributionState(state);
            if (!rewriteAttributionState(rt, copy, 0)) return null;
            Log.i(TAG, "ATTR_CHAIN rewritten");
            return src.getClass().getConstructor(state.getClass()).newInstance(copy);
        } catch (Throwable t) {
            Log.w(TAG, "ATTR_REWRITE_FAIL " + t);
            return null;
        }
    }

    static <T extends android.os.Parcelable> T copyParcelable(
            T value, android.os.Parcelable.Creator<T> creator) {
        Parcel parcel = Parcel.obtain();
        try {
            value.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return creator.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
    }

    static Intent copyGuestIntent(Intent real) {
        Intent clean = new Intent(real);
        android.os.Bundle cleanEx = clean.getExtras();
        if (cleanEx != null) {
            boolean stripped = false;
            for (String k : new java.util.ArrayList<>(cleanEx.keySet())) {
                if (k != null && k.startsWith("_c_")) {
                    cleanEx.remove(k);
                    stripped = true;
                }
            }
            if (stripped) {
                clean.replaceExtras(cleanEx);
            }
        }
        return clean;
    }

    static Intent findIntent(Object[] args) {
        if (args == null) {
            return null;
        }
        for (Object a : args) {
            if (a instanceof Intent) {
                return (Intent) a;
            }
        }
        return null;
    }

    static Object parceledSlice(List<?> list, Class<?> ret) {
        try {
            if (ret.isInstance(list)) {
                return list;
            }
            Class<?> cls = Class.forName("android.content.pm.ParceledListSlice");
            java.lang.reflect.Constructor<?> ctor = cls.getDeclaredConstructor(List.class);
            ctor.setAccessible(true);
            Object slice = ctor.newInstance(list);
            return ret.isInstance(slice) ? slice : null;
        } catch (Throwable t) {
            Log.w(TAG, "PROXY_PM slice fail " + t);
            return null;
        }
    }

    /**
     * P5-PROXY-4：该对象是否本进程生成的稳定包装器。任何原生委托捕获都不得把
     * 包装器自身当成原生 Binder（否则会形成包装器套包装器 / 自重入）。
     */
    static boolean isOwnWrapper(Object o) {
        if (o == null || !Proxy.isProxyClass(o.getClass())) {
            return false;
        }
        try {
            return Proxy.getInvocationHandler(o) instanceof BinderWrapper;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 把真实 binder 包一层：本地接口查询返回我们的 IAppOpsService 代理。
     *
     * <p>P5-PROXY-4：带 resolver 时，每次委托都重新解析当前存活的原生 binder；
     * 解析不到就按死 binder 语义明确失败（isBinderAlive=false / DeadObjectException），
     * 绝不把调用转发给旧死亡对象。</p>
     */
    private static final class BinderWrapper implements InvocationHandler {

        private final Object mBinder;
        private final Object mLocal;
        private final String mDescriptor;
        private final java.util.function.Supplier<Object> mResolver;
        /** 稳定包装器自身；用于拒绝“解析回自己”造成的自重入。 */
        volatile Object mSelf;

        BinderWrapper(Object binder, Object local, String descriptor,
                      java.util.function.Supplier<Object> resolver) {
            mBinder = binder;
            mLocal = local;
            mDescriptor = descriptor;
            mResolver = resolver;
        }

        private Object currentTarget() {
            if (mResolver == null) {
                return mBinder;
            }
            try {
                Object cur = mResolver.get();
                if (cur != null && cur == mSelf) {
                    // P5-PROXY-4：显式拒绝把稳定包装器自身当作原生委托——否则
                    // method.invoke 会再次进入本 handler 无限递归。
                    android.util.Log.w("Container",
                            "PROXY_WRAPPER_SELF_DELEGATION_REJECT descriptor=" + mDescriptor);
                    return null;
                }
                if (cur != null) {
                    return cur;
                }
            } catch (Throwable ignored) {
            }
            // 解析失败时只回退到最初的真身（且它不能是本包装器）。
            return mSelf != mBinder && alive(mBinder) ? mBinder : null;
        }

        private static boolean alive(Object binder) {
            if (!(binder instanceof android.os.IBinder)) {
                return false;
            }
            try {
                return ((android.os.IBinder) binder).isBinderAlive();
            } catch (Throwable t) {
                return false;
            }
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            final String name = method.getName();
            if ("queryLocalInterface".equals(name)
                    && args != null && args.length == 1
                    && mDescriptor.equals(args[0])) {
                // 本地接口与被委托的原生真身无关：即使服务暂缺也必须返回代理，
                // 否则调用方会退化成又去查一个可能过期的裸 binder。
                return mLocal;
            }
            Object target = currentTarget();
            if (target == null) {
                switch (name) {
                    case "isBinderAlive":
                        return Boolean.FALSE;
                    case "pingBinder":
                        return Boolean.FALSE;
                    case "getInterfaceDescriptor":
                        return mDescriptor;
                    case "hashCode":
                        return System.identityHashCode(proxy);
                    case "equals":
                        return proxy == (args != null && args.length == 1 ? args[0] : null);
                    case "toString":
                        return "DelegatingBinder(" + mDescriptor + ",dead)";
                    case "linkToDeath":
                    case "unlinkToDeath":
                        throw new android.os.DeadObjectException(
                                "native binder unavailable: " + mDescriptor);
                    default:
                        throw new android.os.DeadObjectException(
                                "native binder unavailable: " + mDescriptor);
                }
            }
            try {
                return method.invoke(target, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }
}
