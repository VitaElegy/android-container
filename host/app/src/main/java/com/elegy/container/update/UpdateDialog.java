package com.elegy.container.update;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.elegy.container.BuildConfig;
import com.elegy.container.ui.UiTokens;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Launcher-owned controller. All view changes run on the main thread. */
public final class UpdateDialog {
    private final Activity activity;
    private final UiTokens tokens;
    private final UpdateConfig config;
    private final ExecutorService checks = Executors.newSingleThreadExecutor();
    private int request;
    private AlertDialog dialog;
    private TextView status, version, notes;
    private LinearLayout card;
    private ProgressBar bar;
    private Button check, action, skip, browser;
    private CancellationSignal operation;
    private UpdateManifest release;
    private Uri apk, pendingInstall;
    private long displayedSize;

    public UpdateDialog(Activity activity) {
        this.activity = activity;
        tokens = UiTokens.of(activity);
        config = new UpdateConfig(activity);
    }

    public void checkOnLaunch() {
        int ticket = ++request;
        UpdateChecker.check(activity, checks, activity.getMainExecutor(), result -> {
            if (!current(ticket) || result.status != UpdateChecker.Status.UPDATE_AVAILABLE
                    || config.isSkipped(result.manifest)) return;
            open();
            present(result.manifest);
        });
    }

    public void show() {
        if (dialog != null) return;
        open();
        checkNow();
    }

    private void open() {
        LinearLayout panel = column();
        int pad = dp(UiTokens.SPACE_XL);
        panel.setPadding(pad, dp(UiTokens.SPACE_LG), pad, 0);
        panel.addView(label("当前版本  v" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")",
                UiTokens.TYPE_SUBHEAD));
        addSpaced(panel, label("更新源  " + config.url(), UiTokens.TYPE_BODY));
        check = button("检查更新", this::checkNow);
        panel.addView(check);
        status = label("", UiTokens.TYPE_SUBHEAD);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addSpaced(panel, status);

        card = column();
        int inset = dp(UiTokens.SPACE_LG);
        card.setPadding(inset, inset, inset, inset);
        card.setBackground(tokens.roundedRect(activity, tokens.bgSurfaceSecondary, UiTokens.RADIUS_MD));
        version = label("", UiTokens.TYPE_TITLE);
        version.setTextColor(tokens.inkPrimary);
        card.addView(version);
        notes = label("", UiTokens.TYPE_BODY);
        addSpaced(card, notes);
        bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setProgressTintList(ColorStateList.valueOf(tokens.accent));
        bar.setMax(100);
        addSpaced(card, bar);
        action = button("立即更新", this::act);
        card.addView(action);
        browser = button("浏览器下载", this::openBrowser);
        card.addView(browser);
        skip = button("跳过此版", () -> {
            config.skip(release);
            dialog.dismiss();
        });
        card.addView(skip);
        addSpaced(panel, card);
        card.setVisibility(View.GONE);

        ScrollView scroll = new ScrollView(activity);
        scroll.addView(panel);
        dialog = new AlertDialog.Builder(activity).setTitle("软件更新").setView(scroll)
                .setNegativeButton("关闭", null).create();
        dialog.setOnDismissListener(ignored -> {
            invalidate();
            release = null;
            apk = null;
            pendingInstall = null;
            dialog = null;
        });
        dialog.show();
    }

    private void checkNow() {
        int ticket = ++request;
        check.setEnabled(false);
        status.setText("正在检查…");
        UpdateChecker.check(activity, checks, activity.getMainExecutor(), result -> {
            if (!current(ticket)) return;
            check.setEnabled(true);
            status.setText(result.message);
            if (result.status == UpdateChecker.Status.UPDATE_AVAILABLE) present(result.manifest);
        });
    }

    private void present(UpdateManifest found) {
        int ticket = ++request;
        release = found;
        check.setVisibility(View.GONE);
        version.setText("新版本  " + found.versionName + " (" + found.versionCode + ")");
        showSize(found.sizeBytes);
        skip.setVisibility(found.forceUpdate ? View.GONE : View.VISIBLE);
        if (found.forceUpdate) {
            dialog.setCancelable(false);
            dialog.getButton(AlertDialog.BUTTON_NEGATIVE).setVisibility(View.GONE);
        }
        card.setVisibility(View.VISIBLE);
        browser.setVisibility(View.GONE);
        action.setEnabled(false);
        bar.setVisibility(View.GONE);
        status.setText("正在检查本地安装包…");
        operation = UpdateDownloader.inspect(activity, found, activity.getMainExecutor(), new UpdateDownloader.Inspection() {
            @Override public void ready(Uri cached, long saved, long total) {
                if (!current(ticket)) return;
                operation = null;
                apk = cached;
                if (total > 0) showSize(total);
                else if (!found.forceUpdate) {
                    checks.execute(() -> {
                        long length = UpdateHttp.sizeOf(found.apkUrl);
                        activity.getMainExecutor().execute(() -> {
                            if (current(ticket) && length > 0) showSize(length);
                        });
                    });
                }
                if (cached != null) finish("安装包已校验", "立即安装");
                else if (found.forceUpdate) startDownload();
                else if (saved > 0) finish("已保存 " + mb(saved), "继续下载（断点续传）");
                else finish("有可用更新", "立即更新");
            }
            @Override public void failed(UpdateError code, String detail, long saved) {
                if (!current(ticket)) return;
                if (found.forceUpdate && (code == UpdateError.CHECKSUM_MISMATCH || code == UpdateError.PACKAGE_MISMATCH)) {
                    startDownload();
                } else {
                    failure(code, detail, saved);
                }
            }
        });
    }

