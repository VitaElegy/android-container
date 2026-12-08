package com.elegy.container.guest;

import com.android.tools.smali.dexlib2.Opcode;

import java.util.List;

final class CameraDexRules {
    static final String BRIDGE_CLASS = "com.elegy.container.guest.GuestCameraBridge";
    private static final String BRIDGE = "L" + BRIDGE_CLASS.replace('.', '/') + ";";
    private static final String CAMERA = "Landroid/hardware/Camera;";
    private static final String INFO = "Landroid/hardware/Camera$CameraInfo;";
    private static final String PARAMS = "Landroid/hardware/Camera$Parameters;";
    private static final String PREVIEW = "Landroid/hardware/Camera$PreviewCallback;";
    private static final String SHUTTER = "Landroid/hardware/Camera$ShutterCallback;";
    private static final String PICTURE = "Landroid/hardware/Camera$PictureCallback;";
    private static final String MANAGER = "Landroid/hardware/camera2/CameraManager;";
    private static final String DEVICE = "Landroid/hardware/camera2/CameraDevice;";
    private static final String DEVICE_CB = "Landroid/hardware/camera2/CameraDevice$StateCallback;";
    private static final String SESSION_CB = "Landroid/hardware/camera2/CameraCaptureSession$StateCallback;";
    private static final String CHARACTERISTICS = "Landroid/hardware/camera2/CameraCharacteristics;";
    private static final String CHAR_KEY = "Landroid/hardware/camera2/CameraCharacteristics$Key;";
    private static final String BUILDER = "Landroid/hardware/camera2/CaptureRequest$Builder;";
    private static final String SESSION_CONFIG = "Landroid/hardware/camera2/params/SessionConfiguration;";
    private static final String READER = "Landroid/media/ImageReader;";
    private static final String READER_CB = "Landroid/media/ImageReader$OnImageAvailableListener;";
    private static final String SURFACE = "Landroid/view/Surface;";
    private static final String IMAGE = "Landroid/media/Image;";
    private static final String HANDLER = "Landroid/os/Handler;";
    private static final String EXECUTOR = "Ljava/util/concurrent/Executor;";
    private static final String STRING = "Ljava/lang/String;";
    private static final String LIST = "Ljava/util/List;";
    private static final String CLOSEABLE = "Ljava/lang/AutoCloseable;";

    static final DexCallSiteRewriter REWRITER = new DexCallSiteRewriter(List.of(
            staticRule("open", CAMERA),
            staticRule("open", CAMERA, "I"),
            staticRule("getNumberOfCameras", "I"),
            staticRule("getCameraInfo", "V", "I", INFO),
            rule(CAMERA, "getParameters", PARAMS),
            rule(CAMERA, "setParameters", "V", PARAMS),
            rule(CAMERA, "setPreviewCallback", "V", PREVIEW),
            rule(CAMERA, "setOneShotPreviewCallback", "V", PREVIEW),
            rule(CAMERA, "setPreviewCallbackWithBuffer", "V", PREVIEW),
            rule(CAMERA, "addCallbackBuffer", "V", "[B"),
            rule(CAMERA, "startPreview", "V"),
            rule(CAMERA, "stopPreview", "V"),
            rule(CAMERA, "takePicture", "V", SHUTTER, PICTURE, PICTURE),
            rule(CAMERA, "takePicture", "V", SHUTTER, PICTURE, PICTURE, PICTURE),
            rule(CAMERA, "release", "V"),
            rule(MANAGER, "getCameraIdList", "[" + STRING),
            rule(MANAGER, "getCameraCharacteristics", CHARACTERISTICS, STRING),
            rule(CHARACTERISTICS, "get", "Ljava/lang/Object;", CHAR_KEY),
            rule(MANAGER, "openCamera", "V", STRING, DEVICE_CB, HANDLER),
            rule(MANAGER, "openCamera", "V", STRING, EXECUTOR, DEVICE_CB),
            rule(DEVICE, "createCaptureRequest", BUILDER, "I"),
            rule(DEVICE, "createCaptureRequest", BUILDER, "I", "Ljava/util/Set;"),
            rule(DEVICE, "createCaptureSession", "V", LIST, SESSION_CB, HANDLER),
            rule(DEVICE, "createCaptureSessionByOutputConfigurations", "V", LIST, SESSION_CB, HANDLER),
            rule(DEVICE, "createCaptureSession", "V", SESSION_CONFIG),
            rule(DEVICE, "isSessionConfigurationSupported", "Z", SESSION_CONFIG),
            rule(DEVICE, "close", "V"),
            new DexCallSiteRewriter.Rule(CLOSEABLE, "close", List.of(), "V",
                    BRIDGE, "close", Opcode.INVOKE_INTERFACE),
            rule(READER, "getSurface", SURFACE),
            rule(READER, "setOnImageAvailableListener", "V", READER_CB, HANDLER),
            rule(READER, "acquireNextImage", IMAGE),
            rule(READER, "acquireLatestImage", IMAGE)));

    private static DexCallSiteRewriter.Rule rule(String owner, String name, String result,
            String... parameters) {
        return new DexCallSiteRewriter.Rule(owner, name, List.of(parameters), result, BRIDGE, name);
    }

    private static DexCallSiteRewriter.Rule staticRule(String name, String result, String... parameters) {
        return new DexCallSiteRewriter.Rule(CAMERA, name, List.of(parameters), result,
                BRIDGE, name, Opcode.INVOKE_STATIC);
    }

    private CameraDexRules() {}
}
