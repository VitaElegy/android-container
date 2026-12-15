package com.elegy.container.manifest;

import static org.junit.Assert.*;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ManifestEntryTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    @Test public void opensOnlyManifestAndEnforcesByteLimit() throws Exception {
        File apk = tmp.newFile();
        byte[] manifest = {3, 0, 8, 0, 8, 0, 0, 0};
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry("classes.dex"));
            zip.write(new byte[1024 * 1024]);
            zip.putNextEntry(new ZipEntry("AndroidManifest.xml"));
            zip.write(manifest);
        }
        try (ZipFile zip = new ZipFile(apk) {
            @Override public InputStream getInputStream(ZipEntry entry) throws IOException {
                assertEquals("AndroidManifest.xml", entry.getName());
                return super.getInputStream(entry);
            }
        }) {
            assertArrayEquals(manifest, BinaryManifest.readManifest(zip, manifest.length));
            assertThrows(IOException.class, () -> BinaryManifest.readManifest(zip, manifest.length - 1));
        }
    }

    @Test public void missingManifestFails() throws Exception {
        File apk = tmp.newFile();
        try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(apk))) {
            zip.putNextEntry(new ZipEntry("assets/AndroidManifest.xml"));
        }
        try (ZipFile zip = new ZipFile(apk)) {
            assertThrows(IOException.class, () -> BinaryManifest.readManifest(zip, 1024));
        }
    }
}
