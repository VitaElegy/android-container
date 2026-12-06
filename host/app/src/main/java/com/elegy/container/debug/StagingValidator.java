package com.elegy.container.debug;

import android.content.Context;
import android.os.ParcelFileDescriptor;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.security.MessageDigest;

/**
 * 诊断入口统一校验：私有 staging 目录 + 常规文件 + 只读 + 可选 SHA-256。
 *
 * 源文件只打开一次：同一个 fd 上流式计算 SHA-256 并物化到 files/staged/&lt;sha256&gt;，
 * 发布为 0400 内容寻址快照；快照本身以 O_NOFOLLOW 打开、同一只读 FD 上复算摘要，
 * 并把该 FD 以 ParcelFileDescriptor 形式一直持有到装载结束（跨 Binder 传递）。
 */
public final class StagingValidator {
    private static final String TAG = "Container";
    private static final String STAGED_DIR = "staged";
    private static final int READ_ONLY = 0400;
    private static final int MAX_READ_BYTES = 8 * 1024 * 1024;

    private StagingValidator() {
    }

    /** 已验证快照：路径 + 内容摘要 + 打开 FD 上的目录项身份 + 固定的只读 FD。 */
    public static final class Snapshot {
        public final String path;
        public final String sha256;
        public final long dev;
        public final long ino;
        public final long size;
        public final ParcelFileDescriptor pfd;

        Snapshot(String path, String sha256, long dev, long ino, long size,
                 ParcelFileDescriptor pfd) {
            this.path = path;
            this.sha256 = sha256;
            this.dev = dev;
            this.ino = ino;
            this.size = size;
            this.pfd = pfd;
        }

