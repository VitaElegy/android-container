package com.elegy.container.update;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.CancellationSignal;
import com.elegy.container.BuildConfig;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Properties;

/** Accessed only on the downloader's serial worker. Metadata is published by atomic rename. */
final class UpdateCache {
    final Context app;
    final UpdateManifest release;
    final Path apk, part, meta;
    long totalBytes;
    String etag = "", lastModified = "";

    UpdateCache(Context app, UpdateManifest release) throws IOException {
        this.app = app;
        this.release = release;
        Path dir = UpdateFileProvider.directory(app).toPath();
        Files.createDirectories(dir);
        String name = "update-" + release.versionCode + ".apk";
        apk = dir.resolve(name);
        part = dir.resolve(name + ".part");
        meta = dir.resolve(name + ".meta");
        totalBytes = release.sizeBytes;
    }

    long saved() { return part.toFile().length(); }

    void reset() throws IOException {
        Files.deleteIfExists(part);
        Files.deleteIfExists(meta);
        totalBytes = release.sizeBytes;
        etag = lastModified = "";
    }

    void loadPartial() throws IOException {
        if (Files.isRegularFile(part, LinkOption.NOFOLLOW_LINKS)
                && Files.isRegularFile(meta, LinkOption.NOFOLLOW_LINKS) && Files.size(meta) < 65536) {
            Properties p = new Properties();
            try (InputStream in = Files.newInputStream(meta, LinkOption.NOFOLLOW_LINKS)) {
                p.load(in);
                long total = Long.parseLong(p.getProperty("totalBytes", ""));
                if (release.apkUrl.toString().equals(p.getProperty("url"))
                        && Integer.toString(release.versionCode).equals(p.getProperty("versionCode"))
                        && release.sha256 != null && release.sha256.equals(p.getProperty("sha256"))
                        && (total == -1 || total >= saved())
                        && (release.sizeBytes < 0 || total == release.sizeBytes)) {
                    etag = p.getProperty("etag", "");
                    lastModified = p.getProperty("lastModified", "");
                    totalBytes = total;
                    return;
                }
            } catch (IllegalArgumentException ignored) {
                // Malformed sidecar, including a partial write from an older client.
            }
        }
        reset();
    }

    String validator() {
        if (etag.startsWith("W/")) return null;
        String value = etag.isEmpty() ? lastModified : etag;
        return value.isEmpty() || value.contains("\r") || value.contains("\n") ? null : value;
    }

    void record(HttpURLConnection conn, long total, boolean append) throws IOException {
        String tag = conn.getHeaderField("ETag");
        String date = conn.getHeaderField("Last-Modified");
        if (!append || tag != null) etag = tag == null ? "" : tag;
        if (!append || date != null) lastModified = date == null ? "" : date;
        totalBytes = total;
        Properties p = new Properties();
        p.setProperty("url", release.apkUrl.toString());
        p.setProperty("versionCode", Integer.toString(release.versionCode));
        p.setProperty("sha256", release.sha256);
        p.setProperty("etag", etag);
        p.setProperty("lastModified", lastModified);
        p.setProperty("totalBytes", Long.toString(total));
        Path temp = meta.resolveSibling(meta.getFileName() + ".tmp");
        Files.deleteIfExists(temp);
        try {
            try (OutputStream out = Files.newOutputStream(temp, StandardOpenOption.CREATE_NEW)) {
                p.store(out, null);
            }
            move(temp, meta);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    void cleanOtherVersions(long olderThan) {
        File[] files = apk.getParent().toFile().listFiles();
        if (files == null) return;
        for (File file : files) {
            String name = file.getName();
            if (name.matches("update-[0-9]+\\.apk(\\.part|\\.meta(\\.tmp)?)?")
                    && !name.equals(apk.getFileName().toString()) && !name.startsWith(apk.getFileName() + ".")
                    && file.lastModified() <= olderThan) file.delete();
        }
    }

    void checkSpace(long needed) throws IOException {
        if (needed <= 0 || app.getCacheDir().getUsableSpace() >= needed) return;
        cleanOtherVersions(Long.MAX_VALUE);
        long missing = needed - app.getCacheDir().getUsableSpace();
        if (missing > 0) throw UpdateError.INSUFFICIENT_STORAGE.failure(
                String.format(Locale.ROOT, "请再释放 %.2f MB", Math.ceil(missing * 100.0 / (1024 * 1024)) / 100));
    }

    Uri cached(CancellationSignal cancel) throws IOException {
        if (!Files.exists(apk, LinkOption.NOFOLLOW_LINKS)) return null;
        return verified(apk, cancel);
    }

    Uri verified(Path path, CancellationSignal cancel) throws IOException {
        try {
            if (release.sha256 == null) throw UpdateError.MANIFEST_INVALID.failure("缺少 SHA-256");
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    || (release.sizeBytes > 0 && Files.size(path) != release.sizeBytes)) {
                throw UpdateError.CHECKSUM_MISMATCH.failure();
            }
            MessageDigest digest;
            try {
                digest = MessageDigest.getInstance("SHA-256");
            } catch (NoSuchAlgorithmException e) { throw new AssertionError(e); }
            try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[65536];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    cancel.throwIfCanceled();
                    digest.update(buffer, 0, count);
                }
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte b : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", b & 255));
            if (!release.sha256.contentEquals(hex)) throw UpdateError.CHECKSUM_MISMATCH.failure();
            PackageInfo info = app.getPackageManager().getPackageArchiveInfo(path.toString(), 0);
            if (info == null || !app.getPackageName().equals(info.packageName)
                    || info.getLongVersionCode() <= BuildConfig.VERSION_CODE
                    || (release.inferredCode ? !release.versionName.equals(info.versionName)
                                             : release.versionCode != info.getLongVersionCode())) {
                throw UpdateError.PACKAGE_MISMATCH.failure();
            }
        } catch (UpdateError.Failure e) {
            if (e.code == UpdateError.CHECKSUM_MISMATCH || e.code == UpdateError.PACKAGE_MISMATCH) {
                Files.deleteIfExists(apk);
                reset();
            }
            throw e;
        }
        cancel.throwIfCanceled();
        if (path.equals(part)) move(part, apk);
        Files.deleteIfExists(meta);
        return UpdateFileProvider.uriFor(app, apk.toFile());
    }

    private static void move(Path from, Path to) throws IOException {
        Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }
}
