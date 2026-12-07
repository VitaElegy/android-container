package com.elegy.container.stub;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

import com.elegy.container.core.GuestRecoveryActivity;

/**
 * 占坑 Activity 基类。正常路径下客户端侧会把 LaunchActivityItem 换回客体
 * 真实 ActivityInfo/Intent，因此这些壳类不应被真正实例化；一旦被实例化，
 * 说明 Activity 换壳链路某处漏了，日志即证据。
 */
public class BaseStubActivity extends Activity {

    private boolean resumed;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // A rejected route can retain guest Fragment state after the slot process died.
        super.onCreate(null);
        com.elegy.container.guest.GuestRuntime rt =
                com.elegy.container.guest.GuestRuntime.get();
        if (rt == null) {
            Log.w("Container", "STUB_ACTIVITY_REJECTED class=" + getClass().getName()
                    + " reason=no_runtime task=" + getTaskId()
                    + " finish_only=true");
            if (GuestRecoveryActivity.forwardIfSelfKilled(this, () -> resumed)) return;
            // 只结束当前失效路由 Activity，不整任务删除，避免误杀同任务的其他槽位。
            finish();
            return;
        }
        Log.e("Container", "STUB_ACTIVITY_LAUNCHED class=" + getClass().getName()
                + " intent=" + getIntent() + " task=" + getTaskId());
        finish();
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        Log.w("Container", "STUB_ACTIVITY_REJECTED class=" + getClass().getName()
                + " reason=new_intent finish_only=true");
        finish();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        Log.e("Container", "STUB_ACTIVITY_RESUMED class=" + getClass().getName());
    }

    @Override
    protected void onPause() {
        resumed = false;
        super.onPause();
    }
}
