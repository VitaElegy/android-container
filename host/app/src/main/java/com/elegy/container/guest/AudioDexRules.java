package com.elegy.container.guest;

import java.util.List;

final class AudioDexRules {
    static final String BRIDGE_CLASS = "com.elegy.container.guest.GuestAudioBridge";
    private static final String BRIDGE = "L" + BRIDGE_CLASS.replace('.', '/') + ";";
    private static final String RECORD = "Landroid/media/AudioRecord;";
    private static final String BUILDER = "Landroid/media/AudioRecord$Builder;";
    private static final String RECORDER = "Landroid/media/MediaRecorder;";
    private static final String BUFFER = "Ljava/nio/ByteBuffer;";

    static final DexCallSiteRewriter REWRITER = new DexCallSiteRewriter(List.of(
            rule(BUILDER, "build", RECORD),
            rule(RECORD, "startRecording", "V"),
            rule(RECORD, "startRecording", "V", "Landroid/media/MediaSyncEvent;"),
            rule(RECORD, "stop", "V"),
            rule(RECORD, "release", "V"),
            rule(RECORD, "getRecordingState", "I"),
            rule(RECORD, "getState", "I"),
            rule(RECORD, "getBufferSizeInFrames", "I"),
            rule(RECORD, "read", "I", "[S", "I", "I"),
            rule(RECORD, "read", "I", "[B", "I", "I"),
            rule(RECORD, "read", "I", "[S", "I", "I", "I"),
            rule(RECORD, "read", "I", "[B", "I", "I", "I"),
            rule(RECORD, "read", "I", "[F", "I", "I", "I"),
            rule(RECORD, "read", "I", BUFFER, "I"),
            rule(RECORD, "read", "I", BUFFER, "I", "I"),
            rule(RECORDER, "setAudioSource", "V", "I"),
            rule(RECORDER, "setOutputFormat", "V", "I"),
            rule(RECORDER, "setAudioEncoder", "V", "I"),
            rule(RECORDER, "setAudioSamplingRate", "V", "I"),
            rule(RECORDER, "setAudioChannels", "V", "I"),
            rule(RECORDER, "setAudioEncodingBitRate", "V", "I"),
            rule(RECORDER, "setOutputFile", "V", "Ljava/lang/String;"),
            rule(RECORDER, "setOutputFile", "V", "Ljava/io/File;"),
            rule(RECORDER, "setOutputFile", "V", "Ljava/io/FileDescriptor;"),
            rule(RECORDER, "prepare", "V"),
            rule(RECORDER, "start", "V"),
            rule(RECORDER, "stop", "V"),
            rule(RECORDER, "reset", "V"),
            rule(RECORDER, "release", "V")));

    private static DexCallSiteRewriter.Rule rule(String owner, String name, String result,
            String... parameters) {
        return new DexCallSiteRewriter.Rule(owner, name, List.of(parameters), result, BRIDGE, name);
    }

    private AudioDexRules() {}
}
