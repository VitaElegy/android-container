package com.elegy.container.guest;

import java.util.concurrent.FutureTask;
import java.util.function.BooleanSupplier;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;

import android.app.Application;
import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.Context;
import android.content.pm.ComponentInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.res.AssetManager;
import android.content.res.Resources;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.GuestInstallTimes;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 客体装载器：运行在 :pK 槽位进程里。
 *
 * 链路：ApplicationInfo -> LoadedApk -> 独立 ClassLoader/Resources ->
 * 客体 ContentProvider -> 客体 Application.onCreate。
 *
 * 全链只消费校验时固定的只读 FD（base + 全部 split）：
 * PackageInfo 走 /proc/self/fd、native 解包/DEX/Manifest/类路径资源直接读 FD、
 * Resources 用 ApkAssets.loadFromFd 构造，绝不按 apkPath/splits[] 重开。
 *
 * 注意：ActivityThread / LoadedApk / CompatibilityInfo / ApkAssets 都是 hidden 类，
 * 这里全部通过反射访问，避免编译期依赖 android.jar 里不存在的符号。
 */
public final class GuestLoader {

    private static final String TAG = "Container";
    private static final int MAX_MANIFEST_BYTES = 4 * 1024 * 1024;
    private static final String NATIVE_ABI = "arm64-v8a";
    private static final long MAX_DEX_BYTES = 256L * 1024 * 1024;

    private GuestLoader() {
    }

    @SuppressWarnings("deprecation")
    static void backfillLegacySignatures(PackageInfo pi) {
        if ((pi.signatures == null || pi.signatures.length == 0) && pi.signingInfo != null) {
            // Android's legacy API returns the oldest certificate in a single-signer lineage.
            android.content.pm.Signature[] history = pi.signingInfo.getSigningCertificateHistory();
            if (history != null && history.length > 0) {
                pi.signatures = new android.content.pm.Signature[]{history[0]};
            } else {
                android.content.pm.Signature[] signers = pi.signingInfo.getApkContentsSigners();
                if (signers != null && signers.length > 0) pi.signatures = signers.clone();
            }
        }
    }

    static void bindPackageInfo(PackageInfo pi, ApplicationInfo ai, Bundle load) {
        pi.firstInstallTime = load.getLong(GuestInstallTimes.FIRST);
        pi.lastUpdateTime = load.getLong(GuestInstallTimes.LAST);
        pi.applicationInfo = ai;
        // The archive parser's component records still reference its archive ApplicationInfo.
        for (ComponentInfo[] group : new ComponentInfo[][]{
                pi.activities, pi.services, pi.receivers, pi.providers}) {
            if (group != null) for (ComponentInfo component : group) component.applicationInfo = ai;
        }
    }

