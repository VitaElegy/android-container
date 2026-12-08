package com.elegy.container.guest;

import android.hardware.Camera;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import com.elegy.container.core.DebugFlags;
import com.elegy.container.core.NativeIo;

import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

/** Standard camera call sites retain their Android types and argument registers after rewriting. */
@SuppressWarnings("deprecation")
public final class GuestCameraBridge {
    private static final boolean ENABLED = DebugFlags.on("debug.container.camera");
    private static final boolean PROBE = DebugFlags.on("debug.container.camera_probe");
    static final long FRAME_INTERVAL_MS = 33;

    private GuestCameraBridge() {}

    private static void trace(String entry) {
        if (PROBE) Log.i("Container", "CAMERA_API entry=" + entry + " mode="
                + (ENABLED ? "synthetic" : "platform"));
    }

    static boolean validSize(int width, int height) {
        return width > 0 && height > 0 && width <= 4096 && height <= 4096
                && ((width | height) & 1) == 0;
    }

    static int frameSize(int width, int height) {
        return width * height * 3 / 2;
    }

    static long openStream(int width, int height) {
        long id = NativeIo.nativeCameraOpen(width, height);
        if (id == 0) throw new IllegalStateException("Cannot open synthetic NV21 stream");
        return id;
    }

    static Executor executor(Handler handler) {
        if (handler == null) {
            Looper looper = Looper.myLooper();
            if (looper == null) throw new IllegalArgumentException("Camera callback needs a looper");
            handler = new Handler(looper);
        }
        Handler target = handler;
        return callback -> {
            if (!target.post(callback)) throw new RejectedExecutionException("Camera callback looper has quit");
        };
    }

    public static String[] getCameraIdList(CameraManager manager) throws CameraAccessException {
        Objects.requireNonNull(manager);
        trace("CameraManager.getCameraIdList");
        return ENABLED ? new String[] {GuestCamera2.ID} : manager.getCameraIdList();
    }

    public static CameraCharacteristics getCameraCharacteristics(CameraManager manager, String id)
            throws CameraAccessException {
        Objects.requireNonNull(manager);
        trace("CameraManager.getCameraCharacteristics");
        return ENABLED ? GuestCamera2.characteristics(id) : manager.getCameraCharacteristics(id);
    }

    public static <T> T get(CameraCharacteristics characteristics, CameraCharacteristics.Key<T> key) {
        return ENABLED ? GuestCamera2.get(characteristics, key) : characteristics.get(key);
    }

    public static void openCamera(CameraManager manager, String id, CameraDevice.StateCallback callback,
            Handler handler) throws CameraAccessException {
        Objects.requireNonNull(manager);
        trace("CameraManager.openCamera");
        if (ENABLED) GuestCamera2.open(manager, id, executor(handler), callback);
        else manager.openCamera(id, callback, handler);
    }

    public static void openCamera(CameraManager manager, String id, Executor executor,
            CameraDevice.StateCallback callback) throws CameraAccessException {
        Objects.requireNonNull(manager);
        trace("CameraManager.openCamera");
        if (ENABLED) GuestCamera2.open(manager, id, executor, callback);
        else manager.openCamera(id, executor, callback);
    }

    private static boolean synthetic(CameraDevice camera) {
        return ENABLED && GuestCamera2.owns(Objects.requireNonNull(camera));
    }

    public static CaptureRequest.Builder createCaptureRequest(CameraDevice camera, int template)
            throws CameraAccessException {
        return synthetic(camera) ? GuestCamera2.request(camera, template, Set.of())
                : camera.createCaptureRequest(template);
    }

    public static CaptureRequest.Builder createCaptureRequest(CameraDevice camera, int template,
            Set<String> physicalIds) throws CameraAccessException {
        return synthetic(camera) ? GuestCamera2.request(camera, template, physicalIds)
                : camera.createCaptureRequest(template, physicalIds);
    }

    public static void createCaptureSession(CameraDevice camera, List<Surface> outputs,
            CameraCaptureSession.StateCallback callback, Handler handler) throws CameraAccessException {
        if (synthetic(camera)) GuestCamera2.configure(camera, outputs, executor(handler), callback);
        else camera.createCaptureSession(outputs, callback, handler);
    }

    public static void createCaptureSessionByOutputConfigurations(CameraDevice camera,
            List<OutputConfiguration> outputs, CameraCaptureSession.StateCallback callback,
            Handler handler) throws CameraAccessException {
        if (synthetic(camera)) GuestCamera2.configure(camera, GuestCamera2.surfaces(outputs),
                executor(handler), callback);
        else camera.createCaptureSessionByOutputConfigurations(outputs, callback, handler);
    }

