package com.elegy.guestapp;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.Camera;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/** Opt-in guest probe for the two standard camera APIs. */
@SuppressWarnings("deprecation")
final class CameraCallSite {
    private static final String TAG = "GuestApp";
    private static final int WIDTH = 320, HEIGHT = 240, FRAMES = 3, QUIET_MS = 400;
    private static final AtomicBoolean STARTED = new AtomicBoolean();

    private CameraCallSite() {}

    static void maybeRun(Context context) {
        if (!flag("debug.container.camera_probe") || !STARTED.compareAndSet(false, true)) return;
        new Thread(() -> {
            HandlerThread cameraThread = new HandlerThread("CameraProbeState");
            HandlerThread readerThread = new HandlerThread("CameraProbeImages");
            cameraThread.start();
            readerThread.start();
            Handler camera = new Handler(cameraThread.getLooper());
            Handler reader = new Handler(readerThread.getLooper());
            try {
                require(context.checkPermission(Manifest.permission.CAMERA, Process.myPid(), Process.myUid())
                        == PackageManager.PERMISSION_DENIED, "probe requires denied CAMERA permission");
                CameraManager manager = context.getSystemService(CameraManager.class);
                boolean enabled = flag("debug.container.camera");
                if (enabled) {
                    testCamera2(manager, camera, reader, false);
                    testCamera2(manager, camera, reader, true);
                    testCamera1(camera);
                } else {
                    testPlatform(manager, camera);
                }
                Log.i(TAG, "GUEST_CAMERA_API mode=" + (enabled ? "synthetic" : "platform")
                        + " permission=denied ok=true");
            } catch (Throwable error) {
                Log.e(TAG, "GUEST_CAMERA_API_FAIL", error);
            } finally {
                cameraThread.quitSafely();
                readerThread.quitSafely();
            }
        }, "CameraApiProbe").start();
    }

    private static void testCamera2(CameraManager manager, Handler worker, Handler imageHandler,
            boolean closeDevice) throws Exception {
        String[] ids = manager.getCameraIdList();
        require(Arrays.equals(ids, new String[] {"0"}), "unexpected camera IDs");
        CameraCharacteristics chars = manager.getCameraCharacteristics(ids[0]);
        require(chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
                == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME, "timestamp source");
        Size[] sizes = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                .getOutputSizes(ImageFormat.YUV_420_888);
        require(Arrays.asList(sizes).contains(new Size(WIDTH, HEIGHT)), "missing advertised YUV size");

        OpenResult opened = new OpenResult();
        if (closeDevice) manager.openCamera(ids[0], task -> worker.post(task), opened);
        else manager.openCamera(ids[0], opened, worker);
        await(opened.ready, "Camera2 open");
        CameraDevice device = opened.device.get();
        require(device != null && ids[0].equals(device.getId()), "unexpected opened Camera2 ID");

        // Keep the reader and its listener alive across close so they can expose late delivery.
        try (ImageReader reader = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.YUV_420_888, 3)) {
            Surface surface = reader.getSurface();
            AtomicReference<CameraCaptureSession> configured = new AtomicReference<>();
            CountDownLatch configDone = new CountDownLatch(1);
            CameraCaptureSession.StateCallback configCallback = new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession session) {
                    configured.set(session);
                    configDone.countDown();
                }

