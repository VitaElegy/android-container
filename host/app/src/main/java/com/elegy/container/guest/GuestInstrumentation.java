package com.elegy.container.guest;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import com.elegy.container.ContainerApp;
import com.elegy.container.core.HiddenApi;
import com.elegy.container.diag.DiagRecorder;

/**
 * 槽位进程专用 Instrumentation：
 * - newApplication 直接返回已装载的客体 Application（避免 makeApplication 二次创建/二次 onCreate）；
 * - newActivity 用客体 ClassLoader 实例化；
 * - 其余字段从宿主 Instrumentation 拷贝，生命周期回调照常工作。
 */
public class GuestInstrumentation extends Instrumentation {

    private static final String TAG = "Container";
    private GuestRuntime mRt;

    public GuestInstrumentation() {
        super();
    }

    void bind(GuestRuntime rt) {
        mRt = rt;
    }

    @Override
    public Application newApplication(ClassLoader cl, String className, Context context)
            throws ClassNotFoundException, IllegalAccessException, InstantiationException {
        if (mRt != null && mRt.app != null) {
            GuestRuntime.log("GUEST_INSTRUMENTATION reuse application " + mRt.app.getClass().getName());
            return mRt.app;
        }
        return super.newApplication(cl, className, context);
    }

    @Override
    public void callApplicationOnCreate(Application app) {
        if (mRt != null && app == mRt.app) {
            GuestRuntime.log("GUEST_INSTRUMENTATION skip duplicate onCreate");
            return;
        }
        super.callApplicationOnCreate(app);
    }

    // ActivityThread constructs each Activity ContextImpl separately from the application.
    // ContextImpl copies mOpPackageName into derived contexts; its resolver caches the
    // op package at construction. Update all three before guest onCreate (also on relaunch).
    void prepareActivity(Activity activity) {
        if (mRt == null) return;
        try {
            Context base = activity.getBaseContext();
            while (base instanceof android.content.ContextWrapper) {
                base = ((android.content.ContextWrapper) base).getBaseContext();
            }
            if (base == null || !mRt.pkg.equals(base.getPackageName())) return;
            android.content.AttributionSource source = base.getAttributionSource();
            android.content.AttributionSource ownSource = mRt.callerAttribution(source);
            if (ownSource == source) return;
            HiddenApi.setField(base, "mOpPackageName", mRt.hostPkg);
            HiddenApi.setField(base, "mAttributionSource", ownSource);
            HiddenApi.setField(base.getContentResolver(), "mPackageName", mRt.hostPkg);
        } catch (Exception e) {
            Log.w(TAG, "Activity context attribution update failed", e);
        }
    }

    @Override
    public void callActivityOnCreate(Activity activity, android.os.Bundle state) {
        prepareActivity(activity);
        super.callActivityOnCreate(activity, state);
        restoreCrashHandler();
    }

    @Override
    public void callActivityOnCreate(Activity activity, android.os.Bundle state,
                                     android.os.PersistableBundle persistentState) {
        prepareActivity(activity);
        super.callActivityOnCreate(activity, state, persistentState);
        restoreCrashHandler();
    }

    private void restoreCrashHandler() {
        if (mRt == null) return;
        Context host = ContainerApp.get();
        DiagRecorder.ensureUncaughtHandlerOnTop(host != null ? host : mRt.appContext);
    }

    @Override
    public Activity newActivity(ClassLoader cl, String className, Intent intent)
            throws ClassNotFoundException, IllegalAccessException, InstantiationException {
        boolean guest = mRt != null && intent != null && intent.getComponent() != null
                && mRt.pkg.equals(intent.getComponent().getPackageName());
        if (!guest) return super.newActivity(cl, className, intent);
        ClassLoader effective = mRt.effectiveClassLoader();
        if (effective != mRt.cl) {
            try {
                return super.newActivity(effective, className, intent);
            } catch (ClassNotFoundException ignored) {
                // The patch may not contain the requested Activity.
            }
        }
        return super.newActivity(mRt.cl, className, intent);
    }
}
