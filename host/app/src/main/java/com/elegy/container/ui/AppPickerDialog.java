package com.elegy.container.ui;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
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
import android.widget.BaseAdapter;
import android.widget.FrameLayout;
import android.widget.ListView;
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

    public static Dialog show(Context ctx, AppIcons icons, Set<String> existingPkgs, Callback cb) {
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

        FrameLayout results = new FrameLayout(ctx);
        sheet.addView(results, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTokens.dp(ctx, 360)));
        ListView list = new ListView(ctx);
        list.setDivider(new ColorDrawable(t.hairline));
        list.setDividerHeight(Math.max(1, UiTokens.dp(ctx, 0.5f)));
        results.addView(list);
        TextView empty = new TextView(ctx);
        empty.setTextSize(UiTokens.TYPE_SUBHEAD);
        empty.setTextColor(t.inkSecondary);
        empty.setGravity(Gravity.CENTER);
        empty.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        results.addView(empty);
        list.setEmptyView(empty);
        ProgressBar loading = new ProgressBar(ctx);
        loading.setContentDescription("正在读取已安装应用");
        results.addView(loading, new FrameLayout.LayoutParams(
                UiTokens.dp(ctx, 28), UiTokens.dp(ctx, 28), Gravity.CENTER));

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
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            sheet.setTranslationY(UiTokens.dpF(ctx, 80));
            sheet.setAlpha(0f);
            sheet.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(240)
                    .setInterpolator(new DecelerateInterpolator())
                    .start();
        }

        final Set<String> added = new HashSet<>(existingPkgs);
        final List<SpaceAppStore.InstalledCandidate> allApps = new ArrayList<>();
        final ExecutorService io = Executors.newSingleThreadExecutor();
        final Handler main = new Handler(Looper.getMainLooper());
        final int iconPx = UiTokens.dp(ctx, 42);

        class Row {
            final LinearLayout row;
            final ImageView icon;
            final TextView name, sub, btn;

            Row() {
                row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(0, UiTokens.dp(ctx, 10), 0, UiTokens.dp(ctx, 10));
                row.setMinimumHeight(UiTokens.dp(ctx, 60));

                icon = new ImageView(ctx);
                LinearLayout.LayoutParams iclp = new LinearLayout.LayoutParams(iconPx, iconPx);
                iclp.rightMargin = UiTokens.dp(ctx, 12);
                row.addView(icon, iclp);

                LinearLayout meta = new LinearLayout(ctx);
                meta.setOrientation(LinearLayout.VERTICAL);
                name = new TextView(ctx);
                name.setTextSize(UiTokens.TYPE_BODY);
                name.setTextColor(t.inkPrimary);
                name.setSingleLine(true);
                name.setEllipsize(TextUtils.TruncateAt.END);
                meta.addView(name);

                sub = new TextView(ctx);
                sub.setTextSize(UiTokens.TYPE_CAPTION);
                sub.setTextColor(t.inkSecondary);
                sub.setSingleLine(true);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                meta.addView(sub);
                row.addView(meta, new LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                btn = new TextView(ctx);
                btn.setTextSize(UiTokens.TYPE_SUBHEAD);
                btn.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
                btn.setGravity(Gravity.CENTER);
                btn.setMinWidth(UiTokens.dp(ctx, 64));
                btn.setMinimumHeight(UiTokens.dp(ctx, 34));
                btn.setPadding(UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 6),
                        UiTokens.dp(ctx, 14), UiTokens.dp(ctx, 6));
                LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                blp.leftMargin = UiTokens.dp(ctx, 10);
                row.addView(btn, blp);

                row.setTag(this);
            }

            void bind(SpaceAppStore.InstalledCandidate c) {
                icons.bind(icon, c.pkg, c.apkPath, 0, iconPx);
                name.setText(c.label);
                sub.setText(c.pkg + (c.splitPaths.length > 0 ? " · " + c.splitPaths.length + " 个分包" : ""));
                boolean exists = added.contains(c.pkg);
                btn.setText(exists ? "已添加" : "添加");
                btn.setContentDescription((exists ? "已添加 " : "添加 ") + c.label);
                btn.setEnabled(!exists);
                btn.setTextColor(exists ? t.inkSecondary : t.accent);
                btn.setBackground(exists
                        ? t.roundedRect(ctx, t.bgSurfaceSecondary, UiTokens.RADIUS_PILL)
                        : t.rippleRounded(ctx, t.accentSubtle, UiTokens.RADIUS_PILL));
                btn.setOnClickListener(exists ? null : v -> {
                    added.add(c.pkg);
                    cb.onPickInstalled(c);
                    bind(c);
                });
            }
        }

        class Apps extends BaseAdapter {
            final List<SpaceAppStore.InstalledCandidate> filtered = new ArrayList<>();
            boolean ready;

            void filter() {
                if (!ready) return;
                String q = search.getText().toString().trim().toLowerCase(Locale.ROOT);
                filtered.clear();
                for (SpaceAppStore.InstalledCandidate c : allApps) {
                    if (q.isEmpty() || c.label.toLowerCase(Locale.ROOT).contains(q)
                            || c.pkg.toLowerCase(Locale.ROOT).contains(q)) filtered.add(c);
                }
                empty.setText(filtered.isEmpty()
                        ? (q.isEmpty() ? "未找到可添加的用户应用" : "未找到匹配的应用") : "");
                notifyDataSetChanged();
                list.setSelection(0);
            }

            @Override public int getCount() { return filtered.size(); }
            @Override public SpaceAppStore.InstalledCandidate getItem(int i) { return filtered.get(i); }
            @Override public long getItemId(int i) { return i; }
            @Override public View getView(int i, View recycled, ViewGroup parent) {
                Row row = recycled == null ? new Row() : (Row) recycled.getTag();
                row.bind(getItem(i));
                return row.row;
            }
        }
        Apps apps = new Apps();
        list.setAdapter(apps);
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) { apps.filter(); }
        });

        Context app = ctx.getApplicationContext();
        dialog.setOnDismissListener(d -> io.shutdownNow());
        dialog.show();
        io.execute(() -> {
            try {
                List<SpaceAppStore.InstalledCandidate> loaded = SpaceAppStore.queryInstalledApps(app);
                main.post(() -> {
                    if (!dialog.isShowing()) return;
                    loading.setVisibility(View.GONE);
                    allApps.addAll(loaded);
                    apps.ready = true;
                    apps.filter();
                });
            } catch (RuntimeException e) {
                main.post(() -> {
                    if (!dialog.isShowing()) return;
                    loading.setVisibility(View.GONE);
                    empty.setText("无法读取应用列表，请重新打开或导入本地 APK");
                });
            } finally {
                io.shutdown();
            }
        });
        return dialog;
    }
}
