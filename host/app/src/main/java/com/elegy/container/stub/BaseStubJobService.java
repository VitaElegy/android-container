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
 * 占坑 JobService：JobInfo.service 被换成宿主壳，真实客体类名放在 transientExtras。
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
        if (cls == null || !rt.components.enabled(cls)) {
            Log.w("Container", "STUB_JOB_NO_RUNTIME");
            return false;
        }
        try {
            JobService guest = active.get(cls);
            if (guest == null) {
                guest = (JobService) Class.forName(cls, true, rt.cl)
                        .getDeclaredConstructor().newInstance();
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
            boolean more = guest.onStartJob(params);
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
        JobService guest = active.get(guestClass(params));
        if (guest == null) return false;
        try {
            return guest.onStopJob(params);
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

    private static String guestClass(JobParameters params) {
        GuestRuntime rt = GuestRuntime.get();
        Bundle t = params.getTransientExtras();
        if (rt == null || t == null) return null;
        try {
            t.setClassLoader(rt.cl);
            return rt.pkg.equals(t.getString("_c_job_pkg")) ? t.getString("_c_job_cls") : null;
        } catch (android.os.BadParcelableException e) {
            Log.w("Container", "Unreadable job route");
            return null;
        }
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
