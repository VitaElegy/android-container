package com.elegy.container.guest;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.MediaSyncEvent;
import android.os.Looper;
import android.util.Log;

import com.elegy.container.core.DebugFlags;
import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.NativeIo;

import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Objects;
import java.util.function.Supplier;

import static android.media.AudioFormat.*;
import static android.media.AudioRecord.*;

/** Receiver-first entry points exported to rewritten guest DEX. */
public final class GuestAudioBridge {
    private static final String TAG = "Container";
    // Choose a mode for each receiver, so a config push never sends half a recording
    // (or a synthetic object with no platform peer) down the other path.
    private static final Runnable PLATFORM = () -> {};
    private static final boolean PROBE = DebugFlags.on("debug.container.audio_probe");
    static final int DEFAULT_RATE = 48000;
    static final int PCM_CHUNK = 2048;

    private GuestAudioBridge() {}

    private static boolean isEnabled() {
        return DebugFlags.on("debug.container.audio") || GuestRuntime.configFlag("audio");
    }

    public static AudioRecord build(AudioRecord.Builder builder) {
        Objects.requireNonNull(builder);
        trace("AudioRecord.build");
        if (!isEnabled()) {
            AudioRecord record = builder.build();
            StateTable.get(record, () -> PLATFORM);
            return record;
        }
        try {
            if (HiddenApi.getField(builder, "mAudioPlaybackCaptureConfiguration") != null) {
                throw new UnsupportedOperationException("Playback capture is not synthetic microphone input");
            }
            AudioFormat format = (AudioFormat) HiddenApi.getField(builder, "mFormat");
            AudioAttributes attributes = (AudioAttributes) HiddenApi.getField(builder, "mAttributes");
            if (attributes == null) {
                builder.setAudioSource(MediaRecorder.AudioSource.DEFAULT);
                attributes = (AudioAttributes) HiddenApi.getField(builder, "mAttributes");
            }
            int rate = format == null || format.getSampleRate() == 0
                    ? DEFAULT_RATE : format.getSampleRate();
            int encoding = format == null ? ENCODING_PCM_16BIT : format.getEncoding();
            if (encoding == ENCODING_DEFAULT || encoding == ENCODING_INVALID) {
                encoding = ENCODING_PCM_16BIT;
            }
            int mask = format == null ? 0 : format.getChannelMask();
            int indexMask = format == null ? 0 : format.getChannelIndexMask();
            int channels = mask == 0 && indexMask == 0 ? 1 : format.getChannelCount();
            if (mask == 0 && indexMask == 0) mask = CHANNEL_IN_MONO;
            int bytes = bytesPerSample(encoding);
            int buffer = (int) HiddenApi.getField(builder, "mBufferSizeInBytes");
            if (bytes == 0 || channels <= 0 || buffer % (channels * bytes) != 0) {
                throw new UnsupportedOperationException("Unsupported synthetic AudioRecord format or buffer size");
            }

            // AOSP API 31–36 routing-proxy constructor: zero means no native recorder.
            // Leave framework mState uninitialized so unbridged methods cannot access a native input.
            Constructor<AudioRecord> constructor = AudioRecord.class.getDeclaredConstructor(long.class);
            constructor.setAccessible(true);
            AudioRecord record = constructor.newInstance(0L);
            HiddenApi.setField(record, "mSampleRate", rate);
            HiddenApi.setField(record, "mAudioFormat", encoding);
            HiddenApi.setField(record, "mChannelCount", channels);
            HiddenApi.setField(record, "mChannelMask", mask);
            HiddenApi.setField(record, "mChannelIndexMask", indexMask);
            HiddenApi.setField(record, "mInitializationLooper",
                    Looper.myLooper() != null ? Looper.myLooper() : Looper.getMainLooper());
            HiddenApi.setField(record, "mAudioAttributes", attributes);
            HiddenApi.setField(record, "mRecordSource", HiddenApi.call(attributes, null,
                    "getCapturePreset", new Class<?>[0]));
            int pcmEncoding = encoding;
            StateTable.get(record, () -> new Capture(rate, channels, pcmEncoding,
                    buffer == 0 ? Math.max(1, rate / 50) : buffer / (channels * bytes)));
            return record;
        } catch (UnsupportedOperationException e) {
            throw e;
        } catch (Exception e) {
            // Do not fall back to the microphone if a vendor changes these internals.
            throw new UnsupportedOperationException("Cannot create synthetic AudioRecord", e);
        }
    }

