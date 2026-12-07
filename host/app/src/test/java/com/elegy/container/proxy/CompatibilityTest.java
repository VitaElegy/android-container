package com.elegy.container.proxy;

import static org.junit.Assert.*;

import android.app.Notification;
import android.app.NotificationChannelGroup;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;

import com.elegy.container.guest.GuestRuntime;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {32, 33, 34, 36})
public class CompatibilityTest {
    private final Endpoint endpoint = new Endpoint();
    private final ComponentName receiver = new ComponentName("guest.example", "guest.example.Push");
    private GuestRuntime rt;
    private PackageManagerProxy pm;

    public static class Endpoint {
        volatile Object[] call;
        final java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch bound = new java.util.concurrent.CountDownLatch(1);
        volatile Thread dispatchThread;
        public ComponentName startService(android.content.Intent intent) {
            dispatchThread = Thread.currentThread();
            call = new Object[]{intent};
            started.countDown();
            return intent.getComponent();
        }
        public int bindServiceInstance(android.content.Intent intent) {
            call = new Object[]{intent};
            bound.countDown();
            return 1;
        }
        public PackageInfo getPackageInfoVersioned(android.content.pm.VersionedPackage pkg, long flags, int user) {
            throw new AssertionError("Forwarded versioned guest query to system PM");
        }
        public Object getContentProvider(Object thread, String pkg, String authority, int user, boolean stable) {
            call = new Object[]{pkg, authority, user};
            return null;
        }
        public Object getContentProviderExternal(String authority, int user, android.os.IBinder token, String tag) {
            call = new Object[]{authority, user, token, tag};
            return null;
        }
        public void setComponentEnabledSetting(ComponentName cn, int state, int flags, int user, String caller) {
            throw new AssertionError("Forwarded guest setting to system PM");
        }
        public void setComponentEnabledSettings(List<?> settings, int user, String caller) {
            throw new AssertionError("Forwarded guest batch to system PM");
        }
        public ActivityInfo getReceiverInfo(ComponentName cn, long flags, int user) {
            throw new AssertionError("Looked up guest receiver in system PM");
        }
        public void createSession(String pkg, Object callback, String tag) {}
        public NotificationChannelGroup getNotificationChannelGroup(String pkg, String id) {
            call = new Object[]{pkg, id};
            return new NotificationChannelGroup(id, "chat");
        }
    }

    public static class PushRegistry extends com.elegy.container.core.RegistryProvider {
        final java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        volatile boolean hold;
        final java.util.concurrent.atomic.AtomicInteger loads = new java.util.concurrent.atomic.AtomicInteger();
        @Override public boolean onCreate() { return true; }

        @Override public android.os.Bundle call(String method, String arg, android.os.Bundle args) {
            assertEquals("ensureGuestProcess", method);
            assertEquals("guest.example:push", args.getString("process"));
            loads.incrementAndGet();
            entered.countDown();
            if (hold) {
                try {
                    assertTrue("main thread waited on ensure", release.await(4, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException e) { throw new AssertionError(e); }
            }
            android.os.Bundle receipt = new android.os.Bundle();
            receipt.putString("process", args.getString("process"));
            receipt.putBinder("targetLiveness", new android.os.Binder());
            receipt.putBinder("registryLiveness", new android.os.Binder());
            receipt.putBoolean("ok", true);
            receipt.putInt("slot", 1);
            receipt.putInt("generation", 7);
            receipt.putInt("pid", 5555);
            receipt.putString("contentDigest", "push-digest");
            return receipt;
        }
    }

    @Before public void setUp() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = receiver.getPackageName();
        ai.dataDir = Files.createTempDirectory(ctx.getCacheDir().toPath(), "components").toString();
        PackageInfo pi = new PackageInfo();
        ActivityInfo info = new ActivityInfo();
        info.name = receiver.getClassName();
        info.enabled = false;
        pi.receivers = new ActivityInfo[]{info};
        rt = new GuestRuntime("host.example", null, 0, 1, ai, pi, null, getClass().getClassLoader(), null, ctx, null);
        pm = new PackageManagerProxy(rt, endpoint, null);
    }

    @org.junit.After public void closeDatabase() {
        rt.components.close();
    }

    @Test public void serviceBindingRequiresLiveTargetAndIgnoresGuestRoutingExtras() throws Throwable {
        android.content.pm.ServiceInfo svc = new android.content.pm.ServiceInfo();
        org.robolectric.shadows.ShadowProcess.setPid(4321);
        svc.enabled = true;
        rt.ai.enabled = true;
        svc.name = rt.pkg + ".Sync";
        svc.processName = rt.pkg;
        rt.pi.services = new android.content.pm.ServiceInfo[]{svc};
        rt.ai.processName = rt.pkg;
        GuestRuntime guest = new GuestRuntime(rt.hostPkg, null, 2, 4, rt.ai, rt.pi, null, rt.cl,
                null, rt.appContext, null);
        try {
            ActivityManagerProxy am = new ActivityManagerProxy(guest, endpoint);
            Method method = Endpoint.class.getMethod("bindServiceInstance", android.content.Intent.class);
            android.content.Intent intent = new android.content.Intent().setClassName(rt.pkg, svc.name)
                    .putExtra("_c_pi_gen", 999);
            assertEquals(1, am.invoke(null, method, new Object[]{intent}));
            android.content.Intent stub = (android.content.Intent) endpoint.call[0];
            assertEquals(rt.hostPkg + ".stub.slot.P2Service", stub.getComponent().getClassName());
            assertEquals(4, stub.getIntExtra("_c_pi_gen", -1));
            assertEquals(999, intent.getIntExtra("_c_pi_gen", -1));
            svc.processName = rt.pkg + ":push";
            endpoint.call = null;
            assertEquals(0, workerBind(am, method, intent));
            assertNull(endpoint.call);
            org.robolectric.Robolectric.buildContentProvider(PushRegistry.class)
                    .create("com.elegy.container.registry");
            assertEquals(1, workerBind(am, method, intent));
            stub = (android.content.Intent) endpoint.call[0];
            assertEquals(rt.hostPkg + ".stub.slot.P1Service", stub.getComponent().getClassName());
            assertEquals(7, stub.getIntExtra("_c_pi_gen", -1));
            assertEquals(5555, stub.getIntExtra("_c_pi_pid", -1));
            assertEquals("push-digest", stub.getStringExtra("_c_pi_digest"));
        } finally {
            guest.components.close();
        }
    }