    private void showSize(long size) {
        displayedSize = size;
        String amount = size > 0 ? android.text.format.Formatter.formatFileSize(activity, size) : "大小待服务器确认";
        notes.setText(amount + (release.changelog.isEmpty() ? "" : "\n" + release.changelog));
    }

    private static String mb(long bytes) {
        return String.format(Locale.ROOT, "%.2f MB", bytes / 1048576.0);
    }

    private void act() {
        if (operation != null) {
            action.setEnabled(false);
            status.setText("正在取消…");
            operation.cancel();
        } else if (apk != null) {
            install(apk);
        } else {
            startDownload();
        }
    }

    private void startDownload() {
        int ticket = ++request;
        browser.setVisibility(View.GONE);
        skip.setEnabled(false);
        bar.setVisibility(View.VISIBLE);
        bar.setIndeterminate(true);
        action.setEnabled(!release.forceUpdate);
        action.setText(release.forceUpdate ? "正在更新" : "取消下载");
        status.setText("正在连接…");
        operation = UpdateDownloader.download(activity, release, activity.getMainExecutor(), new UpdateDownloader.Listener() {
            @Override public void progress(long bytes, long total) {
                if (!current(ticket) || operation == null || operation.isCanceled()) return;
                if (total > 0 && total != displayedSize) showSize(total);
                bar.setIndeterminate(total <= 0);
                if (total > 0) bar.setProgress((int) Math.min(100, bytes * 100.0 / total));
                status.setText("已下载 " + mb(bytes) + (total > 0 ? " / " + mb(total) : ""));
            }
            @Override public void retrying(int attempt) {
                if (current(ticket)) status.setText("连接中断，正在重试 " + attempt + "/3");
            }
            @Override public void complete(Uri file) {
                if (!current(ticket)) return;
                boolean cancelled = operation.isCanceled();
                apk = file;
                finish("安装包已校验", "立即安装");
                if (!cancelled) install(file);
            }
            @Override public void failed(UpdateError code, String detail, long saved) {
                if (current(ticket)) failure(code, detail, saved);
            }
        });
    }

    private void failure(UpdateError code, String detail, long saved) {
        boolean resume = saved > 0 || code == UpdateError.DOWNLOAD_INTERRUPTED
                || code == UpdateError.NETWORK_OFFLINE || code == UpdateError.CANCELLED;
        finish(detail + (resume ? "\n已保存 " + mb(saved) : ""), resume ? "继续下载（断点续传）" : "重新下载");
        browser.setVisibility(View.VISIBLE);
    }

    private void finish(String message, String title) {
        operation = null;
        bar.setVisibility(View.GONE);
        skip.setEnabled(true);
        action.setEnabled(true);
        action.setText(title);
        status.setText(message);
    }

    private void openBrowser() {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(release.apkUrl.toString())));
        } catch (RuntimeException e) {
            status.setText("没有可用的浏览器，请重试应用内下载");
        }
    }

    private void install(Uri file) {
        pendingInstall = null;
        try {
            if (UpdateInstaller.install(activity, file)) report("已打开系统安装界面");
            else {
                pendingInstall = file;
                report(UpdateError.INSTALL_PERMISSION_REQUIRED.message);
            }
        } catch (IOException | RuntimeException e) {
            report("无法打开安装：" + e.getMessage());
            if (dialog != null) {
                browser.setVisibility(View.VISIBLE);
                if (e instanceof FileNotFoundException) {
                    apk = null;
                    action.setText("重新下载");
                }
            }
        }
    }

    private void report(String message) {
        if (dialog != null) status.setText(message);
        else Toast.makeText(activity, message, Toast.LENGTH_SHORT).show();
    }

    public void saveState(Bundle state) {
        if (pendingInstall != null) state.putString("update.pendingInstall", pendingInstall.toString());
    }

    public void restoreState(Bundle state) {
        String saved = state == null ? null : state.getString("update.pendingInstall");
        if (saved != null) pendingInstall = Uri.parse(saved);
    }

    public void onResume() {
        if (pendingInstall != null && activity.getPackageManager().canRequestPackageInstalls()) install(pendingInstall);
    }

    private boolean current(int ticket) {
        return request == ticket && !activity.isFinishing() && !activity.isDestroyed();
    }

    private void invalidate() {
        ++request;
        if (operation != null) operation.cancel();
        operation = null;
    }

    public void close() {
        invalidate();
        if (dialog != null) dialog.dismiss();
        checks.shutdownNow();
    }

    private int dp(int value) { return UiTokens.dp(activity, value); }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(activity);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private TextView label(String text, float size) {
        TextView label = new TextView(activity);
        label.setText(text);
        label.setTextSize(size);
        label.setTextColor(tokens.inkSecondary);
        return label;
    }

    private Button button(String text, Runnable click) {
        Button button = new Button(activity, null, android.R.attr.borderlessButtonStyle);
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinimumHeight(dp(UiTokens.MIN_TOUCH_DP));
        button.setTextSize(UiTokens.TYPE_SUBHEAD);
        button.setText(text);
        button.setTextColor(tokens.accent);
        button.setOnClickListener(v -> click.run());
        return button;
    }

    private void addSpaced(LinearLayout parent, View child) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(UiTokens.SPACE_MD);
        parent.addView(child, lp);
    }
}
