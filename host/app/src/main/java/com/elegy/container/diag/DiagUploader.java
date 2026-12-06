package com.elegy.container.diag;

import com.elegy.container.BuildConfig;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;
import javax.net.ssl.SSLException;

/** Synchronous transport. Call only on a worker thread following a user action. */
public final class DiagUploader {
    public static final class Result {
        public final boolean ok;
        public final String message, receiptId;
        Result(boolean ok, String message, String receipt) {
            this.ok = ok;
            this.message = message;
            this.receiptId = receipt;
        }
    }
    private final DiagStore store;
    private final String endpoint, token;
    interface ConnectionFactory { HttpURLConnection open(URI target) throws IOException; }
    private final ConnectionFactory connections;

    public DiagUploader(DiagStore store) {
        this(store, BuildConfig.DIAG_UPLOAD_URL, BuildConfig.DIAG_UPLOAD_TOKEN);
    }
    DiagUploader(DiagStore store, String endpoint, String token) {
        this(store, endpoint, token, uri -> (HttpURLConnection) uri.toURL().openConnection());
    }
    DiagUploader(DiagStore store, String endpoint, String token, ConnectionFactory connections) {
        this.connections = connections;
        this.store = store;
        this.endpoint = endpoint;
        this.token = token;
    }

    static void checkTarget(URI pinned, URI target) {
        String h = target.getHost();
        String base = pinned.getHost();
        if (h == null || base == null || target.getRawUserInfo() != null || target.getFragment() != null)
            throw new SecurityException("上传地址无效");
        h = h.toLowerCase(Locale.ROOT);
        base = base.toLowerCase(Locale.ROOT);
        boolean loopback = base.equals("127.0.0.1") || base.equals("localhost");
        boolean allowedHost = h.equals(base) || (!loopback && h.endsWith("." + base));
        boolean https = "https".equalsIgnoreCase(target.getScheme());
        boolean localHttp = loopback && h.equals(base) && "http".equalsIgnoreCase(pinned.getScheme())
                && "http".equalsIgnoreCase(target.getScheme()) && pinned.getPort() == target.getPort();
        if (!allowedHost || !(https || localHttp)) throw new SecurityException("上传地址未通过主机校验");
    }

    public Result upload(DiagReport report) {
        String reason = "网络连接失败";
        try {
            URI pinned = URI.create(endpoint);
            checkTarget(pinned, pinned);
            byte[] plain = report.toJson().toString().getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream zipped = new ByteArrayOutputStream();
            try (GZIPOutputStream gz = new GZIPOutputStream(zipped)) { gz.write(plain); }
            byte[] compressed = zipped.toByteArray();
            boolean gzip = true;
            for (int attempt = 0; attempt < 3; attempt++) {
                if (attempt > 0) Thread.sleep(1000L << (attempt - 1));
                try {
                    Reply reply = post(pinned, report, gzip ? compressed : plain, gzip);
                    if (gzip && (reply.status == 415 || reply.status == 400)) {
                        gzip = false;
                        reply = post(pinned, report, plain, false);
                    }
                    if (reply.status >= 200 && reply.status < 300) {
                        try {
                            store.markUploaded(report.reportId, reply.receipt);
                        } catch (IOException e) {
                            return new Result(true, "服务器已接收，本地状态写入失败", reply.receipt);
                        }
                        return new Result(true, "已上传" + (reply.receipt.isEmpty() ? "" : " · 回执 " + reply.receipt),
                                reply.receipt);
                    }
                    reason = "服务器返回 HTTP " + reply.status;
                    if (reply.status < 500 && reply.status != 408 && reply.status != 429) break;
                } catch (SSLException e) {
                    reason = "安全连接失败";
                    break;
                } catch (IOException e) {
                    reason = "网络连接失败 · " + e.getClass().getSimpleName();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            reason = "上传已中断";
        } catch (SecurityException | IllegalArgumentException e) {
            reason = "上传地址未通过安全校验";
        } catch (IOException | JSONException e) {
            reason = "日志编码失败";
        }
        try { store.updateStatus(report.reportId, DiagReport.UploadStatus.FAILED, ""); }
        catch (IOException e) { reason += "，本地状态写入失败"; }
        return new Result(false, reason, "");
    }

    private static final class Reply {
        final int status;
        final String receipt;
        Reply(int status, String receipt) { this.status = status; this.receipt = receipt; }
    }

    private Reply post(URI pinned, DiagReport report, byte[] body, boolean gzip) throws IOException {
        URI target = pinned;
        for (int hop = 0; hop < 4; hop++) {
            checkTarget(pinned, target);
            HttpURLConnection c = connections.open(target);
            try {
                c.setInstanceFollowRedirects(false);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setConnectTimeout(5000);
                c.setReadTimeout(5000);
                c.setFixedLengthStreamingMode(body.length);
                c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                if (gzip) c.setRequestProperty("Content-Encoding", "gzip");
                if (!token.isEmpty()) c.setRequestProperty("X-Diag-Token", token);
                c.setRequestProperty("X-Report-Id", report.reportId);
                c.setRequestProperty("X-Container-Version", BuildConfig.VERSION_NAME);
                try (OutputStream out = c.getOutputStream()) { out.write(body); }
                int status = c.getResponseCode();
                if (status == 307 || status == 308) {
                    String location = c.getHeaderField("Location");
                    if (location == null) return new Reply(status, "");
                    target = target.resolve(location);
                    continue;
                }
                String receipt = status >= 200 && status < 300 ? receipt(c) : "";
                return new Reply(status, receipt);
            } finally {
                c.disconnect();
            }
        }
        throw new SecurityException("上传重定向过多");
    }

    private String receipt(HttpURLConnection c) {
        try (InputStream in = c.getInputStream()) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            byte[] buf = new byte[512];
            int size;
            while (body.size() <= 4096 && (size = in.read(buf)) != -1) body.write(buf, 0, size);
            if (body.size() > 4096) return "";
            JSONObject o = new JSONObject(body.toString("UTF-8"));
            String id = o.optString("id");
            if (!token.isEmpty()) id = id.replace(token, "[已隐藏]");
            return o.optBoolean("ok") ? DiagRedactor.scrub(id) : "";
        } catch (IOException | JSONException ignored) {
            return "";
        }
    }
}
