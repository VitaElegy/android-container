package com.elegy.guestapp;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** 独立进程（:web）里初始化 WebView，验证每个进程各自设置数据目录后缀。 */
public class GuestWebService extends Service {

    @Override
    public void onCreate() {
        super.onCreate();
        WebViewProbe.run(this, "GUEST_WEBVIEW_REMOTE");
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
