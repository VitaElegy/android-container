package com.elegy.container.proxy;

import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;

import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;

/** Optional, process-local extension interface cached by OplusActivityManager. */
final class OemExtProxies implements InvocationHandler {
    private static final String MANAGER = "android.app.OplusActivityManager";
    private final GuestRuntime rt;
    private final Object base;
    private final ActivityManagerProxy providers;

    private OemExtProxies(GuestRuntime rt, Object base) {
        this.rt = rt;
        this.base = base;
        providers = new ActivityManagerProxy(rt, base);
    }

    static boolean install(GuestRuntime rt) {
        try {
            Class<?> api = Class.forName("android.app.IOplusActivityManager");
            return installCache(rt, api, Class.forName(MANAGER));
        } catch (ClassNotFoundException absent) {
            return false;
        } catch (Exception | LinkageError e) {
            Log.w("Container", "PROXY_OPLUS_AM unavailable", e);
            return false;
        }
    }

    static boolean installCache(GuestRuntime rt, Class<?> api, Class<?> manager) throws Exception {
        if (!api.isInterface()) return false;
        for (String name : new String[]{"IOplusActivityManagerSingleton", "sOplusActivityManagerSingleton"}) {
            Field field;
            try {
                field = manager.getDeclaredField(name);
            } catch (NoSuchFieldException absent) {
                continue;
            }
            if (!Modifier.isStatic(field.getModifiers()) || field.getType() == api) continue;
            field.setAccessible(true);
            Object singleton = field.get(null);
            if (singleton == null) continue;
            synchronized (singleton) {
                Object proxy = wrap(rt, api, HiddenApi.call(singleton, null, "get", new Class<?>[0]));
                if (proxy == null) return false;
                HiddenApi.setField(singleton, "mInstance", proxy);
                return true;
            }
        }
        // Some managers cache the interface directly. Only replace a typed service field.
        synchronized (manager) {
            for (Field field : manager.getDeclaredFields()) {
                if (field.getType() != api || !Modifier.isStatic(field.getModifiers())) continue;
                field.setAccessible(true);
                if (field.get(null) == null) {
                    HiddenApi.callStatic(manager.getName(), "getService", new Class<?>[0]);
                }
                Object proxy = wrap(rt, api, field.get(null));
                if (proxy == null) return false;
                field.set(null, proxy);
                return true;
            }
        }
        return false;
    }

    private static Object wrap(GuestRuntime rt, Class<?> api, Object base) {
        if (!api.isInstance(base)) return null;
        if (Proxy.isProxyClass(base.getClass())
                && Proxy.getInvocationHandler(base) instanceof OemExtProxies previous) {
            if (previous.rt == rt) return base;
            base = previous.base;
        }
        return Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, new OemExtProxies(rt, base));
    }

    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        if ("getOplusContentProvider".equals(method.getName())) {
            // (thread?, callingPackage, authority, userId, stable[, uri, extras...])
            Class<?>[] p = method.getParameterTypes();
            int caller = (p.length >= 5 && !p[0].isPrimitive() && p[0] != String.class) ? 1 : 0;
            if (p.length >= caller + 4
                    && p[caller] == String.class && p[caller + 1] == String.class
                    && p[caller + 2] == int.class && p[caller + 3] == boolean.class
                    && method.getReturnType().isAssignableFrom(Class.forName("android.app.ContentProviderHolder"))) {
                return providers.acquireProvider(method, args, caller + 1, caller);
            }
            // Unknown holder layouts cannot authorize a guest or control-provider lookup.
            return null;
        }
        args = CallerArguments.rewrite(rt, method, args);
        // Shipped vendor AIDL may omit parameter names. Match the full wire signature.
        String signature = method.getName() + MethodType.methodType(method.getReturnType(),
                method.getParameterTypes()).toMethodDescriptorString();
        int caller = switch (signature) {
            case "removeStageProtectInfo(Ljava/lang/String;Ljava/lang/String;)V" -> 1;
            case "addStageProtectInfo(Ljava/lang/String;Ljava/lang/String;Ljava/util/List;Ljava/lang/String;JLcom/oplus/app/IOplusProtectConnection;)V",
                 "addFastAppThirdLogin(Ljava/lang/String;Ljava/lang/String;)V",
                 "removeFastAppThirdLogin(Ljava/lang/String;Ljava/lang/String;)V",
                 "addBackgroundRestrictedInfo(Ljava/lang/String;Ljava/util/List;)V",
                 "registerHansListener(Ljava/lang/String;Lcom/oplus/app/IOplusHansListener;)Z",
                 "unregisterHansListener(Ljava/lang/String;Lcom/oplus/app/IOplusHansListener;)Z",
                 "setAppFreeze(Ljava/lang/String;Landroid/os/Bundle;)Z",
                 "enterFastFreezer(Ljava/lang/String;[IJLjava/lang/String;)V",
                 "exitFastFreezer(Ljava/lang/String;Ljava/lang/String;)V",
                 "getFastAppReplacePkg(Ljava/lang/String;)Ljava/lang/String;" -> 0;
            default -> -1;
        };
        return ProxySupport.invoke(base, method, ProxySupport.callerPackageArgs(rt, method, args, caller));
    }
}
