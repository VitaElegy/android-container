package com.elegy.container.guest;

import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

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

    static void rewrite(List<ByteBuffer> buffers, DexCallSiteRewriter policy) throws IOException {
        List<Adapter> adapters = adapters(policy);
        int[] counts = new int[adapters.size()];
        for (int i = 0; i < buffers.size(); i++) {
            for (int j = 0; j < adapters.size(); j++) {
                DexCallSiteRewriter.Result adapted = adapters.get(j).rewriter().rewrite(buffers.get(i));
                if (adapted.unsupportedVersion != 0) {
                    Log.w("Container", "DEX_ADAPT unsupported_version=" + adapted.unsupportedVersion
                            + " buffer=" + i + " (unmodified)");
                    break;
                }
                buffers.set(i, adapted.buffer);
                counts[j] += adapted.sites;
            }
        }
        for (int j = 0; j < adapters.size(); j++) {
            Log.i("Container", "DEX_ADAPT " + adapters.get(j).name() + "_sites_rewritten=" + counts[j]);
        }
    }

    private GuestDexAdapters() {}
}
