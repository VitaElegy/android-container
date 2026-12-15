package com.elegy.container.ui;

import static org.junit.Assert.*;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ApkSnapshotTest {
    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    private static ApkSnapshot.Result stage(Path source, File dir) throws IOException {
        try (FileInputStream in = new FileInputStream(source.toFile())) {
            return ApkSnapshot.stage(in, dir);
        }
    }

    @Test public void warmHitNeedsNoWriteAndSameSizeUpdateGetsNewDigest() throws Exception {
        File dir = tmp.newFolder();
        byte[] bytes = new byte[128 * 1024 + 37];
        Path source = Files.write(tmp.newFile().toPath(), bytes);
        ApkSnapshot.Result cold = stage(source, dir);
        assertFalse(cold.reused());
        assertEquals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)),
                cold.file().getName());
        assertEquals(PosixFilePermissions.fromString("r--------"),
                Files.getPosixFilePermissions(cold.file().toPath()));
        Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("r-x------"));
        try {
            ApkSnapshot.Result warm = stage(source, dir);
            assertTrue(warm.reused());
            assertEquals(cold.file(), warm.file());
        } finally {
            Files.setPosixFilePermissions(dir.toPath(), PosixFilePermissions.fromString("rwx------"));
        }
        bytes[bytes.length - 1] = 1;
        Files.write(source, bytes);
        ApkSnapshot.Result changed = stage(source, dir);
        assertFalse(changed.reused());
        assertNotEquals(cold.file(), changed.file());
        assertArrayEquals(bytes, Files.readAllBytes(changed.file().toPath()));
        assertEquals(2, dir.list().length);
    }

    @Test public void missingTruncatedOrWritableTargetIsRepublished() throws Exception {
        File dir = tmp.newFolder();
        Path source = Files.write(tmp.newFile().toPath(), new byte[]{1, 2, 3});
        Path target = stage(source, dir).file().toPath();
        Files.delete(target);
        assertFalse(stage(source, dir).reused());
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        assertFalse(stage(source, dir).reused());
        Files.delete(target);
        Files.write(target, new byte[]{1});
        assertFalse(stage(source, dir).reused());
        assertArrayEquals(Files.readAllBytes(source), Files.readAllBytes(target));
        assertEquals(1, dir.list().length);
    }

    @Test public void installedHitSkipsSourceReadButNewIdentityOrMissingFileForcesRead() throws Exception {
        File dir = tmp.newFolder();
        Path source = Files.write(tmp.newFile().toPath(), new byte[]{1, 2, 3});
        String path = source.toString();
        var first = new ApkSnapshot.InstalledFile(path, 1, 2, 3, 4, 5);
        File snapshot;
        try (FileInputStream in = new FileInputStream(source.toFile())) {
            var result = ApkSnapshot.stage(in, dir, first);
            assertFalse(result.digestHit());
            snapshot = result.file();
        }
        try (FileInputStream in = new FileInputStream(source.toFile())) {
            var hit = ApkSnapshot.stage(in, dir, first);
            assertTrue(hit.digestHit());
            assertEquals(snapshot, hit.file());
            assertEquals(0, in.getChannel().position());
        }
        Files.delete(snapshot.toPath());
        try (FileInputStream in = new FileInputStream(source.toFile())) {
            assertFalse(ApkSnapshot.stage(in, dir, first).digestHit());
            assertEquals(3, in.getChannel().position());
        }
        Files.write(source, new byte[]{4, 5, 6});
        try (FileInputStream in = new FileInputStream(source.toFile())) {
            var changed = new ApkSnapshot.InstalledFile(path, 1, 2, 3, 4, 6);
            var result = ApkSnapshot.stage(in, dir, changed);
            assertFalse(result.digestHit());
            assertNotEquals(snapshot, result.file());
        }
    }

    @Test public void abortedCopyLeavesNoTempFile() throws Exception {
        File dir = tmp.newFolder();
        Path source = Files.write(tmp.newFile().toPath(), new byte[]{1});
        Thread.currentThread().interrupt();
        try {
            assertThrows(IOException.class, () -> stage(source, dir));
        } finally {
            Thread.interrupted();
        }
        assertEquals(0, dir.list().length);
    }
}
