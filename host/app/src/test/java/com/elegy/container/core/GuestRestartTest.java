package com.elegy.container.core;

import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 36)
public class GuestRestartTest {
    private static final String HOST = "host.example", PKG = "guest.example", CLS = PKG + ".Main";
    private static final String PROOF = "00000000-0000-0000-0000-000000000001";
    private static final ComponentName STUB = new ComponentName(HOST, HOST + ".stub.slot.P0SingleTop");
    private static final String DIGEST = "digest";

    private static Intent stale() {
        return new Intent("old.action", Uri.parse("content://ignored/data")).setComponent(STUB)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .putExtra("legacyExtra", true).putExtra("_c_token", "c1")
                .putExtra("_c_fb_pkg", PKG).putExtra("_c_fb_cls", CLS)
                .putExtra("_c_gen", 3).putExtra("_c_target_gen", 3)
                .putExtra("_c_target_slot", 0).putExtra("_c_target_pid", 100)
                .putExtra("_c_target_proc", PKG).putExtra("_c_target_digest", DIGEST)
                .putExtra(GuestRestart.PROOF, PROOF);
    }

    @Test public void handoffCarriesOnlyOldRouteIdentity() {
        GuestRestart.Route route = GuestRestart.fromStub(stale(), STUB, HOST + ":p0", 200);
        assertNotNull(route);
        assertEquals(route, GuestRestart.Route.from(route.toBundle()));
        assertEquals(8, route.toBundle().size());
        assertFalse(route.toBundle().containsKey("legacyExtra"));
        assertFalse(route.toBundle().containsKey("_c_token"));
    }

    @Test public void rejectsLiveWrongSlotAndUnprovenRoutes() {
        assertNull(GuestRestart.fromStub(stale(), STUB, HOST + ":p0", 100));
        assertNull(GuestRestart.fromStub(stale(), STUB, HOST + ":p2", 200));
        assertNull(GuestRestart.fromStub(stale().putExtra("_c_target_gen", 4), STUB, HOST + ":p0", 200));
        assertNull(GuestRestart.fromStub(stale().putExtra("_c_notification", true), STUB, HOST + ":p0", 200));
        Intent pending = stale();
        pending.removeExtra("_c_token");
        assertNull(GuestRestart.fromStub(pending, STUB, HOST + ":p0", 200));
        Intent forged = stale();
        forged.removeExtra(GuestRestart.PROOF);
        assertNull(GuestRestart.fromStub(forged, STUB, HOST + ":p0", 200));
    }

    @Test public void recentDeathMatchesExactlyAndCanBeConsumedOnlyOnce() {
        GuestRestart.Route route = GuestRestart.fromStub(stale(), STUB, HOST + ":p0", 200);
        GuestRestart.Death death = new GuestRestart.Death(0, 3, 100, PKG, PKG, DIGEST,
                PROOF, 1, 2, 1000);
        assertFalse(death.matches(route, 3, true, 999));
        assertFalse(death.matches(route, 3, true, 1001 + GuestRestart.WINDOW_MS));
        assertFalse(death.matches(route, 3, false, 1001));
        assertFalse(death.matches(route, 4, true, 1001));
        var wrongProof = new GuestRestart.Route(0, 3, 100, PKG, CLS, PKG, DIGEST,
                "00000000-0000-0000-0000-000000000000");
        assertFalse(death.matches(wrongProof, 3, true, 1001));
        var wrongPid = new GuestRestart.Route(0, 3, 99, PKG, CLS, PKG, DIGEST, PROOF);
        assertFalse(death.matches(wrongPid, 3, true, 1001));
        assertTrue(death.matches(route, 3, true, 1001));
        death.consume();
        assertFalse(death.matches(route, 3, true, 1001));
    }

    @Test public void freshStartUsesNewGenerationAndDoesNotClearOrLeaveTheTask() {
        Intent fresh = GuestRestart.freshTarget(HOST, 0, 4, 200, PKG, CLS, PKG, DIGEST);
        assertEquals(new ComponentName(HOST, HOST + ".stub.slot.P0Standard"), fresh.getComponent());
        assertEquals(Intent.ACTION_MAIN, fresh.getAction());
        assertTrue(fresh.hasCategory(Intent.CATEGORY_LAUNCHER));
        assertEquals(0, fresh.getFlags());
        assertNull(fresh.getData());
        assertFalse(fresh.hasExtra("legacyExtra"));
        assertFalse(fresh.hasExtra(GuestRestart.PROOF));
        assertEquals(4, fresh.getIntExtra("_c_target_gen", -1));
        assertEquals(200, fresh.getIntExtra("_c_target_pid", -1));
        assertTrue(fresh.getBooleanExtra(GuestRestart.PREPARE, false));
    }
}