    public static Bundle load(Context hostCtx, String apkPath, String expectPkg, int slot,
                              String[] splits, String processName, int generation,
                              ParcelFileDescriptor basePfd,
                              ParcelFileDescriptor[] splitPfds,
                              String verifiedDigest,
                              Bundle extras, BooleanSupplier active) {
        Bundle out = new Bundle();
        DiagStage stage = DiagStage.APK_PARSE;
        // P5-REG-2：槽位进程一旦提交过 (pkg, generation) 的 GuestRuntime，绝不替换不同 pkg
        // 的运行时，也绝不允许 generation <= current 的降代次覆盖（同代由快路径处理）。
        com.elegy.container.guest.GuestRuntime existing = GuestRuntime.get();
        if (existing != null) {
            if (expectPkg != null && !expectPkg.equals(existing.pkg)) {
                throw new IllegalStateException("guest runtime replacement forbidden: slot pkg="
                        + existing.pkg + " requested=" + expectPkg);
            }
            if (generation <= existing.generation) {
                throw new IllegalStateException("guest generation must increase: current="
                        + existing.generation + " requested=" + generation);
            }
        }
        DiagRecorder.guest(expectPkg, slot, generation, null);
        DiagRecorder.step(stage, "APK_PARSE", "校验固定 FD 并解析包信息", true);
        long t0 = System.currentTimeMillis();
        ApkResourceClassLoader resourceParent = null;
        try {
            if (!HiddenApi.ensureExempt()) {
                throw new IllegalStateException("HIDDEN_API exempt failed");
            }
            if (basePfd == null) {
                throw new IllegalStateException("base FD required");
            }
            ParcelFileDescriptor[] spfds = splitPfds != null
                    ? splitPfds : new ParcelFileDescriptor[0];
            // 以固定只读 FD 的真实 SHA-256 签收（首个分量是 base）。
            String baseDigest = verifiedDigest != null
                    ? verifiedDigest.split(":", 2)[0] : null;
            String fdDigest = sha256Fd(basePfd);
            if (baseDigest != null && !baseDigest.equalsIgnoreCase(fdDigest)) {
                throw new IllegalStateException("base FD digest mismatch: want="
                        + baseDigest + " actual=" + fdDigest);
            }

            PackageManager pm = hostCtx.getPackageManager();
            @SuppressWarnings("deprecation")
            int flags = PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES
                    | PackageManager.GET_PROVIDERS | PackageManager.GET_RECEIVERS
                    | PackageManager.GET_PERMISSIONS | PackageManager.MATCH_DISABLED_COMPONENTS
                    | PackageManager.GET_META_DATA | PackageManager.GET_URI_PERMISSION_PATTERNS
                    | PackageManager.GET_SIGNATURES
                    | PackageManager.GET_SIGNING_CERTIFICATES;
            // PackageInfo 直接从固定 FD 的 /proc/self/fd/<fd> 解析，绝不重开 apkPath。
            PackageInfo pi;
            ParcelFileDescriptor infoPfd = dupRewound(basePfd);
            try {
                pi = pm.getPackageArchiveInfo("/proc/self/fd/" + infoPfd.getFd(), flags);
            } finally {
                closeQuietly(infoPfd);
            }
            if (pi == null) {
                throw new IllegalStateException("getPackageArchiveInfo null from FD");
            }
            if (expectPkg != null && !expectPkg.equals(pi.packageName)) {
                throw new IllegalStateException("package mismatch: " + expectPkg
                        + " vs " + pi.packageName);
            }
            backfillLegacySignatures(pi);
            final String pkg = pi.packageName;
            DiagRecorder.guest(pkg, slot, generation, pi);
            DiagRecorder.step(stage, "APK_PARSE", pkg, true);
            log("GUEST_LOAD start pkg=" + pkg + " apk=" + apkPath
                    + " pid=" + Process.myPid() + " proc=" + Application.getProcessName()
                    + " digest=" + fdDigest + " splits=" + spfds.length);

            ApplicationInfo ai = buildApplicationInfo(hostCtx, pi, apkPath, splits);
            if (processName != null && !processName.isEmpty()) {
                ai.processName = processName;
            }
            bindPackageInfo(pi, ai, extras);
            File dataDir = new File(ai.dataDir);
            //noinspection ResultOfMethodCallIgnored
            if (!dataDir.isDirectory() && !dataDir.mkdirs() && !dataDir.isDirectory()) {
                throw new java.io.IOException("dataDir mkdir failed");
            }
            String cmdlinePath = writeProcCmdline(dataDir, slot, ai.processName);
            stage = DiagStage.SO_EXTRACT;
            DiagRecorder.step(stage, "SO_EXTRACT", "准备原生库目录", true);
            File nativeDir = new File(ai.nativeLibraryDir);
            long extractStart = android.os.SystemClock.elapsedRealtime();
            int libs = NativeExtraction.ensure(nativeDir.toPath(), verifiedDigest, NATIVE_ABI, () -> {
                log("GUEST_NATIVE_EXTRACT_WRITE pkg=" + pkg);
                java.util.Set<String> installed = new java.util.HashSet<>();
                extractNativeLibsFd(basePfd, nativeDir, installed);
                for (ParcelFileDescriptor split : spfds) extractNativeLibsFd(split, nativeDir, installed);
                NativeExtraction.prune(nativeDir.toPath(), installed);
                prepareDlopenProbe(ai.nativeLibraryDir);
                prepareLinkProbe(ai.nativeLibraryDir, pkg);
                prepareLongDir(ai.nativeLibraryDir, pkg);
                return installed.size();
            });
            DiagRecorder.step(stage, "SO_EXTRACT_DONE", "libs=" + libs + " splits=" + spfds.length
                    + " elapsedMs=" + (android.os.SystemClock.elapsedRealtime() - extractStart), true);
            log("GUEST_LOAD extracted native libs=" + libs + " splits=" + spfds.length);
            stage = DiagStage.DEX_LOAD;
            DiagRecorder.step(stage, "DEX_LOAD", "从固定 FD 加载 DEX", true);
            // DEX 全部从固定 FD 读出为直接 ByteBuffer，交给 InMemoryDexClassLoader。
            List<ByteBuffer> dexBuffers = new ArrayList<>();
            int dexCount = readDexBuffers(basePfd, dexBuffers);
            for (ParcelFileDescriptor spfd : spfds) {
                if (spfd != null) {
                    dexCount += readDexBuffers(spfd, dexBuffers);
                }
            }
            if (dexBuffers.isEmpty()) {
                throw new IllegalStateException("no dex in fixed FD");
            }
            ClassLoader parentCl = buildGuestParentClassLoader();
            resourceParent = openClasspathResources(parentCl, apkPath, splits, basePfd, spfds);
            RuntimeConfiguration config = RuntimeConfiguration.read(hostCtx);
            boolean policyProbe = com.elegy.container.BuildConfig.ENABLE_LOC_DEBUG_UI
                    && com.elegy.container.core.DebugFlags.on("debug.container.l3l5_probe");
            GuestDexAdapters.rewrite(dexBuffers, PolicyDexRules.create(config.payload(), policyProbe));
            ClassLoader cl = new dalvik.system.InMemoryDexClassLoader(
                    dexBuffers.toArray(new ByteBuffer[0]), ai.nativeLibraryDir,
                    resourceParent);
            String dexPath = "inmemory:" + dexCount;
            DiagRecorder.step(stage, "DEX_LOAD_OK", "dex=" + dexCount, true);
            log("GUEST_LOAD classloader dex=" + dexPath + " buffers=" + dexBuffers.size()
                    + " parent=" + cl.getParent() + " sharedParent=" + parentCl);

            stage = DiagStage.APK_PARSE;
            DiagRecorder.step(stage, "MANIFEST_PARSE", "解析二进制清单", true);
            com.elegy.container.manifest.BinaryManifest.Manifest mf = parseManifestFd(basePfd);
            List<Object> guestAssets = new ArrayList<>();
            guestAssets.add(loadApkAssets(basePfd, "base.apk"));
            for (int i = 0; i < spfds.length; i++) {
                guestAssets.add(loadApkAssets(spfds[i], "split" + (i + 1) + ".apk"));
            }
            PreparedGuest prepared = new PreparedGuest(pi, cl, dexPath, cmdlinePath, mf, guestAssets, config);
            FutureTask<Bundle> bind = new FutureTask<>(() -> {
                if (!active.getAsBoolean()) throw new IllegalStateException("load cancelled before bind");
                return bindOnMain(hostCtx, slot, generation, basePfd, spfds, extras, prepared, verifiedDigest);
            });
            if (!new android.os.Handler(android.os.Looper.getMainLooper()).post(bind)) {
                throw new IllegalStateException("slot main looper unavailable");
            }
            // The worker owns the pinned descriptors until the main-thread consumer finishes.
            boolean interrupted = false;
            try {
                for (;;) {
                    try {
                        out = bind.get();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        } catch (Throwable t) {
            Log.e(TAG, "GUEST_LOAD failed", t);
            out.putBoolean("ok", false);
            out.putString("error", Log.getStackTraceString(t));
            DiagRecorder.failure(hostCtx, out, stage, t, expectPkg, slot, generation);
        } finally {
            // Once published, the runtime owns the classpath, even if guest startup throws.
            GuestRuntime runtime = GuestRuntime.get();
            if (resourceParent != null && (runtime == null || runtime.cl.getParent() != resourceParent)) {
                resourceParent.close();
            }
        }
        out.putLong("costMs", System.currentTimeMillis() - t0);
        log("GUEST_LOAD end ok=" + out.getBoolean("ok") + " cost=" + out.getLong("costMs") + "ms");
        return out;
    }

    private record PreparedGuest(PackageInfo pi, ClassLoader cl, String dexPath, String cmdlinePath,
                                 com.elegy.container.manifest.BinaryManifest.Manifest manifest,
                                 List<Object> assets, RuntimeConfiguration config) {}

    private static Bundle bindOnMain(Context hostCtx, int slot, int generation, ParcelFileDescriptor basePfd,
                                     ParcelFileDescriptor[] spfds, Bundle extras, PreparedGuest prepared,
                                     String verifiedDigest) {
        Bundle out = new Bundle();
        PackageInfo pi = prepared.pi;
        ApplicationInfo ai = pi.applicationInfo;
        String apkPath = ai.sourceDir;
        ClassLoader cl = prepared.cl;
        String cmdlinePath = prepared.cmdlinePath;
        String pkg = pi.packageName;
        DiagStage stage = DiagStage.APP_CREATE;
        // 装载线程上的 profile 种子：:hs 在 loadGuest 的 Bundle 里下发；
        // BinderProxies.install 在本次 load 内消费，避免反向 call :hs 造成死锁。
        com.elegy.container.location.LocationProfileStore.seedPending(
                extras != null ? extras.getBundle("location_profile") : null,
                extras != null ? extras.getLong("registryVersion", 0L) : 0L);
        try {
            final Object at = HiddenApi.callStatic(
                    "android.app.ActivityThread", "currentActivityThread", new Class<?>[0]);

            DiagRecorder.step(stage, "WEBVIEW_SUFFIX", "设置 WebView 数据目录", true);
            isolateWebView(pkg, ai.processName);
            // 必须在客体 Application/首次 System.loadLibrary 之前装好 hook，
            // 否则客体 .so 的 GOT 不会被 patch。
            stage = DiagStage.IO_HOOK;
            DiagRecorder.step(stage, "IO_HOOK_JAVA", "安装 Java IO", true);
            JavaIoHook.install(pkg, ai.dataDir, ai.deviceProtectedDataDir, cmdlinePath);
            DiagRecorder.step(stage, "IO_HOOK_NATIVE", "检查原生 IO 配置", true);
            boolean nativeIo = !com.elegy.container.core.DebugFlags.on("debug.container.nonio");
            if (nativeIo) {
                installNativeIo(ai, cmdlinePath);
                DiagRecorder.step(stage, "IO_HOOK_NATIVE", "已安装", true);
            }
            String model = nativeIo ? prepared.config.model() : null;
            GuestIdentityBridge.Snapshot identity = GuestIdentityBridge.snapshot(hostCtx, pkg, model);
            if (nativeIo) log("CONFIG_PROP model=" + identity.properties.get("ro.product.model"));
            log("CONFIG_APPLIED slot=" + slot + " gen=" + generation
                    + " version=" + prepared.config.version());

            Object lp = newLoadedApk(at, ai);
            HiddenApi.setField(lp, "mClassLoader", cl);
            // Resources 直接用固定 FD 的 ApkAssets 构造，并保留 framework ApkAssets。
            stage = DiagStage.APK_PARSE;
            DiagRecorder.step(stage, "RESOURCES", "加载 APK 资源", true);
            Resources res = buildFdResources(basePfd, spfds, lp, apkPath, ai.splitSourceDirs,
                    hostCtx.getResources(), cl, prepared.assets);
            HiddenApi.setField(lp, "mResources", res);
            log("GUEST_LOAD resources=" + res + " assets=" + res.getAssets()
                    + " resId=" + res.getIdentifier("guest_marker", "string", pkg));

            // 在触发任何客体代码（attachBaseContext / onCreate）之前：
            // 1) 仅改写 mBoundApplication.processName，保留真实进程 argv0
            // 2) 先构造 ContextImpl + 预置 GuestRuntime + 安装全部 BinderProxies
            // 这样大型多进程应用等在 attachBaseContext() 里调用 getRunningAppProcesses()/PM/MMKV 时
            // 全链路都已拿到客体身份。
            try {
                Object bind = HiddenApi.getField(at, "mBoundApplication");
                if (bind != null) {
                    HiddenApi.setField(bind, "appInfo", ai);
                    HiddenApi.setField(bind, "info", lp);
                    HiddenApi.setField(bind, "processName", ai.processName);
                }
            } catch (Throwable t) {
                log("GUEST_LOAD pre-bind processName warn: " + t);
            }
            Object instr = HiddenApi.getField(at, "mInstrumentation");
            Class<?> atCls = at.getClass();
            Class<?> lpCls = Class.forName("android.app.LoadedApk");
            Context appCtx;
            try {
                appCtx = (Context) HiddenApi.callStatic("android.app.ContextImpl",
                        "createAppContext", new Class<?>[]{atCls, lpCls, String.class},
                        at, lp, hostCtx.getOpPackageName());
            } catch (NoSuchMethodException e) {
                log("GUEST_LOAD op-package constructor unavailable");
                appCtx = (Context) HiddenApi.callStatic("android.app.ContextImpl",
                        "createAppContext", new Class<?>[]{atCls, lpCls}, at, lp);
            }

            GuestRuntime rt = new GuestRuntime(hostCtx.getPackageName(), apkPath, slot,
                    generation, ai, pi, lp, cl, null, appCtx, prepared.manifest, verifiedDigest, identity);
            ActivityHooks.putLoadedApk(at, rt);
            GuestRuntime.set(rt);
            // P5-PROXY-2 热修：LocationBinderProxy/WirelessBinderProxy 都真实安装生效后，
            // seed 才算被代理监听器应用；必须在客体 Application 构造与 :hs 的
            // READY 对账之前推进 applied 水位。
            stage = DiagStage.PROXY_INSTALL;
            DiagRecorder.step(stage, "PROXY_INSTALL", "安装系统服务代理", true);
            boolean locationProxiesReady =
                    com.elegy.container.proxy.BinderProxies.install(rt);
            DiagRecorder.checkpoint(hostCtx);
            if (locationProxiesReady) {
                com.elegy.container.location.LocationProfileStore locStore =
                        com.elegy.container.location.LocationProfileStore.get(rt);
                locationProxiesReady =
                        locStore.markSeedApplied(locStore.publishedVersion());
                if (!locationProxiesReady) {
                    Log.w(TAG, "GUEST_LOAD location seed not applied version="
                            + locStore.publishedVersion());
                }
            }

            // makeApplication() 会调 initializeJavaContextClassLoader()，
            // 后者用 PackageManager 查客体包，未安装的客体必然失败；
            // 因此这里手工走 Instrumentation.newApplication。
            stage = DiagStage.APP_CREATE;
            DiagRecorder.step(stage, "APP_MAKE", "创建应用实例", true);
            if (ai.appComponentFactory != null) {
                try {
                    Object factory = HiddenApi.call(lp, null, "createAppFactory",
                            new Class<?>[]{ApplicationInfo.class, ClassLoader.class}, ai, cl);
                    HiddenApi.setField(lp, "mAppComponentFactory", factory);
                } catch (NoSuchMethodException | NoSuchFieldException e) {
                    log("GUEST_LOAD using platform component factory");
                }
            }
            Application app = instantiateApplication(at, lp, cl, ai, instr, appCtx);
            rt.app = app;
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class);
                get.setAccessible(true);
                if ("1".equals(get.invoke(null, "debug.container.art_probe"))) {
                    Class<?> targets = cl.loadClass("com.elegy.guestapp.ArtTargets");
                    java.lang.reflect.Method cold = targets.getDeclaredMethod("cold");
                    java.lang.reflect.Method hot = targets.getDeclaredMethod("hot");
                    for (int i = 0; i < 50000; i++) hot.invoke(null);
                    log("ART_PAIR " + com.elegy.container.core.NativeIo.nativeArtPairProbe(
                            cold, hot));
                    for (int off : new int[]{48, 56}) {
                        try {
                            cold.setAccessible(true);
                            Object before = cold.invoke(null);
                            int ins = com.elegy.container.core.NativeIo.nativeHookJavaMethodAt(
                                    cold, true, off);
                            Object during = cold.invoke(null);
                            int rem = com.elegy.container.core.NativeIo.nativeHookJavaMethodAt(
                                    cold, false, off);
                            Object after = cold.invoke(null);
                            log("ART_JAVA_HOOK off=" + off + " before=" + before
                                    + " install=" + ins + " during=" + during
                                    + " remove=" + rem + " after=" + after);
                        } catch (Throwable t) {
                            log("ART_JAVA_HOOK_FAIL off=" + off + " " + t);
                        }
                    }
                    java.lang.reflect.Method nativeValue =
                            targets.getDeclaredMethod("nativeValue");
                    try {
                        log("ART_COMPARE " + com.elegy.container.core.NativeIo.nativeArtCompare(
                                cold, nativeValue));
                    } catch (Throwable t) {
                        log("ART_COMPARE_FAIL " + t);
                    }
                }
            } catch (Throwable t) {
                log("ART_PAIR_FAIL " + t);
            }
            try {
                Class<?> hookTarget = cl.loadClass("com.elegy.guestapp.HookTarget");
                log("HOOK_REGISTER ok="
                        + com.elegy.container.core.NativeIo.nativeRegisterHookTarget(hookTarget));
            } catch (ClassNotFoundException ignored) {
                // 只有测试客体提供 HookTarget。
            }
            try {
                Class<?> sensor = cl.loadClass("com.elegy.guestapp.VirtualSensor");
                log("SENSOR register="
                        + com.elegy.container.core.NativeIo.nativeRegisterSensor(sensor));
            } catch (ClassNotFoundException ignored) {
                // 无传感器样本的客体不注册。
            }
            try {
                Class<?> audio = cl.loadClass("com.elegy.guestapp.VirtualAudio");
                log("AUDIO register="
                        + com.elegy.container.core.NativeIo.nativeRegisterAudio(audio));
            } catch (ClassNotFoundException ignored) {
                // 无音频样本的客体不注册。
            }
            com.elegy.container.guest.PolicyRouter.install(app, rt.pkg, rt.generation);
            log("CONFIG_RECEIPT slot=" + rt.slot + " gen=" + rt.generation
                    + " version=" + prepared.config.version() + " model=" + android.os.Build.MODEL
                    + " applied=" + nativeIo + " pkg=" + rt.pkg);
            DiagRecorder.step(stage, "APP_MAKE_OK", app.getClass().getName(), true);
            DiagRecorder.checkpoint(hostCtx);
            log("GUEST_LOAD application=" + app.getClass().getName()
                    + " ctxPkg=" + appCtx.getPackageName()
                    + " dataDir=" + appCtx.getDataDir()
                    + " res=" + appCtx.getResources());

            // The FD-backed application Resources was constructed outside ResourcesManager.
            // The host application receives configuration updates before the guest application.
            Context hostApp = hostCtx.getApplicationContext();
            hostApp.registerComponentCallbacks(new android.content.ComponentCallbacks() {
                @Override public void onConfigurationChanged(android.content.res.Configuration config) {
                    res.updateConfiguration(config, hostApp.getResources().getDisplayMetrics());
                }
                @Override public void onLowMemory() {}
            });
            stage = DiagStage.PROXY_INSTALL;
            DiagRecorder.step(stage, "ACTIVITY_HOOKS", "安装消息回调", true);
            ActivityHooks.install(at, rt);
            stage = DiagStage.APP_CREATE;
            DiagRecorder.step(stage, "PROVIDER_CREATE", "创建内容提供程序", true);
            int installed = installProviders(at, app, ai, pi, rt, pkg);
            DiagRecorder.step(stage, "APP_ONCREATE", "调用 Application.onCreate", true);
            HiddenApi.call(instr, null, "callApplicationOnCreate",
                    new Class<?>[]{Application.class}, app);
            DiagRecorder.step(stage, "APP_ONCREATE_OK", pkg, true);
            DiagRecorder.ensureUncaughtHandlerOnTop(hostCtx);
            DiagRecorder.checkpoint(hostCtx);
            log("GUEST_LOAD application.onCreate done providers=" + installed);
            DiagRecorder.step(stage, "RECEIVER_INSTALL", "注册广播接收器", true);
            int receivers = GuestBroadcast.install(rt);
            log("GUEST_BROADCAST registered=" + receivers);

            out.putBoolean("ok", true);
            out.putString("pkg", pkg);
            out.putString("application", app.getClass().getName());
            out.putString("contextPackage", appCtx.getPackageName());
            out.putString("dexPath", prepared.dexPath);
            out.putInt("providers", installed);
            out.putInt("slot", slot);
            out.putString("process", Application.getProcessName());
            out.putInt("pid", Process.myPid());
        } catch (Throwable t) {
            Log.e(TAG, "GUEST_LOAD failed", t);
            out.putBoolean("ok", false);
            out.putString("error", Log.getStackTraceString(t));
            GuestRuntime failed = GuestRuntime.get();
            if (failed != null && failed.generation == generation && failed.pkg.equals(pkg)) {
                PolicyRouter.reset();
            }
            DiagRecorder.failure(hostCtx, out, stage, t, pkg, slot, generation);
        }
        return out;
    }

    // ------------------------------------------------------------ FD 工具

    /** dup 一份并归零偏移（dup 共享 offset，读前必须复位）。 */
    private static ParcelFileDescriptor dupRewound(ParcelFileDescriptor pfd) throws Exception {
        ParcelFileDescriptor dup = ParcelFileDescriptor.dup(pfd.getFileDescriptor());
        boolean rewound = false;
        try {
            android.system.Os.lseek(dup.getFileDescriptor(), 0,
                    android.system.OsConstants.SEEK_SET);
            rewound = true;
            return dup;
        } finally {
            if (!rewound) closeQuietly(dup);
        }
    }

    private static void closeQuietly(ParcelFileDescriptor pfd) {
        if (pfd == null) {
            return;
        }
        try {
            pfd.close();
        } catch (Throwable ignored) {
        }
    }

    private static String sha256Fd(ParcelFileDescriptor pfd) throws Exception {
        ParcelFileDescriptor dup = dupRewound(pfd);
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(dup)) {
            byte[] b = new byte[8192];
            int r;
            while ((r = in.read(b)) > 0) {
                md.update(b, 0, r);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    private static byte[] readAll(InputStream in, long max) throws java.io.IOException {
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int r;
        long total = 0;
        while ((r = in.read(buf)) > 0) {
            total += r;
            if (total > max) {
                throw new java.io.IOException("entry too large: " + total);
            }
            bos.write(buf, 0, r);
        }
        return bos.toByteArray();
    }

    /** 从固定 FD 流式解压 lib/arm64-v8a/*.so，绝不按路径重开 APK。 */
    private static void extractNativeLibsFd(ParcelFileDescriptor pfd, File dir,
                                            java.util.Set<String> installed) throws Exception {
        // The proc entry refers to the verified, still-open descriptor, including after unlink.
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile("/proc/self/fd/" + pfd.getFd())) {
            NativeExtraction.extract(zip, dir, NATIVE_ABI, installed);
        }
    }

    private static final java.util.regex.Pattern DEX_NAME =
            java.util.regex.Pattern.compile("^classes([0-9]*)\\.dex$");

    private static ApkResourceClassLoader openClasspathResources(ClassLoader parent,
            String apkPath, String[] splits, ParcelFileDescriptor baseFd,
            ParcelFileDescriptor[] splitFds) throws IOException {
        if ((splits == null ? 0 : splits.length) != splitFds.length) {
            throw new IOException("classpath split paths and descriptors differ");
        }
        List<ApkResourceClassLoader.Archive> archives = new ArrayList<>(1 + splitFds.length);
        try {
            archives.add(openClasspathArchive(apkPath, baseFd));
            for (int i = 0; i < splitFds.length; i++) {
                archives.add(openClasspathArchive(splits[i], splitFds[i]));
            }
            return new ApkResourceClassLoader(parent, archives);
        } catch (IOException | RuntimeException | Error e) {
            ApkResourceClassLoader.closeArchives(archives);
            throw e;
        }
    }

    private static ApkResourceClassLoader.Archive openClasspathArchive(String stagedPath,
            ParcelFileDescriptor fd) throws IOException {
        // Keep a dedicated read-only pin after the worker closes its load descriptors.
        // Older libcore caches ZIPs by filename, so this /proc path must not be reused.
        ParcelFileDescriptor pin = ParcelFileDescriptor.dup(fd.getFileDescriptor());
        try {
            return new ApkResourceClassLoader.Archive(new File(stagedPath),
                    new File("/proc/self/fd/" + pin.getFd()), pin);
        } catch (IOException | RuntimeException | Error e) {
            closeQuietly(pin);
            throw e;
        }
    }

    private static int readDexBuffers(ParcelFileDescriptor pfd, List<ByteBuffer> out) throws Exception {
        java.util.TreeMap<Integer, ByteBuffer> ordered = new java.util.TreeMap<>();
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile("/proc/self/fd/" + pfd.getFd())) {
            java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
            byte[] chunk = new byte[64 * 1024];
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                java.util.regex.Matcher match = DEX_NAME.matcher(entry.getName());
                if (!match.matches()) continue;
                long size = entry.getSize();
                if (size <= 0 || size > MAX_DEX_BYTES) throw new java.io.IOException("invalid DEX size");
                ByteBuffer buffer = ByteBuffer.allocateDirect((int) size);
                try (InputStream in = zip.getInputStream(entry)) {
                    int read;
                    while ((read = in.read(chunk)) != -1) buffer.put(chunk, 0, read);
                }
                if (buffer.hasRemaining()) throw new java.io.IOException("incomplete " + entry.getName());
                buffer.flip();
                int index = match.group(1).isEmpty() ? 1 : Integer.parseInt(match.group(1));
                if (ordered.put(index, buffer) != null) throw new java.io.IOException("duplicate DEX index");
            }
        }
        out.addAll(ordered.values());
        return ordered.size();
    }

