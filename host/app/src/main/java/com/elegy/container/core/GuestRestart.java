package com.elegy.container.core;

import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;

/** Primitive handoff and short-lived death record for a direct guest activity route. */
public final class GuestRestart {
    public static final String PROOF = "_c_restart_proof";
    public static final String PREPARE = "_c_prepare_restart";
    public static final String LAUNCHER = "restartLauncher";
    public static final String TARGET = "restartTarget";
    public static final long WINDOW_MS = 5_000;

    private GuestRestart() {}

    record Route(int slot, int generation, int pid, String pkg, String cls,
                 String process, String digest, String proof) {
        static Route from(Bundle in) {
            if (in == null) return null;
            Route route = new Route(in.getInt("slot", -1), in.getInt("generation"),
                    in.getInt("pid"), in.getString("pkg"), in.getString("cls"),
                    in.getString("process"), in.getString("contentDigest"), in.getString(PROOF));
            return route.slot >= 0 && route.slot < RegistryProvider.SLOT_COUNT
                    && route.generation > 0 && route.pid > 0
                    && text(route.pkg) && text(route.cls) && text(route.process) && text(route.digest)
                    && route.proof != null && route.proof.length() == 36 ? route : null;
        }

        Bundle toBundle() {
            Bundle out = new Bundle();
            out.putInt("slot", slot);
            out.putInt("generation", generation);
            out.putInt("pid", pid);
            out.putString("pkg", pkg);
            out.putString("cls", cls);
            out.putString("process", process);
            out.putString("contentDigest", digest);
            out.putString(PROOF, proof);
            return out;
        }
    }

    static Route fromStub(Intent stub, ComponentName actual, String physicalProcess, int currentPid) {
        if (stub == null || actual == null || !actual.equals(stub.getComponent()) || stub.getSelector() != null) {
            return null;
        }
        int slot = stub.getIntExtra("_c_target_slot", -1);
        if (!ActivityStubPool.isActivityStub(actual.getPackageName(), slot, actual.getClassName())
                || actual.getClassName().equals(ActivityStubPool.slotPrefix(actual.getPackageName(), slot)
                        + "SingleInstance")
                || stub.getBooleanExtra("_c_notification", false)
                || stub.getStringExtra("_c_token") == null
                || !((actual.getPackageName() + ":p" + slot).equals(physicalProcess))
                || stub.getIntExtra("_c_gen", 0) != stub.getIntExtra("_c_target_gen", -1)) return null;
        // No notification/pending-intent or remote route. The direct route proof is written only
        // after stripping all guest-supplied internal fields in ActivityManagerProxy.
        Bundle in = new Bundle();
        in.putInt("slot", slot);
        in.putInt("generation", stub.getIntExtra("_c_gen", 0));
        in.putInt("pid", stub.getIntExtra("_c_target_pid", -1));
        in.putString("pkg", stub.getStringExtra("_c_fb_pkg"));
        in.putString("cls", stub.getStringExtra("_c_fb_cls"));
        in.putString("process", stub.getStringExtra("_c_target_proc"));
        in.putString("contentDigest", stub.getStringExtra("_c_target_digest"));
        in.putString(PROOF, stub.getStringExtra(PROOF));
        Route route = Route.from(in);
        return route != null && route.pid != currentPid ? route : null;
    }

    static Intent freshTarget(String host, int slot, int generation, int pid,
                              String pkg, String cls, String process, String digest) {
        // Standard and no task flags: add one fresh launcher to the originating task.
        // In particular do not replay a stale CLEAR_TOP, guest payload, or URI grant.
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setClassName(host, ActivityStubPool.slotPrefix(host, slot) + "Standard")
                .putExtra("_c_fb_pkg", pkg).putExtra("_c_fb_cls", cls).putExtra("_c_gen", generation)
                .putExtra("_c_target_slot", slot).putExtra("_c_target_gen", generation)
                .putExtra("_c_target_pid", pid).putExtra("_c_target_proc", process)
                .putExtra("_c_target_digest", digest).putExtra(PREPARE, true);
    }

    private static boolean text(String value) { return value != null && !value.isEmpty(); }

    /** Access only under the registry state lock. No slot/auth lifetime is extended by this record. */
    static final class Death {
        final int slot, generation, pid;
        final String pkg, process, digest, proof;
        final long boundAt, diedAt, elapsed;
        private boolean consumed;

        Death(int slot, int generation, int pid, String pkg, String process, String digest,
              String proof, long boundAt, long diedAt, long elapsed) {
            this.slot = slot;
            this.generation = generation;
            this.pid = pid;
            this.pkg = pkg;
            this.process = process;
            this.digest = digest;
            this.proof = proof;
            this.boundAt = boundAt;
            this.diedAt = diedAt;
            this.elapsed = elapsed;
        }

        boolean matches(Route route, int latestGeneration, boolean slotFree, long now) {
            return !consumed && slotFree && latestGeneration == generation
                    && now >= elapsed && now - elapsed <= WINDOW_MS
                    && route.slot == slot && route.generation == generation && route.pid == pid
                    && pkg.equals(route.pkg) && process.equals(route.process)
                    && digest.equals(route.digest) && proof.equals(route.proof);
        }

        void consume() { consumed = true; }
    }
}
