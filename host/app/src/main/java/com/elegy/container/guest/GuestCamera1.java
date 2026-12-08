package com.elegy.container.guest;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.Camera;
import android.os.Handler;
import android.os.Looper;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.NativeIo;

import static com.elegy.container.guest.GuestCameraBridge.frameSize;
import static com.elegy.container.guest.GuestCameraBridge.openStream;

import java.io.ByteArrayOutputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Objects;
import java.util.WeakHashMap;

@SuppressWarnings("deprecation")
final class GuestCamera1 implements Runnable {
    private static final Map<Camera, GuestCamera1> CAMERAS = new WeakHashMap<>();
    private static final String DEFAULT_PARAMS =
            "preview-size=640x480;preview-size-values=640x480,320x240;"
            + "preview-format=yuv420sp;preview-format-values=yuv420sp;"
            + "picture-size=640x480;picture-size-values=640x480,320x240;"
            + "picture-format=jpeg;picture-format-values=jpeg;jpeg-quality=90;"
            + "preview-frame-rate=30;preview-frame-rate-values=30";

    private final WeakReference<Camera> camera;
    private final Handler handler;
    private final ArrayDeque<byte[]> buffers = new ArrayDeque<>();
    private String parameters = DEFAULT_PARAMS;
    private int width = 640, height = 480, pictureWidth = 640, pictureHeight = 480, quality = 90;
    private Camera.PreviewCallback callback;
    private boolean buffered, oneShot, released, hasFrame;
    private long session;
    private byte[] frame;
    private Runnable picture;

    private GuestCamera1(Camera camera) {
        this.camera = new WeakReference<>(camera);
        Looper looper = Looper.myLooper();
        handler = new Handler(looper != null ? looper : Looper.getMainLooper());
    }

    static Camera open(int id) {
        checkId(id);
        try {
            Camera camera = (Camera) HiddenApi.callStatic(Camera.class.getName(),
                    "openUninitialized", new Class<?>[0]);
            synchronized (CAMERAS) {
                CAMERAS.put(camera, new GuestCamera1(camera));
            }
            return camera;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create synthetic Camera", e);
        }
    }

    static void checkId(int id) {
        if (id != 0) throw new IllegalArgumentException("Unknown camera ID " + id);
    }

    static GuestCamera1 find(Camera camera) {
        synchronized (CAMERAS) {
            return CAMERAS.get(Objects.requireNonNull(camera));
        }
    }

    synchronized Camera.Parameters getParameters() {
        checkOpen();
        try {
            Camera.Parameters copy = (Camera.Parameters) HiddenApi.callStatic(Camera.class.getName(),
                    "getEmptyParameters", new Class<?>[0]);
            copy.unflatten(parameters);
            return copy;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create Camera.Parameters", e);
        }
    }

    synchronized void setParameters(Camera.Parameters params) {
        checkOpen();
        Camera.Size preview = params.getPreviewSize(), still = params.getPictureSize();
        int jpegQuality = params.getJpegQuality();
        if (preview == null || still == null || params.getPreviewFormat() != ImageFormat.NV21
                || params.getPictureFormat() != ImageFormat.JPEG || jpegQuality < 1 || jpegQuality > 100
                || !GuestCameraBridge.validSize(preview.width, preview.height)
                || !GuestCameraBridge.validSize(still.width, still.height)) {
            throw new IllegalArgumentException("Unsupported Camera parameters");
        }
        if (session != 0 && (preview.width != width || preview.height != height)) {
            throw new IllegalStateException("Stop preview before changing its size");
        }
        parameters = params.flatten();
        width = preview.width;
        height = preview.height;
        pictureWidth = still.width;
        pictureHeight = still.height;
        quality = jpegQuality;
    }

    synchronized void setCallback(Camera.PreviewCallback cb, boolean withBuffer, boolean once) {
        checkOpen();
        callback = cb;
        if (cb == null || !withBuffer) buffers.clear();
        buffered = withBuffer;
        oneShot = once;
    }

    synchronized void addBuffer(byte[] buffer) {
        checkOpen();
        if (buffer != null) buffers.addLast(buffer);
    }

