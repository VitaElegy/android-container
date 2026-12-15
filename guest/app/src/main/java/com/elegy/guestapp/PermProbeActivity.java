package com.elegy.guestapp;

import android.app.Activity;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;

/** targetSdk=31 客体：请求旧存储权限并核对回传的权限名/结果。 */
public class PermProbeActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        new Thread(() -> {
            try {
                Thread.sleep(300);
                PackageManager pm = getPackageManager();
                Log.i("GuestApp", "GUEST_PKG name=" + getPackageName()
                        + " app=" + getApplicationInfo().packageName);
                String p3 = "n/a";
                try {
                    java.lang.reflect.Method m3 = PackageManager.class.getDeclaredMethod(
                            "checkPermission", String.class, String.class, int.class);
                    m3.setAccessible(true);
                    p3 = String.valueOf(m3.invoke(pm,
                            android.Manifest.permission.READ_EXTERNAL_STORAGE,
                            getPackageName(), 0));
                } catch (Throwable t) {
                    p3 = "ex:" + t;
                }
                Log.i("GuestApp", "GUEST_PERM pm3_read=" + p3
                        + " pmcheck_read="
                        + pm.checkPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE,
                        getPackageName())
                        + " pmcheck_write="
                        + pm.checkPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
                        getPackageName())
                        + " self_ctx=" + ((android.content.Context) this).checkSelfPermission(
                        android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        + " self_read=" + checkSelfPermission(
                        android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        + " self_write=" + checkSelfPermission(
                        android.Manifest.permission.WRITE_EXTERNAL_STORAGE));
                PackageInfo pi = pm.getPackageInfo(getPackageName(),
                        PackageManager.GET_PERMISSIONS);
                java.util.Map<String, Integer> flags = new java.util.HashMap<>();
                if (pi.requestedPermissions != null && pi.requestedPermissionsFlags != null) {
                    for (int i = 0; i < pi.requestedPermissions.length; i++) {
                        flags.put(pi.requestedPermissions[i], pi.requestedPermissionsFlags[i]);
                    }
                }
                Log.i("GuestApp", "GUEST_PERM flags_read="
                        + flags.get(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                        + " flags_write="
                        + flags.get(android.Manifest.permission.WRITE_EXTERNAL_STORAGE));
            } catch (Throwable t) {
                Log.e("GuestApp", "GUEST_PERM_CHECK_FAIL", t);
            }
        }).start();
        ((Activity) this).requestPermissions(new String[]{
                android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE}, 42);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        Log.i("GuestApp", "GUEST_PERM_RESULT code=" + requestCode
                + " names=" + java.util.Arrays.toString(permissions)
                + " results=" + java.util.Arrays.toString(grantResults));
        finish();
    }
}
