package com.elegy.container.guest;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * L3 策略路由/生命周期最小闭环：按 (包名, 进程名, Activity 类) 维护挂接集合，
 * 重复 onResume 只记一次，onDestroy（非配置变更）自动解绑。
 */
public final class PolicyRouter {

    private static final String TAG = "Container";
    private static final Map<Activity, Integer> INSTANCES = new IdentityHashMap<>();
    private static Application sApp;
    private static Application.ActivityLifecycleCallbacks sCallbacks;
    private static int sGeneration = -1;

    private PolicyRouter() {
    }

    public static synchronized void install(Application app, final String pkg, int generation) {
        if (app == null || (app == sApp && generation == sGeneration)) return;
        if (generation != sGeneration) {
            if (!INSTANCES.isEmpty()) {
                Log.i(TAG, "POLICY_RESET generation " + sGeneration + " -> " + generation
                        + " instances=" + INSTANCES.size());
            }
            INSTANCES.clear();
            sGeneration = generation;
        }
        if (sApp != null && sCallbacks != null) {
            sApp.unregisterActivityLifecycleCallbacks(sCallbacks);
            INSTANCES.clear();
            Log.i(TAG, "POLICY_ROUTER rebind old=" + sApp.getClass().getName());
        }
        sApp = app;
        sCallbacks = new Application.ActivityLifecycleCallbacks() {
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
                // 配置变更也必须出表，否则静态表强持有旧 Activity 且计数不归零。
                detach(a);
            }
        };
        app.registerActivityLifecycleCallbacks(sCallbacks);
        Log.i(TAG, "POLICY_ROUTER installed pkg=" + pkg);
    }

    private static String key(Activity a) {
        String pkg = a.getPackageName();
        String proc = Application.getProcessName();
        return pkg + "|" + proc + "|" + a.getClass().getName();
    }

    private static int countForKey(String k) {
        int n = 0;
        for (Activity a : INSTANCES.keySet()) {
            if (key(a).equals(k)) n++;
        }
        return n;
    }

    private static synchronized void attach(Activity a) {
        String k = key(a);
        if (INSTANCES.put(a, 1) != null) {
            Log.i(TAG, "POLICY_ATTACH_SKIP " + k + " instances=" + countForKey(k));
            return;
        }
        Log.i(TAG, "POLICY_ATTACH " + k + " instances=" + countForKey(k));
    }

    private static synchronized void detach(Activity a) {
        String k = key(a);
        if (INSTANCES.remove(a) == null) return;
        int left = countForKey(k);
        Log.i(TAG, "POLICY_DETACH " + k + " instances=" + left
                + (left == 0 ? " released" : " retained")
                + (a.isChangingConfigurations() ? " configChange" : ""));
    }
}
