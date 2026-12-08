package com.elegy.guestapp;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/** Exercises ordinary sensor calls only, including both invoke encodings. */
public final class SensorCallSite {
    private static final String TAG = "GuestApp";
    private static final String MARKER = "GUEST_SENSOR_API";
    private static final long COLLECT_MS = 700;
    private static final long AFTER_CANCEL_MS = 250;

    private SensorCallSite() {}

    static void run(Context context) {
        SensorManager manager = context.getSystemService(SensorManager.class);
        Sensor sensor = manager == null ? null : manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (sensor == null) {
            Log.w(TAG, MARKER + " unavailable=no_accelerometer");
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        Probe ordinary = new Probe(sensor, main.getLooper());
        boolean accepted = manager.registerListener(ordinary, sensor, SensorManager.SENSOR_DELAY_GAME);
        main.postDelayed(() -> {
            manager.unregisterListener(ordinary);
            ordinary.cancelled = true;
            main.postDelayed(() -> {
                ordinary.report("default", accepted);
                runOnWorker(manager, sensor, main);
            }, AFTER_CANCEL_MS);
        }, COLLECT_MS);
    }

    private static void runOnWorker(SensorManager manager, Sensor sensor, Handler main) {
        HandlerThread thread = new HandlerThread("sensor-api-probe");
        thread.start();
        Handler worker = new Handler(thread.getLooper());
        Probe range = new Probe(sensor, worker.getLooper());
        boolean accepted = manager.registerListener(
                range, sensor, SensorManager.SENSOR_DELAY_GAME, 0, worker);
        main.postDelayed(() -> {
            manager.unregisterListener(range, sensor);
            range.cancelled = true;
            main.postDelayed(() -> {
                thread.quitSafely();
                range.report("handler", accepted);
            }, AFTER_CANCEL_MS);
        }, COLLECT_MS);
    }

    private static final class Probe implements SensorEventListener {
        final Sensor sensor;
        final Looper looper;
        volatile boolean cancelled;
        int samples;
        int patterned;
        int late;
        boolean valid = true;
        long last;
        final long start = SystemClock.elapsedRealtimeNanos();

        Probe(Sensor sensor, Looper looper) {
            this.sensor = sensor;
            this.looper = looper;
        }

        @Override public synchronized void onSensorChanged(SensorEvent event) {
            if (cancelled) {
                late++;
                return;
            }
            long age = SystemClock.elapsedRealtimeNanos() - event.timestamp;
            valid &= event.sensor == sensor && Looper.myLooper() == looper && event.values.length >= 3
                    && event.timestamp > last
                    && age >= 0 && age < 1_000_000_000L;
            last = event.timestamp;
            if (event.values.length >= 3 && event.values[0] == 0.5f * (1 + (samples & 15))
                    && event.values[1] == 0.25f && event.values[2] == 9.8f
                    && event.accuracy == SensorManager.SENSOR_STATUS_ACCURACY_HIGH
                    && event.timestamp >= start) patterned++;
            samples++;
        }

        @Override public synchronized void onAccuracyChanged(Sensor sensor, int accuracy) {
            if (cancelled) late++;
        }

        synchronized void report(String path, boolean accepted) {
            Log.i(TAG, MARKER + " path=" + path + " accepted=" + accepted + " samples=" + samples
                    + " patterned=" + patterned + " event_checks=" + valid + " late=" + late);
        }
    }
}
