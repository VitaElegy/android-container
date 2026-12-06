package com.elegy.container.update;

import static org.junit.Assert.*;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;

import com.elegy.container.BuildConfig;
import com.elegy.container.debug.LauncherActivity;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowAlertDialog;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.HttpURLConnection;
import java.net.SocketException;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class UpdaterTest {
    private static final byte[] APK = "test archive bytes".getBytes(StandardCharsets.UTF_8);
    private static final String APK_URL = "https://cdn.updates.example.com/release.apk";
    private static final String ETAG = "\"rev-2\"";
    private final ArrayBlockingQueue<Response> responses = new ArrayBlockingQueue<>(16);
    private final List<String> ranges = Collections.synchronizedList(new ArrayList<>());
    private final List<String> validators = Collections.synchronizedList(new ArrayList<>());
    private final List<String> urls = Collections.synchronizedList(new ArrayList<>());
    private Context app;
    private String json;
    private Path apk, part, meta;
    private Map<String, URLStreamHandler> handlers;
    private URLStreamHandler original;

    /** Scripted HTTP at the connection boundary. All parsing, retries, file IO and UI run normally. */
    private static class Response {
        final int status;
        final byte[] body;
        final long length;
        String contentRange, location;
        boolean disconnect;
        CountDownLatch reading, resume;

        Response(int status, byte[] body, long length) {
            this.status = status;
            this.body = body;
            this.length = length;
        }
        InputStream stream() {
            ByteArrayInputStream data = new ByteArrayInputStream(body);
            return new InputStream() {
                @Override public int read() { return data.read(); }
                @Override public int read(byte[] b, int off, int len) throws IOException {
                    if (data.available() == 0) {
                        if (reading != null) {
                            reading.countDown();
                            try {
                                if (!resume.await(5, TimeUnit.SECONDS)) throw new IOException("test wait expired");
                            } catch (InterruptedException e) { throw new IOException(e); }
                        }
                        if (disconnect) throw new SocketException("scripted disconnect");
                    }
                    return data.read(b, off, len);
                }
            };
        }
    }

    @Before @SuppressWarnings("unchecked")
    public void setup() throws Exception {
        app = RuntimeEnvironment.getApplication();
        Path dir = UpdateFileProvider.directory(app).toPath();
        Files.createDirectories(dir);
        apk = dir.resolve("update-2.apk");
        part = dir.resolve("update-2.apk.part");
        meta = dir.resolve("update-2.apk.meta");
        PackageInfo info = new PackageInfo();
        info.packageName = app.getPackageName();
        info.versionCode = 2;
        info.versionName = "0.2.0";
        Shadows.shadowOf(app.getPackageManager()).setPackageArchiveInfo(part.toString(), info);
        Shadows.shadowOf(app.getPackageManager()).setPackageArchiveInfo(apk.toString(), info);
        json = "{\"versionCode\":2,\"versionName\":\"0.2.0\",\"apkUrl\":\"" + APK_URL
                + "\",\"sha256\":\"" + sha() + "\",\"sizeBytes\":" + APK.length + ",\"changelog\":\"修复更新\"}";
        Field field = URL.class.getDeclaredField("handlers");
        field.setAccessible(true);
        handlers = (Map<String, URLStreamHandler>) field.get(null);
        original = handlers.put("https", new URLStreamHandler() {
            @Override protected URLConnection openConnection(URL url) {
                Response next = responses.poll();
                Response r = next == null ? new Response(503, new byte[0], 0) : next;
                urls.add(url.toString());
                return new HttpURLConnection(url) {
                    boolean logged;
                    public void connect() {}
                    public void disconnect() { if (r.resume != null) r.resume.countDown(); }
                    public boolean usingProxy() { return false; }
                    public int getResponseCode() {
                        if (!logged) {
                            ranges.add(getRequestProperty("Range"));
                            validators.add(getRequestProperty("If-Range"));
                            logged = true;
                        }
                        return r.status;
                    }
                    public long getContentLengthLong() { return r.length; }
                    public String getHeaderField(String field) {
                        return switch (field) {
                            case "ETag" -> ETAG;
                            case "Content-Range" -> r.contentRange;
                            case "Location" -> r.location;
                            default -> null;
                        };
                    }
                    public InputStream getInputStream() { return r.stream(); }
                };
            }
        });
    }

    @After public void restore() {
        if (original == null) handlers.remove("https");
        else handlers.put("https", original);
    }

    private static String sha() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(APK));
    }

    private void seed(byte[] bytes) throws Exception {
        Files.write(part, bytes);
        Properties p = new Properties();
        p.setProperty("url", APK_URL);
        p.setProperty("versionCode", "2");
        p.setProperty("sha256", sha());
        p.setProperty("etag", ETAG);
        p.setProperty("lastModified", "");
        p.setProperty("totalBytes", Integer.toString(APK.length));
        try (var out = Files.newOutputStream(meta)) { p.store(out, null); }
    }

    private Response partial(int start, int end) {
        byte[] body = Arrays.copyOfRange(APK, start, end + 1);
        Response r = new Response(206, body, body.length);
        r.contentRange = "bytes " + start + "-" + end + "/" + APK.length;
        return r;
    }

    private static class Result implements UpdateDownloader.Listener {
        final CountDownLatch done = new CountDownLatch(1);
        final List<Integer> retries = new ArrayList<>();
        final List<Long> progress = new ArrayList<>();
        UpdateError error;
        long saved;
        Uri uri;
        CancellationSignal cancel;
        public void progress(long bytes, long total) { progress.add(bytes); }
        public void retrying(int attempt) { retries.add(attempt); }
        public void complete(Uri uri) { this.uri = uri; done.countDown(); }
        public void failed(UpdateError error, String detail, long saved) {
            this.error = error; this.saved = saved; done.countDown();
        }
        Result await() throws Exception { assertTrue("download timed out", done.await(12, TimeUnit.SECONDS)); return this; }
    }

    private Result download() throws Exception {
        Result r = new Result();
        r.cancel = UpdateDownloader.download(app, UpdateManifest.parse(json), Runnable::run, r);
        return r;
    }

    private Result success() throws Exception {
        Result r = download().await();
        assertNull(r.error);
        assertEquals(apk.toFile(), UpdateFileProvider.resolve(app, r.uri));
        assertArrayEquals(APK, Files.readAllBytes(apk));
        assertFalse(Files.exists(part));
        assertFalse(Files.exists(meta));
        return r;
    }

    @Test public void buildPinIgnoresOldPreferenceAndRejectsForeignHostsAndDowngrade() throws Exception {
        app.getSharedPreferences("update_prefs", 0).edit().putString("url", "https://other.test").commit();
        assertTrue(BuildConfig.UPDATE_SERVER_PINNED);
        assertEquals("https://updates.example.com/android-container/latest.json", new UpdateConfig(app).url());
        assertEquals(APK_URL, UpdateManifest.parse(json).apkUrl.toString());
        for (String bad : List.of("https://updates.example.com.attacker.test", "https://notupdates.example.com", "http://updates.example.com",
                "http://localhost", "https://updates.example.com@other.test", "https://other.test@updates.example.com")) {
            assertThrows(IOException.class, () -> UpdateManifest.parse(json.replace(APK_URL, bad)));
        }
        Response redirect = new Response(302, new byte[0], 0);
        redirect.location = "https://foreign.test/trap";
        responses.add(redirect);
        assertEquals(UpdateError.MANIFEST_INVALID, download().await().error);
        assertEquals(List.of(APK_URL), urls);
    }

    @Test public void resumes206AcrossMultipleRanges() throws Exception {
        seed(Arrays.copyOf(APK, 3));
        responses.add(partial(3, 6));
        responses.add(partial(7, APK.length - 1));
        Result r = success();
        assertEquals(List.of("bytes=3-", "bytes=7-"), ranges);
        assertEquals(List.of(ETAG, ETAG), validators);
        assertEquals(Long.valueOf(3), r.progress.get(0));
        assertEquals(Long.valueOf(APK.length), r.progress.get(r.progress.size() - 1));
    }

    @Test public void full200ReplacesPartial() throws Exception {
        seed(new byte[]{99, 99});
        responses.add(new Response(200, APK, APK.length));
        success();
        assertEquals(List.of("bytes=2-"), ranges);
    }

    @Test public void complete416VerifiesWithoutRedownload() throws Exception {
        seed(APK);
        Response r = new Response(416, new byte[0], 0);
        r.contentRange = "bytes */" + APK.length;
        responses.add(r);
        success();
        assertEquals(List.of("bytes=" + APK.length + "-"), ranges);
    }

    @Test public void corruptComplete416RestartsWithoutRange() throws Exception {
        seed(new byte[APK.length]);
        responses.add(new Response(416, new byte[0], 0));
        responses.add(new Response(200, APK, APK.length));
        success();
        assertEquals(Arrays.asList("bytes=" + APK.length + "-", null), ranges);
    }

    @Test public void short416RestartsWithoutRange() throws Exception {
        seed(Arrays.copyOf(APK, 4));
        responses.add(new Response(416, new byte[0], 0));
        responses.add(new Response(200, APK, APK.length));
        success();
        assertEquals(Arrays.asList("bytes=4-", null), ranges);
    }

    @Test public void disconnectRetriesUsingBytesActuallyWritten() throws Exception {
        Response first = new Response(200, Arrays.copyOf(APK, 5), APK.length);
        first.disconnect = true;
        responses.add(first);
        responses.add(partial(5, APK.length - 1));
        assertEquals(List.of(1), success().retries);
        assertEquals(Arrays.asList(null, "bytes=5-"), ranges);
        assertEquals(Arrays.asList(null, ETAG), validators);
    }

    @Test public void shortReadsExhaustThreeRetriesAndKeepSidecar() throws Exception {
        responses.add(new Response(200, Arrays.copyOf(APK, 2), APK.length));
        for (int i = 0; i < 3; i++) {
            Response r = new Response(206, new byte[0], APK.length - 2);
            r.contentRange = "bytes 2-" + (APK.length - 1) + "/" + APK.length;
            responses.add(r);
        }
        Result r = download().await();
        assertTrue(r.error == UpdateError.DOWNLOAD_INTERRUPTED || r.error == UpdateError.NETWORK_OFFLINE);
        assertEquals(List.of(1, 2, 3), r.retries);
        assertEquals(2, r.saved);
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(meta)) { p.load(in); }
        assertEquals(APK_URL, p.getProperty("url"));
        assertEquals(sha(), p.getProperty("sha256"));
        assertEquals(ETAG, p.getProperty("etag"));
        assertEquals("", p.getProperty("lastModified"));
        assertEquals("2", p.getProperty("versionCode"));
        assertEquals(Integer.toString(APK.length), p.getProperty("totalBytes"));
        responses.add(partial(2, APK.length - 1));
        success();
    }

    @Test public void cancelPreservesPartialAndResumes() throws Exception {
        Response r = new Response(200, Arrays.copyOf(APK, 5), APK.length);
        r.reading = new CountDownLatch(1); r.resume = new CountDownLatch(1);
        responses.add(r);
        Result result = download();
        assertTrue(r.reading.await(4, TimeUnit.SECONDS));
        result.cancel.cancel();
        assertEquals(UpdateError.CANCELLED, result.await().error);
        assertEquals(5, result.saved);
        assertTrue(Files.isRegularFile(meta));
        responses.add(partial(5, APK.length - 1));
        success();
    }

    @Test public void wrongDigestDeletesFiles() throws Exception {
        responses.add(new Response(200, new byte[APK.length], APK.length));
        assertEquals(UpdateError.CHECKSUM_MISMATCH, download().await().error);
        assertFalse(Files.exists(meta) || Files.exists(part) || Files.exists(apk));
    }

    @Test public void invalid206IsNeverAppended() throws Exception {
        seed(Arrays.copyOf(APK, 4));
        responses.add(partial(3, APK.length - 1));
        assertEquals(UpdateError.INVALID_RANGE, download().await().error);
        assertFalse(Files.exists(part) || Files.exists(meta));
    }

    @Test public void redirectKeepsRangeAndLastModifiedValidator() throws Exception {
        seed(Arrays.copyOf(APK, 3));
        String date = "Wed, 21 Oct 2015 07:28:00 GMT";
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(meta)) { p.load(in); }
        p.setProperty("etag", "");
        p.setProperty("lastModified", date);
        try (var out = Files.newOutputStream(meta)) { p.store(out, null); }
        Response redirect = new Response(307, new byte[0], 0);
        redirect.location = "https://updates.example.com/redirected.apk";
        responses.add(redirect);
        responses.add(partial(3, APK.length - 1));
        success();
        assertEquals(List.of(APK_URL, redirect.location), urls);
        assertEquals(List.of("bytes=3-", "bytes=3-"), ranges);
        assertEquals(List.of(date, date), validators);
    }

    @Test public void mismatchedSidecarDoesNotSendRange() throws Exception {
        seed(new byte[]{1, 2, 3});
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(meta)) { p.load(in); }
        p.setProperty("sha256", "00".repeat(32));
        try (var out = Files.newOutputStream(meta)) { p.store(out, null); }
        responses.add(new Response(200, APK, APK.length));
        success();
        assertEquals(Collections.singletonList(null), ranges);
    }

    @Test public void packageMismatchClearsVerifiedDigestCandidate() throws Exception {
        PackageInfo wrong = new PackageInfo();
        wrong.packageName = app.getPackageName();
        wrong.versionCode = 3;
        Shadows.shadowOf(app.getPackageManager()).setPackageArchiveInfo(part.toString(), wrong);
        responses.add(new Response(200, APK, APK.length));
        assertEquals(UpdateError.PACKAGE_MISMATCH, download().await().error);
        assertFalse(Files.exists(apk) || Files.exists(part) || Files.exists(meta));
    }

    @Test public void preflightReclaimsOtherVersionsBeforeReportingMissingSpace() throws Exception {
        Path stale = apk.resolveSibling("update-1.apk");
        Files.write(stale, APK);
        json = json.replace("\"sizeBytes\":" + APK.length, "\"sizeBytes\":" + Long.MAX_VALUE);
        assertEquals(UpdateError.INSUFFICIENT_STORAGE, download().await().error);
        assertFalse(Files.exists(stale));
        assertTrue(urls.isEmpty());
    }

    @Test public void launch404LeavesLauncherUsableAndManualCheckCanRecover() throws Exception {
        responses.add(new Response(404, new byte[0], 0));
        var controller = Robolectric.buildActivity(LauncherActivity.class).setup();
        try {
            pumpUntil(() -> urls.size() == 1);
            assertNull(ShadowAlertDialog.getLatestAlertDialog());
            manifest(json);
            // The launch button is a styled TextView.
            ArrayList<View> views = new ArrayList<>();
            controller.get().getWindow().getDecorView().findViewsWithText(views, "更新", View.FIND_VIEWS_WITH_TEXT);
            assertEquals(1, views.size());
            assertTrue(views.get(0).performClick());
            awaitAction("立即更新");
            assertEquals(2, urls.size());
        } finally { controller.pause().stop().destroy(); }
    }

    private void manifest(String value) {
        byte[] body = value.getBytes(StandardCharsets.UTF_8);
        responses.add(new Response(200, body, body.length));
    }

    private static Button button(View view, String text) {
        if (view instanceof Button b && text.contentEquals(b.getText()) && b.getVisibility() == View.VISIBLE) return b;
        if (view instanceof ViewGroup g) {
            for (int i = 0; i < g.getChildCount(); i++) {
                Button b = button(g.getChildAt(i), text);
                if (b != null) return b;
            }
        }
        return null;
    }

    private static void pumpUntil(BooleanSupplier condition) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        do {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (condition.getAsBoolean()) return;
            Thread.sleep(10);
        } while (System.nanoTime() < until);
        fail("timed out waiting for UI");
    }

    private static Button awaitAction(String label) throws Exception {
        pumpUntil(() -> {
            AlertDialog d = ShadowAlertDialog.getLatestAlertDialog();
            return d != null && d.isShowing() && button(d.getWindow().getDecorView(), label) != null;
        });
        return button(ShadowAlertDialog.getLatestAlertDialog().getWindow().getDecorView(), label);
    }

    @Test public void launcherCachedInstallResumesExactlyOnceOnPermissionReturn() throws Exception {
        Files.write(apk, APK);
        manifest(json);
        var controller = Robolectric.buildActivity(LauncherActivity.class).setup();
        try {
            Shadows.shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(false);
            awaitAction("立即安装").performClick();
            var activity = Shadows.shadowOf((Activity) controller.get());
            Intent settings = activity.getNextStartedActivity();
            assertEquals(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, settings.getAction());
            controller.pause();
            Shadows.shadowOf(app.getPackageManager()).setCanRequestPackageInstalls(true);
            controller.resume();
            Intent install = activity.getNextStartedActivity();
            assertEquals(Intent.ACTION_VIEW, install.getAction());
            assertEquals(apk.toFile(), UpdateFileProvider.resolve(app, install.getData()));
            assertTrue((install.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0);
            controller.pause().resume();
            assertNull(activity.getNextStartedActivity());
            assertEquals(List.of(BuildConfig.DEFAULT_UPDATE_URL), urls);
        } finally { controller.pause().stop().destroy(); }
    }

    @Test public void forcedReleaseIgnoresSkipAndStartsDownload() throws Exception {
        new UpdateConfig(app).skip(UpdateManifest.parse(json));
        manifest(json.replace("\"versionCode\"", "\"forceUpdate\":true,\"versionCode\""));
        responses.add(new Response(404, new byte[0], 0));
        var controller = Robolectric.buildActivity(LauncherActivity.class).setup();
        try {
            Button browser = awaitAction("浏览器下载");
            AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
            assertFalse(Shadows.shadowOf(dialog).isCancelable());
            browser.performClick();
            Intent intent = Shadows.shadowOf((Activity) controller.get()).getNextStartedActivity();
            assertEquals(Intent.ACTION_VIEW, intent.getAction());
            assertEquals(APK_URL, intent.getDataString());
            assertEquals(List.of(BuildConfig.DEFAULT_UPDATE_URL, APK_URL), urls);
        } finally { controller.pause().stop().destroy(); }
    }
}
