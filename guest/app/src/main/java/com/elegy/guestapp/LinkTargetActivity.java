package com.elegy.guestapp;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/** 外部 DeepLink 目标页：记录原始 URI 与容器透传的调用方。 */
public class LinkTargetActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent i = getIntent();
        Log.i("GuestApp", "GUEST_LINK uri=" + (i != null ? i.getDataString() : null)
                + " caller=" + (i != null ? i.getStringExtra("_c_link_caller") : null)
                + " action=" + (i != null ? i.getAction() : null));
        new android.os.Handler(getMainLooper()).postDelayed(this::finish, 600);
    }
}
