package com.elegy.container.core;

import android.content.SharedPreferences;
import android.os.Bundle;

/** Container publication times, not the install times of a separately installed Android app. */
public record GuestInstallTimes(long first, long last) {
    public static final String FIRST = "guestFirstInstallTime";
    public static final String LAST = "guestLastUpdateTime";

    // Called by the registry under sStateLock, after the snapshot and package have been verified.
    static GuestInstallTimes forLoad(SharedPreferences store, String pkg, String digest,
                                     boolean publish, long now) {
        String firstKey = pkg + ":first";
        String lastKey = pkg + ":last";
        String digestKey = pkg + ":digest";
        long first = store.getLong(firstKey, 0);
        long last = store.getLong(lastKey, 0);
        if (first > 0 && last >= first && digest.equals(store.getString(digestKey, null))) {
            return new GuestInstallTimes(first, last);
        }
        if (!publish) {
            // An explicitly loaded standalone process is not a package publication.
            return new GuestInstallTimes(now, now);
        }
        first = first > 0 ? first : now;
        last = Math.max(now, Math.max(last, first));
        if (!store.edit().putLong(firstKey, first).putLong(lastKey, last)
                .putString(digestKey, digest).commit()) {
            throw new IllegalStateException("ERR_PERSIST:guest_install_times");
        }
        return new GuestInstallTimes(first, last);
    }

    void write(Bundle out) {
        out.putLong(FIRST, first);
        out.putLong(LAST, last);
    }
}