    // The public legacy constructor remains an invoke-direct. Android leaves a valid Java
    // object with config fields filled even if native setup is denied. Adopt it without
    // calling platform start/read, and release any native resources on explicit release.
    private static Capture capture(AudioRecord r) {
        Runnable state = StateTable.get(r, () -> isEnabled() ? legacyCapture(r) : PLATFORM);
        return state instanceof Capture capture ? capture : null;
    }

    private static Capture legacyCapture(AudioRecord r) {
        int rate = r.getSampleRate() > 0 ? r.getSampleRate() : DEFAULT_RATE;
        int channels = r.getChannelCount();
        int encoding = r.getAudioFormat();
        int bytes = bytesPerSample(encoding);
        int frames = 0;
        if (channels > 0 && bytes > 0) {
            try {
                frames = (int) HiddenApi.getField(r, "mNativeBufferSizeInBytes") / (channels * bytes);
            } catch (Exception ignored) {
                frames = Math.max(1, rate / 50);
            }
        }
        return new Capture(rate, channels, encoding, frames);
    }

    static void trace(String entry) {
        if (PROBE) Log.i(TAG, "AUDIO_API entry=" + entry + " mode="
                + (isEnabled() ? "synthetic" : "platform"));
    }

    public static void startRecording(AudioRecord r) {
        if (capture(r) == null) r.startRecording();
        else synchronized (r) { capture(r).start(); }
    }

    public static void startRecording(AudioRecord r, MediaSyncEvent event) {
        if (capture(r) == null) r.startRecording(event);
        else if (Objects.requireNonNull(event).getType() == MediaSyncEvent.SYNC_EVENT_NONE) {
            startRecording(r);
        } else {
            throw new UnsupportedOperationException("Synthetic audio has no platform sync session");
        }
    }

    public static void stop(AudioRecord r) {
        if (capture(r) == null) r.stop();
        else synchronized (r) { capture(r).stop(); }
    }

    public static void release(AudioRecord r) {
        if (capture(r) == null) r.release();
        else synchronized (r) {
            Capture state = capture(r);
            if (!state.released) {
                state.released = true;
                state.run();
                r.release();
            }
        }
    }

    public static int getState(AudioRecord r) {
        if (capture(r) == null) return r.getState();
        synchronized (r) { return capture(r).initialized() ? STATE_INITIALIZED : STATE_UNINITIALIZED; }
    }

    public static int getRecordingState(AudioRecord r) {
        if (capture(r) == null) return r.getRecordingState();
        synchronized (r) {
            return capture(r).session == 0 ? RECORDSTATE_STOPPED : RECORDSTATE_RECORDING;
        }
    }

    public static int getBufferSizeInFrames(AudioRecord r) {
        if (capture(r) == null) return r.getBufferSizeInFrames();
        synchronized (r) {
            Capture state = capture(r);
            return state.initialized() ? state.bufferFrames : ERROR_INVALID_OPERATION;
        }
    }

    public static int read(AudioRecord r, short[] out, int offset, int size) {
        return capture(r) != null ? read(r, out, offset, size, READ_BLOCKING) : r.read(out, offset, size);
    }

    public static int read(AudioRecord r, short[] out, int offset, int size, int mode) {
        if (capture(r) == null) return r.read(out, offset, size, mode);
        synchronized (r) {
            Capture c = capture(r);
            if (!c.initialized() || c.encoding != ENCODING_PCM_16BIT) return ERROR_INVALID_OPERATION;
            if (!valid(mode, out == null ? -1 : out.length, offset, size)) return ERROR_BAD_VALUE;
            return c.pull(size / c.channels, (pcm, n, frame) -> {
                for (int i = 0, p = offset + frame * c.channels; i < n; i++) {
                    for (int ch = 0; ch < c.channels; ch++) out[p++] = pcm[i];
                }
            }) * c.channels;
        }
    }

    public static int read(AudioRecord r, byte[] out, int offset, int size) {
        return capture(r) != null ? read(r, out, offset, size, READ_BLOCKING) : r.read(out, offset, size);
    }

    public static int read(AudioRecord r, byte[] out, int offset, int size, int mode) {
        if (capture(r) == null) return r.read(out, offset, size, mode);
        synchronized (r) {
            Capture c = capture(r);
            if (!c.initialized() || c.encoding == ENCODING_PCM_FLOAT) return ERROR_INVALID_OPERATION;
            if (!valid(mode, out == null ? -1 : out.length, offset, size)) return ERROR_BAD_VALUE;
            return c.readBytes(ByteBuffer.wrap(out, offset, size), size);
        }
    }

