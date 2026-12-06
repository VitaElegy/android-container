package com.elegy.container.stub;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;

import com.elegy.container.guest.GuestBroadcast;
import com.elegy.container.guest.GuestRuntime;

/** Non-exported slot entry points for system delivery of guest broadcast PendingIntents. */
public abstract class StubPendingReceiver extends BroadcastReceiver {
    @Override
    public final void onReceive(Context context, Intent outer) {
        GuestRuntime rt = GuestRuntime.get();
        if (rt == null || outer == null) return;
        outer.setExtrasClassLoader(rt.cl);
        if (!rt.pkg.equals(outer.getStringExtra("_c_pi_pkg"))
                || !rt.pendingBroadcastToken.equals(outer.getStringExtra("_c_pi_sender"))
                || !rt.isPendingIntentTarget(outer)) {
            return;
        }
        String cls = outer.getStringExtra("_c_pi_receiver");
        Intent real = new Intent(outer);
        real.setComponent(cls == null ? null : new ComponentName(rt.pkg, cls));
        real.setPackage(rt.pkg);
        real.setIdentifier(outer.getStringExtra("_c_pi_orig_id"));
        Bundle extras = real.getExtras();
        if (extras != null) {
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
