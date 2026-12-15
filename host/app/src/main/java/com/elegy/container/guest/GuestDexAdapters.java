package com.elegy.container.guest;

import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import com.elegy.container.core.DebugFlags;
import com.elegy.container.core.VirtualConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.FileVisitResult;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.Adler32;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.READ;
import static java.nio.file.StandardOpenOption.WRITE;

/** Ordered passes shared by the guest loader and structure tests. */
final class GuestDexAdapters {
    record Adapter(String name, DexCallSiteRewriter rewriter) {}

    // Bump when cache encoding or DEX emission (including policy thunks) changes.
    private static final String CACHE_VERSION = "v3";
    private static final int MAX_CACHE_KEYS = 4;
    private static final int MAX_CACHE_TEXT_BYTES = 256;

    private static final int DEX_HEADER_BYTES = 0x70;
    private static final int MAX_CACHE_DEX_BYTES = 64 * 1024 * 1024;
    private static final String OWNER_MARKER = ".container_dex_cache";
    // Bounded stripes serialize cold misses for the same canonical lock path.
    private static final ReentrantLock[] CACHE_LOCKS = new ReentrantLock[64];
    static {
        Arrays.setAll(CACHE_LOCKS, i -> new ReentrantLock());
    }

    static final List<Adapter> ADAPTERS = adapters(PolicyDexRules.REWRITER);

    private static List<Adapter> adapters(DexCallSiteRewriter policy) {
        return List.of(new Adapter("sensor", SensorDexRules.REWRITER),
                new Adapter("storage", StorageDexRules.REWRITER),
                new Adapter("audio", AudioDexRules.REWRITER),
                new Adapter("camera", CameraDexRules.REWRITER),
                new Adapter("policy", policy),
                new Adapter("identity", RuntimeIdentityDexRules.REWRITER));
    }

    static void rewrite(List<ByteBuffer> buffers, DexCallSiteRewriter policy,
                        File tempDir, File cacheRoot, String verifiedDigest,
                        VirtualConfiguration config, boolean allAdapters,
                        boolean hasCustomPolicy, boolean legacyStorage) throws IOException {
        long started = SystemClock.elapsedRealtime();
        List<Adapter> all = adapters(policy);
        long[] counts = new long[all.size()];

        List<DexCallSiteRewriter.Rule> mergedRules = new ArrayList<>();
        Map<DexCallSiteRewriter.Rule, String> ruleTags = new LinkedHashMap<>();
        Set<Object> seenSources = new HashSet<>();
        for (Adapter adapter : all) {
            if ("storage".equals(adapter.name()) && !legacyStorage) continue;
            if (!isEnabled(adapter.name(), config, allAdapters, hasCustomPolicy)) continue;
            for (DexCallSiteRewriter.Rule rule : adapter.rewriter().rules()) {
                if (seenSources.add(rule.source)) {
                    mergedRules.add(rule);
                    ruleTags.put(rule, adapter.name());
                }
            }
        }
        int hits = 0;
        int misses = 0;
        if (!mergedRules.isEmpty()) {
            DexCallSiteRewriter merged = new DexCallSiteRewriter(mergedRules, ruleTags);
            Set<String> activeTags = new HashSet<>(ruleTags.values());
            File cache = openCache(cacheRoot, verifiedDigest, ruleTags, buffers.size());
            int oomFallbacks = 0;
            for (int i = 0; i < buffers.size(); i++) {
                ByteBuffer input = buffers.get(i);
                int inputLen = input.remaining();
                FileChannel lock = null;
                ReentrantLock localLock = null;
                try {
                    CacheEntry entry = cache == null ? null : new CacheEntry(cache, "dex_" + i);
                    if (entry != null) {
                        CachedDex hit = entry.read(inputLen, all, activeTags);
                        if (hit == null) {
                            // The warm path never locks. On a cold launch, wait for a competing
                            // slot to finish this DEX, then check again before invoking dexlib2.
                            File lockFile = entry.file(".lock");
                            localLock = CACHE_LOCKS[Math.floorMod(lockFile.hashCode(), CACHE_LOCKS.length)];
                            localLock.lock();
                            lock = lock(lockFile);
                            if (lock != null) hit = entry.read(inputLen, all, activeTags);
                        }
                        if (hit != null) {
                            if (hit.buffer() != null) {
                                buffers.set(i, hit.buffer());
                                for (int j = 0; j < counts.length; j++) counts[j] += hit.counts()[j];
                            }
                            hits++;
                            continue;
                        }
                    }
                    DexCallSiteRewriter.Result adapted = merged.rewrite(input, tempDir);
                    if (adapted.unsupportedVersion != 0) {
                        Log.w("Container", "DEX_ADAPT unsupported_version=" + adapted.unsupportedVersion
                                + " buffer=" + i + " (unmodified)");
                    } else if (adapted.overflowed) {
                        Log.w("Container", "DEX_ADAPT overflow_fallback buffer=" + i
                                + " bytes=" + inputLen + " (unmodified)");
                    }
                    if (lock != null) entry.publish(inputLen, adapted, all);
                    if (adapted.sites > 0) {
                        buffers.set(i, adapted.buffer);
                        for (int j = 0; j < all.size(); j++) {
                            counts[j] += adapted.sitesByTag.getOrDefault(all.get(j).name(), 0);
                        }
                    }
                } catch (OutOfMemoryError oom) {
                    oomFallbacks++;
                    Log.w("Container", "DEX_ADAPT oom_fallback buffer=" + i
                            + " bytes=" + inputLen, oom);
                } finally {
                    closeLock(lock);
                    if (localLock != null) localLock.unlock();
                }
            }
            misses = buffers.size() - hits;
            if (oomFallbacks > 0) {
                Log.w("Container", "DEX_ADAPT oom_fallbacks=" + oomFallbacks + "/" + buffers.size());
            }
        }
        Log.i("Container", "DEX_ADAPT cache_hits=" + hits + " cache_misses=" + misses
                + " costMs=" + (SystemClock.elapsedRealtime() - started));
        for (int i = 0; i < all.size(); i++) {
            Log.i("Container", "DEX_ADAPT " + all.get(i).name() + "_sites_rewritten=" + counts[i]);
        }
    }

