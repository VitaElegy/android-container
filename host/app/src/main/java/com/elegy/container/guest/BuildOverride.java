package com.elegy.container.guest;

import android.util.Log;

/** L5：用 JNI 覆盖 Build 静态字段，与 Native 属性钩子保持同源。 */
public final class BuildOverride {

    private static final String TAG = "Container";

    private BuildOverride() {
    }

    private static native boolean nativeSetBuildField(String field, String value);

    public static void apply() {
        try {
            String model = "GuestModel";
            boolean ok = nativeSetBuildField("MODEL", model);
            nativeSetBuildField("BRAND", "GuestBrand");
            nativeSetBuildField("MANUFACTURER", "GuestManufacturer");
            nativeSetBuildField("DEVICE", "guestdevice");
            nativeSetBuildField("PRODUCT", "guestproduct");
            Log.i(TAG, "BUILD apply ok=" + ok + " java=" + android.os.Build.MODEL);
        } catch (Throwable t) {
            Log.w(TAG, "BUILD apply failed", t);
        }
    }
}