    /** 从固定 FD 读 AndroidManifest.xml 并解析，绝不按路径重开。 */
    private static com.elegy.container.manifest.BinaryManifest.Manifest parseManifestFd(
            ParcelFileDescriptor pfd) {
        ParcelFileDescriptor dup = null;
        try {
            dup = dupRewound(pfd);
            try (InputStream raw = new ParcelFileDescriptor.AutoCloseInputStream(dup);
                 ZipInputStream zis = new ZipInputStream(raw)) {
                ZipEntry e;
                while ((e = zis.getNextEntry()) != null) {
                    if ("AndroidManifest.xml".equals(e.getName())) {
                        return com.elegy.container.manifest.BinaryManifest.parse(
                                readAll(zis, MAX_MANIFEST_BYTES));
                    }
                }
            }
            throw new IllegalStateException("no AndroidManifest.xml in FD");
        } catch (Throwable t) {
            DiagRecorder.step(DiagStage.APK_PARSE, "MANIFEST_PARSE", DiagRecorder.describe(t), false);
            Log.w(TAG, "GUEST_LOAD manifest parse failed", t);
            return null;
        }
    }

    /**
     * 用固定 FD 的 ApkAssets 构造 Resources：base + 全部 split，
     * 并保留系统 framework ApkAssets（否则系统资源不可见）。
     *
     * P0-04：同一批 FD ApkAssets 还会按 LoadedApk 自己的 res/split 路径登记进
     * ResourcesManager 的 ApkAssets 缓存，客体 Activity 与配置上下文之后都由框架
     * 从这份缓存重建 ResourcesImpl，不再按 ai.sourceDir / ai.splitSourceDirs 打开 APK。
     */
    private static Resources buildFdResources(ParcelFileDescriptor basePfd,
                                              ParcelFileDescriptor[] splitPfds,
                                              Object lp, String apkPath,
                                              String[] splits, Resources hostResources,
                                              ClassLoader loader, List<Object> guestAssets) throws Exception {
        Class<?> amCls = Class.forName("android.content.res.AssetManager");
        AssetManager am = (AssetManager) amCls.getDeclaredConstructor().newInstance();
        Class<?> aaCls = Class.forName("android.content.res.ApkAssets");
        List<Object> assets = new ArrayList<>();
        try {
            AssetManager sysAm = Resources.getSystem().getAssets();
            Object fw = HiddenApi.call(sysAm, null, "getApkAssets", new Class<?>[0]);
            if (fw instanceof Object[]) {
                java.util.Collections.addAll(assets, (Object[]) fw);
            }
        } catch (Throwable t) {
            Log.w(TAG, "GUEST_LOAD framework ApkAssets unavailable", t);
        }
        int before = assets.size();
        assets.addAll(guestAssets);
        Object arr = java.lang.reflect.Array.newInstance(aaCls, assets.size());
        for (int i = 0; i < assets.size(); i++) {
            java.lang.reflect.Array.set(arr, i, assets.get(i));
        }
        java.lang.reflect.Method set = amCls.getMethod("setApkAssets", arr.getClass(),
                boolean.class);
        set.setAccessible(true);
        set.invoke(am, arr, true);
        java.lang.reflect.Constructor<Resources> ctor = Resources.class.getDeclaredConstructor(
                AssetManager.class, android.util.DisplayMetrics.class,
                android.content.res.Configuration.class);
        ctor.setAccessible(true);
        Resources res = ctor.newInstance(am, hostResources.getDisplayMetrics(),
                hostResources.getConfiguration());
        try {
            HiddenApi.setField(res, "mClassLoader", loader);
        } catch (NoSuchFieldException e) {
            log("GUEST_LOAD Resources class loader field unavailable");
        }
        log("GUEST_LOAD fd assets total=" + assets.size() + " framework=" + before
                + " guest=" + (assets.size() - before) + " withFramework=" + (before > 0));
        pinFdApkAssets(lp, apkPath, splits, basePfd, splitPfds, guestAssets);
        return res;
    }

