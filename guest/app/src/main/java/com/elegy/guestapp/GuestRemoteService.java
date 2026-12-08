package com.elegy.guestapp;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/** 跨进程服务：用于验证"已建立连接后进程死亡"必须回调 onServiceDisconnected。 */
public class GuestRemoteService extends Service {

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i("GuestApp", "GUEST_REMOTE_SVC_ONCREATE pid=" + android.os.Process.myPid());
    }

    @Override
    public IBinder onBind(Intent intent) {
        Log.i("GuestApp", "GUEST_REMOTE_SVC_ONBIND pid=" + android.os.Process.myPid());
        return new android.os.Binder();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.i("GuestApp", "GUEST_REMOTE_SVC_UNBIND");
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        Log.i("GuestApp", "GUEST_REMOTE_SVC_ONDESTROY");
        super.onDestroy();
    }
}
