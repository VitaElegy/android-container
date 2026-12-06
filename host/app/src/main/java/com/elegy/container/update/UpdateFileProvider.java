package com.elegy.container.update;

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
import android.system.StructStat;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;

public final class UpdateFileProvider extends ContentProvider {
    static final String MIME = "application/vnd.android.package-archive";

    @Override public boolean onCreate() { return true; }

    static File directory(Context context) throws IOException {
        File root = new File(context.getCacheDir().getCanonicalFile(), "updates");
        if (!root.equals(root.getCanonicalFile())) throw new IOException("更新目录无效");
        return root;
    }

    static Uri uriFor(Context context, File apk) throws IOException {
        File file = new File(directory(context), apk.getName());
        if (!file.equals(apk.getCanonicalFile())) throw new IOException("安装文件路径无效");
        try {
            return new Uri.Builder().scheme("content").authority(context.getPackageName() + ".update.fileprovider")
                    .appendPath(revision(Os.stat(file.getPath()))).appendPath(file.getName()).build();
        } catch (ErrnoException e) {
            throw missing(e);
        }
    }

    // A grant is for one published file. A subsequent download of the same version uses
    // atomic rename and a different inode, so an earlier installer cannot open the replacement.
    private static String revision(StructStat stat) {
        return stat.st_dev + "-" + stat.st_ino + "-" + stat.st_ctime + "-" + stat.st_size;
    }

    static File resolve(Context context, Uri uri) throws FileNotFoundException {
        String path = uri.getEncodedPath();
        // Accept only literal generated components, including in the encoded representation.
        if (!"content".equals(uri.getScheme())
                || !(context.getPackageName() + ".update.fileprovider").equals(uri.getEncodedAuthority())
                || uri.getEncodedQuery() != null || uri.getEncodedFragment() != null
                || path == null || !path.matches("/[0-9]+-[0-9]+-[0-9]+-[0-9]+/update-[0-9]+\\.apk")) {
            throw new FileNotFoundException("无效的更新 URI");
        }
        try {
            File file = new File(directory(context), uri.getLastPathSegment());
            if (file.equals(file.getCanonicalFile())
                    && Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)
                    && uri.getPathSegments().get(0).equals(revision(Os.stat(file.getPath())))) return file;
        } catch (IOException | ErrnoException e) {
            throw missing(e);
        }
        throw new FileNotFoundException("安装文件不可用");
    }

    private static FileNotFoundException missing(Exception cause) {
        FileNotFoundException error = new FileNotFoundException("安装文件不可用");
        error.initCause(cause);
        return error;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("仅允许只读访问");
        File file = resolve(getContext(), uri);
        ParcelFileDescriptor fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
        try {
            // Validate the opened inode as well, in case the path changed between resolve and open.
            if (!Os.readlink("/proc/self/fd/" + fd.getFd()).equals(file.getPath())
                    || !uri.getPathSegments().get(0).equals(revision(Os.fstat(fd.getFileDescriptor())))) {
                throw new IOException("安装文件已移动");
            }
            return fd;
        } catch (IOException | ErrnoException e) {
            try { fd.close(); } catch (IOException ignored) {}
            throw missing(e);
        }
    }

    @Override public String getType(Uri uri) {
        try {
            resolve(getContext(), uri);
            return MIME;
        } catch (FileNotFoundException e) {
            throw new IllegalArgumentException(e);
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        File file;
        try {
            file = resolve(getContext(), uri);
        } catch (FileNotFoundException e) {
            throw new IllegalArgumentException(e);
        }
        if (projection == null) projection = new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE};
        List<String> names = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (String column : projection) {
            if (OpenableColumns.DISPLAY_NAME.equals(column)) values.add(file.getName());
            else if (OpenableColumns.SIZE.equals(column)) values.add(file.length());
            else continue;
            names.add(column);
        }
        MatrixCursor cursor = new MatrixCursor(names.toArray(new String[0]), 1);
        cursor.addRow(values);
        return cursor;
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String where, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String where, String[] args) { throw new UnsupportedOperationException(); }
}
