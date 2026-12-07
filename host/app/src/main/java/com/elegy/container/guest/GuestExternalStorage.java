package com.elegy.container.guest;

import java.io.File;
import java.io.IOException;

/** Primary app-specific external paths backed by the existing guest sandbox. */
public final class GuestExternalStorage {
    private final File dataRoot;
    private final JavaIoHook.PathRule[] rules;

    public GuestExternalStorage(String pkg, int userId, String dataRoot) {
        this.dataRoot = new File(dataRoot).getAbsoluteFile();
        rules = rules(pkg, userId, new File(this.dataRoot, "ext").getPath());
    }

    // Keep these aliases in sync with configure_external_paths() in io_hook.c.
    static JavaIoHook.PathRule[] rules(String pkg, int userId, String extRoot) {
        String[] volumes = {"/storage/emulated/" + userId, "/storage/emulated/0",
                "/sdcard", "/storage/self/primary", "/mnt/user/" + userId + "/primary"};
        String[] kinds = {"data", "obb", "media"};
        JavaIoHook.PathRule[] result = new JavaIoHook.PathRule[volumes.length * kinds.length];
        int i = 0;
        for (String kind : kinds) {
            // Retain the existing data/OBB backing directory for installed guests.
            String root = kind.equals("media") ? extRoot + "_media" : extRoot;
            for (String volume : volumes) {
                result[i++] = new JavaIoHook.PathRule(volume + "/Android/" + kind + "/" + pkg, root);
            }
        }
        return result;
    }

    public boolean ensureDirectory(String path) {
        if (path == null) return false;
        for (JavaIoHook.PathRule rule : rules) {
            String suffix = JavaIoHook.matchPrefix(path, rule.prefix);
            if (suffix != null) {
                ensureDirectory(rule.targetRoot, suffix);
                return true;
            }
        }
        return false;
    }

    private void ensureDirectory(String backingRoot, String suffix) {
        try {
            // Check before mkdirs, not just after it. Do not follow an existing link outside
            // the guest or allow a path segment to walk up out of an external backing root.
            File directory = new File(backingRoot + suffix);
            String sandbox = dataRoot.getCanonicalPath();
            String root = new File(backingRoot).getCanonicalPath();
            String target = directory.getCanonicalPath();
            if (!directory.toPath().normalize().equals(directory.toPath())
                    || !contains(sandbox, root) || !contains(root, target)) {
                throw new SecurityException("guest external directory escaped sandbox");
            }
            if ((!directory.isDirectory() && !directory.mkdirs() && !directory.isDirectory())
                    || !directory.canWrite() || !directory.canExecute()) {
                throw new IllegalStateException("guest external directory unavailable");
            }
        } catch (IOException e) {
            throw new IllegalStateException("guest external directory unavailable", e);
        }
    }

    private static boolean contains(String root, String path) {
        return path.equals(root) || path.startsWith(root + File.separator);
    }
}
