package com.elegy.container.proxy;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Bundle;
import android.os.Process;
import android.os.RemoteException;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.manifest.BinaryManifest;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;

final class PackageManagerProxy implements InvocationHandler {

    private static final String TAG = "Container";
    private static final int SIGNING_FLAGS = PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES;
    private static final Object UNHANDLED = new Object();

    private final GuestRuntime mRt;
    private final Object mBase;
    private final BinaryManifest.Manifest mMf;

    PackageManagerProxy(GuestRuntime rt, Object base, BinaryManifest.Manifest mf) {
        mRt = rt;
        mBase = base;
        mMf = mf;
    }

    static void installPackageManager(GuestRuntime rt) throws Exception {
        Object base = HiddenApi.callStatic("android.app.ActivityThread",
                "getPackageManager", new Class<?>[0]);
        // P0-03：直接复用 GuestLoader 从固定 FD 解析并保存在 GuestRuntime 里的清单，
        // 绝不再按 rt.apk 路径重开 ZIP 解析组件（路径只作为不可变快照标签）。
        BinaryManifest.Manifest mf = rt.manifest;
        if (mf != null) {
            GuestRuntime.log("PROXY_PM manifest components=" + mf.components.size()
                    + " pkg=" + mf.packageName + " source=fixed-fd");
        } else {
            GuestRuntime.log("PROXY_PM manifest unavailable (fixed FD parse failed)");
        }
        Object proxy = ProxySupport.newProxy("android.content.pm.IPackageManager",
                new PackageManagerProxy(rt, base, mf));
        HiddenApi.setStaticField("android.app.ActivityThread", "sPackageManager", proxy);
        // Guest-only changes do not bump the system PM cache generation in peer slots.
        for (String method : new String[]{"disablePackageInfoCache", "disableApplicationInfoCache"}) {
            try {
                HiddenApi.callStatic("android.content.pm.PackageManager", method, new Class<?>[0]);
            } catch (NoSuchMethodException ignored) {
                // Older builds without this per-process cache.
            }
        }
        GuestRuntime.log("PROXY_PM installed");
    }

    private List<?> query(Intent intent, boolean service, boolean receiver,
                          boolean provider, boolean includeDisabled) {
        if (intent == null || mMf == null) {
            return null;
        }
        String type = service ? "service" : receiver ? "receiver"
                : provider ? "provider" : "activity";
        java.util.ArrayList<Object> out = new java.util.ArrayList<>();
        ComponentName cn = intent.getComponent();
        if (cn != null && !mRt.pkg.equals(cn.getPackageName())) {
            return out;
        }
        String targetPkg = intent.getPackage();
        if (targetPkg != null && !mRt.pkg.equals(targetPkg)) {
            return out;
        }
        if (cn != null && mRt.pkg.equals(cn.getPackageName())) {
            BinaryManifest.Component c =
                    mMf.find(type, cn.getClassName());
            if (c != null && (includeDisabled || mRt.components.enabled(c.name))) {
                Object info = toResolveInfo(c, service, receiver, provider);
                if (info != null) out.add(info);
            }
            return out;
        }
        for (BinaryManifest.Component c : mMf.ofType(type)) {
            for (BinaryManifest.Filter f : c.filters) {
                if (BinaryManifest.matches(f, intent)) {
                    if (!includeDisabled && !mRt.components.enabled(c.name)) break;
                    Object info = toResolveInfo(c, service, receiver, provider);
                    if (info != null) out.add(info);
                    break;
                }
            }
        }
        return out;
    }

    private static <T extends android.content.pm.ComponentInfo> T find(T[] components, String name) {
        if (components != null) {
            for (T component : components) {
                if (name.equals(component.name)) return component;
            }
        }
        return null;
    }

