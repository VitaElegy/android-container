#!/usr/bin/env python3
"""生成占坑组件矩阵（Java 类 + AndroidManifest.xml）。

占坑矩阵是「一个组件类只能声明一次」的硬约束，所以每个 (slot, launchMode, theme)
组合都必须是独立类。用脚本生成，改 SLOTS 后重跑即可。

用法: python3 tools/gen_stubs.py
"""
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PKG = "com.elegy.container"
SLOT_PKG = PKG + ".stub.slot"
JAVA_DIR = ROOT / "host/app/src/main/java/com/elegy/container/stub/slot"
MANIFEST = ROOT / "host/app/src/main/AndroidManifest.xml"
PROBE_MANIFEST = ROOT / "host/app/src/probe/AndroidManifest.xml"
DEBUG_MANIFEST = ROOT / "host/app/src/debug/AndroidManifest.xml"

SLOTS = 8
SINGLE_TASK_EXTRAS = range(1, 16)

# (类名后缀, launchMode, theme, 备注)
MODES = [
    ("Standard", "standard", "Theme.Stub.Translucent", "普通透明壳"),
    ("SingleTop", "singleTop", "Theme.Stub.Translucent", "singleTop 栈顶复用"),
    ("SingleTask", "singleTask", "Theme.Stub.Translucent", "singleTask 独立任务"),
    *((f"SingleTask{i}", "singleTask", "Theme.Stub.Translucent", "singleTask 独立任务")
      for i in SINGLE_TASK_EXTRAS),
    ("SingleInstance", "singleInstance", "Theme.Stub.Translucent", "singleInstance 独占任务"),
    ("Dialog", "standard", "Theme.Stub.Dialog", "弹窗主题壳"),
]

HEADER = """<?xml version="1.0" encoding="utf-8"?>
<!-- 由 tools/gen_stubs.py 生成，勿手改；改 SLOTS/MODES 后重跑。
     P5-REG-1：管理/探针 Activity 只在 src/probe 与 src/debug 变体声明，
     release 合并清单必须 0 出现。 -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <uses-permission android:name="android.permission.QUERY_ALL_PACKAGES" />
    <uses-permission android:name="android.permission.INTERNET" />
    <uses-permission android:name="android.permission.REQUEST_INSTALL_PACKAGES" />
    <uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
    <uses-permission android:name="android.permission.CHANGE_NETWORK_STATE" />
    <uses-permission android:name="android.permission.CHANGE_WIFI_STATE" />
    <uses-permission android:name="android.permission.RECEIVE_BOOT_COMPLETED" />
    <uses-permission android:name="android.permission.WAKE_LOCK" />
    <uses-permission android:name="android.permission.VIBRATE" />
    <uses-permission android:name="android.permission.MODIFY_AUDIO_SETTINGS" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_DATA_SYNC" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_LOCATION" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_CAMERA" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_HEALTH" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" />
    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
    <uses-permission android:name="android.permission.ACTIVITY_RECOGNITION" />
    <uses-permission android:name="android.permission.READ_CONTACTS" />
    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />
    <uses-permission android:name="android.permission.READ_MEDIA_IMAGES" />
    <uses-permission android:name="android.permission.READ_MEDIA_VIDEO" />
    <uses-permission android:name="android.permission.READ_MEDIA_VISUAL_USER_SELECTED" />
    <uses-permission android:name="android.permission.ACCESS_MEDIA_LOCATION" />
    <uses-permission android:name="android.permission.BLUETOOTH_CONNECT" />
    <uses-permission android:name="android.permission.BLUETOOTH_SCAN" />
    <uses-permission android:name="android.permission.BLUETOOTH_ADVERTISE" />
    <uses-permission android:name="android.permission.NEARBY_WIFI_DEVICES" />
    <uses-permission android:name="android.permission.NFC" />
    <uses-permission android:name="android.permission.USE_BIOMETRIC" />
    <uses-permission android:name="android.permission.USE_FINGERPRINT" />
    <uses-permission android:name="android.permission.USE_FULL_SCREEN_INTENT" />
    <uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
    <!-- Phase 5：虚拟定位/无线同源数据所需的宿主声明；运行时仍由用户授权决定。 -->
    <uses-permission android:name="android.permission.ACCESS_FINE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_COARSE_LOCATION" />
    <uses-permission android:name="android.permission.ACCESS_WIFI_STATE" />
    <uses-permission android:name="android.permission.READ_PHONE_STATE" />
    <uses-permission android:name="android.permission.CAMERA" />
    <uses-permission android:name="android.permission.RECORD_AUDIO" />

    <application
        android:name=".ContainerApp"
        android:allowBackup="false"
        android:label="容器实验台"
        android:largeHeap="true"
        android:supportsRtl="true"
        android:usesCleartextTraffic="true"
        android:theme="@style/Theme.Container">

        <uses-library android:name="org.apache.http.legacy" android:required="false" />

        <!-- 主进程：公开空壳入口；调试/管理 Activity 只在 probe/debug 变体声明。 -->
        <activity
            android:name=".debug.LauncherActivity"
            android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
        </activity>
        <provider
            android:name=".update.UpdateFileProvider"
            android:authorities="${applicationId}.update.fileprovider"
            android:exported="false"
            android:grantUriPermissions="true" />

        <provider
            android:name=".provider.GuestFileProvider"
            android:authorities="${applicationId}.guestfile"
            android:exported="false"
            android:grantUriPermissions="true" />
        <receiver android:name=".stub.StubPendingReceiver$Router" android:exported="false" />
        <activity android:name=".core.GuestPendingActivity" android:exported="false"
            android:theme="@android:style/Theme.Translucent.NoTitleBar" />
        <activity
            android:name=".ui.LinkEntryActivity"
            android:exported="true"
            android:theme="@android:style/Theme.Translucent.NoTitleBar">
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data android:scheme="elegy" android:host="guest" />
                <data android:scheme="elegy" android:host="guest2" />
            </intent-filter>
        </activity>
        <activity android:name=".core.GuestRecoveryActivity" android:exported="false"
            android:theme="@android:style/Theme.Translucent.NoTitleBar" />

        <!-- :hs 台账进程 -->
        <provider
            android:name=".core.RegistryProvider"
            android:authorities="com.elegy.container.registry"
            android:exported="false"
            android:process=":hs" />
"""

