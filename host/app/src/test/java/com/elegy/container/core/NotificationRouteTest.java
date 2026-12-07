package com.elegy.container.core;

import static org.junit.Assert.*;

import android.app.PendingIntent;
import android.content.Intent;
import android.os.Bundle;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class NotificationRouteTest {
    public static class ClickRegistry extends RegistryProvider {
        final java.util.ArrayList<String> launches = new java.util.ArrayList<>();
        @Override public Bundle call(String method, String arg, Bundle extras) {
            Bundle out = new Bundle();
            if (M_AUTH_HOST_CONTROL.equals(method)) {
                out.putString(EXTRA_HOST_TOKEN, "host");
            } else {
                assertEquals(M_NOTIFICATION_ROUTE, method);
                String cls = extras.getString("cls");
                launches.add(cls);
                if (!cls.equals(extras.getString("ticket"))) return out;
                out.putString("contentDigest", "apk");
                out.putString("process", extras.getString("pkg"));
                out.putInt("slot", 4);
                out.putInt("generation", 5);
                out.putInt("pid", 123);
            }
            out.putBoolean("ok", true);
            return out;
        }
    }

    @Test public void clickRebuildsTheOrderedGuestStackOnlyAfterEveryRegistryReceipt() {
        var context = RuntimeEnvironment.getApplication();
        String host = context.getPackageName();
        String pkg = "example.guest";
        var registry = Robolectric.buildContentProvider(ClickRegistry.class).create(RegistryProvider.AUTHORITY).get();
        java.util.ArrayList<Intent> stack = new java.util.ArrayList<>();
        for (String cls : java.util.List.of(pkg + ".Home", pkg + ".Chat")) {
            stack.add(new Intent("open").setClassName(host, host + ".stub.slot.P2Standard")
                    .setIdentifier("pi:activity:" + pkg + ":" + cls + ":g1:").putExtra("_c_route_cls", cls)
                    .putExtra("_c_target_slot", 2).putExtra("_c_target_gen", 1)
                    .putExtra("_c_target_digest", "apk").putExtra("_c_route_ticket", cls));
        }
        PendingIntent original = PendingIntent.getActivities(context, 12, stack.toArray(new Intent[0]),
                PendingIntent.FLAG_IMMUTABLE);
        Intent click = new Intent().putExtra("pkg", pkg).putExtra("original", original)
                .putExtra("request", 12).putExtra("identityFlags", PendingIntent.FLAG_IMMUTABLE)
                .putParcelableArrayListExtra("activities", stack);
        HostControl.invalidate();
        try {
            Intent[] fresh = GuestPendingActivity.recover(context, click);
            assertNotNull(fresh);
            assertEquals(java.util.List.of(pkg + ".Home", pkg + ".Chat"), registry.launches);
            assertEquals(pkg + ".Home", fresh[0].getStringExtra("_c_fb_cls"));
            assertEquals(pkg + ".Chat", fresh[1].getStringExtra("_c_fb_cls"));
            assertEquals(4, fresh[1].getIntExtra("_c_target_slot", -1));
            stack.get(1).putExtra("_c_route_ticket", "wrong");
            assertNull(GuestPendingActivity.recover(context, click));
        } finally { HostControl.invalidate(); }
    }

    @Test public void canceledNotificationCannotRecoverItsGuest() {
        var context = RuntimeEnvironment.getApplication();
        String host = context.getPackageName();
        String pkg = "example.guest";
        String cls = pkg + ".Chat";
        Intent stub = new Intent("open").setClassName(host, host + ".stub.slot.P0Standard")
                .setIdentifier("pi:activity:" + pkg + ":" + cls + ":g1:")
                .putExtra("_c_route_cls", cls).putExtra("_c_target_slot", 0).putExtra("_c_target_gen", 1);
        PendingIntent original = PendingIntent.getActivity(context, 12, stub, PendingIntent.FLAG_IMMUTABLE);
        Intent click = new Intent().putExtra("pkg", pkg).putExtra("cls", cls)
                .putExtra("original", original).putExtra("request", 12)
                .putExtra("identityFlags", PendingIntent.FLAG_IMMUTABLE);
        assertEquals(original, GuestPendingActivity.activeOriginal(context, click, stub));
        original.cancel();
        assertNull(GuestPendingActivity.activeOriginal(context, click, stub));
    }

    @Test public void recoveryUsesCurrentReceiptAndRawColdStubStillFinishes() {
        String host = "com.elegy.container";
        String pkg = "example.guest";
        String cls = pkg + ".Chat";
        Intent old = new Intent("open").setClassName(host, host + ".stub.slot.P1Standard")
                .putExtra("_c_route_cls", cls).putExtra("_c_target_gen", 2).putExtra("_c_target_slot", 1)
                .putExtra("_c_target_digest", "same-apk");
        Intent click = new Intent().putExtra("pkg", pkg).putExtra("cls", cls);
        assertFalse(GuestPendingActivity.validSource(host, click, old));
        old.setIdentifier("pi:activity:" + pkg + ":" + cls + ":g2:");
        assertTrue(GuestPendingActivity.validSource(host, click, old));
        var raw = Robolectric.buildActivity(com.elegy.container.stub.slot.P1Standard.class, old).create().get();
        assertTrue(raw.isFinishing());
        assertNull(Shadows.shadowOf(raw).getNextStartedActivity());

        Bundle ready = new Bundle();
        ready.putBoolean("ok", true);
        ready.putInt("slot", 6);
        ready.putInt("generation", 9);
        ready.putInt("pid", 123);
        ready.putString("process", pkg);
        ready.putString("contentDigest", "same-apk");
        Intent fresh = GuestPendingActivity.routed(host, click.getExtras(), old, ready);
        assertEquals(host + ".stub.slot.P6Standard", fresh.getComponent().getClassName());
        assertEquals(6, fresh.getIntExtra("_c_target_slot", -1));
        assertEquals(9, fresh.getIntExtra("_c_gen", 0));
        assertEquals(cls, fresh.getStringExtra("_c_fb_cls"));
        ready.putString("contentDigest", "replacement");
        assertNull(GuestPendingActivity.routed(host, click.getExtras(), old, ready));
    }

    @Test public void numberedSingleTaskUsesTheCurrentSlotAssignmentOnRecovery() {
        String host = "com.elegy.container";
        String pkg = "example.guest";
        String cls = pkg + ".Chat";
        Intent old = new Intent("open").setClassName(host, host + ".stub.slot.P1SingleTask4")
                .setIdentifier("pi:activity:" + pkg + ":" + cls + ":g2:")
                .putExtra("_c_route_cls", cls).putExtra("_c_target_gen", 2).putExtra("_c_target_slot", 1)
                .putExtra("_c_target_digest", "same-apk");
        Intent click = new Intent().putExtra("pkg", pkg).putExtra("cls", cls);
        assertTrue(GuestPendingActivity.validSource(host, click, old));
        Bundle ready = new Bundle();
        ready.putBoolean("ok", true);
        ready.putInt("slot", 6);
        ready.putInt("generation", 9);
        ready.putInt("pid", 123);
        ready.putString("process", pkg);
        ready.putString("contentDigest", "same-apk");
        ready.putInt("launchMode", android.content.pm.ActivityInfo.LAUNCH_SINGLE_TASK);
        assertNull(GuestPendingActivity.routed(host, click.getExtras(), old, ready));
        ready.putInt("singleTaskIndex", 2);
        var fresh = GuestPendingActivity.routed(host, click.getExtras(), old, ready);
        assertEquals(host + ".stub.slot.P6SingleTask2", fresh.getComponent().getClassName());
        old.setClassName(host, host + ".stub.slot.P1SingleTask5");
        assertFalse(GuestPendingActivity.validSource(host, click, old));
    }
}
