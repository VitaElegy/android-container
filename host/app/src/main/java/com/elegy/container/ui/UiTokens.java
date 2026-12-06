package com.elegy.container.ui;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.util.TypedValue;

/**
 * Single source of truth for Apple-restrained adaptive design tokens.
 * Strict modular type scale (12/14/16/20/28sp) and spacing scale (4/8/12/16/24/32dp).
 * Zero ad-hoc inline hex values outside this file.
 */
public final class UiTokens {

    public final boolean dark;

    // Surface & Canvas
    public final int bgCanvas;
    public final int bgSurface;
    public final int bgSurfaceSecondary;
    public final int bgFloatingPill;
    public final int bgSheetBackdrop;
    public final int hairline;

    // Typography Ink
    public final int inkPrimary;
    public final int inkSecondary;
    public final int inkTertiary;

    // Semantic Accents (restrained single primary accent)
    public final int accent;
    public final int accentSubtle;
    public final int positive;
    public final int positiveSubtle;
    public final int destructive;
    public final int destructiveSubtle;
    public final int onAccent;

    // Modular Type Scale (sp)
    public static final float TYPE_CAPTION = 12f;
    public static final float TYPE_SUBHEAD = 14f;
    public static final float TYPE_BODY = 16f;
    public static final float TYPE_TITLE = 20f;
    public static final float TYPE_LARGE_TITLE = 28f;

    // Modular Spacing Scale (dp)
    public static final int SPACE_XS = 4;
    public static final int SPACE_SM = 8;
    public static final int SPACE_MD = 12;
    public static final int SPACE_LG = 16;
    public static final int SPACE_XL = 24;
    public static final int SPACE_2XL = 32;

    // Radii (dp)
    public static final int RADIUS_SM = 10;
    public static final int RADIUS_MD = 14;
    public static final int RADIUS_LG = 18;
    public static final int RADIUS_SHEET = 24;
    public static final int RADIUS_PILL = 999;

    // Touch Target Minimum (WCAG AAA / Apple HIG)
    public static final int MIN_TOUCH_DP = 44;

    private UiTokens(boolean dark) {
        this.dark = dark;
        if (dark) {
            this.bgCanvas = Color.parseColor("#000000");
            this.bgSurface = Color.parseColor("#1C1C1E");
            this.bgSurfaceSecondary = Color.parseColor("#2C2C2E");
            this.bgFloatingPill = Color.parseColor("#E61C1C1E");
            this.bgSheetBackdrop = Color.parseColor("#88000000");
            this.hairline = Color.parseColor("#38383A");
            this.inkPrimary = Color.parseColor("#F5F5F7");
            this.inkSecondary = Color.parseColor("#98989D");
            this.inkTertiary = Color.parseColor("#636366");
            this.accent = Color.parseColor("#0A84FF");
            this.accentSubtle = Color.parseColor("#260A84FF");
            this.positive = Color.parseColor("#30D158");
            this.positiveSubtle = Color.parseColor("#2630D158");
            this.destructive = Color.parseColor("#FF453A");
            this.destructiveSubtle = Color.parseColor("#26FF453A");
            this.onAccent = Color.parseColor("#FFFFFF");
        } else {
            this.bgCanvas = Color.parseColor("#F5F5F7");
            this.bgSurface = Color.parseColor("#FFFFFF");
            this.bgSurfaceSecondary = Color.parseColor("#EBEBF0");
            this.bgFloatingPill = Color.parseColor("#F2FFFFFF");
            this.bgSheetBackdrop = Color.parseColor("#52000000");
            this.hairline = Color.parseColor("#DCDCE0");
            this.inkPrimary = Color.parseColor("#1D1D1F");
            this.inkSecondary = Color.parseColor("#6E6E73");
            this.inkTertiary = Color.parseColor("#86868B");
            this.accent = Color.parseColor("#0071E3");
            this.accentSubtle = Color.parseColor("#1A0071E3");
            this.positive = Color.parseColor("#248A3D");
            this.positiveSubtle = Color.parseColor("#1A34C759");
            this.destructive = Color.parseColor("#D70015");
            this.destructiveSubtle = Color.parseColor("#1AFF3B30");
            this.onAccent = Color.parseColor("#FFFFFF");
        }
    }

    public static UiTokens of(Context ctx) {
        int mask = ctx.getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK;
        return new UiTokens(mask == Configuration.UI_MODE_NIGHT_YES);
    }

    public static int dp(Context ctx, float dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, ctx.getResources().getDisplayMetrics()));
    }

    public static float dpF(Context ctx, float dp) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, ctx.getResources().getDisplayMetrics());
    }

    public GradientDrawable roundedRect(Context ctx, int fillColor, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fillColor);
        d.setCornerRadius(dpF(ctx, radiusDp));
        return d;
    }

    public GradientDrawable roundedRectStroke(Context ctx, int fillColor, int strokeColor,
                                              float strokeDp, float radiusDp) {
        GradientDrawable d = roundedRect(ctx, fillColor, radiusDp);
        d.setStroke(Math.max(1, dp(ctx, strokeDp)), strokeColor);
        return d;
    }

    public GradientDrawable topRoundedSheet(Context ctx, int fillColor, float radiusDp) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fillColor);
        float r = dpF(ctx, radiusDp);
        d.setCornerRadii(new float[]{r, r, r, r, 0f, 0f, 0f, 0f});
        return d;
    }

    public RippleDrawable rippleRounded(Context ctx, int fillColor, float radiusDp) {
        int ripple = dark ? Color.parseColor("#33FFFFFF") : Color.parseColor("#18000000");
        GradientDrawable content = roundedRect(ctx, fillColor, radiusDp);
        GradientDrawable mask = roundedRect(ctx, Color.WHITE, radiusDp);
        return new RippleDrawable(ColorStateList.valueOf(ripple), content, mask);
    }
}
