package com.elegy.container.proxy;

import static org.junit.Assert.*;

import android.app.job.JobInfo;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.provider.MediaStore;

import com.elegy.container.ContainerApp;
import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.manifest.BinaryManifest;
import com.elegy.container.provider.GuestFileGrants;
import com.elegy.container.provider.GuestFileProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34, application = GuestGrantAndJobTest.Host.class)
public class GuestGrantAndJobTest {
    public static class Host extends ContainerApp {
        @Override public void onCreate() {
            ReflectionHelpers.setStaticField(ContainerApp.class, "sInstance", this);
        }
    }
    public static class ExampleFileProvider extends SlotCollaborationTest.Prefs {}
    private final String pkg = "example.guest";
    private final String authority = "example.guest.files";
    private GuestRuntime rt;
    private Path files;
    private Host host;
    private final Endpoint endpoint = new Endpoint();

    public static class Endpoint {
        Intent seen;
        Uri grant;
        JobInfo scheduled;
        public void startActivity(Intent intent) { seen = intent; }
        public void grantUriPermission(Object caller, String pkg, Uri uri, int mode, int user) { grant = uri; }
        public void revokeUriPermission(Object caller, String pkg, Uri uri, int mode, int user) { grant = uri; }
        public void grantUriPermissionFromOwner(Object owner, int uid, String pkg, Uri uri, int flags, int src, int dst) {}
        public List<JobInfo> getAllPendingJobs() { return scheduled == null ? List.of() : List.of(scheduled); }
        public int schedule(JobInfo job) { scheduled = job; return 1; }
    }

    @Before public void init() throws Exception {
        host = (Host) RuntimeEnvironment.getApplication();
        Path dir = host.getDataDir().toPath().resolve("guests").resolve(pkg);
        files = Files.createDirectories(dir.resolve("files"));
        PackageInfo camera = new PackageInfo();
        camera.packageName = "example.camera";
        camera.applicationInfo = new ApplicationInfo();
        camera.applicationInfo.packageName = camera.packageName;
        org.robolectric.Shadows.shadowOf(host.getPackageManager()).installPackage(camera);
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = ai.processName = pkg;
        ai.dataDir = dir.toString();
        ProviderInfo provider = new ProviderInfo();
        provider.packageName = pkg;
        provider.name = ExampleFileProvider.class.getName();
        provider.authority = authority;
        PackageInfo pi = new PackageInfo();
        pi.providers = new ProviderInfo[]{provider};
        var manifest = new BinaryManifest.Manifest();
        manifest.packageName = pkg;
        var declaration = new BinaryManifest.Component();
        declaration.name = provider.name;
        declaration.type = "provider";
        declaration.authorities = authority;
        manifest.components.add(declaration);
        rt = new GuestRuntime(host.getPackageName(), null, 2, 1, ai, pi, null, getClass().getClassLoader(),
                null, host, manifest);
    }

    @Test public void grantCannotEscapeViaUriOrGuestRootSymlink() throws Exception {
        Uri base = Uri.parse("content://" + authority + "/files/");
        Uri good = GuestFileGrants.translate(rt, base.buildUpon().appendPath("image.jpg").build());
        assertEquals(List.of(pkg, "files", "image.jpg"), good.getPathSegments());
        for (String path : List.of("../secret", "%2e%2E/data", "%00", "%2Fhost", "x%2F..%2Fy")) {
            assertThrows(SecurityException.class, () -> GuestFileGrants.translate(rt, Uri.parse(base + path)));
        }
        Path other = Files.createDirectories(files.getParent().getParent().resolve("example.other/files"));
        Path hostDir = Files.createDirectories(host.getFilesDir().toPath().resolve("staged"));
        for (Path dir : List.of(other, hostDir)) {
            Path alias = files.resolve("escape");
            Files.createSymbolicLink(alias, dir);
            try {
                assertThrows(SecurityException.class, () -> GuestFileGrants.translate(rt, Uri.parse(base + "escape/data")));
            } finally { Files.delete(alias); }
        }
        assertThrows(SecurityException.class, () -> GuestFileGrants.translate(rt, Uri.parse("content://"
                + good.getAuthority() + "/example.other/files/name")));
        assertThrows(SecurityException.class, () -> GuestFileProvider.checkedUri(host, pkg, "databases", List.of("db")));
        Path aliasRoot = files.getParent().resolveSibling("example.alias");
        Files.createSymbolicLink(aliasRoot, other.getParent());
        try {
            assertThrows(SecurityException.class, () -> GuestFileProvider.checkedUri(host, "example.alias", "files", List.of("data")));
        } finally { Files.delete(aliasRoot); }
    }

