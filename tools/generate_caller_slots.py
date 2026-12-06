"""Generate caller argument roles from javac debug tables of AOSP's generated Binder proxies.

Pass local Robolectric android-all-instrumented jars as arguments. Output is a Java resource.
Unqualified packageName/pkg arguments can be subjects of a query. Only include the self
operations below for those names. Parameter types and positions form part of every key.
"""
import argparse
import re
import subprocess
import zipfile
from pathlib import Path

INTERFACES = """
android.media.IAudioService android.accounts.IAccountManager android.hardware.display.IDisplayManager
android.os.IUserManager com.android.internal.telecom.ITelecomService com.android.internal.os.IDropBoxManagerService
android.hardware.ISensorPrivacyManager android.bluetooth.IBluetoothManager android.app.usage.IUsageStatsManager
android.app.IAlarmManager android.app.job.IJobScheduler android.content.IClipboard
com.android.internal.view.IInputMethodManager android.os.storage.IStorageManager android.media.session.ISessionManager
android.os.IPowerManager android.os.IVibratorManagerService android.content.pm.IShortcutService
android.view.autofill.IAutoFillManager android.net.IConnectivityManager android.net.INetworkStatsService
android.app.IActivityManager android.app.IActivityTaskManager android.app.INotificationManager
com.android.internal.app.IAppOpsService android.content.pm.IPackageManager
""".split()

CALLER_NAMES = {"callingPackage", "callingPackageName", "callingPkg", "callerPackageName",
                "callerPackage", "opPackageName", "opPkg"}
SELF_OPERATIONS = {
    "IAudioService": "setRingerModeExternal setRingerModeInternal setDeviceVolumeBehavior registerDeviceVolumeDispatcherForAbsoluteVolume",
    "IDisplayManager": "createVirtualDisplay",
    "IDropBoxManagerService": "getNextEntry getNextEntryWithAttribution",
    "ISensorPrivacyManager": "isCameraPrivacyEnabled",
    "IAlarmManager": "removeAll canScheduleExactAlarms hasScheduleExactAlarm",
    "IClipboard": "getPrimaryClip",
    "ISessionManager": "createSession getMediaKeyEventSession getMediaKeyEventSessionPackageName dispatchMediaKeyEvent dispatchVolumeKeyEvent dispatchAdjustVolume addOnMediaKeyEventSessionChangedListener",
    "IPowerManager": "acquireWakeLock acquireWakeLockAsync acquireWakeLockWithUid",
    "IShortcutService": "getShortcuts getMaxShortcutCountPerActivity getRemainingCallCount getRateLimitResetTime getIconMaxDimensions getShareTargets hasShareTargets",
    "IAutoFillManager": "isServiceEnabled",
    "IActivityManager": "getIntentSender getIntentSenderWithFeature",
    "IAppOpsService": "checkOperation checkOperationRaw noteOperation startOperation finishOperation checkAudioOperation checkPackage getOpsForPackage isOperationActive checkOperationForDevice checkOperationRawForDevice noteOperationForDevice startOperationForDevice finishOperationForDevice startWatchingAsyncNoted stopWatchingAsyncNoted extractAsyncOps",
    "INotificationManager": "enqueueTextToast enqueueToast cancelToast finishToken enqueueNotificationWithTag cancelNotificationWithTag areNotificationsEnabled getPackageImportance createNotificationChannelGroups createNotificationChannels getNotificationChannel getConversationNotificationChannel getNotificationChannels deleteNotificationChannel deleteNotificationChannelGroup getNotificationChannelGroup getNotificationChannelGroups",
}


def roles(interface, method, args):
    simple = interface.rsplit(".", 1)[1]
    mask = 0
    for index, (name, kind) in enumerate(args):
        if kind != "Ljava/lang/String;":
            continue
        caller = name in CALLER_NAMES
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
        classes = [api + "$Stub$Proxy" for api in INTERFACES
                   if api.replace(".", "/") + "$Stub$Proxy.class" in archive.namelist()]
    dump = subprocess.check_output(["javap", "-p", "-l", "-s", "-classpath", jar, *classes], text=True)
    for section in re.split(r"(?=^public class )", dump, flags=re.M)[1:]:
        interface = section.split()[2].split("$")[0]
        for block in re.split(r"(?=^  (?:private|public) )", section, flags=re.M)[1:]:
            method = re.match(r"  private final .*?\$\$robo\$\$\w+\$(\w+)\(.*?\).*?\n    descriptor: (\S+)", block)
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
    for key, rules in sorted(observed.items()):
        if len(rules) == 1:
            mask, guard = next(iter(rules))
            if mask:
                print(key, mask, guard)


if __name__ == "__main__":
    main()
