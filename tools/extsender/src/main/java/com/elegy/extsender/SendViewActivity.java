package com.elegy.extsender;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.util.Log;

/** 外部应用发起 VIEW：用于原生/容器对照，记录成功或失败。 */
public class SendViewActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent in = getIntent();
        String caseId = in != null ? in.getStringExtra("case") : null;
        String uri = in != null ? in.getStringExtra("uri") : null;
        String component = in != null ? in.getStringExtra("component") : null;
        try {
            Intent view = new Intent(Intent.ACTION_VIEW, uri != null ? Uri.parse(uri) : null);
            if (component != null) {
                String[] p = component.split("/", 2);
                view.setComponent(new ComponentName(p[0], p[1]));
            }
            startActivity(view);
            Log.i("ExtSender", "SEND_VIEW case=" + caseId + " uri=" + uri
                    + " component=" + component + " result=ok");
        } catch (Throwable t) {
            Log.i("ExtSender", "SEND_VIEW case=" + caseId + " uri=" + uri
                    + " component=" + component + " result=fail:" + t.getClass().getSimpleName());
        }
        finish();
    }
}
