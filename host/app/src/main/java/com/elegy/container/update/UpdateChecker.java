package com.elegy.container.update;

import android.content.Context;
import com.elegy.container.BuildConfig;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

public final class UpdateChecker {
    public enum Status { UPDATE_AVAILABLE, UP_TO_DATE, ERROR }

    public static final class CheckResult {
        public final Status status;
        public final UpdateManifest manifest;
        public final UpdateError error;
        public final String message;

        private CheckResult(Status status, UpdateManifest manifest, UpdateError error, String message) {
            this.status = status;
            this.manifest = manifest;
            this.error = error;
            this.message = message;
        }
    }

    private UpdateChecker() {}

    public static void check(Context context, Executor worker, Executor callback, Consumer<CheckResult> listener) {
        Context app = context.getApplicationContext();
        worker.execute(() -> {
            CheckResult result = fetch(app);
            callback.execute(() -> listener.accept(result));
        });
    }

    private static CheckResult fetch(Context app) {
        HttpURLConnection conn = null;
        try {
            conn = UpdateHttp.open(UpdateHttp.pinnedUrl(BuildConfig.DEFAULT_UPDATE_URL), "application/json", null, 0, null);
            int status = conn.getResponseCode();
            if (status != 200) throw UpdateError.SERVER_UNREACHABLE.failure("HTTP " + status);
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    if (data.size() + count > 1024 * 1024) throw UpdateError.MANIFEST_INVALID.failure("清单超过 1 MiB");
                    data.write(buffer, 0, count);
                }
            }
            UpdateManifest release;
            try {
                String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data.toByteArray())).toString();
                release = UpdateManifest.parse(json);
            } catch (IOException | RuntimeException e) {
                throw UpdateError.MANIFEST_INVALID.failure(String.valueOf(e.getMessage()));
            }
            boolean newer = release.versionCode > BuildConfig.VERSION_CODE
                    && (!release.inferredCode || release.versionCode > UpdateManifest.semanticCode(BuildConfig.VERSION_NAME));
            return new CheckResult(newer ? Status.UPDATE_AVAILABLE : Status.UP_TO_DATE, release, null,
                    newer ? "有可用更新" : "已是最新版本");
        } catch (UpdateError.Failure e) {
            return new CheckResult(Status.ERROR, null, e.code, e.getMessage());
        } catch (IOException e) {
            UpdateError error = UpdateError.network(app, e, UpdateError.SERVER_UNREACHABLE);
            return new CheckResult(Status.ERROR, null, error, error.message);
        } catch (RuntimeException e) {
            return new CheckResult(Status.ERROR, null, UpdateError.SERVER_UNREACHABLE, UpdateError.SERVER_UNREACHABLE.message);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }
}
