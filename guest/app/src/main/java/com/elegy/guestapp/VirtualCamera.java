package com.elegy.guestapp;

import android.util.Log;

/** L4 虚拟相机消费端：NV21 帧读取 + 时间戳 + 停止后停帧。 */
public class VirtualCamera {
    public static native boolean start(int w, int h);

    public static native void stop();

    public static native int size();

    public static native int read(byte[] out, int cap, long[] ts);

    public static void run() {
        int w = 640, h = 480;
        boolean on = start(w, h);
        int need = size();
        byte[] buf = new byte[need];
        long[] ts = new long[1];
        Log.i("GuestApp", "GUEST_CAMERA start=" + on + " size=" + need);
        long last = 0;
        int frames = 0;
        for (int i = 0; i < 3; i++) {
            int n = read(buf, need, ts);
            if (n > 0) {
                frames++;
                int y0 = buf[0] & 0xff;
                Log.i("GuestApp", "GUEST_CAMERA frame n=" + n + " ts=" + ts[0]
                        + " monotonic=" + (ts[0] > last) + " y0=" + y0);
                last = ts[0];
            }
        }
        stop();
        int after = read(buf, need, ts);
        Log.i("GuestApp", "GUEST_CAMERA stop frames=" + frames + " afterStop=" + after);
    }
}
