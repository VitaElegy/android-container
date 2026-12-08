package com.elegy.container.guest;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.media.ImageWriter;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.NativeIo;

import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

@SuppressWarnings("deprecation")
final class GuestCamera2 {
    static final String ID = "0";
    private static final int YUV = ImageFormat.YUV_420_888;
    private static final Object LOCK = new Object();
    private static final Map<CameraDevice, Device> DEVICES = new WeakHashMap<>();
    private static final Device CLOSED = new Device(null, null);
    private static final Map<Surface, ReaderState> SURFACES = new WeakHashMap<>();
    private static final Map<ImageReader, ReaderState> READERS = new WeakHashMap<>();
    private static CameraCharacteristics characteristics;
    private static StreamConfigurationMap streamMap;

    private GuestCamera2() {}

    private static final class Worker {
        static final Handler HANDLER = start();

        private static Handler start() {
            HandlerThread thread = new HandlerThread("GuestCamera2");
            thread.setContextClassLoader(GuestCamera2.class.getClassLoader());
            thread.start();
            return new Handler(thread.getLooper());
        }
    }

    private static final class Device {
        final Executor executor;
        final CameraDevice.StateCallback callback;
        Session session;

        Device(Executor executor, CameraDevice.StateCallback callback) {
            this.executor = executor;
            this.callback = callback;
        }
    }

    static CameraCharacteristics characteristics(String id) {
        checkId(id);
        synchronized (LOCK) {
            if (characteristics != null) return characteristics;
            try {
                Object metadata = metadata();
                set(metadata, CameraCharacteristics.LENS_FACING, CameraCharacteristics.LENS_FACING_BACK);
                set(metadata, CameraCharacteristics.SENSOR_ORIENTATION, 90);
                set(metadata, CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE,
                        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME);
                set(metadata, CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL,
                        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL);
                set(metadata, CameraCharacteristics.FLASH_INFO_AVAILABLE, false);
                set(metadata, CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES, new int[0]);
                set(metadata, CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE, new Rect(0, 0, 640, 480));
                streamMap = makeStreamMap();
                characteristics = CameraCharacteristics.class.getConstructor(metadata.getClass())
                        .newInstance(metadata);
                return characteristics;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot create synthetic camera characteristics", e);
            }
        }
    }

    private static StreamConfigurationMap makeStreamMap() throws ReflectiveOperationException {
        String params = "android.hardware.camera2.params.";
        Class<?> config = Class.forName(params + "StreamConfiguration");
        Class<?> duration = Class.forName(params + "StreamConfigurationDuration");
        Constructor<?> entry = config.getConstructor(int.class, int.class, int.class, boolean.class);
        Object sizes = Array.newInstance(config, 2);
        Array.set(sizes, 0, entry.newInstance(YUV, 640, 480, false));
        Array.set(sizes, 1, entry.newInstance(YUV, 320, 240, false));
        Object durations = Array.newInstance(duration, 0);
        // Android adds optional format tables across releases. The constructor with the
        // trailing enforceImplementationDefined flag also accepts YUV-only producers.
        for (Constructor<?> ctor : StreamConfigurationMap.class.getConstructors()) {
            Class<?>[] p = ctor.getParameterTypes();
            int n = p.length;
            if (n < 5 || p[0] != sizes.getClass() || p[1] != durations.getClass()
                    || p[2] != durations.getClass() || p[n - 2] != boolean.class
                    || p[n - 1] != boolean.class) continue;
            Object[] args = new Object[n];
            args[0] = sizes;
            args[1] = args[2] = durations;
            args[n - 2] = args[n - 1] = false;
            return (StreamConfigurationMap) ctor.newInstance(args);
        }
        throw new NoSuchMethodException("YUV StreamConfigurationMap constructor");
    }

    @SuppressWarnings("unchecked")
    static <T> T get(CameraCharacteristics receiver, CameraCharacteristics.Key<T> key) {
        synchronized (LOCK) {
            if (receiver != null && receiver == characteristics
                    && CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP.equals(key)) {
                return (T) streamMap;
            }
        }
        return receiver.get(key);
    }

    private static void checkId(String id) {
        if (!ID.equals(id)) throw new IllegalArgumentException("Unknown camera ID " + id);
    }

