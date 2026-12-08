package com.elegy.container.guest;

import android.util.Log;

import com.elegy.container.core.DebugFlags;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Ordered passes shared by the guest loader and structure tests. */
final class GuestDexAdapters {
    record Adapter(String name, DexCallSiteRewriter rewriter) {}

    static final List<Adapter> ADAPTERS = adapters(PolicyDexRules.REWRITER);

    private static List<Adapter> adapters(DexCallSiteRewriter policy) {
        return List.of(new Adapter("sensor", SensorDexRules.REWRITER),
                new Adapter("audio", AudioDexRules.REWRITER),
                new Adapter("camera", CameraDexRules.REWRITER),
                new Adapter("policy", policy),
                new Adapter("identity", RuntimeIdentityDexRules.REWRITER));
    }

    static void rewrite(List<ByteBuffer> buffers, DexCallSiteRewriter policy,
                        File tempDir, boolean allAdapters, boolean hasCustomPolicy) throws IOException {
        List<Adapter> all = adapters(policy);
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Adapter adapter : all) counts.put(adapter.name(), 0);

        List<DexCallSiteRewriter.Rule> mergedRules = new ArrayList<>();
        Map<DexCallSiteRewriter.Rule, String> ruleTags = new LinkedHashMap<>();
        java.util.Set<Object> seenSources = new java.util.HashSet<>();
        for (Adapter adapter : all) {
            if (!isEnabled(adapter.name(), allAdapters, hasCustomPolicy)) continue;
            for (DexCallSiteRewriter.Rule rule : adapter.rewriter().rules()) {
                if (seenSources.add(rule.source)) {
                    mergedRules.add(rule);
                    ruleTags.put(rule, adapter.name());
                }
            }
        }
        if (!mergedRules.isEmpty()) {
            DexCallSiteRewriter merged = new DexCallSiteRewriter(mergedRules, ruleTags);
            int oomFallbacks = 0;
            for (int i = 0; i < buffers.size(); i++) {
                try {
                    DexCallSiteRewriter.Result adapted = merged.rewrite(buffers.get(i), tempDir);
                    if (adapted.unsupportedVersion != 0) {
                        Log.w("Container", "DEX_ADAPT unsupported_version=" + adapted.unsupportedVersion
                                + " buffer=" + i + " (unmodified)");
                        continue;
                    }
                    if (adapted.overflowed) {
                        Log.w("Container", "DEX_ADAPT overflow_fallback buffer=" + i
                                + " bytes=" + buffers.get(i).remaining() + " (unmodified)");
                        continue;
                    }
                    buffers.set(i, adapted.buffer);
                    for (Map.Entry<String, Integer> entry : adapted.sitesByTag.entrySet()) {
                        counts.merge(entry.getKey(), entry.getValue(), Integer::sum);
                    }
                } catch (OutOfMemoryError oom) {
                    oomFallbacks++;
                    Log.w("Container", "DEX_ADAPT oom_fallback buffer=" + i
                            + " bytes=" + buffers.get(i).remaining(), oom);
                }
            }
            if (oomFallbacks > 0) {
                Log.w("Container", "DEX_ADAPT oom_fallbacks=" + oomFallbacks + "/" + buffers.size());
            }
        }
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            Log.i("Container", "DEX_ADAPT " + entry.getKey() + "_sites_rewritten=" + entry.getValue());
        }
    }

    private static boolean isEnabled(String name, boolean allAdapters, boolean hasCustomPolicy) {
        if (allAdapters) return true;
        return switch (name) {
            case "sensor" -> DebugFlags.on("debug.container.sensor");
            case "audio" -> DebugFlags.on("debug.container.audio") || DebugFlags.on("debug.container.audio_probe");
            case "camera" -> DebugFlags.on("debug.container.camera") || DebugFlags.on("debug.container.camera_probe");
            case "policy" -> hasCustomPolicy || DebugFlags.on("debug.container.policy")
                    || DebugFlags.on("debug.container.l3l5_probe");
            case "identity" -> true;
            default -> false;
        };
    }

    private GuestDexAdapters() {}
}
