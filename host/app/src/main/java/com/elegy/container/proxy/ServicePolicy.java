package com.elegy.container.proxy;

import android.content.Context;
import android.util.Log;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.Method;

import static com.elegy.container.proxy.ServicePolicy.Mode.*;

/** System-service install order. Enum names are the established diagnostic keys. */
enum ServicePolicy {
    APPOPS("appops", "com.android.internal.app.IAppOpsService", SPECIALIZED, SystemServiceProxies::installAppOps),
    CONNECTIVITY(Context.CONNECTIVITY_SERVICE, "android.net.IConnectivityManager", SPECIALIZED, SystemServiceProxies::networkArgs),
    NETSTATS(Context.NETWORK_STATS_SERVICE, "android.net.INetworkStatsService", SPECIALIZED, SystemServiceProxies::networkArgs),
    POWER(Context.POWER_SERVICE, "android.os.IPowerManager", CALLER_REWRITE, SystemServiceProxies::powerArgs),
    VIBRATOR(Context.VIBRATOR_MANAGER_SERVICE, "android.os.IVibratorManagerService", CALLER_REWRITE, SystemServiceProxies::vibratorArgs),
    SHORTCUT(Context.SHORTCUT_SERVICE, "android.content.pm.IShortcutService", SystemServiceProxies::handleGuestShortcut),
    APPWIDGET(Context.APPWIDGET_SERVICE, "com.android.internal.appwidget.IAppWidgetService", SystemServiceProxies::handleGuestAppWidget),
    DEVICE_POLICY(Context.DEVICE_POLICY_SERVICE, "android.app.admin.IDevicePolicyManager", CALLER_REWRITE),
    LOCALE("locale", "android.app.ILocaleManager", SystemServiceProxies::handleGuestLocale),
    UIMODE(Context.UI_MODE_SERVICE, "android.app.IUiModeManager", SystemServiceProxies::handleGuestUiMode),
    STORAGESTATS(Context.STORAGE_STATS_SERVICE, "android.app.usage.IStorageStatsManager", CALLER_REWRITE),
    MEDIA_ROUTER(Context.MEDIA_ROUTER_SERVICE, "android.media.IMediaRouterService", CALLER_REWRITE),
    LAUNCHERAPPS(Context.LAUNCHER_APPS_SERVICE, "android.content.pm.ILauncherApps", CALLER_REWRITE),
    WALLPAPER(Context.WALLPAPER_SERVICE, "android.app.IWallpaperManager", CALLER_REWRITE),
    BIOMETRIC("biometric", "android.hardware.biometrics.IBiometricService", CALLER_REWRITE),
    AUTH("auth", "android.hardware.biometrics.IAuthService", CALLER_REWRITE),
    FINGERPRINT("fingerprint", "android.hardware.fingerprint.IFingerprintService"),
    CREDENTIAL("credential", "android.credentials.ICredentialManager", CALLER_REWRITE),
    CROSSPROFILEAPPS("crossprofileapps", "android.content.pm.ICrossProfileApps", CALLER_REWRITE),
    RESTRICTIONS(Context.RESTRICTIONS_SERVICE, "android.content.IRestrictionsManager",
            SystemServiceProxies::handleGuestRestrictions),
    GAME("game", "android.app.IGameManagerService", CALLER_REWRITE),
    // Older messenger/connector APIs identify the caller by Binder. Android 17 adds a package.
    NSD(Context.NSD_SERVICE, "android.net.nsd.INsdManager", CALLER_REWRITE),
    NFC(Context.NFC_SERVICE, "android.nfc.INfcAdapter"),
    AUTOFILL("autofill", "android.view.autofill.IAutoFillManager", SystemServiceProxies::handleGuestAutofill),
    MEDIA_SESSION(Context.MEDIA_SESSION_SERVICE, "android.media.session.ISessionManager", CALLER_REWRITE, SystemServiceProxies::mediaSessionArgs),
    AUDIO("audio", "android.media.IAudioService", CALLER_REWRITE),
    ACCOUNT("account", "android.accounts.IAccountManager", CALLER_REWRITE),
    DISPLAY("display", "android.hardware.display.IDisplayManager", CALLER_REWRITE),
    USER("user", "android.os.IUserManager", SystemServiceProxies::handleGuestRestrictions),
    TELECOM("telecom", "com.android.internal.telecom.ITelecomService", CALLER_REWRITE),
    DROPBOX("dropbox", "com.android.internal.os.IDropBoxManagerService", CALLER_REWRITE),
    SENSOR_PRIVACY("sensor_privacy", "android.hardware.ISensorPrivacyManager", CALLER_REWRITE),
    // The manager uses caller AttributionSource. Its legacy package query names a subject.
    BLUETOOTH_MANAGER("bluetooth_manager", "android.bluetooth.IBluetoothManager", CALLER_REWRITE),
    USB("usb", "android.hardware.usb.IUsbManager"),
    PRINT("print", "android.print.IPrintManager"),
    DEVICE_IDENTIFIERS("device_identifiers", "android.os.IDeviceIdentifiersPolicyService"),
    WIFI_AWARE("wifiaware", "android.net.wifi.aware.IWifiAwareManager"),
    WIFI_RTT("wifirtt", "android.net.wifi.rtt.IWifiRttManager"),
    CONTENT("content", "android.content.IContentService"),
    USAGESTATS("usagestats", "android.app.usage.IUsageStatsManager", CALLER_REWRITE),
    ALARM("alarm", "android.app.IAlarmManager", SPECIALIZED, SystemServiceProxies::installAlarm),
    NOTIFY("notification", "android.app.INotificationManager", SPECIALIZED, NotificationProxy::installNotification),
    URI_GRANTS("uri_grants", "android.app.IUriGrantsManager", CALLER_REWRITE,
            com.elegy.container.provider.GuestFileGrants::grantArguments),
    JOB("jobscheduler", "android.app.job.IJobScheduler", SPECIALIZED, SystemServiceProxies::installJobScheduler),
    WINDOW("window", "android.view.IWindowSession", SPECIALIZED, SystemServiceProxies::installWindowSession),
    IMM("input_method", "com.android.internal.view.IInputMethodManager", SPECIALIZED, SystemServiceProxies::installInputMethodManager),
    STORAGE("mount", "android.os.storage.IStorageManager", SPECIALIZED, SystemServiceProxies::installStorageManager),
    CLIPBOARD("clipboard", "android.content.IClipboard", SPECIALIZED, SystemServiceProxies::installClipboard);

