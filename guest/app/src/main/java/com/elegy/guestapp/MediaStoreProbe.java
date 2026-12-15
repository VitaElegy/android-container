package com.elegy.guestapp;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.MessageDigest;

/** targetSdk=31 客体：相册读取、MediaStore 写入（含 legacy _data）、公共目录写入。 */
public final class MediaStoreProbe {
    private static final String TAG = "GuestApp";
    private static final Uri IMAGES = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;

    private MediaStoreProbe() {
    }

    private static String sha256(byte[] b) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder sb = new StringBuilder();
        for (byte x : md.digest(b)) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    private static byte[] read(Uri uri, ContentResolver r) throws Exception {
        try (InputStream in = r.openInputStream(uri)) {
            if (in == null) return null;
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static byte[] payload() {
        byte[] p = new byte[4096];
        for (int i = 0; i < p.length; i++) p[i] = (byte) ((i * 31 + 7) & 0xff);
        return p;
    }

    private static Uri findByDisplay(ContentResolver r, String name) {
        try (Cursor c = r.query(IMAGES, new String[]{MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.RELATIVE_PATH},
                MediaStore.Images.Media.DISPLAY_NAME + "=?", new String[]{name}, null)) {
            if (c != null && c.moveToFirst()) {
                Log.i(TAG, "GUEST_MEDIASTORE found name=" + c.getString(1)
                        + " rel=" + c.getString(2));
                return ContentUris.withAppendedId(IMAGES, c.getLong(0));
            }
        }
        return null;
    }

    public static void run(Context ctx) {
        new Thread(() -> {
            try {
                ContentResolver r = ctx.getContentResolver();
                int count = 0;
                String lastName = null;
                Uri first = null;
                try (Cursor c = r.query(IMAGES, new String[]{MediaStore.Images.Media._ID,
                        MediaStore.Images.Media.DISPLAY_NAME}, null, null,
                        MediaStore.Images.Media._ID + " DESC")) {
                    if (c != null) {
                        count = c.getCount();
                        if (c.moveToFirst()) {
                            lastName = c.getString(1);
                            first = ContentUris.withAppendedId(IMAGES, c.getLong(0));
                        }
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "GUEST_MEDIASTORE query_fail", t);
                }
                Log.i(TAG, "GUEST_MEDIASTORE query count=" + count + " last=" + lastName);
                if (first != null) {
                    try {
                        byte[] data = read(first, r);
                        Log.i(TAG, "GUEST_MEDIASTORE read_first bytes="
                                + (data == null ? -1 : data.length));
                    } catch (Throwable t) {
                        Log.e(TAG, "GUEST_MEDIASTORE read_first_fail", t);
                    }
                }

                long ts = System.currentTimeMillis();
                byte[] data = payload();
                String digest = sha256(data);

                String normalName = "container_probe_" + ts + ".jpg";
                ContentValues v = new ContentValues();
                v.put(MediaStore.Images.Media.DISPLAY_NAME, normalName);
                v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                v.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ContainerProbe");
                try {
                    Uri u = r.insert(IMAGES, v);
                    if (u == null) {
                        Log.i(TAG, "GUEST_MEDIASTORE insert_normal null");
                    } else {
                        try (OutputStream os = r.openOutputStream(u)) {
                            os.write(data);
                        }
                        Uri back = findByDisplay(r, normalName);
                        byte[] got = back == null ? null : read(back, r);
                        Log.i(TAG, "GUEST_MEDIASTORE insert_normal uri=" + u
                                + " back=" + (back != null)
                                + " same=" + (got != null && digest.equals(sha256(got))));
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "GUEST_MEDIASTORE insert_normal_fail", t);
                }

                String legacyName = "legacy_" + ts + ".jpg";
                String legacyPath = "/storage/emulated/0/Pictures/ContainerProbe/" + legacyName;
                ContentValues lv = new ContentValues();
                lv.put("_data", legacyPath);
                lv.put(MediaStore.Images.Media.DISPLAY_NAME, legacyName);
                lv.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                try {
                    Uri u = r.insert(IMAGES, lv);
                    if (u == null) {
                        Log.i(TAG, "GUEST_MEDIASTORE insert_legacy null");
                    } else {
                        try (OutputStream os = r.openOutputStream(u)) {
                            os.write(data);
                        }
                        Uri back = findByDisplay(r, legacyName);
                        byte[] got = back == null ? null : read(back, r);
                        Log.i(TAG, "GUEST_MEDIASTORE insert_legacy uri=" + u
                                + " back=" + (back != null)
                                + " same=" + (got != null && digest.equals(sha256(got))));
                    }
                } catch (Throwable t) {
                    Log.e(TAG, "GUEST_MEDIASTORE insert_legacy_fail", t);
                }

                String fsName = "fs_" + ts + ".jpg";
                File f = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_PICTURES), "ContainerProbe/" + fsName);
                try {
                    if (!f.getParentFile().exists()) f.getParentFile().mkdirs();
                    try (FileOutputStream fos = new FileOutputStream(f)) {
                        fos.write(data);
                    }
                    MediaScannerConnection.scanFile(ctx, new String[]{f.getAbsolutePath()},
                            new String[]{"image/jpeg"},
                            (path, uri) -> Log.i(TAG, "GUEST_MEDIASTORE scan path=" + path
                                    + " uri=" + uri));
                    Log.i(TAG, "GUEST_MEDIASTORE fs_write ok path=" + f.getAbsolutePath());
                } catch (Throwable t) {
                    Log.e(TAG, "GUEST_MEDIASTORE fs_write_fail", t);
                }
            } catch (Throwable t) {
                Log.e(TAG, "GUEST_MEDIASTORE_FAIL", t);
            }
        }).start();
    }
}
