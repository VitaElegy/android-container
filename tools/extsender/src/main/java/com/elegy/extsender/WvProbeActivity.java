package com.elegy.extsender;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/** 触发两个独立进程同时初始化 WebView：same=同后缀（负例），diff=异后缀（正例）。 */
public class WvProbeActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String mode = getIntent() != null ? getIntent().getStringExtra("mode") : "diff";
        String a = "diff".equals(mode) ? "probe-a" : "probe-same";
        String b = "diff".equals(mode) ? "probe-b" : "probe-same";
        startService(new Intent(this, WvServiceA.class).putExtra("suffix", a)
                .putExtra("case", mode + "-A"));
        startService(new Intent(this, WvServiceB.class).putExtra("suffix", b)
                .putExtra("case", mode + "-B"));
        Log.i("ExtSender", "WV_PROBE mode=" + mode + " a=" + a + " b=" + b);
        finish();
    }
}
