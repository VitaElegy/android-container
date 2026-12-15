package com.elegy.container.ui;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.IOException;

/**
 * Streams any readable base/split APK (including large /data/app APKs) into
 * {@code files/staged/<sha256>} with exact mode 0400 and returns a pinned
 * read-only ParcelFileDescriptor + (sha256, dev, ino, size) matching
 * RegistryProvider's P5-REG-6 snapshot contract.
 *
 * <p>If {@code files/staged/<sha256>} is already materialized with mode 0400,
 * subsequent launches can reuse it without re-copying. The registry and slot
 * still recompute the full SHA-256 of every pinned descriptor.</p>
 */
public final class SpaceStagingHelper {

    public static final class PinnedSnapshot implements AutoCloseable {
        public final String path;
        public final String sha256;
        public final long dev;
        public final long ino;
        public final long size;
        public final ParcelFileDescriptor pfd;
        public final boolean reused;
        public final boolean digestHit;

        PinnedSnapshot(ApkSnapshot.Result snapshot, StructStat stat, ParcelFileDescriptor pfd) {
            this.path = snapshot.file().getPath();
            this.sha256 = snapshot.file().getName();
            this.dev = stat.st_dev;
            this.ino = stat.st_ino;
            this.size = stat.st_size;
            this.pfd = pfd;
            this.reused = snapshot.reused();
            this.digestHit = snapshot.digestHit();
        }

        @Override
        public void close() {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private SpaceStagingHelper() {
    }

    public static PinnedSnapshot pinApk(Context ctx, String srcPath) throws Exception {
        DiagRecorder.step(DiagStage.STAGING, "STAGING", "开始固定 APK", true);
        try {
            PinnedSnapshot result = pin(ctx, srcPath);
            DiagRecorder.step(DiagStage.STAGING, "STAGING", "完成 bytes=" + result.size, true);
            return result;
        } catch (Throwable t) {
            DiagRecorder.step(DiagStage.STAGING, "STAGING", t.toString(), false);
            throw t;
        }
    }

    private static ApkSnapshot.InstalledFile installedFile(String path, StructStat st) {
        if (!path.startsWith("/data/app/") || (st.st_uid != 0 && st.st_uid != android.os.Process.SYSTEM_UID)
                || (st.st_mode & 0022) != 0 || st.st_size <= 0) return null;
        return new ApkSnapshot.InstalledFile(path, st.st_dev, st.st_ino, st.st_size,
                st.st_mtim.tv_sec * 1_000_000_000L + st.st_mtim.tv_nsec,
                st.st_ctim.tv_sec * 1_000_000_000L + st.st_ctim.tv_nsec);
    }

    private static PinnedSnapshot pin(Context ctx, String srcPath) throws Exception {
        if (srcPath == null || srcPath.isEmpty()) {
            throw new IllegalArgumentException("APK 路径为空");
        }
        File srcFile = new File(srcPath);
        // Boolean access checks discard ENOENT/EACCES. Keep the cause from stat/open.
        if (!OsConstants.S_ISREG(Os.stat(srcPath).st_mode)) {
            throw new java.io.IOException("APK 路径不是普通文件");
        }
        File stagedDir = new File(ctx.getFilesDir().getCanonicalFile(), "staged");
        if (!stagedDir.mkdir() && !OsConstants.S_ISDIR(Os.lstat(stagedDir.getPath()).st_mode)) {
            throw new IOException("无法创建 staged 目录");
        }
        Os.chmod(stagedDir.getPath(), 0700);

        ApkSnapshot.Result snapshot;
        long size;
        try (FileInputStream in = new FileInputStream(srcFile)) {
            StructStat src = Os.fstat(in.getFD());
            if (!OsConstants.S_ISREG(src.st_mode)) throw new IOException("APK 路径不是普通文件");
            size = src.st_size;
            ApkSnapshot.InstalledFile key = installedFile(srcPath, src);
            snapshot = ApkSnapshot.stage(in, stagedDir, key);
            if (key != null && !key.equals(installedFile(srcPath, Os.fstat(in.getFD())))) {
                throw new IOException("应用正在更新，请稍后重试");
            }
        }
        File dest = snapshot.file();
        FileDescriptor fd = Os.open(dest.getPath(), OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
                | OsConstants.O_CLOEXEC | OsConstants.O_NONBLOCK, 0);
        try {
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || (st.st_mode & 07777) != 0400
                    || st.st_size != size || size <= 0) {
                throw new IOException("APK 快照无效");
            }
            return new PinnedSnapshot(snapshot, st, ParcelFileDescriptor.dup(fd));
        } finally {
            Os.close(fd);
        }
    }
}
