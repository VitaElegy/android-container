package com.elegy.container.guest;

import java.io.File;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.Callable;

/** Shares completed native extraction between processes. A failed writer leaves no valid stamp. */
final class NativeExtraction {
    private NativeExtraction() {}

    static void extract(java.util.zip.ZipFile zip, File dir, String abi,
                        java.util.Set<String> installed) throws java.io.IOException {
        Path owned = Files.createDirectories(dir.toPath().resolve(".extract_owned"));
        String prefix = "lib/" + abi + "/";
        java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
        while (entries.hasMoreElements()) {
            ZipEntry entry = entries.nextElement();
            if (!entry.getName().startsWith(prefix) || !entry.getName().endsWith(".so")) continue;
            String name = entry.getName().substring(prefix.length());
            if (name.contains("/")) continue;
            File temp = File.createTempFile(".extract-", ".tmp", dir);
            try {
                try (InputStream in = zip.getInputStream(entry);
                     java.io.FileOutputStream out = new java.io.FileOutputStream(temp)) {
                    byte[] buffer = new byte[64 * 1024];
                    int read;
                    while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                    out.getFD().sync();
                }
                if (temp.length() != entry.getSize() || !temp.setExecutable(true, true)) {
                    throw new java.io.IOException("incomplete native library " + name);
                }
                // Record ownership before publication so a failed update can be rolled back
                // without deleting libraries created by the guest itself.
                owned.resolve(name).toFile().createNewFile();
                Files.move(temp.toPath(), new File(dir, name).toPath(),
                        StandardCopyOption.ATOMIC_MOVE);
                installed.add(name);
            } finally {
                Files.deleteIfExists(temp.toPath());
            }
        }
    }

    static void prune(Path dir, java.util.Set<String> installed) throws java.io.IOException {
        try (java.nio.file.DirectoryStream<Path> markers =
                     Files.newDirectoryStream(dir.resolve(".extract_owned"), "*.so")) {
            for (Path marker : markers) {
                String name = marker.getFileName().toString();
                if (installed.contains(name)) continue;
                Files.deleteIfExists(dir.resolve(name));
                Files.delete(marker);
            }
        }
    }

    static synchronized int ensure(Path dir, String digest, String abi, Callable<Integer> extract)
            throws Exception {
        Files.createDirectories(dir);
        Path stamp = dir.resolve(".extract_stamp");
        // The registry digest is an ordered chain of fixed-width, verified APK hashes.
        byte[] identity = ("native-v1\n" + abi + "\n" + digest).getBytes(StandardCharsets.US_ASCII);
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(identity);
        StringBuilder hex = new StringBuilder(65);
        for (byte value : hash) {
            hex.append(Character.forDigit((value & 255) >>> 4, 16));
            hex.append(Character.forDigit(value & 15, 16));
        }
        String key = hex.append('\n').toString();
        try (FileChannel channel = FileChannel.open(dir.resolve(".extract.lock"),
                     StandardOpenOption.CREATE, StandardOpenOption.WRITE, java.nio.file.LinkOption.NOFOLLOW_LINKS);
             FileLock ignored = channel.lock()) {
            if (Files.isRegularFile(stamp, java.nio.file.LinkOption.NOFOLLOW_LINKS) && Files.size(stamp) <= key.length() + 11) {
                String value = new String(Files.readAllBytes(stamp), StandardCharsets.US_ASCII);
                if (value.startsWith(key)) {
                    try {
                        int count = Integer.parseInt(value.substring(key.length()));
                        if (count >= 0) return count;
                    } catch (NumberFormatException incomplete) {
                        // A malformed receipt must be rebuilt.
                    }
                }
            }
            Files.deleteIfExists(stamp);
            int count = extract.call();
            Path tmp = Files.createTempFile(dir, ".extract-stamp-", ".tmp");
            try {
                Files.write(tmp, (key + count).getBytes(StandardCharsets.US_ASCII),
                        StandardOpenOption.WRITE, StandardOpenOption.SYNC);
                Files.move(tmp, stamp, StandardCopyOption.ATOMIC_MOVE);
            } finally {
                Files.deleteIfExists(tmp);
            }
            return count;
        }
    }
}
