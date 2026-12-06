package com.elegy.container.update;

import android.content.Context;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.SystemClock;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class UpdateDownloader {
    public interface Listener {
        void progress(long bytes, long total);
        void retrying(int attempt);
        void complete(Uri apk);
        void failed(UpdateError code, String detail, long savedBytes);
    }

    interface Inspection {
        void ready(Uri cached, long saved, long total);
        void failed(UpdateError code, String detail, long saved);
    }

    private static final Executor WORKER = Executors.newSingleThreadExecutor();
    private static final Pattern RANGE = Pattern.compile("bytes ([0-9]+)-([0-9]+)/([0-9]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern UNSATISFIED = Pattern.compile("bytes \\*/([0-9]+)", Pattern.CASE_INSENSITIVE);

    private UpdateDownloader() {}

    static CancellationSignal inspect(Context context, UpdateManifest release, Executor callback, Inspection listener) {
        CancellationSignal cancel = new CancellationSignal();
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            try {
                UpdateCache cache = prepare(app, release);
                Uri cached = cache.cached(cancel);
                long saved = cache.saved();
                long total = cached == null ? cache.totalBytes : Files.size(cache.apk);
                callback.execute(() -> listener.ready(cached, saved, total));
            } catch (IOException | RuntimeException e) {
                UpdateError code = error(cancel, e);
                callback.execute(() -> listener.failed(code, detail(e, code), 0));
            }
        });
        return cancel;
    }

    public static CancellationSignal download(Context context, UpdateManifest release, Executor callback, Listener listener) {
        CancellationSignal cancel = new CancellationSignal();
        Context app = context.getApplicationContext();
        WORKER.execute(() -> {
            UpdateCache cache = null;
            try {
                cancel.throwIfCanceled();
                cache = prepare(app, release);
                Uri cached = cache.cached(cancel);
                Uri apk = cached != null ? cached : transfer(cache, cancel, callback, listener);
                callback.execute(() -> listener.complete(apk));
            } catch (IOException | RuntimeException e) {
                UpdateError code = error(cancel, e);
                long saved = cache == null ? 0 : cache.saved();
                callback.execute(() -> listener.failed(code, detail(e, code), saved));
            }
        });
        return cancel;
    }

    private static UpdateCache prepare(Context app, UpdateManifest release) throws IOException {
        UpdateHttp.pinnedUrl(release.apkUrl.toString());
        if (release.sha256 == null) throw UpdateError.MANIFEST_INVALID.failure("发布者未提供 SHA-256");
        UpdateCache cache = new UpdateCache(app, release);
        cache.loadPartial();
        return cache;
    }

    private static UpdateError error(CancellationSignal cancel, Exception e) {
        if (cancel.isCanceled()) return UpdateError.CANCELLED;
        return e instanceof UpdateError.Failure f ? f.code : UpdateError.CACHE_UNAVAILABLE;
    }

    private static String detail(Exception e, UpdateError code) {
        return e instanceof UpdateError.Failure f && f.code == code ? f.getMessage() : code.message;
    }

    /** Only connection and stream reads enter the reconnect loop. Disk and policy failures pass through. */
    private static final class NetworkFailure extends IOException {
        final IOException cause;
        NetworkFailure(IOException e) { super(e); cause = e; }
    }

    private static Uri transfer(UpdateCache cache, CancellationSignal cancel, Executor callback, Listener listener)
            throws IOException {
        cache.cleanOtherVersions(System.currentTimeMillis() - TimeUnit.DAYS.toMillis(1));
        int retries = 0;
        while (true) {
            cancel.throwIfCanceled();
            long offset = cache.saved();
            cache.checkSpace(cache.totalBytes - offset);
            HttpURLConnection conn = null;
            try {
                try {
                    conn = UpdateHttp.open(cache.release.apkUrl, UpdateFileProvider.MIME, cancel, offset, cache.validator());
                } catch (UpdateError.Failure e) {
                    throw e;
                } catch (IOException e) {
                    throw new NetworkFailure(e);
                }
                int status = conn.getResponseCode();
                if (status == 416 && offset > 0) {
                    Uri complete = recoverUnsatisfiedRange(cache, conn, offset, cancel);
                    if (complete != null) return complete;
                    continue;
                }
                if (status != 200 && status != 206) throw UpdateError.SERVER_UNREACHABLE.failure("HTTP " + status);
                if (copyResponse(cache, conn, status, offset, cancel, callback, listener)) {
                    return cache.verified(cache.part, cancel);
                }
                // A valid subrange may end before the requested remainder.
                continue;
            } catch (NetworkFailure e) {
                cancel.throwIfCanceled();
                if (retries == 3) throw UpdateError.network(cache.app, e.cause, UpdateError.DOWNLOAD_INTERRUPTED).failure();
                int attempt = ++retries;
                callback.execute(() -> listener.retrying(attempt));
            } finally {
                cancel.setOnCancelListener(null);
                if (conn != null) conn.disconnect();
            }
            backoff(cancel, retries);
        }
    }

    private static Uri recoverUnsatisfiedRange(UpdateCache cache, HttpURLConnection conn, long offset,
                                               CancellationSignal cancel) throws IOException {
        long expected = cache.totalBytes;
        String header = conn.getHeaderField("Content-Range");
        if (header != null) {
            Matcher range = UNSATISFIED.matcher(header);
            expected = range.matches() ? number(range.group(1)) : -1;
        }
        if (offset == expected && (cache.totalBytes < 0 || cache.totalBytes == offset)) {
            try {
                return cache.verified(cache.part, cancel);
            } catch (UpdateError.Failure e) {
                if (e.code != UpdateError.CHECKSUM_MISMATCH && e.code != UpdateError.PACKAGE_MISMATCH) throw e;
                // Verification discarded the corrupt candidate. The next request starts at byte zero.
                return null;
            }
        }
        cache.reset();
        return null;
    }

    private static long number(String value) {
        try { return Long.parseLong(value); } catch (NumberFormatException e) { return -1; }
    }

    private static boolean copyResponse(UpdateCache cache, HttpURLConnection conn, int status, long offset,
                                        CancellationSignal cancel, Executor callback, Listener listener) throws IOException {
        long length = conn.getContentLengthLong();
        boolean append = status == 206;
        long total, limit;
        if (append) {
            String header = conn.getHeaderField("Content-Range");
            Matcher range = RANGE.matcher(header == null ? "" : header);
            if (!range.matches()) throw invalidRange(cache);
            long start = number(range.group(1)), end = number(range.group(2));
            total = number(range.group(3));
            if (offset == 0 || start != offset || end < start || end >= total
                    || (length >= 0 && length != end - start + 1)
                    || (cache.totalBytes > 0 && total != cache.totalBytes)) throw invalidRange(cache);
            limit = end + 1;
        } else {
            cache.reset(); // Remove the old bytes before recording the replacement's validators.
            offset = 0;
            total = length >= 0 ? length : cache.release.sizeBytes;
            limit = total;
        }
        if (cache.release.sizeBytes > 0 && cache.release.sizeBytes != total) {
            cache.reset();
            throw UpdateError.CHECKSUM_MISMATCH.failure("文件长度与清单不一致");
        }
        cache.checkSpace(total - offset);
        cache.record(conn, total, append);
        return copyBody(cache, conn, offset, total, limit, append, cancel, callback, listener);
    }

    private static boolean copyBody(UpdateCache cache, HttpURLConnection conn, long offset, long total, long limit,
                                    boolean append, CancellationSignal cancel, Executor callback, Listener listener)
            throws IOException {
        long bytes = offset;
        long lastProgress = SystemClock.elapsedRealtime();
        callback.execute(() -> listener.progress(offset, total));
        InputStream body;
        try {
            body = conn.getInputStream();
        } catch (IOException e) { throw new NetworkFailure(e); }
        try (InputStream in = body;
             OutputStream out = Files.newOutputStream(cache.part, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                     append ? StandardOpenOption.APPEND : StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS)) {
            byte[] buffer = new byte[65536];
            while (true) {
                cancel.throwIfCanceled();
                int count;
                try { count = in.read(buffer); } catch (IOException e) { throw new NetworkFailure(e); }
                if (count < 0) break;
                if (limit >= 0 && count > limit - bytes) throw invalidRange(cache);
                if (total < 0) cache.checkSpace(count);
                try {
                    out.write(buffer, 0, count);
                } catch (IOException e) {
                    cache.checkSpace(Math.max(count, total - bytes));
                    throw e;
                }
                bytes += count;
                long now = SystemClock.elapsedRealtime();
                if (now - lastProgress >= 150) {
                    long progress = bytes;
                    callback.execute(() -> listener.progress(progress, total));
                    lastProgress = now;
                }
            }
        }
        if (limit >= 0 && bytes < limit) throw new NetworkFailure(new EOFException());
        long progress = bytes;
        callback.execute(() -> listener.progress(progress, total));
        return total < 0 || bytes == total;
    }

    private static UpdateError.Failure invalidRange(UpdateCache cache) throws IOException {
        cache.reset();
        return UpdateError.INVALID_RANGE.failure();
    }

    private static void backoff(CancellationSignal cancel, int attempt) {
        CountDownLatch wake = new CountDownLatch(1);
        cancel.setOnCancelListener(wake::countDown);
        try {
            wake.await(1L << (attempt - 1), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            cancel.cancel();
        } finally {
            cancel.setOnCancelListener(null);
        }
        cancel.throwIfCanceled();
    }
}
