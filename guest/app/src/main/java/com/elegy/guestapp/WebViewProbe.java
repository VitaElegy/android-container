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

    /** 同进程并发初始化 + 二次设置后缀的负对照。 */
    public static void concurrent(Context ctx, String tag, int threads) {
        final java.util.concurrent.atomic.AtomicInteger ok = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger bad = new java.util.concurrent.atomic.AtomicInteger();
        Thread[] workers = new Thread[threads];
        for (int i = 0; i < threads; i++) {
            workers[i] = new Thread(() -> {
                try {
                    CookieManager cm = CookieManager.getInstance();
                    cm.getCookie(URL);
                    ok.incrementAndGet();
                } catch (Throwable t) {
                    bad.incrementAndGet();
                    Log.w("GuestApp", tag + "_CONCURRENCY_FAIL", t);
                }
            });
            workers[i].start();
        }
        for (Thread t : workers) {
            try {
                t.join(5000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        Log.i("GuestApp", tag + "_CONCURRENCY done=" + ok.get() + " fail=" + bad.get());
        try {
            WebView.setDataDirectorySuffix("dup-probe");
            Log.i("GuestApp", tag + "_SUFFIX_LOCK ok=false");
        } catch (IllegalStateException e) {
            Log.i("GuestApp", tag + "_SUFFIX_LOCK ok=true");
        } catch (Throwable t) {
            Log.i("GuestApp", tag + "_SUFFIX_LOCK ok=false err=" + t.getClass().getSimpleName());
        }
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
