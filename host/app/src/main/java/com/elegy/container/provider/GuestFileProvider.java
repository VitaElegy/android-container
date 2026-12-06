package com.elegy.container.provider;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.webkit.MimeTypeMap;

import java.io.File;
import java.io.FileDescriptor;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Exact file grants. Both the issuer and the provider validate the same physical path. */
public final class GuestFileProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    static void segment(String part) {
        if (part.isEmpty() || part.equals(".") || part.equals("..") || part.indexOf('/') >= 0
                || part.indexOf('\0') >= 0) throw new SecurityException("Invalid guest path");
    }

    public static Uri checkedUri(Context host, String pkg, String root, List<String> relative) {
        Uri.Builder builder = new Uri.Builder().scheme("content")
                .authority(host.getPackageName() + ".guestfile").appendPath(pkg).appendPath(root);
        for (String part : relative) {
            segment(part);
            builder.appendPath(part);
        }
        Uri uri = builder.build();
        resolve(host, uri);
        return uri;
    }

    static final class Target {
        final File base;
        final File file;
        Target(File base, File file) { this.base = base; this.file = file; }

        // Pin every directory from a trusted host base. A rename or symlink swap between
        // canonicalization and open/delete must never redirect a write into another sandbox.
        ParcelFileDescriptor parent() throws IOException, ErrnoException {
            ParcelFileDescriptor dir = directory(base.toString());
            try {
                for (java.nio.file.Path part : base.toPath().relativize(file.getParentFile().toPath())) {
                    ParcelFileDescriptor child = directory(child(dir, part.toString()));
                    dir.close();
                    dir = child;
                }
                return dir;
            } catch (Throwable t) {
                dir.close();
                throw t;
            }
        }

        private static ParcelFileDescriptor directory(String path) throws IOException, ErrnoException {
            try (ParcelFileDescriptor fd = open(path, OsConstants.O_RDONLY | OsConstants.O_NONBLOCK)) {
                if (!OsConstants.S_ISDIR(Os.fstat(fd.getFileDescriptor()).st_mode)) {
                    throw new SecurityException("Expected guest directory");
                }
                return fd.dup();
            }
        }

        String leaf(ParcelFileDescriptor dir) { return child(dir, file.getName()); }
        private static String child(ParcelFileDescriptor fd, String name) {
            return "/proc/self/fd/" + fd.getFd() + "/" + name;
        }
    }

    static Target resolve(Context host, Uri uri) {
        List<String> path = uri.getPathSegments();
        if (!"content".equals(uri.getScheme()) || !(host.getPackageName() + ".guestfile").equals(uri.getAuthority())
                || path.size() < 3) throw new SecurityException("Invalid guest file URI");
        for (String part : path) segment(part);
        String pkg = path.get(0);
        if (!pkg.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)*")) {
            throw new SecurityException("Invalid guest package");
        }
        File base = host.getDataDir();
        String dir;
        switch (path.get(1)) {
            case "files": dir = "files"; break;
            case "cache": dir = "cache"; break;
            case "external-files": dir = "ext/files"; break;
            case "external-cache": dir = "ext/cache"; break;
            case "host-external-files": base = host.getExternalFilesDir(null); dir = "files"; break;
            case "host-external-cache": base = host.getExternalFilesDir(null); dir = "cache"; break;
            default: throw new SecurityException("Unknown guest file root");
        }
        if (base == null) throw new SecurityException("Guest storage unavailable");
        try {
            base = base.getCanonicalFile();
            File root = new File(new File(new File(base, "guests"), pkg), dir);
            File file = root;
            for (String part : path.subList(2, path.size())) file = new File(file, part);
            File canonical = file.getCanonicalFile();
            if (!canonical.equals(file) || !canonical.toPath().startsWith(root.toPath())) {
                throw new SecurityException("Guest file escaped root");
            }
            if (canonical.isDirectory()) throw new SecurityException("File grant points to directory");
            return new Target(base, canonical);
        } catch (IOException e) {
            throw new SecurityException("Invalid guest path", e);
        }
    }

    private static ParcelFileDescriptor open(String name, int flags) throws IOException, ErrnoException {
        FileDescriptor raw = Os.open(name, flags | OsConstants.O_NOFOLLOW | OsConstants.O_CLOEXEC, 0600);
        try { return ParcelFileDescriptor.dup(raw); }
        finally { Os.close(raw); }
    }

    private static void regular(StructStat stat) {
        if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_nlink != 1) {
            throw new SecurityException("Expected a private regular file");
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        Target target = resolve(getContext(), uri);
        int flags = ParcelFileDescriptor.parseMode(mode);
        int access = flags & ParcelFileDescriptor.MODE_READ_WRITE;
        int osFlags = access == ParcelFileDescriptor.MODE_READ_WRITE ? OsConstants.O_RDWR
                : access == ParcelFileDescriptor.MODE_WRITE_ONLY ? OsConstants.O_WRONLY : OsConstants.O_RDONLY;
        if ((flags & ParcelFileDescriptor.MODE_CREATE) != 0) osFlags |= OsConstants.O_CREAT;
        if ((flags & ParcelFileDescriptor.MODE_APPEND) != 0) osFlags |= OsConstants.O_APPEND;
        try (ParcelFileDescriptor parent = target.parent();
             ParcelFileDescriptor fd = open(target.leaf(parent), osFlags | OsConstants.O_NONBLOCK)) {
            regular(Os.fstat(fd.getFileDescriptor()));
            if ((flags & ParcelFileDescriptor.MODE_TRUNCATE) != 0) Os.ftruncate(fd.getFileDescriptor(), 0);
            return fd.dup();
        } catch (IOException | ErrnoException e) {
            FileNotFoundException missing = new FileNotFoundException("Guest file unavailable");
            missing.initCause(e);
            throw missing;
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        Target target = resolve(getContext(), uri);
        if (projection == null) projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        List<String> columns = new ArrayList<>();
        for (String key : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(key) || OpenableColumns.SIZE.equals(key)) columns.add(key);
        }
        MatrixCursor cursor = new MatrixCursor(columns.toArray(new String[0]), 1);
        try (ParcelFileDescriptor parent = target.parent()) {
            StructStat stat = Os.lstat(target.leaf(parent));
            regular(stat);
            MatrixCursor.RowBuilder row = cursor.newRow();
            for (String key : columns) row.add(OpenableColumns.SIZE.equals(key) ? stat.st_size : target.file.getName());
        } catch (IOException | ErrnoException e) {
            // An absent output file has no metadata yet.
        }
        return cursor;
    }

    @Override public String getType(Uri uri) {
        String name = resolve(getContext(), uri).file.getName();
        int dot = name.lastIndexOf('.');
        String mime = dot < 0 ? null : MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(name.substring(dot + 1).toLowerCase(Locale.ROOT));
        return mime == null ? "application/octet-stream" : mime;
    }

    @Override public int delete(Uri uri, String selection, String[] args) {
        Target target = resolve(getContext(), uri);
        try (ParcelFileDescriptor parent = target.parent()) {
            String leaf = target.leaf(parent);
            regular(Os.lstat(leaf));
            java.nio.file.Files.delete(new File(leaf).toPath());
            return 1;
        } catch (IOException | ErrnoException e) { return 0; }
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
}
