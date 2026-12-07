package com.elegy.container.stub;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.core.SystemRecordLock;
import com.elegy.container.guest.GuestBroadcast;
import com.elegy.container.guest.GuestRuntime;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Non-exported slot entry points for system delivery of guest broadcast PendingIntents. */
public abstract class StubPendingReceiver extends BroadcastReceiver {
    private static final long TIMEOUT_MS = 7_000;
    private static final ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(32));

    @Override public final void onReceive(Context context, Intent outer) {
        if (outer == null) return;
        if (this instanceof Router) {
            async(deadline -> {
                Intent delivery = recover(context, outer);
                if (delivery != null && SystemClock.elapsedRealtime() < deadline)
                    context.sendBroadcast(delivery);
            });
            return;
        }
        GuestRuntime rt = GuestRuntime.get();
        if (rt == null) return;
        outer.setExtrasClassLoader(rt.cl);
        if (!rt.pkg.equals(outer.getStringExtra("_c_pi_pkg")) || !rt.isPendingIntentTarget(outer)) return;
        String id = outer.getStringExtra(RegistryProvider.EXTRA_DISPATCH_ID);
        if (id != null) {
            async(deadline -> {
                Bundle in = new Bundle();
                in.putString(RegistryProvider.EXTRA_DISPATCH_ID, id);
                in.putString("operation", RegistryProvider.M_BROADCAST_ROUTE);
                in.putInt("slot", rt.slot);
                in.putInt("generation", rt.generation);
                Bundle receipt = RegistryProvider.callFromSlot(context, RegistryProvider.M_REDEEM_DISPATCH, null, in);
                if (receipt == null || !receipt.getBoolean("ok") || SystemClock.elapsedRealtime() >= deadline
                        || rt != GuestRuntime.get() || !rt.components.enabled(receipt.getString("cls"))) return;
                deliver(rt, outer, receipt.getBoolean("implicit") ? null : receipt.getString("cls"));
            });
        } else if (rt.pendingBroadcastToken.equals(outer.getStringExtra("_c_pi_sender"))) {
            // Already-issued warm PIs have only the original runtime's capability.
            deliver(rt, outer, outer.getStringExtra("_c_pi_receiver"));
        }
    }

    /** All newly minted broadcast PIs enter via host main, independent of the old physical slot. */
    public static final class Router extends StubPendingReceiver {}

    static Intent recover(Context context, Intent outer) throws Exception {
        // AMS may deliver an updated PI before getIntentSender returns to its creator.
        // Wait for the creator's registration transaction, then release before loading the guest.
        SystemRecordLock.BROADCASTS.run(() -> null);
        Bundle in = new Bundle();
        in.putString("pkg", outer.getStringExtra("_c_pi_pkg"));
        in.putString("cls", outer.getStringExtra("_c_pi_receiver"));
        in.putString("ticket", outer.getStringExtra("_c_pi_ticket"));
        int flags = outer.getIntExtra("_c_pi_flags", 0);
        if ((flags & PendingIntent.FLAG_ONE_SHOT) == 0) {
            Intent filter = outer.getParcelableExtra("_c_pi_filter");
            if (filter == null || filter.getSelector() != null
                    || !new ComponentName(context, Router.class).equals(filter.getComponent())) return null;
            flags &= ~(PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_UPDATE_CURRENT);
            String feature = outer.getStringExtra("_c_pi_feature");
            Context creator = feature == null ? context : context.createAttributionContext(feature);
            PendingIntent active = PendingIntent.getBroadcast(creator, outer.getIntExtra("_c_pi_request", 0),
                    filter.cloneFilter(), flags | PendingIntent.FLAG_NO_CREATE);
            if (active == null) return null;
            android.os.Parcel parcel = android.os.Parcel.obtain();
            try {
                PendingIntent.writePendingIntentOrNullToParcel(active, parcel);
                parcel.setDataPosition(0);
                in.putBinder("activeSender", parcel.readStrongBinder());
            } finally {
                parcel.recycle();
            }
        }
        in.putBoolean("implicit", outer.getBooleanExtra("_c_pi_implicit", false));
        Bundle ready = HostControl.call(context, RegistryProvider.M_BROADCAST_ROUTE, in);
        if (ready == null || !ready.getBoolean("ok") || ready.getString(RegistryProvider.EXTRA_DISPATCH_ID) == null
                || ready.getString("contentDigest") == null) return null;
        int slot = ready.getInt("slot", -1);
        if (slot < 0 || slot >= RegistryProvider.SLOT_COUNT || ready.getInt("generation") <= 0
                || ready.getInt("pid") <= 0) return null;
        Intent delivery = new Intent(outer);
        delivery.setClassName(context.getPackageName(), StubPendingReceiver.class.getName() + "$P" + slot);
        delivery.removeExtra("_c_pi_ticket");
        delivery.removeExtra("_c_pi_filter");
        delivery.putExtra("_c_pi_digest", ready.getString("contentDigest"));
        delivery.putExtra(RegistryProvider.EXTRA_DISPATCH_ID, ready.getString(RegistryProvider.EXTRA_DISPATCH_ID));
        delivery.putExtra("_c_pi_gen", ready.getInt("generation"));
        delivery.putExtra("_c_pi_pid", ready.getInt("pid"));
        return delivery;
    }

    private interface Delivery {
        void run(long deadline) throws Exception;
    }

    private void async(Delivery work) {
        long deadline = SystemClock.elapsedRealtime() + TIMEOUT_MS;
        PendingResult pending = goAsync();
        Handler main = new Handler(Looper.getMainLooper());
        AtomicBoolean finished = new AtomicBoolean();
        Runnable finish = () -> {
            if (finished.compareAndSet(false, true) && pending != null) pending.finish();
        };
        main.postDelayed(finish, TIMEOUT_MS);
        try {
            workers.execute(() -> {
                try {
                    if (SystemClock.elapsedRealtime() < deadline) work.run(deadline);
                } catch (Exception ex) {
                    Log.w("Container", "Pending broadcast unavailable", ex);
                } finally {
                    main.removeCallbacks(finish);
                    main.post(finish);
                }
            });
        } catch (RejectedExecutionException busy) {
            main.removeCallbacks(finish);
            finish.run();
            Log.w("Container", "Pending broadcast workers busy");
        }
    }

    private static void deliver(GuestRuntime rt, Intent outer, String cls) {
        Intent real = new Intent(outer);
        real.removeExtra(RegistryProvider.EXTRA_DISPATCH_ID);
        real.setComponent(cls == null ? null : new ComponentName(rt.pkg, cls));
        real.setPackage(rt.pkg);
        if (outer.getBooleanExtra("_c_pi_restore_type", false))
            real.setDataAndType(real.getData(), outer.getStringExtra("_c_pi_type"));
        real.setIdentifier(outer.getStringExtra("_c_pi_orig_id"));
        Bundle extras = real.getExtras();
        if (extras != null) {
            Bundle payload = extras.getBundle("_c_pi_payload");
            if (payload != null) {
                payload.setClassLoader(rt.cl);
                extras.putAll(payload);
            }
            extras.keySet().removeIf(k -> k != null && k.startsWith("_c_"));
            real.replaceExtras(extras);
        }
        // Only reached through a private physical receiver and a live slot/generation.
        real.putExtra("_c_sender_pkg", rt.pkg);
        real.putExtra("_c_sender_token", rt.senderToken);
        GuestBroadcast.dispatchLocal(rt, real);
    }

    public static final class P0 extends StubPendingReceiver {}
    public static final class P1 extends StubPendingReceiver {}
    public static final class P2 extends StubPendingReceiver {}
    public static final class P3 extends StubPendingReceiver {}
    public static final class P4 extends StubPendingReceiver {}
    public static final class P5 extends StubPendingReceiver {}
    public static final class P6 extends StubPendingReceiver {}
    public static final class P7 extends StubPendingReceiver {}
}
