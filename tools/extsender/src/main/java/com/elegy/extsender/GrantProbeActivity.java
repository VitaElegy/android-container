package com.elegy.extsender;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;

import java.io.FileOutputStream;
import java.io.OutputStream;

/** Independent UID that owns both a private provider fixture and a MediaStore image. */
public final class GrantProbeActivity extends Activity {
    private static final String TAG = "L1L5Fixture";
    private static final int READ = Intent.FLAG_GRANT_READ_URI_PERMISSION;
    // 128x128 pink/turquoise checkerboard. Keep the expected digest in the verifier.
    private static final String PNG = "iVBORw0KGgoAAAANSUhEUgAAAIAAAACACAIAAABMXPacAAABGUlEQVR42u3bsQkAIAxFwUxg7+pO40TWlm4gBCE2B9a/eFcGY/eRem3N1LN/fyEQAAACAQAgEAAAAgEAIBAAAAIBACAQAAACFQAI+ncfAAAAAgEAIBAAAAIBACAQAAACAQAgEAAAAlUACOoiBkAgAAAEAgBAIAAABAIAQCAAAAQCAEAgAP4HCOoiBgAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA/A8Q1EUMAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAD4H2DfRQyAfQAA7AMAYB8AAPsAANgHAMA+AAD2Afgf4CImEAAAAgEAIBAAAAIBACAQAAACAQAgEAAAAvkf4CIGAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAPO8faCzmVYppldkAAAAASUVORK5CYII=";

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String run = getIntent().getStringExtra("run");
        if (!GrantProbeProvider.valid(run)) {
            finish();
            return;
        }
        String operation = getIntent().getStringExtra("operation");
        new Thread(() -> {
            try {
                Intent result = execute(run, operation);
                runOnUiThread(() -> {
                    if (result != null) setResult(RESULT_OK, result);
                    finish();
                });
            } catch (Exception e) {
                Log.e(TAG, "FAIL run=" + run + " op=" + operation, e);
                runOnUiThread(this::finish);
            }
        }, "grant-fixture").start();
    }

    private Intent execute(String run, String operation) throws Exception {
        Uri provider = GrantProbeProvider.uri(run);
        SharedPreferences fixtures = getSharedPreferences("grant-fixtures", MODE_PRIVATE);
        String saved = fixtures.getString(run, null);
        Uri media = saved == null ? null : Uri.parse(saved);
        if ("seed".equals(operation)) {
            if (media != null) throw new IllegalStateException("fixture already exists");
            byte[] bytes = Base64.decode(PNG, Base64.DEFAULT);
            try (FileOutputStream out = new FileOutputStream(GrantProbeProvider.file(this, run))) {
                out.write(bytes);
            }
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, run + ".png");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/ContainerChecks");
            values.put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis());
            values.put(MediaStore.Images.Media.IS_PENDING, 1);
            media = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (media == null) throw new IllegalStateException("no MediaStore fixture");
            if (!fixtures.edit().putString(run, media.toString()).commit()) {
                getContentResolver().delete(media, null, null);
                throw new IllegalStateException("fixture state was not saved");
            }
            try (OutputStream out = getContentResolver().openOutputStream(media, "w")) {
                if (out == null) throw new IllegalStateException("no MediaStore output");
                out.write(bytes);
            }
            values.clear();
            values.put(MediaStore.Images.Media.IS_PENDING, 0);
            if (getContentResolver().update(media, values, null, null) != 1) {
                throw new IllegalStateException("fixture was not published");
            }
            Log.i(TAG, "SEEDED run=" + run);
        } else if ("revoke".equals(operation)) {
            if (media == null) throw new IllegalStateException("no fixture to revoke");
            revokeUriPermission(provider, READ);
            revokeUriPermission(media, READ);
            // Prove revocation did not delete the MediaStore data.
            try (var in = getContentResolver().openInputStream(media)) {
                if (in == null || in.read() != 0x89 || !GrantProbeProvider.file(this, run).isFile()) {
                    throw new IllegalStateException("fixture disappeared");
                }
            }
            Log.i(TAG, "REVOKED run=" + run);
        } else if ("cleanup".equals(operation)) {
            if (media != null) getContentResolver().delete(media, null, null);
            GrantProbeProvider.file(this, run).delete();
            fixtures.edit().remove(run).commit();
            Log.i(TAG, "CLEANED run=" + run);
        } else if (operation == null && media != null) {
            Intent result = new Intent().setDataAndType(provider, "image/png").addFlags(READ);
            result.setClipData(ClipData.newRawUri(null, media));
            return result;
        }
        return null;
    }
}
