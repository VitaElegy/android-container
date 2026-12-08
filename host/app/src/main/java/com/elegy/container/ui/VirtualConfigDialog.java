package com.elegy.container.ui;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.os.Bundle;
import android.os.Parcelable;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.core.VirtualConfiguration;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executor;

import static android.view.ViewGroup.LayoutParams.MATCH_PARENT;
import static android.view.ViewGroup.LayoutParams.WRAP_CONTENT;

/** Host-owned settings sheet. All registry I/O runs on the launcher's worker. */
public final class VirtualConfigDialog {
    private final Activity activity;
    private final Context context;
    private final Executor io;
    private final UiTokens tokens;
    private final Dialog dialog;
    private final LinearLayout form;
    private final TextView status;
    private final TextView apply;
    private final TextView cancel;
    private final Map<String, IosSwitchView> switches = new LinkedHashMap<>();
    private EditText model;
    private String initialModel;

    public static Dialog show(Activity activity, Executor io) {
        VirtualConfigDialog sheet = new VirtualConfigDialog(activity, io);
        sheet.dialog.show();
        sheet.dialog.getWindow().setLayout(MATCH_PARENT, WRAP_CONTENT);
        sheet.load();
        return sheet.dialog;
    }

    private VirtualConfigDialog(Activity activity, Executor io) {
        this.activity = activity;
        context = activity.getApplicationContext();
        this.io = io;
        tokens = UiTokens.of(activity);
        dialog = new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout sheet = column();
        sheet.setBackground(tokens.topRoundedSheet(activity, tokens.bgSurface, UiTokens.RADIUS_SHEET));
        sheet.setPadding(dp(24), dp(16), dp(24), dp(24));
        sheet.setFocusableInTouchMode(true);
        sheet.requestFocus();

        TextView title = text("虚拟化设置", UiTokens.TYPE_TITLE, tokens.inkPrimary);
        title.setTypeface(null, Typeface.BOLD);
        title.setAccessibilityHeading(true);
        sheet.addView(title);
        TextView description = text("适用于空间内所有应用。已打开的音视频会话需重新打开。",
                UiTokens.TYPE_SUBHEAD, tokens.inkSecondary);
        description.setPadding(0, dp(4), 0, dp(12));
        sheet.addView(description);

        ScrollView scroll = new ScrollView(activity);
        form = column();
        scroll.addView(form, MATCH_PARENT, WRAP_CONTENT);
        sheet.addView(scroll, new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, 1f));

        status = text("", UiTokens.TYPE_SUBHEAD, tokens.inkSecondary);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sheet.addView(status);

