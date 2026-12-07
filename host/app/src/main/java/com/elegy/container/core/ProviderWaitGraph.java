package com.elegy.container.core;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/** Live provider acquisitions only. Concurrent acquisitions of one edge have separate lifetimes. */
final class ProviderWaitGraph {
    private final Map<String, Map<String, Integer>> edges = new HashMap<>();
    private int active;

    synchronized void enter(String from, String to) {
        var queue = new ArrayDeque<String>();
        var seen = new HashSet<String>();
        queue.add(to);
        while (!queue.isEmpty()) {
            String node = queue.remove();
            if (node.equals(from)) throw new IllegalStateException("ERR_BUSY:provider_cycle");
            if (seen.add(node) && edges.containsKey(node)) queue.addAll(edges.get(node).keySet());
        }
        if (active >= 64) throw new IllegalStateException("ERR_BUSY:provider_limit");
        edges.computeIfAbsent(from, k -> new HashMap<>()).merge(to, 1, Integer::sum);
        active++;
    }

    synchronized void leave(String from, String to) {
        Map<String, Integer> outgoing = edges.get(from);
        if (outgoing.merge(to, -1, Integer::sum) == 0) outgoing.remove(to);
        if (outgoing.isEmpty()) edges.remove(from);
        active--;
    }
}
