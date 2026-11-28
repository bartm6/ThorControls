package com.thor.controls;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Swap screens: a button the user chose (short or long press) moves the app on
 * the top screen to the bottom screen and the bottom screen's app to the top.
 *
 * Buttons arrive through the accessibility key filter (before any app sees
 * them). Apps are moved with "am display move-stack" through AYN's bridge.
 * Key handling runs on the main thread; bridge commands on a worker thread.
 */
final class ScreenSwapper {
    private static final String TAG = "ThorControls";
    private static final int THOR_BOTTOM_DISPLAY = 4;
    static final long LONG_PRESS_MS = 500L;

    private static volatile ScreenSwapper running;

    /** The swapper of the running service, or null if App detection is off. */
    static ScreenSwapper current() { return running; }

    // ------------------------------------------------------- button recording

    /** Receives the next button press while the user is choosing one. */
    interface Recorder { void onButton(int keyCode); }

    private static volatile Recorder recorder;

    static void startRecording(Recorder r) { recorder = r; }
    static void stopRecording() { recorder = null; }

    // ------------------------------------------------------------------ state

    private final AccessibilityService service;
    private final ProfileStore profiles;
    private final BottomScreenSleeper sleeper;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ThorControls-Swap");
        t.setDaemon(true);
        return t;
    });
    private final Runnable longPress = this::onLongPress;

    private int swallowUpOf = KeyEvent.KEYCODE_UNKNOWN;
    private boolean pressed;
    private boolean longFired;
    /** Our own re-sent short press passes through untouched until then. */
    private long replayUntil;
    private volatile boolean swapping;

    ScreenSwapper(AccessibilityService service, ProfileStore profiles, BottomScreenSleeper sleeper) {
        this.service = service;
        this.profiles = profiles;
        this.sleeper = sleeper;
    }

    void start() { running = this; }

    void stop() {
        if (running == this) running = null;
        main.removeCallbacks(longPress);
        worker.shutdownNow();
    }

    // ------------------------------------------------------------ key events

    /** From AccessibilityService.onKeyEvent. True = consume the event. */
    boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int action = event.getAction();

        // Up event of a press we already consumed (recording or swapping).
        if (action == KeyEvent.ACTION_UP && code == swallowUpOf) {
            swallowUpOf = KeyEvent.KEYCODE_UNKNOWN;
            return true;
        }

        Recorder r = recorder;
        if (r != null) {
            if (code == KeyEvent.KEYCODE_BACK || action != KeyEvent.ACTION_DOWN) return false;
            if (event.getRepeatCount() == 0) main.post(() -> r.onButton(code));
            swallowUpOf = code;
            return true;
        }

        if (!profiles.swapEnabled() || code != profiles.swapKey()) return false;
        if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD
                && SystemClock.uptimeMillis() < replayUntil) return false;

        if (!profiles.swapLongPress()) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) swap();
            return true;                                // the button only swaps
        }
        if (action == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                pressed = true;
                longFired = false;
                main.removeCallbacks(longPress);
                main.postDelayed(longPress, LONG_PRESS_MS);
            }
            return true;
        }
        if (action == KeyEvent.ACTION_UP && pressed) {
            pressed = false;
            main.removeCallbacks(longPress);
            if (!longFired) replayShortPress(code);
        }
        return true;
    }

    private void onLongPress() {
        if (!pressed) return;
        longFired = true;
        swap();
    }

    /** Long-press mode: a quick press still reaches the app as a normal press. */
    private void replayShortPress(int code) {
        replayUntil = SystemClock.uptimeMillis() + 1500L;
        worker.execute(() -> ThorBridge.run("input keyevent " + code));
    }

    // ------------------------------------------------------------------ swap

    /** Main thread. Moves the top app down and the bottom app up. */
    void swap() {
        if (swapping) return;
        Display bottom = bottomDisplay();
        if (bottom == null || bottom.getState() != Display.STATE_ON) {
            toast("Turn the bottom screen on to swap screens");
            return;
        }
        Set<String> ignored = ignoredPackages();
        String topPkg = frontApp(Display.DEFAULT_DISPLAY, ignored);
        String bottomPkg = frontApp(bottom.getDisplayId(), ignored);
        if (topPkg == null && bottomPkg == null) {
            toast("No app to swap");
            return;
        }
        if (sleeper != null) sleeper.wake();
        int bottomId = bottom.getDisplayId();
        swapping = true;
        worker.execute(() -> {
            try {
                String error = move(topPkg, bottomPkg, bottomId);
                if (error != null) main.post(() -> toast("Swap failed: " + error));
            } finally {
                swapping = false;
            }
        });
    }

    /** Worker thread. Returns null on success or a short reason. */
    private String move(String topPkg, String bottomPkg, int bottomId) {
        String list = ThorBridge.output("am stack list");
        if (list == null) return "AYN system bridge unavailable";
        List<RootTask> tasks = RootTask.parse(list);
        if (tasks.isEmpty()) return "could not read the app list";
        RootTask top = RootTask.find(tasks, Display.DEFAULT_DISPLAY, topPkg);
        RootTask down = RootTask.find(tasks, bottomId, bottomPkg);
        if (top == null && down == null) return "app not found";
        if (top != null && !moveTask(top.id, bottomId)) return "could not move " + topPkg;
        if (down != null && !moveTask(down.id, Display.DEFAULT_DISPLAY)) return "could not move " + bottomPkg;
        Log.i(TAG, "Swapped screens: " + topPkg + " <-> " + bottomPkg);
        return null;
    }

    private static boolean moveTask(int rootTaskId, int displayId) {
        String out = ThorBridge.output("am display move-stack " + rootTaskId + " " + displayId);
        if (out == null) return false;
        String text = out.toLowerCase(Locale.ROOT);
        boolean ok = !text.contains("exception") && !text.contains("error")
                && !text.contains("unknown") && !text.contains("permission denied");
        if (!ok) Log.w(TAG, "move-stack " + rootTaskId + " -> " + displayId + ": " + out.trim());
        return ok;
    }

    /** Package of the front-most normal app window on a display (not home, system UI or keyboard). */
    private String frontApp(int displayId, Set<String> ignored) {
        try {
            SparseArray<List<AccessibilityWindowInfo>> all = service.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> windows = all.get(displayId);
            if (windows == null) return null;
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null || root.getPackageName() == null) continue;
                String pkg = root.getPackageName().toString();
                if (!ignored.contains(pkg)) return pkg;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read windows", e);
        }
        return null;
    }

    /** Launchers (incl. secondary-screen home) cannot and should not be moved. */
    private Set<String> ignoredPackages() {
        Set<String> result = new HashSet<>();
        result.add("com.android.systemui");
        result.add("com.odin.dualscreen.assistant");
        result.add("com.odin.gameassistant");
        result.add("com.google.android.inputmethod.latin");
        PackageManager pm = service.getPackageManager();
        for (String category : new String[] {Intent.CATEGORY_HOME, Intent.CATEGORY_SECONDARY_HOME}) {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(category);
            for (ResolveInfo info : pm.queryIntentActivities(home, PackageManager.MATCH_ALL)) {
                if (info.activityInfo != null) result.add(info.activityInfo.packageName);
            }
        }
        return result;
    }

    private Display bottomDisplay() {
        DisplayManager dm = service.getSystemService(DisplayManager.class);
        if (dm == null) return null;
        Display thor = dm.getDisplay(THOR_BOTTOM_DISPLAY);
        if (thor != null) return thor;
        for (Display d : dm.getDisplays())
            if (d.getDisplayId() != Display.DEFAULT_DISPLAY) return d;
        return null;
    }

    private void toast(String text) {
        Toast.makeText(service, text, Toast.LENGTH_SHORT).show();
    }

    /** One entry of "am stack list": a root task, its display and the apps in it. */
    static final class RootTask {
        private static final Pattern HEADER =
                Pattern.compile("^\\s*(?:RootTask|Stack) id=(\\d+)\\b.*?\\bdisplayId=(\\d+)");
        private static final Pattern APP =
                Pattern.compile("(?:taskId=\\d+: |topActivity=ComponentInfo\\{)([A-Za-z0-9_.]+)/");

        final int id;
        final int displayId;
        final List<String> packages = new ArrayList<>();

        RootTask(int id, int displayId) {
            this.id = id;
            this.displayId = displayId;
        }

        static List<RootTask> parse(String text) {
            List<RootTask> result = new ArrayList<>();
            RootTask current = null;
            for (String line : text.split("\n")) {
                Matcher header = HEADER.matcher(line);
                if (header.find()) {
                    current = new RootTask(Integer.parseInt(header.group(1)),
                            Integer.parseInt(header.group(2)));
                    result.add(current);
                    continue;
                }
                if (current == null) continue;
                Matcher app = APP.matcher(line);
                while (app.find()) current.packages.add(app.group(1));
            }
            return result;
        }

        /** First root task on the display that holds the package (list order = front first). */
        static RootTask find(List<RootTask> tasks, int displayId, String pkg) {
            if (pkg == null) return null;
            for (RootTask task : tasks)
                if (task.displayId == displayId && task.packages.contains(pkg)) return task;
            return null;
        }
    }
}
