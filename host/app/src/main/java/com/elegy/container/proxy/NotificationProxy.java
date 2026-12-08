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
        Class<?>[] types = method.getParameterTypes();
        int[] strings = stringSlots(types);
        if ("cancelAllNotifications".equals(name)) {
            int user = SystemServiceProxies.uniqueParameter(types, int.class);
            int cancelled = 0;
            if (strings.length == 1 && user >= 0 && SystemServiceProxies.selfPackage(mRt, args, strings[0])
                    && mRt.isCurrentUser((Integer) args[user])) {
                cancelled = mActiveNotifs.isEmpty() ? 0 : cancelTracked((Integer) args[user]);
            }
            Log.i(TAG, "GUEST_NOTIFY_CANCEL_ALL scoped=" + cancelled);
            return null;
        }

        boolean post = name.equals("enqueueNotificationWithTag");
        boolean cancel = name.equals("cancelNotificationWithTag");
        int tag = (post || cancel) && strings.length >= 2 ? strings[strings.length - 1] : -1;
        int notification = SystemServiceProxies.uniqueParameter(types, Notification.class);
        int channelSlice = sliceParameter(types);
        int packages = packageCount(name, strings.length);
        // Never send raw IDs or an unsanitized Notification through an unknown scoped overload.
        if (requiresScope(name) && (packages == 0
                || ((post || cancel) && (tag + 1 >= types.length || types[tag + 1] != int.class
                    || (post && notification <= tag + 1)))
                || (name.equals("createNotificationChannels") && channelSlice < 0))) {
            Log.w(TAG, "GUEST_NOTIFY unsupported signature " + name);
            return emptyResult(method);
        }
        if (args == null || args.length == 0) return ProxySupport.invoke(mBase, method, args);

        // Translate only the package roles. IDs, tags, conversation IDs and attribution tags
        // can be identical to the guest package without expressing a caller identity.
        Object[] translated = args;
        boolean self = packages > 0;
        for (int i = 0; i < packages; i++) {
            self &= SystemServiceProxies.selfPackage(mRt, args, strings[i]);
            translated = ProxySupport.callerPackageArgs(mRt, method, translated, strings[i]);
        }
        translated = CallerArguments.rewrite(mRt, method, translated);
        Object[] scoped = rewriteNotifications(name, translated, strings, tag, notification, channelSlice);
        if (scoped != args) ProxySupport.logRewrite(mRt, name, scoped);

        Object result;
        try {
            result = ProxySupport.invoke(mBase, method, scoped);
        } catch (SecurityException | IllegalArgumentException rejected) {
            if (!self || !isOptionalNotificationCall(name)) throw rejected;
            // The OS still denied the operation. Do not retry with a different identity,
            // record a rejected post, or return a successful permission result.
            Log.i(TAG, "GUEST_NOTIFY rejected " + name + " " + rejected.getClass().getSimpleName());
            return emptyResult(method);
        }
        if (post || cancel) trackNotification(post, scoped, tag);
        if (("getNotificationChannel".equals(name) || "getConversationNotificationChannel".equals(name))
                && result instanceof NotificationChannel) {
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

    private static int[] stringSlots(Class<?>[] types) {
        int[] slots = new int[types.length];
        int count = 0;
        for (int i = 0; i < types.length; i++) if (types[i] == String.class) slots[count++] = i;
        return java.util.Arrays.copyOf(slots, count);
    }

    private static int sliceParameter(Class<?>[] types) {
        int index = -1;
        for (int i = 0; i < types.length; i++) {
            if (!types[i].getName().equals("android.content.pm.ParceledListSlice")) continue;
            if (index >= 0) return -1;
            index = i;
        }
        return index;
    }

    private static int packageCount(String name, int strings) {
        return switch (name) {
            case "enqueueNotificationWithTag", "getNotificationChannel" -> strings == 3 ? 2 : 0;
            case "cancelNotificationWithTag" -> strings == 2 || strings == 3 ? strings - 1 : 0;
            case "getConversationNotificationChannel" -> strings == 4 ? 2 : 0;
            case "getNotificationChannels" -> strings == 2 ? 2 : 0;
            case "getNotificationChannelGroup", "deleteNotificationChannel", "deleteNotificationChannelGroup" ->
                    strings == 2 ? 1 : 0;
            case "createNotificationChannels", "createNotificationChannelGroups", "getNotificationChannelGroups",
                 "enqueueToast", "enqueueTextToast", "cancelToast", "finishToken", "areNotificationsEnabled",
                 "getPackageImportance", "areBubblesAllowed", "canBePromoted", "isPackagePaused" -> strings == 1 ? 1 : 0;
            default -> 0;
        };
    }

    private static boolean requiresScope(String name) {
        return switch (name) {
            case "enqueueNotificationWithTag", "cancelNotificationWithTag", "getNotificationChannel",
                 "getConversationNotificationChannel", "deleteNotificationChannel", "createNotificationChannels",
                 "getNotificationChannels", "getNotificationChannelGroup", "getNotificationChannelGroups",
                 "deleteNotificationChannelGroup" -> true;
            default -> false;
        };
    }

    private static boolean isOptionalNotificationCall(String name) {
        return requiresScope(name) || switch (name) {
            case "createNotificationChannelGroups", "enqueueToast", "enqueueTextToast", "cancelToast", "finishToken",
                 "areNotificationsEnabled", "areBubblesAllowed", "canBePromoted" -> true;
            default -> false;
        };
    }

    private static Object emptyResult(Method method) throws Exception {
        Class<?> type = method.getReturnType();
        if (type == boolean.class) return false;
        if (type.getName().equals("android.content.pm.ParceledListSlice")) {
            return ProxySupport.parceledSlice(java.util.Collections.emptyList(), type);
        }
        return null; // void, channel or channel group on the scoped AIDL methods.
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
        String parent = source.getParentChannelId();
        if (parent != null && parent.startsWith(prefix)) {
            copy.setConversationId(parent.substring(prefix.length()), source.getConversationId());
        }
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
                if (source.getParentChannelId() != null) {
                    dest.setConversationId(channelId(mRt, source.getParentChannelId()), source.getConversationId());
                }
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

    private Object[] rewriteNotifications(String name, Object[] args, int[] strings, int tagIndex,
                                          int notification, int channelSlice) throws Exception {
        int channel = switch (name) {
            case "getNotificationChannel", "getConversationNotificationChannel" -> strings[2];
            case "deleteNotificationChannel" -> strings[1];
            default -> -1;
        };
        if (channel >= 0 && args[channel] instanceof String id) {
            Object[] copy = args.clone();
            copy[channel] = channelId(mRt, id);
            return copy;
        }
        if ("createNotificationChannels".equals(name) && args[channelSlice] != null) {
            Object[] copy = args.clone();
            copy[channelSlice] = mapChannels(args[channelSlice], true);
            return copy;
        }
        if (tagIndex < 0) return args;
        Object[] copy = args.clone();
        String tag = (String) args[tagIndex];
        String prefix = mRt.pkg + ":";
        if (tag == null) {
            copy[tagIndex] = prefix + "~"; // Don't alias null with a literal tag.
        } else if (!tag.startsWith(prefix)) {
            copy[tagIndex] = prefix + (tag.startsWith("~") ? "~" : "") + tag;
        }
        if ("enqueueNotificationWithTag".equals(name) && args[notification] instanceof Notification original) {
            copy[notification] = sanitizeNotification(mRt, original, false);
        }
        return copy;
    }

    private void trackNotification(boolean post, Object[] args, int index) {
        android.util.Pair<String, Integer> key =
                android.util.Pair.create((String) args[index], (Integer) args[index + 1]);
        if (post) mActiveNotifs.add(key);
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
