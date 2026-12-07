package com.elegy.container.guest;

import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagStage;

import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import com.elegy.container.core.HiddenApi;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Intercepts Java-layer {@code libcore.io.Libcore.os} syscalls for:
 * 1) Redirecting guest internal data paths ({@code /data/user/<u|0>/<pkg>},
 *    {@code /data/data/<pkg>}, {@code /data/user_de/<u|0>/<pkg>}) and scoped
 *    external storage paths into the guest sandbox ({@code <guestDataDir>},
 *    {@code <deDataDir>}, {@code <guestDataDir>/ext});
 * 2) Redirecting {@code /proc/self/cmdline} and {@code /proc/<pid>/cmdline} to
 *    a slot-private cmdline file without mutating kernel argv0;
 * 3) Sealing guest dynamic code on write-close and rename, never on metadata reads.
 */
public final class JavaIoHook {

    private static final String TAG = "Container";
    private static final int WRITE_OPEN = OsConstants.O_WRONLY | OsConstants.O_RDWR
            | OsConstants.O_CREAT | OsConstants.O_TRUNC;
    private static volatile boolean sInstalled;
    private static final ThreadLocal<Boolean> sInHook = new ThreadLocal<>();
    private static final ConcurrentHashMap<Integer, StructStat> sTrackedDexFds =
            new ConcurrentHashMap<>();

    private JavaIoHook() {
    }

    public static void install(String guestPkg, String guestDataDir, String deDataDir,
                               String cmdlinePath) {
        if (sInstalled || guestPkg == null || guestDataDir == null) {
            return;
        }
        try {
            File extRoot = new File(guestDataDir, "ext");
            if (!extRoot.exists()) {
                //noinspection ResultOfMethodCallIgnored
                extRoot.mkdirs();
            }
            //noinspection ResultOfMethodCallIgnored
            new File(extRoot, "files").mkdirs();
            //noinspection ResultOfMethodCallIgnored
            new File(extRoot, "cache").mkdirs();

            final String extRootPath = extRoot.getAbsolutePath();
            final String dataRootPath = new File(guestDataDir).getAbsolutePath();
            final String deRootPath = deDataDir != null
                    ? new File(deDataDir).getAbsolutePath() : dataRootPath;
            final String[] roots = {new File(guestDataDir).getCanonicalPath() + "/",
                    new File(deRootPath).getCanonicalPath() + "/"};
            final String selfPidCmd = "/proc/" + android.os.Process.myPid() + "/cmdline";
            final int userId = Math.max(0, android.os.Process.myUid() / 100000);
            final PathRule[] rules = buildRules(guestPkg, userId, dataRootPath, deRootPath, extRootPath);

            for (String root : roots) {
                for (String dir : new String[]{"app_tbs", "app_tinker", "code_cache"}) {
                    sealExisting(new File(root, dir).toPath(), roots);
                }
            }

            Class<?> osIface = Class.forName("libcore.io.Os");
            final Object origOs = HiddenApi.getStaticField("libcore.io.Libcore", "os");
            if (origOs == null) {
                DiagRecorder.step(DiagStage.IO_HOOK, "IO_HOOK_JAVA", "Libcore.os unavailable", false);
                return;
            }
            Object proxy = Proxy.newProxyInstance(
                    osIface.getClassLoader(),
                    new Class<?>[]{osIface},
                    (p, method, args) -> {
                        if (args == null || sInHook.get() != null) {
                            return invoke(origOs, method, args);
                        }
                        String name = method.getName();
                        for (int i = 0; i < args.length; i++) {
                            if (args[i] instanceof String) {
                                String path = (String) args[i];
                                if (cmdlinePath != null && ("/proc/self/cmdline".equals(path)
                                        || selfPidCmd.equals(path))) {
                                    args[i] = cmdlinePath;
                                } else {
                                    String rewritten = rewrite(path, rules);
                                    if (rewritten != null) args[i] = rewritten;
                                }
                            }
                        }

                        if ("close".equals(name) && args[0] instanceof FileDescriptor) {
                            FileDescriptor fd = (FileDescriptor) args[0];
                            StructStat tracked = sTrackedDexFds.remove(fdInt(fd));
                            if (tracked != null) {
                                // IoBridge may transfer ownership to a different FileDescriptor.
                                // Check the still-open inode and never chmod by stale path or fd.
                                seal(fd, tracked, roots);
                            }
                        }
                        if ("rename".equals(name) && args[0] instanceof String
                                && args[1] instanceof String && isCandidate((String) args[1])
                                && isGuestParent((String) args[1], roots)) {
                            // Pin the source inode so a concurrent replacement at dst is never sealed.
                            sInHook.set(Boolean.TRUE);
                            FileDescriptor source = null;
                            try {
                                source = pinRegular((String) args[0], roots);
                                Object result = invoke(origOs, method, args);
                                if (source != null) sealPublished(source, (String) args[1], roots);
                                return result;
                            } finally {
                                closeQuietly(source);
                                sInHook.remove();
                            }
                        }

                        Object result = invoke(origOs, method, args);
                        if ("open".equals(name) && result instanceof FileDescriptor) {
                            FileDescriptor fd = (FileDescriptor) result;
                            int number = fdInt(fd);
                            if (number >= 0) {
                                sTrackedDexFds.remove(number);
                                if (args[0] instanceof String && ((Integer) args[1] & WRITE_OPEN) != 0
                                        && isCandidate((String) args[0])) {
                                    trackWrite(fd, number, (String) args[0], roots);
                                }
                            }
                        }
                        return result;
                    });
            HiddenApi.setStaticField("libcore.io.Libcore", "os", proxy);
            try {
                HiddenApi.setStaticField("libcore.io.Libcore", "rawOs", proxy);
            } catch (Throwable ignored) {
            }
            sInstalled = true;
            DiagRecorder.step(DiagStage.IO_HOOK, "IO_HOOK_JAVA", "已安装", true);
            Log.i(TAG, "JAVA_IO_HOOK installed extRoot=" + extRootPath);
        } catch (Throwable t) {
            DiagRecorder.step(DiagStage.IO_HOOK, "IO_HOOK_JAVA", DiagRecorder.describe(t), false);
            Log.w(TAG, "JAVA_IO_HOOK install warn: " + t);
        }
    }

