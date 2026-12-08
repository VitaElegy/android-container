package com.elegy.extsender;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;
import android.webkit.CookieManager;
import android.webkit.WebView;

/** 双进程目录锁探针：每个进程设置自己的后缀后并发初始化 WebView。 */
public abstract class WvProbeService extends Service {
    private boolean started;

    @Override
    public int onStartCommand(Intent i, int flags, int startId) {
        if (started) return START_NOT_STICKY;
        started = true;
        String suffix = i != null ? i.getStringExtra("suffix") : null;
        String tag = i != null ? i.getStringExtra("case") : null;
        try {
            Thread.sleep(800);
        } catch (InterruptedException ignored) {
        }
        try {
            WebView.setDataDirectorySuffix(suffix);
            WebView wv = new WebView(this);
            CookieManager.getInstance().getCookie("https://probe.local/");
            wv.destroy();
            Log.i("ExtSender", "WV_INIT case=" + tag + " suffix=" + suffix
                    + " pid=" + android.os.Process.myPid() + " ok=true");
        } catch (Throwable t) {
            Log.i("ExtSender", "WV_INIT case=" + tag + " suffix=" + suffix
                    + " pid=" + android.os.Process.myPid() + " ok=false err="
                    + t.getClass().getSimpleName() + ":" + t.getMessage());
        }
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