    private GuestRuntime xmlGuest(String xml) {
        var base = host.getResources();
        var resources = new android.content.res.Resources(base.getAssets(), base.getDisplayMetrics(),
                base.getConfiguration()) {
            @Override public android.content.res.XmlResourceParser getXml(int id) {
                org.xmlpull.v1.XmlPullParser parser = android.util.Xml.newPullParser();
                try { parser.setInput(new java.io.StringReader(xml)); }
                catch (org.xmlpull.v1.XmlPullParserException e) { throw new AssertionError(e); }
                return (android.content.res.XmlResourceParser) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(), new Class<?>[]{android.content.res.XmlResourceParser.class},
                        (proxy, method, args) -> method.getName().equals("close") ? null
                                : org.xmlpull.v1.XmlPullParser.class.getMethod(method.getName(),
                                        method.getParameterTypes()).invoke(parser, args));
            }
        };
        android.content.Context context = new android.content.ContextWrapper(host) {
            @Override public android.content.res.Resources getResources() { return resources; }
        };
        rt.pi.providers[0].metaData = new Bundle();
        rt.pi.providers[0].metaData.putInt("android.support.FILE_PROVIDER_PATHS", 1);
        return new GuestRuntime(rt.hostPkg, null, 2, 1, rt.ai, rt.pi, null,
                rt.cl, null, context, rt.manifest);
    }

    @Test public void xmlAliasLimitsGrantsToItsConfiguredSubdirectory() {
        GuestRuntime xmlGuest = xmlGuest("<paths><files-path name='photos' path='DCIM/shared'/>"
                + "<root-path name='absolute' path='.'/></paths>");
        Uri baseUri = Uri.parse("content://" + authority);
        assertEquals(List.of(pkg, "files", "DCIM", "shared", "out.jpg"),
                GuestFileGrants.translate(xmlGuest, Uri.withAppendedPath(baseUri, "photos/out.jpg")).getPathSegments());
        for (String path : List.of("/files/out.jpg", "/absolute/data/system/file", "/photos/../private")) {
            assertThrows(SecurityException.class, () -> GuestFileGrants.translate(xmlGuest, Uri.parse(baseUri + path)));
        }
    }

    @Test public void broadXmlAliasesOnlySharePrivateGuestFiles() throws Exception {
        GuestRuntime guest = xmlGuest("<paths><root-path name='root_path' path=''/>"
                + "<external-path name='external' path=''/></paths>");
        String base = "content://" + authority + "/";
        String output = "content://" + rt.hostPkg + ".guestfile/" + pkg + "/";
        String ce = "root_path/data/data/" + pkg + "/files/";
        String ext = "external/Android/data/" + pkg + "/files/";
        assertEquals(Uri.parse(output + "files/a.jpg"), GuestFileGrants.translate(guest, Uri.parse(base + ce + "a.jpg")));
        assertEquals(Uri.parse(output + "cache/b.jpg"), GuestFileGrants.translate(guest,
                Uri.parse(base + "root_path/data/user/0/" + pkg + "/cache/b.jpg")));
        assertEquals(Uri.parse(output + "external-files/c.jpg"), GuestFileGrants.translate(guest,
                Uri.parse(base + ext + "c.jpg")));

        for (String path : List.of("root_path/data/data/" + rt.hostPkg + "/files/x",
                "root_path/data/data/example.other/files/x", "root_path/data/user/1/" + pkg + "/files/x",
                "external/Android/data/example.other/files/x", "external/DCIM/x", ce + "../x",
                ext + "%2e%2e/x", ce, "root_path/data/data/" + pkg + "/databases/db")) {
            assertThrows(path, SecurityException.class, () -> GuestFileGrants.translate(guest, Uri.parse(base + path)));
        }
        Path link = files.resolve("link");
        Files.createSymbolicLink(link, host.getFilesDir().toPath());
        try {
            assertThrows(SecurityException.class, () -> GuestFileGrants.translate(guest, Uri.parse(base + ce + "link/x")));
        } finally { Files.delete(link); }
    }

    @Test public void externalStartAndExplicitGrantUseSameUriWithoutMutatingCaller() throws Throwable {
        Uri guest = Uri.parse("content://" + authority + "/files/photo.jpg");
        Uri external = GuestFileGrants.translate(rt, guest);
        Intent camera = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).setPackage("example.camera")
                .setDataAndType(guest, "image/jpeg").putExtra(MediaStore.EXTRA_OUTPUT, guest)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(List.of(guest)))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        ClipData clip = ClipData.newPlainText("caption", "text");
        clip.addItem(new ClipData.Item(guest));
        camera.setClipData(clip);
        var am = new ActivityManagerProxy(rt, endpoint);
        var start = Endpoint.class.getMethod("startActivity", Intent.class);
        am.invoke(null, start, new Object[]{camera});
        assertEquals(external, endpoint.seen.getData());
        assertEquals("image/jpeg", endpoint.seen.getType());
        assertEquals(camera.getFlags(), endpoint.seen.getFlags());
        assertEquals(external, endpoint.seen.getParcelableExtra(MediaStore.EXTRA_OUTPUT));
        assertEquals(List.of(external), endpoint.seen.getParcelableArrayListExtra(Intent.EXTRA_STREAM));
        assertEquals(external, endpoint.seen.getClipData().getItemAt(1).getUri());
        assertEquals("text", endpoint.seen.getClipData().getItemAt(0).getText());
        assertEquals(guest, camera.getClipData().getItemAt(1).getUri());
        var grant = Endpoint.class.getMethod("grantUriPermission", Object.class, String.class,
                Uri.class, int.class, int.class);
        am.invoke(null, grant, new Object[]{null, "example.camera", guest, 1, 0});
        assertEquals(external, endpoint.grant);
        var revoke = Endpoint.class.getMethod("revokeUriPermission", Object.class, String.class,
                Uri.class, int.class, int.class);
        endpoint.grant = null;
        am.invoke(null, revoke, new Object[]{null, null, guest, 1, 0});
        assertEquals(external, endpoint.grant);
        var owner = Endpoint.class.getMethod("grantUriPermissionFromOwner", Object.class,
                int.class, String.class, Uri.class, int.class, int.class, int.class);
        Object[] ownerArgs = {null, 1, "example.camera", guest, 1, 0, 0};
        assertEquals(external, ServicePolicy.URI_GRANTS.callerArgs(rt, owner, ownerArgs)[3]);
        assertEquals(guest, ownerArgs[3]);
        Intent internal = new Intent(camera).setPackage(pkg);
        am.invoke(null, start, new Object[]{internal});
        assertSame(internal, endpoint.seen);
        Intent virtualPeer = new Intent(camera).setPackage("example.other");
        am.invoke(null, start, new Object[]{virtualPeer});
        assertSame(virtualPeer, endpoint.seen);
        Intent outputOnly = new Intent(MediaStore.ACTION_IMAGE_CAPTURE).setPackage("example.camera")
                .putExtra(MediaStore.EXTRA_OUTPUT, guest);
        am.invoke(null, start, new Object[]{outputOnly});
        assertEquals(external, endpoint.seen.getClipData().getItemAt(0).getUri());
        assertTrue((endpoint.seen.getFlags() & Intent.FLAG_GRANT_WRITE_URI_PERMISSION) != 0);
    }

    @Test public void scheduledJobRetainsPersistenceAfterParcelAndFrameworkValidation() throws Throwable {
        PersistableBundle appData = new PersistableBundle();
        appData.putString("message", "sync");
        var builder = new JobInfo.Builder(27, new ComponentName(pkg, pkg + ".Sync"))
                .setRequiresCharging(true).setExtras(appData).setPersisted(true);
        JobInfo original = builder.build();
        var proxy = new GuestJobScheduler(rt, endpoint);
        var schedule = Endpoint.class.getMethod("schedule", JobInfo.class);
        proxy.invoke(null, schedule, new Object[]{original});
        JobInfo job = ProxySupport.copyParcelable(endpoint.scheduled, JobInfo.CREATOR);
        assertTrue(job.isPersisted());
        assertTrue(job.getTransientExtras().isEmpty());
        assertEquals(pkg, job.getExtras().getString("_c_job_pkg"));
        assertEquals(pkg + ".Sync", job.getExtras().getString("_c_job_cls"));
        assertEquals(27, job.getExtras().getInt("_c_job_id"));
        assertEquals("sync", job.getExtras().getString("message"));
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        job.getExtras().writeToStream(bytes);
        PersistableBundle disk = PersistableBundle.readFromStream(new java.io.ByteArrayInputStream(bytes.toByteArray()));
        assertEquals(pkg + ".Sync", disk.getString("_c_job_cls"));
        assertEquals(27, disk.getInt("_c_job_id"));
        assertTrue(disk.getBoolean("_c_job_persisted"));
        var waiting = com.elegy.container.stub.BaseStubJobService.class.getDeclaredMethod("awaitingRuntime",
                GuestRuntime.class, android.app.job.JobParameters.class);
        waiting.setAccessible(true);
        assertEquals(true, waiting.invoke(null, null, parameters(disk, null)));
        assertEquals(false, waiting.invoke(null, rt, parameters(disk, null)));
        Bundle legacy = new Bundle();
        legacy.putString("_c_job_pkg", pkg);
        legacy.putString("_c_job_cls", pkg + ".Old");
        ReflectionHelpers.setStaticField(GuestRuntime.class, "sInstance", rt);
        try {
            assertEquals(pkg + ".Sync", readJobClass(disk, legacy));
            assertEquals(pkg + ".Old", readJobClass(PersistableBundle.EMPTY, legacy));
            disk.putString("_c_job_pkg", "example.other");
            assertNull(readJobClass(disk, legacy));
        } finally { ReflectionHelpers.setStaticField(GuestRuntime.class, "sInstance", null); }
        assertFalse(original.getExtras().containsKey("_c_job_id"));
        assertEquals(rt.hostPkg + ".stub.slot.P2JobService", job.getService().getClassName());
        JobInfo.class.getMethod("enforceValidity", boolean.class, boolean.class).invoke(job, true, true);

        Bundle transientData = new Bundle();
        transientData.putString("temporary", "value");
        JobInfo incompatible = builder.setPersisted(false).setTransientExtras(transientData).build();
        ReflectionHelpers.setField(incompatible, "isPersisted", true);
        proxy.invoke(null, schedule, new Object[]{incompatible});
        assertFalse(endpoint.scheduled.isPersisted());
        assertEquals("value", endpoint.scheduled.getTransientExtras().getString("temporary"));
        assertEquals(27, endpoint.scheduled.getExtras().getInt("_c_job_id"));
    }
    public static class Jobs {
        final java.util.Map<Integer, JobInfo> scheduled = new java.util.HashMap<>();
        public List<JobInfo> getAllPendingJobs() { return new ArrayList<>(scheduled.values()); }
        public int schedule(JobInfo job) { scheduled.put(job.getId(), job); return 1; }
        public int enqueue(JobInfo job, android.app.job.JobWorkItem work) { return schedule(job); }
        public void cancel(int id) { scheduled.remove(id); }
        public JobInfo getPendingJob(int id) { return scheduled.get(id); }
        public void cancelAll() { fail("host-wide cancellation"); }
    }

    public static class JobRegistry extends com.elegy.container.core.RegistryProvider {
        String process;
        @Override public Bundle call(String method, String arg, Bundle in) {
            assertEquals(M_ENSURE_GUEST_PROCESS, method);
            Bundle ready = new Bundle();
            process = in.getString("process");
            ready.putString("process", process);
            ready.putInt("slot", 5);
            ready.putBoolean("ok", true);
            return ready;
        }
    }

    private static Object jobCall(GuestJobScheduler handler, String name, Class<?>[] types, Object... args)
            throws Throwable {
        return handler.invoke(null, Jobs.class.getMethod(name, types), args);
    }

    @Test public void crossProcessAndCollidingJobsKeepIndependentSystemRecords() throws Throwable {
        var registry = org.robolectric.Robolectric.buildContentProvider(JobRegistry.class)
                .create(JobRegistry.AUTHORITY).get();
        Jobs jobs = new Jobs();
        String otherPkg = "example.peer";
        ApplicationInfo peer = new ApplicationInfo(rt.ai);
        peer.packageName = peer.processName = otherPkg;
        ServiceInfo push = new ServiceInfo();
        push.name = pkg + ".Sync";
        push.processName = ":push";
        rt.pi.services = new ServiceInfo[]{push};
        var first = new GuestJobScheduler(rt, jobs);
        var second = new GuestJobScheduler(new GuestRuntime(rt.hostPkg, null, 3, 1, peer,
                new PackageInfo(), null, rt.cl, null, host, null), jobs);
        JobInfo a = new JobInfo.Builder(1, new ComponentName(pkg, push.name)).setRequiresCharging(true).build();
        JobInfo b = new JobInfo.Builder(1, new ComponentName(otherPkg, otherPkg + ".Sync"))
                .setRequiresCharging(true).build();
        Class<?>[] schedule = {JobInfo.class}, id = {int.class}, none = {};
        jobCall(first, "schedule", schedule, a);
        jobCall(second, "schedule", schedule, b);
        assertEquals(pkg + ":push", registry.process);
        assertEquals(pkg + ":push", jobs.scheduled.get(1).getExtras().getString("_c_job_process"));
        assertEquals(rt.hostPkg + ".stub.slot.P5JobService", jobs.scheduled.get(1).getService().getClassName());
        jobCall(second, "enqueue", new Class<?>[]{JobInfo.class, android.app.job.JobWorkItem.class}, b,
                new android.app.job.JobWorkItem(new Intent("work")));
        assertEquals(2, jobs.scheduled.size());
        assertEquals(a.getService(), ((JobInfo) jobCall(first, "getPendingJob", id, 1)).getService());
        @SuppressWarnings("unchecked")
        var visible = (List<JobInfo>) jobCall(second, "getAllPendingJobs", none);
        assertEquals(1, visible.size());
        assertEquals(1, visible.get(0).getId());
        assertEquals(b.getService(), visible.get(0).getService());
        assertFalse(visible.get(0).getExtras().containsKey("_c_job_pkg"));
        int otherPhysical = jobs.scheduled.keySet().stream().filter(key -> key != 1).findFirst().get();
        jobCall(first, "cancel", id, otherPhysical);
        assertEquals(2, jobs.scheduled.size());
        jobCall(second, "cancel", id, 1);
        assertEquals(List.of(1), new ArrayList<>(jobs.scheduled.keySet()));
        jobCall(second, "schedule", schedule, b);
        jobCall(first, "cancelAll", none);
        assertEquals(1, jobs.scheduled.size());
        assertNull(jobCall(first, "getPendingJob", id, 1));
        assertEquals(b.getService(), ((JobInfo)jobCall(second, "getPendingJob", id, 1)).getService());
    }

    @Test public void platformNamespacesKeepTheirSliceAndMapContracts() throws Throwable {
        Class<?> api = Class.forName("android.app.job.IJobScheduler");
        Class<?> slice = Class.forName("android.content.pm.ParceledListSlice");
        java.util.Map<String, Jobs> namespaces = new java.util.HashMap<>();
        Object base = java.lang.reflect.Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api},
                (proxy, method, args) -> {
                    if (method.getName().equals("getAllPendingJobs")) {
                        var result = new java.util.HashMap<String, Object>();
                        namespaces.forEach((ns, jobs) -> result.put(ns, ProxySupport.parceledSlice(jobs.getAllPendingJobs(), slice)));
                        return result;
                    }
                    Jobs jobs = namespaces.computeIfAbsent((String) args[0], unused -> new Jobs());
                    return switch (method.getName()) {
                        case "schedule" -> jobs.schedule((JobInfo) args[1]);
                        case "getAllPendingJobsInNamespace" -> ProxySupport.parceledSlice(jobs.getAllPendingJobs(), slice);
                        case "cancel" -> { jobs.cancel((int) args[1]); yield null; }
                        default -> throw new AssertionError(method);
                    };
                });
        GuestJobScheduler handler = new GuestJobScheduler(rt, base);
        var schedule = api.getMethod("schedule", String.class, JobInfo.class);
        var component = new ComponentName(pkg, pkg + ".Sync");
        JobInfo original = new JobInfo.Builder(1, component).setRequiresCharging(true).build();
        for (String namespace : new String[]{null, "sync"}) {
            handler.invoke(null, schedule, new Object[]{namespace, original});
        }
        // An unrelated host job uses the same numeric ID in a third namespace.
        namespaces.computeIfAbsent("private", key -> new Jobs()).schedule(new JobInfo.Builder(1,
                new ComponentName(rt.hostPkg, "HostJob")).setRequiresCharging(true).build());
        var map = (java.util.Map<?, ?>) handler.invoke(null, api.getMethod("getAllPendingJobs"), null);
        assertEquals(2, map.size());
        assertFalse(map.containsKey("private"));
        @SuppressWarnings("unchecked")
        var jobs = (List<JobInfo>) com.elegy.container.core.HiddenApi.call(map.get("sync"), null, "getList", new Class<?>[0]);
        assertEquals(component, jobs.get(0).getService());
        handler.invoke(null, api.getMethod("cancelAllInNamespace", String.class), new Object[]{"sync"});
        assertEquals(1, namespaces.get(null).scheduled.size());
        handler.invoke(null, api.getMethod("cancelAll"), null);
        assertTrue(namespaces.get(null).scheduled.isEmpty());
        assertEquals(1, namespaces.get("private").scheduled.size());
    }

    @Test public void logicalJobParametersAcknowledgeThePhysicalFrameworkId() throws Exception {
        var route = new PersistableBundle();
        route.putInt("_c_job_id", 1);
        route.putInt("_c_job_physical", 27);
        var framework = parameters(route, null);
        Class<?> api = Class.forName("android.app.job.IJobCallback");
        android.os.Binder binder = new android.os.Binder();
        var finished = new java.util.concurrent.atomic.AtomicInteger();
        Object callback = java.lang.reflect.Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api},
                (proxy, method, args) -> {
                    if (method.getName().equals("asBinder")) return binder;
                    assertEquals("jobFinished", method.getName());
                    finished.set((int)args[0]);
                    return null;
                });
        binder.attachInterface((android.os.IInterface)callback, api.getName());
        ReflectionHelpers.setField(framework, "callback", binder);
        var convert = com.elegy.container.stub.BaseStubJobService.class.getDeclaredMethod("guestParameters",
                android.app.job.JobParameters.class);
        convert.setAccessible(true);
        var logical = (android.app.job.JobParameters)convert.invoke(null, framework);
        assertEquals(1, logical.getJobId());
        assertEquals(27, framework.getJobId());
        Object adapter = logical.getClass().getMethod("getCallback").invoke(logical);
        api.getMethod("jobFinished", int.class, boolean.class).invoke(adapter, logical.getJobId(), false);
        assertEquals(27, finished.get());
    }

    public static class PlainService extends android.app.Service {
        @Override public android.os.IBinder onBind(Intent intent) { return null; }
    }

    @Test public void nonJobServiceDeclarationIsRejectedBeforeAttach() throws Exception {
        var declared = new ServiceInfo();
        declared.name = PlainService.class.getName();
        declared.enabled = true;
        rt.pi.services = new ServiceInfo[]{declared};
        rt.ai.enabled = true;
        GuestRuntime guest = new GuestRuntime(rt.hostPkg, null, rt.slot, rt.generation, rt.ai, rt.pi,
                null, rt.cl, null, host, rt.manifest);
        var route = new PersistableBundle();
        route.putString("_c_job_cls", declared.name);
        route.putString("_c_job_pkg", rt.pkg);
        route.putInt("_c_job_id", 27);
        ReflectionHelpers.setStaticField(GuestRuntime.class, "sInstance", guest);
        try {
            var stub = new com.elegy.container.stub.BaseStubJobService();
            assertFalse(stub.onStartJob(parameters(route, null)));
            assertTrue(org.robolectric.shadows.ShadowLog.getLogsForTag("Container").stream()
                    .anyMatch(log -> log.msg.contains("STUB_JOB_NOT_JOB_SERVICE")));
        } finally {
            ReflectionHelpers.setStaticField(GuestRuntime.class, "sInstance", null);
        }
    }

    private static String readJobClass(PersistableBundle disk, Bundle transientData) throws Exception {
        var read = com.elegy.container.stub.BaseStubJobService.class.getDeclaredMethod("guestClass",
                android.app.job.JobParameters.class);
        read.setAccessible(true);
        return (String) read.invoke(null, parameters(disk, transientData));
    }

    private static android.app.job.JobParameters parameters(PersistableBundle disk, Bundle transientData) throws Exception {
        return android.app.job.JobParameters.class.getConstructor(android.os.IBinder.class,
                String.class, int.class, PersistableBundle.class, Bundle.class, ClipData.class, int.class,
                boolean.class, boolean.class, boolean.class, Uri[].class, String[].class, android.net.Network.class)
                .newInstance(null, null, 27, disk, transientData, null, 0, false, false, false, null, null, null);
    }

}
