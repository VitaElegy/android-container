package com.elegy.container.core;

import static org.junit.Assert.*;

import android.content.ContentProviderClient;
import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import android.os.DeadObjectException;
import android.os.RemoteException;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowContentResolver;

import java.util.concurrent.atomic.AtomicBoolean;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34, shadows = RegistryProviderClientTest.TestResolver.class)
public class RegistryProviderClientTest {
    @Implements(ContentResolver.class)
    public static class TestResolver extends ShadowContentResolver {
        static ContentProviderClient client;
        static int acquired;
        static boolean markedDuringLookup;

        @Implementation
        @Override protected ContentProviderClient acquireContentProviderClient(Uri uri) {
            throw new AssertionError("Internal registry RPC acquired a stable provider");
        }

        @Implementation
        @Override protected ContentProviderClient acquireUnstableContentProviderClient(Uri uri) {
            markedDuringLookup = RegistryProvider.isSlotRegistryLookup();
            acquired++;
            client = super.acquireUnstableContentProviderClient(uri);
            return client;
        }
    }

    private static class TestProvider extends RegistryProvider {
        Throwable fail;
        int calls;
        boolean markedDuringCall;
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String arg, Bundle extras) {
            markedDuringCall = isSlotRegistryLookup();
            calls++;
            if (fail != null) throw unchecked(fail);
            return extras;
        }

        @SuppressWarnings("unchecked")
        private static <E extends Throwable> RuntimeException unchecked(Throwable failure) throws E {
            throw (E) failure;
        }
    }

    private static void assertClientClosed() throws Exception {
        assertNotNull(TestResolver.client);
        assertTrue(((AtomicBoolean) HiddenApi.getField(TestResolver.client, "mClosed")).get());
    }

    @Test public void dyingSlotGetsNoReceiptAndIsNotReplayed() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Uri slot = Uri.parse("content://com.elegy.container.slot.p2");
        TestProvider provider = new TestProvider();
        ShadowContentResolver.registerProviderInternal(slot.getAuthority(), provider);
        provider.fail = new DeadObjectException();
        int before = TestResolver.acquired;
        assertNull(RegistryProvider.callUnstableSlot(context.getContentResolver(), slot, "load", null, null));
        assertEquals(1, TestResolver.acquired - before);
        assertEquals(1, provider.calls);
        assertFalse(TestResolver.markedDuringLookup);
        assertClientClosed();

        provider.fail = new RemoteException("transport gone");
        assertNull(RegistryProvider.callUnstableSlot(context.getContentResolver(), slot, "load", null, null));
        assertEquals(2, provider.calls);
        assertClientClosed();

        provider.fail = new SecurityException("denied");
        assertThrows(SecurityException.class,
                () -> RegistryProvider.callUnstableSlot(context.getContentResolver(), slot, "load", null, null));
        assertClientClosed();
        provider.fail = null;
        Bundle receipt = new Bundle();
        receipt.putBoolean("ok", true);
        assertTrue(RegistryProvider.callUnstableSlot(context.getContentResolver(), slot, "load", null, receipt)
                .getBoolean("ok"));
        assertClientClosed();
    }

    @Test public void slotLookupMarkerEndsBeforeRpcAndDeadRegistryRemainsRecoverable() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        TestProvider provider = new TestProvider();
        ShadowContentResolver.registerProviderInternal(RegistryProvider.AUTHORITY, provider);
        provider.fail = new DeadObjectException();
        assertThrows(DeadObjectException.class, () -> RegistryProvider.callFromSlot(context, "ensure", null, null));
        assertEquals(1, provider.calls);
        assertTrue(TestResolver.markedDuringLookup);
        assertFalse(provider.markedDuringCall);
        assertFalse(RegistryProvider.isSlotRegistryLookup());
        assertClientClosed();
    }
}
