package com.elegy.container.guest;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.util.Log;

import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** Policies are owned by the current runtime and selected from its most recently resumed Activity. */
public final class PolicyRouter {
    private static final String TAG = "Container";
    private static State state;

    @FunctionalInterface
    public interface Policy {
        /** Return null to continue with the original invocation. */
        GuestPolicyBridge.Decision apply(Object receiver, Object[] arguments) throws Throwable;
    }

    private PolicyRouter() {}

    private static final class State implements Application.ActivityLifecycleCallbacks {
        final GuestRuntime runtime;
        final Application app;
        final String process;
        final Map<Activity, Map<String, Policy>> bound = new IdentityHashMap<>();
        final List<Activity> resumed = new ArrayList<>();

        State(GuestRuntime runtime, Application app) {
            this.runtime = runtime;
            this.app = app;
            this.process = runtime.ai.processName;
        }

        @Override public void onActivityCreated(Activity a, Bundle b) {}
        @Override public void onActivityStarted(Activity a) {}
        @Override public void onActivityStopped(Activity a) {}
        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}

        @Override public void onActivityResumed(Activity a) {
            synchronized (PolicyRouter.class) {
                if (state != this || !owns(a.getClass()) || !runtime.pkg.equals(a.getPackageName())) return;
                boolean known = bound.containsKey(a);
                bound.computeIfAbsent(a, unused -> new HashMap<>());
                int index = indexOf(a);
                if (index >= 0) resumed.remove(index);
                resumed.add(a);
                log(known ? "ATTACH_SKIP" : "ATTACH", a, "");
            }
        }

        @Override public void onActivityPaused(Activity a) {
            synchronized (PolicyRouter.class) {
                int index = indexOf(a);
                if (index >= 0) resumed.remove(index);
            }
        }

        @Override public void onActivityDestroyed(Activity a) {
            synchronized (PolicyRouter.class) {
                onActivityPaused(a);
                if (bound.remove(a) != null) log("DETACH", a,
                        a.isChangingConfigurations() ? " configChange" : "");
            }
        }

        private int indexOf(Activity a) {
            for (int i = 0; i < resumed.size(); i++) {
                if (resumed.get(i) == a) return i;
            }
            return -1;
        }

        boolean owns(Class<?> caller) {
            if (runtime != GuestRuntime.get()) return false;
            for (ClassLoader loader = caller.getClassLoader(); loader != null; loader = loader.getParent()) {
                if (loader == runtime.cl) return true;
            }
            return false;
        }

        private void log(String event, Activity a, String suffix) {
            String activity = a.getClass().getName();
            int count = 0;
            for (Activity instance : bound.keySet()) {
                if (instance.getClass().getName().equals(activity)) count++;
            }
            Log.i(TAG, "POLICY_" + event + " " + runtime.pkg + "|" + process + "|" + activity
                    + " instances=" + count + (event.equals("DETACH") ? count == 0 ? " released" : " retained" : "")
                    + suffix);
        }
    }

    static synchronized void reset() {
        if (state == null) return;
        State previous = state;
        state = null;
        previous.app.unregisterActivityLifecycleCallbacks(previous);
        previous.bound.clear();
        previous.resumed.clear();
    }

    public static synchronized void install(Application app, String pkg, int generation) {
        GuestRuntime runtime = GuestRuntime.get();
        if (app == null || runtime == null || !runtime.pkg.equals(pkg) || runtime.generation != generation) return;
        if (state != null && state.runtime == runtime && state.app == app) return;
        reset();
        state = new State(runtime, app);
        app.registerActivityLifecycleCallbacks(state);
        Log.i(TAG, "POLICY_ROUTER installed pkg=" + pkg + " gen=" + generation);
    }

    /** Bind an instrumented method for this Activity instance. Passing null unbinds it. */
    public static void bind(Activity activity, Method method, Policy policy) {
        bind(activity, key(method), policy);
    }

    /** Use a DEX method descriptor when the call site names an inherited method on a subtype. */
    public static synchronized void bind(Activity activity, String key, Policy policy) {
        Map<String, Policy> methods = state != null && state.owns(activity.getClass())
                ? state.bound.get(activity) : null;
        if (methods == null) throw new IllegalStateException("Activity is not attached");
        if (policy == null) methods.remove(key);
        else methods.put(key, policy);
    }

    static String key(Method method) {
        String owner = "L" + method.getDeclaringClass().getName().replace('.', '/') + ";";
        return owner + "->" + method.getName() + MethodType.methodType(method.getReturnType(),
                method.getParameterTypes()).toMethodDescriptorString();
    }

    static synchronized Policy lookup(Class<?> caller, String key, Object receiver) {
        State current = state;
        if (current == null || !current.owns(caller) || current.resumed.isEmpty()) return null;
        Activity activity = null;
        for (int i = current.resumed.size() - 1; i >= 0; i--) {
            Activity candidate = current.resumed.get(i);
            if (receiver instanceof Activity ? receiver == candidate : caller.isInstance(candidate)) {
                activity = candidate;
                break;
            }
        }
        if (activity == null) {
            if (receiver instanceof Activity || Activity.class.isAssignableFrom(caller)) return null;
            // Library code and workers share the most recently resumed guest screen.
            activity = current.resumed.get(current.resumed.size() - 1);
        }
        return current.bound.get(activity).get(key);
    }

    static synchronized GuestRuntime activeRuntime(Class<?> caller) {
        State current = state;
        return current != null && current.owns(caller) && !current.resumed.isEmpty()
                ? current.runtime : null;
    }
}
