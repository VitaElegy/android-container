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
import java.io.FileOutputStream;
import java.security.MessageDigest;

/**
 * Streams any readable base/split APK (including large /data/app APKs) into
 * {@code files/staged/<sha256>} with exact mode 0400 and returns a pinned
 * read-only ParcelFileDescriptor + (sha256, dev, ino, size) matching
 * RegistryProvider's P5-REG-6 snapshot contract.
 *
 * <p>If {@code files/staged/<sha256>} is already materialized with mode 0400,
 * subsequent launches reuse it immediately without re-copying.</p>
 */
public final class SpaceStagingHelper {

    public static final class PinnedSnapshot implements AutoCloseable {
        public final String path;
        public final String sha256;
        public final long dev;
        public final long ino;
        public final long size;
        public final ParcelFileDescriptor pfd;

        PinnedSnapshot(String path, String sha256, long dev, long ino, long size,
                       ParcelFileDescriptor pfd) {
            this.path = path;
            this.sha256 = sha256;
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.pfd = pfd;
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
        if (!stagedDir.exists() && !stagedDir.mkdirs()) {
            throw new IllegalStateException("无法创建 staged 目录");
        }
        Os.chmod(stagedDir.getPath(), 0700);

        File tmp = new File(stagedDir, ".ui_tmp_" + System.nanoTime());
        String sha;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[128 * 1024];
            try (FileInputStream in = new FileInputStream(srcFile);
                 FileOutputStream out = new FileOutputStream(tmp)) {
                int n;
                while ((n = in.read(buf)) > 0) {
                    md.update(buf, 0, n);
                    out.write(buf, 0, n);
                }
                out.getFD().sync();
            }
            sha = toHex(md.digest());
            File dest = new File(stagedDir, sha);
            if (dest.exists()) {
                // Already materialized; discard temp copy
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                Os.chmod(dest.getPath(), 0400);
            } else {
                Os.chmod(tmp.getPath(), 0400);
                if (!tmp.renameTo(dest)) {
                    throw new IllegalStateException("发布快照失败");
                }
            }

            FileDescriptor fd = Os.open(dest.getPath(),
                    OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0);
            try {
                StructStat st = Os.fstat(fd);
                ParcelFileDescriptor pfd = ParcelFileDescriptor.dup(fd);
                Os.close(fd);
                fd = null;
                return new PinnedSnapshot(
                        dest.getPath(), sha, st.st_dev, st.st_ino, st.st_size, pfd);
            } catch (Throwable t) {
                if (fd != null) {
                    try { Os.close(fd); } catch (Throwable ignored) {}
                }
                throw t;
            }
        } catch (Throwable t) {
            if (tmp.exists()) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            throw t;
        }
    }

    private static String toHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }
}
