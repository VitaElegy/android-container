package com.elegy.guestapp;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

public class DocActivity extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        int f = getIntent() != null ? getIntent().getFlags() : 0;
        Log.i("GuestApp", "GUEST_DOC_ALWAYS newDocument="
                + ((f & android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0));
        finish();
    }
}
