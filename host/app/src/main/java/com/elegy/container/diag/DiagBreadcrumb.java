package com.elegy.container.diag;

import org.json.JSONException;
import org.json.JSONObject;

public final class DiagBreadcrumb {
    public final long timestampMs;
    public final String processName, event, detail;
    public final DiagStage stage;
    public final boolean ok;

    public DiagBreadcrumb(long timestampMs, String processName, DiagStage stage,
                          String event, String detail, boolean ok) {
        this.timestampMs = timestampMs;
        this.processName = DiagRedactor.scrub(processName);
        this.stage = stage;
        this.event = DiagRedactor.scrub(event);
        this.detail = DiagRedactor.scrub(detail);
        this.ok = ok;
    }

    public JSONObject toJson() throws JSONException {
        return new JSONObject().put("timestampMs", timestampMs).put("processName", processName)
                .put("stage", stage.name()).put("event", event).put("detail", detail).put("ok", ok);
    }

    public static DiagBreadcrumb fromJson(JSONObject o) throws JSONException {
        return new DiagBreadcrumb(o.getLong("timestampMs"), o.getString("processName"),
                DiagStage.parse(o.getString("stage")), o.getString("event"),
                o.optString("detail"), o.getBoolean("ok"));
    }
}
