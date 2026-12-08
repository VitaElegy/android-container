package com.elegy.container.guest;

import com.android.tools.smali.dexlib2.Opcode;

import java.util.List;

final class RuntimeIdentityDexRules {
    static final String BRIDGE_CLASS = "com.elegy.container.guest.GuestIdentityBridge";
    private static final String BRIDGE = "Lcom/elegy/container/guest/GuestIdentityBridge;";
    private static final String PROPS = "Landroid/os/SystemProperties;";
    private static final String DRM = "Landroid/media/MediaDrm;";
    private static final String STRING = "Ljava/lang/String;";

    static final DexCallSiteRewriter REWRITER = new DexCallSiteRewriter(List.of(
            new DexCallSiteRewriter.Rule(PROPS, "get", List.of(STRING), STRING,
                    BRIDGE, "get", Opcode.INVOKE_STATIC),
            new DexCallSiteRewriter.Rule(PROPS, "get", List.of(STRING, STRING), STRING,
                    BRIDGE, "get", Opcode.INVOKE_STATIC),
            new DexCallSiteRewriter.Rule(DRM, "getPropertyByteArray", List.of(STRING), "[B",
                    BRIDGE, "getPropertyByteArray"),
            new DexCallSiteRewriter.Rule(DRM, "getPropertyString", List.of(STRING), STRING,
                    BRIDGE, "getPropertyString")));

    private RuntimeIdentityDexRules() {}
}
