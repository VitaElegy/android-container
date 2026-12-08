package com.elegy.guestapp;

import android.hardware.Sensor;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;

/** 只声明、不执行：让客体 DEX 真实包含 SensorManager 标准调用点。 */
public final class SensorCallSite {
    private SensorCallSite() {
    }

    public static void reference(SensorManager mgr, SensorEventListener listener, Sensor sensor) {
        mgr.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL);
        mgr.unregisterListener(listener);
    }
}
