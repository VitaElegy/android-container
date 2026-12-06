package com.elegy.container.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.util.Locale;

/**
 * Minimalist Apple-Maps-inspired coordinate & heading canvas.
 * Serves as the single signature visual element on the Location screen:
 * clean topographic grid, accuracy halo, directional heading cone,
 * tabular-monospace coordinate readout, and 4-channel coherence indicator.
 */
public final class LocationCanvasView extends View {

    private final UiTokens t;
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint conePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pinOuterPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pinInnerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPrimaryPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textSecondaryPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path clipPath = new Path();
    private final RectF boundsRect = new RectF();
    private final RectF coneRect = new RectF();

    private boolean active = false;
    private double lat = 39.9087;
    private double lon = 116.4605;
    private float speedMps = 0f;
    private float bearingDeg = 42f;
    private float animBearingDeg = 42f;
    private String placeTitle = "北京 · 国贸";
    private float activeProgress = 0f;

    public LocationCanvasView(Context context) {
        super(context);
        this.t = UiTokens.of(context);

        bgPaint.setStyle(Paint.Style.FILL);
        bgPaint.setColor(t.bgSurface);

        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(Math.max(1f, UiTokens.dpF(context, 0.7f)));
        gridPaint.setColor(t.dark ? Color.parseColor("#242428") : Color.parseColor("#ECECF0"));

        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(Math.max(1f, UiTokens.dpF(context, 1f)));
        ringPaint.setColor(t.dark ? Color.parseColor("#2E2E34") : Color.parseColor("#E3E3E8"));

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, UiTokens.dpF(context, 0.5f)));
        borderPaint.setColor(t.hairline);

        conePaint.setStyle(Paint.Style.FILL);
        haloPaint.setStyle(Paint.Style.FILL);

        pinOuterPaint.setStyle(Paint.Style.FILL);
        pinOuterPaint.setColor(Color.WHITE);
        pinOuterPaint.setShadowLayer(UiTokens.dpF(context, 5f), 0f,
                UiTokens.dpF(context, 2f), Color.parseColor("#33000000"));
        setLayerType(LAYER_TYPE_SOFTWARE, null);

        pinInnerPaint.setStyle(Paint.Style.FILL);

        textPrimaryPaint.setColor(t.inkPrimary);
        textPrimaryPaint.setTextSize(UiTokens.dpF(context, 14f));
        textPrimaryPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL));

        textSecondaryPaint.setColor(t.inkSecondary);
        textSecondaryPaint.setTextSize(UiTokens.dpF(context, 12f));
        textSecondaryPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL));
    }

    public void updateState(boolean active, double lat, double lon,
                            float speedMps, float bearingDeg, String placeTitle) {
        boolean activeChanged = this.active != active;
        float oldBearing = this.animBearingDeg;
        this.active = active;
        this.lat = lat;
        this.lon = lon;
        this.speedMps = speedMps;
        this.bearingDeg = bearingDeg;
        this.placeTitle = placeTitle != null ? placeTitle : "自定义坐标";

        if (activeChanged) {
            ValueAnimator a = ValueAnimator.ofFloat(activeProgress, active ? 1f : 0f);
            a.setDuration(220);
            a.setInterpolator(new DecelerateInterpolator());
            a.addUpdateListener(v -> {
                activeProgress = (Float) v.getAnimatedValue();
                invalidate();
            });
            a.start();
        }
        if (Math.abs(oldBearing - bearingDeg) > 0.5f) {
            ValueAnimator b = ValueAnimator.ofFloat(oldBearing, bearingDeg);
            b.setDuration(240);
            b.setInterpolator(new DecelerateInterpolator());
            b.addUpdateListener(v -> {
                animBearingDeg = (Float) v.getAnimatedValue();
                invalidate();
            });
            b.start();
        } else {
            this.animBearingDeg = bearingDeg;
        }
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = UiTokens.dp(getContext(), 196);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float radius = UiTokens.dpF(getContext(), UiTokens.RADIUS_LG);
        boundsRect.set(0, 0, w, h);

        canvas.save();
        clipPath.reset();
        clipPath.addRoundRect(boundsRect, radius, radius, Path.Direction.CW);
        canvas.clipPath(clipPath);

        // Clean surface background
        canvas.drawRect(boundsRect, bgPaint);

        // Subtle coordinate grid shifted gently by fractional lat/lon
        float step = UiTokens.dpF(getContext(), 28f);
        float offsetX = (float) (((lon * 1000.0) % 1.0) * step);
        float offsetY = (float) (((lat * 1000.0) % 1.0) * step);
        for (float x = -step + offsetX; x < w + step; x += step) {
            canvas.drawLine(x, 0, x, h, gridPaint);
        }
        for (float y = -step + offsetY; y < h + step; y += step) {
            canvas.drawLine(0, y, w, y, gridPaint);
        }

        // Pin center slightly above vertical middle to leave clean breathing room for telemetry row
        float cx = w * 0.5f;
        float cy = h * 0.43f;

        // Concentric distance rings
        float r1 = UiTokens.dpF(getContext(), 32f);
        float r2 = UiTokens.dpF(getContext(), 60f);
        canvas.drawCircle(cx, cy, r1, ringPaint);
        canvas.drawCircle(cx, cy, r2, ringPaint);

        int pinColor = active ? t.accent : t.inkTertiary;

        // Directional heading cone when active and moving (or subtle when stationary)
        if (activeProgress > 0.01f) {
            int coneAlpha = Math.round((speedMps > 0.05f ? 42 : 22) * activeProgress);
            conePaint.setColor(Color.argb(coneAlpha,
                    Color.red(t.accent), Color.green(t.accent), Color.blue(t.accent)));
            float coneR = UiTokens.dpF(getContext(), speedMps > 0.05f ? 56f : 40f);
            coneRect.set(cx - coneR, cy - coneR, cx + coneR, cy + coneR);
            // Android 0 deg is East; geographic bearing 0 deg is North (-90 deg)
            float startAngle = animBearingDeg - 90f - 28f;
            canvas.drawArc(coneRect, startAngle, 56f, true, conePaint);
        }

        // Accuracy halo
        int haloAlpha = Math.round(18 + 26 * activeProgress);
        haloPaint.setColor(Color.argb(haloAlpha,
                Color.red(pinColor), Color.green(pinColor), Color.blue(pinColor)));
        canvas.drawCircle(cx, cy, UiTokens.dpF(getContext(), 22f), haloPaint);

        // Crisp Apple-style location dot
        canvas.drawCircle(cx, cy, UiTokens.dpF(getContext(), 9.5f), pinOuterPaint);
        pinInnerPaint.setColor(pinColor);
        canvas.drawCircle(cx, cy, UiTokens.dpF(getContext(), 6.5f), pinInnerPaint);

        // Top-left quiet place label + status dot
        float pad = UiTokens.dpF(getContext(), 16f);
        float topY = UiTokens.dpF(getContext(), 24f);
        dotPaint.setColor(active ? t.positive : t.inkTertiary);
        canvas.drawCircle(pad + UiTokens.dpF(getContext(), 3.5f),
                topY - UiTokens.dpF(getContext(), 4f),
                UiTokens.dpF(getContext(), 3.5f), dotPaint);
        textSecondaryPaint.setColor(t.inkSecondary);
        canvas.drawText(
                (active ? "同源模拟中 · " : "透传真实定位 · ") + placeTitle,
                pad + UiTokens.dpF(getContext(), 12f),
                topY,
                textSecondaryPaint);

        // Bottom-left tabular monospace coordinates
        String latDir = lat >= 0 ? "N" : "S";
        String lonDir = lon >= 0 ? "E" : "W";
        String coord = String.format(Locale.US, "%.4f° %s,  %.4f° %s",
                Math.abs(lat), latDir, Math.abs(lon), lonDir);
        float bottomY = h - UiTokens.dpF(getContext(), 16f);
        canvas.drawText(coord, pad, bottomY, textPrimaryPaint);

        // Bottom-right quiet 4-channel coherence label
        String channels = active ? "GPS · GNSS · NMEA · 无线" : "未接管";
        textSecondaryPaint.setColor(active ? t.accent : t.inkTertiary);
        float chWidth = textSecondaryPaint.measureText(channels);
        canvas.drawText(channels, w - pad - chWidth, bottomY, textSecondaryPaint);

        canvas.restore();

        // Hairline outer border
        canvas.drawRoundRect(boundsRect, radius, radius, borderPaint);
    }
}