    static void open(CameraManager manager, String id, Executor executor, CameraDevice.StateCallback cb) {
        checkId(id);
        Objects.requireNonNull(executor);
        Objects.requireNonNull(cb);
        CameraDevice camera = createDevice(manager, id, executor, cb);
        synchronized (LOCK) {
            DEVICES.put(camera, new Device(executor, cb));
        }
        try {
            executor.execute(() -> {
                synchronized (LOCK) {
                    if (DEVICES.get(camera) == CLOSED) return;
                }
                cb.onOpened(camera);
            });
        } catch (RuntimeException e) {
            close(camera);
            throw e;
        }
    }

    private static CameraDevice createDevice(CameraManager manager, String id, Executor executor,
            CameraDevice.StateCallback callback) {
        CameraCharacteristics chars = characteristics(id);
        try {
            Context context = (Context) HiddenApi.getField(manager, "mContext");
            int targetSdk = context.getApplicationInfo().targetSdkVersion;
            Class<?> impl = Class.forName("android.hardware.camera2.impl.CameraDeviceImpl");
            try {
                // Android 12–14. A disconnected framework instance supplies the public device type.
                return (CameraDevice) impl.getConstructor(String.class, CameraDevice.StateCallback.class,
                        Executor.class, CameraCharacteristics.class, Map.class, int.class, Context.class)
                        .newInstance(id, callback, executor, chars, Map.of(), targetSdk, context);
            } catch (NoSuchMethodException newerAndroid) {
                Class<?> setup = Class.forName("android.hardware.camera2.CameraDevice$CameraDeviceSetup");
                try {
                    return (CameraDevice) impl.getConstructor(String.class, CameraDevice.StateCallback.class,
                            Executor.class, CameraCharacteristics.class, CameraManager.class,
                            int.class, Context.class, setup, boolean.class)
                            .newInstance(id, callback, executor, chars, manager, targetSdk, context, null, false);
                } catch (NoSuchMethodException android15) {
                    return (CameraDevice) impl.getConstructor(String.class, CameraDevice.StateCallback.class,
                            Executor.class, CameraCharacteristics.class, CameraManager.class,
                            int.class, Context.class, setup)
                            .newInstance(id, callback, executor, chars, manager, targetSdk, context, null);
                }
            }
        } catch (Exception e) {
            throw new IllegalStateException("Cannot create synthetic CameraDevice", e);
        }
    }

    static boolean owns(CameraDevice camera) {
        synchronized (LOCK) {
            return DEVICES.containsKey(camera);
        }
    }

    private static Device device(CameraDevice camera) {
        Device state = DEVICES.get(camera);
        if (state == CLOSED) throw new IllegalStateException("CameraDevice is closed");
        return state;
    }

    static void close(CameraDevice camera) {
        Device state;
        Session session;
        synchronized (LOCK) {
            state = DEVICES.get(camera);
            if (state == CLOSED) return;
            DEVICES.put(camera, CLOSED);
            session = state.session;
            if (session != null) session.closeLocked();
        }
        camera.close();
        try {
            if (session != null) session.notifyClosed();
        } finally {
            try {
                state.executor.execute(() -> state.callback.onClosed(camera));
            } catch (RejectedExecutionException e) {
                Log.w("Container", "Camera2 device closed after its executor stopped", e);
            }
        }
    }

    static CaptureRequest.Builder request(CameraDevice camera, int template, Set<String> physicalIds) {
        synchronized (LOCK) {
            device(camera);
            if (template < CameraDevice.TEMPLATE_PREVIEW || template > CameraDevice.TEMPLATE_MANUAL
                    || !physicalIds.isEmpty()) throw new IllegalArgumentException("Unsupported camera template or physical ID");
            try {
                Object metadata = metadata();
                CaptureRequest.Builder builder = CaptureRequest.Builder.class.getConstructor(
                        metadata.getClass(), boolean.class, int.class, String.class, Set.class)
                        .newInstance(metadata, false, -1, ID, null);
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                builder.set(CaptureRequest.CONTROL_CAPTURE_INTENT, template);
                return builder;
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException("Cannot create synthetic CaptureRequest.Builder", e);
            }
        }
    }

    private static Object metadata() throws ReflectiveOperationException {
        return Class.forName("android.hardware.camera2.impl.CameraMetadataNative")
                .getConstructor().newInstance();
    }

    private static <T> void set(Object metadata, CameraCharacteristics.Key<T> key, T value)
            throws ReflectiveOperationException {
        metadata.getClass().getMethod("set", CameraCharacteristics.Key.class, Object.class)
                .invoke(metadata, key, value);
    }

    static List<Surface> surfaces(List<OutputConfiguration> configs) {
        List<Surface> outputs = new ArrayList<>();
        for (OutputConfiguration config : configs) outputs.addAll(config.getSurfaces());
        return outputs;
    }

