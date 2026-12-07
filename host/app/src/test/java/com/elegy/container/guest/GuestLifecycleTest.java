package com.elegy.container.guest;

import static org.junit.Assert.*;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Bundle;
import android.os.Parcel;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {32, 33, 34, 36})
public class GuestLifecycleTest {
    private GuestRuntime rt;

    @Before public void setUp() {
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = "guest.example";
        rt = new GuestRuntime("host.example", null, 0, 1, ai, null, null, getClass().getClassLoader(),
                null, RuntimeEnvironment.getApplication(), null);
    }

    public static final class OptionalProvider extends android.content.SearchRecentSuggestionsProvider {
        @Override public boolean onCreate() { throw new IllegalStateException("optional implementation missing"); }
    }

    public static final class RequiredProvider extends android.content.SearchRecentSuggestionsProvider {
        @Override public boolean onCreate() { throw new SecurityException("permission denied"); }
    }

    public static final class WorkingProvider extends android.content.SearchRecentSuggestionsProvider {
        @Override public boolean onCreate() { return true; }
    }

    @Test public void failedProviderPublishesNoAliasesAndLaterProvidersStillInstall() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        ApplicationInfo ai = new ApplicationInfo(app.getApplicationInfo());
        ai.packageName = ai.processName = rt.pkg;
        android.content.pm.ProviderInfo first = new android.content.pm.ProviderInfo();
        first.name = OptionalProvider.class.getName();
        first.packageName = ai.packageName;
        first.applicationInfo = ai;
        first.authority = "guest.optional;guest.other";
        first.initOrder = 10;
        android.content.pm.ProviderInfo second = new android.content.pm.ProviderInfo(first);
        second.name = WorkingProvider.class.getName();
        second.authority = "guest.working";
        second.initOrder = 0;
        android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
        pi.providers = new android.content.pm.ProviderInfo[]{second, first};
        GuestRuntime guest = new GuestRuntime(rt.hostPkg, null, 0, 1, ai, pi, null, rt.cl, null, app, null);
        assertEquals(1, GuestLoader.installProviders(null, app, ai, pi, guest, rt.pkg));
        assertNull(guest.providerFor("guest.optional"));
        assertNull(guest.providerFor("guest.other"));
        assertTrue(guest.providerFor("guest.working") instanceof WorkingProvider);
        first.name = RequiredProvider.class.getName();
        GuestRuntime denied = new GuestRuntime(rt.hostPkg, null, 0, 1, ai, pi, null, rt.cl, null, app, null);
        assertThrows(SecurityException.class, () -> GuestLoader.installProviders(null, app, ai, pi, denied, rt.pkg));
        assertNull(denied.providerFor("guest.working"));
    }

    @Test public void peekPackageInfoFindsGuestInCodeAndResourceCaches() throws Exception {
        android.app.Application app = RuntimeEnvironment.getApplication();
        ApplicationInfo ai = new ApplicationInfo(app.getApplicationInfo());
        ai.packageName = ai.processName = rt.pkg;
        Object thread = com.elegy.container.core.HiddenApi.callStatic("android.app.ActivityThread",
                "currentActivityThread", new Class<?>[0]);
        Class<?> compat = Class.forName("android.content.res.CompatibilityInfo");
        Object loaded = com.elegy.container.core.HiddenApi.call(thread, null, "getPackageInfoNoCheck",
                new Class<?>[]{ApplicationInfo.class, compat}, ai, compat.getField("DEFAULT_COMPATIBILITY_INFO").get(null));
        GuestRuntime guest = new GuestRuntime(rt.hostPkg, null, 0, 1, ai, null, loaded, rt.cl, null, app, null);
        ActivityHooks.putLoadedApk(thread, guest);
        for (boolean code : new boolean[]{true, false}) {
            Object cached = com.elegy.container.core.HiddenApi.call(thread, null, "peekPackageInfo",
                    new Class<?>[]{String.class, boolean.class}, rt.pkg, code);
            assertSame(loaded, cached);
            assertEquals(rt.pkg, ((ApplicationInfo) com.elegy.container.core.HiddenApi.getField(
                    cached, "mApplicationInfo")).packageName);
        }
    }

    @Test public void stagedPathsAndRuntimeUidReachContextAndEveryPackageComponent() throws Exception {
        var host = RuntimeEnvironment.getApplication();
        var staged = java.nio.file.Files.createTempDirectory(host.getFilesDir().toPath(), "staged");
        var apk = java.nio.file.Files.write(staged.resolve("snapshot"), new byte[]{0x50, 0x4b});
        String path = apk.toString();
        android.content.pm.PackageInfo pi = new android.content.pm.PackageInfo();
        pi.packageName = rt.pkg;
        ApplicationInfo archive = new ApplicationInfo(host.getApplicationInfo());
        archive.uid = 0;
        archive.sourceDir = "/proc/self/fd/42";
        pi.applicationInfo = archive;
        pi.activities = new android.content.pm.ActivityInfo[]{new android.content.pm.ActivityInfo()};
        pi.receivers = new android.content.pm.ActivityInfo[]{new android.content.pm.ActivityInfo()};
        pi.services = new android.content.pm.ServiceInfo[]{new android.content.pm.ServiceInfo()};
        pi.providers = new android.content.pm.ProviderInfo[]{new android.content.pm.ProviderInfo()};
        var components = java.util.List.of(pi.activities[0], pi.receivers[0], pi.services[0], pi.providers[0]);
        for (android.content.pm.ComponentInfo component : components) component.applicationInfo = archive;
        ApplicationInfo ai = GuestLoader.buildApplicationInfo(host, pi, path, null);
        Bundle load = new Bundle();
        load.putLong(com.elegy.container.core.GuestInstallTimes.FIRST, 1000);
        load.putLong(com.elegy.container.core.GuestInstallTimes.LAST, 2000);
        GuestLoader.bindPackageInfo(pi, ai, load);
        assertEquals(1000, pi.firstInstallTime);
        assertEquals(2000, pi.lastUpdateTime);
        assertSame(ai, pi.applicationInfo);
        assertEquals(path, ai.sourceDir);
        assertEquals(path, ai.publicSourceDir);
        assertEquals(ai.dataDir + "/lib", ai.nativeLibraryDir);
        assertEquals(android.os.Process.myUid(), ai.uid);
        for (android.content.pm.ComponentInfo component : components) assertSame(ai, component.applicationInfo);

        var thread = com.elegy.container.core.HiddenApi.callStatic("android.app.ActivityThread",
                "currentActivityThread", new Class<?>[0]);
        var loaded = GuestLoader.newLoadedApk(thread, ai);
        assertEquals(path, com.elegy.container.core.HiddenApi.getField(loaded, "mAppDir"));
        assertEquals(path, com.elegy.container.core.HiddenApi.getField(loaded, "mResDir"));
        Context guest = (Context) com.elegy.container.core.HiddenApi.callStatic("android.app.ContextImpl",
                "createAppContext", new Class<?>[]{thread.getClass(), loaded.getClass()}, thread, loaded);
        assertEquals(path, guest.getPackageCodePath());
        assertEquals(path, guest.getPackageResourcePath());
        assertArrayEquals(new byte[]{0x50, 0x4b},
                java.nio.file.Files.readAllBytes(java.nio.file.Path.of(guest.getPackageCodePath())));
        var rules = JavaIoHook.buildRules(rt.pkg, 0, ai.dataDir, ai.deviceProtectedDataDir,
                "/sandbox/guest/external");
        assertNull(JavaIoHook.rewrite(path, rules));
        assertNull(JavaIoHook.rewrite("/data/user/0/host.example/files/staged/base", rules));
        assertEquals(ai.dataDir + "/files/example",
                JavaIoHook.rewrite("/data/user/0/" + rt.pkg + "/files/example", rules));
    }

    @Test public void legacySignerBackfillPreservesAnExistingSigningHistory() {
        android.content.pm.PackageInfo info = new android.content.pm.PackageInfo();
        android.content.pm.Signature current = new android.content.pm.Signature("aa");
        info.signingInfo = new android.content.pm.SigningInfo();
        org.robolectric.Shadows.shadowOf(info.signingInfo)
                .setSignatures(new android.content.pm.Signature[]{current});
        GuestLoader.backfillLegacySignatures(info);
        assertEquals(current, info.signatures[0]);
        android.content.pm.Signature previous = new android.content.pm.Signature("bb");
        info.signatures[0] = previous;
        GuestLoader.backfillLegacySignatures(info);
        assertEquals(previous, info.signatures[0]);
        assertEquals(current, info.signingInfo.getApkContentsSigners()[0]);
        info.signatures = null;
        org.robolectric.Shadows.shadowOf(info.signingInfo)
                .setPastSigningCertificates(new android.content.pm.Signature[]{previous, current});
        GuestLoader.backfillLegacySignatures(info);
        assertEquals(previous, info.signatures[0]);
        assertEquals(current, info.signingInfo.getApkContentsSigners()[0]);
    }

    @Test public void ordinaryZipIsWritableCandidateOnlyWhenItContainsDex() throws Exception {
        for (String entry : new String[]{"messages.db", "classes.dex"}) {
            java.io.File file = java.io.File.createTempFile("archive", ".zip",
                    org.robolectric.RuntimeEnvironment.getApplication().getCacheDir());
            try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(
                    new java.io.FileOutputStream(file))) {
                zip.putNextEntry(new java.util.zip.ZipEntry(entry));
                zip.closeEntry();
            }
            assertEquals(entry.equals("classes.dex"), JavaIoHook.containsDex(file));
        }
    }

    @Test public void operationPackageSurvivesDerivedContextsWithoutChangingLogicalPackage() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        Class<?> thread = Class.forName("android.app.ActivityThread");
        Object at = com.elegy.container.core.HiddenApi.callStatic(thread.getName(),
                "currentActivityThread", new Class<?>[0]);
        Object loadedApk = com.elegy.container.core.HiddenApi.getField(
                ((android.app.Application) app).getBaseContext(), "mPackageInfo");
        Context context = (Context) com.elegy.container.core.HiddenApi.callStatic("android.app.ContextImpl",
                "createAppContext", new Class<?>[]{thread, loadedApk.getClass(), String.class},
                at, loadedApk, rt.hostPkg);
        assertEquals(app.getPackageName(), context.getPackageName());
        assertEquals(rt.hostPkg, context.getAttributionSource().getPackageName());
        assertEquals(rt.hostPkg, context.createConfigurationContext(
                new android.content.res.Configuration()).getOpPackageName());

        android.app.Activity activity = org.robolectric.Robolectric.buildActivity(android.app.Activity.class)
                .setup().get();
        String logical = activity.getPackageName();
        ApplicationInfo guest = new ApplicationInfo();
        guest.packageName = logical;
        GuestRuntime instance = new GuestRuntime(rt.hostPkg, null, 0, 1, guest, null,
                null, rt.cl, null, app, null);
        GuestInstrumentation instrumentation = new GuestInstrumentation();
        instrumentation.bind(instance);
        instrumentation.prepareActivity(activity);
        assertEquals(logical, activity.getPackageName());
        assertEquals(rt.hostPkg, activity.getAttributionSource().getPackageName());
        assertEquals(rt.hostPkg, com.elegy.container.core.HiddenApi.getField(
                activity.getContentResolver(), "mPackageName"));
    }

    @Test public void activityPayloadSurvivesParcelAndMutableFillIn() {
        Bundle payload = new Bundle();
        payload.putString("base", "original");
        payload.putSerializable("custom", Marker.VALUE);
        Intent stub = new Intent().putExtra("_c_payload", payload)
                .putExtra("_c_gen", 1).putExtra("reply", "text").putExtra("base", "fill");
        Parcel parcel = Parcel.obtain();
        try {
            stub.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            Intent restored = Intent.CREATOR.createFromParcel(parcel);
            assertEquals(1, restored.getIntExtra("_c_gen", -1));
            Intent guest = new Intent();
            ActivityHooks.copyPayload(rt, restored, guest);
            assertEquals("original", guest.getStringExtra("base"));
            assertEquals("text", guest.getStringExtra("reply"));
            assertEquals(Marker.VALUE, guest.getSerializableExtra("custom"));
            assertSame(rt.cl, guest.getExtras().getClassLoader());
            assertFalse(guest.hasExtra("_c_gen"));
            assertFalse(guest.hasExtra("_c_payload"));
        } finally {
            parcel.recycle();
        }
    }

    @Test public void selfExitCannotAuthorizeAColdStubOrAnOldGeneration() throws Exception {
        Context app = RuntimeEnvironment.getApplication();
        android.app.ActivityManager am = app.getSystemService(android.app.ActivityManager.class);
        org.robolectric.Shadows.shadowOf(am).addApplicationExitInfo(
                org.robolectric.shadows.ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                        .setPid(301).setProcessName(app.getPackageName() + ":p0")
                        .setReason(android.app.ApplicationExitInfo.REASON_EXIT_SELF)
                        .setTimestamp(System.currentTimeMillis()).build());
        String cls = rt.hostPkg + ".stub.slot.P0Standard";
        Intent stale = new Intent().setClassName(rt.hostPkg, cls)
                .putExtra("_c_target_slot", 0).putExtra("_c_target_gen", 1)
                .putExtra("_c_target_proc", rt.pkg).putExtra("_c_gen", 1);
        GuestRuntime.set(null);
        var cold = org.robolectric.Robolectric.buildActivity(
                com.elegy.container.stub.slot.P0Standard.class, stale).create();
        assertTrue(cold.get().isFinishing());
        assertNull(org.robolectric.Shadows.shadowOf(cold.get()).getNextStartedActivity());
        assertNull(GuestRuntime.get());
        // Once a trusted reload has supplied a runtime, only its new generation can match.
        rt.ai.processName = rt.pkg;
        GuestRuntime replacement = new GuestRuntime(rt.hostPkg, null, 0, 2, rt.ai, null, null,
                rt.cl, null, app, null);
        var verify = ActivityHooks.class.getDeclaredMethod("verifyTarget", GuestRuntime.class, Intent.class);
        verify.setAccessible(true);
        assertEquals(false, verify.invoke(null, replacement, stale));
        assertEquals(true, verify.invoke(null, replacement, new Intent(stale).putExtra("_c_target_gen", 2)));
    }

    private enum Marker { VALUE }

    public static final class PatchActivity extends android.app.Activity {}

    @Test public void hotpatchLoaderFollowsOnlyThisLoadedApkAndFallsBackOnMissingClass() throws Exception {
        Object loadedApk = new Object() { ClassLoader mClassLoader; };
        var runtime = new GuestRuntime(rt.hostPkg, null, 0, 1, rt.ai, null, loadedApk,
                rt.cl, null, rt.appContext, null);
        assertSame(rt.cl, runtime.effectiveClassLoader());
        var unrelated = new dalvik.system.PathClassLoader("", null);
        var thread = Thread.currentThread();
        var original = thread.getContextClassLoader();
        try {
            thread.setContextClassLoader(unrelated);
            com.elegy.container.core.HiddenApi.setField(loadedApk, "mClassLoader", unrelated);
            assertSame(rt.cl, runtime.effectiveClassLoader());
        } finally {
            thread.setContextClassLoader(original);
        }

        String className = PatchActivity.class.getName();
        int[] lookups = {0};
        boolean[] missing = {false};
        var patch = new dalvik.system.PathClassLoader("", rt.cl) {
            @Override public Class<?> loadClass(String name) throws ClassNotFoundException {
                if (className.equals(name)) {
                    lookups[0]++;
                    if (missing[0]) throw new ClassNotFoundException(name);
                }
                return super.loadClass(name);
            }
        };
        com.elegy.container.core.HiddenApi.setField(loadedApk, "mClassLoader", patch);
        assertSame(patch, runtime.effectiveClassLoader());
        var wrapper = new ClassLoader(patch) {};
        com.elegy.container.core.HiddenApi.setField(loadedApk, "mClassLoader", wrapper);
        assertSame(wrapper, runtime.effectiveClassLoader());
        com.elegy.container.core.HiddenApi.setField(loadedApk, "mClassLoader", patch);
        Intent intent = new Intent().setClassName(rt.pkg, className);
        var instrumentation = new GuestInstrumentation();
        instrumentation.bind(runtime);
        assertEquals(PatchActivity.class, instrumentation.newActivity(unrelated, className, intent).getClass());
        assertEquals(1, lookups[0]);
        missing[0] = true;
        assertEquals(PatchActivity.class, instrumentation.newActivity(unrelated, className, intent).getClass());
        assertEquals(2, lookups[0]);
    }

    @Test public void numberedStubNeedsTheExactCurrentRouteBeforeGuestDecode() throws Exception {
        rt.ai.processName = rt.pkg;
        rt.contentDigest = "current";
        var verify = ActivityHooks.class.getDeclaredMethod("verifyTarget", GuestRuntime.class, Intent.class);
        verify.setAccessible(true);
        for (String suffix : new String[]{"", "1", "2", "3", "4"}) {
            Intent route = new Intent().setClassName(rt.hostPkg, rt.hostPkg + ".stub.slot.P0SingleTask" + suffix)
                    .putExtra("_c_target_slot", 0).putExtra("_c_target_gen", 1)
                    .putExtra("_c_target_proc", rt.pkg)
                    .putExtra("_c_target_pid", android.os.Process.myPid())
                    .putExtra("_c_target_digest", rt.contentDigest).putExtra("_c_gen", 1);
            assertEquals(true, verify.invoke(null, rt, route));
            assertEquals(false, verify.invoke(null, rt, new Intent(route).putExtra("_c_target_gen", 2)));
            assertEquals(false, verify.invoke(null, rt, new Intent(route).putExtra("_c_target_pid", -1)));
            assertEquals(false, verify.invoke(null, rt, new Intent(route).putExtra("_c_target_digest", "old")));
            assertEquals(false, verify.invoke(null, rt, new Intent(route).putExtra("_c_target_slot", 1)));
            assertEquals(false, verify.invoke(null, rt, new Intent(route).setClassName(rt.hostPkg,
                    rt.hostPkg + ".stub.slot.P0SingleTask5")));
        }
    }

    @Test public void singleTaskReuseChecksTheLogicalComponentForBothTokenLayouts() throws Exception {
        var running = new android.content.ComponentName(rt.pkg, PatchActivity.class.getName());
        var wrong = new android.content.ComponentName(rt.pkg, PatchActivity.class.getName() + "Other");
        var token = new android.os.Binder();
        var current = new android.app.Activity() {
            @Override public android.content.ComponentName getComponentName() { return running; }
        };
        var thread = new Object() {
            public android.app.Activity getActivity(android.os.IBinder key) {
                return key == token ? current : null;
            }
        };
        var tokenHolder = new Object() {
            public android.os.IBinder getActivityToken() { return token; }
        };
        var same = ActivityHooks.class.getDeclaredMethod("sameActivity",
                Object.class, Object.class, Object.class, android.content.ComponentName.class);
        same.setAccessible(true);
        assertEquals(true, same.invoke(null, thread, tokenHolder, new Object(), running));
        assertEquals(true, same.invoke(null, thread, new Object(), tokenHolder, running));
        assertEquals(false, same.invoke(null, thread, new Object(), tokenHolder, wrong));
        assertEquals(false, same.invoke(null, thread, new Object(), new Object(), running));
    }

    @Test public void asynchronousLocalReceiversReceiveIndependentResults() throws Exception {
        BroadcastReceiver.PendingResult[] results = new BroadcastReceiver.PendingResult[2];
        BroadcastReceiver receiver = new BroadcastReceiver() {
            int calls;
            @Override public void onReceive(Context ctx, Intent intent) {
                results[calls++] = goAsync();
            }
        };
        GuestBroadcast.deliverLocal(rt, receiver, new Intent());
        GuestBroadcast.deliverLocal(rt, receiver, new Intent());
        assertNotNull(results[0]);
        assertNotSame(results[0], results[1]);
        results[0].finish();
        results[1].finish();
    }

    @Test public void javaIoHookRedirectsInternalAndExternalGuestPaths() {
        String dataRoot = "/data/user/0/com.elegy.container/guests/com.example.guest";
        String deRoot = "/data/user_de/0/com.elegy.container/guests/com.example.guest";
        String extRoot = dataRoot + "/ext";
        JavaIoHook.PathRule[] rules = JavaIoHook.buildRules(
                "com.example.guest", 10, dataRoot, deRoot, extRoot);

        assertEquals(dataRoot + "/app_webview_demo/webview_data.lock",
                JavaIoHook.rewrite("/data/user/0/com.example.guest/app_webview_demo/webview_data.lock", rules));
        assertEquals(dataRoot + "/files/a",
                JavaIoHook.rewrite("/data/user/10/com.example.guest/files/a", rules));
        assertEquals(dataRoot + "/cache/b",
                JavaIoHook.rewrite("/data/data/com.example.guest/cache/b", rules));
        assertEquals(deRoot + "/shared_prefs/p.xml",
                JavaIoHook.rewrite("/data/user_de/0/com.example.guest/shared_prefs/p.xml", rules));
        assertEquals(extRoot + "/files/c",
                JavaIoHook.rewrite("/storage/emulated/0/Android/data/com.example.guest/files/c", rules));
        assertEquals(extRoot + "/main.obb",
                JavaIoHook.rewrite("/sdcard/Android/obb/com.example.guest/main.obb", rules));

        // Sibling package and already-redirected sandbox paths must not be rewritten.
        assertEquals(null, JavaIoHook.rewrite("/data/user/0/com.example.guest.other/x", rules));
        assertEquals(null, JavaIoHook.rewrite(dataRoot + "/app_webview_demo/webview_data.lock", rules));
    }
}
