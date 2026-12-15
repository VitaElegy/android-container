package com.elegy.container.proxy;

import android.content.ContentValues;
import android.provider.MediaStore;
import android.util.Log;

import com.elegy.container.guest.GuestRuntime;

import java.io.File;
import java.lang.reflect.Method;

/**
 * targetSdk<=31 客体常把已废弃的 _data 字段交给 MediaProvider（如
 * MediaStore.Images.Media.insertImage 或自建 ContentValues）。API 30+ 的
 * MediaProvider 会拒绝该字段，这里在代理层规范化为 RELATIVE_PATH + DISPLAY_NAME。
 */
final class MediaStoreArgs {

    private static final String TAG = "Container";
    private static final String[] ROOTS = {"Pictures", "DCIM", "Movies", "Download", "Music"};

    private MediaStoreArgs() {
    }

    static Object[] normalize(GuestRuntime rt, Method method, Object[] args) {
        if (args == null) return null;
        String name = method.getName();
        if (!"insert".equals(name) && !"update".equals(name)) return args;
        for (Object a : args) {
            if (!(a instanceof ContentValues)) continue;
            ContentValues values = (ContentValues) a;
            if (!values.containsKey("_data")) continue;
            String data = values.getAsString("_data");
            if (data == null) continue;
            String rel = relativeOf(data);
            if (rel == null) continue;
            ContentValues copy = new ContentValues(values);
            copy.remove("_data");
            if (!copy.containsKey(MediaStore.MediaColumns.RELATIVE_PATH)) {
                copy.put(MediaStore.MediaColumns.RELATIVE_PATH, rel + "/");
            }
            if (!copy.containsKey(MediaStore.MediaColumns.DISPLAY_NAME)) {
                copy.put(MediaStore.MediaColumns.DISPLAY_NAME, new File(data).getName());
            }
            Object[] out = args.clone();
            for (int i = 0; i < out.length; i++) {
                if (out[i] == a) out[i] = copy;
            }
            Log.i(TAG, "LEGACY_DATA_NORMALIZED pkg=" + rt.pkg + " rel=" + rel + "/"
                    + " name=" + new File(data).getName());
            return out;
        }
        return args;
    }

    /** 把 /storage/emulated/0/Pictures/WeiXin/a.jpg 归一为 Pictures/WeiXin。 */
    private static String relativeOf(String data) {
        for (String root : ROOTS) {
            int marker = data.indexOf("/" + root + "/");
            if (marker < 0) continue;
            int slash = data.lastIndexOf('/');
            if (slash <= marker) continue;
            return data.substring(marker + 1, slash);
        }
        return null;
    }
}