SLOT_BLOCK = """
        <!-- :p{slot} 占坑槽位 -->
        <provider
            android:name=".stub.slot.P{slot}Provider"
            android:authorities="com.elegy.container.slot.p{slot}"
            android:exported="false"
            android:process=":p{slot}" />
        <service
            android:name=".stub.slot.P{slot}JobService"
            android:exported="true"
            android:permission="android.permission.BIND_JOB_SERVICE"
            android:process=":p{slot}" />
        <service
            android:name=".stub.slot.P{slot}Service"
            android:exported="false"
            android:foregroundServiceType="dataSync|mediaPlayback|location|mediaProjection|camera|microphone|health|shortService|specialUse"
            android:process=":p{slot}">
            <property android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
                android:value="guest_app_foreground_service" />
        </service>
        <receiver
            android:name=".stub.StubPendingReceiver$P{slot}"
            android:exported="false"
            android:process=":p{slot}" />
        <activity android:name=".stub.slot.P{slot}Standard" android:exported="false" android:launchMode="standard" android:process=":p{slot}" android:theme="@style/Theme.Stub.Translucent" />
        <activity android:name=".stub.slot.P{slot}SingleTop" android:exported="false" android:launchMode="singleTop" android:process=":p{slot}" android:theme="@style/Theme.Stub.Translucent" />
        <activity android:name=".stub.slot.P{slot}SingleTask" android:exported="false" android:launchMode="singleTask" android:process=":p{slot}" android:theme="@style/Theme.Stub.Translucent" />
{single_tasks}
        <activity android:name=".stub.slot.P{slot}SingleInstance" android:exported="false" android:launchMode="singleInstance" android:process=":p{slot}" android:theme="@style/Theme.Stub.Translucent" />
        <activity android:name=".stub.slot.P{slot}Dialog" android:exported="false" android:launchMode="standard" android:process=":p{slot}" android:theme="@style/Theme.Stub.Dialog" />
"""

