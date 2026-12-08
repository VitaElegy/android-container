package com.elegy.guestapp;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/** PendingIntent 语义探针的目标页：记录 mode/v/x extras。 */
public class PiTargetActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent i = getIntent();
        Log.i("GuestApp", "GUEST_PI_TARGET mode="
                + (i != null ? i.getStringExtra("mode") : null)
                + " v=" + (i != null ? i.getStringExtra("v") : null)
                + " x=" + (i != null ? i.getStringExtra("x") : null)
                + " data=" + (i != null ? i.getDataString() : null));
        finish();
    }
}