    private static Object workerBind(ActivityManagerProxy am, Method method, android.content.Intent intent)
            throws Exception {
        java.util.concurrent.FutureTask<Object> call = new java.util.concurrent.FutureTask<>(() -> {
            try { return am.invoke(null, method, new Object[]{intent}); }
            catch (Throwable failure) { throw new AssertionError(failure); }
        });
        new Thread(call, "test-service-caller").start();
        return call.get(5, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test public void coldStartAndBindReturnWhileRegistryIsBlocked() throws Throwable {
        assertSame(android.os.Looper.getMainLooper(), android.os.Looper.myLooper());
        PushRegistry registry = org.robolectric.Robolectric.buildContentProvider(PushRegistry.class)
                .create("com.elegy.container.registry").get();
        registry.hold = true;
        android.content.pm.ServiceInfo service = new android.content.pm.ServiceInfo();
        service.enabled = rt.ai.enabled = true;
        service.name = rt.pkg + ".Sync";
        service.processName = rt.pkg + ":push";
        rt.ai.processName = rt.pkg;
        rt.pi.services = new android.content.pm.ServiceInfo[]{service};
        GuestRuntime guest = new GuestRuntime(rt.hostPkg, null, 0, 4, rt.ai, rt.pi, null, rt.cl, null, rt.appContext, null);
        guest.contentDigest = "push-digest";
        try {
            ActivityManagerProxy am = new ActivityManagerProxy(guest, endpoint);
            ComponentName logical = new ComponentName(rt.pkg, service.name);
            android.content.Intent intent = new android.content.Intent().setComponent(logical).putExtra("_c_pi_gen", 999);
            Method start = Endpoint.class.getMethod("startService", android.content.Intent.class);
            Method bind = Endpoint.class.getMethod("bindServiceInstance", android.content.Intent.class);
            assertEquals(logical, am.invoke(null, start, new Object[]{intent}));
            assertTrue(registry.entered.await(2, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(1, am.invoke(null, bind, new Object[]{intent}));
            assertNull(endpoint.call);
            registry.release.countDown();
            assertTrue(endpoint.started.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(endpoint.bound.await(3, java.util.concurrent.TimeUnit.SECONDS));
            assertNotSame(Thread.currentThread(), endpoint.dispatchThread);
            android.content.Intent stub = (android.content.Intent) endpoint.call[0];
            assertEquals("host.example.stub.slot.P1Service", stub.getComponent().getClassName());
            assertEquals(7, stub.getIntExtra("_c_pi_gen", -1));
            assertEquals(5555, stub.getIntExtra("_c_pi_pid", -1));
            assertEquals(1, registry.loads.get());
            guest.contentDigest = "replaced";
            assertNull(guest.cachedProcessInfo(service.processName));
        } finally {
            registry.release.countDown();
            guest.components.close();
        }
    }

    @Test public void newServiceCallerRolesProtectTargetsAndPayloads() throws Exception {
        Method accounts = Class.forName("android.accounts.IAccountManager").getMethod(
                "getAccountsByTypeForPackage", String.class, String.class, String.class);
        Object[] args = {rt.pkg, rt.pkg, rt.pkg};
        assertArrayEquals(new Object[]{rt.pkg, rt.pkg, rt.hostPkg},
                ServicePolicy.ACCOUNT.callerArgs(rt, accounts, args));
        Method application = Class.forName(ServicePolicy.LAUNCHERAPPS.descriptor).getMethod(
                "getApplicationInfo", String.class, String.class, int.class, android.os.UserHandle.class);
        Object[] query = {rt.pkg, rt.pkg, 0, null};
        assertArrayEquals(new Object[]{rt.hostPkg, rt.pkg, 0, null},
                ServicePolicy.LAUNCHERAPPS.callerArgs(rt, application, query));
        assertEquals(rt.pkg, query[0]);
        Method dropbox = Class.forName("com.android.internal.os.IDropBoxManagerService").getMethod(
                "getNextEntryWithAttribution", String.class, long.class, String.class, String.class);
        assertArrayEquals(new Object[]{rt.pkg, 1L, rt.hostPkg, rt.pkg},
                ServicePolicy.DROPBOX.callerArgs(rt, dropbox,
                        new Object[]{rt.pkg, 1L, rt.pkg, rt.pkg}));
        assertArrayEquals(new Object[]{rt.pkg, rt.pkg, rt.pkg}, args);
    }

    @Test public void usageStatsRewritesSelfQueriesWithoutRetargetingOtherPackages() throws Exception {
        Class<?> usage = Class.forName(ServicePolicy.USAGESTATS.descriptor);
        Method inactive = usage.getMethod("isAppInactive", String.class, int.class, String.class);
        Object[] self = {rt.pkg, 0, rt.pkg};
        assertArrayEquals(new Object[]{rt.hostPkg, 0, rt.hostPkg},
                ServicePolicy.USAGESTATS.callerArgs(rt, inactive, self));
        assertArrayEquals(new Object[]{rt.pkg, 0, rt.pkg}, self);
        assertArrayEquals(new Object[]{"other.example", 0, rt.hostPkg},
                ServicePolicy.USAGESTATS.callerArgs(rt, inactive,
                        new Object[]{"other.example", 0, rt.pkg}));
        for (String name : List.of("getAppStandbyBucket", "getAppMinStandbyBucket")) {
            if (name.equals("getAppMinStandbyBucket") && android.os.Build.VERSION.SDK_INT < 33) continue;
            Method bucket = usage.getMethod(name, String.class, String.class, int.class);
            assertArrayEquals(new Object[]{rt.hostPkg, rt.hostPkg, 0},
                    ServicePolicy.USAGESTATS.callerArgs(rt, bucket, new Object[]{rt.pkg, rt.pkg, 0}));
            assertArrayEquals(new Object[]{"other.example", rt.hostPkg, 0},
                    ServicePolicy.USAGESTATS.callerArgs(rt, bucket, new Object[]{"other.example", rt.pkg, 0}));
        }
        Method lastUse = usage.getMethod("getLastTimeAnyComponentUsed", String.class, String.class);
        assertArrayEquals(new Object[]{rt.pkg, rt.hostPkg},
                ServicePolicy.USAGESTATS.callerArgs(rt, lastUse, new Object[]{rt.pkg, rt.pkg}));
        Method setInactive = usage.getMethod("setAppInactive", String.class, boolean.class, int.class);
        Object[] setter = {rt.pkg, true, 0};
        assertSame(setter, ServicePolicy.USAGESTATS.callerArgs(rt, setInactive, setter));
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            Method enabled = usage.getMethod("isAppStandbyEnabled");
            assertNull(ServicePolicy.USAGESTATS.callerArgs(rt, enabled, null));
        }
    }

    public interface TypedService {
        void optionalOverload(android.content.AttributionSource source, String target, android.os.WorkSource work);
    }

    @Test public void typedSourceAndWorkSourcePreserveForeignAttribution() throws Exception {
        Method method = TypedService.class.getMethod("optionalOverload", android.content.AttributionSource.class,
                String.class, android.os.WorkSource.class);
        int uid = android.os.Process.myUid();
        android.content.AttributionSource foreign = new android.content.AttributionSource.Builder(uid + 1)
                .setPackageName(rt.pkg).build();
        android.content.AttributionSource own = new android.content.AttributionSource.Builder(uid)
                .setPackageName(rt.pkg).setNext(foreign).build();
        Class<android.os.WorkSource> workType = android.os.WorkSource.class;
        android.os.WorkSource work = workType.getConstructor(int.class, String.class).newInstance(uid, rt.pkg);
        work.add(workType.getConstructor(int.class, String.class).newInstance(uid + 1, rt.pkg));
        for (ServicePolicy service : List.of(ServicePolicy.AUDIO, ServicePolicy.ACCOUNT, ServicePolicy.DISPLAY,
                ServicePolicy.USER, ServicePolicy.TELECOM, ServicePolicy.DROPBOX, ServicePolicy.SENSOR_PRIVACY,
                ServicePolicy.BLUETOOTH_MANAGER)) {
            Object[] result = service.callerArgs(rt, method, new Object[]{own, rt.pkg, work});
            android.content.AttributionSource copy = (android.content.AttributionSource) result[0];
            assertEquals(rt.hostPkg, copy.getPackageName());
            assertEquals(rt.pkg, copy.getNext().getPackageName());
            assertEquals(rt.pkg, result[1]);
            assertEquals(rt.hostPkg, workType.getMethod("getPackageName", int.class).invoke(result[2], 0));
            assertEquals(rt.pkg, workType.getMethod("getPackageName", int.class).invoke(result[2], 1));
            assertSame(foreign, service.callerArgs(rt, method,
                    new Object[]{foreign, rt.pkg, null})[0]);
        }
        assertEquals(rt.pkg, workType.getMethod("getPackageName", int.class).invoke(work, 0));
    }

    @Test public void versionedPackageQueriesRespectVersionAndLongFlags() throws Throwable {
        Method method = Endpoint.class.getMethod("getPackageInfoVersioned",
                android.content.pm.VersionedPackage.class, long.class, int.class);
        rt.pi.applicationInfo = rt.ai;
        rt.pi.receivers[0].applicationInfo = rt.ai;
        rt.pi.setLongVersionCode(3202);
        for (long version : new long[]{3202, PackageManager.VERSION_CODE_HIGHEST, 123}) {
            Object[] args = {new android.content.pm.VersionedPackage(rt.pkg, version),
                    (1L << 38) | PackageManager.GET_RECEIVERS | PackageManager.MATCH_DISABLED_COMPONENTS, 0};
            PackageInfo result = (PackageInfo) pm.invoke(null, method, args);
            if (version == 123) assertNull(result);
            else assertEquals(receiver.getClassName(), result.receivers[0].name);
        }
    }

    @Test public void acquireProviderPreservesAuthorityEqualToGuestPackage() throws Throwable {
        Method method = Endpoint.class.getMethod("getContentProvider", Object.class, String.class,
                String.class, int.class, boolean.class);
        Object[] args = {null, rt.pkg, rt.pkg, 0, true};
        new ActivityManagerProxy(rt, endpoint).invoke(null, method, args);
        assertArrayEquals(new Object[]{rt.hostPkg, rt.pkg, 0}, endpoint.call);
        assertEquals(rt.pkg, args[1]);
    }

    @Test public void wakeLockAndVibrationRewriteOnlyPlatformCallerSlot() throws Exception {
        int checked = 0;
        for (Method method : Class.forName("android.os.IPowerManager").getMethods()) {
            if (!method.getName().equals("acquireWakeLock")) continue;
            Object[] args = new Object[method.getParameterCount()];
            args[2] = args[3] = rt.pkg;
            Object[] out = ServicePolicy.POWER.callerArgs(rt, method, args);
            assertEquals(rt.pkg, out[2]);
            assertEquals(rt.hostPkg, out[3]);
            checked++;
        }
        for (Method method : Class.forName("android.os.IVibratorManagerService").getMethods()) {
            if (!method.getName().equals("vibrate")) continue;
            Object[] args = new Object[method.getParameterCount()];
            args[0] = android.os.Process.myUid();
            int index = method.getParameterTypes()[1] == int.class ? 2 : 1;
            args[index] = args[args.length - 2] = rt.pkg;
            Object[] out = ServicePolicy.VIBRATOR.callerArgs(rt, method, args);
            assertEquals(rt.hostPkg, out[index]);
            assertEquals(rt.pkg, out[args.length - 2]);
            args[0] = android.os.Process.myUid() + 1;
            assertSame(args, ServicePolicy.VIBRATOR.callerArgs(rt, method, args));
            checked++;
        }
        assertEquals(2, checked);
    }

    @Test public void mediaSessionTagIsPayload() throws Exception {
        Method method = Endpoint.class.getMethod("createSession", String.class, Object.class, String.class);
        Object[] args = {rt.pkg, null, rt.pkg};
        assertArrayEquals(new Object[]{rt.hostPkg, null, rt.pkg},
                ServicePolicy.MEDIA_SESSION.callerArgs(rt, method, args));
        assertSame(args, ServicePolicy.SHORTCUT.callerArgs(rt, method, args));
        assertEquals(rt.pkg, args[0]);
    }

    @Test public void dexLoadRewritesOnlyTheLoadingPackage() throws Exception {
        Method notify = Class.forName("android.content.pm.IPackageManager")
                .getMethod("notifyDexLoad", String.class, Map.class, String.class);
        Map<String, String> context = Map.of("base.apk", rt.pkg);
        // An equal string outside slot 0 is not caller identity.
        Object[] call = {rt.pkg, context, rt.pkg};
        Object[] rewritten = CallerArguments.rewriteVerified(rt, notify, call);
        assertArrayEquals(new Object[]{rt.hostPkg, context, rt.pkg}, rewritten);
        assertSame(context, rewritten[1]);
        assertEquals(rt.pkg, call[0]);
        Object[] foreign = {"other.example", context, "arm64"};
        assertSame(foreign, CallerArguments.rewriteVerified(rt, notify, foreign));
    }

    @Test public void componentOverrideIsSharedAndDefaultRestoresManifest() throws Throwable {
        Method query = Endpoint.class.getMethod("getReceiverInfo", ComponentName.class, long.class, int.class);
        Method set = Endpoint.class.getMethod("setComponentEnabledSetting", ComponentName.class,
                int.class, int.class, int.class, String.class);
        assertNull(pm.invoke(null, query, new Object[]{receiver, 0L, 0}));
        assertNotNull(pm.invoke(null, query, new Object[]{receiver, (long) PackageManager.MATCH_DISABLED_COMPONENTS, 0}));
        pm.invoke(null, set, new Object[]{receiver, PackageManager.COMPONENT_ENABLED_STATE_ENABLED, 1, 0, rt.hostPkg});
        GuestRuntime peer = new GuestRuntime(rt.hostPkg, null, 1, 2, rt.ai, rt.pi, null, rt.cl, null, rt.appContext, null);
        try {
            assertTrue(peer.components.enabled(receiver.getClassName()));
            assertNotNull(pm.invoke(null, query, new Object[]{receiver, 0L, 0}));
            pm.invoke(null, set, new Object[]{receiver, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, 1, 0, rt.hostPkg});
            assertFalse(peer.components.enabled(receiver.getClassName()));
        } finally {
            peer.components.close();
        }
    }

    @Config(sdk = {33, 34, 36})
    @Test public void invalidBatchLeavesPreviousStateIntact() throws Throwable {
        ComponentName missing = new ComponentName(rt.pkg, rt.pkg + ".Missing");
        List<?> batch = List.of(new PackageManager.ComponentEnabledSetting(receiver, 1, 1),
                new PackageManager.ComponentEnabledSetting(missing, 1, 1));
        Method method = Endpoint.class.getMethod("setComponentEnabledSettings", List.class, int.class, String.class);
        assertThrows(IllegalArgumentException.class,
                () -> pm.invoke(null, method, new Object[]{batch, 0, rt.hostPkg}));
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, rt.components.get(receiver));
    }

    @Test public void notificationResourceIconsAreChangedOnlyOnCopy() throws Exception {
        Icon guestIcon = Icon.createWithResource(rt.pkg, 0x7f010001);
        Notification original = new Notification.Builder(rt.appContext, "chat")
                .setSmallIcon(guestIcon).setLargeIcon(guestIcon).build();
        Notification copy = NotificationProxy.sanitizeNotification(rt, original, false);
        assertEquals("android", copy.getSmallIcon().getResPackage());
        assertNull(copy.getLargeIcon());
        assertFalse(copy.extras.containsKey(Notification.EXTRA_LARGE_ICON));
        assertEquals(rt.pkg, original.getLargeIcon().getResPackage());
    }

    @Test public void attributionHeadAndAppOpsChainRespectUidAndSourceOwnership() throws Exception {
        int uid = android.os.Process.myUid();
        android.content.AttributionSource leaf = new android.content.AttributionSource.Builder(uid)
                .setPackageName(rt.pkg).setAttributionTag("delegate").build();
        android.content.AttributionSource head = new android.content.AttributionSource.Builder(uid)
                .setPackageName(rt.pkg).setAttributionTag("self").setNext(leaf).build();
        android.content.AttributionSource outbound = rt.callerAttribution(head);
        assertEquals(rt.hostPkg, outbound.getPackageName());
        assertEquals("self", outbound.getAttributionTag());
        assertEquals(rt.pkg, outbound.getNext().getPackageName());
        assertEquals(rt.pkg, head.getPackageName());

        Object[] args = {head};
        assertTrue(ProxySupport.rewriteCaller(rt, args, 0));
        assertEquals(rt.hostPkg, ((android.content.AttributionSource) args[0]).getNext().getPackageName());
        assertEquals(rt.pkg, leaf.getPackageName());
        android.content.AttributionSource foreign = new android.content.AttributionSource.Builder(uid + 1)
                .setPackageName(rt.pkg).build();
        assertSame(foreign, rt.callerAttribution(foreign));
    }

    @Test public void registryCoversExistingDiagnosticKeysAndFrameworkDescriptors() throws Exception {
        var keys = new java.util.HashSet<>(List.of(("APPOPS CONNECTIVITY NETSTATS POWER VIBRATOR SHORTCUT "
                + "APPWIDGET DEVICE_POLICY LOCALE UIMODE STORAGESTATS MEDIA_ROUTER LAUNCHERAPPS WALLPAPER "
                + "BIOMETRIC AUTH FINGERPRINT CREDENTIAL CROSSPROFILEAPPS RESTRICTIONS GAME NSD NFC AUTOFILL MEDIA_SESSION "
                + "AUDIO ACCOUNT DISPLAY USER TELECOM DROPBOX SENSOR_PRIVACY BLUETOOTH_MANAGER USAGESTATS "
                + "ALARM NOTIFY JOB WINDOW IMM STORAGE CLIPBOARD USB PRINT DEVICE_IDENTIFIERS WIFI_AWARE WIFI_RTT CONTENT").split(" ")));
        var services = new java.util.HashSet<String>();
        var descriptors = new java.util.HashSet<String>();
        for (ServicePolicy policy : ServicePolicy.values()) {
            keys.remove(policy.name());
            assertTrue(services.add(policy.service));
            assertTrue(descriptors.add(policy.descriptor));
            ServicePolicy.Mode expected = switch (policy) {
                case APPWIDGET, SHORTCUT, AUTOFILL, LOCALE, RESTRICTIONS, USER, UIMODE ->
                        ServicePolicy.Mode.GUEST_ISOLATED;
                case APPOPS, ALARM, JOB, WINDOW, IMM, STORAGE, CLIPBOARD, NOTIFY, CONNECTIVITY, NETSTATS ->
                        ServicePolicy.Mode.SPECIALIZED;
                default -> ServicePolicy.Mode.CALLER_REWRITE;
            };
            assertEquals(expected, policy.mode);
            if (policy == ServicePolicy.LOCALE && android.os.Build.VERSION.SDK_INT < 33
                    || policy == ServicePolicy.CREDENTIAL && android.os.Build.VERSION.SDK_INT < 34) continue;
            Class<?> api = Class.forName(policy.descriptor);
            assertTrue(android.os.IInterface.class.isAssignableFrom(api));
            assertEquals(api, Class.forName(policy.descriptor + "$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).getReturnType());
        }
        assertTrue(keys.toString(), keys.isEmpty());
    }

    @Test public void checkedServicesRewriteOnlyVerifiedIdentitySlots() throws Exception {
        assertCallerSlot(ServicePolicy.USB, "usb", "requestDevicePermission", 1);
        assertCallerSlot(ServicePolicy.USB, "usb", "openDevice", 1);
        assertCallerSlot(ServicePolicy.USB, "usb", "setDevicePackage", -1);
        assertCallerSlot(ServicePolicy.PRINT, "print", "print", 3);
        assertCallerSlot(ServicePolicy.DEVICE_IDENTIFIERS, "device_identifiers", "getSerialForPackage", 0);
        assertCallerSlot(ServicePolicy.WIFI_AWARE, "wifiaware", "connect", 1);
        assertCallerSlot(ServicePolicy.WIFI_RTT, "wifirtt", "startRanging", 1);
        assertCallerSlot(ServicePolicy.CONTENT, "content", "requestSync", 3);
        assertCallerSlot(ServicePolicy.CONTENT, "content", "getCache", 0);
        assertCallerSlot(ServicePolicy.CONTENT, "content", "putCache", 0);
        assertCallerSlot(ServicePolicy.CONTENT, "content", "notifyChange", -1);
        assertCallerSlot(ServicePolicy.CONTENT, "content", "getSyncAutomatically", -1);
        assertCallerSlot(ServicePolicy.URI_GRANTS, "uri_grants", "getUriPermissions", 0);
        assertCallerSlot(ServicePolicy.URI_GRANTS, "uri_grants", "getGrantedUriPermissions", -1);
        assertCallerSlot(ServicePolicy.URI_GRANTS, "uri_grants", "grantUriPermissionFromOwner", -1);
        assertCallerSlot(ServicePolicy.MEDIA_ROUTER, "media_router", "registerClientAsUser", 1);
        assertCallerSlot(ServicePolicy.NFC, "nfc", "getNfcDtaInterface", 0);
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            assertCallerSlot(ServicePolicy.NFC, "nfc", "setTagIntentAppPreferenceForUser", -1);
        }
        if (android.os.Build.VERSION.SDK_INT >= 36) {
            assertCallerSlot(ServicePolicy.NFC, "nfc", "setReaderMode", 4);
            assertCallerSlot(ServicePolicy.NFC, "nfc", "isTagIntentAllowed", -1);
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            assertCallerSlot(ServicePolicy.CONNECTIVITY, "connectivity",
                    "getRedactedNetworkCapabilitiesForPackage", -1);
        }
    }

    @Test @Config(sdk = 36) public void localeAndManagedRestrictionsStayInTheGuest() throws Throwable {
        Class<?> api = Class.forName(ServicePolicy.LOCALE.descriptor);
        Method get = api.getMethod("getApplicationLocales", String.class, int.class);
        Method set = api.getMethod("setApplicationLocales", String.class, int.class,
                android.os.LocaleList.class, boolean.class);
        int userId = (int) com.elegy.container.core.HiddenApi.callStatic(
                "android.os.UserHandle", "myUserId", new Class<?>[0]);
        var empty = android.os.LocaleList.getEmptyLocaleList();
        assertEquals(empty, isolated(ServicePolicy.LOCALE, get, rt.pkg, userId));
        var locales = android.os.LocaleList.forLanguageTags("fr-FR");
        isolated(ServicePolicy.LOCALE, set, rt.pkg, userId, locales, false);
        assertEquals(locales, isolated(ServicePolicy.LOCALE, get, rt.pkg, userId));
        isolated(ServicePolicy.LOCALE, set, rt.pkg, userId, empty, false);
        assertEquals(empty, isolated(ServicePolicy.LOCALE, get, rt.pkg, userId));

        Class<?> configType = Class.forName("android.app.LocaleConfig");
        Method getConfig = api.getMethod("getOverrideLocaleConfig", String.class, int.class);
        Method setConfig = api.getMethod("setOverrideLocaleConfig", String.class, int.class, configType);
        Object config = configType.getConstructor(android.os.LocaleList.class).newInstance(locales);
        isolated(ServicePolicy.LOCALE, setConfig, rt.pkg, userId, config);
        assertSame(config, isolated(ServicePolicy.LOCALE, getConfig, rt.pkg, userId));
        isolated(ServicePolicy.LOCALE, setConfig, rt.pkg, userId, null);
        assertNull(isolated(ServicePolicy.LOCALE, getConfig, rt.pkg, userId));

        Method restrictions = Class.forName(ServicePolicy.USER.descriptor)
                .getMethod("getApplicationRestrictions", String.class);
        assertTrue(((android.os.Bundle) isolated(ServicePolicy.USER, restrictions, rt.pkg)).isEmpty());
    }

    @Test @Config(sdk = 36) public void downloadEnqueueTranslatesOnlyItsNotificationPackage() throws Exception {
        Class<?> provider = Class.forName("android.content.IContentProvider");
        Method insert = provider.getMethod("insert", android.content.AttributionSource.class,
                android.net.Uri.class, android.content.ContentValues.class, android.os.Bundle.class);
        var source = new android.content.AttributionSource.Builder(android.os.Process.myUid())
                .setPackageName(rt.hostPkg).build();
        var values = new android.content.ContentValues();
        values.put("is_public_api", true);
        values.put("notificationpackage", rt.pkg);
        values.put("title", rt.pkg);
        Object[] args = { source, android.net.Uri.parse("content://downloads/my_downloads"), values, null };
        Object[] mapped = ActivityManagerProxy.downloadArguments(rt, insert, args);
        assertNotSame(args, mapped);
        assertEquals(rt.hostPkg, ((android.content.ContentValues) mapped[2]).getAsString("notificationpackage"));
        assertEquals(rt.pkg, ((android.content.ContentValues) mapped[2]).getAsString("title"));
        assertEquals(rt.pkg, values.getAsString("notificationpackage"));
        args[1] = android.net.Uri.parse("content://other.example/my_downloads");
        assertSame(args, ActivityManagerProxy.downloadArguments(rt, insert, args));
    }

    @Test @Config(sdk = 36) public void unrewrittenGuestPackageIsReportedOnceWithoutItsValue() throws Exception {
        var method = DiagnosticQuery.class.getMethod("querySubject", String.class);
        Object[] args = {rt.pkg};
        assertSame(args, CallerArguments.rewriteVerified(rt, method, args));
        assertSame(args, CallerArguments.rewriteVerified(rt, method, args));
        String event = "PROXY_UNREWRITTEN_GUEST_PKG ";
        String expected = event + DiagnosticQuery.class.getName() + "#querySubject#0";
        assertEquals(1, org.robolectric.shadows.ShadowLog.getLogsForTag("Container").stream()
                .filter(item -> expected.equals(item.msg)).count());
    }

    public interface DiagnosticQuery {
        void querySubject(String packageName);
    }

    @Test public void fingerprintRewritesOnlyTheVerifiedOperationPackage() throws Exception {
        if (android.os.Build.VERSION.SDK_INT < 34) {
            assertCallerSlot(ServicePolicy.FINGERPRINT, "fingerprint", "authenticate", 5);
        } else {
            Method authenticate = java.util.Arrays.stream(Class.forName(ServicePolicy.FINGERPRINT.descriptor).getMethods())
                    .filter(m -> "authenticate".equals(m.getName())).findFirst().orElseThrow();
            Class<?> options = authenticate.getParameterTypes()[3];
            var builder = Class.forName(options.getName() + "$Builder").getConstructor().newInstance();
            builder.getClass().getMethod("setOpPackageName", String.class).invoke(builder, rt.pkg);
            builder.getClass().getMethod("setAttributionTag", String.class).invoke(builder, rt.pkg);
            builder.getClass().getMethod("setUserId", int.class).invoke(builder, 12);
            Object original = builder.getClass().getMethod("build").invoke(builder);
            Object[] call = {new android.os.Binder(), 42L, null, original};
            Object[] rewritten = ServicePolicy.FINGERPRINT.callerArgs(rt, authenticate, call);
            assertNotSame(call, rewritten);
            assertSame(call[0], rewritten[0]);
            assertEquals(call[1], rewritten[1]);
            assertNotSame(original, rewritten[3]);
            assertEquals(rt.pkg, options.getMethod("getOpPackageName").invoke(original));
            assertEquals(rt.hostPkg, options.getMethod("getOpPackageName").invoke(rewritten[3]));
            assertEquals(rt.pkg, options.getMethod("getAttributionTag").invoke(rewritten[3]));
            assertEquals(12, options.getMethod("getUserId").invoke(rewritten[3]));
        }
        assertCallerSlot(ServicePolicy.FINGERPRINT, "fingerprint", "cancelAuthentication", 1);
        assertCallerSlot(ServicePolicy.FINGERPRINT, "fingerprint", "getEnrolledFingerprints", 1);
        assertCallerSlot(ServicePolicy.FINGERPRINT, "fingerprint", "getAuthenticatorId", -1);
        Method unknown = UnverifiedFingerprint.class.getMethod("authenticate", String.class);
        Object[] args = {rt.pkg};
        assertSame(args, ServicePolicy.FINGERPRINT.callerArgs(rt, unknown, args));
    }

    public interface UnverifiedFingerprint {
        void authenticate(String opPackageName);
    }

    private void assertCallerSlot(ServicePolicy policy, String service, String name, int caller) throws Exception {
        assertEquals(service, policy.service);
        Method method = java.util.Arrays.stream(Class.forName(policy.descriptor).getMethods())
                .filter(m -> name.equals(m.getName())).findFirst().orElseThrow();
        Object[] args = new Object[method.getParameterCount()];
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (types[i] == String.class) args[i] = rt.pkg;
            if (types[i] == android.os.WorkSource.class) {
                args[i] = types[i].getConstructor(int.class, String.class).newInstance(android.os.Process.myUid(), rt.pkg);
            }
        }
        Object[] expected = args.clone();
        if (caller >= 0) expected[caller] = rt.hostPkg;
        assertArrayEquals(name, expected, policy.callerArgs(rt, method, args));
        if (caller >= 0) {
            assertEquals(rt.pkg, args[caller]);
            args[caller] = "another.example";
        }
        assertSame(args, policy.callerArgs(rt, method, args));
    }

    @Test @Config(sdk = 34) public void rangingExtrasPreserveAttributionDelegateAndOtherPayloads() throws Exception {
        ServicePolicy policy = ServicePolicy.WIFI_RTT;
        Method method = java.util.Arrays.stream(Class.forName(policy.descriptor).getMethods())
                .filter(m -> "startRanging".equals(m.getName())).findFirst().orElseThrow();
        int uid = android.os.Process.myUid();
        String key = "EXTRA_PARAM_KEY_ATTRIBUTION_SOURCE";
        var delegate = new android.content.AttributionSource.Builder(uid).setPackageName(rt.pkg).build();
        var head = new android.content.AttributionSource.Builder(uid).setPackageName(rt.pkg).setNext(delegate).build();
        var extras = new android.os.Bundle();
        extras.putParcelable(key, head);
        extras.putString("payload", rt.pkg);
        Object[] out = policy.callerArgs(rt, method, new Object[]{null, rt.pkg, rt.pkg, null, null, null, extras});
        var mapped = (android.os.Bundle) out[6];
        android.content.AttributionSource source = mapped.getParcelable(key);
        assertEquals(rt.hostPkg, source.getPackageName());
        assertEquals(rt.pkg, source.getNext().getPackageName());
        assertEquals(rt.pkg, mapped.getString("payload"));
        assertSame(head, extras.getParcelable(key));
    }

    @Test public void absentOplusFrameworkIsOptional() {
        assertFalse(OemExtProxies.install(rt));
    }

    @Test public void isolatedServicesKeepSlotCallsOffHostBinder() throws Throwable {
        Class<?> widgets = Class.forName(ServicePolicy.APPWIDGET.descriptor);
        assertArrayEquals(new int[0], (int[]) isolated(ServicePolicy.APPWIDGET,
                widgets.getMethod("getAppWidgetIdsForHost", String.class, int.class), rt.pkg, 7));
        assertEquals(0, isolated(ServicePolicy.APPWIDGET,
                widgets.getMethod("allocateAppWidgetId", String.class, int.class), rt.hostPkg, 7));
        assertNull(isolated(ServicePolicy.APPWIDGET, widgets.getMethod("deleteAllHosts")));

        Class<?> shortcuts = Class.forName(ServicePolicy.SHORTCUT.descriptor);
        Object slice = isolated(ServicePolicy.SHORTCUT, shortcuts.getMethod("getShortcuts",
                String.class, int.class, int.class), rt.pkg, 0, 0);
        if (slice instanceof java.util.concurrent.Future<?> future) slice = future.get(0, java.util.concurrent.TimeUnit.SECONDS);
        assertEquals(List.of(), slice.getClass().getMethod("getList").invoke(slice));
        Method pin = java.util.Arrays.stream(shortcuts.getMethods())
                .filter(m -> m.getName().equals("requestPinShortcut")).findFirst().orElseThrow();
        Object[] args = new Object[pin.getParameterCount()];
        args[0] = rt.pkg;
        args[3] = 0;
        if (args.length == 5) args[4] = pin.getParameterTypes()[4].getConstructor().newInstance();
        Object result = isolated(ServicePolicy.SHORTCUT, pin, args);
        if (args.length == 5) {
            assertEquals("false", ((java.util.concurrent.Future<?>) args[4]).get(0, java.util.concurrent.TimeUnit.SECONDS));
        } else if (result instanceof java.util.concurrent.Future<?> future) {
            assertEquals(false, future.get(0, java.util.concurrent.TimeUnit.SECONDS));
        } else {
            assertEquals(false, result);
        }

        Class<?> autofill = Class.forName(ServicePolicy.AUTOFILL.descriptor);
        assertNull(isolated(ServicePolicy.AUTOFILL, autofill.getMethod("disableOwnedAutofillServices", int.class), 0));
        Class<?> replyType = Class.forName("com.android.internal.os.IResultReceiver");
        Object reply = Class.forName("com.android.internal.util.SyncResultReceiver").getConstructor(int.class).newInstance(50);
        isolated(ServicePolicy.AUTOFILL, autofill.getMethod("isServiceEnabled", int.class, String.class, replyType),
                0, rt.pkg, reply);
        assertEquals(0, reply.getClass().getMethod("getIntResult").invoke(reply));
    }

    private Object isolated(ServicePolicy policy, Method method, Object... args) throws Throwable {
        Object base = java.lang.reflect.Proxy.newProxyInstance(rt.cl, new Class<?>[]{method.getDeclaringClass()},
                (p, m, a) -> { throw new AssertionError("Unexpected system call: " + m); });
        return SystemServiceProxies.invokeContextService(rt, policy, base, method, args);
    }

    @Test public void autofillCompletesActualFrameworkReplyOnlyForGuest() throws Exception {
        Class<?> service = Class.forName("android.view.autofill.IAutoFillManager");
        Class<?> receiverType = Class.forName("com.android.internal.util.SyncResultReceiver");
        int checked = 0;
        for (Method method : service.getMethods()) {
            boolean add = method.getName().equals("addClient");
            if (!add && !method.getName().equals("startSession")) continue;
            Object reply = receiverType.getConstructor(int.class).newInstance(50);
            Object[] args = new Object[method.getParameterCount()];
            int componentIndex = add ? 1 : 8;
            args[componentIndex] = new ComponentName(rt.hostPkg, "HostActivity");
            args[add ? 3 : 10] = reply;
            assertFalse(SystemServiceProxies.completeGuestAutofill(rt, method, args));
            args[componentIndex] = new ComponentName(rt.pkg, "GuestActivity");
            assertTrue(SystemServiceProxies.completeGuestAutofill(rt, method, args));
            assertEquals(add ? 0 : Integer.MAX_VALUE, receiverType.getMethod("getIntResult").invoke(reply));
            checked++;
        }
        assertEquals(2, checked);
    }

    @Test public void notificationGroupRoundTripsPackageShapedId() throws Throwable {
        Method method = Endpoint.class.getMethod("getNotificationChannelGroup", String.class, String.class);
        NotificationProxy proxy = new NotificationProxy(rt, endpoint);
        NotificationChannelGroup group = (NotificationChannelGroup) proxy.invoke(null, method,
                new Object[]{rt.pkg, rt.pkg});
        assertArrayEquals(new Object[]{rt.hostPkg, rt.pkg}, endpoint.call);
        assertEquals(rt.pkg, group.getId());
    }
}
