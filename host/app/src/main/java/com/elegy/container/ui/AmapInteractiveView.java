package com.elegy.container.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Collections;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Native 60fps interactive AMap raster-tile map view (GCJ-02).
 *
 * <p>Features:
 * - Crisp Retina AMap tiles (webrd01..04.is.autonavi.com, scale=2, style=8) with LRU cache
 * - 1-finger drag to pan + 2-finger pinch to zoom + clean +/- floating controls
 * - Apple-Maps-style floating center pin that lifts while dragging and drops on release
 * - Automatic dark-mode tasteful luminance filter so night mode stays cohesive</p>
 */
public final class AmapInteractiveView extends View {

    public interface OnCenterChangedListener {
        void onCenterMoving(double gcjLat, double gcjLon);
        void onCenterSettled(double gcjLat, double gcjLon);
    }

    private static final int TILE_PX = 256;
    private static final float MIN_ZOOM = 4f;
    private static final float MAX_ZOOM = 18f;

    private static final LruCache<String, Bitmap> sTileCache = new LruCache<String, Bitmap>(96) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return 1;
        }
    };
    private static final Set<String> sInFlight =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
    private static final ExecutorService sTilePool = Executors.newFixedThreadPool(4);

    private final UiTokens t;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScaleGestureDetector scaleDetector;

    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint tilePaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint shadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pinStemPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pinHeadOuter = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pinHeadInner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint overlayBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint overlayTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint overlaySubPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoomBtnPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint zoomTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path clipPath = new Path();
    private final RectF boundsRect = new RectF();
    private final RectF overlayRect = new RectF();
    private final RectF zoomInRect = new RectF();
    private final RectF zoomOutRect = new RectF();
    private final Rect dstTile = new Rect();

    private double centerLat = 39.9087; // GCJ-02
    private double centerLon = 116.4605; // GCJ-02
    private float zoom = 15.0f;
    private boolean active = false;
    private String placeLabel = "北京 · 国贸";

    private boolean dragging = false;
    private ValueAnimator flight, lift;
    private float pinLift = 0f; // 0..1
    private float lastX;
    private float lastY;
    private OnCenterChangedListener listener;

    public AmapInteractiveView(Context context) {
        super(context);
        this.t = UiTokens.of(context);

        bgPaint.setColor(t.dark ? Color.parseColor("#161618") : Color.parseColor("#EFEFF4"));
        gridPaint.setColor(t.dark ? Color.parseColor("#242428") : Color.parseColor("#E4E4E8"));
        gridPaint.setStrokeWidth(Math.max(1f, UiTokens.dpF(context, 0.7f)));

        if (t.dark) {
            // Subtle dark-mode inversion + slight desaturation so AMap tiles match dark Apple UI
            ColorMatrix cm = new ColorMatrix(new float[]{
                    -0.88f, 0f, 0f, 0f, 232f,
                    0f, -0.88f, 0f, 0f, 234f,
                    0f, 0f, -0.88f, 0f, 240f,
                    0f, 0f, 0f, 1f, 0f
            });
            tilePaint.setColorFilter(new ColorMatrixColorFilter(cm));
        }

        borderPaint.setStyle(Paint.Style.STROKE);
        borderPaint.setStrokeWidth(Math.max(1f, UiTokens.dpF(context, 0.5f)));
        borderPaint.setColor(t.hairline);

        shadowPaint.setColor(Color.parseColor("#38000000"));
        pinStemPaint.setColor(t.accent);
        pinStemPaint.setStrokeWidth(UiTokens.dpF(context, 2.5f));
        pinStemPaint.setStrokeCap(Paint.Cap.ROUND);

        pinHeadOuter.setColor(Color.WHITE);
        pinHeadInner.setColor(t.accent);

        overlayBgPaint.setColor(t.dark ? Color.parseColor("#DC1C1C1E") : Color.parseColor("#EAFFFFFF"));

        overlayTextPaint.setColor(t.inkPrimary);
        overlayTextPaint.setTextSize(UiTokens.dpF(context, 13f));
        overlayTextPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        overlaySubPaint.setColor(t.inkSecondary);
        overlaySubPaint.setTextSize(UiTokens.dpF(context, 11.5f));
        overlaySubPaint.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL));

        zoomBtnPaint.setColor(t.dark ? Color.parseColor("#DC1C1C1E") : Color.parseColor("#F0FFFFFF"));
        zoomTextPaint.setColor(t.inkPrimary);
        zoomTextPaint.setTextSize(UiTokens.dpF(context, 18f));
        zoomTextPaint.setTextAlign(Paint.Align.CENTER);
        zoomTextPaint.setTypeface(Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD));

        scaleDetector = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector detector) {
                float factor = detector.getScaleFactor();
                float next = clampZoom(zoom + (float) (Math.log(factor) / Math.log(2.0)));
                if (Math.abs(next - zoom) > 0.005f) {
                    zoom = next;
                    invalidate();
                }
                return true;
            }
        });
    }

    public void setOnCenterChangedListener(OnCenterChangedListener l) {
        this.listener = l;
    }

    public void setStatus(boolean active, String placeLabel) {
        this.active = active;
        if (placeLabel != null && !placeLabel.isEmpty()) {
            this.placeLabel = placeLabel;
        }
        invalidate();
    }

    public void flyTo(double gcjLat, double gcjLon, float targetZoom) {
        if (flight != null) flight.cancel();
        final double startLat = centerLat;
        final double startLon = centerLon;
        final float startZ = zoom;
        final float endZ = clampZoom(targetZoom);
        ValueAnimator anim = ValueAnimator.ofFloat(0f, 1f);
        flight = anim;
        anim.setDuration(260);
        anim.setInterpolator(new DecelerateInterpolator());
        anim.addUpdateListener(a -> {
            float f = (Float) a.getAnimatedValue();
            centerLat = startLat + (gcjLat - startLat) * f;
            centerLon = startLon + (gcjLon - startLon) * f;
            zoom = startZ + (endZ - startZ) * f;
            invalidate();
        });
        anim.start();
    }

    public void setCenterImmediate(double gcjLat, double gcjLon) {
        if (flight != null) flight.cancel();
        this.centerLat = clampLat(gcjLat);
        this.centerLon = clampLon(gcjLon);
        invalidate();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = UiTokens.dp(getContext(), 264);
        setMeasuredDimension(w, h);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (getParent() != null) {
            getParent().requestDisallowInterceptTouchEvent(true);
        }
        scaleDetector.onTouchEvent(ev);

        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            if (flight != null) flight.cancel();
            if (zoomInRect.contains(ev.getX(), ev.getY())) {
                flyTo(centerLat, centerLon, zoom + 1f);
                return true;
            }
            if (zoomOutRect.contains(ev.getX(), ev.getY())) {
                flyTo(centerLat, centerLon, zoom - 1f);
                return true;
            }
            lastX = ev.getX();
            lastY = ev.getY();
            dragging = true;
            animatePinLift(1f);
            return true;
        } else if (action == MotionEvent.ACTION_MOVE) {
            if (dragging && !scaleDetector.isInProgress() && ev.getPointerCount() == 1) {
                float dx = ev.getX() - lastX;
                float dy = ev.getY() - lastY;
                lastX = ev.getX();
                lastY = ev.getY();
                panByPixels(dx, dy);
                if (listener != null) {
                    listener.onCenterMoving(centerLat, centerLon);
                }
                invalidate();
            }
            return true;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                dragging = false;
                animatePinLift(0f);
                if (listener != null) {
                    listener.onCenterSettled(centerLat, centerLon);
                }
            }
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            return true;
        }
        return super.onTouchEvent(ev);
    }

    private void animatePinLift(float target) {
        if (lift != null) lift.cancel();
        ValueAnimator a = ValueAnimator.ofFloat(pinLift, target);
        lift = a;
        a.setDuration(140);
        a.setInterpolator(new DecelerateInterpolator());
        a.addUpdateListener(v -> {
            pinLift = (Float) v.getAnimatedValue();
            invalidate();
        });
        a.start();
    }

    @Override protected void onDetachedFromWindow() {
        if (flight != null) flight.cancel();
        if (lift != null) lift.cancel();
        super.onDetachedFromWindow();
    }

    private void panByPixels(float dxPx, float dyPx) {
        double worldSize = tileScalePx() * Math.pow(2.0, zoom);
        double cx = lonToWorldX(centerLon, worldSize) - dxPx;
        double cy = latToWorldY(centerLat, worldSize) - dyPx;
        centerLon = clampLon(worldXToLon(cx, worldSize));
        centerLat = clampLat(worldYToLat(cy, worldSize));
    }

    private float tileScalePx() {
        return TILE_PX * (getResources().getDisplayMetrics().density / 1.5f);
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

        // Background + subtle fallback grid while tiles load
        canvas.drawRect(boundsRect, bgPaint);
        float gStep = UiTokens.dpF(getContext(), 32f);
        for (float x = 0; x < w; x += gStep) canvas.drawLine(x, 0, x, h, gridPaint);
        for (float y = 0; y < h; y += gStep) canvas.drawLine(0, y, w, y, gridPaint);

        // Render AMap Web Mercator tiles
        int tileZ = Math.max(4, Math.min(18, Math.round(zoom)));
        double scaleRatio = Math.pow(2.0, zoom - tileZ);
        double drawTileSize = tileScalePx() * scaleRatio;
        int maxIndex = (1 << tileZ) - 1;

        double worldSize = drawTileSize * (1 << tileZ);
        double centerWorldX = lonToWorldX(centerLon, worldSize);
        double centerWorldY = latToWorldY(centerLat, worldSize);
        double originX = centerWorldX - w * 0.5;
        double originY = centerWorldY - h * 0.5;

        int minTx = Math.max(0, (int) Math.floor(originX / drawTileSize));
        int maxTx = Math.min(maxIndex, (int) Math.floor((originX + w) / drawTileSize));
        int minTy = Math.max(0, (int) Math.floor(originY / drawTileSize));
        int maxTy = Math.min(maxIndex, (int) Math.floor((originY + h) / drawTileSize));

        for (int tx = minTx; tx <= maxTx; tx++) {
            for (int ty = minTy; ty <= maxTy; ty++) {
                int left = (int) Math.floor(tx * drawTileSize - originX);
                int top = (int) Math.floor(ty * drawTileSize - originY);
                int right = (int) Math.ceil((tx + 1) * drawTileSize - originX);
                int bottom = (int) Math.ceil((ty + 1) * drawTileSize - originY);
                dstTile.set(left, top, right, bottom);
                Bitmap bmp = getOrFetchTile(tileZ, tx, ty);
                if (bmp != null) {
                    canvas.drawBitmap(bmp, null, dstTile, tilePaint);
                }
            }
        }

        // Apple-Maps-style floating center pin
        float cx = w * 0.5f;
        float cy = h * 0.45f;
        float liftPx = pinLift * UiTokens.dpF(getContext(), 8f);

        // Ground shadow ellipse
        float shadowR = UiTokens.dpF(getContext(), 5.5f + pinLift * 2f);
        canvas.drawOval(cx - shadowR, cy - shadowR * 0.45f,
                cx + shadowR, cy + shadowR * 0.45f, shadowPaint);

        // Pin stem + crisp circular head
        float pinTipY = cy - liftPx;
        float headCy = pinTipY - UiTokens.dpF(getContext(), 22f);
        int pinColor = active ? t.accent : t.inkPrimary;
        pinStemPaint.setColor(pinColor);
        pinHeadInner.setColor(pinColor);
        canvas.drawLine(cx, pinTipY, cx, headCy + UiTokens.dpF(getContext(), 6f), pinStemPaint);
        canvas.drawCircle(cx, headCy, UiTokens.dpF(getContext(), 11f), pinHeadOuter);
        canvas.drawCircle(cx, headCy, UiTokens.dpF(getContext(), 7.5f), pinHeadInner);

        // Floating +/- zoom pills on the right
        float btnSize = UiTokens.dpF(getContext(), 36f);
        float rightPad = UiTokens.dpF(getContext(), 12f);
        float zTop = UiTokens.dpF(getContext(), 14f);
        zoomInRect.set(w - rightPad - btnSize, zTop, w - rightPad, zTop + btnSize);
        zoomOutRect.set(w - rightPad - btnSize, zTop + btnSize + UiTokens.dpF(getContext(), 8f),
                w - rightPad, zTop + btnSize * 2 + UiTokens.dpF(getContext(), 8f));
        drawZoomButton(canvas, zoomInRect, "+");
        drawZoomButton(canvas, zoomOutRect, "−");

        // Bottom frosted readout pill (place name + live GCJ-02 coordinates)
        float ovPad = UiTokens.dpF(getContext(), 10f);
        float ovH = UiTokens.dpF(getContext(), 48f);
        overlayRect.set(ovPad, h - ovPad - ovH, w - ovPad, h - ovPad);
        canvas.drawRoundRect(overlayRect, UiTokens.dpF(getContext(), 12f),
                UiTokens.dpF(getContext(), 12f), overlayBgPaint);
        canvas.drawRoundRect(overlayRect, UiTokens.dpF(getContext(), 12f),
                UiTokens.dpF(getContext(), 12f), borderPaint);

        float textX = overlayRect.left + UiTokens.dpF(getContext(), 12f);
        dotPaint.setColor(active ? t.positive : t.accent);
        canvas.drawCircle(textX + UiTokens.dpF(getContext(), 3.5f),
                overlayRect.top + UiTokens.dpF(getContext(), 17f),
                UiTokens.dpF(getContext(), 3.5f), dotPaint);

        String titleStr = (dragging ? "松手确定地点 · " : "") + ellipsize(placeLabel, 20);
        canvas.drawText(titleStr, textX + UiTokens.dpF(getContext(), 12f),
                overlayRect.top + UiTokens.dpF(getContext(), 21f), overlayTextPaint);

        double[] wgs = AmapGeoClient.gcj02ToWgs84(centerLat, centerLon);
        String coordStr = String.format(Locale.US, "高德 %.4f, %.4f  →  GPS %.4f, %.4f",
                centerLat, centerLon, wgs[0], wgs[1]);
        canvas.drawText(coordStr, textX,
                overlayRect.bottom - UiTokens.dpF(getContext(), 10f), overlaySubPaint);

        canvas.restore();
        canvas.drawRoundRect(boundsRect, radius, radius, borderPaint);
    }

    private void drawZoomButton(Canvas canvas, RectF rect, String symbol) {
        float r = rect.width() * 0.5f;
        canvas.drawRoundRect(rect, r, r, zoomBtnPaint);
        canvas.drawRoundRect(rect, r, r, borderPaint);
        Paint.FontMetrics fm = zoomTextPaint.getFontMetrics();
        float cy = rect.centerY() - (fm.ascent + fm.descent) * 0.5f;
        canvas.drawText(symbol, rect.centerX(), cy, zoomTextPaint);
    }

    private Bitmap getOrFetchTile(int z, int x, int y) {
        final String key = z + "/" + x + "/" + y;
        Bitmap cached = sTileCache.get(key);
        if (cached != null) return cached;
        if (!sInFlight.add(key)) return null;
        sTilePool.execute(() -> {
            HttpURLConnection conn = null;
            try {
                int shard = 1 + (Math.abs(x + y) % 4);
                String u = "https://wprd0" + shard
                        + ".is.autonavi.com/appmaptile?x=" + x
                        + "&y=" + y + "&z=" + z
                        + "&lang=zh_cn&size=1&scl=1&style=7";
                conn = (HttpURLConnection) new URL(u).openConnection();
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(5000);
                conn.setReadTimeout(6000);
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36");
                int code = conn.getResponseCode();
                if (code == 200) {
                    try (InputStream is = conn.getInputStream()) {
                        Bitmap bmp = BitmapFactory.decodeStream(is);
                        if (bmp != null) {
                            sTileCache.put(key, bmp);
                            main.post(this::invalidate);
                        } else {
                            android.util.Log.w("ContainerMap", "decode null " + key);
                        }
                    }
                } else {
                    android.util.Log.w("ContainerMap", "http " + code + " " + key);
                }
            } catch (Throwable err) {
                android.util.Log.w("ContainerMap", "fetch err " + key + ": " + err);
            } finally {
                sInFlight.remove(key);
                if (conn != null) conn.disconnect();
            }
        });
        return null;
    }

    private static double lonToWorldX(double lon, double worldSize) {
        return (lon + 180.0) / 360.0 * worldSize;
    }

    private static double latToWorldY(double lat, double worldSize) {
        double sinLat = Math.sin(Math.toRadians(clampLat(lat)));
        double y = 0.5 - Math.log((1.0 + sinLat) / (1.0 - sinLat)) / (4.0 * Math.PI);
        return y * worldSize;
    }

    private static double worldXToLon(double x, double worldSize) {
        return x / worldSize * 360.0 - 180.0;
    }

    private static double worldYToLat(double y, double worldSize) {
        double n = Math.PI - 2.0 * Math.PI * y / worldSize;
        return Math.toDegrees(Math.atan(Math.sinh(n)));
    }

    private static double clampLat(double lat) {
        return Math.max(-85.0, Math.min(85.0, lat));
    }

    private static double clampLon(double lon) {
        return Math.max(-180.0, Math.min(180.0, lon));
    }

    private static float clampZoom(float z) {
        return Math.max(MIN_ZOOM, Math.min(MAX_ZOOM, z));
    }

    private static String ellipsize(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max - 1) + "…" : s;
    }
}
