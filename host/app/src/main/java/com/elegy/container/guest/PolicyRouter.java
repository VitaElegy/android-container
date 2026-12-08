package com.elegy.container.guest;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * L3 策略路由/生命周期最小闭环：按 (包名, 进程名, Activity 类) 维护挂接集合，
 * 重复 onResume 只记一次，onDestroy（非配置变更）自动解绑。
 */
public final class PolicyRouter {

    private static final String TAG = "Container";
    private static final Set<String> ATTACHED = new LinkedHashSet<>();
    private static Application sApp;

    private PolicyRouter() {
    }

    public static synchronized void install(Application app, final String pkg) {
        if (sApp != null || app == null) return;
        sApp = app;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity a, Bundle b) {
            }

            @Override
            public void onActivityStarted(Activity a) {
            }

            @Override
            public void onActivityResumed(Activity a) {
                attach(a);
            }

            @Override
            public void onActivityPaused(Activity a) {
            }

            @Override
            public void onActivityStopped(Activity a) {
            }

            @Override
            public void onActivitySaveInstanceState(Activity a, Bundle b) {
            }

            @Override
            public void onActivityDestroyed(Activity a) {
                if (a != null && !a.isChangingConfigurations()) detach(a);
            }
        });
        Log.i(TAG, "POLICY_ROUTER installed pkg=" + pkg);
    }

    private static String key(Activity a) {
        String pkg = a.getPackageName();
        String proc = Application.getProcessName();
        return pkg + "|" + proc + "|" + a.getClass().getName();
    }

    private static synchronized void attach(Activity a) {
        String k = key(a);
        if (!ATTACHED.add(k)) {
            Log.i(TAG, "POLICY_ATTACH_SKIP " + k + " count=" + ATTACHED.size());
            return;
        }
        Log.i(TAG, "POLICY_ATTACH " + k + " count=" + ATTACHED.size());
    }

    private static synchronized void detach(Activity a) {
        String k = key(a);
        if (ATTACHED.remove(k)) {
            Log.i(TAG, "POLICY_DETACH " + k + " count=" + ATTACHED.size());
        }
    }
}
