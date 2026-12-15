package com.elegy.container.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Launcher-scoped. Only decoding and masking run off the UI thread. */
public final class AppIcons implements AutoCloseable {
    private record Key(String pkg, String path, long revision, int pixels) {}

    private final UiTokens tokens;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService workers = Executors.newFixedThreadPool(2);
    private final Map<Key, List<WeakReference<ImageView>>> pending = new HashMap<>();
    private final LruCache<Key, Bitmap> cache = new LruCache<>(6 * 1024 * 1024) {
        @Override protected int sizeOf(Key key, Bitmap value) {
            return value.getAllocationByteCount();
        }
    };

    public AppIcons(UiTokens tokens) {
        this.tokens = tokens;
    }

    public void bind(ImageView view, SpaceAppStore.SpaceApp app, int pixels) {
        bind(view, app.pkg, app.apkPath, app.addedAtMs, pixels);
    }

    void bind(ImageView view, String pkg, String path, long revision, int pixels) {
        if (workers.isShutdown()) return;
        Key key = new Key(pkg, path, revision, pixels);
        if (key.equals(view.getTag())) return;
        view.setTag(key);
        view.animate().cancel();
        view.setAlpha(1f);
        Bitmap hit = cache.get(key);
        if (hit != null) {
            view.setImageBitmap(hit);
            return;
        }
        Context ctx = view.getContext();
        view.setImageDrawable(tokens.roundedRect(ctx, tokens.accentSubtle, UiTokens.RADIUS_SM));
        List<WeakReference<ImageView>> targets = pending.computeIfAbsent(key, k -> new ArrayList<>());
        targets.add(new WeakReference<>(view));
        if (targets.size() > 1) return;
        Context app = ctx.getApplicationContext();
        workers.execute(() -> {
            Bitmap bitmap;
            try {
                bitmap = SpaceAppStore.loadSquircleIcon(app, pkg, path, pixels);
            } catch (RuntimeException e) {
                android.util.Log.w("ContainerUI", "ICON_LOAD_FAILED");
                bitmap = null;
            }
            Bitmap result = bitmap;
            main.post(() -> deliver(key, result));
        });
    }

    private void deliver(Key key, Bitmap bitmap) {
        List<WeakReference<ImageView>> targets = pending.remove(key);
        if (targets == null) return;
        if (bitmap != null) cache.put(key, bitmap);
        for (WeakReference<ImageView> ref : targets) {
            ImageView view = ref.get();
            if (view == null || !key.equals(view.getTag())) continue;
            if (bitmap == null) {
                view.setTag(null);
                view.setImageResource(android.R.drawable.sym_def_app_icon);
                continue;
            }
            view.setImageBitmap(bitmap);
            if (view.isShown() && android.animation.ValueAnimator.areAnimatorsEnabled()) {
                view.setAlpha(0.55f);
                view.animate().alpha(1f).setDuration(130).start();
            }
        }
    }

    @Override public void close() {
        workers.shutdownNow();
        pending.clear();
        cache.evictAll();
    }
}
