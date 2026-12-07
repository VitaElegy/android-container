package com.elegy.container.core;

import static org.junit.Assert.*;

import android.content.Context;
import android.os.Bundle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class GuestInstallTimesTest {
    @Test public void publicationsAreStableForTheSameContentAndSharedByColdSlots() {
        Context app = RuntimeEnvironment.getApplication();
        var prefs = app.getSharedPreferences("install_times_test", Context.MODE_PRIVATE);
        String pkg = "guest.example";
        var first = GuestInstallTimes.forLoad(prefs, pkg, "base:split1", true, 1000);
        assertEquals(new GuestInstallTimes(1000, 1000), first);
        assertEquals(first, GuestInstallTimes.forLoad(prefs, pkg, "base:split1", true, 2000));

        var readAgain = app.getSharedPreferences("install_times_test", Context.MODE_PRIVATE);
        assertEquals(first, GuestInstallTimes.forLoad(readAgain, pkg, "base:split1", false, 3000));
        var updated = GuestInstallTimes.forLoad(prefs, pkg, "base:split2", true, 4000);
        assertEquals(new GuestInstallTimes(1000, 4000), updated);
        assertEquals(updated, GuestInstallTimes.forLoad(readAgain, pkg, "base:split2", false, 5000));
        assertEquals(new GuestInstallTimes(1000, 4000),
                GuestInstallTimes.forLoad(prefs, pkg, "changed", true, 3900));
        var bundle = new Bundle();
        updated.write(bundle);
        assertEquals(1000, bundle.getLong(GuestInstallTimes.FIRST));
        assertEquals(4000, bundle.getLong(GuestInstallTimes.LAST));
    }

    @Test public void standaloneLoadDoesNotPublishOrChangeAnotherPackage() {
        var prefs = RuntimeEnvironment.getApplication().getSharedPreferences("install_times_test", 0);
        assertEquals(new GuestInstallTimes(1000, 1000),
                GuestInstallTimes.forLoad(prefs, "guest.example", "one", false, 1000));
        assertTrue(prefs.getAll().isEmpty());
        GuestInstallTimes.forLoad(prefs, "guest.example", "one", true, 2000);
        GuestInstallTimes.forLoad(prefs, "guest.other", "one", true, 3000);
        assertEquals(new GuestInstallTimes(4000, 4000),
                GuestInstallTimes.forLoad(prefs, "guest.example", "standalone", false, 4000));
        assertEquals(new GuestInstallTimes(2000, 2000),
                GuestInstallTimes.forLoad(prefs, "guest.example", "one", false, 5000));
        assertEquals(new GuestInstallTimes(3000, 3000),
                GuestInstallTimes.forLoad(prefs, "guest.other", "one", false, 5000));
    }
}
