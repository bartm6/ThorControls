package com.thor.controls;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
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

/**
 * App icons, loaded in the background and shrunk once to a small bitmap.
 * Full-size adaptive icons are slow to draw in long scrolling lists.
 */
final class IconCache {
    private final PackageManager pm;
    private final int sizePx;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "ThorControls-Icons");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private final LruCache<String, Bitmap> cache;
    /** Main thread only: views waiting for an icon that is still loading. */
    private final Map<String, List<WeakReference<ImageView>>> waiting = new HashMap<>();

    IconCache(Context context, int sizePx) {
        this.pm = context.getApplicationContext().getPackageManager();
        this.sizePx = sizePx;
        int maxKb = (int) Math.min(Runtime.getRuntime().maxMemory() / 1024 / 16, 16 * 1024);
        cache = new LruCache<String, Bitmap>(maxKb) {
            @Override protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getByteCount() / 1024);
            }
        };
    }

    /** Main thread. Shows the cached icon now, or loads it and shows it when ready. */
    void load(ImageView view, String pkg) {
        view.setTag(pkg);
        Bitmap ready = cache.get(pkg);
        if (ready != null) {
            view.setImageBitmap(ready);
            return;
        }
        view.setImageDrawable(null);
        List<WeakReference<ImageView>> list = waiting.get(pkg);
        if (list != null) {
            list.add(new WeakReference<>(view));
            return;
        }
        list = new ArrayList<>();
        list.add(new WeakReference<>(view));
        waiting.put(pkg, list);
        pool.execute(() -> {
            Bitmap bitmap = render(pkg);
            main.post(() -> {
                if (bitmap != null) cache.put(pkg, bitmap);
                List<WeakReference<ImageView>> views = waiting.remove(pkg);
                if (views == null || bitmap == null) return;
                for (WeakReference<ImageView> ref : views) {
                    ImageView target = ref.get();
                    // Recycled rows may show another app by now.
                    if (target != null && pkg.equals(target.getTag())) target.setImageBitmap(bitmap);
                }
            });
        });
    }

    /** Main thread. Loads icons into the cache ahead of time, so rows never pop in. */
    void preload(Iterable<String> packages) {
        for (String pkg : packages) {
            if (pkg == null || cache.get(pkg) != null || waiting.containsKey(pkg)) continue;
            waiting.put(pkg, new ArrayList<>());
            pool.execute(() -> {
                Bitmap bitmap = render(pkg);
                main.post(() -> {
                    if (bitmap != null) cache.put(pkg, bitmap);
                    List<WeakReference<ImageView>> views = waiting.remove(pkg);
                    if (views == null || bitmap == null) return;
                    for (WeakReference<ImageView> ref : views) {
                        ImageView target = ref.get();
                        if (target != null && pkg.equals(target.getTag())) target.setImageBitmap(bitmap);
                    }
                });
            });
        }
    }

    void shutdown() { pool.shutdownNow(); }

    private Bitmap render(String pkg) {
        try {
            Drawable icon = pm.getApplicationIcon(pkg);
            Bitmap bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(bitmap);
            icon.setBounds(0, 0, sizePx, sizePx);
            icon.draw(canvas);
            return bitmap;
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            return null;
        }
    }
}
