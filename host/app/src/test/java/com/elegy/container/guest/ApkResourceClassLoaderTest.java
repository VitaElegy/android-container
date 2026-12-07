package com.elegy.container.guest;

import static org.junit.Assert.*;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.JarURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ApkResourceClassLoaderTest {
    private static final String SERVICE = "META-INF/services/example.Service";
    private static final String SPLIT_ONLY = "META-INF/services/example.SplitService";

    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test public void guestChildFindsAndStreamsBaseThenSplits() throws Exception {
        File base = apk("base.apk", Map.of(SERVICE, "example.Base\n"));
        File split = apk("split one.apk", Map.of(SERVICE, "example.SplitOne\n", SPLIT_ONLY, "split only"));
        File splitTwo = apk("split-two.apk", Map.of(SERVICE, "example.SplitTwo\n"));
        try (var baseArchive = archive(base); var splitArchive = archive(split); var secondArchive = archive(splitTwo)) {
            var resources = new ApkResourceClassLoader(null, List.of(baseArchive, splitArchive, secondArchive));
            // Like the real in-memory DEX loader, this child delegates resources to its parent.
            ClassLoader guest = new ClassLoader(resources) {};
            List<URL> urls = Collections.list(guest.getResources(SERVICE));
            assertEquals(3, urls.size());
            assertEquals(urls.get(0), guest.getResource(SERVICE));
            assertEquals(urls.get(0), guest.getResource("/" + SERVICE));
            assertEquals(urls, Collections.list(guest.getResources("/" + SERVICE)));
            assertEquals("jar", urls.get(0).getProtocol());
            assertEquals("example.Base\n", read(urls.get(0).openStream()));
            assertEquals("example.SplitOne\n", read(urls.get(1).openStream()));
            assertEquals("example.SplitTwo\n", read(urls.get(2).openStream()));
            assertEquals("example.Base\n", read(guest.getResourceAsStream(SERVICE)));
            assertEquals("split only", read(guest.getResourceAsStream(SPLIT_ONLY)));
            assertEquals(1, Collections.list(guest.getResources(SPLIT_ONLY)).size());
            assertNull(guest.getResource("META-INF/services/missing"));
            assertNull(guest.getResourceAsStream("META-INF/services/missing"));
            assertFalse(guest.getResources("META-INF/services/missing").hasMoreElements());
        }
    }

    @Test public void jarUrlsUseThePinnedArchiveAndEncodeEntryNames() throws Exception {
        String entry = "META-INF/services/example #%?e\u0301";
        File staged = apk("base !.apk", Map.of(entry, "verified", "META-INF/../escape", "not a resource"));
        File pinned = temp.getRoot().toPath().resolve("pinned.apk").toFile();
        Files.createLink(pinned.toPath(), staged.toPath());
        try (var resources = new ApkResourceClassLoader(null,
                List.of(new ApkResourceClassLoader.Archive(staged, pinned, null)))) {
            Files.delete(staged.toPath());
            writeApk(staged, Map.of(entry, "replacement"));
            URL url = resources.getResource(entry);
            assertNotNull(url);
            assertEquals("verified", read(url.openStream()));
            JarURLConnection uncached = (JarURLConnection) url.openConnection();
            uncached.setUseCaches(false);
            assertEquals(entry, uncached.getEntryName());
            assertEquals("verified", read(uncached.getInputStream()));
            assertEquals("verified", read(resources.getResourceAsStream(entry)));
            assertNull(resources.getResource("/META-INF/../escape"));
            assertFalse(resources.getResources("META-INF/../escape").hasMoreElements());
        }
    }

    private ApkResourceClassLoader.Archive archive(File apk) throws IOException {
        return new ApkResourceClassLoader.Archive(apk, apk, null);
    }

    private File apk(String name, Map<String, String> entries) throws IOException {
        File file = temp.newFile(name);
        writeApk(file, entries);
        return file;
    }

    private static void writeApk(File file, Map<String, String> entries) throws IOException {
        try (var zip = new ZipOutputStream(Files.newOutputStream(file.toPath()))) {
            for (var entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
    }

    private static String read(InputStream in) throws IOException {
        assertNotNull(in);
        try (in) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
