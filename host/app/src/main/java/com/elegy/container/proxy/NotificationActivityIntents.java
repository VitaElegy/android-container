package com.elegy.container.proxy;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;

import com.elegy.container.ContainerApp;
import com.elegy.container.core.GuestPendingActivity;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.guest.GuestRuntime;

/** AMS owns PendingIntent identity. Remember only activity senders minted through our hook. */
final class NotificationActivityIntents {
    private static final java.util.LinkedHashMap<IBinder, Entry> entries =
            new java.util.LinkedHashMap<>(32, 0.75f, true) {
                @Override protected boolean removeEldestEntry(
                        java.util.Map.Entry<IBinder, NotificationActivityIntents.Entry> entry) {
                    return size() > 1024;
                }
            };

    private static final class Entry {
        final String id = java.util.UUID.randomUUID().toString();
        final int requestCode, flags;
        Intent[] stubs;
        final java.util.Map<String, Bundle> tickets = new java.util.HashMap<>();
        PendingIntent original;
        PendingIntent notification;
        Entry(Intent[] stubs, int requestCode, int flags) {
            this.stubs = stubs;
            this.requestCode = requestCode;
            this.flags = flags;
        }
    }

    static synchronized void remember(GuestRuntime rt, String name, Object[] args, Object sender) {
        if (!("getIntentSender".equals(name) || "getIntentSenderWithFeature".equals(name))
                || !(sender instanceof IInterface) || !Integer.valueOf(2).equals(args[0])) return;
        for (int i = 1; i + 2 < args.length; i++) {
            if (!(args[i] instanceof Intent[])) continue;
            Intent[] intents = (Intent[]) args[i];
            IBinder key = ((IInterface) sender).asBinder();
            int flags = (int) args[i + 2];
            Entry entry = entries.get(key);
            if (entry != null && (flags & PendingIntent.FLAG_UPDATE_CURRENT) == 0) return;
            Intent[] stubs = new Intent[intents.length];
            if (stubs.length == 0) return;
            for (int j = 0; j < stubs.length; j++) {
                Intent stub = intents[j];
                if (stub == null || logicalClass(stub) == null || stub.getComponent() == null
                        || !rt.hostPkg.equals(stub.getComponent().getPackageName())
                        || !stub.getComponent().getClassName().startsWith(rt.hostPkg + ".stub.slot.P")
                        || (!rt.pkg.equals(stub.getStringExtra("_c_fb_pkg"))
                            && !rt.pkg.equals(stub.getStringExtra("_c_pkg")))) {
                    if (entry != null && entry.notification != null) entry.notification.cancel();
                    entries.remove(key);
                    return;
                }
                stubs[j] = new Intent(stub);
            }
            if (entry == null && (flags & PendingIntent.FLAG_NO_CREATE) == 0) {
                entries.put(key, new Entry(stubs, (int) args[i - 1], flags));
            } else if (entry != null) {
                entry.stubs = stubs;
                if (entry.original != null) wrapper(rt, entry);
            }
            return;
        }
    }

    private static String logicalClass(Intent stub) {
        String cls = stub.getStringExtra("_c_fb_cls");
        return cls != null ? cls : stub.getStringExtra("_c_cls");
    }

    static synchronized PendingIntent forNotification(GuestRuntime rt, PendingIntent original) {
        if (original == null || !original.isActivity()) return original;
        Parcel parcel = Parcel.obtain();
        IBinder key;
        try {
            PendingIntent.writePendingIntentOrNullToParcel(original, parcel);
            parcel.setDataPosition(0);
            key = parcel.readStrongBinder();
        } finally { parcel.recycle(); }
        Entry entry = entries.get(key);
        if (entry == null) return original;
        entry.original = original;
        return wrapper(rt, entry);
    }

    private static PendingIntent wrapper(GuestRuntime rt, Entry entry) {
        Intent copy = new Intent(ContainerApp.get(), GuestPendingActivity.class);
        copy.setIdentifier(entry.id);
        copy.putExtra("pkg", rt.pkg);
        copy.putExtra("original", entry.original);
        java.util.ArrayList<Intent> stack = new java.util.ArrayList<>(entry.stubs.length);
        try {
            for (Intent stub : entry.stubs) {
                String cls = logicalClass(stub);
                Bundle receipt = entry.tickets.get(cls);
                if (receipt == null) {
                    Bundle args = new Bundle();
                    args.putString("pkg", rt.pkg);
                    args.putString("process", rt.ai.processName);
                    args.putInt("callerSlot", rt.slot);
                    args.putInt("callerGeneration", rt.generation);
                    args.putString("cls", cls);
                    receipt = RegistryProvider.callFromSlot(rt.appContext,
                            RegistryProvider.M_NOTIFICATION_TICKET, null, args);
                    if (receipt == null || !receipt.getBoolean("ok")) throw new SecurityException("Ticket denied");
                    entry.tickets.put(cls, receipt);
                }
                stack.add(new Intent(stub).putExtra("_c_route_cls", cls)
                        .putExtra("_c_route_ticket", receipt.getString("ticket"))
                        .putExtra("_c_target_digest", receipt.getString("contentDigest")));
            }
        } catch (android.os.RemoteException | RuntimeException unavailable) {
            if (entry.notification != null) entry.notification.cancel();
            android.util.Log.w("Container", "Notification recovery registration unavailable");
            return entry.original;
        }
        copy.putParcelableArrayListExtra("activities", stack);
        copy.putExtra("request", entry.requestCode);
        int identityFlags = entry.flags & ~(PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_UPDATE_CURRENT
                | PendingIntent.FLAG_CANCEL_CURRENT);
        copy.putExtra("identityFlags", identityFlags);
        entry.notification = PendingIntent.getActivity(ContainerApp.get(), 0, copy,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT
                        | (identityFlags & PendingIntent.FLAG_ONE_SHOT));
        return entry.notification;
    }
}
