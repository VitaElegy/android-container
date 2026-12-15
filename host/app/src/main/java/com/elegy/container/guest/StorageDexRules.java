package com.elegy.container.guest;

import com.android.tools.smali.dexlib2.Opcode;

import java.util.List;

/** 把宿主/第三方代码里的存储权限检查改写成容器桥，兼容 targetSdk<=32 客体。 */
final class StorageDexRules {
    static final String BRIDGE_CLASS = "com.elegy.container.guest.GuestStorageBridge";
    private static final String BRIDGE = "L" + BRIDGE_CLASS.replace('.', '/') + ";";
    private static final String CONTEXT = "Landroid/content/Context;";
    private static final String ACTIVITY = "Landroid/app/Activity;";
    private static final String PM = "Landroid/content/pm/PackageManager;";
    private static final String STRING = "Ljava/lang/String;";
    private static final String CONTEXT_COMPAT = "Landroidx/core/content/ContextCompat;";
    private static final String ACTIVITY_COMPAT = "Landroidx/core/app/ActivityCompat;";
    private static final String PERMISSION_CHECKER = "Landroidx/core/content/PermissionChecker;";
    private static final String SERVICE = "Landroid/app/Service;";
    private static final String APPLICATION = "Landroid/app/Application;";
    private static final String CONTEXT_WRAPPER = "Landroid/content/ContextWrapper;";
    private static final String CONTEXT_THEME = "Landroid/view/ContextThemeWrapper;";

    static final DexCallSiteRewriter REWRITER = new DexCallSiteRewriter(List.of(
            rule(CONTEXT, "checkSelfPermission", "I", STRING),
            rule(CONTEXT, "checkCallingOrSelfPermission", "I", STRING),
            rule(CONTEXT, "checkPermission", "I", STRING, "I", "I"),
            rule(ACTIVITY, "checkSelfPermission", "I", STRING),
            rule(ACTIVITY, "checkCallingOrSelfPermission", "I", STRING),
            rule(ACTIVITY, "checkPermission", "I", STRING, "I", "I"),
            rule(ACTIVITY, "requestPermissions", "V", "[Ljava/lang/String;", "I"),
            rule(PM, "checkPermission", "I", STRING, STRING),
            rule(SERVICE, "checkSelfPermission", "I", STRING),
            rule(SERVICE, "checkCallingOrSelfPermission", "I", STRING),
            rule(SERVICE, "checkPermission", "I", STRING, "I", "I"),
            rule(APPLICATION, "checkSelfPermission", "I", STRING),
            rule(APPLICATION, "checkCallingOrSelfPermission", "I", STRING),
            rule(APPLICATION, "checkPermission", "I", STRING, "I", "I"),
            rule(CONTEXT_WRAPPER, "checkSelfPermission", "I", STRING),
            rule(CONTEXT_WRAPPER, "checkCallingOrSelfPermission", "I", STRING),
            rule(CONTEXT_WRAPPER, "checkPermission", "I", STRING, "I", "I"),
            rule(CONTEXT_THEME, "checkSelfPermission", "I", STRING),
            staticRule(CONTEXT_COMPAT, "checkSelfPermission", "I",
                    "Landroid/content/Context;", STRING),
            staticRule(ACTIVITY_COMPAT, "checkSelfPermission", "I",
                    "Landroid/app/Activity;", STRING),
            staticRule(PERMISSION_CHECKER, "checkSelfPermission", "I",
                    "Landroid/content/Context;", STRING, STRING),
            staticRule(ACTIVITY_COMPAT, "requestPermissions", "V",
                    "Landroid/app/Activity;", "[Ljava/lang/String;", "I")));

    private static DexCallSiteRewriter.Rule rule(String owner, String name, String result,
                                                 String... parameters) {
        return new DexCallSiteRewriter.Rule(owner, name, List.of(parameters), result,
                BRIDGE, name);
    }

    private static DexCallSiteRewriter.Rule staticRule(String owner, String name, String result,
                                                       String... parameters) {
        return new DexCallSiteRewriter.Rule(owner, name, List.of(parameters), result,
                BRIDGE, "contextCompatCheck", Opcode.INVOKE_STATIC);
    }

    private StorageDexRules() {
    }
}
