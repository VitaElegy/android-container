package com.elegy.guestapp;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class GuestReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("GuestApp", "GUEST_RECEIVER_ONRECEIVE " + intent);
    }
}
