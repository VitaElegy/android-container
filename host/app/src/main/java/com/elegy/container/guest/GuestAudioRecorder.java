package com.elegy.container.guest;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;

import com.elegy.container.core.NativeIo;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/** Audio-only MediaRecorder state. The encoder worker owns the resources after start(). */
final class GuestAudioRecorder implements Runnable {
    private enum State { INITIAL, SOURCE, CONFIGURED, PREPARED, RECORDING, RELEASED }

    private State state = State.INITIAL;
    private int rate = GuestAudioBridge.DEFAULT_RATE;
    private int channels = 1;
    private int bitRate;
    private String path;
    private FileDescriptor fd;
    private volatile Encoding job;

    private void require(State expected) {
        if (state != expected) throw new IllegalStateException("MediaRecorder in " + state);
    }

    void setSource(int value) {
        require(State.INITIAL);
        if (value < MediaRecorder.AudioSource.DEFAULT || value > MediaRecorder.getAudioSourceMax()) {
            throw new IllegalArgumentException("Invalid audio source " + value);
        }
        state = State.SOURCE;
    }

    void setFormat(int value) {
        require(State.SOURCE);
        if (value != MediaRecorder.OutputFormat.MPEG_4 && value != MediaRecorder.OutputFormat.DEFAULT) {
            throw new IllegalArgumentException("Synthetic MediaRecorder requires MPEG_4");
        }
        state = State.CONFIGURED;
    }

    void setEncoder(int value) {
        require(State.CONFIGURED);
        if (value != MediaRecorder.AudioEncoder.AAC && value != MediaRecorder.AudioEncoder.DEFAULT) {
            throw new IllegalArgumentException("Synthetic MediaRecorder requires AAC");
        }
    }

    void setRate(int value) {
        requireConfigurable();
        if (value < 4000 || value > 192000) throw new IllegalArgumentException("Invalid sample rate " + value);
        rate = value;
    }

    void setChannels(int value) {
        requireConfigurable();
        if (value != 1 && value != 2) throw new IllegalArgumentException("Synthetic audio requires mono or stereo");
        channels = value;
    }

    void setBitRate(int value) {
        requireConfigurable();
        if (value <= 0) throw new IllegalArgumentException("Invalid bit rate " + value);
        bitRate = value;
    }

    void setOutput(String path, FileDescriptor fd) {
        requireConfigurable();
        this.path = path;
        this.fd = fd;
    }

    private void requireConfigurable() {
        if (state == State.PREPARED || state == State.RECORDING || state == State.RELEASED) {
            throw new IllegalStateException("MediaRecorder in " + state);
        }
    }

    void prepare() throws IOException {
        require(State.CONFIGURED);
        if (path == null && fd == null) throw new IOException("No MediaRecorder output file");
        job = new Encoding(path, fd, rate, channels, bitRate == 0 ? 64000 * channels : bitRate);
        // MediaMuxer now owns its own FD. The caller may close the original.
        path = null;
        fd = null;
        state = State.PREPARED;
    }

