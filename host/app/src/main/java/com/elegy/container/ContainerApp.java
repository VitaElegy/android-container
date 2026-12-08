package com.elegy.container;

import com.elegy.container.diag.DiagRecorder;

import android.app.Application;
import android.util.Log;

import com.elegy.container.core.HiddenApi;

/**
 * 宿主 Application。注意：:p0..:pN 槽位进程启动时同样会跑这里，
 * 所以这里只做“进程自检 + native 预加载”，不要做重初始化。
 */
public class ContainerApp extends Application {

    public static final String TAG = "Container";

    private static volatile ContainerApp sInstance;

    @Override
    public void onCreate() {
        super.onCreate();
                try {
                    new com.elegy.container.core.VirtualConfigStore(
                            new java.io.File(getDataDir(), "config-host"))
                            .apply("boot=host");
                } catch (Throwable ignored) {
                }
        sInstance = this;
        String proc = Application.getProcessName();
        DiagRecorder.installUncaughtExceptionHandler(this, proc);
        Log.i(TAG, "APP_ONCREATE process=" + proc
                + " pid=" + android.os.Process.myPid()
                + " uid=" + android.os.Process.myUid());
        HiddenApi.preload();
        // 不在 Application 启动时提前拉起 :hs：Phase 1–2 冒烟用 SMOKE BEGIN/END
        // 窗口统计唯一的 REGISTRY_ONCREATE，提前启动会把该行挤出窗口。
        // 管理令牌由 HostControl 在第一次配置调用时按需登记。
    }

    public static ContainerApp get() {
        return sInstance;
    }
}
