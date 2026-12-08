package com.elegy.container.core;

import java.util.Map;
import java.util.StringJoiner;

/** The live configuration shared by the registry and both slot configuration paths. */
public record VirtualConfiguration(long version, String payload) {
    public VirtualConfiguration {
        if (payload == null) payload = "";
    }

    private String value(String key) {
        String selected = null;
        for (String entry : payload.split(";")) {
            int separator = entry.indexOf('=');
            if (separator >= 0 && entry.substring(0, separator).trim().equals(key)) {
                selected = entry.substring(separator + 1).trim();
            }
        }
        return selected;
    }

    public boolean flag(String key) {
        return isTrue(value(key));
    }

    private static boolean isTrue(String value) {
        return "1".equals(value) || "true".equals(value);
    }

    public boolean sensorEnabled() { return flag("sensor"); }
    public boolean audioEnabled() { return flag("audio"); }
    public boolean cameraEnabled() { return flag("camera"); }
    public boolean policyEnabled() { return flag("policy"); }
    public boolean identityEnabled() { return flag("identity"); }

    /** Older payloads have no identity entry and virtualize MediaDrm by default. */
    public boolean identityEnabledOrLegacyDefault() {
        String value = value("identity");
        return value == null || isTrue(value);
    }

    public boolean hasCustomModel() {
        String selected = value("model");
        return selected != null && !selected.isEmpty();
    }

    /** Replaces only the requested keys, preserving unknown and repeated entries in order. */
    public String payloadWithEdits(Map<String, String> edits) {
        StringJoiner merged = new StringJoiner(";");
        for (String entry : payload.split(";")) {
            int separator = entry.indexOf('=');
            if (!entry.isEmpty() && (separator < 0
                    || !edits.containsKey(entry.substring(0, separator).trim()))) {
                merged.add(entry);
            }
        }
        edits.forEach((key, value) -> merged.add(key + "=" + value));
        return merged.toString();
    }

    public String model() {
        String selected = value("model");
        if (selected == null) return "GuestModel";
        // The existing native PLT model buffer holds 91 bytes of JNI modified UTF-8.
        // Keep Java and native on the same complete code points.
        int bytes = 0, end = 0;
        while (end < selected.length()) {
            int cp = selected.codePointAt(end);
            int size = cp > 0xffff ? 6 : cp > 0x7ff ? 3 : cp > 0x7f ? 2 : 1;
            if (bytes + size > 91 || Character.isISOControl(cp)
                    || (cp >= 0xd800 && cp <= 0xdfff)) break;
            bytes += size;
            end += Character.charCount(cp);
        }
        return end == 0 ? "GuestModel" : selected.substring(0, end);
    }
}
