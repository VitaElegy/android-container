package com.elegy.guestapp;

import android.content.Context;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;

/** WebView 多进程探针：记录 Cookie 前后值与当前 profile 目录。 */
public final class WebViewProbe {

    private static final String URL = "https://probe.local/";

    private WebViewProbe() {
    }

    public static void run(Context ctx, String tag) {
        try {
            WebView wv = new WebView(ctx);
            Log.i("GuestApp", tag + "_INIT pid=" + android.os.Process.myPid());
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            String before = cm.getCookie(URL);
            cm.setCookie(URL, "who=" + ctx.getPackageName());
            cm.flush();
            String after = cm.getCookie(URL);
            Log.i("GuestApp", tag + " cookie_before=" + before + " cookie_after=" + after);
            Log.i("GuestApp", tag + " profile_dir=" + wv.getContext().getDataDir()
                    + " pid=" + android.os.Process.myPid());
            wv.destroy();
        } catch (Throwable t) {
            Log.e("GuestApp", tag + "_FAIL", t);
        }
    }
}
