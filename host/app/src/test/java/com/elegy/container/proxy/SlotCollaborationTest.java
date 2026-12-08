package com.elegy.container.proxy;

import static org.junit.Assert.*;

import android.app.ActivityManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IInterface;
import android.os.Process;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.manifest.BinaryManifest;
import com.elegy.container.stub.BaseStubProvider;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class SlotCollaborationTest {
    private static final String PKG = "guest.example";
    private static final String AUTH = "guest.prefs";
    private static final int SOURCE = 201, TARGET = 202;
    private Context context;
    private TestRegistry registry;
    private GuestRuntime source, target;
    private Object sourceRecord;
    private Bundle request;
    private final CompatibilityTest.Endpoint am = new CompatibilityTest.Endpoint();

    // The resolver transports are in-process in this fixture. Supply the kernel PID
    // at each Binder boundary while running the real authorization and dispatch methods.
    public static class TestRegistry extends RegistryProvider {
        @Override public Bundle call(String method, String arg, Bundle extras) {
            int previous = Binder.getCallingPid();
            if (M_REDEEM_DISPATCH.equals(method) && !M_BROADCAST_ROUTE.equals(extras.getString("operation")))
                ShadowBinder.setCallingPid(TARGET);
            try { return super.call(method, arg, extras); }
            finally { ShadowBinder.setCallingPid(previous); }
        }
    }

    public static class P0Provider extends BaseStubProvider {
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String arg, Bundle extras) {
            int previous = Binder.getCallingPid();
            ShadowBinder.setCallingPid(Process.myPid());
            try { return super.call(method, arg, extras); }
            finally { ShadowBinder.setCallingPid(previous); }
        }
    }

    public static class Prefs extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String arg, Bundle extras) {
            Bundle result = new Bundle();
            if ("read".equals(method)) result.putString("value", "stored in main");
            return result;
        }
        @Override public String getType(Uri uri) { return "text/plain"; }
        @Override public Cursor query(Uri uri, String[] p, String s, String[] a, String o) { return null; }
        @Override public Uri insert(Uri uri, ContentValues v) { return null; }
        @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
        @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    }

    private static Object construct(String type, Object... args) throws Exception {
        Constructor<?> ctor = Class.forName(RegistryProvider.class.getName() + "$" + type)
                .getDeclaredConstructors()[0];
        ctor.setAccessible(true);
        return ctor.newInstance(args);
    }

    @SuppressWarnings("unchecked")
    private Map<Object, Object> table(String name) throws Exception {
        return (Map<Object, Object>) HiddenApi.getStaticField(RegistryProvider.class.getName(), name);
    }

    private GuestRuntime runtime(String process, int slot, String providerProcess) {
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = PKG;
        ai.processName = process;
        ai.dataDir = context.getCacheDir().toString();
        ai.enabled = true;
        ProviderInfo info = new ProviderInfo();
        info.packageName = PKG;
        info.applicationInfo = ai;
        info.processName = providerProcess;
        info.name = Prefs.class.getName();
        info.enabled = true;
        info.authority = AUTH + ";guest.alias";
        PackageInfo pi = new PackageInfo();
        pi.providers = new ProviderInfo[]{info};
        BinaryManifest.Manifest manifest = new BinaryManifest.Manifest();
        manifest.packageName = PKG;
        BinaryManifest.Component c = new BinaryManifest.Component();
        c.type = "provider";
        c.name = info.name;
        c.authorities = info.authority;
        manifest.components.add(c);
        return new GuestRuntime(context.getPackageName(), null, slot, 1, ai, pi, null,
                getClass().getClassLoader(), null, context, manifest);
    }

    private static class Control extends Binder {
        boolean alive = true;
        @Override public boolean isBinderAlive() { return alive; }
    }

    private Object register(int pid, GuestRuntime rt) throws Exception {
        String id = PKG + "@" + rt.ai.processName;
        String key = id + "#digest";
        Object record = construct("SlotRecord", key, id, PKG, rt.ai.processName, "digest", rt.slot, rt.generation);
        table("sRecords").put(key, record);
        table("sSlots").put(rt.slot, record);
        ShadowBinder.setCallingPid(pid);
        Bundle bootstrap = new Bundle();
        bootstrap.putBinder(RegistryProvider.EXTRA_SLOT_CONTROL, new Control());
        Bundle auth = registry.call(RegistryProvider.M_BOOTSTRAP_SLOT_AUTH, null, bootstrap);
        assertTrue(auth.toString(), auth.getBoolean("ok"));
        HiddenApi.setField(record, "state", 2); // READY, as after load and profile reconciliation
        HiddenApi.setField(record, "liveness", new Binder());
        if (pid == TARGET) {
            String stub = BaseStubProvider.class.getName();
            @SuppressWarnings("unchecked")
            AtomicReference<byte[]> hash = (AtomicReference<byte[]>) HiddenApi.getStaticField(stub, "sSlotTokenHash");
            hash.set(java.util.HexFormat.of().parseHex(auth.getString(RegistryProvider.EXTRA_SLOT_HASH)));
            HiddenApi.setStaticField(stub, "sRegistryPid", Process.myPid());
            HiddenApi.setStaticField(stub, "sBootstrapped", true);
        }
        return record;
    }

    @Before public void setup() throws Exception {
        context = RuntimeEnvironment.getApplication();
        registry = Robolectric.buildContentProvider(TestRegistry.class).create(RegistryProvider.AUTHORITY).get();
        Robolectric.buildContentProvider(P0Provider.class).create("com.elegy.container.slot.p0");
        setupSlots(PKG + ":support", PKG);
    }

    private void setupSlots(String sourceProcess, String targetProcess) throws Exception {
        source = runtime(sourceProcess, 2, targetProcess);
        target = runtime(targetProcess, 0, targetProcess);
        ActivityManager.RunningAppProcessInfo a = new ActivityManager.RunningAppProcessInfo(
                context.getPackageName() + ":p2", SOURCE, null);
        ActivityManager.RunningAppProcessInfo b = new ActivityManager.RunningAppProcessInfo(
                context.getPackageName() + ":p0", TARGET, null);
        a.uid = b.uid = Process.myUid();
        Shadows.shadowOf(context.getSystemService(ActivityManager.class)).setProcesses(List.of(a, b));
        ShadowBinder.setCallingUid(Process.myUid());
        sourceRecord = register(SOURCE, source);
        register(TARGET, target);
        android.content.pm.ActivityInfo activity = new android.content.pm.ActivityInfo();
        activity.name = PKG + ".Chat";
        activity.processName = PKG;
        table("sPublished").put(PKG, construct("ContentVersion", "/unused", null, "digest",
                Map.of(activity.name, activity)));
        // A completed load shared by concurrent ensure callers. No APK or native loader in this test.
        Bundle ready = new Bundle();
        ready.putBoolean("ok", true);
        ready.putString("contentDigest", "digest");
        ready.putString("process", targetProcess);
        ready.putInt("slot", 0);
        ready.putInt("pid", TARGET);
        ready.putInt("generation", 1);
        FutureTask<Bundle> flight = new FutureTask<>(() -> ready);
        flight.run();
        table("sEnsures").put(PKG + "@" + targetProcess + "#digest", flight);
        target.contentDigest = "digest";
        HiddenApi.setStaticField(GuestRuntime.class.getName(), "sInstance", target);
        ShadowBinder.setCallingPid(SOURCE);
        request = new Bundle(ready);
        request.putString("pkg", PKG);
        request.putInt("callerSlot", source.slot);
        request.putInt("callerGeneration", source.generation);
    }

    @org.junit.After public void reset() throws Exception {
        for (String name : List.of("sRecords", "sSlots", "sSlotAuth", "sPublished", "sEnsures", "sDispatch")) {
            table(name).clear();
        }
        HiddenApi.setStaticField(GuestRuntime.class.getName(), "sInstance", null);
        HiddenApi.setStaticField(BaseStubProvider.class.getName(), "sBootstrapped", false);
        HiddenApi.setStaticField(RegistryProvider.class.getName(), "sHostMainPid", 0);
        HiddenApi.setStaticField(RegistryProvider.class.getName(), "sHostTokenHash", null);
        HiddenApi.setStaticField(RegistryProvider.class.getName(), "sHostControlBinder", null);
        ShadowBinder.reset();
    }

    private void checkEnsure(boolean allowed) {
        Bundle out = registry.call(RegistryProvider.M_ENSURE_GUEST_PROCESS, null, request);
        assertEquals(out.toString(), allowed, out.getBoolean("ok"));
        if (allowed) assertEquals(TARGET, out.getInt("pid"));
        else assertTrue(out.toString(), out.getString("error").startsWith("ERR_DENIED:"));
    }

    @Test public void authenticatedSlotCanEnsurePeerDuringInitializationAndAfterReady() throws Exception {
        checkEnsure(true);
        request.remove("callerSlot");
        request.remove("callerGeneration");
        checkEnsure(true);
        request.putInt("callerSlot", source.slot);
        request.putInt("callerGeneration", source.generation);
        HiddenApi.setField(sourceRecord, "state", 1); // LOADING
        checkEnsure(false);
        HiddenApi.setField(sourceRecord, "loadRedeemed", true);
        checkEnsure(true);
        HiddenApi.setField(sourceRecord, "expired", true);
        checkEnsure(false);
    }

    @Test public void crossSlotDocumentFlagsAndGrantSurviveThePhysicalIntent() throws Exception {
        var info = new android.content.pm.ActivityInfo();
        info.name = PKG + ".Document";
        info.packageName = PKG;
        info.processName = PKG;
        info.applicationInfo = target.ai;
        info.enabled = true;
        source.pi.activities = new android.content.pm.ActivityInfo[]{info};
        var caller = new GuestRuntime(source.hostPkg, null, source.slot, source.generation,
                source.ai, source.pi, null, source.cl, null, context, source.manifest);
        caller.contentDigest = "digest";
        table("sPublished").put(PKG, construct("ContentVersion", "/unused", null, "digest",
                Map.of(info.name, info)));
        var proxy = new ActivityManagerProxy(caller, am);
        Method route = ActivityManagerProxy.class.getDeclaredMethod(
                "assetStub", android.content.Intent.class, boolean.class);
        route.setAccessible(true);
        var data = android.net.Uri.parse("content://media/picker/document");
        final int document = android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT;
        final int multiple = android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK;
        final int read = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION;
        int[][] cases = {
                {android.content.pm.ActivityInfo.DOCUMENT_LAUNCH_ALWAYS, 0, document | multiple},
                {android.content.pm.ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING, 0, document},
                {android.content.pm.ActivityInfo.DOCUMENT_LAUNCH_NEVER, document | multiple, 0},
                {android.content.pm.ActivityInfo.DOCUMENT_LAUNCH_NONE, 0, 0},
        };
        for (int[] mode : cases) {
            info.documentLaunchMode = mode[0];
            var guest = new android.content.Intent().setClassName(PKG, info.name)
                    .setDataAndType(data, "image/png").setFlags(mode[1] | read);
            var stub = (android.content.Intent) route.invoke(proxy, guest, false);
            assertEquals(target.hostPkg + ".stub.slot.P0Standard", stub.getComponent().getClassName());
            assertEquals(TARGET, stub.getIntExtra("_c_target_pid", -1));
            assertEquals(mode[2] | read, stub.getFlags());
            assertEquals(stub.getFlags(), stub.getIntExtra("_c_flags", -1));
            assertEquals(mode[1] | read, guest.getFlags());
            assertEquals(data, com.elegy.container.core.DocumentLaunchRoute.data(stub));
            if ((mode[2] & document) != 0) {
                assertNotEquals(data, stub.getData());
                assertEquals(data, stub.getClipData().getItemAt(0).getUri());
            } else {
                assertEquals(data, stub.getData());
            }
        }
    }

    @Test public void singleTaskRoutesShareTheTargetPoolAndRecycleWithItsReservation() throws Exception {
        Map<String, android.content.pm.ActivityInfo> activities = new java.util.LinkedHashMap<>();
        for (int i = 0; i < 7; i++) {
            var info = new android.content.pm.ActivityInfo();
            info.name = PKG + ".Task" + i;
            info.packageName = PKG;
            info.processName = PKG;
            info.applicationInfo = target.ai;
            info.enabled = true;
            info.launchMode = android.content.pm.ActivityInfo.LAUNCH_SINGLE_TASK;
            info.taskAffinity = i == 0 ? ":alpha" : i == 5 ? PKG + ":alpha" : PKG + ".affinity" + i;
            activities.put(info.name, info);
        }
        source.pi.activities = activities.values().toArray(new android.content.pm.ActivityInfo[0]);
        var caller = new GuestRuntime(source.hostPkg, null, source.slot, source.generation,
                source.ai, source.pi, null, source.cl, null, context, source.manifest);
        caller.contentDigest = "digest";
        table("sPublished").put(PKG, construct("ContentVersion", "/unused", null, "digest", activities));
        var proxy = new ActivityManagerProxy(caller, am);
        Method route = ActivityManagerProxy.class.getDeclaredMethod("assetStub", android.content.Intent.class, boolean.class);
        route.setAccessible(true);
        String prefix = target.hostPkg + ".stub.slot.P0SingleTask";
        for (int i : new int[]{0, 1, 2, 3, 4, 3, 5}) {
            var guest = new android.content.Intent().setClassName(PKG, PKG + ".Task" + i);
            var stub = (android.content.Intent) route.invoke(proxy, guest, false);
            assertNotNull(stub);
            assertEquals(i == 0 || i == 5 ? prefix : prefix + i, stub.getComponent().getClassName());
            assertEquals(TARGET, stub.getIntExtra("_c_target_pid", -1));
            assertEquals("digest", stub.getStringExtra("_c_target_digest"));
        }
        var overflow = new android.content.Intent().setClassName(PKG, PKG + ".Task6");
        String first = ((android.content.Intent) route.invoke(proxy, overflow, false)).getComponent().getClassName();
        assertTrue(first.matches(java.util.regex.Pattern.quote(prefix) + "[1-4]?"));
        assertEquals(first, ((android.content.Intent) route.invoke(proxy, overflow, false)).getComponent().getClassName());

        var activity = activities.get(PKG + ".Task4");
        request.putString("cls", activity.name);
        for (Bundle stale : List.of(changed(request, "pid", TARGET + 1),
                changed(request, "generation", 2), changed(request, "callerGeneration", 2))) {
            assertFalse(registry.call(RegistryProvider.M_ACTIVITY_STUB, null, stale).getBoolean("ok"));
        }
        Bundle staleDigest = new Bundle(request);
        staleDigest.putString("contentDigest", "stale");
        assertFalse(registry.call(RegistryProvider.M_ACTIVITY_STUB, null, staleDigest).getBoolean("ok"));
        ShadowBinder.setCallingUid(Process.myUid() + 1);
        assertFalse(registry.call(RegistryProvider.M_ACTIVITY_STUB, null, request).getBoolean("ok"));
        ShadowBinder.setCallingUid(Process.myUid());
        ShadowBinder.setCallingPid(TARGET);
        assertEquals(prefix + "4", target.stubClassForSlot(activity, 0, PKG, 1, TARGET, "digest"));

        table("sSlots").remove(0);
        table("sRecords").remove(PKG + "@" + PKG + "#digest");
        table("sSlotAuth").remove(TARGET);
        var replacement = new GuestRuntime(target.hostPkg, null, 0, 2, target.ai, target.pi, null,
                target.cl, null, context, target.manifest);
        register(TARGET, replacement);
        ShadowBinder.setCallingPid(SOURCE);
        assertFalse(registry.call(RegistryProvider.M_ACTIVITY_STUB, null, request).getBoolean("ok"));
        request.putInt("generation", 2);
        Bundle recycled = registry.call(RegistryProvider.M_ACTIVITY_STUB, null, request);
        assertTrue(recycled.toString(), recycled.getBoolean("ok"));
        assertEquals(0, recycled.getInt("singleTaskIndex", -1));
    }

    private static Bundle changed(Bundle original, String key, int value) {
        Bundle copy = new Bundle(original);
        copy.putInt(key, value);
        return copy;
    }

    @Test public void notificationTicketSurvivesSourceDeathAndIsBoundToPublishedComponent() throws Exception {
        recoverAfterRecycling(RegistryProvider.M_NOTIFICATION_TICKET, RegistryProvider.M_NOTIFICATION_ROUTE);
    }

    @Test public void coldBroadcastRequiresRegisteredReceiverVersionAndOneTimeDispatch() throws Exception {
        Object version = table("sPublished").get(PKG);
        @SuppressWarnings("unchecked")
        var receivers = (Map<String, android.content.pm.ActivityInfo>) HiddenApi.getField(version, "receivers");
        var receiver = new android.content.pm.ActivityInfo();
        receiver.name = PKG + ".Chat";
        receiver.processName = PKG;
        receivers.put(receiver.name, receiver);
        recoverAfterRecycling(RegistryProvider.M_BROADCAST_TICKET, RegistryProvider.M_BROADCAST_ROUTE);
    }

    private void recoverAfterRecycling(String mint, String route) throws Exception {
        boolean broadcast = RegistryProvider.M_BROADCAST_TICKET.equals(mint);
        if (broadcast) {
            Binder sender = new Binder();
            request.putBinder("sender", sender);
            request.putBinder("activeSender", sender);
            request.putString("ticket", java.util.UUID.randomUUID().toString());
        }
        request.putString("cls", PKG + ".Missing");
        assertFalse(registry.call(mint, null, request).getBoolean("ok"));
        request.putString("cls", PKG + ".Chat");
        Bundle minted = registry.call(mint, null, request);
        assertTrue(minted.toString(), minted.getBoolean("ok"));
        String token = broadcast ? request.getString("ticket") : minted.getString("ticket");
        assertNotNull(token);
        request.putString("ticket", token);
        assertFalse(registry.call(route, null, request).getBoolean("ok"));

        // A different slot is READY for Chat. Remove the issuing reservation before the click.
        table("sSlots").remove(source.slot);
        var host = new ActivityManager.RunningAppProcessInfo(context.getPackageName(), TARGET + 1, null);
        host.uid = Process.myUid();
        Shadows.shadowOf(context.getSystemService(ActivityManager.class)).setProcesses(List.of(host));
        ShadowBinder.setCallingPid(host.pid);
        Bundle args = new Bundle();
        args.putBinder(RegistryProvider.EXTRA_HOST_CONTROL, new Binder());
        Bundle auth = registry.call(RegistryProvider.M_AUTH_HOST_CONTROL, null, args);
        request.putString(RegistryProvider.EXTRA_HOST_TOKEN, auth.getString(RegistryProvider.EXTRA_HOST_TOKEN));
        // The target has also died. The shared load completes in a new slot. Exercise the real ensure path and its post-load checks.
        String targetKey = PKG + "@" + PKG + "#digest";
        table("sSlots").remove(target.slot);
        table("sRecords").remove(targetKey);
        GuestRuntime replacement = runtime(PKG, 5, PKG);
        int newPid = TARGET + 10;
        FutureTask<Bundle> load = new FutureTask<>(() -> {
            var worker = new ActivityManager.RunningAppProcessInfo(context.getPackageName() + ":p5", newPid, null);
            worker.uid = Process.myUid();
            Shadows.shadowOf(context.getSystemService(ActivityManager.class)).setProcesses(List.of(host, worker));
            register(newPid, replacement);
            ShadowBinder.setCallingPid(host.pid);
            Bundle result = new Bundle();
            result.putBoolean("ok", true);
            result.putString("process", PKG);
            result.putString("contentDigest", "digest");
            result.putInt("slot", replacement.slot);
            result.putInt("generation", replacement.generation);
            result.putInt("pid", newPid);
            return result;
        }) {
            @Override public Bundle get() throws InterruptedException, java.util.concurrent.ExecutionException {
                run();
                return super.get();
            }
        };
        table("sEnsures").put(targetKey, load);
        Bundle click = registry.call(route, null, request);
        assertTrue(click.toString(), click.getBoolean("ok"));
        assertEquals(newPid, click.getInt("pid"));
        assertEquals(replacement.slot, click.getInt("slot"));

        if (RegistryProvider.M_BROADCAST_ROUTE.equals(route)) {
            Bundle redeem = new Bundle();
            redeem.putString(RegistryProvider.EXTRA_DISPATCH_ID, click.getString(RegistryProvider.EXTRA_DISPATCH_ID));
            redeem.putString("operation", route);
            redeem.putInt("slot", replacement.slot);
            redeem.putInt("generation", replacement.generation);
            ShadowBinder.setCallingPid(TARGET);
            assertFalse(registry.call(RegistryProvider.M_REDEEM_DISPATCH, null, redeem).getBoolean("ok"));
            ShadowBinder.setCallingPid(newPid);
            assertEquals(PKG + ".Chat", registry.call(RegistryProvider.M_REDEEM_DISPATCH, null, redeem).getString("cls"));
            assertFalse(registry.call(RegistryProvider.M_REDEEM_DISPATCH, null, redeem).getBoolean("ok"));
            ShadowBinder.setCallingPid(host.pid);
        }
        Bundle foreign = new Bundle(request);
        foreign.putString("pkg", "example.unregistered");
        assertFalse(registry.call(route, null, foreign).getBoolean("ok"));
        foreign = new Bundle(request);
        foreign.putString("cls", PKG + ".Missing");
        assertFalse(registry.call(route, null, foreign).getBoolean("ok"));
        request.putString("ticket", "forged");
        assertFalse(registry.call(route, null, request).getBoolean("ok"));
        request.putString("ticket", token);
        if (broadcast) {
            request.putBinder("activeSender", new Binder());
            assertFalse(registry.call(route, null, request).getBoolean("ok"));
            request.putBinder("activeSender", request.getBinder("sender"));
        }
        request.putString("contentDigest", "different");
        assertFalse(registry.call(route, null, request).getBoolean("ok"));
    }

    @Test public void packageGenerationKernelIdentityAndRevokedCredentialAreEnforced() throws Exception {
        request.putString("pkg", "foreign.guest");
        checkEnsure(false);
        request.putString("pkg", PKG);
        request.putString("process", "foreign.guest:push");
        checkEnsure(false);
        request.putString("process", PKG);
        request.putInt("callerGeneration", 2);
        checkEnsure(false);
        request.putInt("callerGeneration", 1);
        ShadowBinder.setCallingPid(TARGET + 1);
        checkEnsure(false);
        ShadowBinder.setCallingPid(SOURCE);
        ShadowBinder.setCallingUid(Process.myUid() + 1);
        checkEnsure(false);
        ShadowBinder.setCallingUid(Process.myUid());
        Control original = (Control) HiddenApi.getField(sourceRecord, "controlBinder");
        original.alive = false;
        checkEnsure(false);
        original.alive = true;
        HiddenApi.setField(sourceRecord, "controlBinder", new Binder());
        checkEnsure(false);
        HiddenApi.setField(sourceRecord, "controlBinder", original);
        table("sSlotAuth").remove(SOURCE);
        checkEnsure(false);
    }

    private Object lookup(String authority) throws Throwable {
        Method op = am.getClass().getMethod("getContentProvider", Object.class, String.class,
                String.class, int.class, boolean.class);
        return new ActivityManagerProxy(source, am).invoke(null, op, new Object[]{null, PKG, authority, 0, true});
    }

    private Object lookupExternal(String authority, int user) throws Throwable {
        Method op = am.getClass().getMethod("getContentProviderExternal", String.class, int.class,
                android.os.IBinder.class, String.class);
        return new ActivityManagerProxy(source, am).invoke(null, op, new Object[]{authority, user, null, "test"});
    }

    @Test public void remoteAliasReturnsOnlyInstalledGuestTransportAndNormalizedInfo() throws Throwable {
        Prefs prefs = new Prefs();
        prefs.attachInfo(context, target.pi.providers[0]);
        target.putProvider("guest.alias", prefs);
        Object holder = lookup("guest.alias");
        assertNotNull(holder);
        assertTrue((Boolean) HiddenApi.getField(holder, "noReleaseNeeded"));
        IInterface returned = (IInterface) HiddenApi.getField(holder, "provider");
        IInterface installed = (IInterface) HiddenApi.call(prefs, null, "getIContentProvider", new Class<?>[0]);
        assertEquals(installed.asBinder(), returned.asBinder());
        Method call = Class.forName("android.content.IContentProvider").getMethod("call",
                android.content.AttributionSource.class, String.class, String.class, String.class, Bundle.class);
        Bundle value = (Bundle) call.invoke(returned, context.getAttributionSource(), "guest.alias", "read", null, null);
        assertEquals("stored in main", value.getString("value"));
        ProviderInfo info = (ProviderInfo) HiddenApi.getField(holder, "info");
        assertEquals(PKG, info.processName);
        assertEquals("guest.alias", info.authority);
        assertNull(am.call);
        target.manifest.components.clear();
        assertNull(lookup("guest.alias"));
        assertNull(am.call);
    }

    @Test public void resourceBackedProviderColdLookupEnsuresItsSubprocessForBothAmsApis() throws Throwable {
        reset();
        String subprocess = PKG + ":worker";
        setupSlots(PKG, subprocess);
        String key = PKG + "@" + subprocess + "#digest";
        for (boolean external : new boolean[]{false, true}) {
            for (GuestRuntime runtime : List.of(source, target)) {
                var component = runtime.manifest.components.get(0);
                component.authorities = "@0x7f010001";
                component.authoritiesReference = true;
                component.processReference = external;
                component.process = external ? "@0x7f010002" : null;
                runtime.manifest.processReference = !external;
                runtime.manifest.process = external ? null : "@0x7f010003";
            }
            Object readySlot = table("sRecords").remove(key);
            assertNotNull(readySlot);
            var ensured = new java.util.concurrent.atomic.AtomicBoolean();
            Bundle ready = new Bundle(request);
            table("sEnsures").put(key, new FutureTask<Bundle>(() -> ready) {
                @Override public Bundle get() {
                    try {
                        // Simulate just the process startup boundary. Both registry
                        // reservations, the dispatch ticket and the provider RPC are real.
                        table("sRecords").put(key, readySlot);
                        Prefs prefs = new Prefs();
                        prefs.attachInfo(context, target.pi.providers[0]);
                        target.putProvider("guest.alias", prefs);
                        ensured.set(true);
                        return ready;
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                }
            });
            Object holder = external ? lookupExternal("guest.alias", 0) : lookup("guest.alias");
            assertTrue(ensured.get());
            assertNotNull(holder);
            ProviderInfo info = (ProviderInfo) HiddenApi.getField(holder, "info");
            assertEquals(subprocess, info.processName);
            assertEquals("guest.alias", info.authority);
            IInterface transport = (IInterface) HiddenApi.getField(holder, "provider");
            Method call = Class.forName("android.content.IContentProvider").getMethod("call",
                    android.content.AttributionSource.class, String.class, String.class, String.class, Bundle.class);
            Bundle reply = (Bundle) call.invoke(transport, context.getAttributionSource(), "guest.alias", "read", null, null);
            assertEquals("stored in main", reply.getString("value"));
            assertNull(am.call);
        }
        assertNull(lookupExternal("guest.alias", 10));
        assertNull(am.call);
        source.manifest.components.get(0).processReference = false;
        source.manifest.components.get(0).process = ":wrong";
        assertNull(lookup("guest.alias"));
        assertNull(am.call);
        source.manifest.components.get(0).process = ":worker";
        source.manifest.components.get(0).authoritiesReference = false;
        assertNull(lookup("guest.alias"));
        assertNull(am.call);
    }

    public interface IOplusActivityManager {
        Object getOplusContentProvider(Object thread, String callingPkg, String authority, int user, boolean stable);
        void removeStageProtectInfo(String target, String callerPkg);
    }

    public static class ExtensionSingleton {
        IOplusActivityManager mInstance;
        public IOplusActivityManager get() { return mInstance; }
    }

    public static class FakeManager {
        static final ExtensionSingleton sOplusActivityManagerSingleton = new ExtensionSingleton();
    }

    @Test public void oplusLookupSharesLocalAndCrossSlotAuthorityGuards() throws Exception {
        Prefs prefs = new Prefs();
        prefs.attachInfo(context, target.pi.providers[0]);
        target.putProvider("guest.alias", prefs);
        ExtensionSingleton cache = FakeManager.sOplusActivityManagerSingleton;
        AtomicReference<Object[]> lastCall = new AtomicReference<>();
        cache.mInstance = (IOplusActivityManager) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[]{IOplusActivityManager.class},
                (proxy, method, args) -> { lastCall.set(args); return null; });
        for (GuestRuntime caller : List.of(target, source)) {
            assertTrue(OemExtProxies.installCache(caller, IOplusActivityManager.class, FakeManager.class));
            IOplusActivityManager service = cache.get();
            assertTrue(OemExtProxies.installCache(caller, IOplusActivityManager.class, FakeManager.class));
            assertSame(service, cache.get());
            Object holder = service.getOplusContentProvider(null, PKG, "guest.alias", 0, true);
            assertNotNull(holder);
            IInterface returned = (IInterface) HiddenApi.getField(holder, "provider");
            IInterface installed = (IInterface) HiddenApi.call(prefs, null, "getIContentProvider", new Class<?>[0]);
            assertEquals(installed.asBinder(), returned.asBinder());
            assertNull(service.getOplusContentProvider(null, PKG, "guest.alias", 10, true));
            assertNull(service.getOplusContentProvider(null, PKG, RegistryProvider.AUTHORITY, 0, true));
            assertNull(lastCall.get());
        }
        target.manifest.components.clear();
        assertNull(cache.get().getOplusContentProvider(null, PKG, "guest.alias", 0, true));
        assertNull(lastCall.get());
        cache.get().getOplusContentProvider(null, PKG, PKG, 0, true);
        assertArrayEquals(new Object[]{null, source.hostPkg, PKG, 0, true}, lastCall.get());
        cache.get().removeStageProtectInfo(PKG, PKG);
        assertArrayEquals(new Object[]{PKG, source.hostPkg}, lastCall.get());
    }

    @Test public void reverseColdAcquisitionFailsBeforeJoiningTheLoad() throws Exception {
        Bundle cold = new Bundle(request);
        cold.remove("slot");
        cold.remove("generation");
        cold.remove("pid");
        String key = PKG + "@" + PKG + "#digest";
        Bundle ready = new Bundle(request);
        Object loading = table("sRecords").get(key);
        HiddenApi.setField(loading, "state", 1);
        HiddenApi.setField(loading, "loadRedeemed", true);
        AtomicReference<String> error = new AtomicReference<>();
        table("sEnsures").put(key, new FutureTask<Bundle>(() -> ready) {
            @Override public Bundle get() {
                ShadowBinder.setCallingPid(TARGET);
                try {
                    Bundle back = new Bundle();
                    back.putString("pkg", PKG);
                    back.putString("process", source.ai.processName);
                    back.putInt("callerSlot", target.slot);
                    back.putInt("callerGeneration", target.generation);
                    error.set(registry.call(RegistryProvider.M_ACQUIRE_GUEST_PROVIDER, AUTH, back).getString("error"));
                } finally {
                    ShadowBinder.setCallingPid(SOURCE);
                }
                return ready;
            }
        });
        registry.call(RegistryProvider.M_ACQUIRE_GUEST_PROVIDER, AUTH, cold);
        assertEquals("ERR_BUSY:provider_cycle", error.get());
    }

    @Test public void hostProvidersAndStaleTargetCannotBeAcquired() throws Throwable {
        for (String authority : List.of(RegistryProvider.AUTHORITY, context.getPackageName() + ".diag",
                context.getPackageName() + ".update.fileprovider", context.getPackageName() + ".slot.p7")) {
            assertNull(lookup(authority));
            assertFalse(registry.call(RegistryProvider.M_ACQUIRE_GUEST_PROVIDER, authority, request).getBoolean("ok"));
        }
        for (ContentProvider host : List.of(registry, new P0Provider(), new com.elegy.container.debug.DiagGateProvider(),
                new com.elegy.container.update.UpdateFileProvider())) {
            target.putProvider(AUTH, host);
            assertNull(target.providerFor(AUTH));
            assertNull(lookup(AUTH));
        }
        request.putInt("generation", 2);
        assertFalse(registry.call(RegistryProvider.M_ACQUIRE_GUEST_PROVIDER, AUTH, request).getBoolean("ok"));
        assertNull(am.call);
    }
}
