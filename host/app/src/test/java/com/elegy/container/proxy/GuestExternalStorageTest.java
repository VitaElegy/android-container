package com.elegy.container.proxy;

import static org.junit.Assert.*;

import com.elegy.container.guest.GuestExternalStorage;

import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GuestExternalStorageTest {
    private static final String GUEST = "example.guest";
    private static final String HOST = "example.host";
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    interface Mount {
        void mkdirs(String pkg, String path);
        void fixupAppDir(String path);
    }

    @Test public void routesContextImplCallsToWritableGuestDirectories() throws Exception {
        Path sandbox = temp.newFolder().toPath();
        GuestExternalStorage storage = new GuestExternalStorage(GUEST, 12, sandbox.toString());
        Method mkdirs = Mount.class.getMethod("mkdirs", String.class, String.class);
        Method fixup = Mount.class.getMethod("fixupAppDir", String.class);
        String primary = "/storage/emulated/12/Android/";

        assertTrue(handle(storage, mkdirs, HOST, primary + "data/" + GUEST + "/files/data"));
        assertTrue(handle(storage, mkdirs, GUEST, primary + "data/" + GUEST + "/files"));
        assertTrue(handle(storage, mkdirs, HOST, "/storage/emulated/0/Android/data/" + GUEST + "/cache"));
        assertTrue(handle(storage, mkdirs, HOST, "/sdcard/Android/obb/" + GUEST));
        assertTrue(handle(storage, fixup, "/mnt/user/12/primary/Android/obb/" + GUEST + "/assets"));
        assertTrue(handle(storage, fixup, "/storage/self/primary/Android/media/" + GUEST));

        assertTrue(Files.isWritable(sandbox.resolve("ext/files/data")));
        assertTrue(Files.isDirectory(sandbox.resolve("ext/cache")));
        assertTrue(Files.isDirectory(sandbox.resolve("ext/assets")));
        assertTrue(Files.isDirectory(sandbox.resolve("ext_media")));
    }

    @Test public void doesNotClaimForeignPackagesUsersVolumesOrUnrelatedOps() throws Exception {
        Path sandbox = temp.newFolder().toPath();
        GuestExternalStorage storage = new GuestExternalStorage(GUEST, 12, sandbox.toString());
        Method mkdirs = Mount.class.getMethod("mkdirs", String.class, String.class);
        Method fixup = Mount.class.getMethod("fixupAppDir", String.class);
        String primary = "/storage/emulated/12/Android/data/";
        assertFalse(handle(storage, mkdirs, "example.foreign", primary + GUEST));
        assertFalse(handle(storage, mkdirs, HOST, primary + HOST));
        assertFalse(handle(storage, fixup, primary + GUEST + ".other/cache"));
        assertFalse(handle(storage, fixup, "/storage/emulated/13/Android/data/" + GUEST));
        assertFalse(handle(storage, fixup, "/storage/1234-5678/Android/data/" + GUEST));
        assertFalse(Files.exists(sandbox.resolve("ext")));
    }

    @Test public void rejectsTraversalLinksAndFileCollisionsRatherThanReturningSuccess() throws Exception {
        Path sandbox = temp.newFolder().toPath();
        Path outside = temp.newFolder().toPath();
        GuestExternalStorage storage = new GuestExternalStorage(GUEST, 0, sandbox.toString());
        String dir = "/storage/emulated/0/Android/data/" + GUEST;
        Files.createDirectory(sandbox.resolve("ext"));
        Files.createSymbolicLink(sandbox.resolve("ext/link"), outside);
        Files.createFile(sandbox.resolve("ext/collision"));
        assertThrows(SecurityException.class, () -> storage.ensureDirectory(dir + "/../outside"));
        assertThrows(SecurityException.class, () -> storage.ensureDirectory(dir + "/link/child"));
        assertThrows(IllegalStateException.class, () -> storage.ensureDirectory(dir + "/collision"));
        assertFalse(Files.exists(outside.resolve("child")));
    }

    private static boolean handle(GuestExternalStorage storage, Method method, Object... args) {
        return SystemServiceProxies.handleGuestStorageDirectory(storage, GUEST, HOST, method, args);
    }
}
