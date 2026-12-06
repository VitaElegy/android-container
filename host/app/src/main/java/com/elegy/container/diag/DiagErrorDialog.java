package com.elegy.container.diag;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Typeface;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.elegy.container.BuildConfig;
import com.elegy.container.ui.UiTokens;
import java.net.URI;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class DiagErrorDialog {
    static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "diag-history");
        t.setDaemon(true);
        return t;
    });

    private DiagErrorDialog() {}
    static boolean alive(Activity a) { return !a.isFinishing() && !a.isDestroyed(); }

    static LinearLayout column(Activity a) {
        LinearLayout layout = new LinearLayout(a);
        layout.setOrientation(LinearLayout.VERTICAL);
        int pad = UiTokens.dp(a, UiTokens.SPACE_LG);
        layout.setPadding(pad, pad, pad, pad);
        layout.setBackgroundColor(UiTokens.of(a).bgSurface);
        return layout;
    }

    static TextView row(Activity a, LinearLayout content, String text, float size, int color) {
        TextView v = new TextView(a);
        v.setText(text);
        v.setTextSize(size);
        v.setTextColor(color);
        int gap = UiTokens.dp(a, UiTokens.SPACE_SM);
        v.setPadding(gap, gap, gap, gap);
        content.addView(v);
        return v;
    }

    static TextView action(Activity a, LinearLayout content, String text) {
        UiTokens t = UiTokens.of(a);
        TextView v = row(a, content, text, UiTokens.TYPE_BODY, t.accent);
        v.setGravity(android.view.Gravity.CENTER_VERTICAL);
        v.setMinHeight(UiTokens.dp(a, UiTokens.MIN_TOUCH_DP));
        v.setBackground(t.rippleRounded(a, t.bgSurface, UiTokens.RADIUS_SM));
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override public void onInitializeAccessibilityNodeInfo(View host,
                    android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
            }
        });
        return v;
    }

    static String status(DiagReport r) {
        switch (r.uploadStatus) {
            case FAILED: return "上传失败";
            case UPLOADED: return "已上传" + (r.serverReceiptId.isEmpty() ? "" : " · 回执 " + r.serverReceiptId);
            default: return "仅本机";
        }
    }

    static String details(DiagReport r) {
        StringBuilder text = new StringBuilder("步骤记录\n");
        SimpleDateFormat time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT);
        for (DiagBreadcrumb b : r.breadcrumbs) {
            text.append(time.format(new Date(b.timestampMs))).append("  ").append(b.processName)
                    .append("  ").append(b.stage).append('/').append(b.event)
                    .append(b.ok ? "  " : "  失败 · ").append(b.detail).append('\n');
        }
        if (r.stage == DiagStage.SLOT_DEATH) {
            text.append("\n退出原因  ").append(r.exitReason.isEmpty() ? "无系统记录" : r.exitReason)
                    .append("  ").append(r.exitStatus).append('\n').append(r.exitDescription)
                    .append("\nPSS / RSS (KiB)  ").append(r.exitPssKb).append(" / ").append(r.exitRssKb)
                    .append("\n退出跟踪\n").append(r.exitTrace.isEmpty() ? "系统未提供" : r.exitTrace).append('\n');
        }
        text.append("\n系统代理\n");
        for (Map.Entry<String, String> p : r.proxyStatus.entrySet())
            text.append(p.getKey()).append("  ").append(p.getValue()).append('\n');
        text.append("\n异常堆栈\n").append(r.stackTrace);
        if (!r.recentLogcat.isEmpty()) text.append("\n进程日志\n").append(r.recentLogcat);
        return text.toString();
    }

    public static AlertDialog show(Activity a, DiagReport r) {
        if (!alive(a)) return null;
        UiTokens t = UiTokens.of(a);
        LinearLayout content = column(a);
        ScrollView scroll = new ScrollView(a);
        scroll.addView(content);
        TextView badge = row(a, content, r.stage.name(), UiTokens.TYPE_CAPTION, t.destructive);
        badge.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        badge.setBackground(t.roundedRect(a, t.destructiveSubtle, UiTokens.RADIUS_PILL));
        TextView summary = row(a, content, r.summary, UiTokens.TYPE_TITLE, t.inkPrimary);
        summary.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        String rom = String.valueOf(r.deviceInfo.getOrDefault("ro.build.version.oplusrom", ""));
        if (rom.isEmpty()) rom = String.valueOf(r.deviceInfo.getOrDefault("ro.miui.ui.version.name", ""));
        String info = r.deviceInfo.getOrDefault("model", "") + " · Android "
                + r.deviceInfo.getOrDefault("release", "") + " " + rom
                + "\n" + r.guestPkg + " " + r.guestVersionName + " · " + r.processName
                + (r.slot < 0 ? "" : " · p" + r.slot) + "\n" + r.errorCode;
        row(a, content, info, UiTokens.TYPE_SUBHEAD, t.inkSecondary);
        TextView state = row(a, content, status(r), UiTokens.TYPE_SUBHEAD, t.inkSecondary);
        state.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        String host;
        try { host = URI.create(BuildConfig.DIAG_UPLOAD_URL).getHost(); }
        catch (IllegalArgumentException e) { host = null; }
        TextView upload = action(a, content, "上传日志到 " + (host == null ? "服务器" : host));
        upload.setEnabled(r.uploadStatus != DiagReport.UploadStatus.UPLOADED);
        TextView copy = action(a, content, "复制诊断文本");
        TextView expand = action(a, content, "展开诊断详情");
        String detail = details(r);
        TextView more = row(a, content, detail, UiTokens.TYPE_CAPTION, t.inkSecondary);
        more.setTypeface(Typeface.MONOSPACE);
        more.setTextIsSelectable(true);
        more.setVisibility(View.GONE);
        expand.setOnClickListener(v -> {
            boolean open = more.getVisibility() != View.VISIBLE;
            more.setVisibility(open ? View.VISIBLE : View.GONE);
            expand.setText(open ? "收起诊断详情" : "展开诊断详情");
        });
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle("诊断报告").setView(scroll)
                .setNegativeButton("关闭", null).create();
        upload.setOnClickListener(v -> {
            upload.setEnabled(false);
            state.setText("正在上传…");
            IO.execute(() -> {
                DiagUploader.Result result = new DiagUploader(new DiagStore(a)).upload(r);
                a.runOnUiThread(() -> {
                    if (!alive(a) || !dialog.isShowing()) return;
                    state.setText(result.message);
                    upload.setEnabled(!result.ok);
                    upload.setText(result.ok ? "已上传" : "重新上传");
                });
            });
        });
        copy.setOnClickListener(v -> {
            ClipboardManager clipboard = a.getSystemService(ClipboardManager.class);
            clipboard.setPrimaryClip(ClipData.newPlainText("诊断报告",
                    r.reportId + "\n" + r.summary + "\n" + info + "\n" + detail));
            state.setText("已复制诊断文本");
        });
        dialog.show();
        if (r.isAsyncLaunchFailure() || r.stage == DiagStage.RUNTIME_CRASH || r.stage == DiagStage.SLOT_DEATH) {
            IO.execute(() -> {
                try { new DiagStore(a).markSeen(r.reportId); }
                catch (java.io.IOException ignored) {}
            });
        }
        return dialog;
    }
}