    private static String sha256(String text, int hexLen) {
        byte[] hash;
        try {
            hash = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
        StringBuilder hex = new StringBuilder(hexLen);
        for (int i = 0; i < hexLen / 2; i++) {
            hex.append(Character.forDigit((hash[i] & 0xff) >>> 4, 16));
            hex.append(Character.forDigit(hash[i] & 0xf, 16));
        }
        return hex.toString();
    }

    private static File openCache(File root, String verifiedDigest,
                                  Map<DexCallSiteRewriter.Rule, String> ruleTags, int dexCount) {
        if (root == null || verifiedDigest == null
                || !verifiedDigest.matches("[0-9a-f]{64}(:[0-9a-f]{64})*")) return null;
        // A split guest's digest is an ordered chain. Keep all splits in the key without
        // exceeding the filesystem's per-component length limit.
        String apkDigest = verifiedDigest.length() == 64 ? verifiedDigest : sha256(verifiedDigest, 64);
        List<String> rules = new ArrayList<>(ruleTags.size());
        ruleTags.forEach((rule, tag) -> rules.add(tag + "\n" + rule.cacheIdentity()));
        rules.sort(null);  // Rule maps do not have stable iteration order across processes.
        String rulesFingerprint = sha256(CACHE_VERSION + "\n" + dexCount + "\n"
                + String.join("\n", rules), 16);
        String prefix = apkDigest + "_";
        File dir = new File(root, prefix + rulesFingerprint);
        try {
            Path parent = root.toPath().toAbsolutePath().getParent();
            if (parent == null) return null;
            Files.createDirectories(parent);
            if (!Files.isDirectory(parent, NOFOLLOW_LINKS)) return null;
            if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) Files.createDirectories(root.toPath());
            if (!Files.isDirectory(root.toPath(), NOFOLLOW_LINKS)) return null;
            return ownsCacheDir(dir) || createCacheDir(root, dir, prefix)
                    ? dir.getCanonicalFile() : null;
        } catch (IOException | SecurityException ignored) {
            return null;
        }
    }

    private static synchronized boolean createCacheDir(File root, File dir, String prefix) throws IOException {
        // Serialize directory creation/pruning, not per-DEX reads or writes.
        try (FileChannel channel = FileChannel.open(new File(root, ".prune.lock").toPath(),
                     CREATE, WRITE, NOFOLLOW_LINKS)) {
            channel.lock();
            if (dir.mkdir()) {
                Files.createFile(new File(dir, OWNER_MARKER).toPath());
                pruneCache(root, dir, prefix);
            }
            return ownsCacheDir(dir);
        }
    }

