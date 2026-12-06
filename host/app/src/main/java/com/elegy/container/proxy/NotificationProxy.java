package com.elegy.container.proxy;

import com.elegy.container.diag.DiagRecorder;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationChannelGroup;
import android.app.NotificationManager;
import android.graphics.drawable.Icon;
import android.util.Log;
import android.widget.RemoteViews;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.util.List;

final class NotificationProxy implements InvocationHandler {

    private static final String TAG = "Container";
    private final GuestRuntime mRt;
    private final Object mBase;

    private final java.util.Set<android.util.Pair<String, Integer>> mActiveNotifs =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    NotificationProxy(GuestRuntime rt, Object base) {
        mRt = rt;
        mBase = base;
    }

    static void installNotification(GuestRuntime rt) throws Exception {
        if (com.elegy.container.core.DebugFlags.on("debug.container.nonotify")) {
            DiagRecorder.recordProxyStatus("NOTIFY", false, "by debug.container.nonotify");
            GuestRuntime.log("PROXY_NOTIFY skipped by debug.container.nonotify");
            return;
        }
        Class<?> binderCls = Class.forName("android.os.IBinder");
        Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "notification");
        if (binder == null) {
            throw new IllegalStateException("notification service null");
        }
        Class<?> stub = Class.forName("android.app.INotificationManager$Stub");
        Object base = stub.getMethod("asInterface", binderCls).invoke(null, binder);
        Object proxy = ProxySupport.newProxy("android.app.INotificationManager",
                new NotificationProxy(rt, base));
        boolean cached = ProxySupport.replaceCachedService("notification", binder, proxy, "android.app.INotificationManager");
        DiagRecorder.recordProxyStatus("NOTIFY", cached, "ServiceManager.sCache unavailable");
        try {
            java.lang.reflect.Field f = Class.forName("android.app.NotificationManager")
                    .getDeclaredField("sService");
            f.setAccessible(true);
            f.set(null, null);
            GuestRuntime.log("PROXY_NOTIFY cleared NotificationManager.sService");
        } catch (Throwable ignored) {
        }
        GuestRuntime.log("PROXY_NOTIFY installed base=" + base.getClass().getName());
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if ("cancelAllNotifications".equals(name)) {
            int userId = 0;
            if (args != null) {
                for (Object a : args) {
                    if (a instanceof Integer) {
                        userId = (Integer) a;
                    }
                }
            }
            int cancelled = mActiveNotifs.isEmpty() ? 0 : cancelTracked(userId);
            Log.i(TAG, "GUEST_NOTIFY_CANCEL_ALL scoped=" + cancelled);
            return null;
        }
        boolean rewritten = rewriteNotifications(name, args);
        Object[] translated = CallerArguments.rewrite(mRt, method, args);
        if ("getNotificationChannelGroup".equals(name) || "deleteNotificationChannelGroup".equals(name)) {
            translated = ProxySupport.callerPackageArgs(mRt, method, translated, 0);
        }
        rewritten |= translated != args;
        args = translated;
        if (rewritten) ProxySupport.logRewrite(mRt, name, args);
        Object result = ProxySupport.invoke(mBase, method, args);
        trackNotification(name, args);
        if ("getNotificationChannel".equals(name) && result instanceof NotificationChannel) {
            return guestChannel((NotificationChannel) result);
        }
        if ("getNotificationChannels".equals(name) && result != null) {
            return mapChannels(result, false);
        }
        if ("getNotificationChannelGroup".equals(name) && result instanceof NotificationChannelGroup) {
            return guestGroup((NotificationChannelGroup) result);
        }
        if ("getNotificationChannelGroups".equals(name) && result != null) {
            List<?> list = (List<?>) HiddenApi.call(result, null, "getList", new Class<?>[0]);
            List<NotificationChannelGroup> groups = new java.util.ArrayList<>(list.size());
            for (Object group : list) groups.add(guestGroup((NotificationChannelGroup) group));
            return result.getClass().getConstructor(List.class).newInstance(groups);
        }
        return result;
    }

    private NotificationChannelGroup guestGroup(NotificationChannelGroup group) throws Exception {
        NotificationChannelGroup copy = ProxySupport.copyParcelable(group, NotificationChannelGroup.CREATOR);
        List<NotificationChannel> channels = new java.util.ArrayList<>();
        for (NotificationChannel channel : copy.getChannels()) {
            NotificationChannel guest = guestChannel(channel);
            if (guest != null) channels.add(guest);
        }
        HiddenApi.call(copy, null, "setChannels", new Class<?>[]{List.class}, channels);
        return copy;
    }

    private static String channelId(GuestRuntime rt, String id) {
        String prefix = rt.pkg + ":";
        return id == null || id.startsWith(prefix) ? id : prefix + id;
    }

    private NotificationChannel guestChannel(NotificationChannel source) throws Exception {
        String prefix = mRt.pkg + ":";
        if (!source.getId().startsWith(prefix)) return null;
        NotificationChannel copy = ProxySupport.copyParcelable(source, NotificationChannel.CREATOR);
        HiddenApi.setField(copy, "mId", source.getId().substring(prefix.length()));
        return copy;
    }

    private Object mapChannels(Object slice, boolean outbound) throws Exception {
        List<?> list = (List<?>) HiddenApi.call(slice, null, "getList", new Class<?>[0]);
        List<NotificationChannel> channels = new java.util.ArrayList<>(list.size());
        for (Object item : list) {
            NotificationChannel source = (NotificationChannel) item;
            NotificationChannel dest;
            if (outbound) {
                dest = ProxySupport.copyParcelable(source, NotificationChannel.CREATOR);
                HiddenApi.setField(dest, "mId", channelId(mRt, source.getId()));
            } else {
                dest = guestChannel(source);
            }
            if (dest != null) channels.add(dest);
        }
        java.lang.reflect.Constructor<?> ctor = slice.getClass().getDeclaredConstructor(List.class);
        ctor.setAccessible(true);
        return ctor.newInstance(channels);
    }

    /** Both INM and AMS only see a host-renderable copy, never the guest's object. */
    static Notification sanitizeNotification(GuestRuntime rt, Notification original, boolean foreground)
            throws Exception {
        Notification copy = original.clone();
        String originalId = original.getChannelId();
        String id = channelId(rt, originalId);
        if (foreground) {
            if (originalId == null || originalId.isEmpty()) id = channelId(rt, "__container_fgs");
            NotificationManager nm = rt.appContext.getSystemService(NotificationManager.class);
            if (nm.getNotificationChannel(id) == null) {
                nm.createNotificationChannel(new NotificationChannel(
                        id, rt.pkg, NotificationManager.IMPORTANCE_LOW));
            }
        }
        sanitizeNotificationCopy(rt, copy, id);
        return copy;
    }

    @SuppressWarnings("deprecation") // Clear legacy custom views on the copy as well.
    private static void sanitizeNotificationCopy(GuestRuntime rt, Notification copy, String id) throws Exception {
        try {
            copy.contentIntent = NotificationActivityIntents.forNotification(rt, copy.contentIntent);
        } catch (RuntimeException unavailable) {
            Log.w(TAG, "Notification recovery registration unavailable");
        }
        if (id != null) HiddenApi.setField(copy, "mChannelId", id);
        Icon icon = copy.getSmallIcon();
        if (icon == null || unrenderableIcon(rt, icon)) {
            HiddenApi.setField(copy, "mSmallIcon",
                    Icon.createWithResource("android", android.R.drawable.ic_dialog_info));
            copy.icon = android.R.drawable.ic_dialog_info;
        }
        Icon large = copy.getLargeIcon();
        if (unrenderableIcon(rt, large)) {
            HiddenApi.setField(copy, "mLargeIcon", null);
            copy.largeIcon = null;
            if (copy.extras != null) copy.extras.remove(Notification.EXTRA_LARGE_ICON);
        }
        if (copy.extras != null && unrenderableIcon(rt, copy.extras.get(Notification.EXTRA_LARGE_ICON_BIG))) {
            copy.extras.remove(Notification.EXTRA_LARGE_ICON_BIG);
        }
        if (unsafeView(rt, copy.contentView)) copy.contentView = null;
        if (unsafeView(rt, copy.bigContentView)) copy.bigContentView = null;
        if (unsafeView(rt, copy.headsUpContentView)) copy.headsUpContentView = null;
        if (unsafeView(rt, copy.tickerView)) copy.tickerView = null;
        if (copy.extras != null) {
            // SystemUI's recoverBuilder otherwise tries to create a resource context
            // from the uninstalled guest ApplicationInfo embedded by Notification.Builder.
            Object app = copy.extras.getParcelable("android.appInfo");
            if (app instanceof android.content.pm.ApplicationInfo
                    && !canRenderPackage(rt, ((android.content.pm.ApplicationInfo) app).packageName)) {
                copy.extras.remove("android.appInfo");
            }
        }
        if (copy.publicVersion != null) sanitizeNotificationCopy(rt, copy.publicVersion, id);
    }

    private static boolean unrenderableIcon(GuestRuntime rt, Object value) {
        if (!(value instanceof Icon)) return false;
        Icon icon = (Icon) value;
        return icon.getType() == Icon.TYPE_RESOURCE && !canRenderPackage(rt, icon.getResPackage());
    }

    private static boolean canRenderPackage(GuestRuntime rt, String pkg) {
        return rt.hostPkg.equals(pkg) || "android".equals(pkg);
    }

    private static boolean unsafeView(GuestRuntime rt, RemoteViews view) {
        return view != null && !canRenderPackage(rt, view.getPackage());
    }

    private boolean rewriteNotifications(String name, Object[] args) throws Exception {
        if (args == null || args.length == 0) return false;
        if (("getNotificationChannel".equals(name) || "deleteNotificationChannel".equals(name))
                && args[args.length - 1] instanceof String) {
            args[args.length - 1] = channelId(mRt, (String) args[args.length - 1]);
            return true;
        }
        if ("createNotificationChannels".equals(name) && args.length >= 2 && args[1] != null) {
            args[1] = mapChannels(args[1], true);
            return true;
        }
        int tagIndex = notificationTagIndex(name, args);
        if (tagIndex < 0 || args.length <= tagIndex + 1 || !(args[tagIndex + 1] instanceof Integer)
                || (args[tagIndex] != null && !(args[tagIndex] instanceof String))) return false;
        String tag = (String) args[tagIndex];
        String prefix = mRt.pkg + ":";
        if (tag == null) {
            args[tagIndex] = prefix + "~"; // Don't alias null with a literal tag.
        } else if (!tag.startsWith(prefix)) {
            args[tagIndex] = prefix + (tag.startsWith("~") ? "~" : "") + tag;
        }
        if ("enqueueNotificationWithTag".equals(name)) {
            for (int i = tagIndex + 2; i < args.length; i++) {
                if (args[i] instanceof Notification) {
                    args[i] = sanitizeNotification(mRt, (Notification) args[i], false);
                    break;
                }
            }
        }
        return true;
    }

    private static int notificationTagIndex(String name, Object[] args) {
        if ("enqueueNotificationWithTag".equals(name)) return 2;
        if ("cancelNotificationWithTag".equals(name)) return args.length >= 5 ? 2 : 1;
        return -1;
    }

    private void trackNotification(String name, Object[] args) {
        if (args == null) return;
        int index = notificationTagIndex(name, args);
        if (index < 0 || args.length <= index + 1 || !(args[index] instanceof String)
                || !(args[index + 1] instanceof Integer)) return;
        android.util.Pair<String, Integer> key =
                android.util.Pair.create((String) args[index], (Integer) args[index + 1]);
        if ("enqueueNotificationWithTag".equals(name)) mActiveNotifs.add(key);
        else mActiveNotifs.remove(key);
    }

    private int cancelTracked(int userId) {
        int n = 0;
        for (android.util.Pair<String, Integer> key
                : new java.util.ArrayList<>(mActiveNotifs)) {
            try {
                for (Method cand : mBase.getClass().getMethods()) {
                    if (!"cancelNotificationWithTag".equals(cand.getName())) continue;
                    Class<?>[] pt = cand.getParameterTypes();
                    if (java.util.Arrays.equals(pt, new Class<?>[]{
                            String.class, String.class, String.class, int.class, int.class})) {
                        cand.invoke(mBase, mRt.hostPkg, mRt.hostPkg, key.first, key.second, userId);
                    } else if (java.util.Arrays.equals(pt, new Class<?>[]{
                            String.class, String.class, int.class, int.class})) {
                        cand.invoke(mBase, mRt.hostPkg, key.first, key.second, userId);
                    } else {
                        continue;
                    }
                    mActiveNotifs.remove(key);
                    n++;
                    break;
                }
            } catch (Throwable t) {
                Log.w(TAG, "GUEST_NOTIFY_CANCEL_FAIL " + key.first, t);
            }
        }
        return n;
    }
}