    private static int fdInt(FileDescriptor fd) {
        if (fd == null || !fd.valid()) return -1;
        try {
            Object v = HiddenApi.call(fd, null, "getInt$", new Class<?>[0]);
            if (v instanceof Integer) return (Integer) v;
        } catch (Throwable ignored) {
        }
        return -1;
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args)
            throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e.getTargetException();
        }
    }

    private static boolean isCandidate(String path) {
        return path.endsWith(".zip") || isDclName(path);
    }

    private static boolean isDclName(String path) {
        return path.endsWith(".jar") || path.endsWith(".dex") || path.endsWith(".apk");
    }

    private static boolean isGuestPath(String path, String[] roots) {
        for (String root : roots) {
            if (path.startsWith(root)) return true;
        }
        return false;
    }

    private static boolean isGuestParent(String path, String[] roots) {
        try {
            File parent = new File(path).getAbsoluteFile().getParentFile();
            return parent != null && isGuestPath(parent.getCanonicalPath() + "/", roots);
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    private static boolean sameFile(StructStat a, StructStat b) {
        return a.st_dev == b.st_dev && a.st_ino == b.st_ino;
    }

    private static boolean guestRegularFd(FileDescriptor fd, StructStat st, String[] roots)
            throws android.system.ErrnoException, IOException {
        if (!OsConstants.S_ISREG(st.st_mode) || st.st_nlink != 1) return false;
        String path = Os.readlink("/proc/self/fd/" + fdInt(fd));
        return path.startsWith("/") && isGuestPath(new File(path).getCanonicalPath(), roots);
    }

    private static void trackWrite(FileDescriptor fd, int number, String path, String[] roots) {
        try {
            StructStat st = Os.fstat(fd);
            if (sameFile(st, Os.lstat(path)) && guestRegularFd(fd, st, roots)) {
                sTrackedDexFds.put(number, st);
            }
        } catch (android.system.ErrnoException | IOException ignored) {
            // A concurrently unlinked file does not need publication hardening.
        }
    }

    static boolean containsDex(File pinnedArchive) {
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(pinnedArchive)) {
            return zip.getEntry("classes.dex") != null;
        } catch (IOException | SecurityException e) {
            return false;
        }
    }

    private static void seal(FileDescriptor fd, StructStat expected, String[] roots) {
        try {
            StructStat st = Os.fstat(fd);
            if (sameFile(st, expected) && (st.st_mode & 0777) != 0444
                    && guestRegularFd(fd, st, roots)) {
                File pinned = new File("/proc/self/fd/" + fdInt(fd));
                String name = Os.readlink(pinned.getPath());
                if (isDclName(name) || (name.endsWith(".zip") && containsDex(pinned))) {
                    Os.fchmod(fd, 0444);
                }
            }
        } catch (android.system.ErrnoException | IOException e) {
            Log.w(TAG, "DCL fd seal failed: " + e);
        }
    }

    private static FileDescriptor pinRegular(String path, String[] roots) {
        if (!isGuestParent(path, roots)) return null;
        FileDescriptor fd = null;
        try {
            fd = Os.open(path, OsConstants.O_RDONLY | OsConstants.O_NOFOLLOW
                    | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC, 0);
            if (guestRegularFd(fd, Os.fstat(fd), roots)) return fd;
        } catch (android.system.ErrnoException | IOException ignored) {
        }
        closeQuietly(fd);
        return null;
    }

    private static void sealPublished(FileDescriptor fd, String path, String[] roots) {
        try {
            seal(fd, Os.lstat(path), roots);
        } catch (android.system.ErrnoException ignored) {
        }
    }

    private static void closeQuietly(FileDescriptor fd) {
        if (fd == null) return;
        try {
            Os.close(fd);
        } catch (android.system.ErrnoException ignored) {
        }
    }

    private static void sealExisting(Path dir, String[] roots) {
        try {
            // walkFileTree does not follow links unless FOLLOW_LINKS is passed.
            Files.walkFileTree(dir, java.util.Collections.emptySet(), 8, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String path = file.toString();
                    if (attrs.isRegularFile() && isCandidate(path)) {
                        FileDescriptor fd = pinRegular(path, roots);
                        if (fd != null) {
                            try {
                                sealPublished(fd, path, roots);
                            } finally {
                                closeQuietly(fd);
                            }
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException e) {
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            Log.w(TAG, "DCL cache scan failed: " + dir, e);
        }
    }

    static final class PathRule {
        final String prefix;
        final String targetRoot;

        PathRule(String prefix, String targetRoot) {
            this.prefix = prefix;
            this.targetRoot = targetRoot;
        }
    }

    static PathRule[] buildRules(String guestPkg, int userId, String dataRoot,
                                 String deRoot, String extRoot) {
        java.util.ArrayList<PathRule> list = new java.util.ArrayList<>(12);
        list.add(new PathRule("/data/user/" + userId + "/" + guestPkg, dataRoot));
        if (userId != 0) {
            list.add(new PathRule("/data/user/0/" + guestPkg, dataRoot));
        }
        list.add(new PathRule("/data/data/" + guestPkg, dataRoot));
        String effectiveDe = (deRoot != null && !deRoot.isEmpty()) ? deRoot : dataRoot;
        list.add(new PathRule("/data/user_de/" + userId + "/" + guestPkg, effectiveDe));
        if (userId != 0) {
            list.add(new PathRule("/data/user_de/0/" + guestPkg, effectiveDe));
        }
        list.add(new PathRule("/storage/emulated/" + userId + "/Android/data/" + guestPkg, extRoot));
        list.add(new PathRule("/storage/emulated/" + userId + "/Android/obb/" + guestPkg, extRoot));
        if (userId != 0) {
            list.add(new PathRule("/storage/emulated/0/Android/data/" + guestPkg, extRoot));
            list.add(new PathRule("/storage/emulated/0/Android/obb/" + guestPkg, extRoot));
        }
        list.add(new PathRule("/sdcard/Android/data/" + guestPkg, extRoot));
        list.add(new PathRule("/sdcard/Android/obb/" + guestPkg, extRoot));
        return list.toArray(new PathRule[0]);
    }

    static String rewrite(String path, PathRule[] rules) {
        if (path == null || path.isEmpty() || rules == null) return null;
        for (PathRule rule : rules) {
            String suffix = matchPrefix(path, rule.prefix);
            if (suffix != null) {
                return rule.targetRoot + suffix;
            }
        }
        return null;
    }

    private static String matchPrefix(String path, String prefix) {
        if (!path.startsWith(prefix)) return null;
        int len = prefix.length();
        if (path.length() == len) return "";
        if (path.charAt(len) == '/') return path.substring(len);
        return null;
    }
}
