package com.elegy.container.update;

import android.content.Context;
import android.net.ConnectivityManager;

import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;

public enum UpdateError {
    NETWORK_OFFLINE("网络未连接，请连接网络后重试"),
    SERVER_UNREACHABLE("无法连接更新服务器，请稍后重试"),
    MANIFEST_INVALID("更新清单或下载地址无效"),
    DOWNLOAD_INTERRUPTED("下载中断"),
    CHECKSUM_MISMATCH("文件内容与发布清单不符，已移除损坏文件"),
    PACKAGE_MISMATCH("APK 包名或版本不符，已移除安装包"),
    CACHE_UNAVAILABLE("无法读写更新缓存"),
    INVALID_RANGE("服务器返回了无效的文件范围，已清除分片"),
    INSUFFICIENT_STORAGE("缓存空间不足"),
    INSTALL_PERMISSION_REQUIRED("请允许此来源安装应用，返回后会自动打开安装界面"),
    CANCELLED("已取消下载");

    public final String message;
    UpdateError(String message) { this.message = message; }

    static final class Failure extends IOException {
        final UpdateError code;
        Failure(UpdateError code, String detail) {
            super(detail.isEmpty() ? code.message : code.message + "：" + detail);
            this.code = code;
        }
    }

    Failure failure() { return new Failure(this, ""); }
    Failure failure(String detail) { return new Failure(this, detail); }

    static UpdateError network(Context app, IOException cause, UpdateError fallback) {
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null && cm.getActiveNetwork() == null) return NETWORK_OFFLINE;
        if (cause instanceof ConnectException || cause instanceof UnknownHostException) return SERVER_UNREACHABLE;
        return fallback;
    }
}
