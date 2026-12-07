"""Generate caller argument roles from debug tables of AOSP's generated Binder proxies.

Pass local android-all or android-all-instrumented jars. Output is a Java resource.
Unqualified packageName/pkg arguments can be subjects of a query. Only include the self
operations below for those names. Parameter types and positions form part of every key.
"""
import argparse
import re
import subprocess
import zipfile
from pathlib import Path

# The bespoke AM/ATMS/PM proxies are installed before the system service registry.
REGISTRY = (Path(__file__).resolve().parents[1] /
            "host/app/src/main/java/com/elegy/container/proxy/ServicePolicy.java")
INTERFACES = ["android.app.IActivityManager", "android.app.IActivityTaskManager",
              "android.content.pm.IPackageManager"] + re.findall(
    r'"([\w.]+\.I\w+)"', REGISTRY.read_text())

CALLER_NAMES = {"callingPackage", "callingPackageName", "callingPkg", "callerPackageName",
                "callerPackage", "callPkg", "callerPkg", "opPackageName", "opPkg"}
SELF_OPERATIONS = {
    # These queries also use the subject package to identify an unprivileged self-query.
    "IUsageStatsManager": "isAppInactive getAppStandbyBucket getAppMinStandbyBucket",
    "IRestrictionsManager": "requestPermission",
    "IGameManagerService": "notifyGraphicsEnvironmentSetup setGameState",
    "IAudioService": "setRingerModeExternal setRingerModeInternal setDeviceVolumeBehavior registerDeviceVolumeDispatcherForAbsoluteVolume",
    "IDisplayManager": "createVirtualDisplay setBrightnessConfigurationForDisplay setBrightnessConfigurationForUser",
    "IDevicePolicyManager": "setSecurityLoggingEnabled isSecurityLoggingEnabled retrieveSecurityLogs "
                            "retrievePreRebootSecurityLogs setNetworkLoggingEnabled isNetworkLoggingEnabled "
                            "retrieveNetworkLogs isDeviceManaged",
    "IDropBoxManagerService": "getNextEntry getNextEntryWithAttribution",
    "ISensorPrivacyManager": "isCameraPrivacyEnabled",
    "IAlarmManager": "removeAll canScheduleExactAlarms hasScheduleExactAlarm",
    "IClipboard": "getPrimaryClip",
    "IJobScheduler": "canRunUserInitiatedJobs hasRunUserInitiatedJobsPermission",
    "IMediaRouterService": "registerClientAsUser registerManager registerRouter2",
    "ISessionManager": "createSession getMediaKeyEventSession getMediaKeyEventSessionPackageName "
                       "dispatchMediaKeyEvent dispatchVolumeKeyEvent dispatchAdjustVolume "
                       "dispatchMediaKeyEventToSessionAsSystemService dispatchVolumeKeyEventToSessionAsSystemService "
                       "addOnMediaKeyEventSessionChangedListener",
    "IStorageManager": "getVolumeList",
    "ITelecomService": "isLocalVoicemailSupported isLocalVoicemailEnabled enableLocalVoicemail "
                       "disableLocalVoicemail getLocalVoicemailTimeout",
    "IUriGrantsManager": "getUriPermissions",
    "IPowerManager": "acquireWakeLock acquireWakeLockAsync acquireWakeLockWithUid",
    "IShortcutService": "getShortcuts getMaxShortcutCountPerActivity getRemainingCallCount getRateLimitResetTime getIconMaxDimensions getShareTargets hasShareTargets",
    "IAutoFillManager": "isServiceEnabled",
    "IActivityManager": "getIntentSender getIntentSenderWithFeature",
    "IAppOpsService": "checkOperation checkOperationRaw noteOperation startOperation finishOperation checkAudioOperation checkPackage getOpsForPackage isOperationActive checkOperationForDevice checkOperationRawForDevice noteOperationForDevice startOperationForDevice finishOperationForDevice startWatchingAsyncNoted stopWatchingAsyncNoted extractAsyncOps",
    "INotificationManager": "enqueueTextToast enqueueToast cancelToast finishToken enqueueNotificationWithTag "
                            "cancelNotificationWithTag areNotificationsEnabled getPackageImportance "
                            "createNotificationChannelGroups createNotificationChannels getNotificationChannel "
                            "getConversationNotificationChannel getNotificationChannels deleteNotificationChannel "
                            "deleteNotificationChannelGroup getNotificationChannelGroup getNotificationChannelGroups "
                            "areBubblesAllowed canBePromoted isPackagePaused isNotificationPolicyAccessGranted "
                            "getNotificationPolicy setNotificationPolicy setInterruptionFilter",
}