    public static int read(AudioRecord r, float[] out, int offset, int size, int mode) {
        if (capture(r) == null) return r.read(out, offset, size, mode);
        synchronized (r) {
            Capture c = capture(r);
            if (!c.initialized() || c.encoding != ENCODING_PCM_FLOAT) return ERROR_INVALID_OPERATION;
            if (!valid(mode, out == null ? -1 : out.length, offset, size)) return ERROR_BAD_VALUE;
            return c.pull(size / c.channels, (pcm, n, frame) -> {
                for (int i = 0, p = offset + frame * c.channels; i < n; i++) {
                    for (int ch = 0; ch < c.channels; ch++) out[p++] = pcm[i] / 32768f;
                }
            }) * c.channels;
        }
    }

    public static int read(AudioRecord r, ByteBuffer out, int size) {
        return capture(r) != null ? read(r, out, size, READ_BLOCKING) : r.read(out, size);
    }

    public static int read(AudioRecord r, ByteBuffer out, int size, int mode) {
        if (capture(r) == null) return r.read(out, size, mode);
        synchronized (r) {
            Capture c = capture(r);
            if (!c.initialized()) return ERROR_INVALID_OPERATION;
            if (out == null || size < 0 || !validMode(mode)) return ERROR_BAD_VALUE;
            if (!out.isDirect()) return 0;
            if (out.isReadOnly()) return ERROR_BAD_VALUE;
            // The platform writes at the buffer base without moving position or limit.
            ByteBuffer dst = out.duplicate();
            dst.clear();
            return c.readBytes(dst, Math.min(size, dst.capacity()));
        }
    }

    private static boolean validMode(int mode) {
        return mode == READ_BLOCKING || mode == READ_NON_BLOCKING;
    }

    private static boolean valid(int mode, int length, int offset, int size) {
        return validMode(mode) && length >= 0 && offset >= 0 && size >= 0 && offset <= length - size;
    }

    private static int bytesPerSample(int encoding) {
        return switch (encoding) {
            case ENCODING_PCM_8BIT -> 1;
            case ENCODING_PCM_16BIT -> 2;
            case ENCODING_PCM_FLOAT -> 4;
            default -> 0;
        };
    }

    private interface Samples {
        void copy(short[] pcm, int count, int frame);
    }

    // Calls hold the receiver monitor. The reaper calls run() only after the receiver is unreachable.
    private static final class Capture implements Runnable {
        final int rate, channels, encoding, bufferFrames;
        volatile long session;
        boolean released;
        short[] scratch;

        Capture(int rate, int channels, int encoding, int bufferFrames) {
            this.rate = rate;
            this.channels = channels;
            this.encoding = encoding;
            this.bufferFrames = bufferFrames;
        }

        boolean initialized() {
            return !released && channels > 0 && bytesPerSample(encoding) > 0;
        }

        void start() {
            if (!initialized()) throw new IllegalStateException("AudioRecord is uninitialized");
            if (session == 0) {
                session = NativeIo.nativeAudioOpen(rate);
                if (session == 0) throw new IllegalStateException("Could not start synthetic AudioRecord");
                trace("AudioRecord.startRecording");
            }
        }

        void stop() {
            if (!initialized()) throw new IllegalStateException("AudioRecord is uninitialized");
            run();
        }

        @Override public void run() {
            if (session != 0) NativeIo.nativeAudioClose(session);
            session = 0;
            scratch = null;
        }

        int pull(int frames, Samples dest) {
            if (session == 0 || frames == 0) return 0;
            if (scratch == null) scratch = new short[PCM_CHUNK];
            int done = 0;
            while (done < frames) {
                int n = NativeIo.nativeAudioRead(session, scratch, Math.min(frames - done, scratch.length));
                if (n <= 0) break;
                dest.copy(scratch, n, done);
                done += n;
            }
            return done;
        }

        int readBytes(ByteBuffer dest, int size) {
            int frameBytes = channels * bytesPerSample(encoding);
            dest.order(ByteOrder.nativeOrder());
            return pull(size / frameBytes, (pcm, n, frame) -> {
                for (int i = 0; i < n; i++) {
                    for (int ch = 0; ch < channels; ch++) {
                        switch (encoding) {
                            case ENCODING_PCM_8BIT -> dest.put((byte) ((pcm[i] >> 8) + 128));
                            case ENCODING_PCM_16BIT -> dest.putShort(pcm[i]);
                            case ENCODING_PCM_FLOAT -> dest.putFloat(pcm[i] / 32768f);
                            default -> throw new AssertionError(encoding);
                        }
                    }
                }
            }) * frameBytes;
        }
    }

