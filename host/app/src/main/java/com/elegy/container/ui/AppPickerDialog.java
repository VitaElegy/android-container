package com.elegy.container.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Apple-style modal bottom sheet to 1-tap clone installed apps (e.g. WeCom)
 * or import a local APK file. Instant search filtering, zero box clutter.
 */
public final class AppPickerDialog {

    public interface Callback {
        void onPickInstalled(SpaceAppStore.InstalledCandidate candidate);
        void onPickLocalApk();
    }

    private AppPickerDialog() {
    }

    public static void show(Context ctx, Set<String> existingPkgs, Callback cb) {
        UiTokens t = UiTokens.of(ctx);
        Dialog dialog = new Dialog(ctx);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = new LinearLayout(ctx);
        sheet.setOrientation(LinearLayout.VERTICAL);
        sheet.setBackground(t.topRoundedSheet(ctx, t.bgSurface, UiTokens.RADIUS_SHEET));
        int padH = UiTokens.dp(ctx, 20);
        sheet.setPadding(padH, UiTokens.dp(ctx, 10), padH, UiTokens.dp(ctx, 24));

        // Drag handle pill
        View handle = new View(ctx);
        handle.setBackground(t.roundedRect(ctx, t.hairline, 3));
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                UiTokens.dp(ctx, 36), UiTokens.dp(ctx, 4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = UiTokens.dp(ctx, 14);
        sheet.addView(handle, hlp);

        // Header row: title + close
        LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(ctx);
        title.setText("添加应用");
        title.setTextSize(UiTokens.TYPE_TITLE);
        title.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        title.setTextColor(t.inkPrimary);
        header.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView closeBtn = new TextView(ctx);
        closeBtn.setText("完成");
        closeBtn.setTextSize(UiTokens.TYPE_BODY);
        closeBtn.setTextColor(t.accent);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setMinWidth(UiTokens.dp(ctx, 48));
        closeBtn.setMinHeight(UiTokens.dp(ctx, UiTokens.MIN_TOUCH_DP));
        closeBtn.setOnClickListener(v -> dialog.dismiss());
        header.addView(closeBtn);
        sheet.addView(header);

        // Search bar (clean Apple pill input)
        EditText search = new EditText(ctx);
        search.setHint("搜索已安装应用，如 大型多进程应用");
        search.setHintTextColor(t.inkTertiary);
        search.setTextColor(t.inkPrimary);
        search.setTextSize(UiTokens.TYPE_BODY);
        search.setSingleLine(true);
        search.setBackground(t.roundedRect(ctx, t.bgSurfaceSecondary, UiTokens.RADIUS_MD));
        search.setPadding(UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 11),
                UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 11));
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = UiTokens.dp(ctx, 8);
        slp.bottomMargin = UiTokens.dp(ctx, 12);
        sheet.addView(search, slp);

