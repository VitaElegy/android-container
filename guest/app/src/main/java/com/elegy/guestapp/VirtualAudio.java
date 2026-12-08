package com.elegy.guestapp;

import android.util.Log;

/** L4 虚拟音频消费端：PCM 读取 + 停止后不可读。 */
public class VirtualAudio {
    public static native boolean start();

    public static native void stop();

    public static native int read(short[] out, int frames);

    public static void run() {
        short[] buf = new short[960];
        boolean on = start();
        Log.i("GuestApp", "GUEST_AUDIO start=" + on);
        int total = 0;
        long energy = 0;
        for (int i = 0; i < 5; i++) {
            int n = read(buf, 960);
            if (n > 0) total += n;
            for (int k = 0; k < n; k++) energy += Math.abs(buf[k]);
        }
        stop();
        int after = read(buf, 960);
        Log.i("GuestApp", "GUEST_AUDIO frames=" + total + " energy=" + energy
                + " afterStop=" + after);
    }
}
