package com.elegy.container.proxy;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.pm.ServiceInfo;
import android.os.Bundle;
import android.os.PersistableBundle;
import android.util.Log;
import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.SystemRecordLock;
import com.elegy.container.guest.GuestRuntime;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** The system job store owns the durable ID mapping, including jobs surviving a host restart. */
final class GuestJobScheduler implements InvocationHandler {
    private final GuestRuntime rt;
    private final Object base;

    GuestJobScheduler(GuestRuntime rt, Object base) {
        this.rt = rt;
        this.base = base;
    }

    @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        try {
            return handle(method, CallerArguments.rewrite(rt, method, args));
        } catch (InvocationTargetException ex) {
            throw ex.getCause();
        }
    }

    private Object handle(Method method, Object[] args) throws Exception {
        String name = method.getName();
        Class<?> api = method.getDeclaringClass();
        switch (name) {
            case "getAllPendingJobs", "getAllPendingJobsInNamespace", "getStartedJobs" -> {
                return visibleResult(method.invoke(base, args));
            }
            case "schedule", "enqueue", "scheduleAsPackage", "cancel", "cancelAll", "cancelAllInNamespace",
                    "getPendingJob", "getPendingJobReason", "getPendingJobReasons", "getPendingJobReasonsHistory" -> {}
            default -> { return method.invoke(base, args); }
        }

        boolean scoped = method.getParameterCount() > 0 && method.getParameterTypes()[0] == String.class;
        String namespace = scoped ? (String) args[0] : null;
        int index = scoped ? 1 : 0;
        boolean submit = name.equals("schedule") || name.equals("enqueue") || name.equals("scheduleAsPackage");
        JobInfo job = submit ? rewriteJobInfo((JobInfo) args[index]) : null;
        if (submit && job == null) return JobScheduler.RESULT_FAILURE;

        // Serialize the read/choose/submit transaction across slots. Resolve the target before
        // locking: its Application.onCreate may itself schedule a job.
        return SystemRecordLock.JOBS.run(() -> {
            Object snapshot = scoped
                    ? api.getMethod("getAllPendingJobsInNamespace", String.class).invoke(base, namespace)
                    : api.getMethod("getAllPendingJobs").invoke(base);
            if (name.startsWith("cancelAll")) {
                if (snapshot instanceof Map<?, ?> all) {
                    for (var entry : all.entrySet()) {
                        cancelOwned(api, true, (String) entry.getKey(), jobs(entry.getValue()));
                    }
                } else {
                    cancelOwned(api, scoped, namespace, jobs(snapshot));
                }
                return null;
            }
            int logical = job != null ? job.getId() : (int) args[index];
            Set<Integer> occupied = new HashSet<>();
            JobInfo existing = null;
            for (JobInfo candidate : jobs(snapshot)) {
                occupied.add(candidate.getId());
                if (owned(candidate) && logicalId(candidate) == logical) existing = candidate;
            }
            if (job != null) {
                int physical = existing == null ? logical : existing.getId();
                if (existing == null) {
                    while (occupied.contains(physical)) physical++;
                }
                HiddenApi.setField(job, "jobId", physical);
                job.getExtras().putInt("_c_job_physical", physical);
                Object[] call = args.clone();
                call[index] = job;
                return method.invoke(base, call);
            }
            if (name.equals("getPendingJob")) return existing == null ? null : visibleJob(existing);
            if (existing == null) return switch (name) {
                case "getPendingJobReason" -> -2;
                case "getPendingJobReasons" -> new int[]{-2};
                case "getPendingJobReasonsHistory" -> Collections.emptyList();
                default -> null;
            };
            Object[] call = args.clone();
            call[index] = existing.getId();
            return method.invoke(base, call);
        });
    }

    @SuppressWarnings("unchecked")
    private static List<JobInfo> jobs(Object result) throws Exception {
        if (result instanceof List<?>) return (List<JobInfo>) result;
        return (List<JobInfo>) HiddenApi.call(result, null, "getList", new Class<?>[0]);
    }

    private void cancelOwned(Class<?> api, boolean scoped, String namespace, List<JobInfo> jobs) throws Exception {
        Method cancel = scoped ? api.getMethod("cancel", String.class, int.class) : api.getMethod("cancel", int.class);
        for (JobInfo job : jobs) {
            if (owned(job)) cancel.invoke(base, scoped ? new Object[]{namespace, job.getId()} : new Object[]{job.getId()});
        }
    }

    private boolean owned(JobInfo job) {
        ComponentName service = job.getService();
        if (service == null || !rt.hostPkg.equals(service.getPackageName())
                || !service.getClassName().startsWith(rt.hostPkg + ".stub.slot.P")
                || !service.getClassName().endsWith("JobService")) return false;
        PersistableBundle route = job.getExtras();
        if (route.containsKey("_c_job_pkg")) return rt.pkg.equals(route.getString("_c_job_pkg"));
        Bundle old = job.getTransientExtras();
        if (old == null) return false;
        try {
            old.setClassLoader(rt.cl);
            return rt.pkg.equals(old.getString("_c_job_pkg"));
        } catch (android.os.BadParcelableException unreadable) {
            return false;
        }
    }

    private static int logicalId(JobInfo job) {
        return job.getExtras().getInt("_c_job_id", job.getId());
    }

    private JobInfo visibleJob(JobInfo job) throws Exception {
        JobInfo copy = ProxySupport.copyParcelable(job, JobInfo.CREATOR);
        var route = copy.getExtras();
        String cls = route.getString("_c_job_cls");
        if (cls == null) {
            Bundle legacy = copy.getTransientExtras();
            legacy.setClassLoader(rt.cl);
            cls = legacy.getString("_c_job_cls");
            legacy.remove("_c_job_pkg");
            legacy.remove("_c_job_cls");
        }
        HiddenApi.setField(copy, "service", new ComponentName(rt.pkg, cls));
        HiddenApi.setField(copy, "jobId", logicalId(job));
        for (String key : new ArrayList<>(route.keySet())) if (key.startsWith("_c_job_")) route.remove(key);
        return copy;
    }

    private Object visibleResult(Object raw) throws Exception {
        if (raw == null) return null;
        if (raw instanceof Map<?, ?> all) {
            Map<Object, Object> result = new HashMap<>();
            for (var entry : all.entrySet()) {
                Object visible = visibleResult(entry.getValue());
                if (!jobs(visible).isEmpty()) result.put(entry.getKey(), visible);
            }
            return result;
        }
        List<JobInfo> visible = new ArrayList<>();
        for (JobInfo job : jobs(raw)) if (owned(job)) visible.add(visibleJob(job));
        return raw instanceof List<?> ? visible : raw.getClass().getConstructor(List.class).newInstance(visible);
    }

    private JobInfo rewriteJobInfo(JobInfo original) throws Exception {
        ComponentName cn = original.getService();
        if (cn == null || !rt.pkg.equals(cn.getPackageName())) return null;
        String process = rt.pkg;
        if (rt.pi != null && rt.pi.services != null) {
            for (ServiceInfo service : rt.pi.services) {
                if (cn.getClassName().equals(service.name)) {
                    if (service.processName != null && !service.processName.isEmpty())
                        process = service.processName.startsWith(":") ? rt.pkg + service.processName : service.processName;
                    break;
                }
            }
        }
        int slot = process.equals(rt.ai.processName == null ? rt.pkg : rt.ai.processName)
                ? rt.slot : rt.ensureProcess(process);
        if (slot < 0 || slot >= com.elegy.container.core.RegistryProvider.SLOT_COUNT) return null;
        JobInfo job = ProxySupport.copyParcelable(original, JobInfo.CREATOR);
        var route = new PersistableBundle(job.getExtras());
        route.putString("_c_job_pkg", rt.pkg);
        route.putString("_c_job_cls", cn.getClassName());
        route.putString("_c_job_process", process);
        route.putInt("_c_job_id", original.getId());
        Bundle transientExtras = job.getTransientExtras();
        if (job.isPersisted() && transientExtras != null && !transientExtras.isEmpty())
            HiddenApi.setField(job, "isPersisted", false);
        route.putBoolean("_c_job_persisted", job.isPersisted());
        HiddenApi.setField(job, "extras", route);
        HiddenApi.setField(job, "service", new ComponentName(rt.hostPkg,
                rt.hostPkg + ".stub.slot.P" + slot + "JobService"));
        Log.i("Container", "JOB_STUB " + cn.flattenToShortString() + " slot=" + slot);
        return job;
    }
}