        public void close() {
            if (pfd != null) {
                try {
                    pfd.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 仅需要路径的调用方：返回路径并立刻关闭固定 FD（装载端会自行按路径再固定）。 */
    static String validate(Context ctx, String path, String expectedSha) {
        Snapshot s = validateSnapshot(ctx, path, expectedSha);
        if (s == null) {
            return null;
        }
        String out = s.path;
        s.close();
        return out;
    }

    public static Snapshot validateSnapshot(Context ctx, String path, String expectedSha) {
        if (path == null) {
            return null;
        }
        FileDescriptor src = null;
        File tmp = null;
        try {
            File root = ctx.getFilesDir().getCanonicalFile();
            String rootPath = root.getPath();

            // 只规范化可信父目录，文件名保持原名并直接 O_NOFOLLOW 打开：
            // 绝不在 lstat 之后再 getCanonicalPath()——那会跟随期间换入的符号链接。
            File input = new File(path).getAbsoluteFile();
            File parent = input.getParentFile();
            String name = input.getName();
            if (parent == null || name.isEmpty() || ".".equals(name)
                    || "..".equals(name) || name.indexOf('/') >= 0) {
                Log.e(TAG, "STAGING_REJECT bad path=" + path);
                return null;
            }
            File canonParent = parent.getCanonicalFile();
            if (!canonParent.getPath().equals(rootPath)
                    && !canonParent.getPath().startsWith(rootPath + File.separator)) {
                Log.e(TAG, "STAGING_REJECT path=" + path);
                return null;
            }
            File opened = new File(canonParent, name);

            // O_NOFOLLOW + fstat：绑定实际打开的文件，而不是再次按路径解析。
            src = Os.open(opened.getPath(),
                    OsConstants.O_RDONLY | OsConstants.O_CLOEXEC
                            | OsConstants.O_NOFOLLOW, 0);
            StructStat st = Os.fstat(src);
            if (!OsConstants.S_ISREG(st.st_mode) || (st.st_mode & 07777) != READ_ONLY
                    || st.st_size <= 0) {
                Log.e(TAG, "STAGING_REJECT not-readonly-regular path=" + path
                        + " mode=0" + Integer.toOctalString(st.st_mode));
                return null;
            }
            StructStat pathStat = Os.stat(opened.getPath());
            if (pathStat.st_dev != st.st_dev || pathStat.st_ino != st.st_ino) {
                Log.e(TAG, "STAGING_REJECT opened-outside path=" + path);
                return null;
            }

            File dir = new File(root, STAGED_DIR);
            if (!dir.isDirectory() && !dir.mkdirs()) {
                Log.e(TAG, "STAGING_REJECT no staged dir");
                return null;
            }
            String dirPath = dir.getCanonicalPath();
            if (!dirPath.startsWith(rootPath + File.separator)) {
                Log.e(TAG, "STAGING_REJECT staged dir escaped");
                return null;
            }
            StructStat dst = Os.lstat(dirPath);
            if (!OsConstants.S_ISDIR(dst.st_mode) || OsConstants.S_ISLNK(dst.st_mode)) {
                Log.e(TAG, "STAGING_REJECT staged dir not real dir");
                return null;
            }

            tmp = File.createTempFile("stg-", ".tmp", dir);
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                int r;
                while ((r = Os.read(src, buf, 0, buf.length)) > 0) {
                    md.update(buf, 0, r);
                    out.write(buf, 0, r);
                }
                out.getFD().sync();
                Os.fchmod(out.getFD(), READ_ONLY);
            }
            long total = tmp.length();
            String digest = hex(md.digest());
            if (expectedSha != null && !expectedSha.isEmpty()
                    && !expectedSha.equalsIgnoreCase(digest)) {
                deleteQuietly(tmp);
                Log.e(TAG, "STAGING_SHA_MISMATCH path=" + path
                        + " expected=" + expectedSha + " actual=" + digest);
                return null;
            }

            File target = new File(dir, digest);
            Snapshot hit = openPinnedSnapshot(target, digest, total);
            if (hit != null) {
                deleteQuietly(tmp);
                return hit;
            }
            // 目标不存在/是符号链接/带写权限/内容不符时，用原子 rename 覆盖。
            try {
                java.nio.file.Files.move(tmp.toPath(), target.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (Throwable t) {
                if (!tmp.renameTo(target)) {
                    deleteQuietly(tmp);
                    Log.e(TAG, "STAGING_PUBLISH_FAIL path=" + path, t);
                    return null;
                }
            }
            tmp = null;
            Snapshot snap = openPinnedSnapshot(target, digest, total);
            if (snap == null) {
                Log.e(TAG, "STAGING_PUBLISH_SHA_MISMATCH path=" + path);
                deleteQuietly(target);
                return null;
            }
            return snap;
        } catch (Throwable t) {
            Log.e(TAG, "STAGING_REJECT path=" + path, t);
            return null;
        } finally {
            if (tmp != null) {
                deleteQuietly(tmp);
            }
            if (src != null) {
                try {
                    Os.close(src);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 从已验证快照的固定只读 FD 流式读取全部字节。
     *
     * 调用方拿到的是 dup 出来的新 FD（共享 offset，读前先归零），绝不按路径重开；
     * 读取上限固定，超限按失败处理而不是静默截断。
     */
    static byte[] readAllFd(ParcelFileDescriptor pfd, int maxBytes) throws Exception {
        if (pfd == null) {
            throw new IllegalArgumentException("pfd == null");
        }
        ParcelFileDescriptor dup = ParcelFileDescriptor.dup(pfd.getFileDescriptor());
        try {
            Os.lseek(dup.getFileDescriptor(), 0, OsConstants.SEEK_SET);
            java.io.InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(dup);
            try {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int r;
                while ((r = in.read(buf)) > 0) {
                    if (out.size() + r > maxBytes) {
                        throw new IllegalStateException("staged FD exceeds " + maxBytes + " bytes");
                    }
                    out.write(buf, 0, r);
                }
                return out.toByteArray();
            } finally {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            try {
                dup.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /**
     * 以 O_NOFOLLOW 打开快照，fstat 核对普通文件/无写位/尺寸，同一只读 FD 上复算摘要，
     * 再把该 FD 固定为 ParcelFileDescriptor 返回（dev/ino 全部来自这个已打开 FD）。
     */
    private static Snapshot openPinnedSnapshot(File target, String digest, long expectedSize) {
        FileDescriptor fd = null;
        try {
            fd = Os.open(target.getPath(),
                    OsConstants.O_RDONLY | OsConstants.O_CLOEXEC
                            | OsConstants.O_NOFOLLOW, 0);
            StructStat st = Os.fstat(fd);
            if (!OsConstants.S_ISREG(st.st_mode) || (st.st_mode & 07777) != READ_ONLY
                    || st.st_size != expectedSize) {
                Os.close(fd);
                return null;
            }
            StructStat atPath = Os.stat(target.getPath());
            if (atPath.st_dev != st.st_dev || atPath.st_ino != st.st_ino) {
                Os.close(fd);
                return null;
            }
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int r;
            while ((r = Os.read(fd, buf, 0, buf.length)) > 0) {
                md.update(buf, 0, r);
            }
            String actual = hex(md.digest());
            if (!digest.equalsIgnoreCase(actual)) {
                Os.close(fd);
                return null;
            }
            // 摘要读完把偏移复位，再 dup 出跨 Binder 的只读 FD（dup 共享偏移）。
            Os.lseek(fd, 0, OsConstants.SEEK_SET);
            ParcelFileDescriptor pfd = ParcelFileDescriptor.dup(fd);
            Os.close(fd);
            fd = null;
            return new Snapshot(target.getCanonicalPath(), actual,
                    st.st_dev, st.st_ino, st.st_size, pfd);
        } catch (Throwable t) {
            // 首次发布前目标尚不存在属于正常缓存缺失，不按失败记日志。
            boolean missing = t instanceof android.system.ErrnoException
                    && ((android.system.ErrnoException) t).errno == OsConstants.ENOENT;
            if (!missing) {
                Log.e(TAG, "STAGING_REJECT snapshot open", t);
            }
            if (fd != null) {
                try {
                    Os.close(fd);
                } catch (Throwable ignored) {
                }
            }
            return null;
        }
    }

    private static void deleteQuietly(File f) {
        if (f != null) {
            //noinspection ResultOfMethodCallIgnored
            f.delete();
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
