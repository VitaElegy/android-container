package com.elegy.container.guest;

import static org.junit.Assert.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class NativeExtractionTest {
    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    @Test public void stampCoversSplitOrderAndAbiAndDoesNotSurvivePartialExtraction() throws Exception {
        Path dir = temporary.newFolder().toPath();
        Path so = dir.resolve("libtest.so");
        assertEquals(1, NativeExtraction.ensure(dir, "base:a:b", "arm64", () -> {
            Files.write(so, new byte[]{1});
            return 1;
        }));
        assertEquals(1, NativeExtraction.ensure(dir, "base:a:b", "arm64", () -> {
            throw new AssertionError("warm load entered the APK extractor");
        }));
        assertThrows(IOException.class, () -> NativeExtraction.ensure(dir, "base:b:a", "arm64", () -> {
            Files.write(so, new byte[]{2});
            throw new IOException("injected after first library");
        }));
        assertFalse(Files.exists(dir.resolve(".extract_stamp")));
        assertEquals(2, NativeExtraction.ensure(dir, "base:a:b", "arm64", () -> 2));
        assertEquals(3, NativeExtraction.ensure(dir, "base:a:b", "other-abi", () -> 3));
    }

    @Test public void extractsOnlySelectedAbiAndReplacesSameSizeLibraryAfterUpdate() throws Exception {
        Path dir = temporary.newFolder().toPath();
        Path apk = temporary.newFile().toPath();
        Files.write(dir.resolve("guest-plugin.so"), new byte[]{42});
        for (int version = 1; version <= 2; version++) {
            try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(apk))) {
                List<String> entries = new java.util.ArrayList<>(List.of("lib/arm64-v8a/libapp.so", "lib/x86/libother.so"));
                if (version == 1) entries.add("lib/arm64-v8a/removed.so");
                for (String entry : entries) {
                    zip.putNextEntry(new java.util.zip.ZipEntry(entry));
                    zip.write(version);
                    zip.closeEntry();
                }
            }
            assertEquals(version == 1 ? 2 : 1, NativeExtraction.ensure(dir, "version" + version, "arm64-v8a", () -> {
                java.util.Set<String> installed = new java.util.HashSet<>();
                try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(apk.toFile())) {
                    NativeExtraction.extract(zip, dir.toFile(), "arm64-v8a", installed);
                }
                assertEquals(PosixFilePermissions.fromString("r-x------"),
                        Files.getPosixFilePermissions(dir.resolve("libapp.so")));
                assertFalse(Files.exists(dir.resolve(".extract_stamp")));
                NativeExtraction.prune(dir, installed);
                return installed.size();
            }));
            assertArrayEquals(new byte[]{(byte) version}, Files.readAllBytes(dir.resolve("libapp.so")));
            assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(dir));
            assertFalse(Files.exists(dir.resolve("libother.so")));
            assertEquals(version == 1, Files.exists(dir.resolve("removed.so")));
            assertArrayEquals(new byte[]{42}, Files.readAllBytes(dir.resolve("guest-plugin.so")));
        }
    }

    @Test public void legacyWritableLibraryReceiptForcesReextraction() throws Exception {
        Path dir = temporary.newFolder().toPath();
        Path so = Files.write(dir.resolve("libold.so"), new byte[]{0});
        Files.setPosixFilePermissions(so, PosixFilePermissions.fromString("rwx------"));
        byte[] oldIdentity = "native-v1\narm64-v8a\nbase".getBytes(StandardCharsets.US_ASCII);
        String oldStamp = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(oldIdentity));
        Files.write(dir.resolve(".extract_stamp"), (oldStamp + "\n1").getBytes(StandardCharsets.UTF_8));
        Path apk = temporary.newFile().toPath();
        try (java.util.zip.ZipOutputStream zip = new java.util.zip.ZipOutputStream(Files.newOutputStream(apk))) {
            zip.putNextEntry(new java.util.zip.ZipEntry("lib/arm64-v8a/libold.so"));
            zip.write(9);
        }
        assertEquals(1, NativeExtraction.ensure(dir, "base", "arm64-v8a", () -> {
            java.util.Set<String> installed = new java.util.HashSet<>();
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(apk.toFile())) {
                NativeExtraction.extract(zip, dir.toFile(), "arm64-v8a", installed);
            }
            return installed.size();
        }));
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(so));
        assertEquals(PosixFilePermissions.fromString("r-x------"), Files.getPosixFilePermissions(so));
    }

    public static class SlotWorker {
        public static void main(String[] args) throws Exception {
            Path dir = Path.of(args[0]);
            NativeExtraction.ensure(dir, "base:split", "arm64", () -> {
                Files.createFile(dir.resolve("only-one-writer"));
                Files.write(dir.resolve("libtest.so"), new byte[]{3, 7});
                return 1;
            });
        }
    }

    @Test public void independentSlotProcessesShareOneExtraction() throws Exception {
        Path dir = temporary.newFolder().toPath();
        String workerClasses = Path.of(SlotWorker.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                + java.io.File.pathSeparator
                + Path.of(NativeExtraction.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        ProcessBuilder builder = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", workerClasses, SlotWorker.class.getName(), dir.toString()).inheritIO();
        List<Process> processes = new java.util.ArrayList<>();
        try {
            for (int i = 0; i < 4; i++) processes.add(builder.start());
            for (Process process : processes) {
                assertTrue(process.waitFor(15, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue());
            }
            assertArrayEquals(new byte[]{3, 7}, Files.readAllBytes(dir.resolve("libtest.so")));
        } finally {
            for (Process process : processes) process.destroyForcibly();
        }
    }
}
