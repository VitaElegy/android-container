package com.elegy.container.ui;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;

import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;

/**
 * 外部 DeepLink 的唯一宿主入口（白名单静态 filter），冷装载后把原始 URI
 * 与调用方透传给客体的目标页面。
 */
public class LinkEntryActivity extends Activity {

    private static final String TAG = "Container";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        Uri data = intent != null ? intent.getData() : null;
        String host = data != null ? data.getHost() : null;
        String caller = getLaunchedFromPackage();
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())
                || data == null || !"elegy".equals(data.getScheme())) {
            Log.w(TAG, "LINK_ENTRY_REJECT action=" + (intent != null ? intent.getAction() : null)
                    + " uri=" + data);
            finish();
            return;
        }
        try {
            Route route = resolve(host);
            if (route == null) throw new IllegalStateException("no route for host " + host);
            File apk = new File(getFilesDir(), route.apkName);
            if (!apk.canRead()) throw new IllegalStateException("apk missing: " + apk);
            String digest = sha256(apk);
            // 复用 StagingValidator 的单一只读 FD 契约：摘要、dev/ino/size、pfd 同源。
            com.elegy.container.debug.StagingValidator.Snapshot snap =
                    com.elegy.container.debug.StagingValidator.validateSnapshot(
                            this, apk.getAbsolutePath(), digest);
            if (snap == null) throw new IllegalStateException("staging rejected: " + apk);
            Bundle load = new Bundle();
            load.putString("apk", snap.path);
            load.putString("pkg", route.pkg);
            load.putString("expect_apk_digest", snap.sha256);
            load.putLong("expect_apk_dev", snap.dev);
            load.putLong("expect_apk_ino", snap.ino);
            load.putLong("expect_apk_size", snap.size);
            Bundle loaded;
            try {
                load.putParcelable("apk_pfd", snap.pfd);
                loaded = HostControl.call(this, RegistryProvider.M_LOAD_GUEST_IN_SLOT, load);
            } finally {
                snap.close();
            }
            boolean okLoad = loaded != null && loaded.getBoolean("ok");
            if (!okLoad) throw new IllegalStateException("load failed: "
                    + (loaded != null ? loaded.getString("error") : "null"));
            Bundle launch = new Bundle();
            launch.putString("pkg", route.pkg);
            launch.putString("target_class", route.targetClass);
            launch.putString("link_uri", data.toString());
            if (caller != null) launch.putString("caller_pkg", caller);
            Bundle launched = HostControl.call(this, RegistryProvider.M_LAUNCH_GUEST_IN_SLOT, launch);
            boolean okLaunch = launched != null && launched.getBoolean("ok");
            Log.i(TAG, "LINK_ENTRY host=" + host + " pkg=" + route.pkg
                    + " caller=" + caller + " load=" + okLoad + " launch=" + okLaunch
                    + " uri=" + data);
            if (!okLaunch) throw new IllegalStateException("launch failed: "
                    + (launched != null ? launched.getString("error") : "null"));
        } catch (Throwable t) {
            Log.e(TAG, "LINK_ENTRY_FAIL uri=" + data + " caller=" + caller, t);
        } finally {
            finish();
        }
    }

    private static final class Route {
        final String pkg;
        final String apkName;
        final String targetClass;

        Route(String pkg, String apkName, String targetClass) {
            this.pkg = pkg;
            this.apkName = apkName;
            this.targetClass = targetClass;
        }
    }

    private Route resolve(String host) throws Exception {
        if (host == null) return null;
        try (java.io.InputStream in = getAssets().open("link-routes.txt");
             java.io.BufferedReader r = new java.io.BufferedReader(
                     new java.io.InputStreamReader(in, "UTF-8"))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] f = line.split("\\|");
                if (f.length == 4 && f[0].equals(host)) return new Route(f[1], f[2], f[3]);
            }
        }
        return null;
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[128 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