    /** 固定 FD 上加载的 ApkAssets 的强引用（ResourcesManager 缓存只持弱引用）。 */
    private static final List<Object> PINNED_APK_ASSETS = new ArrayList<>();

    /**
     * P0-04：把固定 FD 上加载的 ApkAssets 按 LoadedApk 自己的 res/split 路径登记进
     * ResourcesManager.mCachedApkAssets。
     *
     * 之后框架创建客体 Activity 的 base Resources、createConfigurationContext、
     * 以及配置变更/缓存未命中时重建 ResourcesImpl，都会先命中 loadApkAssets() 的这份缓存，
     * 直接拿到 FD ApkAssets，绝不再按 ai.sourceDir / ai.splitSourceDirs 打开 APK。
     *
     * 严格 fail-closed：任何一处登记失败或数量不完整（pinned != expectedCount）都抛异常
     * 中止装载，绝不静默继续让框架回落按路径重开。
     */
    private static void pinFdApkAssets(Object lp, String apkPath, String[] splits,
                                       ParcelFileDescriptor basePfd,
                                       ParcelFileDescriptor[] splitPfds,
                                       List<Object> guestAssets) {
        // 1) base 先验：路径非空且固定 FD 必须存在，缺一即中止。
        if (lp == null || apkPath == null || apkPath.isEmpty() || basePfd == null) {
            throw new IllegalStateException("GUEST_RES_FD_CACHE base path/FD missing");
        }
        // 2) 先比较"原始 split 路径数组"与"原始 split FD 数组"的长度：
        //    绝不先过滤 null 再比长度（过滤会掩盖缺项并造成索引错位）。
        final int spLen = (splits == null ? 0 : splits.length);
        final int fdLen = (splitPfds == null ? 0 : splitPfds.length);
        if (spLen != fdLen) {
            throw new IllegalStateException("GUEST_RES_FD_CACHE split paths=" + spLen
                    + " != split FDs=" + fdLen);
        }
        if (guestAssets.size() != 1 + spLen) {
            throw new IllegalStateException("GUEST_RES_FD_CACHE assets=" + guestAssets.size()
                    + " != base+splits=" + (1 + spLen));
        }
        try {
            // 3) 逐索引校验并同索引配对：任一项为 null/空串立即中止，绝不跳过空项。
            //    apkPath / splits 就是 buildApplicationInfo() 写入 ai.sourceDir /
            //    ai.splitSourceDirs 的同一份字符串，即框架 ResourcesKey 使用的键。
            List<String> paths = new ArrayList<>();
            paths.add(apkPath);
            for (int i = 0; i < spLen; i++) {
                if (splits[i] == null || splits[i].isEmpty() || splitPfds[i] == null) {
                    throw new IllegalStateException(
                            "GUEST_RES_FD_CACHE split entry invalid idx=" + (i + 1));
                }
                paths.add(splits[i]);
            }
            for (int i = 0; i < paths.size(); i++) {
                if (guestAssets.get(i) == null) {
                    throw new IllegalStateException("GUEST_RES_FD_CACHE null asset idx=" + i);
                }
            }
            Object rm = HiddenApi.callStatic("android.app.ResourcesManager", "getInstance",
                    new Class<?>[0]);
            Object cache = HiddenApi.getField(rm, "mCachedApkAssets");
            Class<?> keyCls = Class.forName("android.app.ResourcesManager$ApkKey");
            java.lang.reflect.Constructor<?> keyCtor = apkKeyConstructor(keyCls);
            java.lang.reflect.Method put = cache.getClass().getMethod(
                    "put", Object.class, Object.class);
            // mLock 是唯一权威锁：反射失败或为 null 一律抛异常中止，绝不回落锁缓存对象。
            Object lock = apkCacheLock(rm);
            int n = 0;
            synchronized (lock) {
                if (android.os.Build.VERSION.SDK_INT >= 34) {
                    // API 34+ 框架用 mCachedApkAssets 自身做锁；这里额外持该监视器仅为与
                    // loadApkAssets() 的读互斥，不是 mLock 缺失时的替代品（缺失已中止）。
                    synchronized (cache) {
                        n = registerApkKeys(keyCtor, put, cache, paths, guestAssets);
                    }
                } else {
                    n = registerApkKeys(keyCtor, put, cache, paths, guestAssets);
                }
            }
            if (n != 1 + spLen) {
                throw new IllegalStateException("GUEST_RES_FD_CACHE pinned=" + n
                        + " expected=" + (1 + spLen));
            }
            PINNED_APK_ASSETS.addAll(guestAssets);
            log("GUEST_RES_FD_CACHE ok=true pinned=" + n
                    + " expected=" + (1 + spLen)
                    + " base=" + apkPath
                    + " splits=" + spLen
                    + " lock=mLock"
                    + " cacheMonitor=" + (android.os.Build.VERSION.SDK_INT >= 34));
        } catch (Throwable t) {
            // fail-closed：登记失败即中止装载，绝不带着"框架可能按路径重开"的状态继续。
            Log.e(TAG, "GUEST_RES_FD_CACHE ok=false expected=" + (1 + spLen), t);
            throw new IllegalStateException("GUEST_RES_FD_CACHE failed (fail-closed)", t);
        }
    }

