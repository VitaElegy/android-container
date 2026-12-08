package com.elegy.container.core;

import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.net.Uri;

/** Maps the guest's manifest and document identity onto the physical slot shell. */
public final class DocumentLaunchRoute {
    private static final String DATA = "_c_doc_data";
    private static final String CLIP = "_c_doc_clip";
    private static final int DOCUMENT_FLAGS =
            Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK;

    private DocumentLaunchRoute() {}

    public static int flags(int documentLaunchMode, int flags) {
        return switch (documentLaunchMode) {
            case ActivityInfo.DOCUMENT_LAUNCH_ALWAYS -> flags | DOCUMENT_FLAGS;
            case ActivityInfo.DOCUMENT_LAUNCH_INTO_EXISTING -> flags | Intent.FLAG_ACTIVITY_NEW_DOCUMENT;
            case ActivityInfo.DOCUMENT_LAUNCH_NEVER -> flags & ~DOCUMENT_FLAGS;
            default -> flags;
        };
    }

    public static void encode(Intent shell, ComponentName guest, int generation, int pid) {
        if ((shell.getFlags() & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) == 0) return;

        // ATMS matches ComponentName + data, not extras or Intent.identifier.
        // Several guest components share one shell. Namespace that task key by the
        // actual component and process lifetime without changing the guest's data URI.
        Uri original = shell.getData();
        Uri.Builder key = new Uri.Builder().scheme("container-document")
                .authority(shell.getComponent().getPackageName())
                .appendPath(guest.getPackageName()).appendPath(guest.getClassName())
                .appendPath(Integer.toString(generation)).appendPath(Integer.toString(pid));
        if (original != null) key.appendQueryParameter("data", original.toString());
        shell.putExtra(DATA, original);
        shell.setDataAndType(key.build(), shell.getType());

        // UriGrantsManager only sees physical Intent data/ClipData. Keep the
        // original grant target there and restore the unmodified ClipData in the slot.
        if (original != null && "content".equals(original.getScheme())
                && (shell.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                    | Intent.FLAG_GRANT_WRITE_URI_PERMISSION)) != 0) {
            ClipData clip = shell.getClipData();
            shell.putExtra(CLIP, clip);
            ClipData grants = clip == null ? ClipData.newRawUri(null, original) : new ClipData(clip);
            if (clip != null) grants.addItem(new ClipData.Item(original));
            shell.setClipData(grants);
        }
    }

    public static Uri data(Intent shell) {
        if (shell.hasExtra(DATA)) return shell.getParcelableExtra(DATA);
        String data = shell.getStringExtra("_c_data");
        return data == null ? shell.getData() : Uri.parse(data);
    }

    public static ClipData clip(Intent shell) {
        return shell.hasExtra(CLIP) ? shell.getParcelableExtra(CLIP)
                : shell.getClipData();
    }
}
