package com.elegy.guestapp;

import static android.Manifest.permission.CAMERA;
import static android.Manifest.permission.READ_EXTERNAL_STORAGE;
import static android.Manifest.permission.WRITE_EXTERNAL_STORAGE;

import android.app.Activity;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;

import java.util.Arrays;

/** Exercise inherited calls without casting the receiver to a framework class. */
public class PermProbeActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (state != null) return;
        String mode = getIntent().getStringExtra("mode");
        checks("before");
        String[] names = "mixed".equals(mode)
                ? new String[]{CAMERA, READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE}
                : "write".equals(mode) ? new String[]{WRITE_EXTERNAL_STORAGE}
                : new String[]{READ_EXTERNAL_STORAGE, WRITE_EXTERNAL_STORAGE};
        requestPermissions(names, 42);
    }

    private void checks(String phase) {
        PackageManager pm = getPackageManager();
        String pkg = getPackageName();
        Log.i("GuestApp", "GUEST_PERM " + phase
                + " pmcheck_read=" + pm.checkPermission(READ_EXTERNAL_STORAGE, pkg)
                + " pmcheck_write=" + pm.checkPermission(WRITE_EXTERNAL_STORAGE, pkg)
                + " self_read=" + checkSelfPermission(READ_EXTERNAL_STORAGE)
                + " self_write=" + checkSelfPermission(WRITE_EXTERNAL_STORAGE)
                + " uid_read=" + checkPermission(READ_EXTERNAL_STORAGE, Process.myPid(), Process.myUid())
                + " rationale_read=" + shouldShowRequestPermissionRationale(READ_EXTERNAL_STORAGE)
                + " rationale_write=" + shouldShowRequestPermissionRationale(WRITE_EXTERNAL_STORAGE));
        try {
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS);
            if (pi.requestedPermissions == null || pi.requestedPermissionsFlags == null) return;
            for (int i = 0; i < pi.requestedPermissions.length && i < pi.requestedPermissionsFlags.length; i++) {
                String name = pi.requestedPermissions[i];
                if (READ_EXTERNAL_STORAGE.equals(name) || WRITE_EXTERNAL_STORAGE.equals(name)) {
                    Log.i("GuestApp", "GUEST_PERM " + name + " flags=" + pi.requestedPermissionsFlags[i]);
                }
            }
        } catch (PackageManager.NameNotFoundException e) {
            Log.e("GuestApp", "GUEST_PERM_CHECK_FAIL", e);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] names, int[] grants) {
        super.onRequestPermissionsResult(code, names, grants);
        if (code != 42) return;
        Log.i("GuestApp", "GUEST_PERM_RESULT code=" + code + " names=" + Arrays.toString(names)
                + " results=" + Arrays.toString(grants));
        checks("after");
        MediaStoreProbe.run(getApplicationContext());
        finish();
    }
}