                @Override public void onConfigureFailed(CameraCaptureSession session) {
                    configDone.countDown();
                }
            };
            if (closeDevice) {
                SessionConfiguration config = new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                        List.of(new OutputConfiguration(surface)), task -> worker.post(task), configCallback);
                require(device.isSessionConfigurationSupported(config), "regular YUV session unsupported");
                device.createCaptureSession(config);
            } else {
                device.createCaptureSession(List.of(surface), configCallback, worker);
            }
            await(configDone, "Camera2 session configuration");
            CameraCaptureSession session = configured.get();
            require(session != null && session.getDevice() == device, "Camera2 session failed");

            try (session) {
                CaptureRequest.Builder builder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                require(builder.get(CaptureRequest.CONTROL_MODE) == CaptureRequest.CONTROL_MODE_AUTO,
                        "capture request builder lost settings");
                builder.addTarget(surface);
                CaptureRequest request = builder.build();
                AtomicReference<Throwable> callbackError = new AtomicReference<>();
                AtomicInteger callbacks = new AtomicInteger();
                AtomicInteger frames = new AtomicInteger();
                AtomicLong previous = new AtomicLong();
                CountDownLatch streamed = new CountDownLatch(FRAMES);
                reader.setOnImageAvailableListener(r -> {
                    callbacks.incrementAndGet();
                    try (Image image = closeDevice ? r.acquireLatestImage() : r.acquireNextImage()) {
                        require(image != null, "Camera2 image callback without a frame");
                        int frame = frames.incrementAndGet();
                        checkImage(image, frame, previous);
                        if (frame == FRAMES) session.stopRepeating();
                        streamed.countDown();
                    } catch (Throwable error) {
                        callbackError.compareAndSet(null, error);
                    }
                }, imageHandler);
                session.setRepeatingRequest(request, null, worker);
                await(streamed, "Camera2 YUV stream", callbackError);
                require(callbacks.get() == FRAMES, "unexpected Camera2 callback count");

                // Queue an image while the listener is deliberately blocked. Closing must
                // invalidate both the unread image and the listener event already in flight.
                CallbackBarrier beforeClose = new CallbackBarrier();
                beforeClose.post(imageHandler, callbackError);
                try {
                    await(beforeClose.blocked, "Camera2 listener barrier");
                    CountDownLatch queued = new CountDownLatch(1);
                    session.capture(request, new CameraCaptureSession.CaptureCallback() {
                        @Override public void onCaptureCompleted(CameraCaptureSession source,
                                CaptureRequest captured, TotalCaptureResult result) {
                            Long timestamp = result.get(CaptureResult.SENSOR_TIMESTAMP);
                            if (timestamp == null || timestamp <= previous.get()) {
                                callbackError.compareAndSet(null, new AssertionError("invalid capture result timestamp"));
                            }
                            queued.countDown();
                        }
                    }, worker);
                    await(queued, "queued Camera2 capture", callbackError);
                    if (closeDevice) {
                        // Exercise an interface-typed close as well as the direct CameraDevice call.
                        AutoCloseable closeable = device;
                        closeable.close();
                    } else {
                        session.close();
                    }
                    try (Image late = reader.acquireNextImage()) {
                        require(late == null, "Camera2 image survived close");
                    }
                } finally {
                    beforeClose.unblock.countDown();
                }
                SystemClock.sleep(QUIET_MS);
                checkCallback(callbackError);
                int late = callbacks.get() - FRAMES;
                require(late == 0, "Camera2 late callback");
                Log.i(TAG, "GUEST_CAMERA2 close=" + (closeDevice ? "device" : "session")
                        + " frames=" + frames.get() + " format=YUV_420_888 pattern=ok ts=elapsed_realtime late=" + late);
            }
        } finally {
            device.close();
        }
    }

    private static void checkImage(Image image, int frame, AtomicLong previous) {
        require(image.getFormat() == ImageFormat.YUV_420_888
                && image.getWidth() == WIDTH && image.getHeight() == HEIGHT, "invalid Camera2 image");
        Image.Plane[] planes = image.getPlanes();
        require(planes.length == 3, "invalid Camera2 plane count");
        checkPlane(planes[0], WIDTH, HEIGHT, frame * 17, true);
        checkPlane(planes[1], WIDTH / 2, HEIGHT / 2, 128, false);
        checkPlane(planes[2], WIDTH / 2, HEIGHT / 2, 128, false);
        long timestamp = image.getTimestamp(), now = SystemClock.elapsedRealtimeNanos();
        require(timestamp > previous.getAndSet(timestamp) && timestamp <= now
                && now - timestamp < TimeUnit.SECONDS.toNanos(3), "invalid Camera2 timestamp");
    }

    private static void checkPlane(Image.Plane plane, int w, int h, int first, boolean luma) {
        ByteBuffer data = plane.getBuffer();
        int base = data.position(), stride = plane.getRowStride(), pixel = plane.getPixelStride();
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int expected = luma ? (first + x + y) & 255 : first;
                if ((data.get(base + y * stride + x * pixel) & 255) != expected) {
                    throw new AssertionError("Camera2 plane pattern at " + x + "," + y);
                }
            }
        }
    }

    private static void testCamera1(Handler handler) throws Exception {
        require(Camera.getNumberOfCameras() == 1, "unexpected Camera1 count");
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(0, info);
        require(info.facing == Camera.CameraInfo.CAMERA_FACING_BACK, "unexpected Camera1 facing");
        for (boolean buffered : new boolean[] {false, true}) {
            Camera camera = call(handler, () -> buffered ? Camera.open(0) : Camera.open());
            try {
                Camera.Parameters params = camera.getParameters();
                params.setPreviewSize(WIDTH, HEIGHT);
                params.setPictureSize(WIDTH, HEIGHT);
                camera.setParameters(params);
                AtomicInteger frames = new AtomicInteger();
                AtomicReference<Throwable> errors = new AtomicReference<>();
                CallbackBarrier beforeStop = new CallbackBarrier();
                CountDownLatch restarted = new CountDownLatch(1);
                byte[] buffer = new byte[WIDTH * HEIGHT * 3 / 2];
                AtomicBoolean restart = new AtomicBoolean();
                Camera.PreviewCallback preview = (data, receiver) -> {
                    try {
                        require(receiver == camera && (!buffered || data == buffer), "wrong Camera1 callback buffer");
                        int index = frames.incrementAndGet();
                        checkNv21(data, restart.get() ? 1 : index);
                        if (buffered) receiver.addCallbackBuffer(data);
                        if (restart.get()) restarted.countDown();
                        else if (index == FRAMES) beforeStop.post(handler, errors);
                    } catch (Throwable error) {
                        errors.compareAndSet(null, error);
                    }
                };
                if (buffered) {
                    camera.setPreviewCallbackWithBuffer(preview);
                    camera.addCallbackBuffer(buffer);
                } else {
                    camera.setPreviewCallback(preview);
                }
                camera.startPreview();
                try {
                    await(beforeStop.blocked, "Camera1 preview", errors);
                    camera.stopPreview();
                } finally {
                    beforeStop.unblock.countDown();
                }
                SystemClock.sleep(QUIET_MS);
                checkCallback(errors);
                int lateStop = frames.get() - FRAMES;
                require(lateStop == 0, "Camera1 late callback after stopPreview");

                // Restart and take the picture on its first preview callback.
                CountDownLatch jpegDone = new CountDownLatch(1);
                AtomicInteger jpegBytes = new AtomicInteger();
                Camera.PreviewCallback still = (data, receiver) -> {
                    if (restarted.getCount() == 0) return;
                    preview.onPreviewFrame(data, receiver);
                    receiver.takePicture(null, null, (jpeg, source) -> {
                        try {
                            require(source == camera, "wrong Camera1 picture receiver");
                            checkJpeg(jpeg);
                            jpegBytes.set(jpeg.length);
                        } catch (Throwable error) {
                            errors.compareAndSet(null, error);
                        } finally {
                            jpegDone.countDown();
                        }
                    });
                };
                restart.set(true);
                if (buffered) {
                    camera.setPreviewCallbackWithBuffer(still);
                    camera.addCallbackBuffer(buffer);
                } else {
                    camera.setPreviewCallback(still);
                }
                camera.startPreview();
                await(jpegDone, "Camera1 JPEG", errors);

                CallbackBarrier beforeRelease = new CallbackBarrier();
                AtomicInteger releaseFrames = new AtomicInteger();
                camera.setPreviewCallback((data, source) -> {
                    if (releaseFrames.incrementAndGet() == 1) beforeRelease.post(handler, errors);
                });
                camera.startPreview();
                try {
                    await(beforeRelease.blocked, "Camera1 release preview", errors);
                    camera.release();
                } finally {
                    beforeRelease.unblock.countDown();
                }
                SystemClock.sleep(QUIET_MS);
                checkCallback(errors);
                int lateRelease = releaseFrames.get() - 1;
                require(lateRelease == 0, "Camera1 late callback after release");
                Log.i(TAG, "GUEST_CAMERA1 buffered=" + buffered + " frames=" + FRAMES + " format=NV21"
                        + " pattern=ok jpeg=" + jpegBytes.get() + " size=" + WIDTH + "x" + HEIGHT
                        + " late_stop=" + lateStop + " late_release=" + lateRelease);
            } finally {
                camera.release();
            }
        }
    }

    private static void checkNv21(byte[] data, int frame) {
        require(data != null && data.length == WIDTH * HEIGHT * 3 / 2, "invalid NV21 size");
        for (int y = 0; y < HEIGHT; y++) {
            for (int x = 0; x < WIDTH; x++) {
                if ((data[y * WIDTH + x] & 255) != ((x + y + frame * 17) & 255)) {
                    throw new AssertionError("invalid NV21 luma");
                }
            }
        }
        for (int i = WIDTH * HEIGHT; i < data.length; i++) {
            if ((data[i] & 255) != 128) throw new AssertionError("invalid NV21 chroma");
        }
    }

    private static void checkJpeg(byte[] jpeg) {
        require(jpeg != null && jpeg.length > 4 && (jpeg[0] & 255) == 255 && (jpeg[1] & 255) == 216
                && (jpeg[jpeg.length - 2] & 255) == 255 && (jpeg[jpeg.length - 1] & 255) == 217, "JPEG markers");
        Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
        require(bitmap != null, "Camera1 JPEG decode failed");
        try {
            require(bitmap.getWidth() == WIDTH && bitmap.getHeight() == HEIGHT, "Camera1 JPEG dimensions");
        } finally {
            bitmap.recycle();
        }
    }

    private static void testPlatform(CameraManager manager, Handler handler) throws Exception {
        String[] ids = manager.getCameraIdList();
        require(ids.length > 0, "platform did not enumerate any camera");
        CameraCharacteristics chars = manager.getCameraCharacteristics(ids[0]);
        require(chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) != null,
                "platform camera metadata missing");
        OpenResult opened = new OpenResult();
        String camera2;
        try {
            manager.openCamera(ids[0], opened, handler);
            await(opened.ready, "platform Camera2 permission check");
            CameraDevice device = opened.device.get();
            if (device != null) device.close();
            require(device == null && opened.error.get() != null, "platform Camera2 opened despite denied CAMERA");
            camera2 = opened.error.get();
        } catch (CameraAccessException | SecurityException expected) {
            camera2 = expected.getClass().getSimpleName();
        }
        String camera1 = camera1Denial(false);
        String indexed = camera1Denial(true);
        Log.i(TAG, "GUEST_CAMERA_PLATFORM ids=" + ids.length + " camera2=" + camera2
                + " camera1=" + camera1 + " indexed=" + indexed);
    }

    private static String camera1Denial(boolean indexed) {
        try {
            Camera camera = indexed ? Camera.open(0) : Camera.open();
            if (camera != null) camera.release();
        } catch (RuntimeException denied) {
            return denied.getClass().getSimpleName();
        }
        throw new AssertionError("platform Camera1 did not reject open with denied CAMERA");
    }

    private static final class CallbackBarrier {
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch unblock = new CountDownLatch(1);

        void post(Handler handler, AtomicReference<Throwable> errors) {
            require(handler.post(() -> {
                blocked.countDown();
                try {
                    await(unblock, "release camera callback handler");
                } catch (Throwable error) {
                    errors.compareAndSet(null, error);
                }
            }), "camera callback handler stopped");
        }
    }

    private static final class OpenResult extends CameraDevice.StateCallback {
        final CountDownLatch ready = new CountDownLatch(1);
        final AtomicReference<CameraDevice> device = new AtomicReference<>();
        final AtomicReference<String> error = new AtomicReference<>();

        @Override public void onOpened(CameraDevice camera) {
            device.set(camera);
            ready.countDown();
        }

        @Override public void onError(CameraDevice camera, int code) {
            error.set("error_" + code);
            camera.close();
            ready.countDown();
        }

        @Override public void onDisconnected(CameraDevice camera) {
            error.set("disconnected");
            camera.close();
            ready.countDown();
        }
    }

    private static boolean flag(String key) {
        try {
            return "1".equals(Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class).invoke(null, key));
        } catch (ReflectiveOperationException ignored) {
            return false;
        }
    }

    private static <T> T call(Handler handler, Callable<T> action) throws Exception {
        FutureTask<T> task = new FutureTask<>(action);
        require(handler.post(task), "Camera1 callback handler stopped");
        return task.get(6, TimeUnit.SECONDS);
    }

    private static void await(CountDownLatch latch, String what) throws InterruptedException {
        require(latch.await(6, TimeUnit.SECONDS), "timed out: " + what);
    }

    private static void await(CountDownLatch latch, String what, AtomicReference<Throwable> error)
            throws InterruptedException {
        boolean done = latch.await(6, TimeUnit.SECONDS);
        checkCallback(error);
        require(done, "timed out: " + what);
    }

    private static void checkCallback(AtomicReference<Throwable> error) {
        if (error.get() != null) throw new AssertionError("camera callback failed", error.get());
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
