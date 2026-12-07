package com.elegy.container.core;

import static org.junit.Assert.*;

import android.system.OsConstants;
import android.system.StructStat;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class StagedApkPathTest {
    private static StructStat stat(long dev, long ino, int mode, long size) {
        return new StructStat(dev, ino, mode, 1, 0, 0, 0, size, 0, 0, 0, 0, 0);
    }

    @Test public void nameMustStillPointToTheReadOnlyPinnedInode() {
        int mode = OsConstants.S_IFREG | 0400;
        StructStat pinned = stat(1, 2, mode, 4096);
        assertTrue(StagedApkPath.sameSnapshot(stat(1, 2, mode, 4096), pinned));
        assertFalse(StagedApkPath.sameSnapshot(stat(2, 2, mode, 4096), pinned));
        assertFalse(StagedApkPath.sameSnapshot(stat(1, 3, mode, 4096), pinned));
        assertFalse(StagedApkPath.sameSnapshot(stat(1, 2, mode, 8192), pinned));
        assertFalse(StagedApkPath.sameSnapshot(stat(1, 2, mode | 0200, 4096), pinned));
        assertFalse(StagedApkPath.sameSnapshot(stat(1, 2, OsConstants.S_IFLNK | 0400, 4096), pinned));
        assertFalse(StagedApkPath.matches("relative/staged/base", pinned));
    }
}
