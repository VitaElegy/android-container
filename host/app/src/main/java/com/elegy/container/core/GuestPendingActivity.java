package com.elegy.container.core;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.util.Log;

/** Foreground recipient of a notification click. Only :hs can authorize a fresh slot route. */
public final class GuestPendingActivity extends Activity {
    private static final java.util.concurrent.Executor WORK = java.util.concurrent.Executors.newSingleThreadExecutor();

    @Override protected void onCreate(Bundle savedState) {
        super.onCreate(null);
        if (savedState != null) { finish(); return; }
        WORK.execute(() -> {
            Intent[] targets = null;
            try { targets = recover(this, getIntent()); }
            catch (RuntimeException e) { Log.w("Container", "Notification route rejected"); }
            Intent[] launch = targets;
            runOnUiThread(() -> {
                try {
                    if (launch != null && !isFinishing() && !isDestroyed()) startActivities(launch);
                } catch (RuntimeException e) {
                    Log.w("Container", "Notification activity unavailable");
                } finally { finish(); }
            });
        });
    }

    static Intent[] recover(android.content.Context context, Intent click) {
        java.util.ArrayList<Intent> stack = click.getParcelableArrayListExtra("activities");
        if (stack == null || stack.isEmpty()) return null;
        Intent last = stack.get(stack.size() - 1);
        PendingIntent original = activeOriginal(context, click, last);
        if (original == null) return null;
        Intent[] targets = new Intent[stack.size()];
        for (int i = 0; i < targets.length; i++) {
            Intent old = stack.get(i);
            if (!validSource(context.getPackageName(), click, old)) return null;
            Bundle in = new Bundle();
            in.putString("pkg", click.getStringExtra("pkg"));
            in.putString("cls", old.getStringExtra("_c_route_cls"));
            in.putString("ticket", old.getStringExtra("_c_route_ticket"));
            in.putString("contentDigest", old.getStringExtra("_c_target_digest"));
            Bundle ready = HostControl.call(context, RegistryProvider.M_NOTIFICATION_ROUTE, in);
            targets[i] = routed(context.getPackageName(), in, old, ready);
            if (targets[i] == null) return null;
        }
        if (activeOriginal(context, click, last) == null) return null;
        if ((click.getIntExtra("identityFlags", 0) & PendingIntent.FLAG_ONE_SHOT) != 0) original.cancel();
        return targets;
    }

    static boolean validSource(String host, Intent click, Intent old) {
        if (old == null || old.getComponent() == null || old.getSelector() != null
                || !host.equals(old.getComponent().getPackageName())) return false;
        String pkg = click.getStringExtra("pkg");
        String cls = old.getStringExtra("_c_route_cls");
        int slot = old.getIntExtra("_c_target_slot", -1);
        int generation = old.getIntExtra("_c_target_gen", 0);
        if (slot < 0 || slot >= RegistryProvider.SLOT_COUNT || generation <= 0 || pkg == null || cls == null
                || old.getIdentifier() == null || !old.getIdentifier().startsWith(
                        "pi:activity:" + pkg + ":" + cls + ":g" + generation + ":")) return false;
        return ActivityStubPool.isActivityStub(host, slot, old.getComponent().getClassName());
    }

    static PendingIntent activeOriginal(android.content.Context context, Intent click, Intent old) {
        if (!validSource(context.getPackageName(), click, old)) return null;
        PendingIntent original = click.getParcelableExtra("original");
        if (original == null) return null;
        int identity = click.getIntExtra("identityFlags", 0) & ~(PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent existing = PendingIntent.getActivity(context, click.getIntExtra("request", 0),
                old.cloneFilter(), identity | PendingIntent.FLAG_NO_CREATE);
        return original.equals(existing) ? existing : null;
    }

    static Intent routed(String host, Bundle in, Intent old, Bundle ready) {
        if (ready == null || !ready.getBoolean("ok")) return null;
        int slot = ready.getInt("slot", -1);
        int generation = ready.getInt("generation");
        String process = ready.getString("process");
        String digest = ready.getString("contentDigest");
        if (slot < 0 || slot >= RegistryProvider.SLOT_COUNT || generation <= 0 || ready.getInt("pid") <= 0
                || process == null || digest == null || !digest.equals(old.getStringExtra("_c_target_digest"))) return null;
        String mode = switch (ready.getInt("launchMode")) {
            case ActivityInfo.LAUNCH_SINGLE_TOP -> "SingleTop";
            case ActivityInfo.LAUNCH_SINGLE_TASK ->
                    ActivityStubPool.singleTaskSuffix(ready.getInt("singleTaskIndex", -1));
            case ActivityInfo.LAUNCH_SINGLE_INSTANCE -> "SingleInstance";
            default -> "Standard";
        };
        if (mode == null) return null;
        Intent intent = new Intent(old.getAction());
        intent.setClassName(host, ActivityStubPool.slotPrefix(host, slot) + mode);
        intent.setDataAndType(DocumentLaunchRoute.data(old), old.getType());
        intent.setClipData(DocumentLaunchRoute.clip(old));
        if (old.getCategories() != null) for (String category : old.getCategories()) intent.addCategory(category);
        intent.setFlags(old.getIntExtra("_c_flags", old.getFlags()));
        intent.putExtra("_c_payload", old.getBundleExtra("_c_payload"));
        intent.putExtra("_c_fb_pkg", in.getString("pkg"));
        intent.putExtra("_c_fb_cls", in.getString("cls"));
        intent.putExtra("_c_gen", generation);
        intent.putExtra("_c_target_gen", generation);
        intent.putExtra("_c_target_slot", slot);
        intent.putExtra("_c_target_proc", process);
        intent.putExtra("_c_target_pid", ready.getInt("pid"));
        intent.putExtra("_c_target_digest", digest);
        intent.putExtra("_c_notification", true);
        if ((intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0) {
            DocumentLaunchRoute.encode(intent, new ComponentName(in.getString("pkg"), in.getString("cls")),
                    generation, ready.getInt("pid"));
        }
        return intent;
    }
}
