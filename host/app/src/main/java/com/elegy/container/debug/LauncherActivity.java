package com.elegy.container.debug;

import com.elegy.container.diag.DiagErrorDialog;
import com.elegy.container.diag.DiagHistoryDialog;
import com.elegy.container.diag.DiagRecorder;
import com.elegy.container.diag.DiagReport;
import com.elegy.container.diag.DiagStage;
import com.elegy.container.diag.DiagStore;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.Editable;
import android.text.InputType;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.animation.DecelerateInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.location.VirtualLocationProfile;
import com.elegy.container.ui.AmapGeoClient;
import com.elegy.container.ui.AmapInteractiveView;
import com.elegy.container.ui.AmapKeyDialog;
import com.elegy.container.update.UpdateDialog;
import com.elegy.container.ui.AppActionDialog;
import com.elegy.container.ui.AppPickerDialog;
import com.elegy.container.ui.IosSwitchView;
import com.elegy.container.ui.SpaceAppStore;
import com.elegy.container.ui.SpaceStagingHelper;
import com.elegy.container.ui.UiTokens;
import com.elegy.container.ui.VirtualConfigDialog;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Apple-restrained native Android frontend for android-container.
 *
 * <p>Security invariant (P5-REG-1): never reads incoming Intent extras; all actions
 * originate strictly from interactive user gestures in the host main process.</p>
 */
public class LauncherActivity extends Activity {

    private static final int REQ_IMPORT_APK = 4101;
    private static final int TAB_SPACE = 0;
    private static final int TAB_LOCATION = 1;

    private static final class Preset {
        final String name;
        final double gcjLat;
        final double gcjLon;
        final int mcc;
        final int mnc;

        Preset(String name, double gcjLat, double gcjLon, int mcc, int mnc) {
            this.name = name;
            this.gcjLat = gcjLat;
            this.gcjLon = gcjLon;
            this.mcc = mcc;
            this.mnc = mnc;
        }
    }

    private static final Preset[] PRESETS = {
            new Preset("北京 · 国贸", 39.9087, 116.4605, 460, 0),
            new Preset("上海 · 陆家嘴", 31.2397, 121.4998, 460, 0),
            new Preset("深圳 · 南山", 22.5333, 113.9304, 460, 0),
            new Preset("成都 · 天府广场", 30.6574, 104.0659, 460, 0),
            new Preset("硅谷", 37.4220, -122.0841, 310, 410),
    };