# P5-REG-1：管理/探针 UI 只声明在 probe/debug 变体，release 合并清单必须 0 出现。
PROBE_HEADER = """<?xml version="1.0" encoding="utf-8"?>
<!-- 由 tools/gen_stubs.py 生成，勿手改；P5-REG-1：仅 {variant} 变体声明，
     release 合并清单必须 0 出现。 -->
<manifest xmlns:android="http://schemas.android.com/apk/res/android">

    <application>

        <!-- P5-REG-1：管理/诊断入口只在 probe/debug 变体声明。 -->
        <activity
            android:name=".debug.DebugActivity"
            android:exported="false"
            android:label="容器实验台" />
        <activity
            android:name=".debug.ReloadActivity"
            android:exported="false" />

        <!-- P5-REG-1/5：:hs 内核 UID 鉴权门户；release 合并清单 0 存在。 -->
        <provider
            android:name=".debug.DiagGateProvider"
            android:authorities="com.elegy.container.diag"
            android:exported="true"
            android:process=":hs" />

        <!-- 测试脚本配置 :hs 虚拟定位 profile 的 debug 入口（主进程） -->
        <activity
            android:name=".debug.LocationProfileActivity"
            android:exported="false"
            android:label="定位 profile" />

        <!-- Phase 5 代理自检：独立 :locprobe 进程，不污染主进程与槽位进程 -->
        <activity
            android:name=".debug.LocationProxyProbeActivity"
            android:exported="false"
            android:process=":locprobe" />

        <!-- Phase 5：L01–L08 客体探针编排入口；正常冒烟不启动 -->
        <activity
            android:name=".debug.LocationConsistencyActivity"
            android:exported="false" />

    </application>

</manifest>
"""

FOOTER = """    </application>

</manifest>
"""


def gen_java() -> int:
    JAVA_DIR.mkdir(parents=True, exist_ok=True)
    # 清理旧生成物（仅本脚本生成的前缀）
    for old in JAVA_DIR.glob("P*.java"):
        old.unlink()
    count = 0
    for slot in range(SLOTS):
        for suffix, _mode, _theme, _note in MODES:
            name = f"P{slot}{suffix}"
            (JAVA_DIR / f"{name}.java").write_text(
                f"package {SLOT_PKG};\n\n"
                f"import {PKG}.stub.BaseStubActivity;\n\n"
                f"/** 占坑壳: slot={slot} mode={_mode} theme={_theme}（{_note}）。 */\n"
                f"public class {name} extends BaseStubActivity {{\n}}\n",
                encoding="utf-8",
            )
            count += 1
        for kind, base in (("Provider", "BaseStubProvider"), ("Service", "BaseStubService"),
                           ("JobService", "BaseStubJobService")):
            name = f"P{slot}{kind}"
            (JAVA_DIR / f"{name}.java").write_text(
                f"package {SLOT_PKG};\n\n"
                f"import {PKG}.stub.{base};\n\n"
                f"/** 占坑壳: slot={slot} {kind}。 */\n"
                f"public class {name} extends {base} {{\n}}\n",
                encoding="utf-8",
            )
            count += 1
    return count


def gen_manifest() -> None:
    body = "".join(SLOT_BLOCK.format(slot=s, single_tasks="\n".join(
        f'        <activity android:name=".stub.slot.P{s}SingleTask{i}" android:exported="false" '
        f'android:launchMode="singleTask" android:process=":p{s}" android:taskAffinity=".p{s}.st{i}" '
        'android:theme="@style/Theme.Stub.Translucent" />'
        for i in SINGLE_TASK_EXTRAS)) for s in range(SLOTS))
    MANIFEST.write_text(HEADER + body + FOOTER, encoding="utf-8")
    for path, variant in ((PROBE_MANIFEST, "probe"), (DEBUG_MANIFEST, "debug")):
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(PROBE_HEADER.format(variant=variant), encoding="utf-8")


if __name__ == "__main__":
    n = gen_java()
    gen_manifest()
    print(f"generated {n} java classes, {SLOTS} slots, manifest={MANIFEST}")