    static boolean supports(CameraDevice camera, SessionConfiguration config) {
        synchronized (LOCK) {
            device(camera);
            List<Surface> outputs = surfaces(config.getOutputConfigurations());
            return config.getSessionType() == SessionConfiguration.SESSION_REGULAR
                    && config.getInputConfiguration() == null && !outputs.isEmpty()
                    && outputs.stream().allMatch(surface -> {
                        ReaderState state = SURFACES.get(surface);
                        ImageReader reader = state == null ? null : state.reader.get();
                        return surface.isValid() && reader != null && reader.getImageFormat() == YUV
                                && GuestCameraBridge.validSize(reader.getWidth(), reader.getHeight());
                    });
        }
    }

    static void configure(CameraDevice camera, List<Surface> surfaces, Executor executor,
            CameraCaptureSession.StateCallback callback) {
        Objects.requireNonNull(callback);
        Objects.requireNonNull(executor);
        Session old;
        Session next;
        boolean configured;
        synchronized (LOCK) {
            Device state = device(camera);
            if (surfaces.isEmpty()) throw new IllegalArgumentException("A camera session needs an output");
            old = state.session;
            if (old != null) old.closeLocked();
            next = new Session(camera, executor, callback);
            try {
                for (Surface surface : List.copyOf(surfaces)) {
                    if (!next.outputs.containsKey(surface)) next.outputs.put(surface, new Output(surface, next));
                }
                state.session = next;
            } catch (RuntimeException | Error e) {
                next.closeLocked();
                if (e instanceof Error error) throw error;
                Log.w("Container", "Camera2 session configuration failed", e);
            }
            configured = !next.closed;
        }
        if (old != null) old.notifyClosed();
        try {
            executor.execute(() -> {
                if (!configured) {
                    callback.onConfigureFailed(next);
                } else if (!next.closed) {
                    callback.onConfigured(next);
                    synchronized (LOCK) {
                        if (next.closed || next.active) return;
                    }
                    callback.onReady(next);
                }
            });
        } catch (RuntimeException e) {
            next.close();
            throw e;
        }
    }

    private static final class ReaderState {
        final WeakReference<ImageReader> reader;
        boolean owned;
        boolean pending;
        int drained;
        Output output;
        long firstTimestamp;

        ReaderState(ImageReader reader) {
            this.reader = new WeakReference<>(reader);
        }
    }

    static Surface surface(ImageReader reader) {
        synchronized (LOCK) {
            Surface surface = reader.getSurface();
            SURFACES.put(surface, READERS.computeIfAbsent(reader, ReaderState::new));
            return surface;
        }
    }

    static void listen(ImageReader reader, ImageReader.OnImageAvailableListener callback, Handler handler) {
        synchronized (LOCK) {
            ReaderState state = READERS.computeIfAbsent(reader, ReaderState::new);
            reader.setOnImageAvailableListener(callback == null ? null : r -> {
                synchronized (LOCK) {
                    if (state.owned && !state.pending) return;
                    if (!state.owned && state.drained > 0) {
                        state.drained--;
                        return;
                    }
                }
                callback.onImageAvailable(r);
            }, handler);
        }
    }

    static Image acquire(ImageReader reader, boolean latest) {
        synchronized (LOCK) {
            ReaderState state = READERS.get(reader);
            if (state != null && state.owned) {
                if (!state.pending) return null;
                Image image;
                while ((image = acquirePlatform(reader, latest)) != null) {
                    if (image.getTimestamp() >= state.firstTimestamp) {
                        state.pending = false;
                        return image;
                    }
                    image.close();
                }
                return null;
            }
            return acquirePlatform(reader, latest);
        }
    }

    private static Image acquirePlatform(ImageReader reader, boolean latest) {
        return latest ? reader.acquireLatestImage() : reader.acquireNextImage();
    }

    private static final class Output {
        final ImageWriter writer;
        final ReaderState reader;
        final int width, height;
        final long stream;
        final byte[] nv21;
        boolean busy, closed;

