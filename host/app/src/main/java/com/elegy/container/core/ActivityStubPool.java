package com.elegy.container.core;

import android.util.Log;

import java.util.HashMap;
import java.util.Map;

/** Each pool belongs to one Android user, guest package and live slot reservation. */
public final class ActivityStubPool {
    private static final int SINGLE_TASK_COUNT = 16;
    private final String guestPkg;
    private final Map<String, Integer> affinities = new HashMap<>();

    ActivityStubPool(String guestPkg) {
        this.guestPkg = guestPkg;
    }

    // :hs calls under sStateLock. A new SlotRecord starts with an empty pool.
    int assign(String affinity) {
        // ActivityInfo already includes the application default, as resolved by the SDK.
        // A null/empty value denotes an explicit absence of affinity.
        String key = affinity == null ? "" : affinity.startsWith(":") ? guestPkg + affinity : affinity;
        Integer index = affinities.get(key);
        if (index != null) return index;
        if (affinities.size() == SINGLE_TASK_COUNT) {
            // Keep the first five reservations stable and bound memory for overflow keys,
            // but surface the collision instead of silently merging two tasks.
            int bucket = Math.floorMod(key.hashCode(), SINGLE_TASK_COUNT);
            Log.w("Container", "TASK_BUCKET_FULL guest=" + guestPkg + " key=" + key
                    + " bucket=" + bucket + " cap=" + SINGLE_TASK_COUNT);
            return bucket;
        }
        int next = affinities.size();
        affinities.put(key, next);
        return next;
    }

    public static String singleTaskSuffix(int index) {
        if (index < 0 || index >= SINGLE_TASK_COUNT) return null;
        return index == 0 ? "SingleTask" : "SingleTask" + index;
    }

    public static String slotPrefix(String hostPkg, int slot) {
        return hostPkg + ".stub.slot.P" + slot;
    }

    public static boolean isSingleTask(String hostPkg, int slot, String className) {
        String prefix = slotPrefix(hostPkg, slot);
        for (int index = 0; index < SINGLE_TASK_COUNT; index++) {
            if ((prefix + singleTaskSuffix(index)).equals(className)) return true;
        }
        return false;
    }

    public static boolean isActivityStub(String hostPkg, int slot, String className) {
        if (slot < 0 || slot >= RegistryProvider.SLOT_COUNT || className == null) return false;
        String prefix = slotPrefix(hostPkg, slot);
        if (!className.startsWith(prefix)) return false;
        return switch (className.substring(prefix.length())) {
            case "Standard", "SingleTop", "SingleInstance", "Dialog" -> true;
            default -> isSingleTask(hostPkg, slot, className);
        };
    }
}
