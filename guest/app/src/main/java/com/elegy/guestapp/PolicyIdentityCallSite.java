package com.elegy.guestapp;

import android.app.Activity;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationManager;
import android.media.MediaDrm;
import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

final class PolicyIdentityCallSite {
    private static final String TAG = "GuestApp";
    private static final UUID WIDEVINE_UUID = UUID.fromString("edef8ba9-79d6-4ace-a3c8-27dcd51d21ed");
    private static final String DEVICE_ID = "deviceUniqueId";

    private PolicyIdentityCallSite() {}

    public static final class Fare {
        public long price(long unitPrice, int quantity) {
            return Math.multiplyExact(unitPrice, quantity);
        }
    }

    static boolean enabled() {
        try {
            return "1".equals(sysprop("debug.container.l3l5_probe"));
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    static void run(Activity activity) {
        try {
            checkPolicy(activity);
            checkProperties();
            checkDrm();
            Log.i(TAG, "GUEST_L3L5_API pkg=" + activity.getPackageName() + " ok=true");
        } catch (Throwable error) {
            Log.e(TAG, "GUEST_L3L5_API_FAIL pkg=" + activity.getPackageName(), error);
        } finally {
            activity.runOnUiThread(activity::finish);
        }
    }

    private static void checkPolicy(Activity activity) throws Throwable {
        // Only the on/off control uses a bridge. Both tested calls use their original APIs.
        Class<?> bridge = Class.forName("com.elegy.container.guest.GuestPolicyBridge");
        Method control = bridge.getMethod("setProbePolicy", Activity.class, boolean.class);
        Fare fare = new Fare();
        Method reflectedFare = Fare.class.getMethod("price", long.class, int.class);
        Geocoder geocoder = new Geocoder(activity, Locale.CANADA_FRENCH);
        var realGeocode = MethodHandles.publicLookup().findVirtual(Geocoder.class, "getFromLocation",
                MethodType.methodType(List.class, double.class, double.class, int.class));

        long before = price(fare);
        long reflectedBefore = (Long) reflectedFare.invoke(fare, 20L, 3);
        Outcome platformInvalid = capture(() -> realGeocode.invoke(geocoder, 91.0, 0.0, 1));
        require(platformInvalid.error() instanceof IllegalArgumentException, "platform latitude guard");
        require(capture(() -> reverse(geocoder, 91.0)).matches(platformInvalid), "Geocoder baseline");
        long during;
        long reflectedDuring;
        try {
            control.invoke(null, activity, true);
            during = price(fare);
            reflectedDuring = (Long) reflectedFare.invoke(fare, 20L, 3);
            List<Address> addresses = reverse(geocoder, 0.0);
            require(addresses != null && addresses.size() == 1, "Geocoder policy result count");
            Address address = addresses.get(0);
            LocationManager locations = activity.getSystemService(LocationManager.class);
            Location fix = locations.getLastKnownLocation(LocationManager.GPS_PROVIDER);
            require(fix != null && address.hasLatitude() && address.hasLongitude(), "virtual fix");
            float[] distance = new float[1];
            Location.distanceBetween(fix.getLatitude(), fix.getLongitude(), address.getLatitude(),
                    address.getLongitude(), distance);
            require(distance[0] < 10 && Locale.CANADA_FRENCH.equals(address.getLocale()),
                    "Geocoder/LocationManager fix or locale");
            require(capture(() -> reverse(geocoder, 91.0)).matches(platformInvalid),
                    "Geocoder policy argument guard");
        } finally {
            control.invoke(null, activity, false);
        }
        long after = price(fare);
        long reflectedAfter = (Long) reflectedFare.invoke(fare, 20L, 3);
        require(before == 60 && during == 1060 && after == before, "direct business method lifecycle");
        require(reflectedBefore == before && reflectedDuring == during && reflectedAfter == after,
                "reflective business method lifecycle");
        require(capture(() -> reverse(geocoder, 91.0)).matches(platformInvalid), "Geocoder after unbind");
        // A valid request may succeed or report an unavailable platform geocoding backend.
        Outcome platform = capture(() -> reverse(geocoder, 0.0));
        require(platform.error() == null || platform.error() instanceof IOException
                || platform.error() instanceof SecurityException,
                "Geocoder platform path: " + platform.error());
        Log.i(TAG, "GUEST_L3_POLICY before=" + before + " during=" + during + " after=" + after
                + " reflection=ok geocoder=policy_and_platform location=consistent");
    }

    private static long price(Fare fare) {
        return fare.price(20L, 3);
    }

    @SuppressWarnings("deprecation")
    private static List<Address> reverse(Geocoder geocoder, double lat) throws IOException {
        return geocoder.getFromLocation(lat, 0.0, 1);
    }

    private static String sysprop(String key) throws ReflectiveOperationException {
        return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                .invoke(null, key);
    }

    private static void checkProperties() throws Exception {
        String[] keys = {"ro.product.model", "ro.product.brand", "ro.product.manufacturer",
                "ro.product.device", "ro.product.name", "ro.build.fingerprint"};
        String[] build = {Build.MODEL, Build.BRAND, Build.MANUFACTURER, Build.DEVICE, Build.PRODUCT,
                Build.FINGERPRINT};
        Method withDefault = Class.forName("android.os.SystemProperties")
                .getMethod("get", String.class, String.class);
        int legacyLong = 0;
        for (int i = 0; i < keys.length; i++) {
            String value = sysprop(keys[i]);
            require(!value.isEmpty() && value.equals(build[i]), "Java/Build mismatch " + keys[i]);
            require(value.equals(withDefault.invoke(null, keys[i], "fallback")), "two-argument " + keys[i]);
            String callback = NativeProbe.readProperty(keys[i], true);
            String legacy = NativeProbe.readProperty(keys[i], false);
            require(value.equals(callback), "Java/native callback mismatch " + keys[i]);
            if (!value.equals(legacy)) {
                require(value.getBytes(StandardCharsets.UTF_8).length >= 92
                        && "Must use __system_property_read_callback() to read".equals(legacy), "Java/native get mismatch " + keys[i]);
                legacyLong++;
            }
        }
        String missing = "debug.container.l3l5_probe_missing_property";
        require("".equals(sysprop(missing)) && "fallback".equals(withDefault.invoke(null, missing, "fallback"))
                && "".equals(withDefault.invoke(null, missing, null)), "missing property default");
        Log.i(TAG, "GUEST_L5_PROPS keys=" + keys.length + " legacy_long=" + legacyLong + " ok=true");
    }

    private static void checkDrm() throws Throwable {
        boolean enabled = !"0".equals(sysprop("debug.container.identity"));
        var bytes = MethodHandles.publicLookup().findVirtual(MediaDrm.class, "getPropertyByteArray",
                MethodType.methodType(byte[].class, String.class));
        var string = MethodHandles.publicLookup().findVirtual(MediaDrm.class, "getPropertyString",
                MethodType.methodType(String.class, String.class));
        try (MediaDrm drm = new MediaDrm(WIDEVINE_UUID)) {
            Outcome platformBytes = capture(() -> bytes.invoke(drm, DEVICE_ID));
            Outcome platformString = capture(() -> string.invoke(drm, DEVICE_ID));
            require(drm.getPropertyString(MediaDrm.PROPERTY_VENDOR)
                    .equals(string.invoke(drm, MediaDrm.PROPERTY_VENDOR)), "MediaDrm vendor passthrough");
            if (enabled) {
                byte[] id = drm.getPropertyByteArray(DEVICE_ID);
                require(id.length == 32 && !Arrays.equals(id, (byte[]) platformBytes.value()), "MediaDrm virtual ID");
                require(hex(id).equals(drm.getPropertyString(DEVICE_ID)), "MediaDrm string representation");
                require(Arrays.equals(id, (byte[]) MediaDrm.class.getMethod("getPropertyByteArray", String.class)
                        .invoke(drm, DEVICE_ID)), "reflective MediaDrm ID");
                byte[] copy = id.clone();
                id[0] ^= 1;
                require(Arrays.equals(copy, drm.getPropertyByteArray(DEVICE_ID)), "MediaDrm array ownership");
                String digest = hex(MessageDigest.getInstance("SHA-256").digest(copy));
                Log.i(TAG, "GUEST_L5_DRM mode=virtual bytes=32 sha256=" + digest + " ok=true");
            } else {
                require(capture(() -> drm.getPropertyByteArray(DEVICE_ID)).matches(platformBytes),
                        "MediaDrm byte[] passthrough");
                require(capture(() -> drm.getPropertyString(DEVICE_ID)).matches(platformString),
                        "MediaDrm string passthrough");
                Log.i(TAG, "GUEST_L5_DRM mode=platform bytes=" + platformBytes.kind()
                        + " string=" + platformString.kind() + " ok=true");
            }
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(Character.forDigit((b & 0xff) >>> 4, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    @FunctionalInterface
    private interface Read {
        Object run() throws Throwable;
    }

    private record Outcome(Object value, Throwable error) {
        boolean matches(Outcome other) {
            if (error != null || other.error != null) {
                return error != null && other.error != null && error.getClass() == other.error.getClass();
            }
            return Objects.deepEquals(value, other.value);
        }

        String kind() {
            return error == null ? "value" : error.getClass().getSimpleName();
        }
    }

    private static Outcome capture(Read read) throws Throwable {
        try {
            return new Outcome(read.run(), null);
        } catch (IOException | RuntimeException error) {
            return new Outcome(null, error);
        }
    }

    private static void require(boolean condition, String label) {
        if (!condition) throw new AssertionError(label);
    }
}