        Output(Surface surface, Session owner) {
            reader = SURFACES.get(surface);
            writer = ImageWriter.newInstance(surface, 1);
            long opened = 0;
            try {
                ImageReader target = reader == null ? null : reader.reader.get();
                if (Build.VERSION.SDK_INT >= 33) {
                    width = writer.getWidth();
                    height = writer.getHeight();
                } else if (target != null) {
                    width = target.getWidth();
                    height = target.getHeight();
                } else {
                    Size size;
                    try {
                        size = (Size) HiddenApi.callStatic("android.hardware.camera2.utils.SurfaceUtils",
                                "getSurfaceSize", new Class<?>[] {Surface.class}, surface);
                    } catch (Exception e) {
                        throw new IllegalArgumentException("Cannot determine camera output dimensions", e);
                    }
                    width = size.getWidth();
                    height = size.getHeight();
                }
                if (writer.getFormat() != YUV || !GuestCameraBridge.validSize(width, height)) {
                    throw new IllegalArgumentException("Camera2 requires an even-sized YUV_420_888 surface");
                }
                nv21 = new byte[GuestCameraBridge.frameSize(width, height)];
                opened = GuestCameraBridge.openStream(width, height);
                writer.setOnImageReleasedListener(w -> {
                    synchronized (LOCK) {
                        if (!closed) {
                            busy = false;
                            owner.schedule(0);
                        }
                    }
                }, Worker.HANDLER);
            } catch (RuntimeException | Error e) {
                NativeIo.nativeCameraClose(opened);
                writer.close();
                throw e;
            }
            stream = opened;
            if (reader != null) {
                reader.output = this;
                reader.owned = true;
                reader.pending = false;
                reader.drained = 0;
                reader.firstTimestamp = SystemClock.elapsedRealtimeNanos();
            }
        }

        void send(long timestamp) {
            if (NativeIo.nativeCameraRead(stream, nv21) != nv21.length) {
                throw new IllegalStateException("No NV21 frame for Camera2");
            }
            Image image = writer.dequeueInputImage();
            boolean queued = false;
            try {
                Image.Plane[] planes = image.getPlanes();
                copyPlane(planes[0], 0, width, height, 1, width);
                copyPlane(planes[1], width * height + 1, width / 2, height / 2, 2, width);
                copyPlane(planes[2], width * height, width / 2, height / 2, 2, width);
                image.setTimestamp(timestamp);
                writer.queueInputImage(image);
                queued = true;
                busy = true;
                if (reader != null) reader.pending = true;
            } finally {
                if (!queued) image.close();
            }
        }

        private void copyPlane(Image.Plane plane, int offset, int columns, int rows,
                int sourcePixelStride, int sourceRowStride) {
            ByteBuffer dest = plane.getBuffer();
            int base = dest.position();
            int pixelStride = plane.getPixelStride(), rowStride = plane.getRowStride();
            for (int y = 0; y < rows; y++) {
                int dst = base + y * rowStride;
                int src = offset + y * sourceRowStride;
                if (pixelStride == 1 && sourcePixelStride == 1) {
                    dest.position(dst);
                    dest.put(nv21, src, columns);
                } else {
                    for (int x = 0; x < columns; x++) {
                        dest.put(dst + x * pixelStride, nv21[src + x * sourcePixelStride]);
                    }
                }
            }
        }

        void close() {
            closed = true;
            NativeIo.nativeCameraClose(stream);
            try {
                if (reader != null && reader.output == this) {
                    reader.output = null;
                    reader.owned = false;
                    reader.pending = false;
                    ImageReader target = reader.reader.get();
                    if (target != null) {
                        try (Image unread = target.acquireNextImage()) {
                            // One outstanding writer buffer at most. Images already acquired belong to the guest.
                            if (unread != null) reader.drained++;
                        } catch (IllegalStateException ignored) {
                            // The reader may already be closed or at its own acquired-image limit.
                        }
                    }
                }
            } finally {
                writer.close();
            }
        }
    }

    private record Shot(CaptureRequest request, List<Output> outputs) {}

    private static final class Sequence {
        final int id;
        final List<Shot> shots;
        final Executor executor;
        final CameraCaptureSession.CaptureCallback callback;
        int index;
        long lastFrame;

        Sequence(int id, List<Shot> shots, Executor executor, CameraCaptureSession.CaptureCallback cb) {
            this.id = id;
            this.shots = shots;
            this.executor = executor;
            callback = cb;
        }
    }

    private static final class Session extends CameraCaptureSession {
        private final CameraDevice camera;
        private final Executor executor;
        private final StateCallback callback;
        private final Map<Surface, Output> outputs = new LinkedHashMap<>();
        private final ArrayDeque<Sequence> captures = new ArrayDeque<>();
        private final Runnable pump = this::produce;
        private Sequence repeating;
        private int sequence;
        private long timestamp, frameNumber;
        private boolean active;
        private volatile boolean closed;

