package com.elegy.container.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Clean Apple-style per-app bottom action sheet with inline 2-step delete confirmation.
 */
public final class AppActionDialog {

    public interface Callback {
        void onLaunch(SpaceAppStore.SpaceApp app);
        void onConfigureLocation(SpaceAppStore.SpaceApp app);
        void onRemove(SpaceAppStore.SpaceApp app);
    }

    private AppActionDialog() {
    }

    public static Dialog show(Context ctx, AppIcons icons, SpaceAppStore.SpaceApp app,
                            boolean locationActive, Callback cb) {
        UiTokens t = UiTokens.of(ctx);
        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(t.topRoundedSheet(ctx, t.bgSurface, UiTokens.RADIUS_SHEET));
        int padH = UiTokens.dp(ctx, 20);
        sheet.setPadding(padH, UiTokens.dp(ctx, 10), padH, UiTokens.dp(ctx, 28));

        // Handle
        View handle = new View(ctx);
        handle.setBackground(t.roundedRect(ctx, t.hairline, 3));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                UiTokens.dp(ctx, 36), UiTokens.dp(ctx, 4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = UiTokens.dp(ctx, 18);
        sheet.addView(handle, hlp);

        // App identity header
        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        int iconPx = UiTokens.dp(ctx, 48);
        ImageView icon = new ImageView(ctx);
        icons.bind(icon, app, iconPx);
        LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(iconPx, iconPx);
        iclp.rightMargin = UiTokens.dp(ctx, 14);
        head.addView(icon, iclp);

        LinearLayout info = new LinearLayout(ctx);
        info.setOrientation(LinearLayout.VERTICAL);
        TextView name = new TextView(ctx);
        name.setText(app.label);
        name.setTextSize(UiTokens.TYPE_TITLE);
        name.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        name.setTextColor(t.inkPrimary);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(name);

        TextView pkg = new TextView(ctx);
        String suffix = (app.splitPaths.length > 0 ? " · " + app.splitPaths.length + " splits" : "")
                + (locationActive ? " · 虚拟定位已开启" : "");
        pkg.setText(app.pkg + suffix);
        pkg.setTextSize(UiTokens.TYPE_CAPTION);
        pkg.setTextColor(t.inkSecondary);
        pkg.setSingleLine(true);
        pkg.setEllipsize(TextUtils.TruncateAt.END);
        info.addView(pkg);
        head.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams hdlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hdlp.bottomMargin = UiTokens.dp(ctx, 20);
        sheet.addView(head, hdlp);

        // Primary action: Launch
        TextView launchBtn = makeActionRow(ctx, t, "启动应用", t.onAccent, t.accent, true);
        launchBtn.setOnClickListener(v -> {
            dialog.dismiss();
            cb.onLaunch(app);
        });
        sheet.addView(launchBtn, rowParams(ctx, 10));

        // Secondary action: Configure virtual location
        TextView locBtn = makeActionRow(ctx, t,
                locationActive ? "调整虚拟定位" : "配置虚拟定位",
                t.inkPrimary, t.bgSurfaceSecondary, false);
        locBtn.setOnClickListener(v -> {
            dialog.dismiss();
            cb.onConfigureLocation(app);
        });
        sheet.addView(locBtn, rowParams(ctx, 10));

        // Destructive action: 2-step confirm removal (rule #35)
        final boolean[] armed = {false};
        TextView delBtn = makeActionRow(ctx, t, "从空间移除", t.destructive, t.destructiveSubtle, false);
        delBtn.setOnClickListener(v -> {
            if (!armed[0]) {
                armed[0] = true;
                delBtn.setText("再次轻点确认移除");
                delBtn.setBackground(t.rippleRounded(ctx, t.destructive, UiTokens.RADIUS_MD));
                delBtn.setTextColor(t.onAccent);
            } else {
                dialog.dismiss();
                cb.onRemove(app);
            }
        });
        sheet.addView(delBtn, rowParams(ctx, 0));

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

        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            sheet.setTranslationY(UiTokens.dpF(ctx, 64));
            sheet.setAlpha(0f);
            sheet.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(220)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }

        dialog.show();
        return dialog;
    }

    private static TextView makeActionRow(Context ctx, UiTokens t, String label,
                                          int textColor, int bgColor, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(label);
        tv.setTextSize(UiTokens.TYPE_BODY);
        tv.setTextColor(textColor);
        if (bold) {
            tv.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        }
        tv.setGravity(Gravity.CENTER);
        tv.setMinimumHeight(UiTokens.dp(ctx, 48));
        tv.setBackground(t.rippleRounded(ctx, bgColor, UiTokens.RADIUS_MD));
        return tv;
    }

    private static LinearLayout.LayoutParams rowParams(Context ctx, int bottomDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTokens.dp(ctx, 48));
        lp.bottomMargin = UiTokens.dp(ctx, bottomDp);
        return lp;
    }
}
