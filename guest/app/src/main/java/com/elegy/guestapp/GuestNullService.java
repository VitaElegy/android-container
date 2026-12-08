package com.elegy.guestapp;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/** onBind 返回 null，用于验证框架的 onNullBinding 回调路径。 */
public class GuestNullService extends Service {

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i("GuestApp", "GUEST_NULLSVC_ONCREATE");
    }

    @Override
    public IBinder onBind(Intent intent) {
        Log.i("GuestApp", "GUEST_NULLSVC_ONBIND");
        return null;
    }
}
