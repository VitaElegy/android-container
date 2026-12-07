package com.elegy.container.core;

import org.junit.Test;
import static org.junit.Assert.*;

public class ProviderWaitGraphTest {
    @Test public void multiplePathsAndParallelCallersKeepTheirEdgesUntilLastRelease() {
        ProviderWaitGraph graph = new ProviderWaitGraph();
        graph.enter("main", "support");
        graph.enter("main", "support");
        graph.enter("support", "push");
        graph.enter("support", "other");
        assertThrows(IllegalStateException.class, () -> graph.enter("push", "main"));
        graph.leave("main", "support");
        assertThrows(IllegalStateException.class, () -> graph.enter("support", "main"));
        graph.leave("main", "support");
        graph.enter("push", "main");
        graph.leave("push", "main");
        graph.leave("support", "push");
        graph.leave("support", "other");
        for (int i = 0; i < 64; i++) graph.enter("main", "support");
        assertThrows(IllegalStateException.class, () -> graph.enter("a", "b"));
        for (int i = 0; i < 64; i++) graph.leave("main", "support");
        graph.enter("support", "main");
    }
}
