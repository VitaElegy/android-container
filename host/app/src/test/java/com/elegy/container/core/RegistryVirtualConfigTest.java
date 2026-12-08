package com.elegy.container.core;

import static org.junit.Assert.*;

import android.os.Bundle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.io.File;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 36)
public class RegistryVirtualConfigTest {
    private File dir() {
        return new File(RuntimeEnvironment.getApplication().getDataDir(), "config-host");
    }

    private RegistryProvider registry() {
        return Robolectric.buildContentProvider(RegistryProvider.class).create().get();
    }

    private Bundle get(RegistryProvider registry) {
        Bundle out = registry.call(RegistryProvider.M_GET_VIRTUAL_CONFIG, null, null);
        assertTrue(out.getBoolean("ok"));
        return out;
    }

    @Test public void initializesAtProviderCreationButGetNeverRepairsMissingFile() {
        assertEquals(0, new VirtualConfigStore(dir()).read().version);
        RegistryProvider registry = registry();
        Bundle boot = get(registry);
        assertTrue(boot.getLong("version") > 0);
        assertEquals("boot=host", boot.getString("payload"));
        File file = new File(dir(), "virtual-config.properties");
        assertTrue(file.delete());
        assertEquals(0, get(registry).getLong("version"));
        assertFalse(file.exists());
    }

    @Test public void providerInitializationAndGetPreserveNonDefaultCommit() throws Exception {
        VirtualConfigStore store = new VirtualConfigStore(dir());
        long version = store.apply("model=CustomModelV2").version;
        Bundle out = get(registry());
        assertEquals(version, out.getLong("version"));
        assertEquals("model=CustomModelV2", out.getString("payload"));
        assertEquals(version, store.read().version);
    }

    @Test public void modelParsingHonorsNativeModifiedUtf8Limit() {
        assertEquals("GuestModel", new VirtualConfiguration(1, null).model());
        assertEquals("CustomModelV2", new VirtualConfiguration(2, "a=x; model = CustomModelV2").model());
        String boundary = "a".repeat(85) + "\uD83D\uDC31";
        assertEquals(boundary, new VirtualConfiguration(3, "model=" + boundary + "tail").model());
    }
}
