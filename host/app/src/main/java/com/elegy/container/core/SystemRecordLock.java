package com.elegy.container.core;

import com.elegy.container.ContainerApp;
import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.Callable;

/** A JVM monitor for local contenders and an OS lock for transactions across guest slots. */
public enum SystemRecordLock {
    JOBS("job-scheduler.lock"), BROADCASTS("broadcast-pi.lock");

    private final String filename;

    SystemRecordLock(String filename) {
        this.filename = filename;
    }

    public synchronized <T> T run(Callable<T> operation) throws Exception {
        File directory = ContainerApp.get().createDeviceProtectedStorageContext().getNoBackupFilesDir();
        try (var file = new RandomAccessFile(new File(directory, filename), "rw");
             var lock = file.getChannel().lock()) {
            return operation.call();
        }
    }
}
