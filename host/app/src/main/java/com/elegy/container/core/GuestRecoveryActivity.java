package com.elegy.container.core;

import android.app.Activity;
import android.app.Application;
import android.app.ApplicationExitInfo;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.elegy.container.diag.SlotExitInfo;
import com.elegy.container.guest.GuestRuntime;

import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.function.BooleanSupplier;

/** Non-exported foreground trampoline. Only the host main process can redeem the old route. */
public final class GuestRecoveryActivity extends Activity {
    private static final Executor WORK = Executors.newSingleThreadExecutor();
    private static final String ROUTE = "restartRoute";
    private static final String TASK = "restartTask";

    /** Called in a clean slot. Do not request slot auth or start a new task here. */
    public static boolean forwardIfSelfKilled(Activity stub, BooleanSupplier resumed) {
        try {
            GuestRestart.Route route = GuestRestart.fromStub(stub.getIntent(), stub.getComponentName(),
                    Application.getProcessName(), Process.myPid());
            if (route == null) return false;
            final long now = System.currentTimeMillis();
            Handler main = new Handler(Looper.getMainLooper());
            Runnable timeout = stub::finish;
            main.postDelayed(timeout, 1_500);
            WORK.execute(() -> {
                boolean selfKill = wasSelfKilled(stub.getApplicationContext(), route, now);
                main.post(() -> {
                    main.removeCallbacks(timeout);
                    if (stub.isFinishing() || stub.isDestroyed()) return;
                    try {
                        if (selfKill && resumed.getAsBoolean() && GuestRuntime.get() == null) {
                            Intent handoff = new Intent(stub, GuestRecoveryActivity.class);
                            handoff.putExtra(ROUTE, route.toBundle()).putExtra(TASK, stub.getTaskId());
                            stub.startActivity(handoff);
                        }
                    } catch (RuntimeException ignored) {
                        Log.w("Container", "GUEST_RESTART_HANDOFF_FAILED");
                    } finally {
                        stub.finish();
                    }
                });
            });
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean wasSelfKilled(android.content.Context host, GuestRestart.Route route, long now) {
        try {
            // Exit history may not yet contain the zygote's signal or the platform's kill tag.
            for (int delay : new int[]{0, 100, 250, 500}) {
                if (delay != 0) Thread.sleep(delay);
                ApplicationExitInfo exit = SlotExitInfo.find(host, route.slot(), route.pid(),
                        now - GuestRestart.WINDOW_MS, now);
                if (SlotExitInfo.isSelfKill(exit, Process.myUid())) return true;
                if (exit != null && exit.getReason() != ApplicationExitInfo.REASON_UNKNOWN
                        && exit.getReason() != ApplicationExitInfo.REASON_SIGNALED) return false;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException ignored) {
            // A denied/unavailable history query must never become a restart.
        }
        return false;
    }

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(null);
        if (savedState != null) finish();
    }

    @Override protected void onResume() {
        super.onResume();
        if (isFinishing()) return;
        final GuestRestart.Route route;
        try {
            route = GuestRestart.Route.from(getIntent().getBundleExtra(ROUTE));
            if (route == null || getTaskId() != getIntent().getIntExtra(TASK, -1)) {
                finish();
                return;
            }
        } catch (RuntimeException ignored) {
            finish();
            return;
        }
        WORK.execute(() -> {
            Intent target = null;
            try {
                Bundle reply = HostControl.call(this, RegistryProvider.M_RECOVER_GUEST, route.toBundle());
                if (reply.getBoolean("ok") && reply.getParcelable(GuestRestart.TARGET) instanceof Intent ready) {
                    target = ready;
                }
            } catch (RuntimeException ignored) {
                Log.w("Container", "GUEST_RESTART_ROUTE_FAILED");
            }
            Intent launch = target;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                try {
                    if (launch != null) {
                        startActivity(launch);
                        Log.i("Container", "GUEST_RESTART_DISPATCHED");
                    }
                } catch (RuntimeException ignored) {
                    Log.w("Container", "GUEST_RESTART_LAUNCH_FAILED");
                } finally {
                    finish();
                }
            });
        });
    }

    @Override protected void onPause() {
        super.onPause();
        // If the user leaves while the load runs, do not launch over another activity.
        finish();
    }
}
