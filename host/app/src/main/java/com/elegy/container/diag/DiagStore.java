package com.elegy.container.diag;

import android.content.Context;
import android.os.FileObserver;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

public final class DiagStore {
    private static final Object JVM_LOCK = new Object();
    private final File dir;

    public DiagStore(Context ctx) { dir = new File(ctx.getFilesDir(), "diag_reports"); }
    private interface Operation<T> { T run() throws IOException, JSONException; }

    private <T> T locked(Operation<T> op) throws IOException {
        synchronized (JVM_LOCK) {
            Files.createDirectories(dir.toPath());
            // Never unlink the lock inode, including during clearAll.
            try (RandomAccessFile lock = new RandomAccessFile(new File(dir, ".lock"), "rw");
                 FileLock held = lock.getChannel().lock()) {
                return op.run();
            } catch (JSONException | IllegalArgumentException e) {
                throw new IOException("诊断文件格式无效", e);
            }
        }
    }

    private File file(String id) throws IOException {
        try {
            if (id != null && UUID.fromString(id).toString().equals(id)) return new File(dir, id + ".json");
        } catch (IllegalArgumentException ignored) {}
        throw new IOException("诊断编号无效");
    }

    private DiagReport read(File f) throws IOException, JSONException {
        if (!f.exists()) return null;
        DiagReport r = DiagReport.fromJson(new JSONObject(new String(
                Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8)));
        if (!file(r.reportId).equals(f)) throw new JSONException("诊断编号不匹配");
        return r;
    }

    private void write(DiagReport r) throws IOException, JSONException {
        write(file(r.reportId), r.toJson());
    }

