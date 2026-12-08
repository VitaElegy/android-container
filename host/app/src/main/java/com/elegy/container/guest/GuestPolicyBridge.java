package com.elegy.container.guest;

import android.app.Activity;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.util.Log;

import com.elegy.container.BuildConfig;
import com.elegy.container.core.DebugFlags;
import com.elegy.container.core.HiddenApi;
import com.elegy.container.location.LocationProfileStore;
import com.elegy.container.location.VirtualLocationEngine;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class GuestPolicyBridge {
    private static final String PROBE_FLAG = "debug.container.l3l5_probe";

    private GuestPolicyBridge() {}

    // A null Decision continues with the original instruction. Its value may itself be null.
    public record Decision(Object value) {}

    public static Decision dispatch(Class<?> caller, String key, Object receiver,
                                    Object[] arguments) throws Throwable {
        PolicyRouter.Policy policy = PolicyRouter.lookup(caller, key, receiver);
        if (policy != null) return policy.apply(receiver, arguments);
        if (PolicyDexRules.GEOCODE_KEY.equals(key)) {
            return geocode(PolicyRouter.activeRuntime(caller), receiver, arguments);
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    public static Decision dispatchReflection(Class<?> caller, Method method, Object receiver,
                                              Object[] arguments) throws InvocationTargetException {
        Class<?> owner = method.getDeclaringClass();
        if (!method.isAccessible() && !(Modifier.isPublic(method.getModifiers())
                && Modifier.isPublic(owner.getModifiers()))) return null;
        boolean isStatic = Modifier.isStatic(method.getModifiers());
        if (!isStatic && !owner.isInstance(receiver)) return null;
        Object target = isStatic ? null : receiver;
        Object[] args = arguments == null ? new Object[0] : arguments;
        if (method.getParameterCount() != args.length) return null;
        try {
            Decision identity = GuestIdentityBridge.dispatchReflection(method, target, args);
            if (identity != null) return identity;
            if (!argumentsMatch(method.getParameterTypes(), args)) return null;
            return dispatch(caller, PolicyRouter.key(method), target, args);
        } catch (Throwable error) {
            throw new InvocationTargetException(error);
        }
    }

    private static boolean argumentsMatch(Class<?>[] types, Object[] args) {
        for (int i = 0; i < types.length; i++) {
            if (types[i].isPrimitive()) {
                Class<?> boxed = java.lang.invoke.MethodType.methodType(types[i]).wrap().returnType();
                if (!boxed.isInstance(args[i])) return false;
            } else if (args[i] != null && !types[i].isInstance(args[i])) {
                return false;
            }
        }
        return true;
    }

    private static Decision geocode(GuestRuntime runtime, Object receiver, Object[] args) {
        if (runtime == null || !(DebugFlags.on("debug.container.policy")
                || GuestRuntime.configFlag("policy"))) {
            logGeocode("platform");
            return null;
        }
        return fromVirtualLocation(runtime, receiver, args);
    }

    private static Decision fromVirtualLocation(GuestRuntime runtime, Object receiver, Object[] args) {
        double lat = (Double) args[0], lon = (Double) args[1];
        int maximum = (Integer) args[2];
        var snapshot = LocationProfileStore.get(runtime).snapshot();
        if (!snapshot.isActive() || !(lat >= -90 && lat <= 90 && lon >= -180 && lon <= 180)
                || maximum <= 0) {
            logGeocode("platform");
            return null;
        }
        Location fix = snapshot.engine.location(VirtualLocationEngine.PROVIDER_GPS);
        Locale locale = Locale.getDefault();
        try {
            locale = (Locale) HiddenApi.getField(receiver, "mLocale");
        } catch (Exception ignored) {
            // The framework allows geocoders to return a different locale.
        }
        Address address = new Address(locale);
        address.setLatitude(fix.getLatitude());
        address.setLongitude(fix.getLongitude());
        List<Address> addresses = new ArrayList<>(1);
        addresses.add(address);
        logGeocode("policy");
        return new Decision(addresses);
    }

    private static void logGeocode(String mode) {
        if (DebugFlags.on(PROBE_FLAG)) Log.i("Container", "POLICY_GEOCODER mode=" + mode);
    }

    /** Test control exposed only for a live probe Activity in a diagnostic build. */
    public static void setProbePolicy(Activity activity, boolean enabled) {
        Class<?> caller = activity.getClass();
        GuestRuntime runtime = PolicyRouter.activeRuntime(caller);
        if (!BuildConfig.ENABLE_LOC_DEBUG_UI || !DebugFlags.on(PROBE_FLAG) || runtime == null
                || !caller.getName().equals("com.elegy.guestapp.MainActivity")) {
            throw new SecurityException("L3/L5 probe Activity required");
        }
        PolicyRouter.bind(activity, PolicyDexRules.PROBE_KEY, enabled
                ? (receiver, args) -> new Decision((Long) args[0] * (Integer) args[1] + 1_000L) : null);
        PolicyRouter.bind(activity, PolicyDexRules.GEOCODE_KEY, enabled
                ? (receiver, args) -> fromVirtualLocation(runtime, receiver, args) : null);
    }
}
