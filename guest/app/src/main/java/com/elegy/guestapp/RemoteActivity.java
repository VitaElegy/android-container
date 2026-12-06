package com.elegy.guestapp;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

public class RemoteActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.i("GuestApp", "GUEST_REMOTE_EXTRA value="
                + (getIntent() != null ? getIntent().getStringExtra("remote_extra") : null)
                + " cat=" + (getIntent() != null && getIntent().getCategories() != null
                && getIntent().getCategories().contains("com.elegy.guestapp.REMOTE_CAT")));
        Log.i("GuestApp", "GUEST_REMOTE_ONCREATE pkg=" + getPackageName()
                + " proc=" + android.app.Application.getProcessName());
        try {
            Class<?> split = Class.forName("com.elegy.guestapp.SplitOnly", true,
                    getClassLoader());
            Log.i("GuestApp", "GUEST_REMOTE_SPLIT value="
                    + split.getMethod("value").invoke(null));
        } catch (Throwable t) {
            android.util.Log.e("GuestApp", "GUEST_REMOTE_SPLIT_FAIL", t);
        }
    }
}
