package com.elegy.container.proxy;

import android.content.AttributionSource;
import android.os.Process;
import android.os.WorkSource;
import android.util.Log;

import com.elegy.container.guest.GuestRuntime;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Copy-on-write translation at the system Binder boundary. A String's value alone is ambiguous. */
final class CallerArguments {
    private CallerArguments() {}

    private static final class Roles {
        final long packages;
        final int uid;
        Roles(long packages, int uid) {
            this.packages = packages;
            this.uid = uid;
        }
    }

    private static final Map<String, Roles> PLATFORM = readRoles();
    private static final Map<Method, Roles> METHODS = new ConcurrentHashMap<>();

    private static Map<String, Roles> readRoles() {
        Map<String, Roles> roles = new HashMap<>();
        try (InputStream in = CallerArguments.class.getResourceAsStream("caller-slots.txt");
             BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                String[] fields = line.split(" ");
                roles.put(fields[0], new Roles(Long.parseLong(fields[1]), Integer.parseInt(fields[2])));
            }
        } catch (Exception e) {
            Log.w("Container", "PROXY_CALLER_SIGNATURES unavailable", e);
        }
        return roles;
    }

    private static Roles resolve(Method method) {
        String descriptor = MethodType.methodType(method.getReturnType(), method.getParameterTypes())
                .toMethodDescriptorString();
        Roles known = PLATFORM.get(method.getDeclaringClass().getName() + "#" + method.getName() + descriptor);
        if (known != null) return known;
        // OEMs may retain parameter metadata even for a new overload. Anonymous
        // arg0/arg1 slots carry no evidence that a string identifies the caller.
        long mask = 0;
        int uid = -1;
        Parameter[] params = method.getParameters();
        for (int i = 0; i < params.length; i++) {
            Parameter p = params[i];
            if (!p.isNamePresent()) continue;
            if (p.getType() == int.class && p.getName().equals("uid")) uid = i;
            if (p.getType() != String.class) continue;
            switch (p.getName()) {
                case "callingPackage": case "callingPackageName": case "callerPackage":
                case "callPkg": case "callerPkg": case "callerPackageName": case "callingPkg": case "opPackageName": case "opPkg":
                    mask |= 1L << i;
            }
        }
        return new Roles(mask, uid);
    }

    static Object[] rewrite(GuestRuntime rt, Method method, Object[] args) {
        if (args == null || args.length == 0) return args;
        Object[] out = args;
        Roles roles = METHODS.computeIfAbsent(method, CallerArguments::resolve);
        for (int i = 0; i < args.length; i++) {
            Object value = args[i];
            Object replacement = value;
            try {
                if ((roles.packages & (1L << i)) != 0 && rt.pkg.equals(value)
                        && (roles.uid < 0 || Integer.valueOf(Process.myUid()).equals(args[roles.uid]))) {
                    replacement = rt.hostPkg;
                } else if (value instanceof AttributionSource) {
                    replacement = rt.callerAttribution((AttributionSource) value);
                } else if (value instanceof WorkSource) {
                    replacement = workSource(rt, (WorkSource) value);
                } else if (value != null && value.getClass().getName().equals("android.content.AttributionSourceState")) {
                    Object state = value;
                    if (state.getClass().getField("uid").getInt(state) == Process.myUid()
                            && rt.pkg.equals(state.getClass().getField("packageName").get(state))) {
                        replacement = GuestRuntime.copyAttributionState((android.os.Parcelable) state);
                        replacement.getClass().getField("packageName").set(replacement, rt.hostPkg);
                    }
                }
            } catch (Exception e) {
                Log.w("Container", "PROXY_ATTRIBUTION " + method.getName(), e);
                replacement = value;
            }
            if (replacement != value) {
                if (out == args) out = args.clone();
                out[i] = replacement;
            }
        }
        return out;
    }

    private static WorkSource workSource(GuestRuntime rt, WorkSource source) throws Exception {
        int size = (int) WorkSource.class.getMethod("size").invoke(source);
        Method uidAt = WorkSource.class.getMethod("getUid", int.class);
        Method nameAt = WorkSource.class.getMethod("getPackageName", int.class);
        for (int i = 0; i < size; i++) {
            int uid = (int) uidAt.invoke(source, i);
            if (uid != Process.myUid() || !rt.pkg.equals(nameAt.invoke(source, i))) continue;
            Constructor<WorkSource> pair = WorkSource.class.getConstructor(int.class, String.class);
            WorkSource copy = new WorkSource(source);
            copy.remove(pair.newInstance(uid, rt.pkg));
            copy.add(pair.newInstance(uid, rt.hostPkg));
            return copy;
        }
        return source;
    }
}
