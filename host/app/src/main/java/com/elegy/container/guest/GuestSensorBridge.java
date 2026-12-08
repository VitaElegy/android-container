package com.elegy.container.guest;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import com.elegy.container.core.DebugFlags;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** The only SensorManager bridge class exported by the guest's parent loader. */
public final class GuestSensorBridge {
    private static final String TAG = "Container";
    private static final String MODE = "debug.container.sensor";
    private static final Object LOCK = new Object();
    private static final List<Subscription> ACTIVE = new ArrayList<>();

    private GuestSensorBridge() {}

    private static boolean isEnabled() {
        return DebugFlags.on(MODE) || GuestRuntime.configFlag("sensor");
    }

    public static boolean registerListener(SensorManager manager, SensorEventListener listener,
            Sensor sensor, int rate) {
        Boolean result = trySubscribe(manager, listener, sensor, rate, 0, null);
        return result != null ? result : manager.registerListener(listener, sensor, rate);
    }

    public static boolean registerListener(SensorManager manager, SensorEventListener listener,
            Sensor sensor, int rate, int latency) {
        Boolean result = trySubscribe(manager, listener, sensor, rate, latency, null);
        return result != null ? result : manager.registerListener(listener, sensor, rate, latency);
    }

    public static boolean registerListener(SensorManager manager, SensorEventListener listener,
            Sensor sensor, int rate, Handler handler) {
        Boolean result = trySubscribe(manager, listener, sensor, rate, 0, handler);
        return result != null ? result : manager.registerListener(listener, sensor, rate, handler);
    }

    public static boolean registerListener(SensorManager manager, SensorEventListener listener,
            Sensor sensor, int rate, int latency, Handler handler) {
        Boolean result = trySubscribe(manager, listener, sensor, rate, latency, handler);
        return result != null ? result
                : manager.registerListener(listener, sensor, rate, latency, handler);
    }

    public static void unregisterListener(SensorManager manager, SensorEventListener listener) {
        cancel(Objects.requireNonNull(manager), listener, null);
        manager.unregisterListener(listener);
    }

    public static void unregisterListener(SensorManager manager, SensorEventListener listener,
            Sensor sensor) {
        if (sensor != null) cancel(Objects.requireNonNull(manager), listener, sensor);
        manager.unregisterListener(listener, sensor);
    }

    /** null means use the original overload, retaining all platform validation and defaults. */
    private static Boolean trySubscribe(SensorManager manager, SensorEventListener listener,
            Sensor sensor, int rate, int latency, Handler handler) {
        Objects.requireNonNull(manager);
        if (sensor == null || sensor.getType() != Sensor.TYPE_ACCELEROMETER
                || listener == null || rate < 0 || latency < 0) return null;
        if (!isEnabled()) {
            cancel(manager, listener, sensor);
            return null;
        }
        if (EventFactory.CONSTRUCTOR == null) return false;
        Handler delivery = handler != null ? handler : new Handler(Looper.getMainLooper());
        Subscription sub = new Subscription(manager, listener, sensor, delivery, periodMillis(rate));
        synchronized (LOCK) {
            for (Subscription active : ACTIVE) {
                if (active.matches(manager, listener, sensor)) return false; // framework duplicate rule
            }
            // A listener using the same pair before mode was enabled must not get both streams.
            manager.unregisterListener(listener, sensor);
            ACTIVE.add(sub);
            if (delivery.post(sub)) return true;
            ACTIVE.remove(sub);
            return false;
        }
    }

    private static long periodMillis(int rate) {
        switch (rate) {
            case SensorManager.SENSOR_DELAY_FASTEST: return 1;
            case SensorManager.SENSOR_DELAY_GAME: return 20;
            case SensorManager.SENSOR_DELAY_UI: return 67;
            case SensorManager.SENSOR_DELAY_NORMAL: return 200;
            default: return (rate + 999L) / 1000L;
        }
    }

    private static void cancel(SensorManager manager, SensorEventListener listener, Sensor sensor) {
        synchronized (LOCK) {
            for (int i = ACTIVE.size() - 1; i >= 0; i--) {
                Subscription sub = ACTIVE.get(i);
                if (sub.matches(manager, listener, sensor)) {
                    ACTIVE.remove(i); // Invalidate this generation before touching the Handler queue.
                    sub.handler.removeCallbacks(sub);
                }
            }
        }
    }

    private static final class EventFactory {
        static final Constructor<SensorEvent> CONSTRUCTOR = findConstructor();

        private static Constructor<SensorEvent> findConstructor() {
            try {
                // GuestLoader enables the process' hidden-API exemptions before loading DEX.
                Constructor<SensorEvent> ctor = SensorEvent.class.getDeclaredConstructor(int.class);
                ctor.setAccessible(true);
                return ctor;
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.e(TAG, "SENSOR_BRIDGE SensorEvent(int) unavailable", e);
                return null;
            }
        }
    }

    /** Each Runnable is a unique generation, even if a listener immediately re-registers. */
    private static final class Subscription implements Runnable {
        private final SensorManager manager;
        private final SensorEventListener listener;
        private final Sensor sensor;
        private final Handler handler;
        private final long period;
        private long lastTimestamp;
        private int sample;

        Subscription(SensorManager manager, SensorEventListener listener, Sensor sensor,
                Handler handler, long period) {
            this.manager = manager;
            this.listener = listener;
            this.sensor = sensor;
            this.handler = handler;
            this.period = period;
        }

        boolean matches(SensorManager manager, SensorEventListener listener, Sensor sensor) {
            return this.manager == manager && this.listener == listener
                    && (sensor == null || this.sensor == sensor);
        }

        @Override public void run() {
            SensorEvent event = null;
            boolean first = false;
            synchronized (LOCK) {
                if (!ACTIVE.contains(this)) return;
                if (!isEnabled()) {
                    ACTIVE.remove(this);
                    return;
                }
                long timestamp = SystemClock.elapsedRealtimeNanos();
                if (timestamp > lastTimestamp) {
                    try {
                        event = EventFactory.CONSTRUCTOR.newInstance(3);
                    } catch (ReflectiveOperationException e) {
                        ACTIVE.remove(this);
                        Log.e(TAG, "SENSOR_BRIDGE cannot construct event", e);
                        return;
                    }
                    event.sensor = sensor;
                    event.accuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH;
                    event.timestamp = lastTimestamp = timestamp;
                    event.values[0] = 0.5f * (1 + (sample++ & 15));
                    event.values[1] = 0.25f;
                    event.values[2] = 9.8f;

                    first = sample == 1;
                }
            }
            if (event != null) {
                if (first) listener.onAccuracyChanged(sensor, event.accuracy);
                synchronized (LOCK) {
                    if (!ACTIVE.contains(this)) return;
                }
                listener.onSensorChanged(event);
            }
            synchronized (LOCK) {
                if (ACTIVE.contains(this) && !handler.postDelayed(this, period)) ACTIVE.remove(this);
            }
        }
    }
}