    /**
     * API 31–36 的 ApkKey 构造器适配。
     *
     * API 31–34：ApkKey 是 ResourcesManager 的私有静态类，构造器为包内可见，
     * 必须 getDeclaredConstructor + setAccessible(true)；API 35+ 才改为 public。
     * 按参数个数/类型挑选以 (String, boolean, boolean, ...) 开头的构造器。
     */
    private static java.lang.reflect.Constructor<?> apkKeyConstructor(Class<?> keyCls)
            throws NoSuchMethodException {
        java.lang.reflect.Constructor<?> best = null;
        for (java.lang.reflect.Constructor<?> c : keyCls.getDeclaredConstructors()) {
            Class<?>[] pt = c.getParameterTypes();
            if (pt.length < 3 || pt[0] != String.class
                    || pt[1] != boolean.class || pt[2] != boolean.class) {
                continue;
            }
            if (best == null || pt.length < best.getParameterTypes().length) {
                best = c;
            }
        }
        if (best == null) {
            throw new NoSuchMethodException("ApkKey(String,boolean,boolean,..) not found");
        }
        best.setAccessible(true);
        return best;
    }

    /** 按构造器声明填充：path + sharedLib=false + overlay=false + 其余参数取默认值。 */
    private static Object newApkKey(java.lang.reflect.Constructor<?> ctor, String path)
            throws Exception {
        Class<?>[] pt = ctor.getParameterTypes();
        Object[] args = new Object[pt.length];
        args[0] = path;
        for (int i = 1; i < pt.length; i++) {
            Class<?> t = pt[i];
            if (t == boolean.class) {
                args[i] = Boolean.FALSE;
            } else if (t == int.class) {
                args[i] = Integer.valueOf(0);
            } else if (t == long.class) {
                args[i] = Long.valueOf(0L);
            } else {
                args[i] = null;
            }
        }
        return ctor.newInstance(args);
    }