# These services use an exact method/parameter allowlist. In particular USB's
# WithIdentity/default-package operations act on a subject, and RTT WorkSource is blame.
VERIFIED_CALLERS = {
    # Android 17 adds a package checked against the Binder UID on connect.
    "INsdManager": ("packageName", "connect"),
    # Tag-intent preference methods address the package whose preference is read or changed.
    "INfcAdapter": ("pkg", "getNfcAdapterExtrasInterface getNfcDtaInterface enable disable setReaderMode "
                           "enableReaderOption setObserveMode updateDiscoveryTechnology indicateDataMigration"),
    "IUsbManager": ("packageName", "openDevice hasDevicePermission requestDevicePermission requestAccessoryPermission "
                    "openAccessory openAccessoryForInputStream openAccessoryForOutputStream hasAccessoryPermission"),
    "IPrintManager": ("packageName", "print"),
    "IDeviceIdentifiersPolicyService": ("callingPackage", "getSerialForPackage"),
    "IWifiAwareManager": ("callingPackage", "connect publish subscribe enableInstantCommunicationMode "
                          "getPairedDevices removePairedDevice resetPairedDevices "
                          "isOpportunisticModeEnabled setOpportunisticModeEnabled"),
    "IWifiRttManager": ("callingPackage", "startRanging startContinuousRanging"),
    "IContentService": ("packageName", "getCache putCache"),
    # Do not include attributionTag, request IDs, sensor IDs or any future query subject.
    "IFingerprintService": ("opPackageName", "addLockoutResetCallback authenticate cancelAuthentication "
                            "cancelAuthenticationFromService cancelFingerprintDetect createTestSession "
                            "detectFingerprint enroll generateChallenge getEnrolledFingerprints "
                            "getSensorProperties getSensorPropertiesInternal hasEnrolledFingerprints "
                            "hasEnrolledFingerprintsDeprecated isHardwareDetected isHardwareDetectedDeprecated "
                            "hasEnrolledTemplatesForAnySensor prepareForAuthentication remove removeAll "
                            "resetLockout revokeChallenge"),
}


def roles(interface, method, args):
    simple = interface.rsplit(".", 1)[1]
    # The network stack supplies a target UID and package for redaction.
    if simple == "IConnectivityManager" and method in {
        "getRedactedLinkPropertiesForPackage", "getRedactedNetworkCapabilitiesForPackage",
    }:
        return 0, -1
    mask = 0
    if simple in VERIFIED_CALLERS:
        name, methods = VERIFIED_CALLERS[simple]
        if simple == "IContentService" and method in {"requestSync", "sync", "syncAsUser"}:
            name = "callingPackage"
        elif method not in methods.split():
            return 0, -1
        for index, arg in enumerate(args):
            if arg == (name, "Ljava/lang/String;") or (
                simple == "IFingerprintService" and method == "resetLockout"
                and arg == ("opPackageNAame", "Ljava/lang/String;")
            ):
                mask |= 1 << index
            if (simple == "IFingerprintService"
                    and method in {"authenticate", "detectFingerprint", "prepareForAuthentication"}
                    and arg == ("options", "Landroid/hardware/fingerprint/FingerprintAuthenticateOptions;")):
                mask |= 1 << index
            if (simple in {"IWifiAwareManager", "IWifiRttManager"}
                    and method in {"connect", "publish", "subscribe", "startRanging"}
                    and arg == ("extras", "Landroid/os/Bundle;")):
                mask |= 1 << index
        return mask, -1
    for index, (name, kind) in enumerate(args):
        if kind != "Ljava/lang/String;":
            continue
        caller = name in CALLER_NAMES
        # The reported loader is the Binder caller on API 31–37, not a package query subject.
        if simple == "IPackageManager" and method == "notifyDexLoad":
            caller |= name == "loadingPackageName"
        if method in SELF_OPERATIONS.get(simple, "").split():
            caller |= name in {"packageName", "pkg", "pkgName", "caller", "targetPkg"}
        if caller:
            mask |= 1 << index
    guard = -1
    if simple in {"IAppOpsService", "IVibratorManagerService"}:
        guard = next((i for i, arg in enumerate(args) if arg == ("uid", "I")), -1)
    return mask, guard


def signatures(jar):
    with zipfile.ZipFile(jar) as archive:
        entries = set(archive.namelist())
        classes = [api + "$Stub$Proxy" for api in INTERFACES
                   if api.replace(".", "/") + "$Stub$Proxy.class" in entries]
    if not classes:
        raise ValueError(f"No Binder proxies found in {jar}")
    dump = subprocess.check_output(["javap", "-p", "-l", "-s", "-classpath", jar, *classes], text=True)
    for section in re.split(r"(?=^(?:public )?(?:final )?class )", dump, flags=re.M)[1:]:
        interface = section.split("$", 1)[0].split()[-1]
        for block in re.split(r"(?=^  (?:private|public) )", section, flags=re.M)[1:]:
            method = re.match(
                r"  (?:private final .*?\$\$robo\$\$\w+\$|public [^\n]+ )"
                r"(\w+)\([^\n]*\).*?\n    descriptor: (\S+)", block
            )
            if not method:
                continue
            name, descriptor = method.groups()
            slots = re.findall(r"^\s+0\s+\d+\s+(\d+)\s+(\w+)\s+(\S+)\s*$", block, re.M)
            args = [(n, t) for i, n, t in sorted(slots, key=lambda v: int(v[0])) if i != "0"]
            if "(" + "".join(t for _, t in args) + ")" != descriptor.split(")")[0] + ")":
                continue
            yield interface + "#" + name + descriptor, roles(interface, name, args)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("jars", nargs="+")
    args = parser.parse_args()
    observed = {}
    for jar in args.jars:
        for key, rule in signatures(jar):
            observed.setdefault(key, set()).add(rule)
    for key, rules in observed.items():
        if len(rules) > 1 and any(mask for mask, _ in rules):
            parser.error(f"inconsistent caller roles for {key}: {sorted(rules)}")
    for key, rules in sorted(observed.items()):
        if len(rules) == 1:
            mask, guard = next(iter(rules))
            if mask:
                print(key, mask, guard)


if __name__ == "__main__":
    main()
