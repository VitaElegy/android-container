package com.elegy.container.core;

import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

/** Validates the path exposed to guests. The APK loader still consumes only pinned descriptors. */
public final class StagedApkPath {
    private StagedApkPath() {}

    public static boolean matches(String path, StructStat pinned) {
        if (path == null || !path.startsWith("/")) return false;
        try {
            return sameSnapshot(Os.lstat(path), pinned) && Os.access(path, OsConstants.R_OK);
        } catch (ErrnoException e) {
            return false;
        }
    }

    static boolean sameSnapshot(StructStat named, StructStat pinned) {
        return OsConstants.S_ISREG(named.st_mode) && (named.st_mode & 07777) == 0400
                && named.st_dev == pinned.st_dev && named.st_ino == pinned.st_ino
                && named.st_size == pinned.st_size;
    }
}
