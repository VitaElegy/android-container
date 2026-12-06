package com.elegy.container.diag;

import android.app.Activity;
import android.app.AlertDialog;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import com.elegy.container.ui.UiTokens;
import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;
import java.util.List;

public final class DiagHistoryDialog {
    private DiagHistoryDialog() {}

    public static void show(Activity a) {
        if (!DiagErrorDialog.alive(a)) return;
        DiagStore store = new DiagStore(a);
        LinearLayout content = DiagErrorDialog.column(a);
        ScrollView scroll = new ScrollView(a);
        scroll.addView(content);
        AlertDialog dialog = new AlertDialog.Builder(a).setTitle("诊断历史").setView(scroll)
                .setNegativeButton("关闭", null).show();
        TextView message = DiagErrorDialog.row(a, content, "正在读取…", UiTokens.TYPE_SUBHEAD,
                UiTokens.of(a).inkSecondary);
        DiagErrorDialog.IO.execute(() -> {
            try {
                List<DiagReport> reports = store.listRecent();
                a.runOnUiThread(() -> {
                    if (!DiagErrorDialog.alive(a) || !dialog.isShowing()) return;
                    message.setText(reports.isEmpty() ? "暂无诊断记录" : "共 " + reports.size() + " 份记录");
                    if (reports.isEmpty()) return;
                    TextView upload = DiagErrorDialog.action(a, content, "一键上传全部未上传");
                    upload.setEnabled(reports.stream().anyMatch(r -> r.uploadStatus != DiagReport.UploadStatus.UPLOADED));
                    upload.setOnClickListener(v -> {
                        upload.setEnabled(false);
                        message.setText("正在上传…");
                        DiagErrorDialog.IO.execute(() -> {
                            DiagUploader uploader = new DiagUploader(store);
                            int ok = 0, failed = 0;
                            for (DiagReport r : reports) {
                                if (r.uploadStatus == DiagReport.UploadStatus.UPLOADED) continue;
                                if (uploader.upload(r).ok) ok++; else failed++;
                            }
                            String status = "已上传 " + ok + " 份，失败 " + failed + " 份";
                            a.runOnUiThread(() -> {
                                if (!dialog.isShowing() || !DiagErrorDialog.alive(a)) return;
                                dialog.dismiss();
                                show(a);
                                android.widget.Toast.makeText(a, status, android.widget.Toast.LENGTH_LONG).show();
                            });
                        });
                    });
                    TextView clear = DiagErrorDialog.action(a, content, "清空历史");
                    clear.setTextColor(UiTokens.of(a).destructive);
                    clear.setOnClickListener(v -> new AlertDialog.Builder(a).setMessage("删除本机全部诊断记录？")
                            .setNegativeButton("取消", null).setPositiveButton("清空", (d, w) ->
                                    DiagErrorDialog.IO.execute(() -> {
                                        try {
                                            store.clearAll();
                                            a.runOnUiThread(dialog::dismiss);
                                        } catch (IOException e) {
                                            a.runOnUiThread(() -> message.setText("清空失败"));
                                        }
                                    })).show());
                    for (DiagReport r : reports) {
                        String time = DateFormat.getDateTimeInstance().format(new Date(r.createdAtMs));
                        UiTokens tokens = UiTokens.of(a);
                        LinearLayout item = new LinearLayout(a);
                        item.setOrientation(LinearLayout.HORIZONTAL);
                        item.setGravity(android.view.Gravity.CENTER_VERTICAL);
                        item.setBackground(tokens.rippleRounded(a, tokens.bgSurface, UiTokens.RADIUS_SM));
                        content.addView(item);
                        TextView title = DiagErrorDialog.row(a, item, r.stage.label + " · " + r.guestPkg
                                + "\n" + time, UiTokens.TYPE_SUBHEAD, tokens.inkPrimary);
                        title.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
                        boolean uploaded = r.uploadStatus == DiagReport.UploadStatus.UPLOADED;
                        TextView badge = DiagErrorDialog.row(a, item, uploaded ? "已上传" : DiagErrorDialog.status(r),
                                UiTokens.TYPE_CAPTION, uploaded ? tokens.positive : tokens.inkSecondary);
                        badge.setBackground(tokens.roundedRect(a, uploaded ? tokens.positiveSubtle
                                : tokens.bgSurfaceSecondary, UiTokens.RADIUS_PILL));
                        item.setOnClickListener(v -> {
                            dialog.dismiss();
                            DiagErrorDialog.show(a, r);
                        });
                    }
                });
            } catch (IOException e) {
                a.runOnUiThread(() -> message.setText("无法读取诊断记录"));
            }
        });
    }
}
