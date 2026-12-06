package com.elegy.container.guest;

import android.content.ComponentName;
import android.content.ContentValues;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import java.io.File;
import java.util.HashMap;
import java.util.Map;

/** Package-manager overrides shared by all slot processes hosting this guest. */
public final class GuestComponentSettings implements AutoCloseable {
    private final GuestRuntime rt;
    private final Map<String, ComponentInfo> declared = new HashMap<>();
    private SQLiteDatabase database;

    GuestComponentSettings(GuestRuntime rt) {
        this.rt = rt;
        PackageInfo pi = rt.pi;
        if (pi != null) {
            index(pi.activities);
            index(pi.services);
            index(pi.receivers);
            index(pi.providers);
        }
    }

    private void index(ComponentInfo[] infos) {
        if (infos == null) return;
        for (ComponentInfo info : infos) declared.put(info.name, info);
    }

    private synchronized SQLiteDatabase database(boolean create) {
        if (database == null) {
            File file = new File(rt.ai.dataDir, ".container-component-settings.db");
            if (!create && !file.exists()) return null;
            SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null);
            try {
                db.execSQL("CREATE TABLE IF NOT EXISTS settings (name TEXT PRIMARY KEY, state INTEGER NOT NULL)");
                database = db;
            } finally {
                if (database == null) db.close();
            }
        }
        return database;
    }

    @Override
    public synchronized void close() {
        if (database != null) {
            database.close();
            database = null;
        }
    }

    /** One consistent read for getPackageInfo, which can list hundreds of components. */
    public Map<String, Integer> snapshot() {
        SQLiteDatabase db = database(false);
        if (db == null) return java.util.Collections.emptyMap();
        Map<String, Integer> states = new HashMap<>();
        try (Cursor c = db.rawQuery("SELECT name, state FROM settings", null)) {
            while (c.moveToNext()) states.put(c.getString(0), c.getInt(1));
        }
        return states;
    }

    private int lookup(String name) {
        SQLiteDatabase db = database(false);
        if (db == null) return PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        try (Cursor c = db.rawQuery("SELECT state FROM settings WHERE name=?", new String[]{name})) {
            return c.moveToFirst() ? c.getInt(0) : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
        }
    }

    public boolean enabled(String name) {
        ComponentInfo info = declared.get(name);
        if (info == null) return false;
        int state = lookup(name);
        return rt.ai.enabled && (state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                ? info.enabled : state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED);
    }

    private void requireDeclared(ComponentName cn) {
        if (cn == null || !rt.pkg.equals(cn.getPackageName()) || !declared.containsKey(cn.getClassName())) {
            throw new IllegalArgumentException("Unknown guest component " + cn);
        }
    }

    public int get(ComponentName cn) {
        requireDeclared(cn);
        return lookup(cn.getClassName());
    }

    public void set(Map<ComponentName, Integer> changes) {
        for (Map.Entry<ComponentName, Integer> entry : changes.entrySet()) {
            requireDeclared(entry.getKey());
            int state = entry.getValue();
            if (state < PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                    || state > PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
                throw new IllegalArgumentException("Invalid component state " + state);
            }
        }
        SQLiteDatabase db = database(true);
        db.beginTransaction();
        try {
            for (Map.Entry<ComponentName, Integer> entry : changes.entrySet()) {
                String name = entry.getKey().getClassName();
                if (entry.getValue() == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT) {
                    db.delete("settings", "name=?", new String[]{name});
                } else {
                    ContentValues values = new ContentValues();
                    values.put("name", name);
                    values.put("state", entry.getValue());
                    db.replaceOrThrow("settings", null, values);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }
}
