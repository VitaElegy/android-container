package com.elegy.guestapp;

import android.util.Log;

/** L4 虚拟传感器消费端：订阅、采样、注销。 */
public class VirtualSensor {
    public static native boolean start(int periodMs);

    public static native void stop();

    public static native boolean read(long[] out);

    public static void run() {
        long[] v = new long[4];
        boolean on = start(50);
        Log.i("GuestApp", "GUEST_SENSOR start=" + on);
        long last = 0;
        int samples = 0;
        for (int i = 0; i < 5; i++) {
            try {
                Thread.sleep(60);
            } catch (InterruptedException ignored) {
            }
            if (read(v)) {
                samples++;
                Log.i("GuestApp", "GUEST_SENSOR sample ts=" + v[0] + " x=" + v[1]
                        + " monotonic=" + (v[0] > last));
                last = v[0];
            }
        }
        stop();
        try {
            Thread.sleep(120);
        } catch (InterruptedException ignored) {
        }
        boolean after = read(v);
        Log.i("GuestApp", "GUEST_SENSOR stop samples=" + samples + " afterStop=" + after);
    }
}
