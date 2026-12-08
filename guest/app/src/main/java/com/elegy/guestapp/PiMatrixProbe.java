package com.elegy.guestapp;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/** PendingIntent 矩阵：NO_CREATE/cancel、UPDATE_CURRENT、跨进程目标。 */
public final class PiMatrixProbe {

    private PiMatrixProbe() {
    }

    private static Intent base(Context ctx, String mode) {
        Intent i = new Intent();
        i.setClassName(ctx.getPackageName(), "com.elegy.guestapp.PiTargetActivity");
        i.putExtra("mode", mode);
        return i;
    }

    public static void run(Context ctx, String tag) {
        try {
            Intent nc = base(ctx, "nocreate");
            PendingIntent before = PendingIntent.getActivity(ctx, 201, nc,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent created = PendingIntent.getActivity(ctx, 201, nc,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            PendingIntent after = PendingIntent.getActivity(ctx, 201, nc,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            created.cancel();
            PendingIntent afterCancel = PendingIntent.getActivity(ctx, 201, nc,
                    PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_IMMUTABLE);
            Log.i("GuestApp", tag + "_NOCREATE before=" + (before != null)
                    + " after=" + (after != null) + " afterCancel=" + (afterCancel != null));

            Intent up = base(ctx, "update");
            up.putExtra("v", "1");
            PendingIntent.getActivity(ctx, 202, up,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            up.putExtra("v", "2");
            PendingIntent p2 = PendingIntent.getActivity(ctx, 202, up,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            p2.send();
            Log.i("GuestApp", tag + "_UPDATE sent");

            Intent remote = new Intent();
            remote.setClassName(ctx.getPackageName(), "com.elegy.guestapp.RemoteActivity");
            remote.putExtra("remote_extra", "pi-cross");
            PendingIntent pr = PendingIntent.getActivity(ctx, 203, remote,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            pr.send();
            Log.i("GuestApp", tag + "_REMOTE sent");
        } catch (Throwable t) {
            Log.e("GuestApp", tag + "_FAIL", t);
        }
    }
}
