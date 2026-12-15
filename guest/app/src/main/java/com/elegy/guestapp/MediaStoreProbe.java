package com.elegy.guestapp;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.MediaStore.MediaColumns;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/** Opt-in scoped storage probe. Leaves uniquely named images for gallery inspection. */
public final class MediaStoreProbe {
    private static final String TAG = "GuestApp";
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;

    private MediaStoreProbe() {}

    public static void run(Context ctx) {
        new Thread(() -> {
            ContentResolver resolver = ctx.getContentResolver();
            readFirst(resolver);
            long ts = System.currentTimeMillis();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            Bitmap image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888);
            image.eraseColor(0xff3399ee);
            if (!image.compress(Bitmap.CompressFormat.JPEG, 90, bytes)) {
                Log.e(TAG, "GUEST_MEDIASTORE jpeg_fail");
                return;
            }
            byte[] data = bytes.toByteArray();
            // Create fresh directories before any ContentResolver insert can create them for us.
            direct(ctx, new File(Environment.getExternalStoragePublicDirectory(
                    Environment.DIRECTORY_PICTURES), "ContainerProbe/fs_" + ts + ".jpg"), data);
            direct(ctx, new File("/sdcard/DCIM/ContainerProbe/dcim_" + ts + ".jpg"), data);
            insert(resolver, "normal_" + ts + ".jpg", data, false);
            insert(resolver, "legacy_" + ts + ".jpg", data, true);
        }, "media-probe").start();
    }

    private static void readFirst(ContentResolver resolver) {
        try (Cursor c = resolver.query(IMAGES, new String[]{MediaColumns._ID}, null, null,
                MediaColumns._ID + " DESC")) {
            if (c == null) throw new IOException("null cursor");
            Log.i(TAG, "GUEST_MEDIASTORE query count=" + c.getCount());
            if (!c.moveToFirst()) return;
            Uri uri = ContentUris.withAppendedId(IMAGES, c.getLong(0));
            try (InputStream in = resolver.openInputStream(uri)) {
                Log.i(TAG, "GUEST_MEDIASTORE read_first bytes=" + (in == null ? -1 : in.read(new byte[8192])));
            }
        } catch (Exception e) {
            Log.e(TAG, "GUEST_MEDIASTORE read_first_fail", e);
        }
    }

    private static void direct(Context ctx, File file, byte[] data) {
        try {
            File parent = file.getParentFile();
            if (parent == null || (!parent.mkdirs() && !parent.isDirectory())) {
                throw new IOException("mkdir failed for " + parent);
            }
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(data);
            }
            Log.i(TAG, "GUEST_MEDIASTORE fs_write ok path=" + file);
            MediaScannerConnection.scanFile(ctx, new String[]{file.getAbsolutePath()},
                    new String[]{"image/jpeg"}, (path, uri) ->
                            verify(ctx.getContentResolver(), uri, file.getName(), data, "scan"));
        } catch (Exception e) {
            Log.e(TAG, "GUEST_MEDIASTORE fs_write_fail path=" + file, e);
        }
    }

    private static void insert(ContentResolver resolver, String name, byte[] data, boolean legacy) {
        String label = legacy ? "insert_legacy" : "insert_normal";
        Uri row = null;
        try {
            ContentValues values = new ContentValues();
            values.put(MediaColumns.MIME_TYPE, "image/jpeg");
            values.put(MediaColumns.IS_PENDING, 1);
            if (legacy) {
                values.put(MediaColumns.DATA, "/storage/emulated/0/Pictures/ContainerProbe/" + name);
            } else {
                values.put(MediaColumns.DISPLAY_NAME, name);
                values.put(MediaColumns.RELATIVE_PATH, "Pictures/ContainerProbe/");
            }
            row = resolver.insert(IMAGES, values);
            if (row == null) throw new IOException("null insert");
            try (Cursor c = resolver.query(row, new String[]{MediaColumns.DISPLAY_NAME,
                    MediaColumns.RELATIVE_PATH, MediaColumns.IS_PENDING}, null, null, null)) {
                if (c == null || !c.moveToFirst() || !name.equals(c.getString(0))
                        || !"Pictures/ContainerProbe/".equals(c.getString(1)) || c.getInt(2) != 1) {
                    throw new IOException("incorrect pending metadata");
                }
            }
            try (OutputStream out = resolver.openOutputStream(row)) {
                if (out == null) throw new IOException("null stream");
                out.write(data);
            }
            ContentValues publish = new ContentValues();
            publish.put(MediaColumns.IS_PENDING, 0);
            if (legacy) {
                name = "updated_" + name;
                publish.put(MediaColumns.DATA, "/storage/self/primary/DCIM/ContainerProbe/" + name);
            }
            if (resolver.update(row, publish, null, null) != 1) throw new IOException("publish failed");
            verify(resolver, row, name, data, label);
        } catch (Exception e) {
            Log.e(TAG, "GUEST_MEDIASTORE " + label + "_fail", e);
            if (row != null) {
                try { resolver.delete(row, null, null); }
                catch (RuntimeException cleanup) { Log.w(TAG, "probe cleanup failed", cleanup); }
            }
        }
    }

    private static void verify(ContentResolver resolver, Uri uri, String name, byte[] expected, String label) {
        try {
            if (uri == null) throw new IOException("null URI");
            try (Cursor c = resolver.query(uri, new String[]{MediaColumns.DISPLAY_NAME,
                    MediaColumns.RELATIVE_PATH, MediaColumns.IS_PENDING}, null, null, null);
                 InputStream in = resolver.openInputStream(uri)) {
                if (c == null || !c.moveToFirst() || in == null) throw new IOException("missing row");
                byte[] got = new byte[expected.length];
                new java.io.DataInputStream(in).readFully(got);
                String directory = name.startsWith("dcim_") || name.startsWith("updated_")
                        ? "DCIM/ContainerProbe/" : "Pictures/ContainerProbe/";
                boolean same = Arrays.equals(expected, got) && in.read() == -1
                        && name.equals(c.getString(0)) && directory.equals(c.getString(1)) && c.getInt(2) == 0;
                Log.i(TAG, "GUEST_MEDIASTORE " + label + " uri=" + uri + " name=" + c.getString(0)
                        + " rel=" + c.getString(1) + " same=" + same);
            }
        } catch (Exception e) {
            Log.e(TAG, "GUEST_MEDIASTORE " + label + "_verify_fail " + name, e);
        }
    }
}
