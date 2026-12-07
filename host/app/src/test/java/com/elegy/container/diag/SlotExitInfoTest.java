package com.elegy.container.diag;

import android.app.ApplicationExitInfo;
import android.system.OsConstants;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 36)
public class SlotExitInfoTest {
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