        Session(CameraDevice camera, Executor executor, StateCallback callback) {
            this.camera = camera;
            this.executor = executor;
            this.callback = callback;
        }

        private void checkOpen() {
            if (closed) throw new IllegalStateException("CameraCaptureSession is closed");
        }

        private int submit(List<CaptureRequest> requests, Executor callbackExecutor, CaptureCallback cb,
                boolean repeat) {
            synchronized (LOCK) {
                checkOpen();
                if (requests.isEmpty()) throw new IllegalArgumentException("Empty capture burst");
                List<Shot> shots = new ArrayList<>();
                for (CaptureRequest request : requests) {
                    if (request.isReprocess()) throw new IllegalArgumentException("Reprocessing is unsupported");
                    List<Output> targets = new ArrayList<>();
                    for (Surface surface : targets(request)) {
                        Output output = outputs.get(surface);
                        if (output == null) throw new IllegalArgumentException("Unconfigured capture target");
                        targets.add(output);
                    }
                    if (targets.isEmpty()) throw new IllegalArgumentException("No capture targets");
                    shots.add(new Shot(request, targets));
                }
                Sequence job = new Sequence(++sequence, shots, callbackExecutor, cb);
                if (repeat) {
                    Sequence prior = repeating;
                    repeating = job;
                    finish(prior);
                } else {
                    captures.addLast(job);
                }
                updateActive();
                schedule(0);
                return job.id;
            }
        }

        void schedule(long delay) {
            if (!closed && (!captures.isEmpty() || repeating != null) && !Worker.HANDLER.hasCallbacks(pump)) {
                Worker.HANDLER.postDelayed(pump, delay);
            }
        }

        private void produce() {
            synchronized (LOCK) {
                if (closed) return;
                Sequence job = captures.peekFirst();
                boolean repeat = job == null;
                if (repeat) job = repeating;
                if (job == null) return;
                Shot shot = job.shots.get(job.index);
                // Dequeue only after every target has returned its last buffer. Close never
                // waits on a consumer that has stopped acquiring or is holding an Image.
                if (shot.outputs().stream().anyMatch(output -> output.busy)) return;
                timestamp = Math.max(timestamp + 1, SystemClock.elapsedRealtimeNanos());
                long now = timestamp;
                long frame = ++frameNumber;
                job.lastFrame = frame;
                try {
                    for (Output output : shot.outputs()) output.send(now);
                } catch (RuntimeException e) {
                    Log.w("Container", "Camera2 output failed", e);
                    closeLocked();
                    Worker.HANDLER.post(this::notifyClosed);
                    return;
                }
                boolean finished = ++job.index == job.shots.size();
                if (finished && repeat) job.index = 0;
                else if (finished) captures.removeFirst();
                Sequence issued = job;
                dispatch(job, () -> {
                    issued.callback.onCaptureStarted(this, shot.request(), now, frame);
                    if (!closed) issued.callback.onCaptureCompleted(this, shot.request(),
                            result(shot.request(), issued.id, frame, now));
                });
                if (finished && !repeat) finish(job);
                updateActive();
                schedule(GuestCameraBridge.FRAME_INTERVAL_MS);
            }
        }

        private void dispatch(Sequence job, Runnable event) {
            if (job.callback == null) return;
            post(job.executor, event);
        }

        private void post(Executor target, Runnable event) {
            // Queue submissions in state-transition order. A direct executor runs inline.
            Worker.HANDLER.post(() -> {
                synchronized (LOCK) {
                    if (closed) return;
                }
                try {
                    target.execute(() -> {
                        if (!closed) event.run();
                    });
                } catch (RejectedExecutionException e) {
                    Log.w("Container", "Camera2 callback executor rejected an event", e);
                }
            });
        }

        private void updateActive() {
            boolean running = repeating != null || !captures.isEmpty();
            if (active == running || closed) return;
            active = running;
            post(executor, () -> {
                if (running) callback.onActive(this);
                else callback.onReady(this);
            });
        }

        private void finish(Sequence job) {
            if (job == null) return;
            long frame = job.lastFrame;
            dispatch(job, () -> {
                if (frame == 0) job.callback.onCaptureSequenceAborted(this, job.id);
                else job.callback.onCaptureSequenceCompleted(this, job.id, frame);
            });
        }

        @Override public CameraDevice getDevice() { return camera; }
        @Override public Surface getInputSurface() { return null; }
        @Override public boolean isReprocessable() { return false; }

