package com.elegy.container.update;

import android.os.CancellationSignal;
import com.elegy.container.BuildConfig;

import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Locale;

/** Every request, including each redirect, is checked against the original build-time host. */
final class UpdateHttp {
    private UpdateHttp() {}

    static URL pinnedUrl(String value) throws IOException {
        try {
            URL pin = UpdateManifest.httpUrl(BuildConfig.DEFAULT_UPDATE_URL);
            URL target = UpdateManifest.httpUrl(value);
            String host = target.getHost().toLowerCase(Locale.ROOT);
            String root = pin.getHost().toLowerCase(Locale.ROOT);
            boolean local = root.equals("127.0.0.1") || root.equals("localhost");
            if (!host.equals(root) && (local || !host.endsWith("." + root))) {
                throw new IOException("地址不在固定更新域名内");
            }
            if (!target.getProtocol().equals("https") && !(local && pin.getProtocol().equals("http"))) {
                throw new IOException("更新连接需要 HTTPS");
            }
            return target;
        } catch (IOException e) {
            throw UpdateError.MANIFEST_INVALID.failure(e.getMessage());
        }
    }

    static HttpURLConnection open(URL url, String accept, CancellationSignal cancel,
                                  long offset, String validator) throws IOException {
        return open(url, accept, cancel, offset, validator, "GET");
    }

    /** Optional hint for older manifests. Some origins do not implement HEAD. */
    static long sizeOf(URL apk) {
        HttpURLConnection conn = null;
        try {
            conn = open(apk, UpdateFileProvider.MIME, null, 0, null, "HEAD");
            return conn.getResponseCode() == 200 ? conn.getContentLengthLong() : -1;
        } catch (IOException | RuntimeException ignored) {
            return -1;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static HttpURLConnection open(URL url, String accept, CancellationSignal cancel,
                                          long offset, String validator, String method) throws IOException {
        for (int redirects = 0; redirects <= 5; redirects++) {
            url = pinnedUrl(url.toExternalForm());
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            boolean success = false;
            try {
                conn.setRequestMethod(method);
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(20_000);
                conn.setUseCaches(false);
                conn.setRequestProperty("Accept", accept);
                conn.setRequestProperty("Accept-Encoding", "identity");
                if (offset > 0) {
                    conn.setRequestProperty("Range", "bytes=" + offset + "-");
                    if (validator != null) conn.setRequestProperty("If-Range", validator);
                }
                if (cancel != null) {
                    cancel.setOnCancelListener(conn::disconnect);
                    cancel.throwIfCanceled();
                }
                int status = conn.getResponseCode();
                if (status != 301 && status != 302 && status != 303 && status != 307 && status != 308) {
                    success = true;
                    return conn;
                }
                String location = conn.getHeaderField("Location");
                if (location == null) throw UpdateError.MANIFEST_INVALID.failure("重定向缺少地址");
                URL next;
                try {
                    next = pinnedUrl(new URL(url, location).toExternalForm());
                } catch (MalformedURLException e) {
                    throw UpdateError.MANIFEST_INVALID.failure("重定向地址无效");
                }
                if (url.getProtocol().equals("https") && next.getProtocol().equals("http")) {
                    throw UpdateError.MANIFEST_INVALID.failure("重定向拒绝 HTTPS 降级");
                }
                url = next;
            } finally {
                if (!success) {
                    if (cancel != null) cancel.setOnCancelListener(null);
                    conn.disconnect();
                }
            }
        }
        throw UpdateError.MANIFEST_INVALID.failure("重定向次数过多");
    }
}