    synchronized void start() {
        checkOpen();
        if (picture != null) throw new IllegalStateException("Picture capture in progress");
        if (session != 0) return;
        frame = new byte[frameSize(width, height)];
        session = openStream(width, height);
        if (!handler.post(this)) {
            stopFrames();
            throw new IllegalStateException("Camera callback looper has quit");
        }
    }

    @Override public void run() {
        Camera receiver;
        Camera.PreviewCallback cb = null;
        byte[] data = null;
        synchronized (this) {
            if (session == 0) return;
            receiver = camera.get();
            if (receiver == null) {
                stopFrames();
                return;
            }
            if (NativeIo.nativeCameraRead(session, frame) == frame.length) {
                hasFrame = true;
                if (callback != null && (!buffered || !buffers.isEmpty())) {
                    cb = callback;
                    data = buffered ? buffers.removeFirst() : new byte[frame.length];
                    if (data.length >= frame.length) System.arraycopy(frame, 0, data, 0, frame.length);
                    else data = null;
                    if (oneShot) callback = null;
                }
            }
        }
        if (cb != null) cb.onPreviewFrame(data, receiver);
        synchronized (this) {
            if (session != 0 && !handler.hasCallbacks(this)
                    && !handler.postDelayed(this, GuestCameraBridge.FRAME_INTERVAL_MS)) {
                stopFrames();
            }
        }
    }

    synchronized void stop() {
        checkOpen();
        cancelPicture();
        stopFrames();
        buffers.clear();
    }

    private void stopFrames() {
        NativeIo.nativeCameraClose(session);
        session = 0;
        frame = null;
        hasFrame = false;
        handler.removeCallbacks(this);
    }

    private void cancelPicture() {
        if (picture != null) handler.removeCallbacks(picture);
        picture = null;
    }

    synchronized void release() {
        if (released) return;
        stop();
        released = true;
        callback = null;
    }

    synchronized void takePicture(Camera receiver, Camera.ShutterCallback shutter,
            Camera.PictureCallback raw, Camera.PictureCallback postview, Camera.PictureCallback jpeg) {
        checkOpen();
        if (session == 0) throw new IllegalStateException("Start preview before taking a picture");
        byte[] nv21;
        if (hasFrame && width == pictureWidth && height == pictureHeight) {
            nv21 = frame;
        } else {
            nv21 = new byte[frameSize(pictureWidth, pictureHeight)];
            long still = openStream(pictureWidth, pictureHeight);
            try {
                if (NativeIo.nativeCameraRead(still, nv21) != nv21.length) {
                    throw new IllegalStateException("No camera frame for picture");
                }
            } finally {
                NativeIo.nativeCameraClose(still);
            }
        }
        stopFrames();
        byte[] encoded = null;
        if (jpeg != null) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            YuvImage image = new YuvImage(nv21, ImageFormat.NV21, pictureWidth, pictureHeight, null);
            if (!image.compressToJpeg(new Rect(0, 0, pictureWidth, pictureHeight), quality, out)) {
                throw new IllegalStateException("Camera JPEG encoding failed");
            }
            encoded = out.toByteArray();
        }
        byte[] result = encoded;
        picture = new Runnable() {
            @Override public void run() {
                try {
                    if (shutter != null && isCurrentPicture(this)) shutter.onShutter();
                    if (raw != null && isCurrentPicture(this)) raw.onPictureTaken(null, receiver);
                    if (postview != null && isCurrentPicture(this)) postview.onPictureTaken(null, receiver);
                    synchronized (GuestCamera1.this) {
                        if (picture != this) return;
                        picture = null; // The JPEG callback can restart preview.
                    }
                    if (jpeg != null) jpeg.onPictureTaken(result, receiver);
                } finally {
                    synchronized (GuestCamera1.this) {
                        if (picture == this) picture = null;
                    }
                }
            }
        };
        if (!handler.post(picture)) {
            picture = null;
            throw new IllegalStateException("Camera callback looper has quit");
        }
    }

    private synchronized boolean isCurrentPicture(Runnable task) {
        return picture == task;
    }

    private void checkOpen() {
        if (released) throw new IllegalStateException("Camera has been released");
    }

}
