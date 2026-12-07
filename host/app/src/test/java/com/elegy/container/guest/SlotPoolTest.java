package com.elegy.container.guest;

import static org.junit.Assert.*;

import com.elegy.container.core.RegistryProvider;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

public class SlotPoolTest {
    @Test public void everySlotHasOnePrivateProviderAndTheCompleteComponentMatrix() throws Exception {
        Path module = Path.of("host/app");
        if (!Files.exists(module)) module = Path.of(".");
        Path manifest = module.resolve("src/main/AndroidManifest.xml");
        Path generator = module.resolve("../../tools/gen_stubs.py");
        assertEquals(8, RegistryProvider.SLOT_COUNT);
        assertTrue(Files.readAllLines(generator).contains("SLOTS = " + RegistryProvider.SLOT_COUNT));
        var parser = DocumentBuilderFactory.newInstance();
        parser.setNamespaceAware(true);
        NodeList elements = parser.newDocumentBuilder().parse(manifest.toFile()).getElementsByTagName("*");
        Set<String> found = new HashSet<>();
        String ns = "http://schemas.android.com/apk/res/android";
        for (int i = 0; i < elements.getLength(); i++) {
            Element el = (Element) elements.item(i);
            String proc = el.getAttributeNS(ns, "process");
            if (!proc.startsWith(":p")) continue;
            String slot = proc.substring(2);
            int n = Integer.parseInt(slot);
            assertTrue(n >= 0 && n < RegistryProvider.SLOT_COUNT);
            String cls = el.getAttributeNS(ns, "name");
            assertTrue(found.add(proc + cls));
            Class.forName("com.elegy.container" + cls, false, getClass().getClassLoader());
            if (cls.matches(".*SingleTask[1-4]?")) {
                assertTrue(el.getTagName().equals("activity"));
                assertEquals("singleTask", el.getAttributeNS(ns, "launchMode"));
                Class<?> stub = Class.forName("com.elegy.container" + cls, false, getClass().getClassLoader());
                assertEquals(com.elegy.container.stub.BaseStubActivity.class, stub.getSuperclass());
                String affinity = cls.endsWith("SingleTask") ? "" : ".p" + slot + ".st" + cls.charAt(cls.length() - 1);
                assertEquals(affinity, el.getAttributeNS(ns, "taskAffinity"));
            }
            if (el.getTagName().equals("provider")) {
                assertEquals("com.elegy.container.slot.p" + slot, el.getAttributeNS(ns, "authorities"));
            }
            if (cls.endsWith("JobService")) {
                assertEquals("android.permission.BIND_JOB_SERVICE", el.getAttributeNS(ns, "permission"));
            } else {
                assertEquals("false", el.getAttributeNS(ns, "exported"));
            }
        }
        for (int n = 0; n < RegistryProvider.SLOT_COUNT; n++) {
            for (String suffix : new String[]{"Provider", "Service", "JobService", "Dialog", "Standard",
                    "SingleTop", "SingleTask", "SingleTask1", "SingleTask2", "SingleTask3",
                    "SingleTask4", "SingleInstance"}) {
                assertTrue(found.remove(":p" + n + ".stub.slot.P" + n + suffix));
            }
            assertTrue(found.remove(":p" + n + ".stub.StubPendingReceiver$P" + n));
        }
        assertTrue(found.isEmpty());
    }
}
