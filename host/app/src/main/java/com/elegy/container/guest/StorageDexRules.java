package com.elegy.container.guest;

import com.android.tools.smali.dexlib2.Opcode;

import java.util.List;

/** Framework calls (including inherited ones) are handled at AM/PM, independent of DEX owner. */
final class StorageDexRules {
    static final String BRIDGE_CLASS = "com.elegy.container.guest.GuestStorageBridge";
    static final String CHECKER = "androidx.core.content.PermissionChecker";

    // PermissionChecker additionally checks the obsolete storage AppOp after Context succeeds.
    static final DexCallSiteRewriter REWRITER = new DexCallSiteRewriter(List.of(
            new DexCallSiteRewriter.Rule("L" + CHECKER.replace('.', '/') + ";",
                    "checkSelfPermission", List.of("Landroid/content/Context;", "Ljava/lang/String;"),
                    "I", "L" + BRIDGE_CLASS.replace('.', '/') + ";", "checkSelfPermission",
                    Opcode.INVOKE_STATIC)));

    private StorageDexRules() {}
}
