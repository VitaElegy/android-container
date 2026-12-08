package com.elegy.guestapp;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Arrays;

/** Disabled unless the device verifier sets a per-run token. */
public final class L1L5Probe {
    private static final String TAG = "GuestApp";
    private static final String TOKEN = "debug.container.l1l5_probe";
    private static final String STEP = "debug.container.l1l5_step";
    private static final String[] MEDIA = {
            Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
    };
    private static final int PERMISSION = 761, PROVIDER = 762, PICKER = 763;
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private final Activity activity;
    private final String run;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private String last;
    private String permissionStep;
    private boolean resumed;

    private static String prop(String key) {
        try {
            return (String) Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, key);
        } catch (ReflectiveOperationException e) {
            return "";
        }
    }

    static L1L5Probe create(Activity activity) {
        String run = prop(TOKEN);
        return Build.VERSION.SDK_INT >= 34 && run.matches("l1l5[0-9a-f]{12}")
                ? new L1L5Probe(activity, run) : null;
    }

    private L1L5Probe(Activity activity, String run) {
        this.activity = activity;
        this.run = run;
        log("MAIN task=" + activity.getTaskId() + " " + identity());
    }

    private static String identity() {
        return "pid=" + android.os.Process.myPid() + " proc=" + Application.getProcessName();
    }

    private void log(String message) {
        Log.i(TAG, "L1L5 " + run + " " + message);
    }

    void resume() {
        resumed = true;
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    void pause() {
        resumed = false;
        handler.removeCallbacks(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!resumed || activity.isFinishing()) return;
            String step = prop(STEP);
            if (!step.isEmpty() && !step.equals(last)) {
                last = step;
                try {
                    execute(step);
                } catch (Exception error) {
                    Log.e(TAG, "L1L5 " + run + " FAIL step=" + step, error);
                }
            }
            if (resumed && !"cold".equals(last)) handler.postDelayed(this, 250L);
        }
    };

    private void execute(String step) {
        switch (step) {
            case "always1", "always2" -> launch(Always.class, step, "same", 0);
            case "into1", "into2" -> launch(Into.class, step, "same", 0);
            case "into3" -> launch(Into.class, step, "different", 0);
            case "intoOther" -> launch(IntoOther.class, step, "same", 0);
            case "never" -> launch(Never.class, step, "same",
                    Intent.FLAG_ACTIVITY_NEW_DOCUMENT | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
            case "warm", "model" -> {
                logModel(run, step, "main");
                launch(Relay.class, step, "same", 0);
            }
            case "deny", "allow" -> {
                permissionStep = step;
                log("REQUEST step=" + step + " req=" + PERMISSION);
                activity.requestPermissions(MEDIA.clone(), PERMISSION);
            }
            case "provider" -> {
                Intent i = new Intent().setClassName("com.elegy.extsender",
                        "com.elegy.extsender.GrantProbeActivity").putExtra("run", run);
                activity.startActivityForResult(i, PROVIDER);
            }
            case "picker" -> {
                log("PICKER_START req=" + PICKER);
                activity.startActivityForResult(new Intent(MediaStore.ACTION_PICK_IMAGES)
                        .setType("image/*"), PICKER);
            }
            case "cold" -> new Thread(this::cold, "l1l5-cold").start();
            default -> { }
        }
    }

    private Intent target(Class<?> cls, String step) {
        return new Intent(activity, cls).putExtra("run", run).putExtra("step", step);
    }

    private void launch(Class<?> cls, String step, String data, int flags) {
        activity.startActivity(target(cls, step).setData(Uri.parse("elegy://document/" + data))
                .setFlags(flags));
    }

    void permissionResult(int request, String[] names, int[] grants) {
        if (request != PERMISSION) return;
        boolean exact = Arrays.equals(names, MEDIA) && grants != null && grants.length == 2;
        if (exact) {
            exact = grants[0] == activity.checkSelfPermission(MEDIA[0])
                    && grants[1] == activity.checkSelfPermission(MEDIA[1]);
        }
        log("PERMISSION step=" + permissionStep + " req=" + request + " exact=" + exact
                + " results=" + Arrays.toString(grants).replace(" ", ""));
    }

    private SharedPreferences saved() {
        return activity.getSharedPreferences(run, Activity.MODE_PRIVATE);
    }

    void result(int request, int code, Intent data) {
        if (request != PROVIDER && request != PICKER) return;
        String source = request == PROVIDER ? "provider" : "picker";
        Uri uri = data == null ? null : data.getData();
        ClipData clip = data == null ? null : data.getClipData();
        int flags = data == null ? 0 : data.getFlags();
        Uri media = clip == null ? null : clip.getItemAt(0).getUri();
        if (code != Activity.RESULT_OK || uri == null || !"content".equals(uri.getScheme())
                || (flags & READ) == 0 || (request == PROVIDER && media == null)) {
            log("FAIL result=" + source + " code=" + code + " flags=" + flags);
            return;
        }
        new Thread(() -> {
            boolean ok = read(activity, run, "result", source, uri, flags, true);
            SharedPreferences.Editor saved = saved().edit().putString(source, uri.toString());
            if (request == PROVIDER) {
                ok &= read(activity, run, "result", "mediastore", media, flags, true);
                saved.putString("mediastore", media.toString());
            }
            if (!(ok && saved.commit())) {
                log("FAIL result_read=" + source);
                return;
            }
            // Send the original content grant via data/ClipData through the remote slot shell.
            // The application does not keep copies of the payload or persist any URI grant.
            activity.runOnUiThread(() -> {
                try {
                    Intent relay = target(Relay.class, source).setDataAndType(uri, data.getType())
                            .setFlags(READ);
                    relay.setClipData(clip);
                    activity.startActivity(relay);
                } catch (RuntimeException e) {
                    Log.e(TAG, "L1L5 " + run + " FAIL relay=" + source, e);
                }
            });
        }, "l1l5-read").start();
    }

    private void cold() {
        log("COLD permissions=" + activity.checkSelfPermission(MEDIA[0]) + ","
                + activity.checkSelfPermission(MEDIA[1]) + " " + identity());
        for (String source : new String[]{"provider", "mediastore", "picker"}) {
            String uri = saved().getString(source, null);
            if (uri == null || !read(activity, run, "cold", source, Uri.parse(uri), 0, false)) {
                log("FAIL cold=" + source);
                return;
            }
        }
        saved().edit().clear().apply();
        log("COLD_DONE");
    }

    private static boolean read(Activity activity, String run, String stage, String source,
                                Uri uri, int flags, boolean grant) {
        try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
            if (in == null) throw new IllegalStateException("resolver returned no stream");
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[4096];
            int count = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                count += n;
                if (count > 1048576) throw new IllegalStateException("not the small probe fixture");
                sha.update(buf, 0, n);
            }
            StringBuilder digest = new StringBuilder();
            for (byte b : sha.digest()) {
                digest.append(Character.forDigit((b >>> 4) & 15, 16));
                digest.append(Character.forDigit(b & 15, 16));
            }
            Log.i(TAG, "L1L5 " + run + " URI stage=" + stage + " source=" + source
                    + " bytes=" + count + " sha256=" + digest + " readFlag=" + ((flags & READ) != 0)
                    + " " + identity());
            return grant && count > 0;
        } catch (SecurityException | FileNotFoundException e) {
            Log.i(TAG, "L1L5 " + run + " URI stage=" + stage + " source=" + source
                    + " denied=" + e.getClass().getSimpleName() + " " + identity());
            return !grant;
        } catch (Exception e) {
            Log.e(TAG, "L1L5 " + run + " FAIL uri=" + source + " stage=" + stage, e);
            return false;
        }
    }

    private static void logModel(String run, String step, String role) {
        Log.i(TAG, "L1L5 " + run + " MODEL step=" + step + " role=" + role + " build=" + Build.MODEL
                + " property=" + prop("ro.product.model") + " " + identity());
    }

    public static final class Relay extends Activity {
        @Override protected void onCreate(Bundle b) {
            super.onCreate(b);
            Intent i = getIntent();
            String run = i.getStringExtra("run");
            String step = i.getStringExtra("step");
            if (run == null || !run.equals(prop(TOKEN))) {
                finish();
                return;
            }
            if ("warm".equals(step) || "model".equals(step)) {
                Log.i(TAG, "L1L5 " + run + " NORMAL step=" + step + " task=" + getTaskId()
                        + " flags=" + Integer.toHexString(i.getFlags()) + " " + identity());
                logModel(run, step, "remote");
                finish();
            } else {
                new Thread(() -> {
                    boolean ok = read(this, run, "relay", step, i.getData(), i.getFlags(), true);
                    if ("provider".equals(step)) {
                        ClipData clip = i.getClipData();
                        ok &= clip != null && read(this, run, "relay", "mediastore",
                                clip.getItemAt(0).getUri(), i.getFlags(), true);
                    }
                    if (!ok) Log.e(TAG, "L1L5 " + run + " FAIL relay_read=" + step);
                    runOnUiThread(this::finish);
                }, "l1l5-relay").start();
            }
        }
    }

    public abstract static class Document extends Activity {
        @Override protected void onCreate(Bundle state) {
            super.onCreate(state);
            report(getIntent(), "create");
        }

        @Override protected void onNewIntent(Intent intent) {
            super.onNewIntent(intent);
            setIntent(intent);
            report(intent, "new");
        }

        private void report(Intent intent, String event) {
            String run = intent.getStringExtra("run");
            if (run == null || !run.equals(prop(TOKEN))) {
                finish();
                return;
            }
            Log.i(TAG, "L1L5 " + run + " DOC step=" + intent.getStringExtra("step") + " event=" + event
                    + " task=" + getTaskId() + " flags=" + Integer.toHexString(intent.getFlags())
                    + " data=" + intent.getDataString() + " " + identity());
        }

        @Override protected void onPostResume() {
            super.onPostResume();
            getWindow().getDecorView().post(() -> {
                if (isFinishing()) return;
                if (this instanceof Never) finish();
                else if (!moveTaskToBack(true)) {
                    Log.e(TAG, "L1L5 " + getIntent().getStringExtra("run") + " FAIL move_document_back");
                    finish();
                }
            });
        }
    }

    public static final class Always extends Document { }
    public static final class Into extends Document { }
    public static final class IntoOther extends Document { }
    public static final class Never extends Document { }
}