    public static void createCaptureSession(CameraDevice camera, SessionConfiguration config)
            throws CameraAccessException {
        if (synthetic(camera)) {
            if (config.getSessionType() != SessionConfiguration.SESSION_REGULAR
                    || config.getInputConfiguration() != null) {
                throw new UnsupportedOperationException("Only regular synthetic camera sessions are supported");
            }
            GuestCamera2.configure(camera, GuestCamera2.surfaces(config.getOutputConfigurations()),
                    config.getExecutor(), config.getStateCallback());
        } else {
            camera.createCaptureSession(config);
        }
    }

    public static boolean isSessionConfigurationSupported(CameraDevice camera, SessionConfiguration config)
            throws CameraAccessException {
        return synthetic(camera) ? GuestCamera2.supports(camera, config)
                : camera.isSessionConfigurationSupported(config);
    }

    public static void close(CameraDevice camera) {
        if (synthetic(camera)) GuestCamera2.close(camera);
        else camera.close();
    }

    public static void close(AutoCloseable receiver) throws Exception {
        if (ENABLED && receiver instanceof CameraDevice camera) close(camera);
        else receiver.close();
    }

    public static Surface getSurface(ImageReader reader) {
        return ENABLED ? GuestCamera2.surface(reader) : reader.getSurface();
    }

    public static void setOnImageAvailableListener(ImageReader reader,
            ImageReader.OnImageAvailableListener callback, Handler handler) {
        if (ENABLED) GuestCamera2.listen(reader, callback, handler);
        else reader.setOnImageAvailableListener(callback, handler);
    }

    public static Image acquireNextImage(ImageReader reader) {
        return ENABLED ? GuestCamera2.acquire(reader, false) : reader.acquireNextImage();
    }

    public static Image acquireLatestImage(ImageReader reader) {
        return ENABLED ? GuestCamera2.acquire(reader, true) : reader.acquireLatestImage();
    }

    public static Camera open() {
        trace("Camera.open");
        return ENABLED ? GuestCamera1.open(0) : Camera.open();
    }

    public static Camera open(int id) {
        trace("Camera.open(int)");
        return ENABLED ? GuestCamera1.open(id) : Camera.open(id);
    }

    public static int getNumberOfCameras() {
        return ENABLED ? 1 : Camera.getNumberOfCameras();
    }

    public static void getCameraInfo(int id, Camera.CameraInfo info) {
        if (ENABLED) {
            GuestCamera1.checkId(id);
            info.facing = Camera.CameraInfo.CAMERA_FACING_BACK;
            info.orientation = 90;
            info.canDisableShutterSound = true;
        } else {
            Camera.getCameraInfo(id, info);
        }
    }

    private static GuestCamera1 legacy(Camera camera) {
        return ENABLED ? GuestCamera1.find(camera) : null;
    }

    public static Camera.Parameters getParameters(Camera camera) {
        GuestCamera1 state = legacy(camera);
        return state != null ? state.getParameters() : camera.getParameters();
    }

    public static void setParameters(Camera camera, Camera.Parameters params) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.setParameters(params);
        else camera.setParameters(params);
    }

    public static void setPreviewCallback(Camera camera, Camera.PreviewCallback callback) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.setCallback(callback, false, false);
        else camera.setPreviewCallback(callback);
    }

    public static void setOneShotPreviewCallback(Camera camera, Camera.PreviewCallback callback) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.setCallback(callback, false, true);
        else camera.setOneShotPreviewCallback(callback);
    }

    public static void setPreviewCallbackWithBuffer(Camera camera, Camera.PreviewCallback callback) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.setCallback(callback, true, false);
        else camera.setPreviewCallbackWithBuffer(callback);
    }

    public static void addCallbackBuffer(Camera camera, byte[] buffer) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.addBuffer(buffer);
        else camera.addCallbackBuffer(buffer);
    }

    public static void startPreview(Camera camera) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.start();
        else camera.startPreview();
    }

    public static void stopPreview(Camera camera) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.stop();
        else camera.stopPreview();
    }

    public static void takePicture(Camera camera, Camera.ShutterCallback shutter,
            Camera.PictureCallback raw, Camera.PictureCallback jpeg) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.takePicture(camera, shutter, raw, null, jpeg);
        else camera.takePicture(shutter, raw, jpeg);
    }

    public static void takePicture(Camera camera, Camera.ShutterCallback shutter,
            Camera.PictureCallback raw, Camera.PictureCallback postview, Camera.PictureCallback jpeg) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.takePicture(camera, shutter, raw, postview, jpeg);
        else camera.takePicture(shutter, raw, postview, jpeg);
    }

    public static void release(Camera camera) {
        GuestCamera1 state = legacy(camera);
        if (state != null) state.release();
        else camera.release();
    }
}
