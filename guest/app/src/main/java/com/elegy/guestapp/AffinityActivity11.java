package com.elegy.guestapp;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

public class AffinityActivity11 extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Log.i("GuestApp", "GUEST_AFFINITY index=11");
        finish();
    }
}
