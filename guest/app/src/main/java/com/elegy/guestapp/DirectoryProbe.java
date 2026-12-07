package com.elegy.guestapp;

import android.content.Context;
import android.os.Environment;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;

/** On-device coverage for ContextImpl and both IO layers, without logging storage paths. */
final class DirectoryProbe {
    private DirectoryProbe() {}

    static void run(Context activity) {
        try {
            check(activity.getApplicationContext());
            check(activity);
            Log.i("GuestApp", "GUEST_DIRECTORY_PROBE ok=true");
        } catch (ProbeFailure e) {
            Log.e("GuestApp", "GUEST_DIRECTORY_PROBE ok=false kind=" + e.getMessage());
        } catch (Exception e) {
            Log.e("GuestApp", "GUEST_DIRECTORY_PROBE ok=false kind=" + e.getClass().getSimpleName());
        }
    }

    private static final class ProbeFailure extends IOException {
        ProbeFailure(String kind) {
            super(kind);
        }
    }

    private static void check(Context context) throws IOException {
        File typed = context.getExternalFilesDir("data");
        checkExternal(typed, context.getExternalFilesDirs("data"), "typed");
        checkExternal(context.getExternalFilesDir(null), context.getExternalFilesDirs(null), "files");
        checkExternal(context.getExternalCacheDir(), context.getExternalCacheDirs(), "cache");
        checkExternal(context.getObbDir(), context.getObbDirs(), "obb");
        File[] media = context.getExternalMediaDirs();
        checkExternal(media.length == 0 ? null : media[0], media, "media");

        File data = context.getDataDir();
        for (File internal : new File[]{context.getFilesDir(), context.getCacheDir(),
                context.getCodeCacheDir(), context.getNoBackupFilesDir(),
                context.getDir("directory_probe", Context.MODE_PRIVATE)}) {
            if (!internal.isDirectory() || !data.equals(internal.getParentFile())) {
                throw new ProbeFailure("internal");
            }
        }
        File probe = new File(typed, "directory_probe_" + System.nanoTime());
        File contents = new File(probe, "roundtrip");
        try {
            if (!probe.mkdir()) throw new ProbeFailure("mkdir");
            try (FileOutputStream out = new FileOutputStream(contents)) {
                out.write(37);
            }
            try (FileInputStream in = new FileInputStream(contents)) {
                if (in.read() != 37 || !contents.isFile()) throw new ProbeFailure("read");
            }
        } finally {
            contents.delete();
            probe.delete();
        }
    }

    private static void checkExternal(File primary, File[] all, String kind) throws IOException {
        if (primary == null || all.length == 0 || !primary.equals(all[0]) || !primary.isDirectory()
                || !primary.canWrite()
                || !Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(primary))) {
            throw new ProbeFailure(kind);
        }
    }
}
