package com.elegy.container.diag;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class DiagReport {
    public enum UploadStatus { LOCAL_ONLY, UPLOADED, FAILED }

    public final String reportId, errorCode, summary, exceptionClass, exceptionMessage, stackTrace,
            guestPkg, guestVersionName, processName, hostVersionName, recentLogcat, serverReceiptId;
    public final long createdAtMs, guestVersionCode, hostVersionCode;
    public final String exitReason, exitStatus, exitDescription, exitTrace;
    public final long exitPssKb, exitRssKb;
    public final int exitStatusRaw;
    public final int guestTargetSdk, slot, pid, generation;
    public final DiagStage stage;
    public final UploadStatus uploadStatus;
    public final Map<String, Object> deviceInfo;
    public final Map<String, String> proxyStatus;
    public final List<DiagBreadcrumb> breadcrumbs;

    public boolean isAsyncLaunchFailure() {
        return stage == DiagStage.ACTIVITY_LAUNCH && errorCode.equals("ACTIVITY_DECODE");
    }

    private static String string(JSONObject o, String key) {
        return DiagRedactor.scrub(o.optString(key));
    }

    private DiagReport(JSONObject o) throws JSONException {
        reportId = UUID.fromString(o.getString("reportId")).toString();
        createdAtMs = o.getLong("createdAtMs");
        stage = DiagStage.parse(o.getString("stage"));
        errorCode = string(o, "errorCode");
        String cleanSummary = string(o, "summary");
        summary = cleanSummary.length() > 512 ? cleanSummary.substring(0, 511) + "…" : cleanSummary;
        exceptionClass = string(o, "exceptionClass");
        exceptionMessage = string(o, "exceptionMessage");
        stackTrace = string(o, "stackTrace");
        guestPkg = string(o, "guestPkg");
        guestVersionName = string(o, "guestVersionName");
        guestVersionCode = o.optLong("guestVersionCode", -1);
        guestTargetSdk = o.optInt("guestTargetSdk", -1);
        slot = o.optInt("slot", -1);
        pid = o.optInt("pid", -1);
        generation = o.optInt("generation", -1);
        processName = string(o, "processName");
        hostVersionName = string(o, "hostVersionName");
        hostVersionCode = o.optLong("hostVersionCode", -1);
        exitStatusRaw = o.optInt("exitStatusRaw", -1);
        exitReason = string(o, "exitReason");
        exitStatus = string(o, "exitStatus");
        exitDescription = DiagRedactor.scrubSystemText(o.optString("exitDescription"));
        exitPssKb = o.optLong("exitPssKb", -1);
        exitRssKb = o.optLong("exitRssKb", -1);
        exitTrace = ExitTrace.limit(DiagRedactor.scrubSystemText(o.optString("exitTrace")));
        recentLogcat = logcatTail(DiagRedactor.scrubSystemText(o.optString("recentLogcat")),
                stage == DiagStage.SLOT_DEATH ? ExitTrace.TEXT_LIMIT : 16384);
        uploadStatus = UploadStatus.valueOf(o.optString("uploadStatus", "LOCAL_ONLY"));
        serverReceiptId = string(o, "serverReceiptId");
        Map<String, Object> device = new LinkedHashMap<>();
        JSONObject info = o.optJSONObject("deviceInfo");
        if (info != null) for (Iterator<String> it = info.keys(); it.hasNext();) {
            String k = it.next();
            Object v = info.get(k);
            device.put(DiagRedactor.scrub(k), v instanceof Number ? v : string(info, k));
        }
        deviceInfo = Collections.unmodifiableMap(device);
        Map<String, String> proxies = new LinkedHashMap<>();
        JSONObject p = o.optJSONObject("proxyStatus");
        if (p != null) for (Iterator<String> it = p.keys(); it.hasNext();) {
            String k = it.next();
            proxies.put(DiagRedactor.scrub(k), string(p, k));
        }
        proxyStatus = Collections.unmodifiableMap(proxies);
        List<DiagBreadcrumb> steps = new ArrayList<>();
        JSONArray a = o.optJSONArray("breadcrumbs");
        if (a != null) for (int i = Math.max(0, a.length() - (stage == DiagStage.SLOT_DEATH ? 160 : 80)); i < a.length(); i++) {
            steps.add(DiagBreadcrumb.fromJson(a.getJSONObject(i)));
        }
        breadcrumbs = Collections.unmodifiableList(steps);
    }

    private static String logcatTail(String clean, int cap) {
        byte[] bytes = clean.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length <= cap) return clean;
        int start = bytes.length - cap;
        while (start < bytes.length && bytes[start] != '\n') start++;
        if (start == bytes.length) return "";
        return new String(bytes, start + 1, bytes.length - start - 1, java.nio.charset.StandardCharsets.UTF_8);
    }

    public static DiagReport fromJson(JSONObject json) throws JSONException {
        return new DiagReport(json);
    }

    public JSONObject toJson() throws JSONException {
        JSONArray steps = new JSONArray();
        for (DiagBreadcrumb b : breadcrumbs) steps.put(b.toJson());
        return new JSONObject().put("reportId", reportId).put("createdAtMs", createdAtMs)
                .put("stage", stage.name()).put("errorCode", errorCode).put("summary", summary)
                .put("exceptionClass", exceptionClass).put("exceptionMessage", exceptionMessage)
                .put("stackTrace", stackTrace).put("guestPkg", guestPkg)
                .put("guestVersionName", guestVersionName).put("guestVersionCode", guestVersionCode)
                .put("guestTargetSdk", guestTargetSdk).put("slot", slot).put("pid", pid)
                .put("generation", generation).put("processName", processName)
                .put("hostVersionName", hostVersionName).put("hostVersionCode", hostVersionCode)
                .put("deviceInfo", new JSONObject(deviceInfo)).put("proxyStatus", new JSONObject(proxyStatus))
                .put("breadcrumbs", steps).put("recentLogcat", recentLogcat)
                .put("exitReason", exitReason).put("exitStatus", exitStatus).put("exitStatusRaw", exitStatusRaw)
                .put("exitDescription", exitDescription)
                .put("exitPssKb", exitPssKb).put("exitRssKb", exitRssKb).put("exitTrace", exitTrace)
                .put("uploadStatus", uploadStatus.name()).put("serverReceiptId", serverReceiptId);
    }
}