    private static GuestAudioRecorder recorder(MediaRecorder r) {
        Runnable state = StateTable.get(r, () -> isEnabled() ? new GuestAudioRecorder() : PLATFORM);
        return state instanceof GuestAudioRecorder recorder ? recorder : null;
    }

    public static void setAudioSource(MediaRecorder r, int value) {
        Objects.requireNonNull(r);
        trace("MediaRecorder.setAudioSource");
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setAudioSource(value);
        else synchronized (r) { state.setSource(value); }
    }

    public static void setOutputFormat(MediaRecorder r, int value) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setOutputFormat(value);
        else synchronized (r) { state.setFormat(value); }
    }

    public static void setAudioEncoder(MediaRecorder r, int value) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setAudioEncoder(value);
        else synchronized (r) { state.setEncoder(value); }
    }

    public static void setAudioSamplingRate(MediaRecorder r, int value) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setAudioSamplingRate(value);
        else synchronized (r) { state.setRate(value); }
    }

    public static void setAudioChannels(MediaRecorder r, int value) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setAudioChannels(value);
        else synchronized (r) { state.setChannels(value); }
    }

    public static void setAudioEncodingBitRate(MediaRecorder r, int value) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setAudioEncodingBitRate(value);
        else synchronized (r) { state.setBitRate(value); }
    }

    public static void setOutputFile(MediaRecorder r, String file) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setOutputFile(file);
        else synchronized (r) { state.setOutput(file, null); }
    }

    public static void setOutputFile(MediaRecorder r, File file) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setOutputFile(file);
        else synchronized (r) { state.setOutput(file == null ? null : file.getPath(), null); }
    }

    public static void setOutputFile(MediaRecorder r, FileDescriptor fd) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.setOutputFile(fd);
        else synchronized (r) { state.setOutput(null, fd); }
    }

    public static void prepare(MediaRecorder r) throws IOException {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.prepare();
        else synchronized (r) { state.prepare(); }
    }

    public static void start(MediaRecorder r) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.start();
        else synchronized (r) { state.start(); }
    }

    public static void stop(MediaRecorder r) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.stop();
        else synchronized (r) { state.stop(); }
    }

    public static void reset(MediaRecorder r) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.reset();
        else synchronized (r) { state.reset(); }
    }

    public static void release(MediaRecorder r) {
        GuestAudioRecorder state = recorder(r);
        if (state == null) r.release();
        else synchronized (r) {
            if (!state.isReleased()) {
                try {
                    state.release();
                } finally {
                    // MediaRecorder's public constructor allocates the platform peer, not a mic.
                    r.release();
                }
            }
        }
    }

    /** Weak identity keys, also clean abandoned sessions on API 31/32 without Cleaner. */
    private static final class StateTable {
        private static final ReferenceQueue<Object> QUEUE = new ReferenceQueue<>();
        private static final HashMap<Key, Runnable> TABLE = new HashMap<>();

        static {
            Thread reaper = new Thread(StateTable::reap, "container-audio-reaper");
            reaper.setContextClassLoader(GuestAudioBridge.class.getClassLoader());
            reaper.setDaemon(true);
            reaper.start();
        }

        static synchronized Runnable get(Object receiver, Supplier<? extends Runnable> create) {
            return TABLE.computeIfAbsent(new Key(receiver), key -> create.get());
        }

        private static void reap() {
            for (;;) {
                try {
                    Key key = (Key) QUEUE.remove();
                    Runnable state;
                    synchronized (StateTable.class) { state = TABLE.remove(key); }
                    if (state != null) state.run();
                } catch (InterruptedException ignored) {
                    // No shutdown path: the table is scoped to the slot process.
                } catch (RuntimeException e) {
                    Log.w(TAG, "Abandoned audio cleanup failed", e);
                }
            }
        }

        private static final class Key extends WeakReference<Object> {
            final int hash;

            Key(Object receiver) {
                super(Objects.requireNonNull(receiver), QUEUE);
                hash = System.identityHashCode(receiver);
            }

            @Override public int hashCode() { return hash; }

            @Override public boolean equals(Object other) {
                if (this == other) return true;
                Object obj = get();
                return obj != null && other instanceof Key && obj == ((Key) other).get();
            }
        }
    }
}
