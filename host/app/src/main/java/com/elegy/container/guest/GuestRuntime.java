package com.elegy.container.guest;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ExecutionException;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;

import android.app.Application;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Log;

import com.elegy.container.ContainerApp;
import com.elegy.container.ui.SpaceAppStore;
import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.core.ActivityStubPool;
import com.elegy.container.core.VirtualConfiguration;
import com.elegy.container.manifest.BinaryManifest;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 槽位进程内的客体运行时状态（一个进程只承载一个客体）。
 */
public final class GuestRuntime {

    private static final String TAG = "Container";
    private static volatile GuestRuntime sInstance;

    public final String pkg;
    public final String hostPkg;
    public final String apk;
    public final ApplicationInfo ai;
    public final PackageInfo pi;
    public final Object loadedApk;
    public final ClassLoader cl;
    public volatile Application app;
    volatile GuestIdentityBridge.Snapshot identity;
    public final Context appContext;
    public volatile String topActivityClass;
    public final int slot;
    public final int generation;
    final int userId;
    public final GuestComponentSettings components;
    public final com.elegy.container.manifest.BinaryManifest.Manifest manifest;
    /** 本次实际装载的 base+有序 splits 的 SHA-256；由 BaseStubProvider 写入。 */
    public volatile String contentDigest;
    /** Registry-minted proof for cold activity recovery only, not a slot credential. */
    public volatile String restartProof;
    // Already checked against the read-only FDs. Used only for Activity routing during
    // Application.onCreate; it does not publish a READY runtime or replace contentDigest.
    private final String initialActivityDigest;
    /**
     * 仅宿主自检进程（:locprobe）使用：配置只来自本进程 seed，
     * 不向 :hs 台账拉取/回写，避免无槽位绑定的调试进程被误判为客体。
     */
    public volatile boolean localProfileOnly;
    /** 本运行时专属的发送者身份令牌；只用于同进程内本地广播的可信来源校验。 */
    public final String senderToken = java.util.UUID.randomUUID().toString();
    /** Capability for the private system-delivered PI, separate from the local sender token. */
    public final String pendingBroadcastToken = java.util.UUID.randomUUID().toString();

