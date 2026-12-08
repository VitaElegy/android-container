package com.elegy.container.guest;

import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.List;

/** Ordered passes shared by the guest loader and structure tests. */
final class GuestDexAdapters {
    record Adapter(String name, DexCallSiteRewriter rewriter) {}

    static final List<Adapter> ADAPTERS = List.of(
            new Adapter("sensor", SensorDexRules.REWRITER),
            new Adapter("audio", AudioDexRules.REWRITER),
            new Adapter("camera", CameraDexRules.REWRITER));

    static void rewrite(List<ByteBuffer> buffers) throws IOException {
        int[] counts = new int[ADAPTERS.size()];
        for (int i = 0; i < buffers.size(); i++) {
            for (int j = 0; j < ADAPTERS.size(); j++) {
                DexCallSiteRewriter.Result adapted = ADAPTERS.get(j).rewriter().rewrite(buffers.get(i));
                if (adapted.unsupportedVersion != 0) {
                    Log.w("Container", "DEX_ADAPT unsupported_version=" + adapted.unsupportedVersion
                            + " buffer=" + i + " (unmodified)");
                    break;
                }
                buffers.set(i, adapted.buffer);
                counts[j] += adapted.sites;
            }
        }
        for (int j = 0; j < ADAPTERS.size(); j++) {
            Log.i("Container", "DEX_ADAPT " + ADAPTERS.get(j).name() + "_sites_rewritten=" + counts[j]);
        }
    }

    private GuestDexAdapters() {}
}