    /** 按路径数组逐一登记 ApkKey -> WeakReference(ApkAssets)，返回成功条数。 */
    private static int registerApkKeys(java.lang.reflect.Constructor<?> keyCtor,
                                       java.lang.reflect.Method put, Object cache,
                                       List<String> paths, List<Object> guestAssets)
            throws Exception {
        int n = 0;
        for (int i = 0; i < paths.size(); i++) {
            Object key = newApkKey(keyCtor, paths.get(i));
            put.invoke(cache, key, new java.lang.ref.WeakReference<>(guestAssets.get(i)));
            n++;
        }
        return n;
    }

    /**
     * 取 ResourcesManager 的真实锁字段 mLock（API 31–36 都是 private final Object mLock）。
     *
     * 严格 fail-closed：反射读取失败或字段为 null 一律抛异常中止，
     * 绝不回落到用 mCachedApkAssets 缓存对象本身当锁。
     */
    private static Object apkCacheLock(Object rm) {
        Object lock;
        try {
            lock = HiddenApi.getField(rm, "mLock");
        } catch (Throwable t) {
            throw new IllegalStateException("GUEST_RES_FD_CACHE mLock unavailable", t);
        }
        if (lock == null) {
            throw new IllegalStateException("GUEST_RES_FD_CACHE mLock is null");
        }
        return lock;
    }

    /** 从固定 FD 构造 ApkAssets（API 31–36 的 4 参/3 参签名都兼容）。 */
    private static Object loadApkAssets(ParcelFileDescriptor pfd, String friendlyName)
            throws Exception {
        ParcelFileDescriptor dup = dupRewound(pfd);
        try {
            Class<?> aa = Class.forName("android.content.res.ApkAssets");
            java.lang.reflect.Method four = null;
            java.lang.reflect.Method three = null;
            for (java.lang.reflect.Method cand : aa.getDeclaredMethods()) {
                if (!"loadFromFd".equals(cand.getName())) {
                    continue;
                }
                Class<?>[] pt = cand.getParameterTypes();
                if (pt.length == 4 && pt[0] == java.io.FileDescriptor.class) {
                    four = cand;
                } else if (pt.length == 3 && pt[0] == java.io.FileDescriptor.class) {
                    three = cand;
                }
            }
            java.lang.reflect.Method use = four != null ? four : three;
            if (use == null) {
                throw new IllegalStateException("ApkAssets.loadFromFd not found");
            }
            use.setAccessible(true);
            Object arg = use.getParameterTypes().length == 4
                    ? new Object[]{dup.getFileDescriptor(), friendlyName, 0, null}
                    : new Object[]{dup.getFileDescriptor(), friendlyName, 0};
            return use.invoke(null, (Object[]) arg);
        } finally {
            closeQuietly(dup);
        }
    }

    // ------------------------------------------------------------ 原有辅助

    private static void prepareLongDir(String libDir, String pkg) {
        try {
            java.io.File dataDir = new java.io.File(libDir).getParentFile();
            StringBuilder rel = new StringBuilder("long");
            for (int i = 0; i < 6; i++) {
                rel.append("/").append(String.format("dir%02d_%0180d", i, 0));
            }
            java.io.File d = new java.io.File(dataDir, rel.toString());
            java.lang.Process p = new ProcessBuilder("/system/bin/mkdir", "-p",
                    d.getAbsolutePath()).start();
            if (p.waitFor() != 0 || !d.isDirectory()) {
                throw new IllegalStateException("mkdir long failed");
            }
        } catch (Throwable t) {
            throw new IllegalStateException("GUEST_LOAD long dir failed", t);
        }
    }

    private static void prepareLinkProbe(String libDir, String pkg) {
        try {
            java.io.File dataDir = new java.io.File(libDir).getParentFile();
            java.io.File link = new java.io.File(dataDir, "link_probe");
            if (link.exists() || link.isDirectory()) {
                link.delete();
            }
            java.lang.reflect.Method m = android.system.Os.class.getMethod(
                    "symlink", String.class, String.class);
            m.invoke(null, new java.io.File(dataDir, "probe.txt").getAbsolutePath(),
                    link.getAbsolutePath());
            java.io.File longLink = new java.io.File(dataDir, "link_long");
            java.io.File tmpLink = new java.io.File(dataDir,
                    "link_long." + Process.myPid() + ".tmp");
            if (tmpLink.exists()) {
                tmpLink.delete();
            }
            StringBuilder longTarget = new StringBuilder(4000);
            for (int i = 0; i < 4000; i++) {
                longTarget.append('a');
            }
            m.invoke(null, longTarget.toString(), tmpLink.getAbsolutePath());
            try {
                java.nio.file.Files.move(tmpLink.toPath(), longLink.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable t) {
                if (!tmpLink.renameTo(longLink)) {
                    throw new java.io.IOException("link_long publish failed", t);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "GUEST_LOAD link probe failed", t);
        }
    }

    private static String sha256(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] b = new byte[8192];
            int r;
            while ((r = in.read(b)) > 0) md.update(b, 0, r);
        }
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest()) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** 复制一份客体 .so 到 dlopen_probe.so，供客体按自身路径直接 dlopen 的回归探针。 */
    private static void prepareDlopenProbe(String libDir) {
        File src = new File(libDir, "libguestnative.so");
        File dataDir = new File(libDir).getParentFile();
        File out = new File(dataDir, "dlopen_probe.so");
        if (!src.isFile()) {
            return;
        }
        try {
            String digest = sha256(src);
            File side = new File(dataDir, "dlopen_probe.so.sha256");
            if (java.nio.file.Files.isRegularFile(out.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)
                    && side.isFile()) {
                String old = new String(java.nio.file.Files.readAllBytes(side.toPath()),
                        java.nio.charset.StandardCharsets.US_ASCII).trim();
                if (digest.equals(old) && digest.equals(sha256(out))) {
                    NativeExtraction.sealExecutable(out.toPath());
                    return;
                }
            }
            File tmp = File.createTempFile(".dlopen-probe-", ".tmp", dataDir);
            try {
                try (java.io.FileInputStream in = new java.io.FileInputStream(src);
                     java.io.FileOutputStream fos = new java.io.FileOutputStream(tmp)) {
                    byte[] buf = new byte[8192];
                    int r;
                    while ((r = in.read(buf)) > 0) fos.write(buf, 0, r);
                    NativeExtraction.sealExecutable(tmp.toPath());
                    fos.getFD().sync();
                }
                if (!digest.equals(sha256(tmp))) {
                    throw new java.io.IOException("copied so sha mismatch");
                }
                java.nio.file.Files.move(tmp.toPath(), out.toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            } finally {
                java.nio.file.Files.deleteIfExists(tmp.toPath());
            }
            File sideTmp = new File(dataDir, "dlopen_probe.so.sha256." + Process.myPid() + ".tmp");
            java.nio.file.Files.write(sideTmp.toPath(),
                    (digest + "\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            if (!sideTmp.renameTo(new File(dataDir, "dlopen_probe.so.sha256"))) {
                throw new java.io.IOException("sidecar rename failed");
            }
            Log.i(TAG, "GUEST_LOAD dlopen probe prepared " + out);
        } catch (Throwable t) {
            Log.w(TAG, "GUEST_LOAD dlopen probe failed", t);
        }
    }

    private record RuntimeConfiguration(long version, String payload) {
        static RuntimeConfiguration read(Context host) {
            try {
                Bundle cfg = com.elegy.container.core.RegistryProvider.callFromSlot(host,
                        com.elegy.container.core.RegistryProvider.M_GET_VIRTUAL_CONFIG, null, null);
                if (cfg != null && cfg.getBoolean("ok")) {
                    return new RuntimeConfiguration(cfg.getLong("version", -1), cfg.getString("payload", ""));
                }
            } catch (Exception e) {
                Log.w(TAG, "CONFIG read failed", e);
            }
            return new RuntimeConfiguration(-1, "");
        }

        String model() {
            String selected = "GuestModel";
            for (String entry : payload.split(";")) {
                String[] field = entry.split("=", 2);
                if (field.length == 2 && field[0].trim().equals("model")) {
                    selected = field[1].trim();
                }
            }
            // The existing native PLT model buffer holds 91 bytes of JNI modified UTF-8.
            // Keep Java and native on the same complete code points.
            int bytes = 0, end = 0;
            while (end < selected.length()) {
                int cp = selected.codePointAt(end);
                int size = cp > 0xffff ? 6 : cp > 0x7ff ? 3 : cp > 0x7f ? 2 : 1;
                if (bytes + size > 91 || Character.isISOControl(cp)
                        || (cp >= 0xd800 && cp <= 0xdfff)) break;
                bytes += size;
                end += Character.charCount(cp);
            }
            return end == 0 ? "GuestModel" : selected.substring(0, end);
        }
    }

    private static void installNativeIo(ApplicationInfo ai, String cmdlinePath) {
        try {
            String pkg = ai.packageName;
            boolean ok = com.elegy.container.core.NativeIo.nativeInstallPaths(
                    ai.dataDir, pkg, ai.deviceProtectedDataDir, cmdlinePath);
            if (!ok) {
                throw new IllegalStateException("nativeInstall failed");
            }
            String probe = com.elegy.container.core.NativeIo.nativeProbe(
                    "/data/data/" + pkg + "/probe.txt");
            if (probe != null && (probe.startsWith("probe_patch_fail")
                    || probe.startsWith("dlopen_fail")
                    || probe.startsWith("dlsym_fail"))) {
                throw new IllegalStateException("native probe failed: " + probe);
            }
            log("GUEST_IO installed=" + ok + " probe=" + probe
                    + " hostFile=" + new File(ai.dataDir, "probe.txt").exists());
            log("PROC_VIEW " + com.elegy.container.core.NativeIo.nativeProcView());
            log("LINKER host_prefix="
                    + com.elegy.container.core.NativeIo.nativeLinkerPrefixCount());
            log("ART_SHIM ok=" + com.elegy.container.core.NativeIo.nativeArtShimTest());
            log("PROP model=" + com.elegy.container.core.NativeIo.nativePropProbe(
                    "ro.product.model"));
            log("CLOCK " + com.elegy.container.core.NativeIo.nativeClockProbe());
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class);
                get.setAccessible(true);
                Object flag = get.invoke(null, "debug.container.art_probe");
                if ("1".equals(flag)) {
                    java.lang.reflect.Method mProbe = com.elegy.container.guest.PolicyRouter.class
                            .getDeclaredMethod("install", android.app.Application.class,
                                    String.class, int.class);
                    log("ART_PROBE " + com.elegy.container.core.NativeIo.nativeArtProbe(mProbe));
                }
            } catch (Throwable t) {
                log("ART_PROBE_FAIL " + t);
            }
            // 同步 seccomp 探针会阻塞客体启动，改为按需调用；启动路径不执行。
            log("BINDER_SIG_SELFTEST ok="
                    + com.elegy.container.proxy.BinderSignatures.selftest());
        } catch (Throwable t) {
            Log.e(TAG, "GUEST_IO failed", t);
            throw new IllegalStateException("native IO hook install failed", t);
        }
    }