    private static boolean ownsCacheDir(File dir) {
        return Files.isDirectory(dir.toPath(), NOFOLLOW_LINKS)
                && Files.isRegularFile(new File(dir, OWNER_MARKER).toPath(), NOFOLLOW_LINKS);
    }

    private record CacheKey(File dir, long modified) {}

    private static void pruneCache(File root, File current, String prefix) {
        File[] entries = root.listFiles();
        if (entries == null) return;
        List<CacheKey> matching = new ArrayList<>();
        for (File entry : entries) {
            if (entry.equals(current) || !ownsCacheDir(entry)) continue;
            if (entry.getName().startsWith(prefix)) matching.add(new CacheKey(entry, entry.lastModified()));
            else deleteCacheDir(entry);
        }
        matching.sort(Comparator.comparingLong(CacheKey::modified).reversed()
                .thenComparing(key -> key.dir().getName()));
        for (int i = MAX_CACHE_KEYS - 1; i < matching.size(); i++) deleteCacheDir(matching.get(i).dir());
    }

    private static void deleteCacheDir(File dir) {
        try {
            Files.walkFileTree(dir.toPath(), new SimpleFileVisitor<Path>() {
                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult postVisitDirectory(Path path, IOException failure) throws IOException {
                    if (failure == null) Files.deleteIfExists(path);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException | SecurityException ignored) {
            // A slot still writing this key may have raced pruning. Its result remains usable.
        }
    }

    private static FileChannel lock(File file) {
        FileChannel channel = null;
        boolean locked = false;
        try {
            channel = FileChannel.open(file.toPath(), CREATE, WRITE, NOFOLLOW_LINKS);
            channel.lock();
            locked = true;
            return channel;
        } catch (IOException | SecurityException ignored) {
            // Storage failure leaves the in-memory rewrite available.
            return null;
        } finally {
            if (!locked) closeLock(channel);
        }
    }

    private static void closeLock(FileChannel channel) {
        if (channel == null) return;
        try {
            channel.close();  // Closing the channel releases its file lock.
        } catch (IOException ignored) {
        }
    }

    private record CachedDex(ByteBuffer buffer, int[] counts) {
        private static final CachedDex SKIP = new CachedDex(null, null);
    }

    private record CacheEntry(File dir, String stem) {
        File file(String suffix) {
            return new File(dir, stem + suffix);
        }

        CachedDex read(int inputLen, List<Adapter> adapters, Set<String> activeTags) {
            try {
                String skip = readText(file(".skip"));
                if (skip != null && skip.trim().equals(Integer.toString(inputLen))) return CachedDex.SKIP;
            } catch (IOException | SecurityException ignored) {
                // A damaged skip marker doesn't prevent looking for a rewritten entry.
            }
            try {
                String meta = readText(file(".meta"));
                if (meta == null) return null;
                String[] lines = meta.split("\n");
                if (lines.length < 2 || !lines[0].equals("inputLen=" + inputLen)) return null;
                int[] sites = new int[adapters.size()];
                for (int i = 1; i < lines.length; i++) {
                    int sep = lines[i].indexOf('=');
                    if (sep <= 0) return null;
                    String tag = lines[i].substring(0, sep);
                    if (!activeTags.contains(tag)) return null;
                    int index = 0;
                    while (!adapters.get(index).name().equals(tag)) index++;
                    int count = Integer.parseInt(lines[i].substring(sep + 1));
                    if (count <= 0 || sites[index] != 0) return null;
                    sites[index] = count;
                }
                Path bin = file(".bin").toPath();
                if (!Files.isRegularFile(bin, NOFOLLOW_LINKS)) return null;
                try (FileChannel channel = FileChannel.open(bin, READ, NOFOLLOW_LINKS)) {
                    long size = channel.size();
                    if (size < DEX_HEADER_BYTES || size > MAX_CACHE_DEX_BYTES) return null;
                    ByteBuffer header = ByteBuffer.allocate(DEX_HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN);
                    if (!readFully(channel, header)) return null;
                    header.flip();
                    if (!DexCallSiteRewriter.supportsVersion(DexCallSiteScanner.version(header))
                            || header.getInt(0x20) != size || header.getInt(0x24) != DEX_HEADER_BYTES
                            || header.getInt(0x28) != 0x12345678) return null;
                    ByteBuffer dex = ByteBuffer.allocateDirect((int) size);
                    dex.put(header);
                    if (!readFully(channel, dex)) return null;
                    dex.flip();
                    return checksumMatches(dex) ? new CachedDex(dex, sites) : null;
                }
            } catch (IOException | IllegalArgumentException | SecurityException ignored) {
                return null;
            }
        }

        void publish(int inputLen, DexCallSiteRewriter.Result adapted, List<Adapter> adapters) {
            File binTemp = null;
            File textTemp = null;
            try {
                boolean rewritten = adapted.sites > 0;
                if (rewritten && adapted.buffer.remaining() > MAX_CACHE_DEX_BYTES) return;
                File textFile = file(rewritten ? ".meta" : ".skip");
                String text = Integer.toString(inputLen);
                if (rewritten) {
                    StringBuilder meta = new StringBuilder("inputLen=").append(inputLen).append('\n');
                    for (Adapter adapter : adapters) {
                        Integer count = adapted.sitesByTag.get(adapter.name());
                        if (count != null) meta.append(adapter.name()).append('=').append(count).append('\n');
                    }
                    text = meta.toString();
                }
                textTemp = tempFile();
                write(textTemp, ByteBuffer.wrap(text.getBytes(StandardCharsets.US_ASCII)));
                if (rewritten) {
                    File bin = file(".bin");
                    binTemp = tempFile();
                    write(binTemp, adapted.buffer.slice());
                    if (!binTemp.renameTo(bin)) return;
                }
                // The receipt is the commit point. All writers for this key/index have the
                // same input and rules, so replacing a published pair is safe as well.
                textTemp.renameTo(textFile);
            } catch (IOException | SecurityException ignored) {
                // Storage failure must not discard a successful in-memory rewrite.
            } finally {
                deleteTemp(binTemp);
                deleteTemp(textTemp);
            }
        }

        private File tempFile() throws IOException {
            return File.createTempFile("tmp_" + Process.myPid() + "_" + Thread.currentThread().getId() + "_",
                    ".tmp", dir);
        }
    }

    private static String readText(File file) throws IOException {
        Path path = file.toPath();
        if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) return null;
        try (FileChannel channel = FileChannel.open(path, READ, NOFOLLOW_LINKS)) {
            long size = channel.size();
            if (size <= 0 || size > MAX_CACHE_TEXT_BYTES) return null;
            ByteBuffer text = ByteBuffer.allocate((int) size);
            return readFully(channel, text) ? new String(text.array(), StandardCharsets.US_ASCII) : null;
        }
    }

    private static boolean readFully(FileChannel channel, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (channel.read(buffer) < 0) return false;
        }
        return true;
    }

    private static boolean checksumMatches(ByteBuffer dex) {
        ByteBuffer data = dex.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        long expected = Integer.toUnsignedLong(data.getInt(8));
        data.position(12);
        Adler32 checksum = new Adler32();
        checksum.update(data);
        return checksum.getValue() == expected;
    }

    private static void write(File file, ByteBuffer bytes) throws IOException {
        try (FileChannel channel = FileChannel.open(file.toPath(), WRITE, NOFOLLOW_LINKS)) {
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(false);
        }
    }

    private static void deleteTemp(File file) {
        if (file == null) return;
        try {
            file.delete();
        } catch (SecurityException ignored) {
        }
    }

    private static boolean isEnabled(String name, VirtualConfiguration config,
                                     boolean allAdapters, boolean hasCustomPolicy) {
        if (allAdapters) return true;
        return switch (name) {
            case "sensor" -> DebugFlags.on("debug.container.sensor")
                    || (config != null && config.sensorEnabled());
            case "audio" -> DebugFlags.on("debug.container.audio")
                    || DebugFlags.on("debug.container.audio_probe")
                    || (config != null && config.audioEnabled());
            case "camera" -> DebugFlags.on("debug.container.camera")
                    || DebugFlags.on("debug.container.camera_probe")
                    || (config != null && config.cameraEnabled());
            case "policy" -> hasCustomPolicy || DebugFlags.on("debug.container.policy")
                    || DebugFlags.on("debug.container.l3l5_probe")
                    || (config != null && config.policyEnabled());
            case "storage" -> !DebugFlags.on("debug.container.storage_off");
            case "identity" -> DebugFlags.on("debug.container.identity")
                    || (config != null && (config.identityEnabled() || config.hasCustomModel()));
            default -> false;
        };
    }

    private GuestDexAdapters() {}
}
