package com.elegy.guestapp;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

/** 独立 :dispatch 进程，供乐观派发失败门禁使用（此前从未被启动）。 */
public class GuestDispatchService extends Service {
    @Override
    public IBinder onBind(Intent intent) {
        Log.i("GuestApp", "GUEST_DISPATCH_ONBIND pid=" + android.os.Process.myPid());
        return new android.os.Binder();
    }
}