    enum Mode { CALLER_REWRITE, GUEST_ISOLATED, SPECIALIZED }

    private interface Installer {
        void install(GuestRuntime rt) throws Exception;
    }

    private interface Arguments {
        Object[] rewrite(GuestRuntime rt, Method method, Object[] args);
    }

    interface Isolation {
        Object handle(GuestRuntime rt, Method method, Object[] args) throws Exception;
    }

    final String service;
    final String descriptor;
    final Mode mode;
    final Isolation isolation;
    private final Installer installer;
    private final Arguments arguments;

    /** Only the slots in the generated platform signature table are caller identities. */
    ServicePolicy(String service, String descriptor) {
        this(service, descriptor, CALLER_REWRITE, null, CallerArguments::rewriteVerified, null);
    }

    ServicePolicy(String service, String descriptor, Mode mode) {
        this(service, descriptor, mode, null, null, null);
    }

    ServicePolicy(String service, String descriptor, Isolation isolation) {
        this(service, descriptor, GUEST_ISOLATED, isolation, null, null);
    }

    ServicePolicy(String service, String descriptor, Mode mode, Arguments extraArgs) {
        this(service, descriptor, mode, null,
                (rt, method, args) -> extraArgs.rewrite(rt, method, CallerArguments.rewrite(rt, method, args)), null);
    }

    ServicePolicy(String service, String descriptor, Mode mode, Installer installer) {
        this(service, descriptor, mode, null, null, installer);
    }

    ServicePolicy(String service, String descriptor, Mode mode, Isolation isolation,
                  Arguments arguments, Installer installer) {
        this.service = service;
        this.descriptor = descriptor;
        this.mode = mode;
        this.isolation = isolation;
        this.arguments = arguments == null ? CallerArguments::rewrite : arguments;
        this.installer = installer;
    }

    Object[] callerArgs(GuestRuntime rt, Method method, Object[] args) {
        return arguments.rewrite(rt, method, args);
    }

    void install(GuestRuntime rt) {
        if (installer == null) {
            SystemServiceProxies.installContextService(rt, this);
            return;
        }
        try {
            installer.install(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus(name(), false, DiagRecorder.describe(t));
            Log.e("Container", "PROXY_" + name() + "_FAIL", t);
        }
    }
}
