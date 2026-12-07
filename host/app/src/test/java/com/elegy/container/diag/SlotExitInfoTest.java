package com.elegy.container.diag;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.system.OsConstants;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowActivityManager;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 36)
public class SlotExitInfoTest {
    @Test public void retriesUntilHistoryContainsTheMatchingExit() throws Exception {
        Context host = RuntimeEnvironment.getApplication();
        ShadowActivityManager am = Shadows.shadowOf(host.getSystemService(ActivityManager.class));
        am.addApplicationExitInfo(exit(host, 1, "exit_self_321_10123"));
        ApplicationExitInfo expected = exit(host, 0, "exit_self_321_10123");
        AtomicLong elapsed = new AtomicLong();
        ApplicationExitInfo found = SlotExitInfo.awaitRecord(
                () -> SlotExitInfo.find(host, 0, 321, 1000, 1200), elapsed::get, millis -> {
                    assertEquals(50, millis);
                    if (elapsed.addAndGet(millis) == 150) am.addApplicationExitInfo(expected);
                });
        assertSame(expected, found);
        assertTrue(SlotExitInfo.isSelfKill(found, 10123));
        assertEquals(150, elapsed.get());
    }

    @Test public void aMatchingNonSelfKillStopsPollingImmediately() throws Exception {
        Context host = RuntimeEnvironment.getApplication();
        ApplicationExitInfo killed = exit(host, 0, "kill -9");
        ShadowActivityManager am = Shadows.shadowOf(host.getSystemService(ActivityManager.class));
        am.addApplicationExitInfo(killed);
        ApplicationExitInfo found = SlotExitInfo.awaitRecord(
                () -> SlotExitInfo.find(host, 0, 321, 1000, 1200), () -> 0,
                millis -> fail("a matching exit record must not be retried"));
        assertSame(killed, found);
        assertFalse(SlotExitInfo.isSelfKill(found, 10123));
    }

    @Test public void missingExitTimesOutAndCapsTheLastSleep() throws Exception {
        AtomicLong elapsed = new AtomicLong();
        AtomicLong lastSleep = new AtomicLong();
        AtomicInteger queries = new AtomicInteger();
        assertNull(SlotExitInfo.awaitRecord(() -> {
            queries.incrementAndGet();
            elapsed.addAndGet(28); // Account for time spent in the system query.
            return null;
        }, elapsed::get, millis -> {
            assertTrue(millis > 0 && millis <= 50);
            lastSleep.set(millis);
            elapsed.addAndGet(millis);
        }));
        assertEquals(1200, elapsed.get());
        assertEquals(16, queries.get());
        assertEquals(2, lastSleep.get());
    }

    private static ApplicationExitInfo exit(Context host, int slot, String description) {
        return ShadowActivityManager.ApplicationExitInfoBuilder.newBuilder()
                .setPid(321).setProcessName(host.getPackageName() + ":p" + slot).setRealUid(10123)
                .setReason(ApplicationExitInfo.REASON_SIGNALED).setStatus(OsConstants.SIGKILL)
                .setDescription(description).setTimestamp(1100).build();
    }

    @Test public void onlyTheMatchingPlatformSelfKillCanRecover() {
        int signaled = ApplicationExitInfo.REASON_SIGNALED;
        int sigkill = OsConstants.SIGKILL;
        String marker = "exit_self_321_10123";
        assertTrue(SlotExitInfo.isSelfKill(signaled, sigkill, marker, 321, 10123));
        assertFalse(SlotExitInfo.isSelfKill(signaled, sigkill, null, 321, 10123));
        assertFalse(SlotExitInfo.isSelfKill(signaled, sigkill, "kill -9", 321, 10123));
        assertFalse(SlotExitInfo.isSelfKill(signaled, sigkill, marker, 322, 10123));
        assertFalse(SlotExitInfo.isSelfKill(signaled, sigkill, marker, 321, 10124));
        assertFalse(SlotExitInfo.isSelfKill(signaled, OsConstants.SIGTERM, marker, 321, 10123));
        assertFalse(SlotExitInfo.isSelfKill(ApplicationExitInfo.REASON_CRASH, sigkill, marker, 321, 10123));
        assertFalse(SlotExitInfo.isSelfKill(ApplicationExitInfo.REASON_CRASH_NATIVE, sigkill, marker, 321, 10123));
    }

    @Test public void reportLabelsIntentionalExitButKeepsTheSignal() {
        assertEquals("death · 客体主动退出 (REASON_SIGNALED / SIGKILL(9)) · pid=321 gen=3",
                DiagRecorder.slotDeathSummary("death", "exit_self_321_10123", "REASON_SIGNALED", "SIGKILL(9)",
                        321, 3));
        assertEquals("death (REASON_SIGNALED / SIGKILL(9)) · pid=321 gen=3",
                DiagRecorder.slotDeathSummary("death", "", "REASON_SIGNALED", "SIGKILL(9)", 321, 3));
    }
}
