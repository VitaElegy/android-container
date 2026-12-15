package com.elegy.container.ui;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Map;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;

/** Content-addressed staging. The caller owns the open source and pins the result. */
final class ApkSnapshot {
    private ApkSnapshot() {}

    record Result(File file, boolean reused, boolean digestHit) {}

    // Only for system-owned package-manager files. Never persist mappings in guest-accessible storage.
    record InstalledFile(String path, long device, long inode, long size, long modifiedNs, long changedNs) {}

    private static final Map<InstalledFile, String> digests = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<InstalledFile, String> eldest) {
            return size() > 128;
        }
    };

    static Result stage(FileInputStream source, File dir, InstalledFile key) throws IOException {
        if (key == null) return stage(source, dir);
        String digest;
        synchronized (digests) {
            digest = digests.get(key);
        }
        if (digest != null) {
            File target = new File(dir, digest);
            if (usable(target, key.size())) return new Result(target, true, true);
        }
        Result result = stage(source, dir);
        synchronized (digests) {
            digests.put(key, result.file().getName());
        }
        return result;
    }

    static Result stage(FileInputStream source, File dir) throws IOException {
        long size = source.getChannel().size();
        if (size <= 0) throw new IOException("APK 文件为空");
        byte[] buffer = new byte[128 * 1024];
        // Size only selects the I/O strategy. Always derive the name from source bytes.
        // Cold install: hash and copy in one pass. Repeat: no temp file, write or fsync.
        File[] entries = dir.listFiles();
        if (entries != null) {
            for (File entry : entries) {
                if (entry.getName().length() != 64 || entry.length() != size) continue;
                File target = new File(dir, transfer(source, null, buffer, size));
                if (usable(target, size)) return new Result(target, true, false);
                source.getChannel().position(0);
                break;
            }
        }

        Path temp = Files.createTempFile(dir.toPath(), ".ui_tmp_", ".apk");
        try {
            File target;
            try (FileOutputStream out = new FileOutputStream(temp.toFile())) {
                target = new File(dir, transfer(source, out, buffer, size));
                if (usable(target, size)) return new Result(target, true, false);
                Files.setPosixFilePermissions(temp, PosixFilePermissions.fromString("r--------"));
                out.getFD().sync();
            }
            Files.move(temp, target.toPath(), ATOMIC_MOVE);
            return new Result(target, false, false);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static boolean usable(File file, long size) throws IOException {
        return Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS) && file.length() == size
                && Files.getPosixFilePermissions(file.toPath(), NOFOLLOW_LINKS)
                        .equals(PosixFilePermissions.fromString("r--------"));
    }

    private static String transfer(FileInputStream in, FileOutputStream out, byte[] buffer, long size)
            throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
        long total = 0;
        for (int n; (n = in.read(buffer)) != -1;) {
            if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
            total += n;
            if (total > size) throw new IOException("APK 大小已变化");
            digest.update(buffer, 0, n);
            if (out != null) out.write(buffer, 0, n);
        }
        if (total != size) throw new IOException("APK 读取不完整");
        StringBuilder hex = new StringBuilder(64);
        for (byte b : digest.digest()) {
            hex.append(Character.forDigit((b & 255) >>> 4, 16));
            hex.append(Character.forDigit(b & 15, 16));
        }
        return hex.toString();
    }
}
