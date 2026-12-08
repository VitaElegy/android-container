package com.elegy.guestapp;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.atomic.AtomicBoolean;

/** Opt-in guest probe using only Android's standard audio APIs. */
final class AudioCallSite {
    private static final String TAG = "GuestApp";
    private static final int RATE = 48000;
    private static final int SOURCE = MediaRecorder.AudioSource.MIC;
    private static final AtomicBoolean STARTED = new AtomicBoolean();

    private AudioCallSite() {}

    static void maybeRun(Context context, Intent intent) {
        if (!flag("debug.container.audio_probe")
                && (intent == null || !intent.getBooleanExtra("audio_probe", false))) return;
        if (!STARTED.compareAndSet(false, true)) return;
        new Thread(() -> {
            try {
                require(context.checkPermission(Manifest.permission.RECORD_AUDIO,
                        Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_DENIED,
                        "probe must run without RECORD_AUDIO");
                if (flag("debug.container.audio")) {
                    testPcm();
                    testFile(context, "string", RATE, 1);
                    testFile(context, "file", 44100, 2);
                    testFile(context, "fd", 32000, 1);
                    Log.i(TAG, "GUEST_AUDIO_API mode=synthetic permission=denied ok=true");
                } else {
                    testPlatform(context);
                    Log.i(TAG, "GUEST_AUDIO_API mode=platform permission=denied ok=true");
                }
            } catch (Throwable t) {
                Log.e(TAG, "GUEST_AUDIO_API_FAIL", t);
            }
        }, "guest-audio-probe").start();
    }

    private static boolean flag(String key) {
        try {
            return "1".equals(Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, key));
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static AudioRecord.Builder builder() {
        return new AudioRecord.Builder().setAudioSource(SOURCE)
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(8192);
    }

    private static void testPcm() {
        AudioRecord record = builder().build();
        AudioRecord second = null;
        try {
            // Keep a legacy constructor in the probe as well as Builder.build().
            second = new AudioRecord(SOURCE, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, 8192);
            require(record.getState() == AudioRecord.STATE_INITIALIZED
                    && second.getState() == AudioRecord.STATE_INITIALIZED
                    && record.getSampleRate() == RATE && record.getChannelCount() == 1
                    && record.getBufferSizeInFrames() == 4096
                    && record.getRecordingState() == AudioRecord.RECORDSTATE_STOPPED, "initial state");
            record.startRecording();
            require(record.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING, "recording state");
            short[] pcm = new short[2300];
            pcm[0] = 55;
            require(record.read(pcm, 1, 2200) == 2200 && pcm[0] == 55, "short[] count and offset");
            checkShorts(pcm, 1, 2200, 0);
            second.startRecording();
            require(second.read(pcm, 0, 128, AudioRecord.READ_NON_BLOCKING) == 128, "second count");
            checkShorts(pcm, 0, 128, 0);
            require(record.read(pcm, 0, 128, AudioRecord.READ_NON_BLOCKING) == 128, "first phase count");
            checkShorts(pcm, 0, 128, 2200);
            second.stop();
            second.release();
            int phase = 2328;

            byte[] bytes = new byte[266];
            bytes[0] = 77;
            ByteBuffer view = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
            require(record.read(bytes, 2, 256) == 256 && bytes[0] == 77, "byte[] count and offset");
            checkBytes(view, 2, 128, phase);
            phase += 128;
            require(record.read(bytes, 4, 257, AudioRecord.READ_NON_BLOCKING) == 256, "byte[] frame alignment");
            checkBytes(view, 4, 128, phase);
            phase += 128;

            ByteBuffer direct = ByteBuffer.allocateDirect(256).order(ByteOrder.nativeOrder());
            direct.position(10);
            direct.limit(12);
            require(record.read(direct, 128) == 128 && direct.position() == 10 && direct.limit() == 12,
                    "direct buffer position and limit");
            ByteBuffer full = direct.duplicate().order(ByteOrder.nativeOrder());
            full.clear();
            checkBytes(full, 0, 64, phase);
            phase += 64;
            require(record.read(direct, 300, AudioRecord.READ_NON_BLOCKING) == 256, "direct capacity");
            checkBytes(full, 0, 128, phase);
            require(record.read(ByteBuffer.allocate(16), 16) == 0, "non-direct buffer");
            require(record.read(pcm, -1, 1) == AudioRecord.ERROR_BAD_VALUE, "invalid offset");

            record.stop();
            require(record.getRecordingState() == AudioRecord.RECORDSTATE_STOPPED
                    && record.read(pcm, 0, 8) == 0, "stop/read");
            record.startRecording();
            require(record.read(pcm, 0, 128) == 128, "restart count");
            checkShorts(pcm, 0, 128, 0);
            record.release();
            int afterRelease = record.read(pcm, 0, 8);
            require(record.getRecordingState() == AudioRecord.RECORDSTATE_STOPPED
                    && record.getState() == AudioRecord.STATE_UNINITIALIZED
                    && (afterRelease == 0 || afterRelease == AudioRecord.ERROR_INVALID_OPERATION), "release/read");
            Log.i(TAG, "GUEST_AUDIO_PCM rate=48000 waveform=440Hz sessions=independent stop=0 release="
                    + afterRelease + " overloads=6");
        } finally {
            if (second != null) second.release();
            record.release();
        }
    }

    private static void checkShorts(short[] data, int offset, int count, int phase) {
        for (int i = 0; i < count; i++) checkSample(data[offset + i], phase + i);
    }

    private static void checkBytes(ByteBuffer data, int offset, int count, int phase) {
        for (int i = 0; i < count; i++) checkSample(data.getShort(offset + i * 2), phase + i);
    }

    private static void checkSample(short value, int frame) {
        double expected = 12000.0 * Math.sin(2.0 * Math.PI * 440.0 * frame / RATE);
        require(Math.abs(value - expected) < 2, "PCM does not match expected phase " + frame);
    }

    private static void configure(MediaRecorder recorder, int rate, int channels) {
        recorder.setAudioSource(SOURCE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
        recorder.setAudioSamplingRate(rate);
        recorder.setAudioChannels(channels);
        recorder.setAudioEncodingBitRate(64000 * channels);
    }

    private static void testFile(Context context, String output, int rate, int channels)
            throws IOException {
        File file = File.createTempFile("audio-" + output, ".m4a", context.getCacheDir());
        try {
            MediaRecorder recorder = new MediaRecorder(context);
            try {
                configure(recorder, rate, channels);
                if ("fd".equals(output)) {
                    // Exercise write-only FD ownership by closing the caller's FD after prepare.
                    try (FileOutputStream stream = new FileOutputStream(file)) {
                        recorder.setOutputFile(stream.getFD());
                        recorder.prepare();
                    }
                } else {
                    if ("file".equals(output)) recorder.setOutputFile(file);
                    else recorder.setOutputFile(file.getAbsolutePath());
                    recorder.prepare();
                }
                recorder.start();
                SystemClock.sleep(420);
                if ("fd".equals(output)) recorder.release(); // release must flush like stop
                else {
                    recorder.stop();
                    recorder.reset();
                }
            } finally {
                recorder.release();
            }
            MediaExtractor extractor = new MediaExtractor();
            try {
                extractor.setDataSource(file.getAbsolutePath());
                require(extractor.getTrackCount() == 1, "one audio track expected");
                MediaFormat format = extractor.getTrackFormat(0);
                long duration = format.getLong(MediaFormat.KEY_DURATION);
                require(MediaFormat.MIMETYPE_AUDIO_AAC.equals(format.getString(MediaFormat.KEY_MIME))
                        && format.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate
                        && format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels
                        && duration >= 200000 && duration <= 2000000 && file.length() > 0,
                        "invalid AAC metadata " + format);
                extractor.selectTrack(0);
                int sampleBytes = extractor.readSampleData(ByteBuffer.allocateDirect(8192), 0);
                require(sampleBytes > 0 && extractor.advance(), "AAC access units not readable");
                Log.i(TAG, "GUEST_AUDIO_FILE output=" + output + " rate=" + rate + " channels=" + channels
                        + " duration_us=" + duration + " bytes=" + file.length() + " sample=" + sampleBytes);
            } finally {
                extractor.release();
            }
        } finally {
            file.delete();
        }
    }

    private static void testPlatform(Context context) throws IOException {
        try {
            AudioRecord record = builder().build();
            record.release();
            throw new AssertionError("platform AudioRecord unexpectedly built without permission");
        } catch (UnsupportedOperationException | SecurityException denied) {
            Log.i(TAG, "GUEST_AUDIO_PLATFORM AudioRecord=" + denied.getClass().getSimpleName());
        }
        File file = File.createTempFile("audio-denied", ".m4a", context.getCacheDir());
        try {
            MediaRecorder recorder = new MediaRecorder(context);
            try {
                configure(recorder, RATE, 1);
                recorder.setOutputFile(file);
                recorder.prepare();
                recorder.start();
                throw new AssertionError("platform MediaRecorder unexpectedly started without permission");
            } catch (RuntimeException | IOException denied) {
                Log.i(TAG, "GUEST_AUDIO_PLATFORM MediaRecorder=" + denied.getClass().getSimpleName());
            } finally {
                recorder.release();
            }
        } finally {
            file.delete();
        }
    }

    private static void require(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }
}
