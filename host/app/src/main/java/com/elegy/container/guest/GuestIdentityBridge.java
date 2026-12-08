package com.elegy.container.guest;

import android.content.Context;
import android.media.MediaDrm;
import android.util.AtomicFile;

import com.elegy.container.core.NativeIo;
import com.elegy.container.core.VirtualConfiguration;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HashMap;
import java.util.Map;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

public final class GuestIdentityBridge {
    private static final String MODEL = "ro.product.model";
    private static final String DRM_ID = "deviceUniqueId";
    private static final String IDENTITY_MODE = "debug.container.identity";
    private static final String SYSTEM_PROPERTIES = "android.os.SystemProperties";
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private GuestIdentityBridge() {}

    static final class Snapshot {
        final Map<String, String> properties;
        private final byte[] drmId;
        final VirtualConfiguration config;

        Snapshot(Map<String, String> properties, byte[] drmId, VirtualConfiguration config) {
            this.properties = Map.copyOf(properties);
            this.drmId = drmId;
            this.config = config;
        }
    }

    static Snapshot snapshot(Context host, String pkg, String model, VirtualConfiguration config)
            throws Exception {
        Map<String, String> values = new HashMap<>();
        if (model != null) values.put(MODEL, setModel(model));
        for (String key : new String[]{"ro.product.brand", "ro.product.manufacturer", "ro.product.device",
                "ro.product.name", "ro.build.fingerprint"}) {
            values.put(key, platformGet(key, ""));
        }
        return new Snapshot(values, deriveId(loadSeed(host), pkg), config);
    }

    private static String setModel(String model) {
        NativeIo.nativeSetVirtualModel(model);
        String nativeModel = NativeIo.nativePropProbe(MODEL);
        if (!model.equals(nativeModel) || !BuildOverride.apply(nativeModel)) {
            throw new IllegalStateException("model property did not apply");
        }
        return nativeModel;
    }

    static Snapshot updateConfiguration(Snapshot old, String model, VirtualConfiguration config) {
        Map<String, String> values = new HashMap<>(old.properties);
        if (values.containsKey(MODEL) && !model.equals(values.get(MODEL))) {
            values.put(MODEL, setModel(model));
        }
        return new Snapshot(values, old.drmId, config);
    }

    /** Read the installed model through the same Java, Build and PLT paths as guest code. */
    static String readAppliedModel(Snapshot snapshot, String expected) {
        if (!snapshot.properties.containsKey(MODEL)) return null; // debug nonio
        String actual = get(MODEL);
        if (!expected.equals(actual) || !actual.equals(android.os.Build.MODEL)
                || !actual.equals(NativeIo.nativePropProbe(MODEL))) {
            throw new IllegalStateException("model readback mismatch");
        }
        return actual;
    }

    private static synchronized byte[] loadSeed(Context host) throws IOException {
        File directory = host.getNoBackupFilesDir();
        AtomicFile seed = new AtomicFile(new File(directory, "container-identity-seed"));
        // Multiple slot processes may start for the first time concurrently.
        try (var lockFile = new RandomAccessFile(new File(directory, "container-identity-seed.lock"), "rw");
             var channel = lockFile.getChannel();
             var lock = channel.lock()) {
            if (seed.getBaseFile().exists()) {
                byte[] stored = seed.readFully();
                if (stored.length != 32) throw new IOException("invalid container identity seed");
                return stored;
            }
            byte[] value = new byte[32];
            new SecureRandom().nextBytes(value);
            FileOutputStream out = seed.startWrite();
            try {
                out.write(value);
                seed.finishWrite(out);
            } catch (IOException | RuntimeException e) {
                seed.failWrite(out);
                throw e;
            }
            // AtomicFile.finishWrite logs rename/sync failures rather than throwing.
            byte[] stored = seed.readFully();
            if (!java.util.Arrays.equals(stored, value)) throw new IOException("identity seed was not saved");
            return stored;
        }
    }

    static byte[] deriveId(byte[] seed, String pkg) throws java.security.GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(seed, "HmacSHA256"));
        return mac.doFinal(("android-container/MediaDrm/deviceUniqueId/v1\0" + pkg)
                .getBytes(StandardCharsets.UTF_8));
    }

    private static final class Platform {
        static final Method GET;
        static {
            try {
                GET = Class.forName(SYSTEM_PROPERTIES).getMethod("get", String.class, String.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }
    }

    private static String platformGet(String key, String fallback) {
        try {
            return (String) Platform.GET.invoke(null, key, fallback);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    public static String get(String key) {
        return get(key, "");
    }

    public static String get(String key, String fallback) {
        Snapshot snapshot = currentSnapshot();
        String value = snapshot == null || key == null ? null : snapshot.properties.get(key);
        if (value == null) return platformGet(key, fallback);
        return value.isEmpty() ? fallback == null ? "" : fallback : value;
    }

    public static byte[] getPropertyByteArray(MediaDrm drm, String property) {
        byte[] id = drm == null ? null : virtualId(property);
        return id == null ? drm.getPropertyByteArray(property) : id.clone();
    }

    public static String getPropertyString(MediaDrm drm, String property) {
        byte[] id = drm == null ? null : virtualId(property);
        return id == null ? drm.getPropertyString(property) : hex(id);
    }

    private static String hex(byte[] id) {
        char[] chars = new char[id.length * 2];
        for (int i = 0; i < id.length; i++) {
            chars[i * 2] = HEX[(id[i] & 0xff) >>> 4];
            chars[i * 2 + 1] = HEX[id[i] & 0xf];
        }
        return new String(chars);
    }

    private static Snapshot currentSnapshot() {
        GuestRuntime runtime = GuestRuntime.get();
        return runtime == null ? null : runtime.identity;
    }

    private static byte[] virtualId(String property) {
        if (!DRM_ID.equals(property)) return null;
        // The probe's explicit disable overrides the live config, just as before.
        String mode = platformGet(IDENTITY_MODE, "");
        if ("0".equals(mode)) return null;
        Snapshot snapshot = currentSnapshot();
        return snapshot != null && ("1".equals(mode) || snapshot.config.identityEnabledOrLegacyDefault())
                ? snapshot.drmId : null;
    }

    static GuestPolicyBridge.Decision dispatchReflection(Method method, Object receiver, Object[] args) {
        Class<?> owner = method.getDeclaringClass();
        if (SYSTEM_PROPERTIES.equals(owner.getName()) && owner == Platform.GET.getDeclaringClass()
                && method.getName().equals("get") && (args.length == 1 || args.length == 2)
                && method.getParameterTypes()[0] == String.class
                && (args[0] == null || args[0] instanceof String)
                && (args.length == 1 || (method.getParameterTypes()[1] == String.class
                        && (args[1] == null || args[1] instanceof String)))) {
            Snapshot snapshot = currentSnapshot();
            if (snapshot != null && args[0] instanceof String key && snapshot.properties.containsKey(key)) {
                return new GuestPolicyBridge.Decision(get(key, args.length == 1 ? "" : (String) args[1]));
            }
        } else if (owner == MediaDrm.class && receiver instanceof MediaDrm && args.length == 1
                && args[0] instanceof String key) {
            byte[] id = virtualId(key);
            if (id != null && method.getName().equals("getPropertyByteArray")) {
                return new GuestPolicyBridge.Decision(id.clone());
            }
            if (id != null && method.getName().equals("getPropertyString")) {
                return new GuestPolicyBridge.Decision(hex(id));
            }
        }
        return null;
    }
}
