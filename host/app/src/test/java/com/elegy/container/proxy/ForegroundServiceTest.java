package com.elegy.container.proxy;

import static android.content.pm.ServiceInfo.*;
import static org.junit.Assert.*;

import android.app.Notification;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;

import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.stub.BaseStubService;

import java.nio.file.Files;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = {32, 34, 36})
public class ForegroundServiceTest {
    public static class Guest extends Service {
        static int timeoutStart, timeoutType;
        @Override public IBinder onBind(Intent intent) { return null; }
        @Override public void onTimeout(int startId) {
            timeoutStart = startId;
            throw new IllegalStateException("guest timeout callback failed");
        }
        @Override public void onTimeout(int startId, int type) {
            timeoutStart = startId;
            timeoutType = type;
        }
    }

    public static class Endpoint {
        ComponentName component;
        int type;
        public void setServiceForeground(ComponentName name, IBinder token, int id,
                                         Notification notification, int flags, int type) {
            this.component = name;
            this.type = type;
        }
    }

    private final Endpoint endpoint = new Endpoint();
    private final ServiceInfo target = new ServiceInfo();
    private final IBinder token = new Binder();
    private GuestRuntime rt;
    private BaseStubService stub;

    @Before public void startGuest() throws Exception {
        var host = RuntimeEnvironment.getApplication();
        ApplicationInfo ai = new ApplicationInfo();
        ai.enabled = true;
        ai.packageName = "example.guest";
        ai.dataDir = Files.createTempDirectory(host.getCacheDir().toPath(), "service").toString();
        ServiceInfo other = new ServiceInfo();
        other.name = "example.guest.Other";
        target.enabled = true;
        target.name = Guest.class.getName();
        PackageInfo pi = new PackageInfo();
        pi.services = new ServiceInfo[]{other, target};
        rt = new GuestRuntime(host.getPackageName(), null, 0, 1, ai, pi, null,
                getClass().getClassLoader(), host, host, null);
        ReflectionHelpers.setStaticField(GuestRuntime.class, "sInstance", rt);
        stub = Robolectric.buildService(BaseStubService.class).create().get();
        ReflectionHelpers.setField(stub, "mToken", token);
        stub.onStartCommand(new Intent().putExtra("_c_svc_pkg", rt.pkg)
                .putExtra("_c_svc_cls", target.name), 0, 7);
    }

    @After public void destroy() {
        stub.onDestroy();
        ReflectionHelpers.setStaticField(GuestRuntime.class, "sInstance", null);
        rt.components.close();
    }

    private int foreground(int declared, int requested) throws Throwable {
        ReflectionHelpers.setField(target, "mForegroundServiceType", declared);
        var method = Endpoint.class.getMethod("setServiceForeground", ComponentName.class, IBinder.class,
                int.class, Notification.class, int.class, int.class);
        new ActivityManagerProxy(rt, endpoint).invoke(null, method, new Object[]{
                new ComponentName(rt.pkg, target.name), token, 1, new Notification(), 0, requested});
        assertEquals(new ComponentName(stub, stub.getClass()), endpoint.component);
        return endpoint.type;
    }

    @Test public void manifestUsesRunningGuestDeclaration() throws Throwable {
        for (int declared : new int[]{FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                FOREGROUND_SERVICE_TYPE_CAMERA | FOREGROUND_SERVICE_TYPE_MICROPHONE, FOREGROUND_SERVICE_TYPE_SHORT_SERVICE}) {
            assertEquals(declared, foreground(declared, FOREGROUND_SERVICE_TYPE_MANIFEST));
        }
        int legacy = Build.VERSION.SDK_INT >= 34 ? FOREGROUND_SERVICE_TYPE_DATA_SYNC : FOREGROUND_SERVICE_TYPE_NONE;
        assertEquals(legacy, foreground(FOREGROUND_SERVICE_TYPE_NONE, FOREGROUND_SERVICE_TYPE_MANIFEST));
        assertEquals(legacy, foreground(FOREGROUND_SERVICE_TYPE_NONE, FOREGROUND_SERVICE_TYPE_NONE));
        assertEquals(FOREGROUND_SERVICE_TYPE_CAMERA, foreground(FOREGROUND_SERVICE_TYPE_CAMERA
                | FOREGROUND_SERVICE_TYPE_MICROPHONE, FOREGROUND_SERVICE_TYPE_CAMERA));
    }

    @Test @Config(sdk = 34) public void shortServiceTimeoutStopsEvenWhenGuestThrows() throws Throwable {
        foreground(FOREGROUND_SERVICE_TYPE_SHORT_SERVICE, FOREGROUND_SERVICE_TYPE_MANIFEST);
        stub.onTimeout(7);
        assertEquals(7, Guest.timeoutStart);
        assertTrue(Shadows.shadowOf(stub).isForegroundStopped());
        assertTrue(Shadows.shadowOf(stub).isStoppedBySelf());
    }

    @Test @Config(sdk = 36) public void typedTimeoutStopsAndForwardsStartAndType() throws Throwable {
        foreground(FOREGROUND_SERVICE_TYPE_DATA_SYNC, FOREGROUND_SERVICE_TYPE_MANIFEST);
        stub.onTimeout(9, FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        assertEquals(9, Guest.timeoutStart);
        assertEquals(FOREGROUND_SERVICE_TYPE_DATA_SYNC, Guest.timeoutType);
        assertTrue(Shadows.shadowOf(stub).isStoppedBySelf());
        assertTrue(Shadows.shadowOf(stub).isForegroundStopped());
    }
}
