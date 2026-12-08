package com.elegy.container.diag;

import static org.junit.Assert.*;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Bundle;
import android.os.Process;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.stub.BaseStubProvider;
import com.elegy.container.stub.slot.P0Provider;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowBinder;
import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPInputStream;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class DiagPipelineTest {
    private Context app;
    private DiagStore store;
    private static final String MAIL = "private@example.org";
    private static final String KEY = "1234567890abcdef1234567890abcdef";
    private static final String MOCK_PHONE = "141" + "0".repeat(8);

    @Before public void setup() throws Exception {
        app = RuntimeEnvironment.getApplication();
        store = new DiagStore(app);
        store.clearAll();
    }

    private DiagReport report(DiagStage stage, long when, int slot) throws Exception {
        return DiagReport.fromJson(new JSONObject().put("reportId", UUID.randomUUID().toString())
                .put("createdAtMs", when).put("stage", stage.name()).put("slot", slot)
                .put("generation", 1).put("pid", 101 + slot).put("guestPkg", "guest")
                .put("processName", "host:p" + slot).put("summary", MAIL));
    }

    // Wire fixture uses the debuggerd schema including a thread-map entry, frame and private dumps.
    private static byte[] tombstone() {
        return java.util.HexFormat.of().parseHex(
                "302a5220080b1207534947534547561801220b534547565f4d4150455252400148edd902"
                + "721661626f727420746f6b656e3d736b2d7072697661746582014d082a1249082a120c52"
                + "656e646572546872656164222808bc15220a67756573745f696e6974280832152f646174"
                + "612f6170702f6c696267756573742e736f2a0d68696464656e2d6d656d6f727992010b68"
                + "696464656e2d6c6f6773");
    }

    @Test public void decodesCrashingThreadAndSkipsRawMemoryAndLogs() throws Exception {
        String trace = ExitTrace.read(new ByteArrayInputStream(tombstone())).text;
        for (String value : new String[]{"SIGSEGV(11)", "SEGV_MAPERR(1)", "0xaced",
                "Abort message: abort", "RenderThread", "pc abc", "/data/app/libguest.so", "guest_init+8"})
            assertTrue(trace, trace.contains(value));
        assertFalse(trace.contains("hidden-"));
        assertFalse(trace.contains("sk-private"));
        byte[] malformed = java.util.Arrays.copyOf(tombstone(), tombstone().length + 12);
        java.util.Arrays.fill(malformed, tombstone().length, malformed.length, (byte) 0xff);
        assertEquals(trace, ExitTrace.read(new ByteArrayInputStream(malformed)).text);
    }

    @Test public void textTraceIsRedactedAndBothByteLimitsHold() throws Exception {
        String line = "ANR at " + MAIL + " 诊断\n";
        byte[] bytes = line.repeat(4000).getBytes(StandardCharsets.UTF_8);
        ByteArrayInputStream stream = new ByteArrayInputStream(bytes);
        String trace = ExitTrace.read(stream).text;
        assertTrue(trace.startsWith("ANR at "));
        assertFalse(trace.contains(MAIL));
        assertFalse(trace.contains("�"));
        assertTrue(trace.getBytes(StandardCharsets.UTF_8).length <= ExitTrace.TEXT_LIMIT);
        assertEquals(bytes.length - ExitTrace.RAW_LIMIT, stream.available());
    }

    @Test public void deathConsumesOnlyMatchingCheckpointAfterPublication() throws Exception {
        DiagReport base = report(DiagStage.SLOT_DEATH, 400, 0);
        org.json.JSONArray hs = new org.json.JSONArray().put(new DiagBreadcrumb(200, "host:hs",
                DiagStage.ACTIVITY_LAUNCH, "DISPATCH", "", true).toJson());
        DiagReport death = DiagReport.fromJson(base.toJson().put("breadcrumbs", hs));
        org.json.JSONArray slotSteps = new org.json.JSONArray();
        for (int t : new int[]{100, 300}) slotSteps.put(new DiagBreadcrumb(t, "host:p0",
                DiagStage.ACTIVITY_LAUNCH, "DECODE", MAIL, true).toJson());
        JSONObject map = new JSONObject();
        for (int i = 0; i < 20; i++) map.put("proxy" + i, "OK");
        JSONObject ck = death.toJson().put("proxyStatus", map).put("breadcrumbs", slotSteps);
        store.saveCheckpoint(ck);
        store.saveCheckpoint(ck.put("generation", 2));
        Path dir = app.getFilesDir().toPath().resolve("diag_reports");
        Path first = dir.resolve(".ckpt_slot_0_gen_1.json");
        assertTrue(store.listRecent().isEmpty());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first)));
        DiagReport wrongPid = DiagReport.fromJson(death.toJson().put("pid", 777)
                .put("reportId", UUID.randomUUID().toString()));
        assertTrue(store.saveDeath(wrongPid).proxyStatus.isEmpty());
        assertTrue(Files.exists(first));
        store.saveDeath(death);
        assertFalse(Files.exists(first));
        assertTrue(Files.exists(dir.resolve(".ckpt_slot_0_gen_2.json")));
        DiagReport saved = store.getById(death.reportId);
        assertEquals(20, saved.proxyStatus.size());
        assertEquals(3, saved.breadcrumbs.size());
        assertEquals(100, saved.breadcrumbs.get(0).timestampMs);
        assertEquals("host:hs", saved.breadcrumbs.get(1).processName);
        assertEquals(300, saved.breadcrumbs.get(2).timestampMs);
        assertFalse(saved.toJson().toString().contains(MAIL));
    }

    @Test public void selfExitRetainsNumericStatusAcrossPidReuse() throws Exception {
        ActivityManager am = app.getSystemService(ActivityManager.class);
        String process = app.getPackageName() + ":p1";
        for (long when : new long[]{1100, 900, 1150}) {
            android.app.ApplicationExitInfo info = org.robolectric.shadows.ShadowActivityManager
                    .ApplicationExitInfoBuilder.newBuilder().setPid(301)
                    .setProcessName(when == 1150 ? process + "other" : process)
                    .setReason(android.app.ApplicationExitInfo.REASON_EXIT_SELF)
                    .setTimestamp(when).setStatus(when == 1100 ? 9 : 123).build();
            Shadows.shadowOf(am).addApplicationExitInfo(info);
        }
        JSONObject exit = new JSONObject();
        SlotExitInfo.collect(app, 1, 301, 1000, 1200, exit);
        assertEquals("REASON_EXIT_SELF", exit.getString("exitReason"));
        assertEquals("9", exit.getString("exitStatus"));
    }

    @Test public void systemTextProtectsNetworkDataWithoutLosingNativeSymbols() {
        String clean = DiagRedactor.scrubSystemText("192.0.2.10 2001:db8::42 aa:bb:cc:dd:ee:ff "
                + "https://server.invalid/private ssid=\"Office Net\" lat=31.224 "
                + "std::vector<int>::size()");
        for (String sensitive : new String[]{"192.0.2.10", "2001:db8::42", "aa:bb:",
                "server.invalid", "Office", "31.224"}) assertFalse(clean, clean.contains(sensitive));
        assertTrue(clean.contains("std::vector<int>::size()"));
    }

    @Test public void exitRecordIncludesStatusMemoryAndTraceInStoredReportAndDialog() throws Exception {
        long now = System.currentTimeMillis();
        ActivityManager am = app.getSystemService(ActivityManager.class);
        android.app.ApplicationExitInfo record = org.robolectric.shadows.ShadowActivityManager
                .ApplicationExitInfoBuilder.newBuilder().setPid(131).setProcessName(app.getPackageName() + ":p0")
                .setReason(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE).setStatus(0)
                .setTimestamp(now).setPss(18000).setRss(31000).setDescription(MAIL)
                .setTraceInputStream(new ByteArrayInputStream(tombstone())).build();
        Shadows.shadowOf(am).addApplicationExitInfo(record);
        DiagRecorder.slotDied(app, "guest", 0, 1, 131, now - 1000);
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        List<DiagReport> reports;
        while ((reports = store.listRecent()).isEmpty() && System.nanoTime() < until) Thread.sleep(30);
        assertEquals(1, reports.size());
        DiagReport r = reports.get(0);
        assertEquals("REASON_CRASH_NATIVE", r.exitReason);
        assertEquals("SIGSEGV(11)", r.exitStatus);
        assertEquals(0, r.exitStatusRaw);
        assertTrue(r.summary.contains(r.exitReason + " / " + r.exitStatus));
        assertEquals(18000, r.exitPssKb);
        assertEquals(31000, r.exitRssKb);
        assertTrue(r.exitTrace.contains("libguest.so"));
        assertFalse(r.exitDescription.contains(MAIL));
        assertTrue(DiagErrorDialog.details(r).contains(r.exitTrace));
    }

    @Test public void redactsSecretsAndPreservesDiagnosticFrames() {
        String text = "amap.web.key=\"private-key\" ?key=" + KEY
                + "\nX-Diag-Token: secret-value\nAuthorization: Basic verysecret"
                + "\nBearer opaque123\nCookie: sid=abc; auth=xyz\nSet-Cookie: session=abc"
                + "\n_c_slot_token=slotsecret +86" + MOCK_PHONE + " " + MAIL + "\nat guest.App.onCreate(App.java:3)";
        String clean = DiagRedactor.scrub(text);
        for (String secret : new String[]{KEY, "private-key", "secret-value", "verysecret", "opaque123",
                "sid=", "auth=", "session=", "slotsecret", MOCK_PHONE, MAIL}) assertFalse(clean.contains(secret));
        assertTrue(clean.contains("App.java:3"));
    }

    @Test public void ringAndProxyStatusSurviveRoundTripWithFullCause() throws Exception {
        for (int i = 0; i < 90; i++) DiagRecorder.step(DiagStage.DEX_LOAD, "step" + i, MAIL, true);
        DiagRecorder.recordProxyStatus("PM", true, "");
        DiagRecorder.recordProxyStatus("WIRELESS", false, "missing field network " + MAIL);
        DiagReport r = DiagRecorder.capture(app, DiagStage.APP_CREATE, "APP_CREATE",
                new IllegalStateException("outer", new IOException(MAIL)), "guest", 2, 3, 123);
        DiagReport saved = store.getById(r.reportId);
        assertEquals(80, saved.breadcrumbs.size());
        assertEquals("step13", saved.breadcrumbs.get(0).event);
        assertEquals("FAIL", saved.breadcrumbs.get(79).event);
        assertEquals("OK", saved.proxyStatus.get("PM"));
        assertTrue(saved.proxyStatus.get("WIRELESS").contains("missing field"));
        assertTrue(saved.stackTrace.contains("Caused by: java.io.IOException"));
        assertTrue(saved.stackTrace.contains("IllegalStateException: outer"));
        assertEquals(IOException.class.getName(), saved.exceptionClass);
        assertFalse(saved.toJson().toString().contains(MAIL));
        assertThrows(UnsupportedOperationException.class, () -> saved.proxyStatus.clear());
    }

    @Test public void privateAtomicRetentionAndConcurrentUpdates() throws Exception {
        List<DiagReport> reports = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<Future<?>> work = new ArrayList<>();
            for (int i = 0; i < 35; i++) {
                DiagReport r = report(DiagStage.STAGING, i, 0);
                reports.add(r);
                work.add(pool.submit(() -> { new DiagStore(app).save(r); return null; }));
            }
            for (Future<?> f : work) f.get();
        } finally { pool.shutdownNow(); }
        assertEquals(30, store.listRecent().size());
        assertNull(store.getById(reports.get(4).reportId));
        String id = reports.get(34).reportId;
        assertEquals(id, store.listRecent().get(0).reportId);
        Path dir = app.getFilesDir().toPath().resolve("diag_reports");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(id + ".json"))));
        assertFalse(new String(Files.readAllBytes(dir.resolve(id + ".json")), StandardCharsets.UTF_8).contains(MAIL));
        Files.write(dir.resolve(".report-aborted.tmp"), "partial write".getBytes(StandardCharsets.UTF_8));
        assertEquals(30, store.listRecent().size());
        assertFalse(Files.exists(dir.resolve(".report-aborted.tmp")));
        store.markUploaded(id, "receipt");
        store.save(reports.get(34));
        store.updateStatus(id, DiagReport.UploadStatus.FAILED, "");
        assertEquals("receipt", store.getById(id).serverReceiptId);
        assertEquals(DiagReport.UploadStatus.UPLOADED, store.getById(id).uploadStatus);
        store.delete(id);
        store.markUploaded(id, "late");
        assertNull(store.getById(id));
        assertThrows(IOException.class, () -> store.getById("../escape"));
        store.clearAll();
        assertTrue(store.listRecent().isEmpty());
    }

    @Test public void matchesCrashToLaunchAndPrefersOriginalStackOverDeath() throws Exception {
        DiagReport crash = report(DiagStage.RUNTIME_CRASH, 101, 1);
        store.save(crash);
        store.save(report(DiagStage.SLOT_DEATH, 102, 1));
        store.save(report(DiagStage.RUNTIME_CRASH, 103, 2));
        assertEquals(crash.reportId, store.getLatestUnseenCrash(100, 110, "guest", 1, 1).reportId);
        store.markSeen(crash.reportId);
        assertNull(store.getLatestUnseenCrash(100, 110, "guest", 1, 1));
        assertNull(store.getLatestUnseenCrash(104));
        assertNull(store.getLatestUnseenCrash(100, 110, "other", 1, 1));
        assertNull(store.getLatestUnseenCrash(100, 110, "guest", 1, 2));
    }

    @Test public void crashHandlerFlushesBeforeDelegatingOriginalThrowable() throws Exception {
        Thread.UncaughtExceptionHandler original = Thread.getDefaultUncaughtExceptionHandler();
        AtomicReference<Throwable> delegated = new AtomicReference<>();
        try {
            Thread.setDefaultUncaughtExceptionHandler((t, error) -> delegated.set(error));
            DiagRecorder.installUncaughtExceptionHandler(app, "host:p2");
            DiagRecorder.guest("guest", 2, 4, null);
            Error fail = new AssertionError("guest failed");
            Thread.getDefaultUncaughtExceptionHandler().uncaughtException(Thread.currentThread(), fail);
            assertSame(fail, delegated.get());
            DiagReport saved = store.getLatestUnseenCrash(0);
            assertEquals("host:p2", saved.processName);
            assertEquals(4, saved.generation);
            assertTrue(saved.stackTrace.contains("guest failed"));
        } finally { Thread.setDefaultUncaughtExceptionHandler(original); }
    }

    @Test public void slotAndRegistryPreserveLegacyFailureAndDiagnosticReference() throws Exception {
        BaseStubProvider slot = Robolectric.setupContentProvider(P0Provider.class);
        Method load = BaseStubProvider.class.getDeclaredMethod("loadAuthenticatedGuest",
                Bundle.class, List.class, List.class);
        load.setAccessible(true);
        Bundle failed = (Bundle) load.invoke(slot, new Bundle(), Collections.emptyList(), Collections.emptyList());
        assertFalse(failed.getBoolean("ok"));
        assertEquals("apk/pkg required", failed.getString("error"));
        String id = failed.getString("err_report_id");
        assertEquals("APK_PARSE", failed.getString("err_stage"));
        assertNotNull(failed.getString("err_summary"));
        assertNotNull(store.getById(id));
        // The registry accepts a typed reference while rebuilding its own fixed summary.
        Method copy = RegistryProvider.class.getDeclaredMethod("copyDiagnosticReference", Bundle.class, Bundle.class);
        copy.setAccessible(true);
        Bundle relay = new Bundle();
        relay.putBoolean("ok", false);
        relay.putString("error", "ERR_RECEIPT:load");
        failed.putString("err_summary", "untrusted detail");
        copy.invoke(null, failed, relay);
        assertEquals(id, relay.getString("err_report_id"));
        assertEquals("解析 APK失败", relay.getString("err_summary"));
        assertFalse(relay.containsKey("err_detail"));
        assertEquals("ERR_RECEIPT:load", relay.getString("error"));
        assertFalse(relay.getBoolean("ok"));

        RegistryProvider registry = Robolectric.setupContentProvider(RegistryProvider.class);
        int hostPid = Process.myPid() + 1;
        ShadowBinder.setCallingPid(hostPid);
        ActivityManager.RunningAppProcessInfo host = new ActivityManager.RunningAppProcessInfo();
        host.pid = hostPid;
        host.uid = Process.myUid();
        host.processName = app.getPackageName();
        Shadows.shadowOf(app.getSystemService(ActivityManager.class)).setProcesses(Collections.singletonList(host));
        Bundle missing = registry.call(RegistryProvider.M_LAUNCH_GUEST_IN_SLOT, null, new Bundle());
        assertFalse(missing.getBoolean("ok"));
        assertEquals("ERR_REQUIRED:pkg", missing.getString("error"));
        assertEquals("ERR_REQUIRED:pkg", missing.getString("err"));
        assertEquals("ACTIVITY_LAUNCH", missing.getString("err_stage"));
        assertNotNull(store.getById(missing.getString("err_report_id")));
    }

    @Test public void rejectsForeignHostsAndDowngrades() throws Exception {
        URI base = URI.create("https://updates.example.com/path");
        DiagUploader.checkTarget(base, URI.create("https://cdn.updates.example.com/upload"));
        for (String bad : new String[]{"http://updates.example.com/", "https://notupdates.example.com/",
                "https://updates.example.com.attacker.test/", "https://bad@updates.example.com/", "http://127.0.0.1/"})
            assertThrows(SecurityException.class, () -> DiagUploader.checkTarget(base, URI.create(bad)));
    }

    @Test public void fallbackRetryReceiptAndRedirectAtConnectionBoundary() throws Exception {
        DiagReport r = report(DiagStage.DEX_LOAD, 100, 0);
        store.save(r);
        String base = "https://updates.example.com/upload";
        AtomicInteger count = new AtomicInteger();
        DiagUploader uploader = new DiagUploader(store, base, "secret-header", uri ->
                new HttpURLConnection(uri.toURL()) {
                    final ByteArrayOutputStream body = new ByteArrayOutputStream();
                    public void connect() {}
                    public void disconnect() {}
                    public boolean usingProxy() { return false; }
                    public OutputStream getOutputStream() { return body; }
                    public int getResponseCode() throws IOException {
                        int n = count.incrementAndGet();
                        boolean gzip = "gzip".equals(getRequestProperty("Content-Encoding"));
                        assertEquals(n == 1, gzip);
                        InputStream in = new ByteArrayInputStream(body.toByteArray());
                        if (gzip) in = new GZIPInputStream(in);
                        String payload = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                        assertTrue(payload.contains(r.reportId));
                        assertFalse(payload.contains(MAIL));
                        assertFalse(payload.contains("secret-header"));
                        assertEquals("secret-header", getRequestProperty("X-Diag-Token"));
                        assertEquals(r.reportId, getRequestProperty("X-Report-Id"));
                        assertEquals("POST", getRequestMethod());
                        if (n == 2) throw new IOException("transient disconnect");
                        return n == 1 ? 415 : 201;
                    }
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream("{\"ok\":true,\"id\":\"receipt-42\"}".getBytes(StandardCharsets.UTF_8));
                    }
                });
        assertTrue(uploader.upload(r).ok);
        assertEquals(3, count.get());
        assertEquals("receipt-42", store.getById(r.reportId).serverReceiptId);
        DiagReport other = report(DiagStage.APP_CREATE, 101, 2);
        store.save(other);
        AtomicInteger opened = new AtomicInteger();
        DiagUploader blocked = new DiagUploader(store, base, "", uri -> {
            assertEquals(1, opened.incrementAndGet());
            return new HttpURLConnection(uri.toURL()) {
                public void connect() {}
                public void disconnect() {}
                public boolean usingProxy() { return false; }
                public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                public int getResponseCode() { return 307; }
                public String getHeaderField(String name) { return "https://foreign.test/upload"; }
            };
        });
        assertFalse(blocked.upload(other).ok);
        assertEquals(DiagReport.UploadStatus.FAILED, store.getById(other.reportId).uploadStatus);
    }

    @Test public void decodeFailureMatchesOnlyTheLaunchedGeneration() throws Exception {
        DiagReport decode = DiagReport.fromJson(report(DiagStage.ACTIVITY_LAUNCH, 110, 1)
                .toJson().put("errorCode", "ACTIVITY_DECODE"));
        store.save(decode);
        assertNull(store.getLatestUnseenCrash(100));
        assertNull(store.getLatestUnseenCrash(100, 120, "guest", 1, 2, true));
        assertEquals(decode.reportId, store.getLatestUnseenCrash(100, 120, "guest", 1, 1, true).reportId);
        store.markSeen(decode.reportId);
        assertNull(store.getLatestUnseenCrash(100, 120, "guest", 1, 1, true));
    }

    @Test public void retryBudgetStopsAfterThreeRequestsAndAny2xxSucceeds() throws Exception {
        DiagReport r = report(DiagStage.DEX_LOAD, 100, 0);
        store.save(r);
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger status = new AtomicInteger(503);
        DiagUploader uploader = new DiagUploader(store, "https://updates.example.com/upload", "", uri ->
                new HttpURLConnection(uri.toURL()) {
                    public void connect() {}
                    public void disconnect() {}
                    public boolean usingProxy() { return false; }
                    public OutputStream getOutputStream() { return new ByteArrayOutputStream(); }
                    public int getResponseCode() {
                        requests.incrementAndGet();
                        assertNull(getRequestProperty("X-Diag-Token"));
                        return status.get();
                    }
                    public InputStream getInputStream() { return new ByteArrayInputStream(new byte[0]); }
                });
        assertFalse(uploader.upload(r).ok);
        assertEquals(3, requests.get());
        assertEquals(DiagReport.UploadStatus.FAILED, store.getById(r.reportId).uploadStatus);
        status.set(204);
        assertTrue(uploader.upload(r).ok);
        assertEquals("", store.getById(r.reportId).serverReceiptId);
        assertEquals(DiagReport.UploadStatus.UPLOADED, store.getById(r.reportId).uploadStatus);
    }

    @Test public void gzipPostToLoopbackServer() throws Exception {
        ExecutorService worker = Executors.newSingleThreadExecutor();
        try (ServerSocket server = new ServerSocket()) {
            server.bind(new InetSocketAddress("127.0.0.1", 0));
            server.setSoTimeout(5000);
            DiagReport r = report(DiagStage.APP_CREATE, 111, 1);
            store.save(r);
            Future<List<String>> received = worker.submit(() -> List.of(
                    serveGzipPost(server, "503 Service Unavailable"), serveGzipPost(server, "201 Created")));
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/upload";
            DiagUploader.Result result = new DiagUploader(store, url, "").upload(r);
            List<String> posts = received.get(6, TimeUnit.SECONDS);
            assertTrue(result.message, result.ok);
            assertEquals("server-1", store.getById(r.reportId).serverReceiptId);
            for (String post : posts) assertEquals(r.reportId, new JSONObject(post).getString("reportId"));
        } finally {
            worker.shutdownNow();
        }
    }

    private static String serveGzipPost(ServerSocket server, String status) throws IOException {
        try (Socket socket = server.accept()) {
            socket.setSoTimeout(5000);
            DataInputStream in = new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            assertEquals("POST /upload HTTP/1.1", readHttpLine(in));
            int length = -1;
            String encoding = null;
            for (String line; !(line = readHttpLine(in)).isEmpty(); ) {
                int colon = line.indexOf(':');
                if (colon <= 0) throw new IOException("Malformed HTTP header");
                String name = line.substring(0, colon);
                if (name.equalsIgnoreCase("Content-Length")) length = Integer.parseInt(line.substring(colon + 1).trim());
                if (name.equalsIgnoreCase("Content-Encoding")) encoding = line.substring(colon + 1).trim();
            }
            assertEquals("gzip", encoding);
            if (length <= 0 || length > 1024 * 1024) throw new IOException("Invalid Content-Length: " + length);
            byte[] body = new byte[length];
            in.readFully(body);
            String payload;
            try (InputStream gzip = new GZIPInputStream(new ByteArrayInputStream(body))) {
                payload = new String(gzip.readAllBytes(), StandardCharsets.UTF_8);
            }
            byte[] receipt = "{\"ok\":true,\"id\":\"server-1\"}".getBytes(StandardCharsets.UTF_8);
            OutputStream out = socket.getOutputStream();
            out.write(("HTTP/1.1 " + status + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + receipt.length + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(receipt);
            out.flush();
            return payload;
        }
    }

    private static String readHttpLine(InputStream in) throws IOException {
        ByteArrayOutputStream line = new ByteArrayOutputStream();
        for (int b; (b = in.read()) != -1; ) {
            if (b == '\r' && in.read() == '\n') return new String(line.toByteArray(), StandardCharsets.US_ASCII);
            if (b == '\r' || b == '\n' || line.size() >= 8192) throw new IOException("Invalid HTTP line");
            line.write(b);
        }
        throw new EOFException("Truncated HTTP line");
    }
}
