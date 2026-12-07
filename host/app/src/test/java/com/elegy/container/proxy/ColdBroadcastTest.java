package com.elegy.container.proxy;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.IInterface;

import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.manifest.BinaryManifest;
import com.elegy.container.stub.StubPendingReceiver;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34, application = GuestGrantAndJobTest.Host.class)
public class ColdBroadcastTest {
    public static class SystemReceiver {
        final IBinder binder = new Binder();
        Intent outer;
        public IInterface getIntentSender(int type, int request, Intent[] intents, String[] types, int flags) {
            if ((flags & PendingIntent.FLAG_NO_CREATE) != 0 && outer == null) return null;
            outer = intents[0];
            return () -> binder;
        }
        public void cancelIntentSender(IInterface sender) {}
    }

    public static class Registry extends RegistryProvider {
        String pkg, cls, token;
        IBinder sender;
        @Override public Bundle call(String method, String arg, Bundle in) {
            Bundle out = new Bundle();
            switch (method) {
                case M_BROADCAST_TICKET -> {
                    pkg = in.getString("pkg");
                    cls = in.getString("cls");
                    token = in.getString("ticket");
                    sender = in.getBinder("sender");
                }
                case M_BROADCAST_REVOKE -> {
                    if (in.getBinder("sender") == sender) token = null;
                }
                case M_AUTH_HOST_CONTROL -> out.putString(EXTRA_HOST_TOKEN, "host");
                case M_BROADCAST_ROUTE -> {
                    assertEquals("host", in.getString(EXTRA_HOST_TOKEN));
                    if (token == null || !token.equals(in.getString("ticket")) || !pkg.equals(in.getString("pkg"))
                            || !cls.equals(in.getString("cls"))) return out;
                    out.putString(EXTRA_DISPATCH_ID, "single-delivery");
                    out.putString("contentDigest", "published");
                    out.putInt("slot", 6);
                    out.putInt("generation", 3);
                    out.putInt("pid", 99);
                }
                default -> throw new AssertionError(method);
            }
            out.putBoolean("ok", true);
            return out;
        }
    }

    @Test public void mintedPiTargetsStableRouterAndRecoversInAnotherSlotWithoutGuestRuntime() throws Throwable {
        Context host = RuntimeEnvironment.getApplication();
        String pkg = "example.guest";
        ActivityInfo receiver = new ActivityInfo();
        receiver.name = pkg + ".Alarm";
        receiver.processName = pkg + ":push";
        receiver.enabled = true;
        PackageInfo pi = new PackageInfo();
        pi.receivers = new ActivityInfo[]{receiver};
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = ai.processName = pkg;
        ai.enabled = true;
        ai.dataDir = host.getFilesDir().getPath();
        var manifest = new BinaryManifest.Manifest();
        var component = new BinaryManifest.Component();
        component.type = "receiver";
        component.name = receiver.name;
        component.process = receiver.processName;
        manifest.components.add(component);
        var rt = new GuestRuntime(host.getPackageName(), null, 1, 1, ai, pi, null,
                getClass().getClassLoader(), null, host, manifest);
        var registry = Robolectric.buildContentProvider(Registry.class).create(Registry.AUTHORITY).get();
        HostControl.invalidate();
        try {
            SystemReceiver system = new SystemReceiver();
            var am = new ActivityManagerProxy(rt, system);
            var mint = SystemReceiver.class.getMethod("getIntentSender", int.class, int.class, Intent[].class,
                    String[].class, int.class);
            var real = new Intent("alarm").setClassName(pkg, receiver.name).putExtra("message", "sync");
            Object sender = am.invoke(null, mint, new Object[]{1, 42, new Intent[]{real}, null,
                    PendingIntent.FLAG_ONE_SHOT | PendingIntent.FLAG_IMMUTABLE});
            assertEquals(StubPendingReceiver.Router.class.getName(), system.outer.getComponent().getClassName());
            assertSame(system.binder, registry.sender);
            assertNull(GuestRuntime.get());
            var recover = StubPendingReceiver.class.getDeclaredMethod("recover", Context.class, Intent.class);
            recover.setAccessible(true);
            Intent delivered = (Intent)recover.invoke(null, host, system.outer);
            assertEquals(StubPendingReceiver.P6.class.getName(), delivered.getComponent().getClassName());
            assertEquals(99, delivered.getIntExtra("_c_pi_pid", -1));
            assertEquals(3, delivered.getIntExtra("_c_pi_gen", -1));
            assertEquals("published", delivered.getStringExtra("_c_pi_digest"));
            assertEquals("sync", delivered.getBundleExtra("_c_pi_payload").getString("message"));
            assertFalse(delivered.hasExtra("_c_pi_ticket"));
            assertFalse(delivered.hasExtra(Registry.EXTRA_HOST_TOKEN));
            assertEquals("single-delivery", delivered.getStringExtra(Registry.EXTRA_DISPATCH_ID));
            assertNull(recover.invoke(null, host, new Intent(system.outer).putExtra("_c_pi_ticket", "forged")));
            am.invoke(null, SystemReceiver.class.getMethod("cancelIntentSender", IInterface.class),
                    new Object[]{sender});
            assertNull(recover.invoke(null, host, system.outer));
        } finally {
            HostControl.invalidate();
        }
    }
}