    /** 为客体挂载 Android 系统共享库（如 android.test.base / org.apache.http.legacy）。 */
    private static ClassLoader buildGuestParentClassLoader() {
        ClassLoader sys = ClassLoader.getSystemClassLoader();
        String[] candidates = {
                "/system/framework/org.apache.http.legacy.jar",
                "/system/framework/android.test.base.jar",
                "/system/framework/android.test.mock.jar",
                "/system/framework/android.test.runner.jar",
        };
        StringBuilder sb = new StringBuilder();
        for (String p : candidates) {
            if (new File(p).isFile()) {
                if (sb.length() > 0) sb.append(File.pathSeparatorChar);
                sb.append(p);
            }
        }
        ClassLoader shared = sb.length() == 0
                ? sys : new dalvik.system.PathClassLoader(sb.toString(), sys);
        return new ClassLoader(shared) {
            @Override protected Class<?> loadClass(String name, boolean resolve)
                    throws ClassNotFoundException {
                if (SensorDexRules.BRIDGE_CLASS.equals(name)) return GuestSensorBridge.class;
                if (AudioDexRules.BRIDGE_CLASS.equals(name)) return GuestAudioBridge.class;
                if (CameraDexRules.BRIDGE_CLASS.equals(name)) return GuestCameraBridge.class;
                if (PolicyDexRules.BRIDGE_CLASS.equals(name)) return GuestPolicyBridge.class;
                if ((PolicyDexRules.BRIDGE_CLASS + "$Decision").equals(name)) return GuestPolicyBridge.Decision.class;
                if (RuntimeIdentityDexRules.BRIDGE_CLASS.equals(name)) return GuestIdentityBridge.class;
                return super.loadClass(name, resolve);
            }
        };
    }

    static Object newLoadedApk(Object at, ApplicationInfo ai) throws Exception {
        // LoadedApk 的构造器在 targetSdk 36 下被 hiddenapi 过滤（getDeclaredConstructors 为空），
        // 走 ActivityThread.getPackageInfoNoCheck(ApplicationInfo, CompatibilityInfo)
        // 让系统自己 new LoadedApk。
        Class<?> compatCls = Class.forName("android.content.res.CompatibilityInfo");
        Object compat = compatCls.getField("DEFAULT_COMPATIBILITY_INFO").get(null);
        Object lp = HiddenApi.call(at, null, "getPackageInfoNoCheck",
                new Class<?>[]{ApplicationInfo.class, compatCls}, ai, compat);
        ApplicationInfo cached = (ApplicationInfo) HiddenApi.getField(lp, "mApplicationInfo");
        if (!ai.packageName.equals(cached.packageName)) {
            throw new IllegalStateException("LoadedApk package mismatch");
        }
        if (cached != ai) {
            // A new generation can reuse the framework cache entry for the same package.
            HiddenApi.call(lp, null, "setApplicationInfo", new Class<?>[]{ApplicationInfo.class}, ai);
        }
        return lp;
    }

    private static Application instantiateApplication(Object at, Object lp, ClassLoader cl,
                                                      ApplicationInfo ai, Object instr,
                                                      Context appContext)
            throws Exception {
        String appClass = ai.className != null && !ai.className.isEmpty()
                ? ai.className : "android.app.Application";
        Application app = (Application) HiddenApi.call(instr, null, "newApplication",
                new Class<?>[]{ClassLoader.class, String.class, Context.class},
                cl, appClass, appContext);
        try {
            HiddenApi.call(appContext, null, "setOuterContext",
                    new Class<?>[]{Context.class}, app);
        } catch (Throwable ignored) {
        }
        HiddenApi.setField(lp, "mApplication", app);
        // addApplication 仍存在但被 blocked 隐藏名单拦截，这里直接维护 mAllApplications
        Object all = HiddenApi.getField(at, "mAllApplications");
        if (all instanceof java.util.List) {
            //noinspection unchecked
            ((java.util.List<Object>) all).add(app);
        }
        return app;
    }

