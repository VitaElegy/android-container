package com.elegy.container.stub;

import android.app.job.JobParameters;
import android.app.job.JobService;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.Method;

/**
 * 占坑 JobService：JobInfo.service 被换成宿主壳，真实客体类名放在持久 extras。
 * 这里按槽位进程里的 GuestRuntime 还原并调用客体 JobService。
 */
public class BaseStubJobService extends JobService {

    // Android creates one JobService per component, not per job ID. WorkManager keeps
    // running jobs in that instance, so reuse it until the physical service is destroyed.
    private final java.util.Map<String, JobService> active = new java.util.HashMap<>();

    @Override
    public boolean onStartJob(JobParameters params) {
        String cls = guestClass(params);
        GuestRuntime rt = GuestRuntime.get();
        String pkg = cls != null ? rt.pkg : null;
        Log.i("Container", "STUB_JOB_START pkg=" + pkg + " cls=" + cls);
        if (awaitingRuntime(rt, params)) {
            // The scheduler may bind before the guest is loaded after boot. Returning
            // false here would complete and discard a persisted one-off job.
            getMainExecutor().execute(() -> jobFinished(params, true));
            return true;
        }
        if (cls == null || !rt.components.enabled(cls)) {
            Log.w("Container", "STUB_JOB_NO_RUNTIME");
            return false;
        }
        try {
            JobService guest = active.get(cls);
            if (guest == null) {
                Object instance = Class.forName(cls, true, rt.cl)
                        .getDeclaredConstructor().newInstance();
                if (!(instance instanceof JobService service)) {
                    Log.w("Container", "STUB_JOB_NOT_JOB_SERVICE cls=" + cls);
                    return false;
                }
                guest = service;
                Method attach = findMethod(guest.getClass(), "attachBaseContext", Context.class);
                attach.setAccessible(true);
                attach.invoke(guest, rt.appContext);
                HiddenApi.setField(guest, "mApplication", rt.app);
                guest.onCreate();
                // JobService.onBind is final and initializes its JobServiceEngine. The guest
                // never receives an AMS bind, but jobFinished must use the real JobParameters
                // callback so the framework still owns job IDs, acknowledgements and reschedules.
                guest.onBind(null);
                active.put(cls, guest);
            }
            boolean more = guest.onStartJob(guestParameters(params));
            Log.i("Container", "GUEST_JOB_DISPATCH pkg=" + pkg + " cls=" + cls
                    + " jobId=" + params.getJobId() + " more=" + more);
            return more;
        } catch (Throwable e) {
            Log.e("Container", "STUB_JOB_FAIL", e);
            return false;
        }
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        Log.i("Container", "GUEST_JOB_STOP jobId=" + params.getJobId()
                + " reason=" + params.getStopReason());
        if (awaitingRuntime(GuestRuntime.get(), params)) return true;
        JobService guest = active.get(guestClass(params));
        if (guest == null) return false;
        try {
            return guest.onStopJob(guestParameters(params));
        } catch (Throwable t) {
            Log.e("Container", "GUEST_JOB_STOP_FAIL", t);
            return false;
        }
    }

    @Override
    public void onDestroy() {
        for (JobService guest : active.values()) {
            try {
                guest.onDestroy();
            } catch (Throwable t) {
                Log.e("Container", "GUEST_JOB_DESTROY_FAIL", t);
            }
        }
        active.clear();
        super.onDestroy();
    }

    private static boolean awaitingRuntime(GuestRuntime rt, JobParameters params) {
        android.os.PersistableBundle route = params.getExtras();
        return route != null && route.getBoolean("_c_job_persisted")
                && physicalId(route) == params.getJobId()
                && route.getString("_c_job_pkg") != null && route.getString("_c_job_cls") != null
                && !matchesRuntime(rt, route);
    }

    private static String guestClass(JobParameters params) {
        GuestRuntime rt = GuestRuntime.get();
        if (rt == null) return null;
        android.os.PersistableBundle route = params.getExtras();
        if (route != null && route.containsKey("_c_job_pkg")) {
            return matchesRuntime(rt, route)
                    && params.getJobId() == physicalId(route)
                    ? route.getString("_c_job_cls") : null;
        }
        Bundle t = params.getTransientExtras();
        if (t == null) return null;
        try {
            t.setClassLoader(rt.cl);
            return rt.pkg.equals(t.getString("_c_job_pkg")) ? t.getString("_c_job_cls") : null;
        } catch (android.os.BadParcelableException e) {
            Log.w("Container", "Unreadable job route");
            return null;
        }
    }

    private static boolean matchesRuntime(GuestRuntime rt, android.os.PersistableBundle route) {
        String process = route.getString("_c_job_process");
        return rt != null && rt.pkg.equals(route.getString("_c_job_pkg"))
                && (process == null || process.equals(rt.ai.processName == null ? rt.pkg : rt.ai.processName));
    }

    private static int physicalId(android.os.PersistableBundle route) {
        return route.getInt("_c_job_physical", route.getInt("_c_job_id", -1));
    }

    // Guest callbacks use logical IDs, while system_server acknowledges the physical job.
    private static JobParameters guestParameters(JobParameters params) throws Exception {
        int physical = params.getJobId();
        int logical = params.getExtras().getInt("_c_job_id", physical);
        if (physical == logical) return params;
        android.os.Parcel parcel = android.os.Parcel.obtain();
        JobParameters copy;
        try {
            params.writeToParcel(parcel, 0);
            parcel.setDataPosition(0);
            copy = JobParameters.CREATOR.createFromParcel(parcel);
        } finally {
            parcel.recycle();
        }
        Class<?> api = Class.forName("android.app.job.IJobCallback");
        Object callback = JobParameters.class.getMethod("getCallback").invoke(params);
        android.os.Binder binder = new android.os.Binder();
        Object adapter = java.lang.reflect.Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api},
                (proxy, method, args) -> {
                    if ("asBinder".equals(method.getName())) return binder;
                    if (args == null || args.length == 0 || !(args[0] instanceof Integer id) || id != logical)
                        throw new IllegalArgumentException("unexpected job callback");
                    // Keep the framework parameters reachable for the lifetime of this view.
                    // Android 16 attaches abandoned-job cleanup to that original instance.
                    args[0] = params.getJobId();
                    if (android.os.Build.VERSION.SDK_INT >= 36 && "jobFinished".equals(method.getName())) {
                        try {
                            HiddenApi.call(params, null, "disableCleaner", new Class<?>[0]);
                        } catch (NoSuchMethodException ignored) {
                            // Platform variants without the abandoned-job cleaner.
                        }
                    }
                    try { return method.invoke(callback, args); }
                    catch (java.lang.reflect.InvocationTargetException ex) { throw ex.getCause(); }
                });
        binder.attachInterface((android.os.IInterface) adapter, api.getName());
        HiddenApi.setField(copy, "callback", binder);
        HiddenApi.setField(copy, "jobId", logical);
        return copy;
    }

    private static Method findMethod(Class<?> c, String name, Class<?>... sig)
            throws NoSuchMethodException {
        while (c != null) {
            try {
                return c.getDeclaredMethod(name, sig);
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchMethodException(name);
    }
}
