package com.elegy.container.core;

/** The live model is shared by the registry and both slot configuration paths. */
public record VirtualConfiguration(long version, String payload) {
    public VirtualConfiguration {
        if (payload == null) payload = "";
    }

    public String model() {
        String selected = "GuestModel";
        for (String entry : payload.split(";")) {
            String[] field = entry.split("=", 2);
            if (field.length == 2 && field[0].trim().equals("model")) {
                selected = field[1].trim();
            }
        }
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
