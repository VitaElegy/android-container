package com.elegy.extsender;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileNotFoundException;

/** Private provider. Its generated fixture can be read only with a platform URI grant. */
public final class GrantProbeProvider extends ContentProvider {
    static final String AUTHORITY = "com.elegy.extsender.grantprobe";

    static boolean valid(String run) {
        return run != null && run.matches("l1l5[0-9a-f]{12}");
    }

    static Uri uri(String run) {
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(run).build();
    }

    static File file(android.content.Context context, String run) {
        return new File(context.getCacheDir(), run + ".png");
    }

    @Override public boolean onCreate() { return true; }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        String run = uri.getLastPathSegment();
        if (!"r".equals(mode) || uri.getPathSegments().size() != 1 || !valid(run)) {
            throw new FileNotFoundException("not a probe fixture");
        }
        return ParcelFileDescriptor.open(file(getContext(), run), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) { return "image/png"; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
}
