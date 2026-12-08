package com.elegy.guestapp;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Log;

/** 媒体权限三态 + 系统 Photo Picker 可见性 + MediaStore 查询探针。 */
public final class MediaProbe {

    private MediaProbe() {
    }

    private static String state(Context ctx, String perm) {
        int r = ctx.checkSelfPermission(perm);
        if (r == android.content.pm.PackageManager.PERMISSION_GRANTED) return "granted";
        if (r == android.content.pm.PackageManager.PERMISSION_DENIED) return "denied";
        return "other:" + r;
    }

    public static void run(Context ctx, String tag) {
        try {
            String img = state(ctx, Manifest.permission.READ_MEDIA_IMAGES);
            String vis = Build.VERSION.SDK_INT >= 34
                    ? state(ctx, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) : "n/a";
            String picker = "null";
            Intent pick = new Intent(MediaStore.ACTION_PICK_IMAGES);
            pick.setType("image/*");
            ResolveInfo ri = ctx.getPackageManager().resolveActivity(pick, 0);
            if (ri != null && ri.activityInfo != null) {
                picker = ri.activityInfo.packageName + "/" + ri.activityInfo.name;
            }
            int count = -1;
            String queryErr = "none";
            try (Cursor c = ctx.getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    new String[]{MediaStore.Images.Media._ID}, null, null, null)) {
                count = c != null ? c.getCount() : -1;
            } catch (SecurityException e) {
                count = -2;
                queryErr = "security";
            } catch (Throwable t) {
                count = -3;
                queryErr = t.getClass().getSimpleName();
            }
            long readBytes = -1;
            if (count > 0) {
                long id = -1;
                try (Cursor c = ctx.getContentResolver().query(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        new String[]{MediaStore.Images.Media._ID}, null, null, null)) {
                    if (c != null && c.moveToFirst()) id = c.getLong(0);
                }
                if (id >= 0) {
                    android.net.Uri uri = android.content.ContentUris.withAppendedId(
                            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id);
                    try (java.io.InputStream in = ctx.getContentResolver().openInputStream(uri)) {
                        if (in != null) {
                            byte[] buf = new byte[8192];
                            int n, total = 0;
                            while ((n = in.read(buf)) > 0) total += n;
                            readBytes = total;
                        }
                    }
                }
            }
            Log.i("GuestApp", tag + " img=" + img + " vis=" + vis
                    + " picker=" + picker + " query=" + count + " err=" + queryErr
                    + " read=" + readBytes);
        } catch (Throwable t) {
            Log.e("GuestApp", tag + "_FAIL", t);
        }
    }
}
