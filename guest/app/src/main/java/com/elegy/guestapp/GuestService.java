package com.elegy.guestapp;

import android.app.Service;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

public class GuestService extends Service {

    private static int sCreates;

    @Override
    public void onCreate() {
        super.onCreate();
        sCreates++;
        Log.i("GuestApp", "GUEST_SERVICE_ONCREATE pkg=" + getPackageName()
                + " seq=" + sCreates + " app=" + (getApplication() != null));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.i("GuestApp", "GUEST_SERVICE_START intent=" + intent
                + " extra=" + (intent != null ? intent.getStringExtra("svc_extra") : null));
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        Log.i("GuestApp", "GUEST_SERVICE_ONBIND extra="
                + (intent != null ? intent.getStringExtra("svc_extra") : null));
        return new android.os.Binder();
    }

    @Override
    public boolean onUnbind(Intent intent) {
        Log.i("GuestApp", "GUEST_SERVICE_UNBIND");
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        Log.i("GuestApp", "GUEST_SERVICE_ONDESTROY");
        super.onDestroy();
    }
}
