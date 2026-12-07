package com.elegy.container.proxy;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Process;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {32, 33, 34, 36})
public class PackageManagerProxyTest {
    private static final String GUEST = "guest.example";
    private static final String HOST = "host.example";
    private static final String OTHER = "other.example";

    private GuestRuntime rt;
    private Object pm;
    private Class<?> api;
    private int currentUser;
    private InstallSourceInfo source;
    private String[] packages;
    private boolean installerUnavailable;
    private int baseCalls;
    private Object installedSlice;

    @Before public void createProxy() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = GUEST;
        ai.targetSdkVersion = 35;
        ai.dataDir = Files.createTempDirectory(context.getCacheDir().toPath(), "pm").toString();
        PackageInfo pi = new PackageInfo();
        pi.packageName = GUEST;
        pi.signatures = new Signature[]{new Signature(new byte[]{1, 2, 3})};
        rt = new GuestRuntime(HOST, null, 0, 1, ai, pi, null, getClass().getClassLoader(), null, context, null);
        currentUser = (Integer) HiddenApi.callStatic("android.os.UserHandle", "myUserId", new Class<?>[0]);
        api = Class.forName("android.content.pm.IPackageManager");
        source = InstallSourceInfo.class.getConstructor(
                String.class, SigningInfo.class, String.class, String.class)
                .newInstance(null, null, null, "store.example");
        Object base = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, (p, method, args) -> {
            baseCalls++;
            switch (method.getName()) {
                case "getInstallerPackageName", "getInstallSourceInfo":
                    assertEquals(HOST, args[0]);
                    if (installerUnavailable) throw new IllegalArgumentException("Unknown package");
                    if (args.length == 2) assertEquals(currentUser, args[1]);
                    return method.getReturnType() == String.class ? "store.example" : source;
                case "getPackagesForUid":
                    return packages;
                case "getInstalledPackages":
                    return installedSlice;
                case "isPackageAvailable":
                    assertTrue(OTHER.equals(args[0]) || !Integer.valueOf(currentUser).equals(args[1]));
                    return false;
                default:
                    throw new AssertionError("Guest query reached the system PM: " + method.getName());
            }
        });
        pm = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api}, new PackageManagerProxy(rt, base, null));
    }

    @After public void close() {
        if (rt != null) rt.components.close();
    }

    private Object call(String name, Object... args) throws Throwable {
        for (Method method : api.getMethods()) {
            if (!name.equals(method.getName()) || method.getParameterCount() != args.length) continue;
            try {
                return method.invoke(pm, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
        throw new AssertionError("Missing platform method " + name);
    }

    private Object callWithOptionalUser(String name, Object... args) throws Throwable {
        for (Method method : api.getMethods()) {
            if (name.equals(method.getName()) && method.getParameterCount() == args.length + 1) {
                Object[] scoped = java.util.Arrays.copyOf(args, args.length + 1);
                scoped[args.length] = currentUser;
                return call(name, scoped);
            }
        }
        return call(name, args);
    }

    public static class InstalledPackages {
        final List<PackageInfo> system;
        Object received;

        InstalledPackages(List<PackageInfo> system) { this.system = system; }

        public List<PackageInfo> getInstalledPackages(int flags, int user) {
            received = flags;
            return system;
        }

        public List<PackageInfo> getInstalledPackages(long flags, int user) {
            received = flags;
            return system;
        }
    }

    public static class TypedInstalledPackages extends InstalledPackages {
        TypedInstalledPackages(List<PackageInfo> system) { super(system); }

        public List<PackageInfo> getInstalledPackages(PackageManager.PackageInfoFlags flags, int user) {
            received = flags;
            return system;
        }

        public List<PackageInfo> getInstalledPackages(PackageManager.PackageInfoFlags flags) {
            received = flags;
            return system;
        }
    }

    @Test public void installedPackagesNeverProjectsGuestIntoSystemOnlyOrForeignUser() throws Throwable {
        PackageInfo system = new PackageInfo();
        system.packageName = OTHER;
        InstalledPackages base = new InstalledPackages(List.of(system));
        var handler = new PackageManagerProxy(rt, base, null);
        Method ints = InstalledPackages.class.getMethod("getInstalledPackages", int.class, int.class);
        Method longs = InstalledPackages.class.getMethod("getInstalledPackages", long.class, int.class);
        assertSame(base.system, handler.invoke(null, ints, new Object[]{PackageManager.MATCH_SYSTEM_ONLY, currentUser}));
        assertSame(base.system, handler.invoke(null, longs, new Object[]{(long) PackageManager.MATCH_SYSTEM_ONLY, currentUser}));
        assertSame(base.system, handler.invoke(null, longs, new Object[]{0L, currentUser + 1}));
        assertInstalledGuest(handler.invoke(null, ints, new Object[]{0, currentUser}));
        long highFlag = 1L << 36;
        assertInstalledGuest(handler.invoke(null, longs, new Object[]{highFlag, currentUser}));
        assertEquals(highFlag, base.received);

        if (android.os.Build.VERSION.SDK_INT >= 33) {
            var typed = new TypedInstalledPackages(base.system);
            var typedHandler = new PackageManagerProxy(rt, typed, null);
            Method flags = TypedInstalledPackages.class.getMethod(
                    "getInstalledPackages", PackageManager.PackageInfoFlags.class, int.class);
            Method publicFlags = TypedInstalledPackages.class.getMethod(
                    "getInstalledPackages", PackageManager.PackageInfoFlags.class);
            var systemFlags = PackageManager.PackageInfoFlags.of(highFlag | PackageManager.MATCH_SYSTEM_ONLY);
            assertSame(base.system, typedHandler.invoke(null, publicFlags, new Object[]{systemFlags}));
            assertSame(base.system, typedHandler.invoke(null, flags, new Object[]{systemFlags, currentUser}));
            assertSame(systemFlags, typed.received);
            var regularFlags = PackageManager.PackageInfoFlags.of(highFlag);
            assertInstalledGuest(typedHandler.invoke(null, publicFlags, new Object[]{regularFlags}));
            assertInstalledGuest(typedHandler.invoke(null, flags, new Object[]{regularFlags, currentUser}));
            assertSame(base.system, typedHandler.invoke(null, flags, new Object[]{regularFlags, currentUser + 1}));
        }
    }

    private static void assertInstalledGuest(Object result) {
        assertEquals(List.of(OTHER, GUEST), ((List<?>) result).stream().map(PackageInfo.class::cast)
                .map(info -> info.packageName).toList());
    }

    @Test public void installedPackageBinderSlicePreservesTheSystemOnlyResult() throws Throwable {
        Method method = java.util.Arrays.stream(api.getMethods())
                .filter(m -> m.getName().equals("getInstalledPackages")).findFirst().orElseThrow();
        PackageInfo system = new PackageInfo();
        system.packageName = OTHER;
        installedSlice = ProxySupport.parceledSlice(List.of(system), method.getReturnType());
        assertNotNull(installedSlice);
        assertSame(installedSlice, call("getInstalledPackages", PackageManager.MATCH_SYSTEM_ONLY, currentUser));
        assertSame(installedSlice, call("getInstalledPackages", 0, currentUser + 1));
        Object projected = call("getInstalledPackages", 0, currentUser);
        assertInstalledGuest(HiddenApi.call(projected, null, "getList", new Class<?>[0]));
        assertEquals(List.of(system), HiddenApi.call(installedSlice, null, "getList", new Class<?>[0]));
    }

    @Test public void guestInstallerProvenanceUsesHostAndSurvivesMissingMetadata() throws Throwable {
        assertEquals("store.example", call("getInstallerPackageName", GUEST));
        assertSame(source, callWithOptionalUser("getInstallSourceInfo", GUEST));
        installerUnavailable = true;
        assertNull(call("getInstallerPackageName", GUEST));
        assertNull(((InstallSourceInfo) callWithOptionalUser("getInstallSourceInfo", GUEST))
                .getInstallingPackageName());
    }

    @Test public void guestPackageStateUsesLocalMetadataOnlyForCurrentUser() throws Throwable {
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                call("getApplicationEnabledSetting", GUEST, currentUser));
        assertEquals(true, call("isPackageAvailable", GUEST, currentUser));
        assertEquals(Process.myUid(), call("getPackageUid", GUEST, 0, currentUser));
        assertArrayEquals(new int[0], (int[]) call("getPackageGids", GUEST, 0, currentUser));
        assertEquals(35, call("getTargetSdkVersion", GUEST));
        assertEquals(false, call("getApplicationHiddenSettingAsUser", GUEST, currentUser));
        assertEquals(false, call("isInstantApp", GUEST, currentUser));
        assertEquals(0, baseCalls);
        assertEquals(false, call("isPackageAvailable", GUEST, currentUser + 1));
        assertEquals(false, call("isPackageAvailable", OTHER, currentUser));
        assertEquals(2, baseCalls);
    }

    @Test public void packagesForOwnUidAlwaysIncludeGuestWithoutHostOrDuplicates() throws Throwable {
        assertArrayEquals(new String[]{GUEST}, (String[]) call("getPackagesForUid", Process.myUid()));
        packages = new String[]{OTHER};
        assertArrayEquals(new String[]{OTHER, GUEST}, (String[]) call("getPackagesForUid", Process.myUid()));
        packages = new String[]{HOST, OTHER, GUEST};
        assertArrayEquals(new String[]{GUEST, OTHER}, (String[]) call("getPackagesForUid", Process.myUid()));
        assertArrayEquals(new String[]{HOST, OTHER, GUEST}, packages);
        assertSame(packages, call("getPackagesForUid", Process.myUid() + 1));
    }

    @Test public void signingQueriesUseGuestCertificatesAndNeverHostIdentity() throws Throwable {
        byte[] cert = rt.pi.signatures[0].toByteArray();
        byte[] sha256 = MessageDigest.getInstance("SHA-256").digest(cert);
        assertEquals(true, call("hasSigningCertificate", GUEST, cert, PackageManager.CERT_INPUT_RAW_X509));
        assertEquals(true, call("hasSigningCertificate", GUEST, sha256, PackageManager.CERT_INPUT_SHA256));
        assertEquals(false, call("hasSigningCertificate", GUEST, cert, PackageManager.CERT_INPUT_SHA256));
        assertEquals(true, call("hasUidSigningCertificate", Process.myUid(), cert, PackageManager.CERT_INPUT_RAW_X509));
        assertEquals(PackageManager.SIGNATURE_MATCH, callWithOptionalUser("checkSignatures", GUEST, GUEST));
        assertEquals(PackageManager.SIGNATURE_UNKNOWN_PACKAGE, callWithOptionalUser("checkSignatures", HOST, GUEST));
        assertEquals(PackageManager.SIGNATURE_UNKNOWN_PACKAGE, callWithOptionalUser("checkSignatures", OTHER, GUEST));
        assertEquals(PackageManager.SIGNATURE_UNKNOWN_PACKAGE, call("checkUidSignatures", Process.myUid(), 1000));
        assertEquals(0, baseCalls);
    }
}