    void start() {
        require(State.PREPARED);
        try {
            job.start();
            state = State.RECORDING;
            GuestAudioBridge.trace("MediaRecorder.start");
        } catch (RuntimeException | Error e) {
            try {
                clear(State.INITIAL);
            } catch (RuntimeException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    void stop() {
        require(State.RECORDING);
        clear(State.INITIAL);
    }

    void reset() {
        if (isReleased()) throw new IllegalStateException("MediaRecorder released");
        clear(State.INITIAL);
    }

    boolean isReleased() {
        return state == State.RELEASED;
    }

    void release() {
        clear(State.RELEASED);
    }

    private void clear(State next) {
        Encoding current = job;
        job = null;
        state = next;
        path = null;
        fd = null;
        rate = GuestAudioBridge.DEFAULT_RATE;
        channels = 1;
        bitRate = 0;
        if (current != null) current.finish();
    }

    @Override public void run() {
        // An active worker owns finalization. Do not join it from the shared reaper.
        Encoding current = job;
        if (current != null) current.abandon();
    }

    private static final class Encoding implements Runnable {
        private static final String MIME = MediaFormat.MIMETYPE_AUDIO_AAC;
        private static final int AAC_FRAMES = 1024;
        private static final long CODEC_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(5);

        private final int rate, channels;
        private MediaMuxer muxer;
        private MediaCodec codec;
        private boolean codecStarted, muxerStarted;
        private volatile Thread worker;
        private long session;
        private volatile boolean stopping;
        private Throwable failure;

        Encoding(String path, FileDescriptor fd, int rate, int channels, int bitRate)
                throws IOException {
            this.rate = rate;
            this.channels = channels;
            try {
                MediaFormat format = MediaFormat.createAudioFormat(MIME, rate, channels);
                format.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT);
                format.setInteger(MediaFormat.KEY_BIT_RATE, bitRate);
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AAC_FRAMES * channels * Short.BYTES);
                codec = MediaCodec.createEncoderByType(MIME);
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                codec.start();
                codecStarted = true;
                final int mp4 = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4;
                if (fd != null) {
                    seekAndTruncate(fd);
                    muxer = new MediaMuxer(fd, mp4);
                } else {
                    muxer = new MediaMuxer(path, mp4);
                }
            } catch (IOException | RuntimeException | Error e) {
                close();
                if (failure != null) e.addSuppressed(failure);
                throw e;
            }
        }

        private static void seekAndTruncate(FileDescriptor fd) throws IOException {
            try {
                Os.lseek(fd, 0, OsConstants.SEEK_SET);
                Os.ftruncate(fd, 0);
            } catch (ErrnoException e) {
                throw new IOException("MediaRecorder output FD must be writable and seekable", e);
            }
        }

        void start() {
            session = NativeIo.nativeAudioOpen(rate);
            if (session == 0) throw new IllegalStateException("Could not open synthetic PCM session");
            Thread thread = new Thread(this, "container-aac");
            thread.setContextClassLoader(GuestAudioBridge.class.getClassLoader());
            thread.setDaemon(true);
            thread.start();
            worker = thread;
        }

        void finish() {
            if (worker == null) {
                close();
            } else {
                requestStop();
                boolean interrupted = false;
                try {
                    for (;;) {
                        try {
                            worker.join();
                            break;
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                } finally {
                    if (interrupted) Thread.currentThread().interrupt();
                }
            }
            if (failure != null) throw new IllegalStateException("Synthetic AAC recording failed", failure);
        }

        void abandon() {
            if (worker != null) requestStop();
            else finish();
        }

        private void requestStop() {
            stopping = true;
            LockSupport.unpark(worker);
        }

        @Override public void run() {
            try {
                encode();
            } catch (Throwable t) {
                failure = t;
                Log.e("Container", "AUDIO_API encoder failed", t);
            } finally {
                close();
            }
        }

        private void encode() {
            short[] pcm = new short[AAC_FRAMES];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long origin = System.nanoTime();
            long progress = origin;
            long frames = 0;
            boolean inputEnded = false;
            int track = -1;
            int samples = 0;
            int frameBytes = channels * Short.BYTES;
            for (;;) {
                long now = System.nanoTime();
                long delay = origin + frameTimeUs(frames) * 1000L - now;
                if (!inputEnded && (stopping || delay <= 0)) {
                    int index = codec.dequeueInputBuffer(10_000);
                    if (index >= 0) {
                        long ptsUs = frameTimeUs(frames);
                        if (stopping && frames != 0) {
                            codec.queueInputBuffer(index, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputEnded = true;
                        } else {
                            ByteBuffer input = codec.getInputBuffer(index).order(ByteOrder.nativeOrder());
                            input.clear();
                            int count = Math.min(pcm.length, input.remaining() / frameBytes);
                            if (count == 0 || NativeIo.nativeAudioRead(session, pcm, count) != count) {
                                throw new IllegalStateException("Synthetic PCM unavailable");
                            }
                            for (int i = 0; i < count; i++) {
                                for (int c = 0; c < channels; c++) input.putShort(pcm[i]);
                            }
                            codec.queueInputBuffer(index, 0, count * frameBytes, ptsUs, 0);
                            frames += count;
                        }
                        progress = System.nanoTime();
                    }
                }

                for (;;) {
                    int index = codec.dequeueOutputBuffer(info, inputEnded ? 10_000 : 0);
                    if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = muxer.addTrack(codec.getOutputFormat());
                        muxer.start();
                        muxerStarted = true;
                    } else if (index >= 0) {
                        boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        try {
                            if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                if (track < 0) throw new IllegalStateException("AAC output format missing");
                                muxer.writeSampleData(track, codec.getOutputBuffer(index), info);
                                samples++;
                            }
                        } finally {
                            codec.releaseOutputBuffer(index, false);
                        }
                        if (end) {
                            if (samples == 0) throw new IllegalStateException("AAC encoder produced no samples");
                            return;
                        }
                    } else {
                        break;
                    }
                    progress = System.nanoTime();
                }
                if (System.nanoTime() - progress > CODEC_TIMEOUT_NS) {
                    throw new IllegalStateException("Timed out waiting for AAC encoder");
                }
                if (!stopping && delay > 0) LockSupport.parkNanos(Math.min(delay, 10_000_000L));
            }
        }

        private long frameTimeUs(long frames) {
            return (frames / rate) * 1_000_000L + (frames % rate) * 1_000_000L / rate;
        }

        private void close() {
            if (session != 0) {
                NativeIo.nativeAudioClose(session);
                session = 0;
            }
            if (muxer != null) {
                if (muxerStarted) cleanup(muxer::stop);
                cleanup(muxer::release);
                muxer = null;
            }
            if (codec != null) {
                if (codecStarted) cleanup(codec::stop);
                cleanup(codec::release);
                codec = null;
            }
        }

        private void cleanup(Runnable action) {
            try {
                action.run();
            } catch (RuntimeException e) {
                if (failure == null) failure = e;
                else failure.addSuppressed(e);
            }
        }
    }
}
