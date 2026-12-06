package com.elegy.container.update;

import android.content.Context;
import android.content.SharedPreferences;

import com.elegy.container.BuildConfig;

public final class UpdateConfig {
    private final SharedPreferences prefs;

    public UpdateConfig(Context context) {
        prefs = context.getSharedPreferences("update_prefs", Context.MODE_PRIVATE);
    }

    private void migrateLegacyPreferences() {
        if (prefs.contains("skipped") || prefs.contains("url") || prefs.contains("auto")) {
            SharedPreferences.Editor migration = prefs.edit();
            if (prefs.contains("skipped") && url().equals(prefs.getString("url", url()))) {
                migration.putInt("skipped:" + url(), prefs.getInt("skipped", -1));
            }
            migration.remove("url").remove("auto").remove("skipped").apply();
        }
    }

    public String url() {
        return BuildConfig.DEFAULT_UPDATE_URL;
    }

    public boolean isSkipped(UpdateManifest release) {
        migrateLegacyPreferences();
        return !release.forceUpdate && prefs.getInt("skipped:" + url(), -1) == release.versionCode;
    }

    public void skip(UpdateManifest release) {
        migrateLegacyPreferences();
        if (!release.forceUpdate) prefs.edit().putInt("skipped:" + url(), release.versionCode).apply();
    }
}