    static ApplicationInfo buildApplicationInfo(Context hostCtx, PackageInfo pi,
                                                        String apkPath, String[] splits) {
        ApplicationInfo src = pi.applicationInfo;
        ApplicationInfo ai = new ApplicationInfo(src);
        ai.packageName = pi.packageName;
        // sourceDir 仅作为不可变快照的稳定标签，装载全程不再按它打开。
        ai.sourceDir = apkPath;
        ai.publicSourceDir = apkPath;
        // 客体数据目录放在宿主私有目录下，按包名隔离；CE 与 DE 必须分开，
        // 否则 ContextImpl.createAppContext() 会把默认上下文误判为 device-protected storage
        // （导致 AndroidX WorkManager 报 Cannot initialize WorkManager in direct boot mode）。
        File ceDir = new File(hostCtx.getDataDir(), "guests/" + pi.packageName);
        if (!ceDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            ceDir.mkdirs();
        }
        File deBase = hostCtx.createDeviceProtectedStorageContext().getDataDir();
        File deDir = new File(deBase, "guests/" + pi.packageName);
        if (!deDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            deDir.mkdirs();
        }
        String dataDir = ceDir.getAbsolutePath();
        ai.dataDir = dataDir;
        try {
            HiddenApi.setField(ai, "credentialProtectedDataDir", dataDir);
        } catch (Throwable t) {
            log("GUEST_LOAD set credentialProtectedDataDir warn: " + t);
        }
        ai.deviceProtectedDataDir = deDir.getAbsolutePath();
        ai.nativeLibraryDir = dataDir + "/lib";
        // 客体与宿主同 UID：LoadedApk 走同 UID 分支，资源用 FD 构造的 Resources
        ai.uid = Process.myUid();
        // 让 getCustomApplicationClassNameForProcess 命中客体 Application
        ai.processName = pi.packageName;
        ai.splitSourceDirs = splits;
        ai.splitPublicSourceDirs = splits;
        return ai;
    }

    private static String writeProcCmdline(File dataDir, int slot, String processName) {
        java.nio.file.Path tmp = null;
        try {
            File target = new File(dataDir, ".proc_cmdline.p" + slot);
            tmp = java.nio.file.Files.createTempFile(dataDir.toPath(), ".proc_cmdline.", ".tmp");
            java.nio.file.Files.write(tmp, (processName + "\0")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            android.system.Os.rename(tmp.toString(), target.getAbsolutePath());
            return target.getAbsolutePath();
        } catch (Exception e) {
            Log.w(TAG, "GUEST_LOAD proc cmdline not redirected", e);
            return null;
        } finally {
            if (tmp != null) {
                try {
                    java.nio.file.Files.deleteIfExists(tmp);
                } catch (java.io.IOException ignored) {
                }
            }
        }
    }

    /** API 28+ 多进程 WebView 必须隔离数据目录，且要在 WebView 首次初始化前调用。 */
    private static void isolateWebView(String pkg, String process) {
        try {
            String suffix = webViewSuffix(pkg, process);
            android.webkit.WebView.setDataDirectorySuffix(suffix);
            log("GUEST_LOAD webview suffix=" + suffix);
        } catch (Throwable t) {
            DiagRecorder.step(DiagStage.APP_CREATE, "WEBVIEW_SUFFIX", DiagRecorder.describe(t), false);
            log("GUEST_LOAD webview suffix failed: " + t);
        }
    }

    private static String webViewSuffix(String pkg, String process)
            throws java.security.NoSuchAlgorithmException {
        String guestProcess = process == null || process.isEmpty() ? pkg : process;
        // Match the registry's (package, process) identity, not the recyclable slot. Do not
        // claim legacy profiles: a truncated 32-bit hash cannot prove who owns their cookies.
        byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(
                (pkg + "\0" + guestProcess).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return "slot" + new java.math.BigInteger(1, digest).toString();
    }

    static int installProviders(Object at, Application app, ApplicationInfo ai, PackageInfo pi,
                                GuestRuntime rt, String pkg) throws Exception {
        ProviderInfo[] providers = pi.providers;
        if (providers == null || providers.length == 0) {
            return 0;
        }
        List<ProviderInfo> ordered = new ArrayList<>();
        for (ProviderInfo p : providers) {
            // ActivityThread caches all aliases together. A guest must never shadow a control provider.
            if (p.authority != null && java.util.Arrays.stream(p.authority.split(";"))
                    .noneMatch(a -> GuestRuntime.isHostAuthority(rt.hostPkg, a))) {
                ordered.add(p);
            }
        }
        // Android 语义：同进程内 initOrder 大的先初始化
        ordered.sort(Comparator.comparingInt(p -> -p.initOrder));

        Context ctx = app.getBaseContext();
        ClassLoader cl = app.getClassLoader();
        StringBuilder order = new StringBuilder();
        for (ProviderInfo info : ordered) {
            if (order.length() > 0) {
                order.append(',');
            }
            order.append(info.name);
        }
        log("GUEST_PROVIDER_ORDER=" + order);

        int n = 0;
        for (ProviderInfo info : ordered) {
            if (!rt.components.enabled(info.name)) {
                log("GUEST_PROVIDER_SKIP_DISABLED " + info.name);
                continue;
            }
            String raw = info.processName;
            String resolved = raw == null || raw.isEmpty() ? pkg
                    : (raw.startsWith(":") ? pkg + raw : raw);
            if (ai.processName != null && !ai.processName.equals(resolved)) {
                log("GUEST_PROVIDER_SKIP " + info.name + " process=" + resolved
                        + " current=" + ai.processName);
                continue;
            }
            ProviderInfo norm = new ProviderInfo(info);
            norm.applicationInfo = ai;
            ContentProvider provider;
            try {
                Class<?> c = Class.forName(norm.name, false, cl);
                if (GuestRuntime.isHostProviderClass(c)) continue;
                provider = c.asSubclass(ContentProvider.class).newInstance();
                provider.attachInfo(ctx, norm);
            } catch (SecurityException denied) {
                throw denied;
            } catch (Exception | NoClassDefFoundError unavailable) {
                // Publish aliases only after attachInfo/onCreate succeeds.
                Log.w(TAG, "GUEST_PROVIDER_INIT_FAIL " + norm.name, unavailable);
                continue;
            }
            for (String a : norm.authority.split(";")) {
                rt.putProvider(a, provider);
            }
            registerLocalProviderInActivityThread(at, ctx, provider, norm);
            log("GUEST_PROVIDER_INSTALLED " + norm.name + " authority=" + norm.authority);
            n++;
        }
        return n;
    }

    /**
     * 将已初始化的客体本地 ContentProvider 同步登记进 ActivityThread.mProviderMap：
     * 这样在绕过 IActivityManager.getContentProvider 的厂商 ROM（如 ColorOS OplusActivityThreadExtImpl）
     * 上，acquireProvider() 直接在进程内命中 mProviderMap，不再触发跨 UID 权限拒绝。
     */
    private static void registerLocalProviderInActivityThread(
            Object at, Context ctx, ContentProvider provider, ProviderInfo norm) {
        if (at == null || provider == null || norm == null || norm.authority == null) {
            return;
        }
        try {
            Object iProvider = HiddenApi.call(provider, null, "getIContentProvider", new Class<?>[0]);
            if (iProvider == null) return;
            Class<?> holderCls = Class.forName("android.app.ContentProviderHolder");
            Object holder = holderCls.getConstructor(ProviderInfo.class).newInstance(norm);
            HiddenApi.setField(holder, "provider", iProvider);
            try {
                HiddenApi.setField(holder, "noReleaseNeeded", true);
            } catch (NoSuchFieldException absent) {
                try {
                    HiddenApi.setField(holder, "mNoReleaseNeeded", true);
                } catch (NoSuchFieldException ignored) {
                    // This framework has no holder flag. installProvider still receives
                    // noReleaseNeeded=true below for the in-process transport.
                }
            }
            HiddenApi.call(at, null, "installProvider",
                    new Class<?>[]{Context.class, holderCls, ProviderInfo.class,
                            boolean.class, boolean.class, boolean.class},
                    ctx, holder, norm, false, true, true);
            for (String a : norm.authority.split(";")) {
                String trimmed = a.trim();
                if (!trimmed.isEmpty()) log("GUEST_CP_LOCAL " + trimmed);
            }
        } catch (Throwable t) {
            Log.w(TAG, "GUEST_PROVIDER_MAP_REG_FAIL authority=" + norm.authority, t);
        }
    }

    private static void log(String msg) {
        Log.i(TAG, msg);
    }
}
