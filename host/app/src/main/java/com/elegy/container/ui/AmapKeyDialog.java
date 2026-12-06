package com.elegy.container.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Clean Apple-style bottom sheet for configuring & live-testing the AMap Web Service Key.
 */
public final class AmapKeyDialog {

    public interface Callback {
        void onKeyUpdated();
    }

    private AmapKeyDialog() {
    }

    public static void show(Context ctx, Callback cb) {
        UiTokens t = UiTokens.of(ctx);
        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(t.topRoundedSheet(ctx, t.bgSurface, UiTokens.RADIUS_SHEET));
        int padH = UiTokens.dp(ctx, 20);
        sheet.setPadding(padH, UiTokens.dp(ctx, 10), padH, UiTokens.dp(ctx, 32));

        // Handle
        View handle = new View(ctx);
        handle.setBackground(t.roundedRect(ctx, t.hairline, 3));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                UiTokens.dp(ctx, 36), UiTokens.dp(ctx, 4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = UiTokens.dp(ctx, 16);
        sheet.addView(handle, hlp);

        TextView title = new TextView(ctx);
        title.setText("高德地图 Web 服务 Key");
        title.setTextSize(UiTokens.TYPE_TITLE);
        title.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        title.setTextColor(t.inkPrimary);
        sheet.addView(title);

        TextView sub = new TextView(ctx);
        sub.setText("用于地点搜索与拖动地图自动识别街道名；底图浏览与手动选点无需 Key。");
        sub.setTextSize(UiTokens.TYPE_SUBHEAD);
        sub.setTextColor(t.inkSecondary);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = UiTokens.dp(ctx, 6);
        slp.bottomMargin = UiTokens.dp(ctx, 16);
        sheet.addView(sub, slp);

        EditText keyInput = new EditText(ctx);
        keyInput.setHint("粘贴高德 Web 服务 Key（32 位字符）");
        keyInput.setText(AmapGeoClient.getKey(ctx));
        keyInput.setHintTextColor(t.inkTertiary);
        keyInput.setTextColor(t.inkPrimary);
        keyInput.setTextSize(UiTokens.TYPE_BODY);
        keyInput.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL));
        keyInput.setSingleLine(true);
        keyInput.setBackground(t.roundedRect(ctx, t.bgSurfaceSecondary, UiTokens.RADIUS_MD));
        keyInput.setPadding(UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 12),
                UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 12));
        sheet.addView(keyInput, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView status = new TextView(ctx);
        status.setTextSize(UiTokens.TYPE_CAPTION);
        status.setVisibility(View.GONE);
        LinearLayout.LayoutParams stlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stlp.topMargin = UiTokens.dp(ctx, 8);
        sheet.addView(status, stlp);

        TextView saveBtn = new TextView(ctx);
        saveBtn.setText("验证并保存");
        saveBtn.setTextSize(UiTokens.TYPE_BODY);
        saveBtn.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        saveBtn.setTextColor(t.onAccent);
        saveBtn.setGravity(Gravity.CENTER);
        saveBtn.setMinimumHeight(UiTokens.dp(ctx, 48));
        saveBtn.setBackground(t.rippleRounded(ctx, t.accent, UiTokens.RADIUS_MD));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTokens.dp(ctx, 48));
        blp.topMargin = UiTokens.dp(ctx, 16);
        sheet.addView(saveBtn, blp);

        TextView clearBtn = new TextView(ctx);
        clearBtn.setText("清除已保存的 Key");
        clearBtn.setTextSize(UiTokens.TYPE_SUBHEAD);
        clearBtn.setTextColor(t.destructive);
        clearBtn.setGravity(Gravity.CENTER);
        clearBtn.setMinimumHeight(UiTokens.dp(ctx, UiTokens.MIN_TOUCH_DP));
        clearBtn.setVisibility(AmapGeoClient.hasKey(ctx) ? View.VISIBLE : View.GONE);
        clearBtn.setOnClickListener(v -> {
            AmapGeoClient.setKey(ctx, "");
            if (cb != null) cb.onKeyUpdated();
            dialog.dismiss();
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = UiTokens.dp(ctx, 8);
        sheet.addView(clearBtn, clp);

        ExecutorService io = Executors.newSingleThreadExecutor();
        Handler main = new Handler(Looper.getMainLooper());
        saveBtn.setOnClickListener(v -> {
            String raw = keyInput.getText() != null ? keyInput.getText().toString().trim() : "";
            if (raw.isEmpty()) {
                status.setText("请输入有效的 Key");
                status.setTextColor(t.destructive);
                status.setVisibility(View.VISIBLE);
                return;
            }
            saveBtn.setEnabled(false);
            saveBtn.setAlpha(0.6f);
            saveBtn.setText("正在验证高德接口…");
            status.setVisibility(View.GONE);
            io.execute(() -> {
                try {
                    String sample = AmapGeoClient.testKey(raw);
                    AmapGeoClient.setKey(ctx, raw);
                    main.post(() -> {
                        if (cb != null) cb.onKeyUpdated();
                        dialog.dismiss();
                    });
                } catch (Throwable err) {
                    String msg = err.getMessage() != null ? err.getMessage() : "验证失败";
                    main.post(() -> {
                        if (!dialog.isShowing()) return;
                        saveBtn.setEnabled(true);
                        saveBtn.setAlpha(1f);
                        saveBtn.setText("验证并保存");
                        status.setText(msg);
                        status.setTextColor(t.destructive);
                        status.setVisibility(View.VISIBLE);
                    });
                }
            });
        });

        dialog.setOnDismissListener(d -> io.shutdownNow());
        dialog.setContentView(sheet);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setDecorFitsSystemWindows(false);
            w.setNavigationBarColor(Color.TRANSPARENT);
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.dimAmount = t.dark ? 0.6f : 0.35f;
            w.setAttributes(lp);
        }

        sheet.setTranslationY(UiTokens.dpF(ctx, 64));
        sheet.setAlpha(0f);
        sheet.animate().translationY(0f).alpha(1f).setDuration(220)
                .setInterpolator(new DecelerateInterpolator()).start();
        dialog.show();
    }
}
