package com.thor.controls;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Log;
import android.view.Display;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Toast;

/**
 * Bottom screen sleep: after N seconds without a touch on the bottom screen it
 * is covered with a black layer (the panel is OLED, so black pixels are off).
 * The touch panel stays on, so a double tap removes the layer again.
 *
 * Touches are noticed by a 1x1 invisible watcher window that receives
 * ACTION_OUTSIDE for every touch on that display. Main thread only.
 *
 * Asleep stays asleep: if the bottom screen was black when it went off
 * (standby, lid closed, AYN button), it is still black when it comes back,
 * until a double tap. The black layer is kept while the screen is off, so
 * there is no flash of content on wake.
 */
final class BottomScreenSleeper implements DisplayManager.DisplayListener {
    private static final String TAG = "ThorControls";
    /** Stock firmware's bottom display id; any other non-default display otherwise. */
    private static final int THOR_BOTTOM_DISPLAY = 4;

    private final AccessibilityService service;
    private final ProfileStore profiles;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final DisplayManager displays;
    private final PowerManager power;
    private final Runnable sleepNow = this::sleep;

    private int displayId = -1;
    private Context windowContext;
    private WindowManager windows;
    private View watcher;
    private View curtain;
    private boolean unsupported;
    /** The app on the top screen asks to keep the bottom screen awake. */
    private boolean paused;
    /** The bottom display went away while asleep: black it out again when it returns. */
    private boolean resumeAsleep;

    BottomScreenSleeper(AccessibilityService service, ProfileStore profiles) {
        this.service = service;
        this.profiles = profiles;
        this.displays = service.getSystemService(DisplayManager.class);
        this.power = service.getSystemService(PowerManager.class);
    }

    void start() {
        if (displays != null) displays.registerDisplayListener(this, main);
        refresh();
    }

    void stop() {
        if (displays != null) displays.unregisterDisplayListener(this);
        resumeAsleep = false;
        forget();
    }

    /** The sleep setting changed: apply it and restart the countdown. */
    void settingsChanged() {
        unsupported = false;
        refresh();
        if (watcher != null && curtain == null) restartTimer();
    }

    /** Called when the top-screen app changes: some apps keep the bottom screen awake. */
    void setPaused(boolean pause) {
        if (paused == pause) return;
        paused = pause;
        if (pause) {
            main.removeCallbacks(sleepNow);
            removeCurtain();
            resumeAsleep = false;
        } else if (watcher != null && curtain == null) {
            restartTimer();
        }
    }

    /** Something happened on the bottom screen (touch, app opened): restart the countdown. */
    void onActivity() {
        if (watcher != null && curtain == null) restartTimer();
    }

    /** Re-check settings and screen state. Safe to call often. */
    void refresh() {
        Display bottom = bottomDisplay();
        if (unsupported || !profiles.bottomSleepEnabled()) {
            resumeAsleep = false;
            forget();
            return;
        }
        if (bottom == null) {
            // The bottom display disappeared (some firmware removes it when off).
            resumeAsleep |= curtain != null;
            forget();
            return;
        }
        if (bottom.getDisplayId() != displayId || windows == null) {
            resumeAsleep |= curtain != null;
            removeCurtain();
            removeWatcher();
            displayId = bottom.getDisplayId();
            windowContext = overlayContext(bottom);
            windows = windowContext.getSystemService(WindowManager.class);
        }
        boolean on = bottom.getState() == Display.STATE_ON && power != null && power.isInteractive();
        if (!on) {
            // Standby, lid closed or bottom screen switched off: stop counting.
            // A black layer stays, so the screen is still black when it comes back.
            main.removeCallbacks(sleepNow);
            if (curtain == null) removeWatcher();
            return;
        }
        if (watcher == null) {
            addWatcher();
            if (watcher == null) return;
            if (resumeAsleep && !paused) {
                resumeAsleep = false;
                sleep();
            } else {
                resumeAsleep = false;
                restartTimer();
            }
        }
    }

    /** Drops both windows and the display they were on. */
    private void forget() {
        main.removeCallbacks(sleepNow);
        removeCurtain();
        removeWatcher();
        windows = null;
        windowContext = null;
        displayId = -1;
    }

    // ------------------------------------------------------------ display listener

    @Override public void onDisplayAdded(int id) { refresh(); }
    @Override public void onDisplayRemoved(int id) { refresh(); }
    @Override public void onDisplayChanged(int id) { if (id != Display.DEFAULT_DISPLAY) refresh(); }

    // ------------------------------------------------------------ windows

    private Context overlayContext(Display display) {
        int type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY;
        if (Build.VERSION.SDK_INT >= 31) return service.createWindowContext(display, type, null);
        return service.createDisplayContext(display).createWindowContext(type, null);
    }

    private void addWatcher() {
        View view = new View(windowContext);
        view.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_OUTSIDE || action == MotionEvent.ACTION_DOWN) onActivity();
            return false;
        });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setTitle("ThorControls bottom touch watcher");
        if (add(view, lp)) watcher = view;
    }

    private void sleep() {
        if (paused || watcher == null || curtain != null || windows == null) return;
        View black = new View(windowContext);
        black.setBackgroundColor(Color.BLACK);
        black.setContentDescription("Bottom screen asleep. Double-tap to wake.");
        GestureDetector taps = new GestureDetector(windowContext,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(MotionEvent e) { return true; }
                    @Override public boolean onDoubleTap(MotionEvent e) {
                        wake();
                        return true;
                    }
                });
        // Every touch lands here while asleep: single taps do nothing.
        black.setOnTouchListener((v, event) -> {
            taps.onTouchEvent(event);
            return true;
        });

        Rect bounds = windows.getMaximumWindowMetrics().getBounds();
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                bounds.width(), bounds.height(),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.OPAQUE);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setTitle("ThorControls bottom screen sleep");
        if (add(black, lp)) {
            curtain = black;
            Log.i(TAG, "Bottom screen asleep");
        }
    }

    /** Removes the black layer (if any) and restarts the countdown. */
    void wake() {
        resumeAsleep = false;
        removeCurtain();
        restartTimer();
        Log.i(TAG, "Bottom screen awake");
    }

    private void restartTimer() {
        main.removeCallbacks(sleepNow);
        if (paused) return;
        main.postDelayed(sleepNow, profiles.bottomSleepSeconds() * 1000L);
    }

    private boolean add(View view, WindowManager.LayoutParams lp) {
        try {
            windows.addView(view, lp);
            return true;
        } catch (RuntimeException e) {
            // e.g. BadTokenException on firmware that blocks overlays on this display.
            Log.w(TAG, "Bottom screen sleep is not available", e);
            unsupported = true;
            main.removeCallbacks(sleepNow);
            Toast.makeText(service, "Bottom screen sleep isn't supported on this firmware",
                    Toast.LENGTH_LONG).show();
            return false;
        }
    }

    private void removeCurtain() {
        if (curtain == null) return;
        remove(curtain);
        curtain = null;
    }

    private void removeWatcher() {
        if (watcher == null) return;
        remove(watcher);
        watcher = null;
    }

    private void remove(View view) {
        try {
            if (windows != null) windows.removeViewImmediate(view);
        } catch (RuntimeException ignored) {
            // Already gone with its display.
        }
    }

    private Display bottomDisplay() {
        if (displays == null) return null;
        Display thor = displays.getDisplay(THOR_BOTTOM_DISPLAY);
        if (thor != null) return thor;
        for (Display d : displays.getDisplays())
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY) return d;
        return null;
    }
}
