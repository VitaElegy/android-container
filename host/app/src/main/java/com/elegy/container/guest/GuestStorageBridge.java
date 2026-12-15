package com.elegy.container.guest;

import android.content.Context;

import com.elegy.container.proxy.LegacyStoragePermissions;

import java.lang.reflect.InvocationTargetException;

public final class GuestStorageBridge {
    private GuestStorageBridge() {}

    public static int checkSelfPermission(Context context, String permission) {
        GuestRuntime rt = GuestRuntime.get();
        if (LegacyStoragePermissions.applies(rt) && LegacyStoragePermissions.isLegacy(permission)) {
            return context.checkSelfPermission(permission);
        }
        // Preserve AndroidX's AppOps checks and PERMISSION_DENIED_APP_OP for all other calls.
        // Only invoke instructions are rewritten, so the original method is still callable.
        try {
            ClassLoader loader = rt == null ? context.getClassLoader() : rt.effectiveClassLoader();
            Class<?> checker = Class.forName(StorageDexRules.CHECKER, true, loader);
            return (int) checker.getMethod("checkSelfPermission", Context.class, String.class)
                    .invoke(null, context, permission);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            if (e.getCause() instanceof Error cause) throw cause;
            throw new IllegalStateException(e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Guest PermissionChecker unavailable", e);
        }
    }
}