    private android.content.pm.ComponentInfo guestInfo(String method, ComponentName cn) {
        String name = cn.getClassName();
        android.content.pm.ComponentInfo copy;
        switch (method) {
            case "getProviderInfo":
                android.content.pm.ProviderInfo provider = find(mRt.pi.providers, name);
                if (provider == null) return null;
                copy = new android.content.pm.ProviderInfo(provider);
                break;
            case "getServiceInfo":
                android.content.pm.ServiceInfo service = find(mRt.pi.services, name);
                if (service == null) return null;
                copy = new android.content.pm.ServiceInfo(service);
                break;
            default:
                android.content.pm.ActivityInfo activity = find("getReceiverInfo".equals(method)
                        ? mRt.pi.receivers : mRt.pi.activities, name);
                if (activity == null) return null;
                copy = new android.content.pm.ActivityInfo(activity);
        }
        copy.applicationInfo = new android.content.pm.ApplicationInfo(mRt.ai);
        copy.packageName = mRt.pkg;
        return copy;
    }

    private <T extends android.content.pm.ComponentInfo> T[] visibleComponents(T[] values, long flags, int requested,
            java.util.Map<String, Integer> overrides) {
        if (values == null || (flags & requested) == 0) return null;
        boolean includeDisabled = (flags & PackageManager.MATCH_DISABLED_COMPONENTS) != 0;
        long directBoot = flags & (PackageManager.MATCH_DIRECT_BOOT_AWARE
                | PackageManager.MATCH_DIRECT_BOOT_UNAWARE);
        int count = 0;
        for (T value : values) {
            int state = overrides.getOrDefault(value.name, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT);
            if (!includeDisabled && !(mRt.ai.enabled && (state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                    || (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && value.enabled)))) continue;
            if (directBoot != 0 && (directBoot & (value.directBootAware
                    ? PackageManager.MATCH_DIRECT_BOOT_AWARE : PackageManager.MATCH_DIRECT_BOOT_UNAWARE)) == 0) continue;
            if ((flags & PackageManager.GET_META_DATA) == 0) {
                value.metaData = null;
                if (value.applicationInfo != null) value.applicationInfo.metaData = null;
            }
            if ((flags & PackageManager.GET_URI_PERMISSION_PATTERNS) == 0
                    && value instanceof android.content.pm.ProviderInfo provider) {
                provider.uriPermissionPatterns = null;
            }
            values[count++] = value;
        }
        return count == values.length ? values : java.util.Arrays.copyOf(values, count);
    }

