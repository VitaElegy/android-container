package com.elegy.container.guest;

import static org.junit.Assert.*;

import android.content.AttributionSource;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;

import com.elegy.container.core.HiddenApi;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.util.Set;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 36, shadows = GuestAttributionTest.NoStateApi.class)
public class GuestAttributionTest {
    @Implements(AttributionSource.class)
    public static class NoStateApi {
        @Implementation
        protected @ClassName("android.content.AttributionSourceState") Object asState() {
            throw new NoSuchMethodError("asState is unavailable on this framework");
        }
    }

    @Test public void missingStateApiDoesNotLoseTokenPidDevicePermissionsOrDelegate() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        ApplicationInfo ai = new ApplicationInfo();
        ai.packageName = "guest.example";
        ai.dataDir = Files.createTempDirectory(context.getCacheDir().toPath(), "attribution").toString();
        GuestRuntime rt = new GuestRuntime("host.example", null, 0, 1, ai, new PackageInfo(),
                null, getClass().getClassLoader(), null, context, null);
        try {
            AttributionSource next = new AttributionSource.Builder(Process.myUid() + 1)
                    .setPackageName("delegate.example").build();
            AttributionSource.Builder builder = new AttributionSource.Builder(Process.myUid())
                    .setPackageName(rt.pkg).setAttributionTag("capture").setPid(123).setDeviceId(4).setNext(next);
            Set<String> permissions = Set.of(android.Manifest.permission.RECORD_AUDIO);
            HiddenApi.call(builder, null, "setRenouncedPermissions", new Class<?>[]{Set.class}, permissions);
            Binder token = new Binder();
            AttributionSource original = (AttributionSource) HiddenApi.call(builder.build(), null, "withToken",
                    new Class<?>[]{IBinder.class}, token);
            InvocationTargetException missing = assertThrows(InvocationTargetException.class,
                    () -> HiddenApi.call(original, null, "asState", new Class<?>[0]));
            assertTrue(missing.getCause() instanceof NoSuchMethodError);

            AttributionSource caller = rt.callerAttribution(original);
            assertEquals(rt.hostPkg, caller.getPackageName());
            assertEquals(rt.pkg, original.getPackageName());
            assertEquals(original.getUid(), caller.getUid());
            assertEquals("capture", caller.getAttributionTag());
            assertEquals(123, caller.getPid());
            assertEquals(4, caller.getDeviceId());
            assertSame(token, HiddenApi.call(caller, null, "getToken", new Class<?>[0]));
            assertEquals(permissions, HiddenApi.call(caller, null, "getRenouncedPermissions", new Class<?>[0]));
            assertEquals(next, caller.getNext());
            assertSame(next, rt.callerAttribution(next));
            assertSame(caller, rt.callerAttribution(caller));
            assertNull(rt.callerAttribution(null));
        } finally {
            rt.components.close();
        }
    }
}
