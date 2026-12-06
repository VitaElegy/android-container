package com.elegy.guestapp;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;

public class GuestProvider extends ContentProvider {

    public static final String AUTHORITY = "com.elegy.guestapp.provider";

    @Override
    public boolean onCreate() {
        Log.i("GuestApp", "GUEST_PROVIDER_ONCREATE authority=" + AUTHORITY
                + " proc=" + android.app.Application.getProcessName());
        try (FileOutputStream fos = new FileOutputStream(
                new File(getContext().getFilesDir(), "guest_provider.txt"))) {
            fos.write(("provider created " + System.currentTimeMillis() + "\n").getBytes());
        } catch (Throwable t) {
            Log.e("GuestApp", "GUEST_PROVIDER_MARKER_FAIL", t);
        }
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle b = new Bundle();
        b.putString("pkg", getContext().getPackageName());
        b.putString("method", method);
        return b;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        android.database.MatrixCursor c =
                new android.database.MatrixCursor(new String[]{"v"});
        c.addRow(new Object[]{"ok"});
        android.util.Log.i("GuestApp", "GUEST_PROVIDER_QUERY " + uri);
        return c;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
