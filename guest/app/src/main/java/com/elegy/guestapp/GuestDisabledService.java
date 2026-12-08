package com.elegy.guestapp;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;

/** 禁用组件探针：装载后组件应不可解析，bind 必须失败且无回调。 */
public class GuestDisabledService extends Service {
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