    private UiTokens t;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ExecutorService geoPool = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());

    private int activeTab = TAB_SPACE;
    private List<SpaceAppStore.SpaceApp> spaceApps;
    private final Map<String, Boolean> locEnabledByPkg = new HashMap<>();
    private String selectedLocPkg;
    private String activePlaceTitle = PRESETS[0].name;
    private int activePresetIndex = 0;
    private double currentGcjLat = PRESETS[0].gcjLat;
    private double currentGcjLon = PRESETS[0].gcjLon;
    private boolean updatingInputs = false;
    private boolean advancedExpanded = false;
    private volatile String launchingPkg;
    private static final long CRASH_WINDOW_MS = 90_000L;
    private boolean resumed;
    private android.os.FileObserver reportObserver;
    private android.app.AlertDialog launchError;

    private void showLaunchError(DiagReport report) {
        if (launchError != null) launchError.dismiss();
        launchError = DiagErrorDialog.show(this, report);
    }

    private void stopCrashWatch() {
        main.removeCallbacks(checkCrash);
        if (reportObserver != null) {
            reportObserver.stopWatching();
            reportObserver = null;
        }
    }
    private final Runnable checkCrash = this::checkRecentLaunchCrash;

    private android.content.SharedPreferences launchWatch() {
        return getSharedPreferences("diag_launch_watch", MODE_PRIVATE);
    }

    private void checkRecentLaunchCrash() {
        android.content.SharedPreferences watch = launchWatch();
        long start = watch.getLong("start", 0);
        if (!resumed || start == 0 || io.isShutdown()) {
            stopCrashWatch();
            return;
        }
        if (reportObserver == null) {
            try {
                reportObserver = new DiagStore(this).observeReports(() -> main.post(checkCrash));
            } catch (java.io.IOException ignored) {
                // Retry from the foreground if the directory was temporarily unavailable.
            }
        }
        String pkg = watch.getString("pkg", "");
        int slot = watch.getInt("slot", -1);
        int gen = watch.getInt("generation", -1);
        io.execute(() -> {
            DiagReport found = null;
            try {
                found = new DiagStore(this).getLatestUnseenCrash(start, start + CRASH_WINDOW_MS, pkg, slot, gen, true);
            } catch (java.io.IOException e) {
                android.util.Log.w("Container", "DIAG_HISTORY_READ_FAILED");
            }
            DiagReport report = found;
            main.post(() -> {
                if (!resumed || isFinishing() || isDestroyed() || watch.getLong("start", 0) != start) return;
                main.removeCallbacks(checkCrash);
                if (report != null) {
                    watch.edit().clear().apply();
                    stopCrashWatch();
                    showLaunchError(report);
                } else if (System.currentTimeMillis() < start + CRASH_WINDOW_MS + 2000) {
                    long remaining = start + CRASH_WINDOW_MS + 2000 - System.currentTimeMillis();
                    main.postDelayed(checkCrash, reportObserver == null ? 1200 : Math.max(1, remaining));
                } else {
                    stopCrashWatch();
                    watch.edit().clear().apply();
                }
            });
        });
    }

    /** Runs on the launch worker, reading the detailed report only from private storage. */
    private void launchFailed(DiagStage stage, String pkg, Bundle reply, Throwable cause) {
        String id = reply == null ? null : reply.getString("err_report_id");
        DiagReport report = null;
        android.content.SharedPreferences watch = launchWatch();
        long start = watch.getLong("start", 0);
        if (stage == DiagStage.ACTIVITY_LAUNCH && start > 0 && pkg.equals(watch.getString("pkg", ""))) {
            try {
                report = new DiagStore(this).getLatestUnseenCrash(start, start + CRASH_WINDOW_MS,
                        pkg, watch.getInt("slot", -1), watch.getInt("generation", -1));
            } catch (java.io.IOException ignored) {}
        }
        if (report == null && id != null) {
            try {
                report = new DiagStore(this).getById(id);
                if (report != null && !report.guestPkg.isEmpty() && !pkg.equals(report.guestPkg)) {
                    report = null;
                }
            }
            catch (java.io.IOException ignored) {}
        }
        if (report == null) {
            if (reply != null) {
                try { stage = DiagStage.valueOf(reply.getString("err_stage", stage.name())); }
                catch (IllegalArgumentException ignored) {}
            }
            String code = reply == null ? stage.name() : reply.getString("error", stage.name());
            if (cause == null) cause = new IllegalStateException(reply == null ? "服务未返回回执" : code);
            report = DiagRecorder.capture(this, stage, code, cause, pkg, -1, -1, android.os.Process.myPid());
        }
        // A failed Binder transaction can return before :hs observes slot death. Show its
        // immediate error, then replace that dialog if the exact crash arrives later.
        boolean awaitDeath = start > 0 && stage == DiagStage.ACTIVITY_LAUNCH
                && report.stage != DiagStage.RUNTIME_CRASH && report.stage != DiagStage.SLOT_DEATH;
        if (!awaitDeath) watch.edit().clear().apply();
        DiagReport selected = report;
        main.post(() -> {
            if (isFinishing() || isDestroyed()) return;
            showLaunchError(selected);
            if (awaitDeath) checkRecentLaunchCrash();
        });
    }

    // Top chrome & status banner
    private LinearLayout rootFrame;
    private TextView headerTitle;
    private UpdateDialog updates;
    private Dialog virtualConfigDialog;
    private TextView addButton;
    private TextView keyPillButton;
    private TextView bannerView;
    private Runnable bannerHideTask;

    // Pages
    private ScrollView spaceScroll;
    private LinearLayout spaceContent;
    private ScrollView locScroll;
    private LinearLayout locContent;

    // Location widgets
    private AmapInteractiveView amapView;
    private EditText poiSearchInput;
    private LinearLayout poiResultsBox;
    private Runnable pendingPoiSearch;
    private LinearLayout locAppRow;
    private IosSwitchView locSwitch;
    private LinearLayout presetRow;
    private LinearLayout advancedPanel;
    private TextView advancedChevron;
    private EditText latInput;
    private EditText lonInput;
    private EditText speedInput;
    private EditText bearingInput;
    private TextView formErrorView;
    private TextView applyLocBtn;
    private TextView clearLocBtn;

    // Floating bottom segmented pill
    private LinearLayout navPill;
    private TextView navSpaceBtn;
    private TextView navLocBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestContainerPermissions();
        // Never consume untrusted Intent extras (P5-REG-1).
        t = UiTokens.of(this);
        configureSystemBars();

        spaceApps = SpaceAppStore.loadAll(this);
        if (!spaceApps.isEmpty()) {
            selectedLocPkg = spaceApps.get(0).pkg;
        }

        updates = new UpdateDialog(this);
        buildUi();
        updates.restoreState(savedInstanceState);
        updates.checkOnLaunch();
        refreshLocationStatusesAsync();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        super.onSaveInstanceState(state);
        updates.saveState(state);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updates.onResume();
        resumed = true;
        checkRecentLaunchCrash();
    }

    @Override
    protected void onPause() {
        resumed = false;
        stopCrashWatch();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        updates.close();
        if (virtualConfigDialog != null) virtualConfigDialog.dismiss();
        stopCrashWatch();
        if (launchError != null) launchError.dismiss();
        super.onDestroy();
        if (bannerHideTask != null) main.removeCallbacks(bannerHideTask);
        if (pendingPoiSearch != null) main.removeCallbacks(pendingPoiSearch);
        io.shutdownNow();
        geoPool.shutdownNow();
    }

    private void configureSystemBars() {
        Window w = getWindow();
        w.setDecorFitsSystemWindows(false);
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        View decor = w.getDecorView();
        decor.post(() -> {
            WindowInsetsController ctrl = w.getInsetsController();
            if (ctrl != null) {
                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                ctrl.setSystemBarsAppearance(t.dark ? 0 : mask, mask);
            }
        });
    }

    private void buildUi() {
        FrameLayout outer = new FrameLayout(this);
        outer.setBackgroundColor(t.bgCanvas);

        rootFrame = new LinearLayout(this);
        rootFrame.setOrientation(LinearLayout.VERTICAL);
        outer.addView(rootFrame, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Top Bar: Apple large title + right action ('+' on Space, '高德 Key' pill on Location)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(UiTokens.dp(this, 24), UiTokens.dp(this, 16),
                UiTokens.dp(this, 20), UiTokens.dp(this, 10));

        headerTitle = new TextView(this);
        headerTitle.setText("空间");
        headerTitle.setTextSize(UiTokens.TYPE_LARGE_TITLE);
        headerTitle.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        headerTitle.setTextColor(t.inkPrimary);
        topBar.addView(headerTitle, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView updateButton = new TextView(this);
        updateButton.setText("更新");
        updateButton.setTextSize(UiTokens.TYPE_SUBHEAD);
        updateButton.setTextColor(t.accent);
        updateButton.setGravity(Gravity.CENTER);
        updateButton.setMinimumHeight(UiTokens.dp(this, UiTokens.MIN_TOUCH_DP));
        int pillInset = UiTokens.dp(this, UiTokens.SPACE_MD);
        updateButton.setPadding(pillInset, 0, pillInset, 0);
        updateButton.setBackground(t.rippleRounded(this, t.bgSurface, UiTokens.RADIUS_PILL));
        updateButton.setOnClickListener(v -> updates.show());
        LinearLayout.LayoutParams updateParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        updateParams.setMarginEnd(UiTokens.dp(this, UiTokens.SPACE_SM));
        TextView diagnostics = new TextView(this);
        diagnostics.setText("诊断");
        diagnostics.setTextSize(UiTokens.TYPE_SUBHEAD);
        diagnostics.setTextColor(t.inkSecondary);
        diagnostics.setGravity(Gravity.CENTER);
        diagnostics.setMinimumHeight(UiTokens.dp(this, UiTokens.MIN_TOUCH_DP));
        diagnostics.setMinimumWidth(UiTokens.dp(this, UiTokens.MIN_TOUCH_DP));
        diagnostics.setBackground(t.rippleRounded(this, t.bgSurface, UiTokens.RADIUS_PILL));
        diagnostics.setOnClickListener(v -> DiagHistoryDialog.show(this));
        topBar.addView(diagnostics, new LinearLayout.LayoutParams(updateParams));
        topBar.addView(updateButton, updateParams);

        FrameLayout rightSlot = new FrameLayout(this);

        addButton = new TextView(this);
        addButton.setText("+");
        addButton.setTextSize(24f);
        addButton.setTextColor(t.accent);
        addButton.setGravity(Gravity.CENTER);
        addButton.setContentDescription("添加应用");
        addButton.setBackground(t.rippleRounded(this, t.bgSurface, UiTokens.RADIUS_PILL));
        addButton.setElevation(UiTokens.dpF(this, 2));
        addButton.setOnClickListener(v -> openAppPicker());
        int btnSize = UiTokens.dp(this, UiTokens.MIN_TOUCH_DP);
        FrameLayout.LayoutParams alp = new FrameLayout.LayoutParams(btnSize, btnSize);
        alp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        rightSlot.addView(addButton, alp);

        keyPillButton = new TextView(this);
        keyPillButton.setTextSize(UiTokens.TYPE_CAPTION);
        keyPillButton.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        keyPillButton.setGravity(Gravity.CENTER);
        keyPillButton.setSingleLine(true);
        keyPillButton.setMinimumHeight(UiTokens.dp(this, 36));
        keyPillButton.setPadding(UiTokens.dp(this, 14), UiTokens.dp(this, 6),
                UiTokens.dp(this, 14), UiTokens.dp(this, 6));
        keyPillButton.setVisibility(View.GONE);
        keyPillButton.setOnClickListener(v -> AmapKeyDialog.show(this, () -> {
            updateKeyPillLabel();
            showBanner(AmapGeoClient.hasKey(this) ? "高德 Key 已验证并保存" : "已清除高德 Key", false);
        }));
        updateKeyPillLabel();
        FrameLayout.LayoutParams klp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        klp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        rightSlot.addView(keyPillButton, klp);

        topBar.addView(rightSlot);
        rootFrame.addView(topBar);

        // Subtle inline feedback banner
        bannerView = new TextView(this);
        bannerView.setTextSize(UiTokens.TYPE_SUBHEAD);
        bannerView.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 10),
                UiTokens.dp(this, 16), UiTokens.dp(this, 10));
        bannerView.setVisibility(View.GONE);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.leftMargin = UiTokens.dp(this, 20);
        blp.rightMargin = UiTokens.dp(this, 20);
        blp.bottomMargin = UiTokens.dp(this, 8);
        rootFrame.addView(bannerView, blp);

        // Content stack
        FrameLayout pageHost = new FrameLayout(this);
        rootFrame.addView(pageHost, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        // Page 1: App Space
        spaceScroll = new ScrollView(this);
        spaceScroll.setVerticalScrollBarEnabled(false);
        spaceScroll.setClipToPadding(false);
        spaceContent = new LinearLayout(this);
        spaceContent.setOrientation(LinearLayout.VERTICAL);
        spaceContent.setPadding(UiTokens.dp(this, 20), UiTokens.dp(this, 12),
                UiTokens.dp(this, 20), UiTokens.dp(this, 112));
        spaceScroll.addView(spaceContent, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        pageHost.addView(spaceScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Page 2: Location Studio with real interactive AMap
        locScroll = new ScrollView(this);
        locScroll.setVerticalScrollBarEnabled(false);
        locScroll.setClipToPadding(false);
        locScroll.setVisibility(View.GONE);
        locContent = new LinearLayout(this);
        locContent.setOrientation(LinearLayout.VERTICAL);
        locContent.setPadding(UiTokens.dp(this, 20), UiTokens.dp(this, 6),
                UiTokens.dp(this, 20), UiTokens.dp(this, 112));
        locScroll.addView(locContent, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        buildLocationPage();
        pageHost.addView(locScroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // Floating Bottom Segmented Pill Navigation
        navPill = new LinearLayout(this);
        navPill.setOrientation(LinearLayout.HORIZONTAL);
        navPill.setGravity(Gravity.CENTER_VERTICAL);
        navPill.setPadding(UiTokens.dp(this, 5), UiTokens.dp(this, 5),
                UiTokens.dp(this, 5), UiTokens.dp(this, 5));
        navPill.setBackground(t.roundedRectStroke(this, t.bgFloatingPill, t.hairline, 0.5f,
                UiTokens.RADIUS_PILL));
        navPill.setElevation(UiTokens.dpF(this, 8));

        navSpaceBtn = makeNavSegment("空间", TAB_SPACE);
        navLocBtn = makeNavSegment("定位", TAB_LOCATION);
        navPill.addView(navSpaceBtn);
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gap.leftMargin = UiTokens.dp(this, 4);
        navPill.addView(navLocBtn, gap);

        FrameLayout.LayoutParams nlp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        nlp.bottomMargin = UiTokens.dp(this, 24);
        outer.addView(navPill, nlp);

        outer.setOnApplyWindowInsetsListener((v, insets) -> {
            int top = insets.getInsets(WindowInsets.Type.statusBars()).top;
            int bottom = insets.getInsets(WindowInsets.Type.navigationBars()).bottom;
            rootFrame.setPadding(0, top, 0, 0);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) navPill.getLayoutParams();
            lp.bottomMargin = bottom + UiTokens.dp(this, 18);
            navPill.setLayoutParams(lp);
            spaceContent.setPadding(UiTokens.dp(this, 20), UiTokens.dp(this, 12),
                    UiTokens.dp(this, 20), bottom + UiTokens.dp(this, 104));
            locContent.setPadding(UiTokens.dp(this, 20), UiTokens.dp(this, 6),
                    UiTokens.dp(this, 20), bottom + UiTokens.dp(this, 104));
            return insets;
        });

        setContentView(outer);
        renderSpacePage();
        updateNavSelection(false);
    }

    private void updateKeyPillLabel() {
        if (keyPillButton == null) return;
        boolean has = AmapGeoClient.hasKey(this);
        keyPillButton.setText(has ? "● 高德 Key " + AmapGeoClient.maskedKeyTail(this) : "配置高德 Key");
        keyPillButton.setTextColor(has ? t.positive : t.accent);
        keyPillButton.setBackground(t.rippleRounded(this,
                has ? t.positiveSubtle : t.accentSubtle, UiTokens.RADIUS_PILL));
    }

    private TextView makeNavSegment(String title, int tabIndex) {
        TextView tv = new TextView(this);
        tv.setText(title);
        tv.setTextSize(UiTokens.TYPE_SUBHEAD);
        tv.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setMinWidth(UiTokens.dp(this, 88));
        tv.setMinimumHeight(UiTokens.dp(this, UiTokens.MIN_TOUCH_DP));
        tv.setPadding(UiTokens.dp(this, 22), UiTokens.dp(this, 10),
                UiTokens.dp(this, 22), UiTokens.dp(this, 10));
        tv.setOnClickListener(v -> switchTab(tabIndex));
        return tv;
    }

    private void switchTab(int target) {
        if (activeTab == target) return;
        activeTab = target;
        headerTitle.setText(target == TAB_SPACE ? "空间" : "定位");
        addButton.setVisibility(target == TAB_SPACE ? View.VISIBLE : View.GONE);
        keyPillButton.setVisibility(target == TAB_LOCATION ? View.VISIBLE : View.GONE);

        View showView = target == TAB_SPACE ? spaceScroll : locScroll;
        View hideView = target == TAB_SPACE ? locScroll : spaceScroll;
        hideView.setVisibility(View.GONE);
        showView.setAlpha(0f);
        showView.setTranslationY(UiTokens.dpF(this, 8));
        showView.setVisibility(View.VISIBLE);
        showView.animate()
                .alpha(1f)
                .translationY(0f)
                .setDuration(180)
                .setInterpolator(new DecelerateInterpolator())
                .start();

        if (target == TAB_LOCATION) {
            updateKeyPillLabel();
            renderLocationAppChips();
            syncSelectedLocationProfileAsync();
        }
        updateNavSelection(true);
    }

    private void updateNavSelection(boolean animate) {
        styleNavButton(navSpaceBtn, activeTab == TAB_SPACE);
        styleNavButton(navLocBtn, activeTab == TAB_LOCATION);
        if (animate) {
            TextView active = activeTab == TAB_SPACE ? navSpaceBtn : navLocBtn;
            active.setScaleX(0.95f);
            active.setScaleY(0.95f);
            active.animate().scaleX(1f).scaleY(1f).setDuration(160)
                    .setInterpolator(new DecelerateInterpolator()).start();
        }
    }

    private void styleNavButton(TextView tv, boolean selected) {
        if (selected) {
            tv.setTextColor(t.onAccent);
            tv.setBackground(t.roundedRect(this, t.accent, UiTokens.RADIUS_PILL));
        } else {
            tv.setTextColor(t.inkSecondary);
            tv.setBackground(null);
        }
    }

    // ------------------------------------------------------------ Space Page

    private void renderSpacePage() {
        spaceContent.removeAllViews();

        TextView configButton = new TextView(this);
        configButton.setText("虚拟化设置");
        configButton.setTextSize(UiTokens.TYPE_SUBHEAD);
        configButton.setTextColor(t.accent);
        configButton.setGravity(Gravity.CENTER);
        configButton.setMinimumHeight(UiTokens.dp(this, UiTokens.MIN_TOUCH_DP));
        int inset = UiTokens.dp(this, UiTokens.SPACE_LG);
        configButton.setPadding(inset, 0, inset, 0);
        configButton.setBackground(t.rippleRounded(this, t.bgSurface, UiTokens.RADIUS_PILL));
        configButton.setOnClickListener(v -> virtualConfigDialog = VirtualConfigDialog.show(this, io));
        LinearLayout.LayoutParams configParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        configParams.gravity = Gravity.END;
        configParams.bottomMargin = UiTokens.dp(this, UiTokens.SPACE_MD);
        spaceContent.addView(configButton, configParams);

        if (spaceApps.isEmpty()) {
            renderEmptySpace();
            return;
        }

        final int cols = 3;
        final int iconPx = UiTokens.dp(this, 64);
        int count = spaceApps.size();
        for (int i = 0; i < count; i += cols) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setWeightSum(cols);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rlp.bottomMargin = UiTokens.dp(this, 24);

            for (int c = 0; c < cols; c++) {
                int idx = i + c;
                if (idx < count) {
                    row.addView(buildAppTile(spaceApps.get(idx), iconPx),
                            new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                } else {
                    row.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1f));
                }
            }
            spaceContent.addView(row, rlp);
        }

        int locCount = 0;
        for (SpaceAppStore.SpaceApp a : spaceApps) {
            if (Boolean.TRUE.equals(locEnabledByPkg.get(a.pkg))) locCount++;
        }
        TextView foot = new TextView(this);
        String summary = count + " 个空间应用"
                + (locCount > 0 ? " · " + locCount + " 个已启用同源定位" : "")
                + " · 长按图标可管理";
        foot.setText(summary);
        foot.setTextSize(UiTokens.TYPE_CAPTION);
        foot.setTextColor(t.inkTertiary);
        foot.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        flp.topMargin = UiTokens.dp(this, 12);
        spaceContent.addView(foot, flp);
    }

    private void renderEmptySpace() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 48),
                UiTokens.dp(this, 16), UiTokens.dp(this, 32));

        TextView glyph = new TextView(this);
        glyph.setText("+");
        glyph.setTextSize(32f);
        glyph.setTextColor(t.inkTertiary);
        glyph.setGravity(Gravity.CENTER);
        glyph.setBackground(t.roundedRectStroke(this, t.bgSurface, t.hairline, 1f, 22));
        int gs = UiTokens.dp(this, 72);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(gs, gs);
        glp.bottomMargin = UiTokens.dp(this, 24);
        box.addView(glyph, glp);

        TextView headline = new TextView(this);
        headline.setText("还没有空间应用");
        headline.setTextSize(UiTokens.TYPE_TITLE);
        headline.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        headline.setTextColor(t.inkPrimary);
        headline.setGravity(Gravity.CENTER);
        box.addView(headline);

        TextView desc = new TextView(this);
        desc.setText("从本机已安装应用一键添加，或导入本地 APK 文件");
        desc.setTextSize(UiTokens.TYPE_SUBHEAD);
        desc.setTextColor(t.inkSecondary);
        desc.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = UiTokens.dp(this, 8);
        dlp.bottomMargin = UiTokens.dp(this, 28);
        box.addView(desc, dlp);

        TextView primaryCta = new TextView(this);
        primaryCta.setText("添加应用");
        primaryCta.setTextSize(UiTokens.TYPE_BODY);
        primaryCta.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        primaryCta.setTextColor(t.onAccent);
        primaryCta.setGravity(Gravity.CENTER);
        primaryCta.setMinWidth(UiTokens.dp(this, 168));
        primaryCta.setMinimumHeight(UiTokens.dp(this, 48));
        primaryCta.setPadding(UiTokens.dp(this, 28), UiTokens.dp(this, 12),
                UiTokens.dp(this, 28), UiTokens.dp(this, 12));
        primaryCta.setBackground(t.rippleRounded(this, t.accent, UiTokens.RADIUS_PILL));
        primaryCta.setOnClickListener(v -> openAppPicker());
        box.addView(primaryCta);

        TextView secondaryCta = new TextView(this);
        secondaryCta.setText("导入本地 APK");
        secondaryCta.setTextSize(UiTokens.TYPE_SUBHEAD);
        secondaryCta.setTextColor(t.accent);
        secondaryCta.setGravity(Gravity.CENTER);
        secondaryCta.setMinimumHeight(UiTokens.dp(this, UiTokens.MIN_TOUCH_DP));
        secondaryCta.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 10),
                UiTokens.dp(this, 16), UiTokens.dp(this, 10));
        secondaryCta.setOnClickListener(v -> openLocalApkPicker());
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = UiTokens.dp(this, 10);
        box.addView(secondaryCta, slp);

        spaceContent.addView(box);
    }

    private View buildAppTile(SpaceAppStore.SpaceApp app, int iconPx) {
        LinearLayout tile = new LinearLayout(this);
        tile.setOrientation(LinearLayout.VERTICAL);
        tile.setGravity(Gravity.CENTER_HORIZONTAL);
        tile.setPadding(UiTokens.dp(this, 6), UiTokens.dp(this, 4),
                UiTokens.dp(this, 6), UiTokens.dp(this, 4));

        FrameLayout iconWrap = new FrameLayout(this);
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(SpaceAppStore.loadSquircleIcon(this, app.pkg, app.apkPath, iconPx));
        icon.setElevation(UiTokens.dpF(this, 3));
        iconWrap.addView(icon, new FrameLayout.LayoutParams(iconPx, iconPx));

        boolean locOn = Boolean.TRUE.equals(locEnabledByPkg.get(app.pkg));
        if (locOn) {
            View dot = new View(this);
            dot.setBackground(t.roundedRectStroke(this, t.positive, t.bgCanvas, 2f, UiTokens.RADIUS_PILL));
            int ds = UiTokens.dp(this, 14);
            FrameLayout.LayoutParams dlp = new FrameLayout.LayoutParams(ds, ds);
            dlp.gravity = Gravity.TOP | Gravity.END;
            iconWrap.addView(dot, dlp);
        }

        LinearLayout.LayoutParams iwlp = new LinearLayout.LayoutParams(iconPx, iconPx);
        iwlp.bottomMargin = UiTokens.dp(this, 8);
        tile.addView(iconWrap, iwlp);

        TextView label = new TextView(this);
        label.setText(app.label);
        label.setTextSize(UiTokens.TYPE_SUBHEAD);
        label.setTextColor(t.inkPrimary);
        label.setSingleLine(true);
        label.setEllipsize(TextUtils.TruncateAt.END);
        label.setGravity(Gravity.CENTER);
        tile.addView(label, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        tile.setOnTouchListener((v, ev) -> {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) {
                v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(110).start();
            } else if (ev.getAction() == MotionEvent.ACTION_UP
                    || ev.getAction() == MotionEvent.ACTION_CANCEL) {
                v.animate().scaleX(1f).scaleY(1f).setDuration(140)
                        .setInterpolator(new DecelerateInterpolator()).start();
            }
            return false;
        });

        tile.setOnClickListener(v -> launchSpaceApp(app));
        tile.setOnLongClickListener(v -> {
            AppActionDialog.show(this, app, Boolean.TRUE.equals(locEnabledByPkg.get(app.pkg)),
                    new AppActionDialog.Callback() {
                        @Override
                        public void onLaunch(SpaceAppStore.SpaceApp a) {
                            launchSpaceApp(a);
                        }

                        @Override
                        public void onConfigureLocation(SpaceAppStore.SpaceApp a) {
                            selectedLocPkg = a.pkg;
                            switchTab(TAB_LOCATION);
                        }

                        @Override
                        public void onRemove(SpaceAppStore.SpaceApp a) {
                            SpaceAppStore.remove(LauncherActivity.this, a.pkg);
                            spaceApps = SpaceAppStore.loadAll(LauncherActivity.this);
                            if (a.pkg.equals(selectedLocPkg)) {
                                selectedLocPkg = spaceApps.isEmpty() ? null : spaceApps.get(0).pkg;
                            }
                            renderSpacePage();
                            showBanner("已移除 " + a.label, false);
                        }
                    });
            return true;
        });

        return tile;
    }

    // ------------------------------------------------------------ Location Page (AMap)

    private void buildLocationPage() {
        locContent.removeAllViews();

        // 1) Interactive AMap tile map (our ONE signature visual anchor)
        amapView = new AmapInteractiveView(this);
        amapView.setCenterImmediate(currentGcjLat, currentGcjLon);
        amapView.setStatus(false, activePlaceTitle);
        amapView.setOnCenterChangedListener(new AmapInteractiveView.OnCenterChangedListener() {
            @Override
            public void onCenterMoving(double gcjLat, double gcjLon) {
                currentGcjLat = gcjLat;
                currentGcjLon = gcjLon;
                syncWgsInputsFromGcj();
            }

            @Override
            public void onCenterSettled(double gcjLat, double gcjLon) {
                currentGcjLat = gcjLat;
                currentGcjLon = gcjLon;
                activePresetIndex = -1;
                activePlaceTitle = "地图选点";
                renderPresetPills();
                syncWgsInputsFromGcj();
                amapView.setStatus(locSwitch.isChecked(), activePlaceTitle);
                reverseGeocodeAsync(gcjLat, gcjLon);
            }
        });
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.bottomMargin = UiTokens.dp(this, 12);
        locContent.addView(amapView, mlp);

        // 2) Clean Apple POI Search bar (400ms debounced AMap text search)
        poiSearchInput = new EditText(this);
        poiSearchInput.setHint("搜索高德地点，如 天安门、国贸");
        poiSearchInput.setHintTextColor(t.inkTertiary);
        poiSearchInput.setTextColor(t.inkPrimary);
        poiSearchInput.setTextSize(UiTokens.TYPE_BODY);
        poiSearchInput.setSingleLine(true);
        poiSearchInput.setBackground(t.roundedRectStroke(this, t.bgSurface, t.hairline, 0.5f,
                UiTokens.RADIUS_MD));
        poiSearchInput.setPadding(UiTokens.dp(this, 14), UiTokens.dp(this, 12),
                UiTokens.dp(this, 14), UiTokens.dp(this, 12));
        LinearLayout.LayoutParams pslp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pslp.bottomMargin = UiTokens.dp(this, 10);
        locContent.addView(poiSearchInput, pslp);

        poiResultsBox = new LinearLayout(this);
        poiResultsBox.setOrientation(LinearLayout.VERTICAL);
        poiResultsBox.setBackground(t.roundedRectStroke(this, t.bgSurface, t.hairline, 0.5f,
                UiTokens.RADIUS_MD));
        poiResultsBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams prlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        prlp.bottomMargin = UiTokens.dp(this, 14);
        locContent.addView(poiResultsBox, prlp);

        poiSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                schedulePoiSearch(s != null ? s.toString().trim() : "");
            }
        });

        // 3) Target app selector row
        locContent.addView(makeSectionLabel("目标应用"));
        HorizontalScrollView appHScroll = new HorizontalScrollView(this);
        appHScroll.setHorizontalScrollBarEnabled(false);
        locAppRow = new LinearLayout(this);
        locAppRow.setOrientation(LinearLayout.HORIZONTAL);
        appHScroll.addView(locAppRow);
        LinearLayout.LayoutParams ahlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ahlp.bottomMargin = UiTokens.dp(this, 14);
        locContent.addView(appHScroll, ahlp);

        // 4) Single Apple Inset Grouped Settings Panel
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackground(t.roundedRectStroke(this, t.bgSurface, t.hairline, 0.5f,
                UiTokens.RADIUS_LG));

        // Row 1: Enable switch
        LinearLayout swRow = new LinearLayout(this);
        swRow.setOrientation(LinearLayout.HORIZONTAL);
        swRow.setGravity(Gravity.CENTER_VERTICAL);
        swRow.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 8),
                UiTokens.dp(this, 14), UiTokens.dp(this, 8));
        swRow.setMinimumHeight(UiTokens.dp(this, 56));
        LinearLayout swText = new LinearLayout(this);
        swText.setOrientation(LinearLayout.VERTICAL);
        TextView swTitle = new TextView(this);
        swTitle.setText("启用同源虚拟定位");
        swTitle.setTextSize(UiTokens.TYPE_BODY);
        swTitle.setTextColor(t.inkPrimary);
        swText.addView(swTitle);
        TextView swSub = new TextView(this);
        swSub.setText("地图选点自动换算 GCJ-02 → WGS-84 写入引擎");
        swSub.setTextSize(UiTokens.TYPE_CAPTION);
        swSub.setTextColor(t.inkSecondary);
        swText.addView(swSub);
        swRow.addView(swText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        locSwitch = new IosSwitchView(this);
        locSwitch.setOnCheckedChangeListener(checked ->
                amapView.setStatus(checked, activePlaceTitle));
        swRow.addView(locSwitch);
        group.addView(swRow);
        group.addView(makeInsetDivider());

        // Row 2: Quick location presets
        LinearLayout presetWrap = new LinearLayout(this);
        presetWrap.setOrientation(LinearLayout.VERTICAL);
        presetWrap.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 12),
                UiTokens.dp(this, 16), UiTokens.dp(this, 14));
        TextView pLabel = new TextView(this);
        pLabel.setText("常用地点");
        pLabel.setTextSize(UiTokens.TYPE_CAPTION);
        pLabel.setTextColor(t.inkSecondary);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.bottomMargin = UiTokens.dp(this, 10);
        presetWrap.addView(pLabel, plp);

        HorizontalScrollView presetScroll = new HorizontalScrollView(this);
        presetScroll.setHorizontalScrollBarEnabled(false);
        presetRow = new LinearLayout(this);
        presetRow.setOrientation(LinearLayout.HORIZONTAL);
        presetScroll.addView(presetRow);
        presetWrap.addView(presetScroll);
        group.addView(presetWrap);
        group.addView(makeInsetDivider());

        // Row 3: Collapsible "坐标与运动参数" disclosure row (collapsed by default)
        LinearLayout advHeader = new LinearLayout(this);
        advHeader.setOrientation(LinearLayout.HORIZONTAL);
        advHeader.setGravity(Gravity.CENTER_VERTICAL);
        advHeader.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 12),
                UiTokens.dp(this, 16), UiTokens.dp(this, 12));
        advHeader.setMinimumHeight(UiTokens.dp(this, 48));
        TextView advLabel = new TextView(this);
        advLabel.setText("坐标与运动参数（WGS-84）");
        advLabel.setTextSize(UiTokens.TYPE_SUBHEAD);
        advLabel.setTextColor(t.inkSecondary);
        advHeader.addView(advLabel, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        advancedChevron = new TextView(this);
        advancedChevron.setText("展开 ›");
        advancedChevron.setTextSize(UiTokens.TYPE_CAPTION);
        advancedChevron.setTextColor(t.accent);
        advHeader.addView(advancedChevron);
        advHeader.setOnClickListener(v -> toggleAdvancedPanel());
        group.addView(advHeader);

        advancedPanel = new LinearLayout(this);
        advancedPanel.setOrientation(LinearLayout.VERTICAL);
        advancedPanel.setVisibility(View.GONE);
        advancedPanel.addView(makeInsetDivider());

        double[] initWgs = AmapGeoClient.gcj02ToWgs84(currentGcjLat, currentGcjLon);
        LinearLayout coordRow = new LinearLayout(this);
        coordRow.setOrientation(LinearLayout.HORIZONTAL);
        coordRow.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 12),
                UiTokens.dp(this, 16), UiTokens.dp(this, 10));
        latInput = makeNumberField("纬度", String.format(Locale.US, "%.6f", initWgs[0]));
        lonInput = makeNumberField("经度", String.format(Locale.US, "%.6f", initWgs[1]));
        coordRow.addView(wrapField("WGS-84 纬度", latInput),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        coordRow.addView(new View(this), new LinearLayout.LayoutParams(UiTokens.dp(this, 12), 1));
        coordRow.addView(wrapField("WGS-84 经度", lonInput),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        advancedPanel.addView(coordRow);

        LinearLayout motionRow = new LinearLayout(this);
        motionRow.setOrientation(LinearLayout.HORIZONTAL);
        motionRow.setPadding(UiTokens.dp(this, 16), UiTokens.dp(this, 4),
                UiTokens.dp(this, 16), UiTokens.dp(this, 14));
        speedInput = makeNumberField("0.0 ~ 1000", "0.0");
        bearingInput = makeNumberField("0 ~ 360", "42.0");
        motionRow.addView(wrapField("移动速度 (m/s)", speedInput),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        motionRow.addView(new View(this), new LinearLayout.LayoutParams(UiTokens.dp(this, 12), 1));
        motionRow.addView(wrapField("航向 (°)", bearingInput),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        advancedPanel.addView(motionRow);
        group.addView(advancedPanel);

        locContent.addView(group);

        // Inline form error
        formErrorView = new TextView(this);
        formErrorView.setTextSize(UiTokens.TYPE_CAPTION);
        formErrorView.setTextColor(t.destructive);
        formErrorView.setVisibility(View.GONE);
        LinearLayout.LayoutParams elp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        elp.topMargin = UiTokens.dp(this, 8);
        elp.leftMargin = UiTokens.dp(this, 4);
        locContent.addView(formErrorView, elp);

        // Primary CTA
        applyLocBtn = new TextView(this);
        applyLocBtn.setText("应用定位配置");
        applyLocBtn.setTextSize(UiTokens.TYPE_BODY);
        applyLocBtn.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));
        applyLocBtn.setTextColor(t.onAccent);
        applyLocBtn.setGravity(Gravity.CENTER);
        applyLocBtn.setMinimumHeight(UiTokens.dp(this, 50));
        applyLocBtn.setBackground(t.rippleRounded(this, t.accent, UiTokens.RADIUS_MD));
        applyLocBtn.setOnClickListener(v -> applyLocationConfig());
        LinearLayout.LayoutParams aplp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, UiTokens.dp(this, 50));
        aplp.topMargin = UiTokens.dp(this, 16);
        locContent.addView(applyLocBtn, aplp);

        // Quiet destructive secondary button (only when active)
        clearLocBtn = new TextView(this);
        clearLocBtn.setText("恢复真实定位");
        clearLocBtn.setTextSize(UiTokens.TYPE_SUBHEAD);
        clearLocBtn.setTextColor(t.destructive);
        clearLocBtn.setGravity(Gravity.CENTER);
        clearLocBtn.setMinimumHeight(UiTokens.dp(this, UiTokens.MIN_TOUCH_DP));
        clearLocBtn.setVisibility(View.GONE);
        clearLocBtn.setOnClickListener(v -> clearLocationConfig());
        LinearLayout.LayoutParams clrp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clrp.topMargin = UiTokens.dp(this, 10);
        locContent.addView(clearLocBtn, clrp);

        // Manual WGS input syncs map pin
        TextWatcher coordWatcher = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(Editable s) {
                if (updatingInputs) return;
                Double wLat = parseDoubleStrict(latInput.getText());
                Double wLon = parseDoubleStrict(lonInput.getText());
                if (wLat != null && wLon != null && Math.abs(wLat) <= 85 && Math.abs(wLon) <= 180) {
                    double[] gcj = AmapGeoClient.wgs84ToGcj02(wLat, wLon);
                    currentGcjLat = gcj[0];
                    currentGcjLon = gcj[1];
                    amapView.setCenterImmediate(currentGcjLat, currentGcjLon);
                }
            }
        };
        latInput.addTextChangedListener(coordWatcher);
        lonInput.addTextChangedListener(coordWatcher);

        renderPresetPills();
        renderLocationAppChips();
    }

    private void toggleAdvancedPanel() {
        advancedExpanded = !advancedExpanded;
        advancedPanel.setVisibility(advancedExpanded ? View.VISIBLE : View.GONE);
        advancedChevron.setText(advancedExpanded ? "收起 ⌄" : "展开 ›");
    }

    private void syncWgsInputsFromGcj() {
        if (latInput == null || lonInput == null) return;
        double[] wgs = AmapGeoClient.gcj02ToWgs84(currentGcjLat, currentGcjLon);
        updatingInputs = true;
        latInput.setText(String.format(Locale.US, "%.6f", wgs[0]));
        lonInput.setText(String.format(Locale.US, "%.6f", wgs[1]));
        updatingInputs = false;
    }

    private void schedulePoiSearch(String q) {
        if (pendingPoiSearch != null) main.removeCallbacks(pendingPoiSearch);
        if (q.length() < 2) {
            poiResultsBox.setVisibility(View.GONE);
            poiResultsBox.removeAllViews();
            return;
        }
        pendingPoiSearch = () -> runPoiSearch(q);
        main.postDelayed(pendingPoiSearch, 400);
    }

    private void runPoiSearch(String query) {
        if (!AmapGeoClient.hasKey(this)) {
            renderPoiHint("搜索高德地点需先配置高德 Web 服务 Key（点此处配置）", true);
            return;
        }
        renderPoiHint("正在搜索“" + query + "”…", false);
        geoPool.execute(() -> {
            try {
                List<AmapGeoClient.PoiItem> items = AmapGeoClient.searchPoi(this, query, 6);
                main.post(() -> renderPoiResults(query, items));
            } catch (Throwable err) {
                String msg = err.getMessage() != null ? err.getMessage() : "搜索失败";
                main.post(() -> renderPoiHint(msg, false));
            }
        });
    }

    private void renderPoiHint(String msg, boolean tapToConfigKey) {
        poiResultsBox.removeAllViews();
        TextView tv = new TextView(this);
        tv.setText(msg);
        tv.setTextSize(UiTokens.TYPE_SUBHEAD);
        tv.setTextColor(tapToConfigKey ? t.accent : t.inkSecondary);
        tv.setPadding(UiTokens.dp(this, 14), UiTokens.dp(this, 12),
                UiTokens.dp(this, 14), UiTokens.dp(this, 12));
        if (tapToConfigKey) {
            tv.setOnClickListener(v -> AmapKeyDialog.show(this, () -> {
                updateKeyPillLabel();
                String q = poiSearchInput.getText() != null
                        ? poiSearchInput.getText().toString().trim() : "";
                if (q.length() >= 2) runPoiSearch(q);
            }));
        }
        poiResultsBox.addView(tv);
        poiResultsBox.setVisibility(View.VISIBLE);
    }

    private void renderPoiResults(String query, List<AmapGeoClient.PoiItem> items) {
        poiResultsBox.removeAllViews();
        if (items.isEmpty()) {
            renderPoiHint("未找到“" + query + "”，可尝试换关键词或直接拖动地图选点", false);
            return;
        }
        for (int i = 0; i < items.size(); i++) {
            AmapGeoClient.PoiItem p = items.get(i);
            if (i > 0) poiResultsBox.addView(makeInsetDivider());
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(UiTokens.dp(this, 14), UiTokens.dp(this, 10),
                    UiTokens.dp(this, 14), UiTokens.dp(this, 10));
            row.setMinimumHeight(UiTokens.dp(this, 54));
            row.setBackground(t.rippleRounded(this, Color.TRANSPARENT, UiTokens.RADIUS_SM));

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            name.setText(p.name);
            name.setTextSize(UiTokens.TYPE_BODY);
            name.setTextColor(t.inkPrimary);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(name);

            if (!p.address.isEmpty()) {
                TextView addr = new TextView(this);
                addr.setText(p.address);
                addr.setTextSize(UiTokens.TYPE_CAPTION);
                addr.setTextColor(t.inkSecondary);
                addr.setSingleLine(true);
                addr.setEllipsize(TextUtils.TruncateAt.END);
                col.addView(addr);
            }
            row.addView(col, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView badge = new TextView(this);
            badge.setText(p.kind);
            badge.setTextSize(UiTokens.TYPE_CAPTION);
            badge.setTextColor(t.inkSecondary);
            badge.setBackground(t.roundedRect(this, t.bgSurfaceSecondary, UiTokens.RADIUS_PILL));
            badge.setPadding(UiTokens.dp(this, 8), UiTokens.dp(this, 3),
                    UiTokens.dp(this, 8), UiTokens.dp(this, 3));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            blp.leftMargin = UiTokens.dp(this, 8);
            row.addView(badge, blp);

            row.setOnClickListener(v -> {
                currentGcjLat = p.gcjLat;
                currentGcjLon = p.gcjLon;
                activePlaceTitle = p.name;
                activePresetIndex = -1;
                renderPresetPills();
                syncWgsInputsFromGcj();
                locSwitch.setChecked(true, false);
                amapView.setStatus(true, p.name);
                amapView.flyTo(p.gcjLat, p.gcjLon, 16f);
                poiResultsBox.setVisibility(View.GONE);
                poiSearchInput.clearFocus();
            });
            poiResultsBox.addView(row);
        }
        poiResultsBox.setVisibility(View.VISIBLE);
    }

    private void reverseGeocodeAsync(double gcjLat, double gcjLon) {
        if (!AmapGeoClient.hasKey(this)) return;
        geoPool.execute(() -> {
            try {
                String label = AmapGeoClient.reverseGeocode(this, gcjLat, gcjLon);
                if (label != null && !label.isEmpty()) {
                    main.post(() -> {
                        if (Math.abs(currentGcjLat - gcjLat) < 0.0005
                                && Math.abs(currentGcjLon - gcjLon) < 0.0005) {
                            activePlaceTitle = label;
                            amapView.setStatus(locSwitch.isChecked(), label);
                        }
                    });
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private TextView makeSectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(UiTokens.TYPE_CAPTION);
        tv.setTextColor(t.inkSecondary);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = UiTokens.dp(this, 4);
        lp.bottomMargin = UiTokens.dp(this, 8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private View makeInsetDivider() {
        View d = new View(this);
        d.setBackgroundColor(t.hairline);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, UiTokens.dp(this, 0.5f)));
        lp.leftMargin = UiTokens.dp(this, 16);
        d.setLayoutParams(lp);
        return d;
    }

    private EditText makeNumberField(String hint, String initial) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setText(initial);
        et.setHintTextColor(t.inkTertiary);
        et.setTextColor(t.inkPrimary);
        et.setTextSize(UiTokens.TYPE_SUBHEAD);
        et.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL));
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_NUMBER
                | InputType.TYPE_NUMBER_FLAG_DECIMAL
                | InputType.TYPE_NUMBER_FLAG_SIGNED);
        et.setBackground(t.roundedRect(this, t.bgSurfaceSecondary, UiTokens.RADIUS_SM));
        et.setPadding(UiTokens.dp(this, 12), UiTokens.dp(this, 10),
                UiTokens.dp(this, 12), UiTokens.dp(this, 10));
        return et;
    }

    private LinearLayout wrapField(String label, EditText input) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextSize(UiTokens.TYPE_CAPTION);
        tv.setTextColor(t.inkSecondary);
        LinearLayout.LayoutParams lpl = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lpl.bottomMargin = UiTokens.dp(this, 6);
        col.addView(tv, lpl);
        col.addView(input, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return col;
    }

    private void renderPresetPills() {
        if (presetRow == null) return;
        presetRow.removeAllViews();
        for (int i = 0; i < PRESETS.length; i++) {
            final int idx = i;
            Preset p = PRESETS[i];
            boolean selected = idx == activePresetIndex;
            TextView pill = new TextView(this);
            pill.setText(p.name);
            pill.setTextSize(UiTokens.TYPE_SUBHEAD);
            pill.setSingleLine(true);
            pill.setGravity(Gravity.CENTER);
            pill.setMinimumHeight(UiTokens.dp(this, 36));
            pill.setPadding(UiTokens.dp(this, 14), UiTokens.dp(this, 7),
                    UiTokens.dp(this, 14), UiTokens.dp(this, 7));
            pill.setTextColor(selected ? t.accent : t.inkPrimary);
            pill.setBackground(t.rippleRounded(this,
                    selected ? t.accentSubtle : t.bgSurfaceSecondary, UiTokens.RADIUS_PILL));
            pill.setOnClickListener(v -> {
                activePresetIndex = idx;
                activePlaceTitle = p.name;
                currentGcjLat = p.gcjLat;
                currentGcjLon = p.gcjLon;
                syncWgsInputsFromGcj();
                locSwitch.setChecked(true, false);
                renderPresetPills();
                amapView.setStatus(true, p.name);
                amapView.flyTo(p.gcjLat, p.gcjLon, 15.5f);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) lp.leftMargin = UiTokens.dp(this, 8);
            presetRow.addView(pill, lp);
        }
    }

    private void renderLocationAppChips() {
        if (locAppRow == null) return;
        locAppRow.removeAllViews();
        if (spaceApps.isEmpty()) {
            TextView hint = new TextView(this);
            hint.setText("请先在「空间」中添加至少一个应用");
            hint.setTextSize(UiTokens.TYPE_SUBHEAD);
            hint.setTextColor(t.inkSecondary);
            hint.setPadding(UiTokens.dp(this, 4), UiTokens.dp(this, 6), 0, UiTokens.dp(this, 6));
            locAppRow.addView(hint);
            return;
        }
        if (selectedLocPkg == null) {
            selectedLocPkg = spaceApps.get(0).pkg;
        }
        int iconPx = UiTokens.dp(this, 22);
        for (int i = 0; i < spaceApps.size(); i++) {
            SpaceAppStore.SpaceApp a = spaceApps.get(i);
            boolean selected = a.pkg.equals(selectedLocPkg);
            LinearLayout chip = new LinearLayout(this);
            chip.setOrientation(LinearLayout.HORIZONTAL);
            chip.setGravity(Gravity.CENTER_VERTICAL);
            chip.setMinimumHeight(UiTokens.dp(this, 40));
            chip.setPadding(UiTokens.dp(this, 10), UiTokens.dp(this, 6),
                    UiTokens.dp(this, 14), UiTokens.dp(this, 6));
            chip.setBackground(selected
                    ? t.roundedRectStroke(this, t.accentSubtle, t.accent, 1f, UiTokens.RADIUS_PILL)
                    : t.roundedRectStroke(this, t.bgSurface, t.hairline, 0.5f, UiTokens.RADIUS_PILL));

            ImageView iv = new ImageView(this);
            iv.setImageDrawable(SpaceAppStore.loadSquircleIcon(this, a.pkg, a.apkPath, iconPx));
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(iconPx, iconPx);
            ilp.rightMargin = UiTokens.dp(this, 8);
            chip.addView(iv, ilp);

            TextView tv = new TextView(this);
            tv.setText(a.label);
            tv.setTextSize(UiTokens.TYPE_SUBHEAD);
            tv.setSingleLine(true);
            tv.setTextColor(selected ? t.accent : t.inkPrimary);
            chip.addView(tv);

            chip.setOnClickListener(v -> {
                selectedLocPkg = a.pkg;
                renderLocationAppChips();
                syncSelectedLocationProfileAsync();
            });

            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) clp.leftMargin = UiTokens.dp(this, 8);
            locAppRow.addView(chip, clp);
        }
    }

    private void updateClearButtonVisibility() {
        if (clearLocBtn == null) return;
        boolean show = selectedLocPkg != null
                && Boolean.TRUE.equals(locEnabledByPkg.get(selectedLocPkg));
        clearLocBtn.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // ------------------------------------------------------------ Container Actions

    private void openAppPicker() {
        Set<String> existing = new HashSet<>();
        for (SpaceAppStore.SpaceApp a : spaceApps) existing.add(a.pkg);
        AppPickerDialog.show(this, existing, new AppPickerDialog.Callback() {
            @Override
            public void onPickInstalled(SpaceAppStore.InstalledCandidate c) {
                SpaceAppStore.SpaceApp app = new SpaceAppStore.SpaceApp(
                        c.pkg, c.label, c.apkPath, c.splitPaths, true, System.currentTimeMillis());
                SpaceAppStore.addOrReplace(LauncherActivity.this, app);
                spaceApps = SpaceAppStore.loadAll(LauncherActivity.this);
                if (selectedLocPkg == null) selectedLocPkg = app.pkg;
                renderSpacePage();
                showBanner("已添加 " + c.label, false);
            }

            @Override
            public void onPickLocalApk() {
                openLocalApkPicker();
            }
        });
    }

    private void openLocalApkPicker() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/vnd.android.package-archive");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/vnd.android.package-archive",
                "application/octet-stream"
        });
        try {
            startActivityForResult(i, REQ_IMPORT_APK);
        } catch (Throwable t) {
            showBanner("无法打开系统文件选择器", true);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_IMPORT_APK && resultCode == RESULT_OK
                && data != null && data.getData() != null) {
            Uri uri = data.getData();
            showBanner("正在导入 APK…", false);
            io.execute(() -> {
                try {
                    SpaceAppStore.SpaceApp app = SpaceAppStore.importFromUri(LauncherActivity.this, uri);
                    SpaceAppStore.addOrReplace(LauncherActivity.this, app);
                    main.post(() -> {
                        spaceApps = SpaceAppStore.loadAll(LauncherActivity.this);
                        if (selectedLocPkg == null) selectedLocPkg = app.pkg;
                        renderSpacePage();
                        showBanner("已导入 " + app.label, false);
                    });
                } catch (Throwable err) {
                    String msg = err.getMessage() != null ? err.getMessage() : "导入失败";
                    main.post(() -> showBanner(msg, true));
                }
            });
        }
    }

    private void launchSpaceApp(SpaceAppStore.SpaceApp rawApp) {
        if (launchingPkg != null) {
            showBanner("正在启动应用，请稍候…", false);
            return;
        }
        launchingPkg = rawApp.pkg;
        stopCrashWatch();
        launchWatch().edit().clear().apply();
        showBanner("正在准备并启动 " + rawApp.label + "…", false);
        io.execute(() -> {
            DiagStage stage = DiagStage.STAGING;
            SpaceStagingHelper.PinnedSnapshot baseSnap = null;
            java.util.List<SpaceStagingHelper.PinnedSnapshot> splitSnaps = new java.util.ArrayList<>();
            try {
                SpaceAppStore.SpaceApp app = SpaceAppStore.resolveFreshPaths(this, rawApp);
                baseSnap = SpaceStagingHelper.pinApk(this, app.apkPath);

                Bundle loadIn = new Bundle();
                loadIn.putString("pkg", app.pkg);
                loadIn.putString("apk", baseSnap.path);
                loadIn.putParcelable("apk_pfd", baseSnap.pfd);
                loadIn.putString("expect_apk_digest", baseSnap.sha256);
                loadIn.putLong("expect_apk_dev", baseSnap.dev);
                loadIn.putLong("expect_apk_ino", baseSnap.ino);
                loadIn.putLong("expect_apk_size", baseSnap.size);

                if (app.splitPaths != null && app.splitPaths.length > 0) {
                    for (String sp : app.splitPaths) {
                        if (sp != null && !sp.isEmpty()) {
                            splitSnaps.add(SpaceStagingHelper.pinApk(this, sp));
                        }
                    }
                    int sc = splitSnaps.size();
                    if (sc > 0) {
                        String[] paths = new String[sc];
                        android.os.Parcelable[] pfds = new android.os.Parcelable[sc];
                        for (int i = 0; i < sc; i++) {
                            paths[i] = splitSnaps.get(i).path;
                            pfds[i] = splitSnaps.get(i).pfd;
                        }
                        loadIn.putStringArray("splits", paths);
                        loadIn.putParcelableArray("split_pfds", pfds);
                        if (sc == 1) {
                            SpaceStagingHelper.PinnedSnapshot s0 = splitSnaps.get(0);
                            loadIn.putString("expect_split_digest", s0.sha256);
                            loadIn.putLong("expect_split_dev", s0.dev);
                            loadIn.putLong("expect_split_ino", s0.ino);
                            loadIn.putLong("expect_split_size", s0.size);
                        } else {
                            String[] d = new String[sc];
                            long[] dev = new long[sc];
                            long[] ino = new long[sc];
                            long[] size = new long[sc];
                            for (int i = 0; i < sc; i++) {
                                SpaceStagingHelper.PinnedSnapshot s = splitSnaps.get(i);
                                d[i] = s.sha256;
                                dev[i] = s.dev;
                                ino[i] = s.ino;
                                size[i] = s.size;
                            }
                            loadIn.putStringArray("expect_split_digests", d);
                            loadIn.putLongArray("expect_split_devs", dev);
                            loadIn.putLongArray("expect_split_inos", ino);
                            loadIn.putLongArray("expect_split_sizes", size);
                        }
                    }
                }

                stage = DiagStage.REGISTRY_ALLOC;
                Bundle loadOut = HostControl.call(this, RegistryProvider.M_LOAD_GUEST_IN_SLOT, loadIn);
                if (loadOut == null || !loadOut.getBoolean("ok")) {
                    launchFailed(stage, app.pkg, loadOut, null);
                    return;
                }
                stage = DiagStage.ACTIVITY_LAUNCH;
                int slot = loadOut.getInt("slot", -1);
                int gen = loadOut.getInt("generation", -1);
                launchWatch().edit().putLong("start", System.currentTimeMillis()).putString("pkg", app.pkg)
                        .putInt("slot", slot).putInt("generation", gen).apply();
                Bundle launchIn = new Bundle();
                launchIn.putInt("slot", slot);
                launchIn.putInt("generation", gen);
                launchIn.putString("pkg", app.pkg);
                Bundle launchOut = HostControl.call(this, RegistryProvider.M_LAUNCH_GUEST_IN_SLOT, launchIn);
                if (launchOut == null || !launchOut.getBoolean("ok")) {
                    launchFailed(stage, app.pkg, launchOut, null);
                } else {
                    main.post(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        showBanner("已启动 " + app.label, false);
                        checkRecentLaunchCrash();
                    });
                }
            } catch (Throwable err) {
                launchFailed(stage, rawApp.pkg, null, err);
            } finally {
                if (baseSnap != null) baseSnap.close();
                for (SpaceStagingHelper.PinnedSnapshot s : splitSnaps) s.close();
                launchingPkg = null;
            }
        });
    }

    private void applyLocationConfig() {
        if (selectedLocPkg == null || selectedLocPkg.isEmpty()) {
            showFormError("请先在「空间」中添加一个应用，再配置定位");
            return;
        }
        Double wgsLat = parseDoubleStrict(latInput.getText());
        Double wgsLon = parseDoubleStrict(lonInput.getText());
        Double speed = parseDoubleStrict(speedInput.getText());
        Double bearing = parseDoubleStrict(bearingInput.getText());
        if (wgsLat == null || wgsLat < -90.0 || wgsLat > 90.0) {
            showFormError("纬度需在 -90 到 90 之间");
            return;
        }
        if (wgsLon == null || wgsLon < -180.0 || wgsLon > 180.0) {
            showFormError("经度需在 -180 到 180 之间");
            return;
        }
        if (speed == null || speed < 0.0 || speed > 1000.0) {
            showFormError("速度需在 0 到 1000 m/s 之间");
            return;
        }
        if (bearing == null || bearing < 0.0 || bearing > 360.0) {
            showFormError("航向需在 0 到 360° 之间");
            return;
        }
        formErrorView.setVisibility(View.GONE);

        final String pkg = selectedLocPkg;
        final boolean enabled = locSwitch.isChecked();
        final boolean china = !AmapGeoClient.outOfChina(wgsLon, wgsLat);
        final int mcc = china ? 460 : 310;
        final int mnc = china ? 0 : 410;

        applyLocBtn.setEnabled(false);
        applyLocBtn.setAlpha(0.6f);
        io.execute(() -> {
            try {
                long nowElapsed = SystemClock.elapsedRealtimeNanos();
                long nowWall = System.currentTimeMillis();
                VirtualLocationProfile profile = VirtualLocationProfile.mountainViewPreset(pkg)
                        .enabled(enabled)
                        .baseLat(wgsLat)
                        .baseLon(wgsLon)
                        .speedMps(speed.floatValue())
                        .bearingDeg(bearing.floatValue())
                        .cell(mcc, mnc, 12345, 6789012, 128, -88)
                        .anchorElapsedNanos(nowElapsed)
                        .anchorWallMs(nowWall)
                        .build();
                Bundle req = new Bundle();
                req.putString("pkg", pkg);
                req.putBundle("profile", profile.toBundle());
                Bundle out = HostControl.call(this, RegistryProvider.M_SET_LOCATION_PROFILE, req);
                boolean ok = out != null && out.getBoolean("ok");
                main.post(() -> {
                    applyLocBtn.setEnabled(true);
                    applyLocBtn.setAlpha(1f);
                    if (ok) {
                        locEnabledByPkg.put(pkg, enabled);
                        renderSpacePage();
                        amapView.setStatus(enabled, activePlaceTitle);
                        updateClearButtonVisibility();
                        showBanner(enabled ? "已应用高德同源定位 · " + activePlaceTitle
                                : "已保存（当前透传真实定位）", false);
                    } else {
                        String err = out != null ? out.getString("error") : "下发失败";
                        showFormError("配置未生效：" + trimErr(err));
                    }
                });
            } catch (Throwable err) {
                main.post(() -> {
                    applyLocBtn.setEnabled(true);
                    applyLocBtn.setAlpha(1f);
                    showFormError("配置异常：" + trimErr(err.getMessage()));
                });
            }
        });
    }

    private void clearLocationConfig() {
        if (selectedLocPkg == null) return;
        final String pkg = selectedLocPkg;
        io.execute(() -> {
            try {
                Bundle req = new Bundle();
                req.putString("pkg", pkg);
                Bundle out = HostControl.call(this, RegistryProvider.M_CLEAR_LOCATION_PROFILE, req);
                boolean ok = out != null && out.getBoolean("ok");
                main.post(() -> {
                    if (ok) {
                        locEnabledByPkg.put(pkg, false);
                        locSwitch.setChecked(false, false);
                        renderSpacePage();
                        amapView.setStatus(false, activePlaceTitle);
                        updateClearButtonVisibility();
                        showBanner("已恢复真实定位", false);
                    } else {
                        showBanner("恢复失败，请重试", true);
                    }
                });
            } catch (Throwable err) {
                main.post(() -> showBanner("恢复异常：" + trimErr(err.getMessage()), true));
            }
        });
    }

    private void refreshLocationStatusesAsync() {
        final List<SpaceAppStore.SpaceApp> snapshot = spaceApps;
        if (snapshot == null || snapshot.isEmpty()) return;
        io.execute(() -> {
            Map<String, Boolean> map = new HashMap<>();
            for (SpaceAppStore.SpaceApp app : snapshot) {
                try {
                    Bundle req = new Bundle();
                    req.putString("pkg", app.pkg);
                    Bundle out = HostControl.call(this, RegistryProvider.M_GET_LOCATION_PROFILE, req);
                    if (out != null && out.getBoolean("found")) {
                        VirtualLocationProfile p = VirtualLocationProfile.fromBundle(
                                out.getBundle("profile"));
                        map.put(app.pkg, p.isEnabled());
                    } else {
                        map.put(app.pkg, false);
                    }
                } catch (Throwable ignored) {
                }
            }
            main.post(() -> {
                locEnabledByPkg.clear();
                locEnabledByPkg.putAll(map);
                renderSpacePage();
                updateClearButtonVisibility();
            });
        });
    }

    private void syncSelectedLocationProfileAsync() {
        if (selectedLocPkg == null) return;
        final String pkg = selectedLocPkg;
        io.execute(() -> {
            try {
                Bundle req = new Bundle();
                req.putString("pkg", pkg);
                Bundle out = HostControl.call(this, RegistryProvider.M_GET_LOCATION_PROFILE, req);
                if (out != null && out.getBoolean("found")) {
                    VirtualLocationProfile p = VirtualLocationProfile.fromBundle(
                            out.getBundle("profile"));
                    main.post(() -> {
                        if (!pkg.equals(selectedLocPkg)) return;
                        locSwitch.setCheckedImmediate(p.isEnabled());
                        double[] gcj = AmapGeoClient.wgs84ToGcj02(p.baseLat(), p.baseLon());
                        currentGcjLat = gcj[0];
                        currentGcjLon = gcj[1];
                        updatingInputs = true;
                        latInput.setText(String.format(Locale.US, "%.6f", p.baseLat()));
                        lonInput.setText(String.format(Locale.US, "%.6f", p.baseLon()));
                        speedInput.setText(String.format(Locale.US, "%.2f", p.speedMps()));
                        bearingInput.setText(String.format(Locale.US, "%.1f", p.bearingDeg()));
                        updatingInputs = false;
                        activePlaceTitle = matchPresetName(currentGcjLat, currentGcjLon);
                        amapView.setStatus(p.isEnabled(), activePlaceTitle);
                        amapView.setCenterImmediate(currentGcjLat, currentGcjLon);
                        updateClearButtonVisibility();
                    });
                } else {
                    main.post(() -> {
                        if (!pkg.equals(selectedLocPkg)) return;
                        locSwitch.setCheckedImmediate(false);
                        amapView.setStatus(false, activePlaceTitle);
                        updateClearButtonVisibility();
                    });
                }
            } catch (Throwable ignored) {
            }
        });
    }

    private String matchPresetName(double gcjLat, double gcjLon) {
        for (int i = 0; i < PRESETS.length; i++) {
            if (Math.abs(PRESETS[i].gcjLat - gcjLat) < 0.02
                    && Math.abs(PRESETS[i].gcjLon - gcjLon) < 0.02) {
                activePresetIndex = i;
                renderPresetPills();
                return PRESETS[i].name;
            }
        }
        activePresetIndex = -1;
        renderPresetPills();
        return "已配置地点";
    }

    private void showFormError(String msg) {
        formErrorView.setText(msg);
        formErrorView.setVisibility(View.VISIBLE);
    }

    private void showBanner(String msg, boolean isError) {
        if (bannerHideTask != null) main.removeCallbacks(bannerHideTask);
        bannerView.setText(msg);
        bannerView.setTextColor(isError ? t.destructive : t.inkPrimary);
        bannerView.setBackground(t.roundedRect(this,
                isError ? t.destructiveSubtle : t.bgSurface, UiTokens.RADIUS_MD));
        bannerView.setAlpha(0f);
        bannerView.setVisibility(View.VISIBLE);
        bannerView.animate().alpha(1f).setDuration(160).start();
        bannerHideTask = () -> bannerView.animate().alpha(0f).setDuration(180)
                .withEndAction(() -> bannerView.setVisibility(View.GONE)).start();
        main.postDelayed(bannerHideTask, 3500);
    }

    private static Double parseDoubleStrict(CharSequence cs) {
        if (cs == null) return null;
        String s = cs.toString().trim();
        if (s.isEmpty()) return null;
        try {
            double v = Double.parseDouble(s);
            return Double.isFinite(v) ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String trimErr(String err) {
        if (err == null || err.isEmpty()) return "未知错误";
        return err.length() > 80 ? err.substring(0, 80) + "…" : err;
    }

    /** 媒体/存储权限是客体发图、存图的真实前提；缺什么就向系统申请什么。 */
    private void requestContainerPermissions() {
        // 旧存储权限在 target 33+ 上无法通过运行时弹窗授予，宿主只申请媒体权限；
        // 客体（target<=32）的旧权限检查由 LegacyStoragePermissions 统一翻译。
        String[] need = {
                android.Manifest.permission.READ_MEDIA_IMAGES,
                android.Manifest.permission.READ_MEDIA_VIDEO,
                "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
        };
        java.util.List<String> missing = new java.util.ArrayList<>();
        for (String p : need) {
            if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                missing.add(p);
            }
        }
        if (missing.isEmpty()) {
            android.util.Log.i("Container", "PERM_REQUEST none_missing");
            return;
        }
        android.util.Log.i("Container", "PERM_REQUEST missing=" + missing);
        requestPermissions(missing.toArray(new String[0]), 7001);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions,
                                           int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 7001) {
            android.util.Log.i("Container", "PERM_REQUEST_RESULT names="
                    + java.util.Arrays.toString(permissions) + " results="
                    + java.util.Arrays.toString(grantResults));
        }
    }
}
