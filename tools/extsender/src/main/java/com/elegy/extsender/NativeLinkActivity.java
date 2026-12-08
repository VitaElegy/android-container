package com.elegy.extsender;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.util.Log;

/** 原生对照：一个正常安装的应用接收外部 VIEW，记录 URI 与调用方包名。 */
public class NativeLinkActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent i = getIntent();
        String caller;
        try {
            caller = getCallingPackage();
        } catch (Throwable t) {
            caller = "err:" + t.getClass().getSimpleName();
        }
        Log.i("ExtSender", "EXT_LINK uri=" + (i != null ? i.getDataString() : null)
                + " caller=" + caller + " action=" + (i != null ? i.getAction() : null));
        finish();
    }
}