        // Local APK import row
        LinearLayout importRow = new LinearLayout(ctx);
        importRow.setOrientation(LinearLayout.HORIZONTAL);
        importRow.setGravity(Gravity.CENTER_VERTICAL);
        importRow.setBackground(t.rippleRounded(ctx, t.bgSurfaceSecondary, UiTokens.RADIUS_MD));
        importRow.setPadding(UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 12),
                UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 12));
        importRow.setMinimumHeight(UiTokens.dp(ctx, 48));
        TextView importLabel = new TextView(ctx);
        importLabel.setText("从本地文件导入 APK");
        importLabel.setTextSize(UiTokens.TYPE_BODY);
        importLabel.setTextColor(t.accent);
        importRow.addView(importLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chevron = new TextView(ctx);
        chevron.setText("›");
        chevron.setTextSize(UiTokens.TYPE_TITLE);
        chevron.setTextColor(t.inkTertiary);
        importRow.addView(chevron);
        importRow.setOnClickListener(v -> {
            dialog.dismiss();
            cb.onPickLocalApk();
        });
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.bottomMargin = UiTokens.dp(ctx, 12);
        sheet.addView(importRow, ilp);

        // Scrollable app list
        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout listBox = new LinearLayout(ctx);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams sclp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTokens.dp(ctx, 360));
        sheet.addView(scroll, sclp);

        // Loading indicator
        ProgressBar loading = new ProgressBar(ctx);
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(
                UiTokens.dp(ctx, 28), UiTokens.dp(ctx, 28));
        llp.gravity = Gravity.CENTER_HORIZONTAL;
        llp.topMargin = UiTokens.dp(ctx, 48);
        listBox.addView(loading, llp);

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

        // Smooth Apple bottom-sheet entrance
        sheet.setTranslationY(UiTokens.dpF(ctx, 80));
        sheet.setAlpha(0f);
        sheet.animate()
                .translationY(0f)
                .alpha(1f)
                .setDuration(240)
                .setInterpolator(new DecelerateInterpolator())
                .start();

        final Set<String> added = new HashSet<>(existingPkgs);
        final List<SpaceAppStore.InstalledCandidate> allApps = new ArrayList<>();
        final ExecutorService io = Executors.newSingleThreadExecutor();
        final Handler main = new Handler(Looper.getMainLooper());
        final int iconPx = UiTokens.dp(ctx, 42);

        Runnable render = () -> {
            listBox.removeAllViews();
            String q = search.getText() != null
                    ? search.getText().toString().trim().toLowerCase(Locale.ROOT) : "";
            int shown = 0;
            for (SpaceAppStore.InstalledCandidate c : allApps) {
                if (!q.isEmpty()
                        && !c.label.toLowerCase(Locale.ROOT).contains(q)
                        && !c.pkg.toLowerCase(Locale.ROOT).contains(q)) {
                    continue;
                }
                if (shown > 0) {
                    View div = new View(ctx);
                    div.setBackgroundColor(t.hairline);
                    LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, UiTokens.dp(ctx, 0.5f)));
                    dlp.leftMargin = UiTokens.dp(ctx, 54);
                    listBox.addView(div, dlp);
                }
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, UiTokens.dp(ctx, 10), 0, UiTokens.dp(ctx, 10));
                row.setMinimumHeight(UiTokens.dp(ctx, 60));

                ImageView icon = new ImageView(ctx);
                icon.setImageDrawable(SpaceAppStore.loadSquircleIcon(ctx, c.pkg, c.apkPath, iconPx));
                LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(iconPx, iconPx);
                iclp.rightMargin = UiTokens.dp(ctx, 12);
                row.addView(icon, iclp);

                LinearLayout meta = new LinearLayout(ctx);
                meta.setOrientation(LinearLayout.VERTICAL);
                TextView name = new TextView(ctx);
                name.setText(c.label);
                name.setTextSize(UiTokens.TYPE_BODY);
                name.setTextColor(t.inkPrimary);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                meta.addView(name);

                TextView sub = new TextView(ctx);
                String splitInfo = c.splitPaths.length > 0 ? " · " + c.splitPaths.length + " splits" : "";
                sub.setText(c.pkg + splitInfo);
                sub.setTextSize(UiTokens.TYPE_CAPTION);
                sub.setTextColor(t.inkSecondary);
                sub.setSingleLine(true);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                meta.addView(sub);
                row.addView(meta, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                boolean isAdded = added.contains(c.pkg);
                TextView btn = new TextView(ctx);
                btn.setText(isAdded ? "已添加" : "添加");
                btn.setTextSize(UiTokens.TYPE_SUBHEAD);
                btn.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
                btn.setGravity(Gravity.CENTER);
                btn.setMinWidth(UiTokens.dp(ctx, 64));
                btn.setMinimumHeight(UiTokens.dp(ctx, 34));
                btn.setPadding(UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 6),
                        UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 6));
                if (isAdded) {
                    btn.setTextColor(t.inkSecondary);
                    btn.setBackground(t.roundedRect(ctx, t.bgSurfaceSecondary, UiTokens.RADIUS_PILL));
                } else {
                    btn.setTextColor(t.accent);
                    btn.setBackground(t.rippleRounded(ctx, t.accentSubtle, UiTokens.RADIUS_PILL));
                    btn.setOnClickListener(v -> {
                        added.add(c.pkg);
                        cb.onPickInstalled(c);
                        btn.setText("已添加");
                        btn.setTextColor(t.inkSecondary);
                        btn.setBackground(t.roundedRect(ctx, t.bgSurfaceSecondary, UiTokens.RADIUS_PILL));
                        btn.setOnClickListener(null);
                    });
                }
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.leftMargin = UiTokens.dp(ctx, 10);
                row.addView(btn, blp);

                listBox.addView(row);
                shown++;
            }
            if (shown == 0) {
                TextView empty = new TextView(ctx);
                empty.setText(q.isEmpty() ? "未找到可添加的用户应用" : "未找到匹配“" + q + "”的应用");
                empty.setTextSize(UiTokens.TYPE_SUBHEAD);
                empty.setTextColor(t.inkSecondary);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, UiTokens.dp(ctx, 48), 0, UiTokens.dp(ctx, 48));
                listBox.addView(empty);
            }
        };

        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                render.run();
            }
        });

        io.execute(() -> {
            List<SpaceAppStore.InstalledCandidate> loaded = SpaceAppStore.queryInstalledApps(ctx);
            main.post(() -> {
                if (dialog.isShowing()) {
                    allApps.clear();
                    allApps.addAll(loaded);
                    render.run();
                }
            });
            io.shutdown();
        });

        dialog.show();
    }
}
