package com.elegy.container.proxy;

import android.content.AttributionSource;
import android.os.Bundle;
import android.os.Process;
import android.os.Parcelable;
import android.os.WorkSource;
import android.util.Log;

import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.core.HiddenApi;
import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/** Copy-on-write translation at the system Binder boundary. A String's value alone is ambiguous. */
final class CallerArguments {
    private CallerArguments() {}

    private static final class Roles {
        final long slots;
        final int uid;
        final boolean verified;
        Roles(long slots, int uid, boolean verified) {
            this.slots = slots;
            this.uid = uid;
            this.verified = verified;
        }
    }

    private static final Map<String, Roles> PLATFORM = readRoles();
    private static final Map<Method, Roles> METHODS = new ConcurrentHashMap<>();
    private static final int MAX_UNREWRITTEN_REPORTS = 64;
    private static final Set<String> UNREWRITTEN = new HashSet<>();

    private static Map<String, Roles> readRoles() {
        Map<String, Roles> roles = new HashMap<>();
        try (InputStream in = CallerArguments.class.getResourceAsStream("caller-slots.txt");
             BufferedReader lines = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = lines.readLine()) != null) {
                String[] fields = line.split(" ");
                roles.put(fields[0], new Roles(Long.parseLong(fields[1]), Integer.parseInt(fields[2]), true));
            }
        } catch (Exception e) {
            Log.w("Container", "PROXY_CALLER_SIGNATURES unavailable", e);
        }
        return roles;
    }

    private static Roles resolve(Method method) {
        String descriptor = MethodType.methodType(method.getReturnType(), method.getParameterTypes())
                .toMethodDescriptorString();
        String iface = method.getDeclaringClass().getName();
        String name = method.getName();
        Roles known = PLATFORM.get(iface + "#" + name + descriptor);
        if (known != null) return known;
        // These operations describe a target UID/package, including on builds with parameter names.
        if ("android.net.IConnectivityManager".equals(iface)
                && ("getRedactedLinkPropertiesForPackage".equals(name)
                || "getRedactedNetworkCapabilitiesForPackage".equals(name))) {
            return new Roles(0, -1, false);
        }
        // OEMs may retain parameter metadata even for a new overload. Anonymous
        // arg0/arg1 slots carry no evidence that a string identifies the caller.
        long mask = 0;
        int uid = -1;
        Parameter[] params = method.getParameters();
        for (int i = 0; i < params.length; i++) {
            Parameter p = params[i];
            if (!p.isNamePresent()) continue;
            if (p.getType() == int.class && p.getName().equals("uid")) uid = i;
            if (p.getType() != String.class || i >= Long.SIZE - 1) continue;
            switch (p.getName()) {
                case "callingPackage": case "callingPackageName": case "callerPackage":
                case "callPkg": case "callerPkg": case "callerPackageName": case "callingPkg": case "opPackageName": case "opPkg":
                    mask |= 1L << i;
            }
        }
        return new Roles(mask, uid, false);
    }

    static Object[] rewrite(GuestRuntime rt, Method method, Object[] args) {
        return rewrite(rt, method, args, false);
    }

    static Object[] rewriteVerified(GuestRuntime rt, Method method, Object[] args) {
        // No heuristic fallback for these policies, including new OEM overloads of legacy biometrics.
        return rewrite(rt, method, args, true);
    }

    private static Object[] rewrite(GuestRuntime rt, Method method, Object[] args, boolean verifiedOnly) {
        if (args == null || args.length == 0) return args;
        Object[] out = args;
        Roles roles = METHODS.computeIfAbsent(method, CallerArguments::resolve);
        long slots = verifiedOnly && !roles.verified ? 0 : roles.slots;
        for (int i = 0; i < args.length; i++) {
            Object value = args[i];
            boolean caller = i < Long.SIZE - 1 && (slots & (1L << i)) != 0;
            if (!caller && value instanceof String && rt.pkg.equals(value)) {
                reportUnrewritten(method, i);
            }
            if (verifiedOnly && !caller) continue;
            Object replacement = value;
            try {
                if (caller && value instanceof String && rt.pkg.equals(value)
                        && (roles.uid < 0 || Integer.valueOf(Process.myUid()).equals(args[roles.uid]))) {
                    replacement = rt.hostPkg;
                } else if (roles.verified && caller && value instanceof Parcelable options
                        && value.getClass().getName().equals("android.hardware.fingerprint.FingerprintAuthenticateOptions")) {
                    replacement = fingerprintOptions(rt, options);
                } else if (verifiedOnly && value instanceof Bundle) {
                    replacement = wifiAttribution(rt, (Bundle) value);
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

    private static void reportUnrewritten(Method method, int index) {
        String key;
        synchronized (UNREWRITTEN) {
            if (UNREWRITTEN.size() >= MAX_UNREWRITTEN_REPORTS) return;
            key = method.getDeclaringClass().getName() + "#" + method.getName() + "#" + index;
            if (!UNREWRITTEN.add(key)) return;
        }
        // A query subject can legitimately match the guest. Record only the call site.
        String event = "PROXY_UNREWRITTEN_GUEST_PKG";
        Log.w("Container", event + " " + key);
        DiagRecorder.step(DiagStage.PROXY_CALL, event, key, false);
    }

    private static Parcelable fingerprintOptions(GuestRuntime rt, Parcelable options) throws Exception {
        if (!rt.pkg.equals(HiddenApi.call(options, null, "getOpPackageName", new Class<?>[0]))) return options;
        @SuppressWarnings("unchecked")
        var creator = (Parcelable.Creator<Parcelable>) options.getClass().getField("CREATOR").get(null);
        Parcelable copy = ProxySupport.copyParcelable(options, creator);
        HiddenApi.call(copy, null, "setOpPackageName", new Class<?>[]{String.class}, rt.hostPkg);
        return copy;
    }

    private static Bundle wifiAttribution(GuestRuntime rt, Bundle extras) throws Exception {
        String key = "EXTRA_PARAM_KEY_ATTRIBUTION_SOURCE";
        Object source = extras.get(key);
        if (!(source instanceof AttributionSource)) return extras;
        AttributionSource caller = rt.callerAttribution((AttributionSource) source);
        if (caller == source) return extras;
        Bundle copy = new Bundle(extras);
        copy.putParcelable(key, caller);
        return copy;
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
