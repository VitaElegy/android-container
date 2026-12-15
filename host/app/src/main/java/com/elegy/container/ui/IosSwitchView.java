package com.elegy.container.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

/**
 * Crisp Apple-style toggle switch (51x31dp track inside >=44dp touch target).
 * Smooth 180ms thumb animation with semantic active green.
 */
public final class IosSwitchView extends View {

    public interface OnCheckedChangeListener {
        void onCheckedChanged(boolean checked);
    }

    private final UiTokens t;
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF trackRect = new RectF();

    private boolean checked = false;
    private ValueAnimator slide;
    private float progress = 0f;
    private OnCheckedChangeListener listener;

    public IosSwitchView(Context context) {
        super(context);
        this.t = UiTokens.of(context);
        setClickable(true);
        setFocusable(true);
        thumbPaint.setColor(Color.WHITE);
        thumbPaint.setShadowLayer(UiTokens.dpF(context, 3f), 0f,
                UiTokens.dpF(context, 1.5f), Color.parseColor("#30000000"));
        setLayerType(LAYER_TYPE_SOFTWARE, null);
        setOnClickListener(v -> setChecked(!checked, true));
    }

    public void setOnCheckedChangeListener(OnCheckedChangeListener l) {
        this.listener = l;
    }

    public boolean isChecked() {
        return checked;
    }

    public void setChecked(boolean value, boolean notify) {
        if (this.checked == value) {
            return;
        }
        this.checked = value;
        if (slide != null) slide.cancel();
        ValueAnimator anim = ValueAnimator.ofFloat(progress, value ? 1f : 0f);
        slide = anim;
        anim.setDuration(180);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(a -> {
            progress = (Float) a.getAnimatedValue();
            invalidate();
        });
        anim.start();
        if (notify && listener != null) {
            listener.onCheckedChanged(value);
        }
    }

    public void setCheckedImmediate(boolean value) {
        if (slide != null) slide.cancel();
        this.checked = value;
        this.progress = value ? 1f : 0f;
        invalidate();
    }

    @Override protected void onDetachedFromWindow() {
        setCheckedImmediate(checked);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = UiTokens.dp(getContext(), 54);
        int h = UiTokens.dp(getContext(), UiTokens.MIN_TOUCH_DP);
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float tw = UiTokens.dpF(getContext(), 51f);
        float th = UiTokens.dpF(getContext(), 31f);
        float left = (getWidth() - tw) * 0.5f;
        float top = (getHeight() - th) * 0.5f;
        trackRect.set(left, top, left + tw, top + th);

        int offColor = t.dark ? Color.parseColor("#39393D") : Color.parseColor("#E9E9EB");
        int onColor = t.positive;
        trackPaint.setColor(blend(offColor, onColor, progress));
        canvas.drawRoundRect(trackRect, th * 0.5f, th * 0.5f, trackPaint);

        float margin = UiTokens.dpF(getContext(), 2f);
        float thumbR = (th - margin * 2f) * 0.5f;
        float minCx = left + margin + thumbR;
        float maxCx = left + tw - margin - thumbR;
        float cx = minCx + (maxCx - minCx) * progress;
        float cy = top + th * 0.5f;
        canvas.drawCircle(cx, cy, thumbR, thumbPaint);
    }

    private static int blend(int c0, int c1, float f) {
        int a = Math.round(Color.alpha(c0) + (Color.alpha(c1) - Color.alpha(c0)) * f);
        int r = Math.round(Color.red(c0) + (Color.red(c1) - Color.red(c0)) * f);
        int g = Math.round(Color.green(c0) + (Color.green(c1) - Color.green(c0)) * f);
        int b = Math.round(Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * f);
        return Color.argb(a, r, g, b);
    }
}