        LinearLayout actions = new LinearLayout(activity);
        actions.setPadding(0, dp(12), 0, 0);
        cancel = button("取消", tokens.inkSecondary, tokens.bgSurfaceSecondary, UiTokens.RADIUS_MD);
        cancel.setOnClickListener(v -> dialog.dismiss());
        actions.addView(cancel, WRAP_CONTENT, WRAP_CONTENT);
        apply = button("应用并热更新", tokens.onAccent, tokens.accent, UiTokens.RADIUS_MD);
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f);
        actionParams.setMarginStart(dp(8));
        actions.addView(apply, actionParams);
        sheet.addView(actions, MATCH_PARENT, WRAP_CONTENT);

        dialog.setContentView(sheet);
        Window window = dialog.getWindow();
        window.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        window.setGravity(Gravity.BOTTOM);
        window.setDimAmount(tokens.dark ? 0.6f : 0.35f);
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
    }

    private VirtualConfiguration readConfig() {
        Bundle result = HostControl.call(context, RegistryProvider.M_GET_VIRTUAL_CONFIG, null);
        if (!result.getBoolean("ok")) throw new IllegalStateException("No config receipt");
        return new VirtualConfiguration(result.getLong("version"), result.getString("payload", ""));
    }

    private void load() {
        apply.setVisibility(View.GONE);
        setStatus("正在读取设置…", false);
        io.execute(() -> {
            try {
                VirtualConfiguration config = readConfig();
                onUi(() -> buildForm(config));
            } catch (RuntimeException e) {
                Log.w("Container", "Unable to read virtualization settings", e);
                onUi(() -> {
                    setStatus("无法读取虚拟化设置", true);
                    apply.setText("重试");
                    apply.setVisibility(View.VISIBLE);
                    apply.setOnClickListener(v -> load());
                });
            }
        });
    }

    private void buildForm(VirtualConfiguration config) {
        TextView label = text("虚拟机型", UiTokens.TYPE_BODY, tokens.inkPrimary);
        label.setTypeface(null, Typeface.BOLD);
        form.addView(label);

        initialModel = config.hasCustomModel() ? config.model() : "";
        model = new EditText(activity);
        model.setId(View.generateViewId());
        label.setLabelFor(model.getId());
        model.setTextSize(UiTokens.TYPE_BODY);
        model.setTextColor(tokens.inkPrimary);
        model.setHintTextColor(tokens.inkSecondary);
        model.setHint("GuestModel（默认）");
        model.setText(initialModel);
        model.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        model.setSingleLine(true);
        model.setImeOptions(EditorInfo.IME_ACTION_DONE);
        model.setMinimumHeight(dp(UiTokens.MIN_TOUCH_DP));
        model.setPadding(dp(12), dp(8), dp(12), dp(8));
        model.setBackground(tokens.roundedRect(activity, tokens.bgSurfaceSecondary, UiTokens.RADIUS_MD));
        LinearLayout.LayoutParams modelParams = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        modelParams.topMargin = dp(8);
        form.addView(model, modelParams);

        HorizontalScrollView presets = new HorizontalScrollView(activity);
        presets.setHorizontalScrollBarEnabled(false);
        presets.setPadding(0, dp(8), 0, dp(12));
        LinearLayout chips = new LinearLayout(activity);
        for (String name : new String[] {"Pixel 9 Pro", "SM-S9280", "GuestModel"}) {
            TextView chip = button(name, tokens.accent, tokens.accentSubtle, UiTokens.RADIUS_PILL);
            chip.setOnClickListener(v -> {
                model.setText(name);
                model.setSelection(name.length());
            });
            LinearLayout.LayoutParams chipParams = new LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT);
            if (chips.getChildCount() > 0) chipParams.setMarginStart(dp(8));
            chips.addView(chip, chipParams);
        }
        presets.addView(chips);
        form.addView(presets, MATCH_PARENT, WRAP_CONTENT);

        addSwitch("identity", "虚拟设备身份与 MediaDrm", config.identityEnabledOrLegacyDefault());
        addSwitch("sensor", "虚拟传感器", config.sensorEnabled());
        addSwitch("audio", "虚拟麦克风/音频", config.audioEnabled());
        addSwitch("camera", "虚拟摄像头", config.cameraEnabled());
        addSwitch("policy", "运行时策略引擎", config.policyEnabled());

        setStatus(null, false);
        apply.setText("应用并热更新");
        apply.setOnClickListener(v -> save());
        apply.setVisibility(View.VISIBLE);
    }

    private void addSwitch(String key, String label, boolean checked) {
        View separator = new View(activity);
        separator.setBackgroundColor(tokens.hairline);
        form.addView(separator, MATCH_PARENT, 1);

        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(48));
        TextView title = text(label, UiTokens.TYPE_BODY, tokens.inkPrimary);
        title.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        title.setPadding(0, 0, dp(8), 0);
        row.addView(title, new LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f));

        IosSwitchView toggle = new IosSwitchView(activity);
        toggle.setContentDescription(label);
        toggle.setCheckedImmediate(checked);
        toggle.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo node) {
                super.onInitializeAccessibilityNodeInfo(host, node);
                node.setClassName("android.widget.Switch");
                node.setCheckable(true);
                node.setChecked(toggle.isChecked());
            }
        });
        row.addView(toggle, WRAP_CONTENT, WRAP_CONTENT);
        form.addView(row, MATCH_PARENT, WRAP_CONTENT);
        switches.put(key, toggle);
    }

    private void save() {
        String name = model.getText().toString().trim();
        Map<String, String> edits = new LinkedHashMap<>();
        if (!initialModel.equals(name)) {
            if (name.indexOf(';') >= 0 || (!name.isEmpty()
                    && !name.equals(new VirtualConfiguration(0, "model=" + name).model()))) {
                setStatus("机型名称过长或包含无效字符", true);
                return;
            }
            edits.put("model", name);
        }
        switches.forEach((key, toggle) -> edits.put(key, toggle.isChecked() ? "1" : "0"));
        model.clearFocus();
        activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(model.getWindowToken(), 0);
        apply.setEnabled(false);
        cancel.setEnabled(false);
        dialog.setCancelable(false);
        setStatus("正在应用设置…", false);

        io.execute(() -> {
            try {
                Bundle request = new Bundle();
                // Read again to retain policyMethod entries added since this sheet opened.
                request.putString("payload", readConfig().payloadWithEdits(edits));
                Bundle result = HostControl.call(context, RegistryProvider.M_SET_VIRTUAL_CONFIG, request);
                onUi(() -> finishSave(result));
            } catch (RuntimeException e) {
                Log.w("Container", "Unable to confirm virtualization settings", e);
                onUi(() -> finishSave(Bundle.EMPTY));
            }
        });
    }

    private void finishSave(Bundle result) {
        if (!result.getBoolean("committed")) {
            dialog.setCancelable(true);
            apply.setEnabled(true);
            cancel.setEnabled(true);
            setStatus("无法确认是否已保存，请重试或重新打开设置核对", true);
            return;
        }
        int delivered = 0;
        Parcelable[] slots = result.getParcelableArray("slots", Bundle.class);
        if (slots != null) {
            for (Parcelable item : slots) {
                if (item instanceof Bundle receipt && receipt.getBoolean("ok")) delivered++;
            }
        }
        String summary = "版本 " + result.getLong("version") + " · 已推送 " + delivered
                + "/" + result.getInt("targets") + " 个槽位";
        if ("ERR_STALE:configVersion".equals(result.getString("error"))) {
            summary += "\n已有更新版本，请重新打开确认";
        } else if (!result.getBoolean("ok")) {
            summary += "\n部分槽位未确认";
        }
        dialog.dismiss();
        Toast.makeText(activity, summary, Toast.LENGTH_LONG).show();
    }

    private void onUi(Runnable task) {
        activity.runOnUiThread(() -> {
            if (dialog.isShowing() && !activity.isFinishing() && !activity.isDestroyed()) task.run();
        });
    }

    private void setStatus(String message, boolean error) {
        status.setVisibility(message == null ? View.GONE : View.VISIBLE);
        status.setTextColor(error ? tokens.destructive : tokens.inkSecondary);
        status.setText(message);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(activity);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView button(String label, int color, int background, int radius) {
        TextView button = text(label, UiTokens.TYPE_SUBHEAD, color);
        button.setGravity(Gravity.CENTER);
        button.setMinimumHeight(dp(UiTokens.MIN_TOUCH_DP));
        button.setPadding(dp(12), dp(4), dp(12), dp(4));
        button.setBackground(tokens.rippleRounded(activity, background, radius));
        return button;
    }

    private TextView text(String label, float size, int color) {
        TextView view = new TextView(activity);
        view.setText(label);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    private int dp(int value) {
        return UiTokens.dp(activity, value);
    }
}
