package com.elegy.container.update;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;

import java.io.IOException;

public final class UpdateInstaller {
    private UpdateInstaller() {}

    /** Returns false when the user must grant permission before returning to the launcher. */
    public static boolean install(Context context, Uri apk) throws IOException {
        UpdateFileProvider.resolve(context, apk);
        int taskFlag = context instanceof Activity ? 0 : Intent.FLAG_ACTIVITY_NEW_TASK;
        if (!context.getPackageManager().canRequestPackageInstalls()) {
            context.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.fromParts("package", context.getPackageName(), null))
                    .addFlags(taskFlag));
            return false;
        }
        context.startActivity(new Intent(Intent.ACTION_VIEW).setDataAndType(apk, UpdateFileProvider.MIME)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | taskFlag));
        return true;
    }
}