    @SuppressWarnings("deprecation")
    private android.content.pm.PackageInfo packageInfo(long flags) {
        android.content.pm.PackageInfo copy = ProxySupport.copyParcelable(mRt.pi,
                android.content.pm.PackageInfo.CREATOR);
        if ((flags & PackageManager.GET_SIGNATURES) == 0) copy.signatures = null;
        if ((flags & PackageManager.GET_SIGNING_CERTIFICATES) == 0) copy.signingInfo = null;
        if ((flags & PackageManager.GET_META_DATA) == 0 && copy.applicationInfo != null) {
            copy.applicationInfo.metaData = null;
        }
        if ((flags & PackageManager.GET_PERMISSIONS) == 0) {
            copy.permissions = null;
            copy.requestedPermissions = null;
            copy.requestedPermissionsFlags = null;
        } else if (copy.requestedPermissions != null) {
            if (copy.requestedPermissionsFlags == null) {
                copy.requestedPermissionsFlags = new int[copy.requestedPermissions.length];
            }
            for (int i = 0; i < copy.requestedPermissions.length; i++) {
                // There is no guest install in Android's PM. Report actual UID grants,
                // restricted to permissions declared in this guest's verified manifest.
                int granted = android.content.pm.PackageInfo.REQUESTED_PERMISSION_GRANTED;
                copy.requestedPermissionsFlags[i] &= ~granted;
                boolean ok;
                if (LegacyStoragePermissions.isLegacy(copy.requestedPermissions[i])
                        && LegacyStoragePermissions.applies(mRt)) {
                    ok = LegacyStoragePermissions.granted(mRt.appContext,
                            copy.requestedPermissions[i]);
                } else {
                    ok = mRt.appContext.checkPermission(copy.requestedPermissions[i],
                            Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
                }
                if (ok) copy.requestedPermissionsFlags[i] |= granted;
            }
        }
        int lists = PackageManager.GET_ACTIVITIES | PackageManager.GET_RECEIVERS
                | PackageManager.GET_PROVIDERS | PackageManager.GET_SERVICES;
        java.util.Map<String, Integer> overrides = (flags & lists) != 0
                && (flags & PackageManager.MATCH_DISABLED_COMPONENTS) == 0
                ? mRt.components.snapshot() : java.util.Collections.emptyMap();
        copy.activities = visibleComponents(copy.activities, flags, PackageManager.GET_ACTIVITIES, overrides);
        copy.receivers = visibleComponents(copy.receivers, flags, PackageManager.GET_RECEIVERS, overrides);
        copy.providers = visibleComponents(copy.providers, flags, PackageManager.GET_PROVIDERS, overrides);
        copy.services = visibleComponents(copy.services, flags, PackageManager.GET_SERVICES, overrides);
        return copy;
    }

    private boolean scoped(Intent intent) {
        if (intent == null) return false;
        return intent.getComponent() != null ? mRt.pkg.equals(intent.getComponent().getPackageName())
                : mRt.pkg.equals(intent.getPackage());
    }

    private boolean otherGuestCandidate(String pkg) {
        return !mRt.pkg.equals(pkg) && !mRt.hostPkg.equals(pkg) && !"android".equals(pkg);
    }

    /** A matched reply can lack packageInfo if the virtual archive cannot be read. */
    private Bundle peerPackage(String pkg, long flags) {
        if (pkg == null || !otherGuestCandidate(pkg) || (flags & PackageManager.MATCH_SYSTEM_ONLY) != 0) return null;
        Bundle reply = mRt.queryCrossGuestPackage(pkg, flags);
        return reply != null && reply.getBoolean("ok") && reply.getBoolean("matched") ? reply : null;
    }

    /** ApplicationPackageManager's launch-intent helper also comes through queryIntentActivities
     * (first CATEGORY_INFO, then CATEGORY_LAUNCHER), with the target package set. */
    private Bundle crossGuestActivityQuery(Intent intent, Object[] args) {
        if (intent == null || args == null || !ownUser(args, 3) || !(args[2] instanceof Number flags)
                || (flags.longValue() & PackageManager.MATCH_SYSTEM_ONLY) != 0) return null;
        Intent target = GuestRuntime.activityResolutionTarget(intent);
        String pkg = target.getComponent() == null ? target.getPackage() : target.getComponent().getPackageName();
        if (!otherGuestCandidate(pkg)) return null;
        Bundle reply = mRt.queryCrossGuestActivities(intent, args[1] instanceof String type ? type : null,
                flags.longValue());
        return reply != null && reply.getBoolean("ok") && reply.getBoolean("matched") ? reply : null;
    }

    private Object crossGuestActivitySlice(Method method, Object[] args, Intent intent, Bundle reply)
            throws Throwable {
        List<ResolveInfo> matches = reply.getParcelableArrayList("activities");
        List<Object> visible = new ArrayList<>();
        if (matches != null) visible.addAll(matches);
        Intent target = GuestRuntime.activityResolutionTarget(intent);
        Object base = null;
        if (target.getComponent() == null && target.getPackage() == null) {
            // An unscoped query still sees Android handlers alongside container
            // handlers. Prefer the container's copy of any matched guest package.
            base = ProxySupport.invoke(mBase, method, CallerArguments.rewrite(mRt, method, args));
            Object contents = base;
            if (base != null && !(base instanceof List<?>)) {
                try {
                    contents = HiddenApi.call(base, null, "getList", new Class<?>[0]);
                } catch (Exception | LinkageError ignored) {
                    return base;
                }
            }
            if (contents instanceof List<?> list) {
                LinkedHashSet<String> virtual = new LinkedHashSet<>();
                if (matches != null) for (ResolveInfo match : matches) virtual.add(match.activityInfo.packageName);
                for (Object item : list) {
                    if (!(item instanceof ResolveInfo info) || info.activityInfo == null
                            || !virtual.contains(info.activityInfo.packageName)) visible.add(item);
                }
            }
        }
        Object slice = ProxySupport.parceledSlice(visible, method.getReturnType());
        return slice != null ? slice : base;
    }

    private android.content.pm.ResolveInfo toResolveInfo(BinaryManifest.Component c,
            boolean service, boolean receiver, boolean provider) {
        ComponentName cn = new ComponentName(mRt.pkg, c.name);
        android.content.pm.ResolveInfo result = new android.content.pm.ResolveInfo();
        if (provider) {
            result.providerInfo = (android.content.pm.ProviderInfo) guestInfo("getProviderInfo", cn);
        } else if (service) {
            result.serviceInfo = (android.content.pm.ServiceInfo) guestInfo("getServiceInfo", cn);
        } else {
            result.activityInfo = (android.content.pm.ActivityInfo) guestInfo(
                    receiver ? "getReceiverInfo" : "getActivityInfo", cn);
        }
        return result.activityInfo != null || result.serviceInfo != null || result.providerInfo != null
                ? result : null;
    }

    private static boolean includeDisabled(Object[] args, int flagsIndex) {
        return args != null && args.length > flagsIndex && args[flagsIndex] instanceof Number
                && (((Number) args[flagsIndex]).longValue() & PackageManager.MATCH_DISABLED_COMPONENTS) != 0;
    }

    @android.annotation.TargetApi(33)
    private boolean setBatch(List<?> list) {
        java.util.Map<ComponentName, Integer> changes = new java.util.HashMap<>();
        Boolean dontKill = null;
        for (Object item : list) {
            if (!(item instanceof PackageManager.ComponentEnabledSetting)) return false;
            PackageManager.ComponentEnabledSetting setting = (PackageManager.ComponentEnabledSetting) item;
            ComponentName cn = setting.getComponentName();
            if (cn == null || !mRt.pkg.equals(cn.getPackageName())) return false;
            boolean keep = (setting.getEnabledFlags() & PackageManager.DONT_KILL_APP) != 0;
            if (changes.put(cn, setting.getEnabledState()) != null || (dontKill != null && dontKill != keep)) {
                throw new IllegalArgumentException("Duplicate component or conflicting DONT_KILL_APP flags");
            }
            dontKill = keep;
        }
        if (changes.isEmpty()) return false;
        mRt.components.set(changes);
        return true;
    }

    private boolean ownUser(Object[] args, int index) {
        return args.length == index + 1 && args[index] instanceof Integer user && mRt.isCurrentUser(user);
    }

    private Object guestPackageState(Method method, Object[] args) throws Throwable {
        if (args == null || args.length == 0 || !mRt.pkg.equals(args[0])) return UNHANDLED;
        String name = method.getName();
        boolean installer = "getInstallerPackageName".equals(name) && args.length == 1;
        // S and T did not have an explicit user argument on getInstallSourceInfo.
        if (installer || ("getInstallSourceInfo".equals(name) && (args.length == 1 || ownUser(args, 1)))) {
            // Install provenance belongs to the Android installation that runs the guest.
            // These two read-only methods are the only package-subject calls remapped here.
            Object[] host = args.clone();
            host[0] = mRt.hostPkg;
            try {
                Object source = ProxySupport.invoke(mBase, method, host);
                if (installer || source != null) return source;
            } catch (IllegalArgumentException | PackageManager.NameNotFoundException | RemoteException e) {
                if (installer) return null;
            }
            // ApplicationPackageManager throws NameNotFoundException for a null result.
            // Report unknown provenance, not a missing guest. This constructor exists on 31–36.
            return InstallSourceInfo.class.getConstructor(
                    String.class, SigningInfo.class, String.class, String.class)
                    .newInstance(null, null, null, null);
        }
        if ("getTargetSdkVersion".equals(name) && args.length == 1) return mRt.ai.targetSdkVersion;
        if (ownUser(args, 1)) {
            return switch (name) {
                case "getApplicationEnabledSetting" -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
                case "isPackageAvailable" -> true;
                case "getApplicationHiddenSettingAsUser", "isInstantApp", "isPackageSuspendedForUser" -> false;
                case "getSuspendedPackageAppExtras" -> null;
                case "getInstallReason" -> PackageManager.INSTALL_REASON_UNKNOWN;
                default -> UNHANDLED;
            };
        }
        if (ownUser(args, 2) && args[1] instanceof Number) {
            if ("getPackageUid".equals(name) || "getPackageUidAsUser".equals(name)) {
                return (((Number) args[1]).longValue() & PackageManager.MATCH_SYSTEM_ONLY) == 0
                        ? Process.myUid() : -1;
            }
            if ("getPackageGids".equals(name)) return new int[0];
        }
        return UNHANDLED;
    }

    private static Signature[] currentSigners(android.content.pm.PackageInfo info) {
        if (info.signingInfo != null) {
            Signature[] signers = info.signingInfo.getApkContentsSigners();
            if (signers != null && signers.length > 0) return signers;
        }
        return info.signatures;
    }

    private static boolean hasSigningCertificate(PackageInfo info, Object certificate, Object type) {
        if (info == null || !(certificate instanceof byte[] expected) || !(type instanceof Integer format)
                || (format != PackageManager.CERT_INPUT_RAW_X509 && format != PackageManager.CERT_INPUT_SHA256)) {
            return false;
        }
        Signature[] signers = currentSigners(info);
        if (signers == null || signers.length != 1) return false;
        Signature[] history = signingHistory(info);
        if (history != null) signers = history;
        try {
            java.security.MessageDigest digest = format == PackageManager.CERT_INPUT_SHA256
                    ? java.security.MessageDigest.getInstance("SHA-256") : null;
            for (Signature signer : signers) {
                byte[] encoded = signer.toByteArray();
                if (Arrays.equals(expected, digest == null ? encoded : digest.digest(encoded))) return true;
            }
        } catch (java.security.NoSuchAlgorithmException ignored) {
            // No verified certificate match.
        }
        return false;
    }

    private static Signature[] signingHistory(PackageInfo info) {
        SigningInfo signing = info.signingInfo;
        if (signing == null || !signing.hasPastSigningCertificates() || signing.hasMultipleSigners()) return null;
        Signature[] history = signing.getSigningCertificateHistory();
        return history != null && history.length > 0 ? history : null;
    }

    private PackageInfo signingPackage(String pkg, Bundle peer) {
        if (mRt.pkg.equals(pkg)) return mRt.pi;
        if (peer != null) return peer.getParcelable("packageInfo");
        if (pkg == null || mRt.hostPkg.equals(pkg)) return null;
        try {
            return mRt.appContext.getPackageManager().getPackageInfo(pkg, SIGNING_FLAGS);
        } catch (PackageManager.NameNotFoundException | IllegalArgumentException e) {
            return null;
        }
    }

    private static int compareSigners(Signature[] first, Signature[] second) {
        if (first == null) return second == null ? PackageManager.SIGNATURE_NEITHER_SIGNED
                : PackageManager.SIGNATURE_FIRST_NOT_SIGNED;
        if (second == null) return PackageManager.SIGNATURE_SECOND_NOT_SIGNED;
        if (first.length != second.length) return PackageManager.SIGNATURE_NO_MATCH;
        return new java.util.HashSet<>(Arrays.asList(first)).equals(new java.util.HashSet<>(Arrays.asList(second)))
                ? PackageManager.SIGNATURE_MATCH : PackageManager.SIGNATURE_NO_MATCH;
    }

    private static int checkSignatures(PackageInfo first, PackageInfo second) {
        if (first == null || second == null) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
        Signature[] a = currentSigners(first);
        Signature[] b = currentSigners(second);
        int result = compareSigners(a, b);
        if (result == PackageManager.SIGNATURE_MATCH) return result;
        // ComputerEngine retries with the oldest certificate on each rotated side.
        Signature[] historyA = signingHistory(first);
        Signature[] historyB = signingHistory(second);
        if (historyA == null && historyB == null) return result;
        return compareSigners(historyA == null ? a : new Signature[]{historyA[0]},
                historyB == null ? b : new Signature[]{historyB[0]});
    }

    private String[] guestPackagesForUid(String[] packages) {
        LinkedHashSet<String> visible = new LinkedHashSet<>();
        if (packages != null) {
            for (String pkg : packages) {
                if (pkg != null) visible.add(mRt.hostPkg.equals(pkg) ? mRt.pkg : pkg);
            }
        }
        visible.add(mRt.pkg);
        return visible.toArray(new String[0]);
    }

    private Long installedPackageFlags(Object[] args) {
        if (args == null || args.length == 0 || args.length > 2
                || (args.length == 2 && !ownUser(args, 1))) return null;
        // Framework int/PackageInfoFlags overloads normally converge at IPackageManager.
        // Also accept the typed flag object if an implementation exposes that overload.
        Object flags = args[0];
        if (flags instanceof Integer value) return value.longValue();
        if (flags instanceof Long value) return value;
        if (android.os.Build.VERSION.SDK_INT >= 33 && flags instanceof PackageManager.PackageInfoFlags value) {
            return value.getValue();
        }
        return null;
    }

    private Object installedPackages(Method method, Object[] args) throws Throwable {
        Long flags = installedPackageFlags(args);
        Object result = ProxySupport.invoke(mBase, method, args);
        if (flags == null || result == null || (flags & PackageManager.MATCH_SYSTEM_ONLY) != 0) return result;
        Object contents = result;
        if (!(result instanceof List<?>)) {
            try {
                contents = HiddenApi.call(result, null, "getList", new Class<?>[0]);
            } catch (Exception | LinkageError ignored) {
                return result;
            }
        }
        if (!(contents instanceof List<?> list)) return result;
        Bundle reply = mRt.queryCrossGuestPackage(null, flags);
        List<String> peers = reply != null && reply.getBoolean("ok") ? reply.getStringArrayList("packages") : null;
        LinkedHashSet<String> virtual = new LinkedHashSet<>();
        virtual.add(mRt.pkg);
        List<PackageInfo> packages = new ArrayList<>();
        packages.add(packageInfo(flags));
        if (peers != null) for (String pkg : peers) {
            Bundle peer = peerPackage(pkg, flags);
            if (peer == null || !virtual.add(pkg)) continue;
            PackageInfo info = peer.getParcelable("packageInfo");
            if (info != null) packages.add(info);
        }
        List<Object> visible = new ArrayList<>(list);
        visible.removeIf(item -> item instanceof PackageInfo info && virtual.contains(info.packageName));
        visible.addAll(packages);
        Object projected = ProxySupport.parceledSlice(visible, method.getReturnType());
        return projected != null ? projected : result;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        Class<?> ret = method.getReturnType();

        Object guestState = guestPackageState(method, args);
        if (guestState != UNHANDLED) return guestState;
        if ("checkSignatures".equals(name) && args != null && args.length >= 2
                && (args.length == 2 || ownUser(args, 2))) {
            String first = (String) args[0];
            String second = (String) args[1];
            boolean same = java.util.Objects.equals(first, second);
            Bundle a = peerPackage(first, SIGNING_FLAGS);
            Bundle b = same ? a : peerPackage(second, SIGNING_FLAGS);
            if (a != null || b != null || mRt.pkg.equals(first) || mRt.pkg.equals(second)) {
                PackageInfo info = signingPackage(first, a);
                return checkSignatures(info, same ? info : signingPackage(second, b));
            }
        }
        if (args != null && args.length == 3) {
            if ("hasSigningCertificate".equals(name) && args[0] instanceof String pkg) {
                if (mRt.pkg.equals(pkg)) return hasSigningCertificate(mRt.pi, args[1], args[2]);
                Bundle peer = peerPackage(pkg, SIGNING_FLAGS);
                if (peer != null) return hasSigningCertificate(peer.getParcelable("packageInfo"), args[1], args[2]);
            }
            if ("hasUidSigningCertificate".equals(name) && Integer.valueOf(Process.myUid()).equals(args[0])) {
                return hasSigningCertificate(mRt.pi, args[1], args[2]);
            }
        }
        if ("checkUidSignatures".equals(name) && args != null && args.length == 2) {
            Integer uid = Process.myUid();
            if (uid.equals(args[0]) || uid.equals(args[1])) {
                return uid.equals(args[0]) && uid.equals(args[1]) ? checkSignatures(mRt.pi, mRt.pi)
                        : PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
            }
        }
        if (args != null && args.length == 1 && Integer.valueOf(Process.myUid()).equals(args[0])) {
            if ("getPackagesForUid".equals(name) && ret == String[].class) {
                return guestPackagesForUid((String[]) ProxySupport.invoke(mBase, method, args));
            }
            if ("getNameForUid".equals(name) && ret == String.class) {
                Object actual = ProxySupport.invoke(mBase, method, args);
                return mRt.hostPkg.equals(actual) ? mRt.pkg : actual;
            }
        }
        if ("checkPermission".equals(name) && args != null && args.length == 3
                && mRt.pkg.equals(args[1]) && args[2] instanceof Integer && mRt.isCurrentUser((int) args[2])) {
            if (mRt.pi.requestedPermissions == null
                    || !java.util.Arrays.asList(mRt.pi.requestedPermissions).contains(args[0])) {
                return PackageManager.PERMISSION_DENIED;
            }
            if (LegacyStoragePermissions.isLegacy((String) args[0])
                    && LegacyStoragePermissions.applies(mRt)) {
                boolean ok = LegacyStoragePermissions.granted(mRt.appContext, (String) args[0]);
                Log.i(TAG, "LEGACY_PERM_CHECK pkg=" + mRt.pkg + " perm=" + args[0]
                        + " granted=" + ok);
                return ok ? PackageManager.PERMISSION_GRANTED
                        : PackageManager.PERMISSION_DENIED;
            }
            return ProxySupport.invoke(mBase, method, ProxySupport.callerPackageArgs(mRt, method, args, 1));
        }
        if ("getInstalledPackages".equals(name) || "getInstalledPackagesAsUser".equals(name)) {
            return installedPackages(method, args);
        }
        if (args != null && args.length >= 2 && args[0] instanceof ComponentName
                && mRt.pkg.equals(((ComponentName) args[0]).getPackageName())) {
            ComponentName cn = (ComponentName) args[0];
            if (name.equals("getComponentEnabledSetting") && args[1] instanceof Integer
                    && mRt.isCurrentUser((Integer) args[1])) return mRt.components.get(cn);
            if (name.equals("setComponentEnabledSetting") && args.length >= 4
                    && args[1] instanceof Integer && args[3] instanceof Integer
                    && mRt.isCurrentUser((Integer) args[3])) {
                mRt.components.set(java.util.Collections.singletonMap(cn, (Integer) args[1]));
                return null;
            }
        }
        if (name.equals("setComponentEnabledSettings") && android.os.Build.VERSION.SDK_INT >= 33
                && args != null && args.length >= 2 && args[0] instanceof List
                && args[1] instanceof Integer && mRt.isCurrentUser((Integer) args[1])
                && setBatch((List<?>) args[0])) return null;

        if (name.equals("getActivityInfo") || name.equals("getServiceInfo")
                || name.equals("getProviderInfo") || name.equals("getReceiverInfo")) {
            ComponentName cn = args != null && args.length > 0 && args[0] instanceof ComponentName
                    ? (ComponentName) args[0] : null;
            if (cn != null && mRt.pkg.equals(cn.getPackageName()) && args.length == 3
                    && args[1] instanceof Number && args[2] instanceof Integer && mRt.isCurrentUser((int) args[2])) {
                if (!includeDisabled(args, 1) && !mRt.components.enabled(cn.getClassName())) return null;
                Object info = guestInfo(name, cn);
                if (info != null) {
                    Log.i(TAG, "PROXY_PM hit " + name + " " + cn.flattenToShortString());
                }
                return info;
            }
        }
        if (name.equals("resolveContentProvider") && args != null && args.length == 3
                && args[1] instanceof Number && ownUser(args, 2)) {
            String authority = args != null && args.length > 0 && args[0] instanceof String
                    ? (String) args[0] : null;
            android.content.pm.ProviderInfo info = mRt.providerInfoFor(authority);
            if (info != null && !includeDisabled(args, 1) && !mRt.components.enabled(info.name)) return null;
            if (info != null) {
                Log.i(TAG, "PROXY_PM hit resolveContentProvider " + authority);
                return guestInfo("getProviderInfo", new ComponentName(mRt.pkg, info.name));
            }
        }

        if (name.equals("resolveIntent") || name.equals("resolveService")) {
            Intent intent = ProxySupport.findIntent(args);
            List<?> matches = query(intent, name.endsWith("Service"), false, false,
                    includeDisabled(args, 2));
            Object ri = matches == null || matches.isEmpty() ? null : matches.get(0);
            if (ri != null) {
                Log.i(TAG, "PROXY_PM hit " + name + " " + intent);
                return ri;
            }
            if (scoped(intent)) return null;
            if ("resolveIntent".equals(name)) {
                Bundle reply = crossGuestActivityQuery(intent, args);
                if (reply != null) {
                    List<ResolveInfo> activities = reply.getParcelableArrayList("activities");
                    return activities == null || activities.isEmpty() ? null : activities.get(0);
                }
            }
        }
        if (name.startsWith("queryIntentActivities") || name.startsWith("queryIntentServices")
                || name.startsWith("queryIntentReceivers")
                || name.startsWith("queryIntentContentProviders")
                || name.startsWith("queryBroadcastReceivers")) {
            boolean services = name.startsWith("queryIntentServices");
            boolean receivers = name.startsWith("queryIntentReceivers")
                    || name.startsWith("queryBroadcastReceivers");
            boolean providers = name.startsWith("queryIntentContentProviders");
            Intent intent = ProxySupport.findIntent(args);
            List<?> list = query(intent, services, receivers, providers, includeDisabled(args, 2));
            if (list != null && (!list.isEmpty() || scoped(intent))) {
                Log.i(TAG, "PROXY_PM hit " + name + " size=" + list.size());
                Object slice = ProxySupport.parceledSlice(list, ret);
                if (slice != null) {
                    return slice;
                }
            }
            if (name.startsWith("queryIntentActivities") && !scoped(intent)) {
                Bundle reply = crossGuestActivityQuery(intent, args);
                if (reply != null) return crossGuestActivitySlice(method, args, intent, reply);
            }
        }

        if (name.equals("getPackageInfoVersioned") && args != null && ownUser(args, 2)
                && args[0] instanceof android.content.pm.VersionedPackage requested && args[1] instanceof Number bits) {
            String pkg = requested.getPackageName();
            long version = requested.getLongVersionCode();
            long flags = bits.longValue();
            if (mRt.pkg.equals(pkg)) {
                return (flags & PackageManager.MATCH_SYSTEM_ONLY) == 0
                        && (version == PackageManager.VERSION_CODE_HIGHEST || version == mRt.pi.getLongVersionCode())
                        ? packageInfo(flags) : null;
            }
            Bundle peer = peerPackage(pkg, flags);
            if (peer != null) {
                PackageInfo info = peer.getParcelable("packageInfo");
                return info != null && (version == PackageManager.VERSION_CODE_HIGHEST
                        || version == info.getLongVersionCode()) ? info : null;
            }
        }
        if (args != null && args.length > 0 && args[0] instanceof String
                && mRt.pkg.equals(args[0]) && args.length == 3 && args[1] instanceof Number
                && args[2] instanceof Integer && mRt.isCurrentUser((int) args[2])) {
            long flags = ((Number) args[1]).longValue();
            if (name.equals("getPackageInfo") && ret == android.content.pm.PackageInfo.class) {
                Log.i(TAG, "PROXY_PM hit " + name + "(" + args[0] + ")");
                return (flags & PackageManager.MATCH_SYSTEM_ONLY) != 0 ? null : packageInfo(flags);
            }
            if (name.equals("getApplicationInfo")
                    && ret == android.content.pm.ApplicationInfo.class) {
                if ((flags & PackageManager.MATCH_SYSTEM_ONLY) != 0) return null;
                var copy = ProxySupport.copyParcelable(mRt.ai, android.content.pm.ApplicationInfo.CREATOR);
                if ((flags & PackageManager.GET_META_DATA) == 0) copy.metaData = null;
                return copy;
            }
        }
        if (args != null && ownUser(args, 2) && args[0] instanceof String pkg
                && args[1] instanceof Number flags) {
            boolean packageInfo = "getPackageInfo".equals(name) && ret == PackageInfo.class;
            boolean appInfo = "getApplicationInfo".equals(name) && ret == android.content.pm.ApplicationInfo.class;
            boolean uid = ("getPackageUid".equals(name) || "getPackageUidAsUser".equals(name)) && ret == int.class;
            if (packageInfo || appInfo || uid) {
                Bundle reply = peerPackage(pkg, flags.longValue());
                if (reply != null) {
                    PackageInfo info = reply.getParcelable("packageInfo");
                    if (uid) return info == null || info.applicationInfo == null ? -1 : info.applicationInfo.uid;
                    return packageInfo || info == null ? info : info.applicationInfo;
                }
            }
        }
        try {
            return method.invoke(mBase, CallerArguments.rewrite(mRt, method, args));
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }
}