    private void write(File target, JSONObject data) throws IOException {
        File tmp = Files.createTempFile(dir.toPath(), ".report-", ".tmp",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))).toFile();
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data.toString().getBytes(StandardCharsets.UTF_8));
                out.getFD().sync();
            }
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp.toPath());
        }
    }

    private File checkpoint(int slot, int generation) {
        return new File(dir, ".ckpt_slot_" + slot + "_gen_" + generation + ".json");
    }

    void saveCheckpoint(JSONObject snapshot) throws IOException {
        locked(() -> {
            int slot = snapshot.getInt("slot");
            File target = checkpoint(slot, snapshot.getInt("generation"));
            write(target, snapshot);
            // A registry restart or intentional recycle can leave no death callback. Only
            // prune older generations of this slot after their pending death workers had time.
            File[] older = dir.listFiles((d, name) -> name.startsWith(".ckpt_slot_" + slot + "_gen_"));
            if (older != null) for (File f : older) {
                if (!f.equals(target) && f.lastModified() < System.currentTimeMillis() - 86400000L)
                    Files.deleteIfExists(f.toPath());
            }
            return null;
        });
    }

    DiagReport saveDeath(DiagReport death) throws IOException {
        return locked(() -> {
            File ckpt = checkpoint(death.slot, death.generation);
            DiagReport merged = death;
            boolean consume = false;
            if (ckpt.isFile()) {
                try {
                    JSONObject data = new JSONObject(new String(Files.readAllBytes(ckpt.toPath()),
                            StandardCharsets.UTF_8));
                    if (data.getInt("pid") == death.pid && data.getInt("slot") == death.slot
                            && data.getInt("generation") == death.generation
                            && data.getString("guestPkg").equals(death.guestPkg)) {
                        consume = true;
                        List<DiagBreadcrumb> steps = new ArrayList<>(death.breadcrumbs);
                        JSONArray slotSteps = data.getJSONArray("breadcrumbs");
                        for (int i = 0; i < slotSteps.length(); i++) {
                            steps.add(DiagBreadcrumb.fromJson(slotSteps.getJSONObject(i)));
                        }
                        steps.sort(Comparator.comparingLong(b -> b.timestampMs));
                        JSONArray timeline = new JSONArray();
                        for (DiagBreadcrumb b : steps) timeline.put(b.toJson());
                        JSONObject json = death.toJson().put("breadcrumbs", timeline)
                                .put("proxyStatus", data.getJSONObject("proxyStatus"));
                        for (String key : new String[]{"guestVersionCode", "guestTargetSdk", "guestVersionName"}) {
                            if (data.has(key)) json.put(key, data.get(key));
                        }
                        merged = DiagReport.fromJson(json);
                    }
                } catch (JSONException | IOException ignored) {
                    // A damaged checkpoint must not suppress the independent exit report.
                    consume = true;
                }
            }
            File target = file(death.reportId);
            if (target.exists()) merged = read(target);
            else write(merged);
            if (consume) Files.deleteIfExists(ckpt.toPath());
            recent();
            return merged;
        });
    }

    private List<DiagReport> recent() throws IOException {
        List<DiagReport> all = new ArrayList<>();
        File[] files = dir.listFiles();
        if (files == null) throw new IOException("无法读取诊断目录");
        for (File f : files) {
            if (f.getName().endsWith(".tmp")) Files.deleteIfExists(f.toPath());
            if (f.getName().startsWith(".ckpt_slot_")) {
                continue;
            }
            if (!f.getName().endsWith(".json")) continue;
            try {
                DiagReport r = read(f);
                if (r != null) all.add(r);
            } catch (JSONException | IllegalArgumentException ignored) {
                // A damaged record must not hide the remaining history.
                Files.deleteIfExists(f.toPath());
            }
        }
        all.sort(Comparator.comparingLong((DiagReport r) -> r.createdAtMs).reversed()
                .thenComparing(r -> r.reportId));
        while (all.size() > 30) {
            DiagReport oldest = all.remove(all.size() - 1);
            remove(oldest.reportId);
        }
        return all;
    }

    public void save(DiagReport report) throws IOException {
        locked(() -> {
            // Reports are immutable. An old capture retried after upload must not reset its receipt.
            if (!file(report.reportId).exists()) write(report);
            recent();
            return null;
        });
    }
    public List<DiagReport> listRecent() throws IOException { return locked(this::recent); }
    public DiagReport getById(String id) throws IOException { return locked(() -> read(file(id))); }

    public void markUploaded(String id, String receiptId) throws IOException {
        updateStatus(id, DiagReport.UploadStatus.UPLOADED, receiptId);
    }
    void updateStatus(String id, DiagReport.UploadStatus status, String receipt) throws IOException {
        locked(() -> {
            DiagReport r = read(file(id));
            if (r != null && r.uploadStatus != DiagReport.UploadStatus.UPLOADED) {
                write(DiagReport.fromJson(r.toJson().put("uploadStatus", status.name())
                        .put("serverReceiptId", DiagRedactor.scrub(receipt))));
            }
            return null;
        });
    }
    private File seenFile(String id) throws IOException {
        return new File(dir, file(id).getName() + ".seen");
    }

    public void markSeen(String id) throws IOException {
        locked(() -> {
            if (file(id).exists()) seenFile(id).createNewFile();
            return null;
        });
    }

    private void remove(String id) throws IOException {
        Files.deleteIfExists(seenFile(id).toPath());
        Files.deleteIfExists(file(id).toPath());
    }

    public void delete(String id) throws IOException {
        locked(() -> { remove(id); return null; });
    }
    public void clearAll() throws IOException {
        locked(() -> {
            for (DiagReport r : recent()) remove(r.reportId);
            File[] checkpoints = dir.listFiles((d, name) -> name.startsWith(".ckpt_slot_"));
            if (checkpoints != null) for (File f : checkpoints) Files.deleteIfExists(f.toPath());
            return null;
        });
    }

    public FileObserver observeReports(Runnable published) throws IOException {
        Files.createDirectories(dir.toPath());
        FileObserver observer = new FileObserver(dir, FileObserver.MOVED_TO) {
            @Override public void onEvent(int event, String name) {
                if (name != null && !name.startsWith(".") && name.endsWith(".json")) published.run();
            }
        };
        observer.startWatching();
        return observer;
    }

    public DiagReport getLatestUnseenCrash(long sinceMs) throws IOException {
        return getLatestUnseenCrash(sinceMs, Long.MAX_VALUE, null, -1, -1);
    }

    public DiagReport getLatestUnseenCrash(long sinceMs, long until, String pkg, int slot,
                                            int generation) throws IOException {
        return getLatestUnseenCrash(sinceMs, until, pkg, slot, generation, false);
    }

    /** Optionally include a decoded Activity failure arriving after the synchronous launch receipt. */
    public DiagReport getLatestUnseenCrash(long sinceMs, long until, String pkg, int slot,
                                            int generation, boolean includeDecode) throws IOException {
        return locked(() -> {
            List<DiagReport> candidates = new ArrayList<>();
            for (DiagReport r : recent()) {
                if (r.createdAtMs < sinceMs || r.createdAtMs > until
                        || (pkg != null && !pkg.equals(r.guestPkg))
                        || (slot >= 0 && slot != r.slot)
                        || (generation >= 0 && generation != r.generation)) continue;
                if ((includeDecode && r.isAsyncLaunchFailure()) || r.stage == DiagStage.SLOT_DEATH ||
                        (r.stage == DiagStage.RUNTIME_CRASH && r.processName.matches(".*:p[0-7]"))) {
                    candidates.add(r);
                }
            }
            for (DiagReport r : candidates) {
                DiagReport cause = r;
                if (r.stage == DiagStage.SLOT_DEATH) {
                    for (DiagReport crash : candidates) {
                        if (crash.stage == DiagStage.RUNTIME_CRASH && crash.pid == r.pid && crash.slot == r.slot
                                && crash.generation == r.generation && crash.guestPkg.equals(r.guestPkg)) {
                            cause = crash;
                            break;
                        }
                    }
                }
                if (!seenFile(cause.reportId).exists() && !seenFile(r.reportId).exists()) return cause;
            }
            return null;
        });
    }
}
