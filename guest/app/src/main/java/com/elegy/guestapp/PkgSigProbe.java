package com.elegy.guestapp;

import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.SigningInfo;
import android.util.Log;

import java.security.MessageDigest;

/** L5：客体读自己的 signingInfo，输出证书 SHA-256 供与 APK 文件对照。 */
public final class PkgSigProbe {
    public static void run(android.content.Context ctx) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo pi = pm.getPackageInfo(ctx.getPackageName(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo si = pi.signingInfo;
            byte[] cert = null;
            if (si != null) {
                if (si.hasMultipleSigners()) cert = si.getApkContentsSigners()[0].toByteArray();
                else cert = si.getSigningCertificateHistory()[0].toByteArray();
            }
            String digest = "none";
            if (cert != null) {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                StringBuilder sb = new StringBuilder();
                for (byte b : md.digest(cert)) sb.append(String.format("%02x", b));
                digest = sb.toString();
            }
            Log.i("GuestApp", "GUEST_SIG multi=" + (si != null && si.hasMultipleSigners())
                    + " sha256=" + digest);
        } catch (Throwable t) {
            Log.e("GuestApp", "GUEST_SIG_FAIL", t);
        }
    }
}
