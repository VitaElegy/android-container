package com.elegy.guestapp;

import android.app.Application;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;

public class GuestApp extends Application {

    public static final String TAG = "GuestApp";

    @Override
    public void onCreate() {
        super.onCreate();
        String proc = Application.getProcessName();
        Log.i(TAG, "GUEST_APP_ONCREATE pkg=" + getPackageName()
                + " proc=" + proc + " pid=" + android.os.Process.myPid()
                + " cl=" + getClassLoader());
        try {
            android.content.pm.PackageInfo pi = getPackageManager()
                    .getPackageInfo(getPackageName(), 0);
            Log.i(TAG, "GUEST_APP_PM pkg=" + getPackageName() + " ok=true ver="
                    + pi.versionName);
        } catch (Throwable t) {
            Log.e(TAG, "GUEST_APP_PM pkg=" + getPackageName() + " ok=false", t);
        }
        try (FileOutputStream fos = new FileOutputStream(
                new File(getFilesDir(), "guest_oncreate.txt"))) {
            fos.write((getPackageName() + " " + proc + " "
                    + System.currentTimeMillis() + "\n").getBytes());
        } catch (Throwable t) {
            Log.e(TAG, "GUEST_APP_MARKER_FAIL", t);
        }
    }
}
