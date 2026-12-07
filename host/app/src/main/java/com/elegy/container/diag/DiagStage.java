package com.elegy.container.diag;

public enum DiagStage {
    STAGING("准备 APK"), REGISTRY_ALLOC("分配槽位"), SLOT_BIND("连接槽位"),
    APK_PARSE("解析 APK"), DEX_LOAD("加载代码"), SO_EXTRACT("解压原生库"),
    IO_HOOK("安装 IO 重定向"), PROXY_INSTALL("安装系统代理"), PROXY_CALL("系统代理调用"),
    APP_CREATE("创建应用"),
    ACTIVITY_LAUNCH("启动界面"), RUNTIME_CRASH("进程崩溃"), SLOT_DEATH("槽位进程退出"),
    UNKNOWN("未知阶段");

    static DiagStage parse(String value) {
        try { return valueOf(value); }
        catch (IllegalArgumentException e) { return UNKNOWN; }
    }

    public final String label;
    DiagStage(String label) { this.label = label; }
}
