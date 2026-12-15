package com.elegy.container.proxy;

import android.content.ContentValues;
import android.net.Uri;
import android.provider.MediaStore.MediaColumns;

import java.lang.reflect.Method;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Convert legacy primary-volume paths only on MediaProvider mutations. */
final class MediaStoreArgs {
    private static final Pattern PRIMARY = Pattern.compile(
            "^/(?:storage/emulated/[0-9]+|sdcard|storage/self/primary)/"
                    + "(Pictures|DCIM|Movies|Download|Music)/");

    private MediaStoreArgs() {}

    static Object[] normalize(Method method, Object[] args) {
        // Both AttributionSource and deprecated callingPkg overloads use (caller, uri, values).
        if (args == null || args.length < 3 || !(args[1] instanceof Uri uri)
                || !"content".equals(uri.getScheme()) || !"media".equals(uri.getHost())
                || uri.getPathSegments().isEmpty()
                || !("external".equals(uri.getPathSegments().get(0))
                    || "external_primary".equals(uri.getPathSegments().get(0)))) return args;
        Object replacement = args[2];
        switch (method.getName()) {
            case "insert", "update" -> {
                if (args[2] instanceof ContentValues row) replacement = normalize(row);
            }
            case "bulkInsert" -> {
                if (!(args[2] instanceof ContentValues[] rows)) return args;
                ContentValues[] copy = rows;
                for (int i = 0; i < rows.length; i++) {
                    ContentValues row = normalize(rows[i]);
                    if (row == rows[i]) continue;
                    if (copy == rows) copy = rows.clone();
                    copy[i] = row;
                }
                replacement = copy;
            }
            default -> { return args; }
        }
        if (replacement == args[2]) return args;
        Object[] out = args.clone();
        // Android rejects Download/ under the Images collection. Preserve the volume,
        // user, and query parameters. Never retarget an update or a mixed bulk operation.
        String collection = "/" + uri.getPathSegments().get(0);
        if ("insert".equals(method.getName()) && (collection + "/images/media").equals(uri.getPath())
                && replacement instanceof ContentValues row
                && row.get(MediaColumns.RELATIVE_PATH) instanceof String path && path.startsWith("Download/")) {
            out[1] = uri.buildUpon().path(collection + "/downloads").build();
        }
        out[2] = replacement;
        return out;
    }

    private static ContentValues normalize(ContentValues row) {
        if (row == null || !(row.get(MediaColumns.DATA) instanceof String path)) return row;
        Matcher root = PRIMARY.matcher(path);
        if (!root.find() || path.indexOf('\0') >= 0 || path.indexOf('\\') >= 0) return row;
        for (String part : path.substring(root.end()).split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return row;
        }
        int leaf = path.lastIndexOf('/') + 1;
        int directory = root.start(1);
        ContentValues copy = new ContentValues(row);
        copy.remove(MediaColumns.DATA);
        if (copy.get(MediaColumns.RELATIVE_PATH) == null) {
            copy.put(MediaColumns.RELATIVE_PATH, path.substring(directory, leaf));
        }
        if (copy.get(MediaColumns.DISPLAY_NAME) == null) {
            copy.put(MediaColumns.DISPLAY_NAME, path.substring(leaf));
        }
        return copy;
    }
}