        @Override public void prepare(Surface surface) {
            synchronized (LOCK) {
                checkOpen();
                if (!outputs.containsKey(surface)) throw new IllegalArgumentException("Unconfigured surface");
            }
        }

        @Override public void finalizeOutputConfigurations(List<OutputConfiguration> configs) {
            throw new UnsupportedOperationException("Deferred synthetic outputs are unsupported");
        }

        @Override public int capture(CaptureRequest request, CaptureCallback cb, Handler handler) {
            return captureBurst(List.of(request), cb, handler);
        }

        @Override public int captureBurst(List<CaptureRequest> requests, CaptureCallback cb, Handler handler) {
            return submit(requests, cb == null ? null : GuestCameraBridge.executor(handler), cb, false);
        }

        @Override public int captureSingleRequest(CaptureRequest request, Executor e, CaptureCallback cb) {
            return captureBurstRequests(List.of(request), e, cb);
        }

        @Override public int captureBurstRequests(List<CaptureRequest> requests, Executor e, CaptureCallback cb) {
            return submit(requests, Objects.requireNonNull(e), Objects.requireNonNull(cb), false);
        }

        @Override public int setRepeatingRequest(CaptureRequest request, CaptureCallback cb, Handler handler) {
            return setRepeatingBurst(List.of(request), cb, handler);
        }

        @Override public int setRepeatingBurst(List<CaptureRequest> requests, CaptureCallback cb, Handler handler) {
            return submit(requests, cb == null ? null : GuestCameraBridge.executor(handler), cb, true);
        }

        @Override public int setSingleRepeatingRequest(CaptureRequest request, Executor e, CaptureCallback cb) {
            return setRepeatingBurstRequests(List.of(request), e, cb);
        }

        @Override public int setRepeatingBurstRequests(List<CaptureRequest> requests, Executor e, CaptureCallback cb) {
            return submit(requests, Objects.requireNonNull(e), Objects.requireNonNull(cb), true);
        }

        @Override public void stopRepeating() {
            synchronized (LOCK) {
                checkOpen();
                Sequence prior = repeating;
                repeating = null;
                finish(prior);
                updateActive();
            }
        }

        @Override public void abortCaptures() {
            synchronized (LOCK) {
                checkOpen();
                List<Sequence> prior = new ArrayList<>(captures);
                captures.clear();
                stopRepeating();
                for (Sequence job : prior) finish(job);
            }
        }

        @Override public void close() {
            synchronized (LOCK) {
                if (closed) return;
                closeLocked();
            }
            notifyClosed();
        }

        void closeLocked() {
            closed = true;
            repeating = null;
            captures.clear();
            if (!outputs.isEmpty()) {
                Worker.HANDLER.removeCallbacks(pump);
                for (Output output : outputs.values()) {
                    try {
                        output.close();
                    } catch (RuntimeException e) {
                        Log.w("Container", "Camera2 output close failed", e);
                    }
                }
                outputs.clear();
            }
            Device state = DEVICES.get(camera);
            if (state != null && state.session == this) state.session = null;
        }

        void notifyClosed() {
            try {
                executor.execute(() -> callback.onClosed(this));
            } catch (RejectedExecutionException e) {
                Log.w("Container", "Camera2 session closed after its executor stopped", e);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Collection<Surface> targets(CaptureRequest request) {
        try {
            return (Collection<Surface>) CaptureRequest.class.getMethod("getTargets").invoke(request);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot read Camera2 request targets", e);
        }
    }

    private static TotalCaptureResult result(CaptureRequest request, int sequence, long frame, long ts) {
        try {
            Object metadata = metadata();
            metadata.getClass().getMethod("set", CaptureResult.Key.class, Object.class)
                    .invoke(metadata, CaptureResult.SENSOR_TIMESTAMP, ts);
            Class<?> physical = Class.forName("android.hardware.camera2.impl.PhysicalCaptureResultInfo");
            Object physicalResults = Array.newInstance(physical, 0);
            try {
                return TotalCaptureResult.class.getConstructor(String.class, metadata.getClass(),
                        CaptureRequest.class, int.class, long.class, List.class, int.class,
                        physicalResults.getClass()).newInstance(ID, metadata, request, sequence,
                        frame, List.of(), 0, physicalResults);
            } catch (NoSuchMethodException olderAndroid) {
                return TotalCaptureResult.class.getConstructor(metadata.getClass(), int.class)
                        .newInstance(metadata, sequence);
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot create synthetic TotalCaptureResult", e);
        }
    }
}
