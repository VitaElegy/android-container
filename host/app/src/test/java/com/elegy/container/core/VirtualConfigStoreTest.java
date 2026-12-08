package com.elegy.container.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CountDownLatch;

public class VirtualConfigStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void versionIsMonotonicAcrossInstances() throws Exception {
        File dir = tmp.newFolder();
        VirtualConfigStore a = new VirtualConfigStore(dir);
        assertEquals(0L, a.read().version);
        long v1 = a.apply("a=1").version;
        long v2 = a.apply("a=2").version;
        assertTrue(v2 > v1);
        VirtualConfigStore b = new VirtualConfigStore(dir);
        assertEquals(v2, b.read().version);
        assertEquals("a=2", b.read().payload);
    }

    @Test
    public void concurrentApplyProducesDistinctVersions() throws Exception {
        File dir = tmp.newFolder();
        VirtualConfigStore store = new VirtualConfigStore(dir);
        int n = 32;
        Set<Long> versions = java.util.Collections.synchronizedSet(new HashSet<>());
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(n);
        for (int i = 0; i < n; i++) {
            final int id = i;
            new Thread(() -> {
                try {
                    start.await();
                    versions.add(store.apply("k=" + id).version);
                } catch (Exception ignored) {
                } finally {
                    done.countDown();
                }
            }).start();
        }
        start.countDown();
        assertTrue(done.await(10, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals(n, versions.size());
    }

    @Test
    public void corruptFileFallsBackToZero() throws Exception {
        File dir = tmp.newFolder();
        try (FileOutputStream out = new FileOutputStream(new File(dir, "virtual-config.properties"))) {
            out.write(VirtualConfigStore.corruptBytes());
        }
        assertEquals(0L, new VirtualConfigStore(dir).read().version);
    }
}
