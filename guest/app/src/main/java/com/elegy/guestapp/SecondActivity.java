package com.elegy.guestapp;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;

public class SecondActivity extends Activity {
    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        Log.i("GuestApp", "GUEST_SECOND_ONNEWINTENT action="
                + (intent != null ? intent.getAction() : null)
                + " component=" + (intent != null ? intent.getComponent() : null));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        int docFlags = getIntent() != null ? getIntent().getFlags() : 0;
        Log.i("GuestApp", "GUEST_DOC flags=" + docFlags
                + " newDocument=" + ((docFlags & android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0)
                + " multiTask=" + ((docFlags & android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK) != 0));
        Log.i("GuestApp", "GUEST_SECOND_ONCREATE pkg=" + getPackageName()
                + " action=" + (getIntent() != null ? getIntent().getAction() : null)
                + " clip=" + (getIntent() != null && getIntent().getClipData() != null
                ? getIntent().getClipData().getItemCount() : -1));
        if (getIntent() != null && "com.elegy.guestapp.ACTION_IMPLICIT"
                .equals(getIntent().getAction())) {
            Log.i("GuestApp", "GUEST_IMPLICIT_ONCREATE action="
                    + getIntent().getAction());
        }
        TextView tv = new TextView(this);
        tv.setText("second:" + getPackageName());
        setContentView(tv);
    }
}