    private final Map<String, Intent> mPendingIntents =
            new java.util.LinkedHashMap<String, Intent>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, Intent> eldest) {
                    return size() > 1024;
                }
            };
    // Built before proxy installation. A declaration reserves the alias even while its
    // local provider is starting or its remote slot has not yet been acquired.
    private final Map<String, ProviderInfo> providerDeclarations = new HashMap<>();
    private final Map<String, android.content.ContentProvider> mProviders = new HashMap<>();
    private final AtomicInteger mSeq = new AtomicInteger();

    public GuestRuntime(String hostPkg, String apk, int slot, int generation,
                        ApplicationInfo ai, PackageInfo pi,
                        Object loadedApk, ClassLoader cl, Application app, Context appContext,
                        com.elegy.container.manifest.BinaryManifest.Manifest manifest) {
        this(hostPkg, apk, slot, generation, ai, pi, loadedApk, cl, app, appContext, manifest, null, null);
    }

    GuestRuntime(String hostPkg, String apk, int slot, int generation,
                 ApplicationInfo ai, PackageInfo pi,
                 Object loadedApk, ClassLoader cl, Application app, Context appContext,
                 BinaryManifest.Manifest manifest, String initialActivityDigest,
                 GuestIdentityBridge.Snapshot identity) {
        this.hostPkg = hostPkg;
        this.pkg = ai.packageName;
        this.apk = apk;
        this.slot = slot;
        this.generation = generation;
        this.ai = ai;
        this.pi = pi;
        if (pi != null && pi.providers != null) {
            for (ProviderInfo info : pi.providers) {
                if (info.authority == null) continue;
                for (String authority : info.authority.split(";")) {
                    providerDeclarations.putIfAbsent(authority, info);
                }
            }
        }
        this.loadedApk = loadedApk;
        this.cl = cl;
        this.initialActivityDigest = initialActivityDigest;
        this.identity = identity;
        this.app = app;
        this.appContext = appContext;
        this.manifest = manifest;
        int id = -1;
        try {
            id = (Integer) HiddenApi.callStatic(
                    "android.os.UserHandle", "myUserId", new Class<?>[0]);
        } catch (Exception e) {
            Log.w(TAG, "Unable to resolve slot user", e);
        }
        userId = id;
        components = new GuestComponentSettings(this);
    }

    public boolean isCurrentUser(int user) {
        return user >= 0 && user == userId;
    }

    /** A hotpatch may replace the loader on this LoadedApk, but must still delegate to its guest. */
    public ClassLoader effectiveClassLoader() {
        if (loadedApk != null && cl != null) {
            try {
                Object current = HiddenApi.getField(loadedApk, "mClassLoader");
                if (current instanceof ClassLoader candidate) {
                    for (ClassLoader parent = candidate; parent != null; parent = parent.getParent()) {
                        // A BaseDexClassLoader alone does not establish guest ownership.
                        if (parent == cl) return candidate;
                    }
                }
            } catch (Exception | LinkageError ignored) {
                // A missing, inaccessible or unusable replacement does not change the baseline.
            }
        }
        return cl;
    }

    /** Rewrites only the caller package, retaining token, PID, permissions and delegation. */
    public AttributionSource callerAttribution(AttributionSource source) {
        if (source == null || source.getUid() != android.os.Process.myUid()
                || !pkg.equals(source.getPackageName())) {
            return source;
        }
        // Android 16's public copy builder preserves the whole source, without hidden members
        // that can be absent on vendor builds. Keep the wire copy on older frameworks, where
        // the public helper does not consistently preserve a non-default token.
        if (android.os.Build.VERSION.SDK_INT < 36) {
            try {
                Parcelable state = attributionState(source);
                Object copy = copyAttributionState(state);
                HiddenApi.setField(copy, "packageName", hostPkg);
                return AttributionSource.class.getConstructor(state.getClass()).newInstance(copy);
            } catch (Exception | LinkageError ignored) {
                // Hidden state may be inaccessible on an OEM build.
            }
        }
        return new AttributionSource.Builder(source).setPackageName(hostPkg).build();
    }

    public static Parcelable attributionState(AttributionSource source) throws Exception {
        try {
            return (Parcelable) HiddenApi.call(source, null, "asState", new Class<?>[0]);
        } catch (NoSuchMethodException | IllegalAccessException | LinkageError ignored) {
            return (Parcelable) HiddenApi.getField(source, "mAttributionSourceState");
        }
    }

    public static Object copyAttributionState(Parcelable state) throws Exception {
        Parcelable.Creator<?> creator = (Parcelable.Creator<?>) state.getClass().getField("CREATOR").get(null);
        Parcel parcel = Parcel.obtain();
        try {
            state.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            return creator.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
    }

    static void set(GuestRuntime rt) {
        if (sInstance != rt) PolicyRouter.reset();
        sInstance = rt;
    }

    public static GuestRuntime get() {
        return sInstance;
    }

    // ------------------------------------------------------------ Intent 暂存

    public String stash(Intent real) {
        String token = "c" + mSeq.incrementAndGet();
        synchronized (mPendingIntents) {
            mPendingIntents.put(token, new Intent(real));
        }
        return token;
    }

    public Intent take(String token) {
        if (token == null) {
            return null;
        }
        synchronized (mPendingIntents) {
            return mPendingIntents.remove(token);
        }
    }

    public void drop(String token) {
        if (token != null) {
            synchronized (mPendingIntents) {
                mPendingIntents.remove(token);
            }
        }
    }

    /** A private PI may outlive its slot. Never deliver it into a replacement process. */
    public boolean isPendingIntentTarget(Intent intent) {
        String digest = intent.getStringExtra("_c_pi_digest");
        return intent.getIntExtra("_c_pi_gen", -1) == generation && generation > 0
                && intent.getIntExtra("_c_pi_pid", -1) == android.os.Process.myPid()
                && (digest == null || digest.equals(contentDigest));
    }

    // ------------------------------------------------------------ 组件映射

    /** 组件在清单里的原始进程名（已解析成完整进程名），用于判断跨进程。 */
    public String rawProcess(ComponentName cn) {
        if (cn == null || !pkg.equals(cn.getPackageName()) || pi.activities == null) {
            return null;
        }
        for (ActivityInfo info : pi.activities) {
            if (info.name.equals(cn.getClassName())) {
                String p = info.processName;
                if (p == null) {
                    return pkg;
                }
                if (p.startsWith(":")) {
                    return pkg + p;
                }
                return p;
            }
        }
        return null;
    }

    // One map per runtime (package + generation). The PID and digest travel on every stub.
    private final ConcurrentMap<String, ReadyProcess> readyProcesses =
            new ConcurrentHashMap<>();
    private final ConcurrentMap<String, FutureTask<Bundle>> loadingProcesses =
            new ConcurrentHashMap<>();

    private final class ReadyProcess implements IBinder.DeathRecipient {
        final String process;
        final Bundle receipt;
        final IBinder target;
        final IBinder registry;
        volatile boolean retired;

        ReadyProcess(String process, Bundle receipt, IBinder target, IBinder registry) {
            this.process = process;
            this.receipt = new Bundle(receipt);
            this.target = target;
            this.registry = registry;
        }

        synchronized void publish() {
            try {
                target.linkToDeath(this, 0);
                registry.linkToDeath(this, 0);
                if (target.isBinderAlive() && registry.isBinderAlive()) {
                    // The client-side single flight publishes at most one entry per key.
                    ReadyProcess previous = readyProcesses.put(process, this);
                    if (previous != null) previous.binderDied();
                    return;
                }
            } catch (RemoteException ignored) {
                // Died between the READY receipt and registration.
            }
            binderDied();
        }

        @Override public synchronized void binderDied() {
            if (retired) return;
            retired = true;
            readyProcesses.remove(process, this);
            unlink(target);
            unlink(registry);
        }

        private void unlink(IBinder binder) {
            try { binder.unlinkToDeath(this, 0); }
            catch (java.util.NoSuchElementException ignored) { /* Link was never established. */ }
        }
    }

    public Bundle cachedProcessInfo(String process) {
        ReadyProcess ready = readyProcesses.get(process);
        if (ready == null) return null;
        if (!ready.retired && ready.target.isBinderAlive() && ready.registry.isBinderAlive()
                && ready.receipt.getString("contentDigest").equals(contentDigest)) return new Bundle(ready.receipt);
        ready.binderDied();
        return null;
    }

    /** 向 :hs 申请（必要时装载）目标进程的槽位，返回完整绑定回执；失败返回 null。 */
    public android.os.Bundle ensureProcessInfo(String process) {
        Bundle ready = cachedProcessInfo(process);
        if (ready != null) return ready;
        FutureTask<Bundle> mine = new FutureTask<>(() -> {
            Bundle cached = cachedProcessInfo(process);
            return cached != null ? cached : requestProcessInfo(process);
        });
        FutureTask<Bundle> flight = loadingProcesses.putIfAbsent(process, mine);
        if (flight == null) flight = mine;
        try {
            if (flight == mine) mine.run();
            Bundle result = flight.get();
            return result == null ? null : new Bundle(result);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            Log.e(TAG, "REMOTE_ENSURE error", e.getCause());
            return null;
        } finally {
            if (flight == mine) loadingProcesses.remove(process, mine);
        }
    }

    private Bundle requestProcessInfo(String process) {
        try {
            Bundle in = processRequest(process);
            Bundle out = RegistryProvider.callFromSlot(appContext,
                    RegistryProvider.M_ENSURE_GUEST_PROCESS, null, in);
            if (out != null && out.getBoolean("ok")) {
                Log.i(TAG, "REMOTE_ENSURE pkg=" + pkg + " process=" + process
                        + " slot=" + out.getInt("slot") + " gen="
                        + out.getInt("generation") + " pid=" + out.getInt("pid"));
                android.os.IBinder live = out.getBinder("targetLiveness");
                android.os.IBinder registry = out.getBinder("registryLiveness");
                if (live != null && live.isBinderAlive() && registry != null && registry.isBinderAlive()
                        && process.equals(out.getString("process")) && contentDigest != null
                        && contentDigest.equals(out.getString("contentDigest"))
                        && out.getInt("slot", -1) >= 0 && out.getInt("generation") > 0
                        && out.getInt("pid") > 0) {
                    new ReadyProcess(process, out, live, registry).publish();
                }
                return out;
            }
            Log.w(TAG, "REMOTE_ENSURE failed: " + out);
        } catch (Throwable t) {
            Log.e(TAG, "REMOTE_ENSURE error", t);
        }
        return null;
    }

    private final Set<String> knownCrossGuestPackages = ConcurrentHashMap.newKeySet();
    private final ThreadLocal<Boolean> crossGuestLookup = new ThreadLocal<>();

    public static Intent activityResolutionTarget(Intent intent) {
        return intent != null && intent.getComponent() == null && intent.getSelector() != null
                ? intent.getSelector() : intent;
    }

    private Bundle crossGuestRequest(Intent intent, String resolvedType, long flags) {
        Bundle request = new Bundle();
        if (intent != null) {
            Intent target = activityResolutionTarget(intent);
            // Only the filter goes to :hs. Guest extras and grants stay on the
            // original Activity launch, never in a registry transaction.
            Intent filter = new Intent(target.getAction());
            filter.setComponent(target.getComponent());
            filter.setPackage(target.getPackage());
            filter.setDataAndType(target.getData(), target.getType() != null ? target.getType() : resolvedType);
            if (target.getCategories() != null) {
                for (String category : target.getCategories()) filter.addCategory(category);
            }
            request.putParcelable("intent", filter);
        }
        request.putLong("flags", flags);
        return request;
    }

    private Bundle callCrossGuestRegistry(String method, String target, Bundle request) {
        if (get() != this || slot < 0 || slot >= RegistryProvider.SLOT_COUNT || generation <= 0
                || activityRoutingDigest() == null || Boolean.TRUE.equals(crossGuestLookup.get())) return null;
        crossGuestLookup.set(true);
        try {
            Bundle reply = RegistryProvider.callFromSlot(appContext, method, target, request);
            if (reply != null && reply.getBoolean("matched")) {
                String matchedPkg = reply.getString("pkg", target);
                Intent filter = request.getParcelable("intent");
                if (matchedPkg == null && filter != null) {
                    matchedPkg = filter.getComponent() == null ? filter.getPackage()
                            : filter.getComponent().getPackageName();
                }
                if (matchedPkg != null) knownCrossGuestPackages.add(matchedPkg);
                List<ResolveInfo> matches = reply.getParcelableArrayList("activities");
                if (matches != null) {
                    for (ResolveInfo match : matches) {
                        knownCrossGuestPackages.add(match.activityInfo.packageName);
                    }
                }
            } else if (target != null && reply != null && reply.getBoolean("ok")
                    && (request.getLong("flags") & android.content.pm.PackageManager.MATCH_SYSTEM_ONLY) == 0) {
                knownCrossGuestPackages.remove(target);
            }
            return reply;
        } catch (SecurityException denied) {
            Bundle failure = new Bundle();
            failure.putBoolean("ok", false);
            failure.putString("error", "SecurityException");
            return failure;
        } catch (RemoteException | RuntimeException ignored) {
            return null;
        } finally {
            crossGuestLookup.remove();
        }
    }

    public Bundle resolveCrossGuestActivity(Intent intent, String resolvedType) {
        return callCrossGuestRegistry(RegistryProvider.M_RESOLVE_CROSS_GUEST_ACTIVITY, null,
                crossGuestRequest(intent, resolvedType, 0));
    }

    public Bundle queryCrossGuestPackage(String targetPkg, long flags) {
        return callCrossGuestRegistry(RegistryProvider.M_QUERY_CROSS_GUEST_PACKAGE, targetPkg,
                crossGuestRequest(null, null, flags));
    }

    /** Used only when the activity lookup failed before identifying its target. */
    @SuppressWarnings("deprecation")
    public boolean isKnownVirtualGuest(String targetPkg) {
        if (targetPkg == null) return false;
        if (knownCrossGuestPackages.contains(targetPkg)) return true;
        Bundle reply = queryCrossGuestPackage(targetPkg, 0);
        if (reply != null && reply.getBoolean("ok")) return reply.getBoolean("matched");
        Context host = ContainerApp.get();
        if (host == null) return false;
        // Registrations are written by the host UI in another process.
        Context registrations = new ContextWrapper(host) {
            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                return super.getSharedPreferences(name, mode | Context.MODE_MULTI_PROCESS);
            }
        };
        for (SpaceAppStore.SpaceApp app : SpaceAppStore.loadAll(registrations)) {
            if (targetPkg.equals(app.pkg)) return true;
        }
        return false;
    }

    public Bundle queryCrossGuestActivities(Intent intent, String resolvedType, long flags) {
        return callCrossGuestRegistry(RegistryProvider.M_QUERY_CROSS_GUEST_PACKAGE, null,
                crossGuestRequest(intent, resolvedType, flags));
    }

    /** 向 :hs 申请（必要时装载）目标进程的槽位，返回 slot；失败返回 -1。 */
    public int ensureProcess(String process) {
        android.os.Bundle out = ensureProcessInfo(process);
        return out != null && out.getBoolean("ok") ? out.getInt("slot", -1) : -1;
    }

    public ActivityInfo findActivity(ComponentName cn) {
        if (cn == null || !pkg.equals(cn.getPackageName()) || pi.activities == null) {
            return null;
        }
        for (ActivityInfo info : pi.activities) {
            if (info.name.equals(cn.getClassName()) && components.enabled(info.name)) {
                return copyForGuest(info);
            }
        }
        return null;
    }

    public ActivityInfo launcherActivity() {
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "RESOLVE", pkg, true);
        ActivityInfo info = resolveLauncherActivity();
        DiagRecorder.step(DiagStage.ACTIVITY_LAUNCH, "RESOLVE", info == null ? "无可启动界面" : info.name,
                info != null);
        return info;
    }

    private ActivityInfo resolveLauncherActivity() {
        if (pi.activities == null || pi.activities.length == 0) {
            return null;
        }
        if (manifest != null && manifest.components != null) {
            for (com.elegy.container.manifest.BinaryManifest.Component c : manifest.components) {
                if (!"activity".equals(c.type) && !"activity-alias".equals(c.type)) {
                    continue;
                }
                boolean hasMain = false;
                boolean hasLauncher = false;
                for (com.elegy.container.manifest.BinaryManifest.Filter f : c.filters) {
                    if (f.actions.contains("android.intent.action.MAIN")
                            && f.categories.contains("android.intent.category.LAUNCHER")) {
                        hasMain = true;
                        hasLauncher = true;
                        break;
                    }
                }
                if (hasMain && hasLauncher && components.enabled(c.name)) {
                    String target = (c.targetActivity != null && !c.targetActivity.isEmpty())
                            ? c.targetActivity : c.name;
                    if (target != null && target.startsWith(".")) {
                        target = pkg + target;
                    }
                    if (target != null) {
                        ActivityInfo resolved = findActivity(new ComponentName(pkg, target));
                        if (resolved != null) {
                            return resolved;
                        }
                    }
                }
            }
        }
        for (ActivityInfo info : pi.activities) {
            if (components.enabled(info.name)) return copyForGuest(info);
        }
        return null;
    }

    private ActivityInfo copyForGuest(ActivityInfo src) {
        ActivityInfo info = new ActivityInfo(src);
        info.packageName = pkg;
        info.applicationInfo = ai;
        info.processName = ai.processName;
        return info;
    }

    public record ConfigReceipt(long version, String model) {}

    static boolean configFlag(String key) {
        GuestRuntime runtime = get();
        GuestIdentityBridge.Snapshot current = runtime == null ? null : runtime.identity;
        return current != null && current.config.flag(key);
    }

    /** Slot-local serialization. Never call :hs or wait on the guest main looper here. */
    public synchronized ConfigReceipt applyConfiguration(VirtualConfiguration config) {
        if (config.version() < identity.config.version()) return null;
        String model = config.model();
        if (config.version() > identity.config.version()) {
            identity = GuestIdentityBridge.updateConfiguration(identity, model, config);
        }
        return new ConfigReceipt(identity.config.version(),
                GuestIdentityBridge.readAppliedModel(identity, model));
    }

    public String activityRoutingDigest() {
        String committed = contentDigest;
        return committed != null ? committed : initialActivityDigest;
    }

    public String stubClassForSlot(ActivityInfo info, int targetSlot, String process,
                                   int targetGen, int targetPid, String targetDigest) {
        String mode;
        switch (info.launchMode) {
            case ActivityInfo.LAUNCH_SINGLE_TOP:
                // 首次启动或栈顶已经是同一个客体 Activity 时用 SingleTop 壳触发 onNewIntent；
                // 不同 singleTop Activity 之间跳转（如 LaunchSplashActivity -> LoginWxAuthActivity）
                // 必须走 Standard 壳，避免被系统误吞为旧页面的 onNewIntent。
                mode = (topActivityClass == null || topActivityClass.equals(info.name))
                        ? "SingleTop" : "Standard";
                break;
            case ActivityInfo.LAUNCH_SINGLE_TASK:
                mode = singleTaskStubSuffix(info, targetSlot, process, targetGen, targetPid, targetDigest);
                if (mode == null) return null;
                break;
            case ActivityInfo.LAUNCH_SINGLE_INSTANCE:
                mode = "SingleInstance";
                break;
            default:
                mode = "Standard";
                break;
        }
        return ActivityStubPool.slotPrefix(hostPkg, targetSlot) + mode;
    }

    private String singleTaskStubSuffix(ActivityInfo info, int targetSlot, String process,
                                        int targetGen, int targetPid, String targetDigest) {
        if (targetSlot < 0 || targetSlot >= RegistryProvider.SLOT_COUNT || targetGen <= 0
                || targetPid <= 0 || targetDigest == null) return null;
        Bundle in = processRequest(process);
        in.putString("cls", info.name);
        in.putInt("slot", targetSlot);
        in.putInt("generation", targetGen);
        in.putInt("pid", targetPid);
        in.putString("contentDigest", targetDigest);
        try {
            Bundle out = RegistryProvider.callFromSlot(appContext, RegistryProvider.M_ACTIVITY_STUB, null, in);
            if (out != null && out.getBoolean("ok")) {
                return ActivityStubPool.singleTaskSuffix(out.getInt("singleTaskIndex", -1));
            }
        } catch (Exception e) {
            Log.w(TAG, "ACTIVITY_STUB_ROUTE_UNAVAILABLE");
        }
        return null;
    }

    public void putProvider(String authority, android.content.ContentProvider provider) {
        if (authority != null && provider != null && !isHostAuthority(hostPkg, authority)
                && !isHostProviderClass(provider.getClass())) {
            synchronized (mProviders) {
                mProviders.put(authority, provider);
            }
        }
    }

    public android.content.ContentProvider providerFor(String authority) {
        synchronized (mProviders) {
            return mProviders.get(authority);
        }
    }

    private Bundle processRequest(String process) {
        Bundle in = new Bundle();
        in.putString("pkg", pkg);
        in.putString("process", process);
        in.putInt("callerSlot", slot);
        in.putInt("callerGeneration", generation);
        return in;
    }

    static boolean isHostProviderClass(Class<?> type) {
        return RegistryProvider.class.isAssignableFrom(type)
                || com.elegy.container.stub.BaseStubProvider.class.isAssignableFrom(type)
                || com.elegy.container.debug.DiagGateProvider.class.isAssignableFrom(type)
                || com.elegy.container.provider.GuestFileProvider.class.isAssignableFrom(type)
                || com.elegy.container.update.UpdateFileProvider.class.isAssignableFrom(type);
    }

    public static boolean isHostAuthority(String host, String authority) {
        if (authority == null) return false;
        if (RegistryProvider.AUTHORITY.equals(authority) || (host + ".diag").equals(authority)
                || (host + ".guestfile").equals(authority) || (host + ".update.fileprovider").equals(authority)) return true;
        String prefix = host + ".slot.p";
        if (!authority.startsWith(prefix)) return false;
        for (int slot = 0; slot < RegistryProvider.SLOT_COUNT; slot++) {
            if ((prefix + slot).equals(authority)) return true;
        }
        return false;
    }

    public BinaryManifest.Component manifestProvider(String authority) {
        if (authority == null || manifest == null || !pkg.equals(manifest.packageName)) return null;
        for (BinaryManifest.Component c : manifest.components) {
            if ("provider".equals(c.type) && c.authorities != null
                    && java.util.Arrays.asList(c.authorities.split(";")).contains(authority)) return c;
        }
        return null;
    }

    /** Cross-process resolution requires agreement between the pinned AXML and package metadata. */
    public ProviderInfo declaredProvider(String authority) {
        if (authority == null || manifest == null || !pkg.equals(manifest.packageName)
                || isHostAuthority(hostPkg, authority)) return null;
        ProviderInfo info = providerInfoFor(authority);
        if (info == null || !pkg.equals(info.packageName) || !components.enabled(info.name)) return null;
        BinaryManifest.Component provider = manifest.find("provider", info.name);
        if (provider == null || (!provider.authoritiesReference && provider != manifestProvider(authority))) {
            return null;
        }
        for (String alias : info.authority.split(";")) {
            if (isHostAuthority(hostPkg, alias)) return null;
        }
        String parsed = info.processName;
        if (parsed == null || parsed.isEmpty()) parsed = pkg;
        if (parsed.startsWith(":")) parsed = pkg + parsed;
        String process = provider.process;
        boolean inheritsProcess = !provider.processReference && (process == null || process.isEmpty());
        if (inheritsProcess) process = manifest.process;
        // The raw AXML preserves references but cannot resolve resources. In that case
        // only the platform's ProviderInfo parsed from the same verified FD supplies the value.
        if (!provider.processReference && !(inheritsProcess && manifest.processReference)) {
            if (process == null || process.isEmpty()) process = pkg;
            if (process.startsWith(":")) process = pkg + process;
            if (!process.equals(parsed)) return null;
        }
        ProviderInfo normalized = new ProviderInfo(info);
        normalized.applicationInfo = new ApplicationInfo(ai);
        normalized.applicationInfo.processName = parsed;
        normalized.processName = parsed;
        // ActivityThread indexes every alias on the holder. Authorize one alias per acquisition.
        normalized.authority = authority;
        return normalized;
    }

    public Bundle acquireRemoteProvider(ProviderInfo info) throws RemoteException {
        // The registry must observe the dependency before either process can block on a load.
        Bundle request = processRequest(info.processName);
        return RegistryProvider.callFromSlot(appContext,
                RegistryProvider.M_ACQUIRE_GUEST_PROVIDER, info.authority, request);
    }

    public ProviderInfo providerInfoFor(String authority) {
        return providerDeclarations.get(authority);
    }

    public static void log(String msg) {
        Log.i(TAG, msg);
    }
}
