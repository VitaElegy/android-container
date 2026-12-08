package com.elegy.container.core;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Properties;

/**
 * 跨进程虚拟化配置：原子替换 + 单调版本。
 *
 * <p>格式固定为 version/updated/payload 三个键；读取端只接受完整文件，
 * 半写或损坏一律回退到 version=0，由调用方重新 apply。</p>
 */
public final class VirtualConfigStore {

    private static final String KEY_VERSION = "version";
    private static final String KEY_UPDATED = "updated";
    private static final String KEY_PAYLOAD = "payload";

    private static final ConcurrentHashMap<String, Object> JVM_LOCKS = new ConcurrentHashMap<>();
    private final File file;

    public VirtualConfigStore(File dir) {
        this.file = new File(dir, "virtual-config.properties");
    }

    public static final class Snapshot {
        public final long version;
        public final long updatedAtMillis;
        public final String payload;

        Snapshot(long version, long updatedAtMillis, String payload) {
            this.version = version;
            this.updatedAtMillis = updatedAtMillis;
            this.payload = payload;
        }
    }

    public synchronized Snapshot read() {
        Snapshot empty = new Snapshot(0L, 0L, "");
        if (!file.isFile()) return empty;
        Properties p = new Properties();
        try (FileInputStream in = new FileInputStream(file)) {
            p.load(in);
            long v = Long.parseLong(p.getProperty(KEY_VERSION, "0"));
            long u = Long.parseLong(p.getProperty(KEY_UPDATED, "0"));
            return new Snapshot(v, u, p.getProperty(KEY_PAYLOAD, ""));
        } catch (IOException | RuntimeException e) {
            return empty;
        }
    }

    /** 原子写入新版本；返回提交后的版本号。 */
    public Snapshot apply(String payload) throws IOException {
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()
                && !parent.isDirectory()) {
            throw new IOException("config dir unavailable: " + parent);
        }
        Object jvmLock = JVM_LOCKS.computeIfAbsent(file.getAbsolutePath(), k -> new Object());
        synchronized (jvmLock) {
            File lockFile = new File(parent, file.getName() + ".lock");
            try (FileChannel ch = FileChannel.open(lockFile.toPath(),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = ch.lock()) {
                return applyLocked(payload);
            }
        }
    }

    private synchronized Snapshot applyLocked(String payload) throws IOException {
        Snapshot old = read();
        long now = System.currentTimeMillis();
        long version = Math.max(old.version + 1, now);
        Properties p = new Properties();
        p.setProperty(KEY_VERSION, Long.toString(version));
        p.setProperty(KEY_UPDATED, Long.toString(now));
        p.setProperty(KEY_PAYLOAD, payload == null ? "" : payload);
        File parent = file.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new IOException("config dir unavailable: " + parent);
        }
        File tmp = new File(parent, file.getName() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            p.store(out, null);
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) {
            throw new IOException("config rename failed");
        }
        return new Snapshot(version, now, payload == null ? "" : payload);
    }

    /** 仅测试用：损坏文件后读取必须回退到 version=0。 */
    static byte[] corruptBytes() {
        return "{not:properties".getBytes(StandardCharsets.UTF_8);
    }
}
