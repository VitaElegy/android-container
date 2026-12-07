package com.elegy.container.core;

import static com.elegy.container.core.RegistryProvider.*;
import static org.junit.Assert.*;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.IBinder;
import android.os.Process;

import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;
import org.robolectric.shadows.ShadowContentResolver;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class HostControlTest {
    private final Context host = RuntimeEnvironment.getApplication();

    private static final class TestRegistry extends RegistryProvider {
        final String token;
        final List<String> methods = new ArrayList<>();
        IBinder binder;
        String previous;
        TestRegistry replacement;
        boolean dieDuringLoad;

        TestRegistry(String token) {
            this.token = token;
        }

        @Override public Bundle call(String method, String arg, Bundle extras) {
            methods.add(method);
            assertNotNull(extras.getBinder(EXTRA_HOST_CONTROL));
            Bundle out = new Bundle();
            if (M_AUTH_HOST_CONTROL.equals(method)) {
                binder = extras.getBinder(EXTRA_HOST_CONTROL);
                previous = extras.getString(EXTRA_HOST_TOKEN);
                if (replacement != null) {
                    publish(replacement);
                    throw unchecked(new DeadObjectException());
                }
                out.putString(EXTRA_HOST_TOKEN, token);
            } else {
                assertEquals(M_LOAD_GUEST_IN_SLOT, method);
                assertSame(binder, extras.getBinder(EXTRA_HOST_CONTROL));
                assertEquals(token, extras.getString(EXTRA_HOST_TOKEN));
                assertEquals("example.guest", extras.getString("pkg"));
                if (dieDuringLoad) throw unchecked(new DeadObjectException());
            }
            out.putBoolean("ok", true);
            return out;
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException unchecked(Throwable failure) throws E {
        throw (E) failure;
    }

    private static void publish(RegistryProvider registry) {
        ShadowContentResolver.registerProviderInternal(AUTHORITY, registry);
    }

    private Bundle load() {
        Bundle request = new Bundle();
        request.putString("pkg", "example.guest");
        // A caller-supplied token is never forwarded.
        request.putString(EXTRA_HOST_TOKEN, "untrusted");
        return HostControl.call(host, M_LOAD_GUEST_IN_SLOT, request);
    }

    @After public void clearCachedToken() {
        HostControl.invalidate();
        ShadowBinder.reset();
    }

    @Test public void registersBeforeFirstLoadAndAfterRegistryRestart() {
        TestRegistry old = new TestRegistry("first");
        publish(old);
        assertTrue(load().getBoolean("ok"));
        assertNull(old.previous);
        TestRegistry fresh = new TestRegistry("fresh");
        publish(fresh);
        assertTrue(load().getBoolean("ok"));
        assertEquals("first", fresh.previous);
        assertSame(old.binder, fresh.binder);
        assertEquals(List.of(M_AUTH_HOST_CONTROL, M_LOAD_GUEST_IN_SLOT), old.methods);
        assertEquals(List.of(M_AUTH_HOST_CONTROL, M_LOAD_GUEST_IN_SLOT), fresh.methods);
    }

    @Test public void retriesDeadAuthenticationButNeverReplaysAWrite() {
        TestRegistry old = new TestRegistry("old");
        TestRegistry fresh = new TestRegistry("fresh");
        old.replacement = fresh;
        publish(old);
        assertTrue(load().getBoolean("ok"));
        assertEquals(List.of(M_AUTH_HOST_CONTROL), old.methods);
        assertEquals(List.of(M_AUTH_HOST_CONTROL, M_LOAD_GUEST_IN_SLOT), fresh.methods);
        fresh.methods.clear();
        fresh.dieDuringLoad = true;
        assertThrows(IllegalStateException.class, this::load);
        assertEquals(List.of(M_AUTH_HOST_CONTROL, M_LOAD_GUEST_IN_SLOT), fresh.methods);
    }

    @Test public void serverPreflightReusesRegisteredTokenOnlyForTrustedHost() {
        RegistryProvider registry = Robolectric.buildContentProvider(RegistryProvider.class)
                .create(AUTHORITY).get();
        var activity = Shadows.shadowOf(host.getSystemService(ActivityManager.class));
        var main = new ActivityManager.RunningAppProcessInfo(host.getPackageName(), Process.myPid() + 1, null);
        main.uid = Process.myUid();
        activity.setProcesses(List.of(main));
        ShadowBinder.setCallingPid(main.pid);
        ShadowBinder.setCallingUid(main.uid);
        Bundle request = new Bundle();
        request.putBinder(EXTRA_HOST_CONTROL, new Binder());
        Bundle registered = registry.call(M_AUTH_HOST_CONTROL, null, request);
        assertTrue(registered.getString("error"), registered.getBoolean("ok"));
        String token = registered.getString(EXTRA_HOST_TOKEN);
        assertNotNull(token);
        request.putString(EXTRA_HOST_TOKEN, token);
        assertEquals(token, registry.call(M_AUTH_HOST_CONTROL, null, request).getString(EXTRA_HOST_TOKEN));
        main.processName = host.getPackageName() + ":p0";
        activity.setProcesses(List.of(main));
        Bundle denied = registry.call(M_AUTH_HOST_CONTROL, null, request);
        assertFalse(denied.getBoolean("ok"));
        assertNull(denied.getString(EXTRA_HOST_TOKEN));
    }
}
