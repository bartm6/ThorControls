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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Start button gestures for moving apps between the Thor's screens:
 *
 *   hold Start (0.5 s) and let go   swap the top and bottom screens' front apps
 *   hold Start + D-pad down         move the top screen's app to the bottom
 *   hold Start + D-pad up           move the bottom screen's app to the top
 *                                   (D-pad counts as soon as Start is down)
 *   quick Start tap                 passed on to the game as a normal press
 *
 * Nothing pops up: if a screen has no app (only its launcher), there is
 * nothing to move there. Apps keep running while they move. Buttons arrive
 * through the accessibility key filter (main thread); moves run through AYN's
 * system bridge on a worker thread.
 */
final class ScreenMover {
    private static final String TAG = "ThorControls";
    private static final long HOLD_MS = 500L;
    private static final int THOR_BOTTOM_DISPLAY = 4;
    /** How long to wait for a switched-off bottom screen to come on. */
    private static final long WAKE_TIMEOUT_MS = 3_000L;

    private final AccessibilityService service;
    private final ProfileStore profiles;
    private final BottomScreenSleeper sleeper;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ThorControls-Screens");
        t.setDaemon(true);
        return t;
    });

    // Main thread only.
    private boolean startHeld;
    private long startDownAt;
    private boolean used;                         // a D-pad gesture happened during this hold
    private final Set<Integer> swallowUp = new HashSet<>();
    /** Our own re-sent Start press passes through untouched until then. */
    private long replayUntil;

    /** Settings > Button test: sees every button the service gets; gestures pause meanwhile. */
    interface Spy { void seen(KeyEvent event); }

    private static volatile Spy spy;

    static void watch(Spy s) { spy = s; }
    static void stopWatching() { spy = null; }

    ScreenMover(AccessibilityService service, ProfileStore profiles, BottomScreenSleeper sleeper) {
        this.service = service;
        this.profiles = profiles;
        this.sleeper = sleeper;
    }

    void stop() { worker.shutdownNow(); }

    // ------------------------------------------------------------ buttons

    /** From AccessibilityService.onKeyEvent. True = consume the event. Keep it fast. */
    boolean onKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int action = event.getAction();

        Spy s = spy;
        if (s != null) {
            KeyEvent copy = new KeyEvent(event);
            service.getMainExecutor().execute(() -> s.seen(copy));
            startHeld = false;
            return false;                               // pass everything through while testing
        }
        if (action == KeyEvent.ACTION_UP && swallowUp.remove(code)) return true;
        if (!profiles.screenGesturesEnabled()) {
            startHeld = false;
            return false;
        }
        if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD
                && SystemClock.uptimeMillis() < replayUntil) return false;   // our re-sent tap

        if (code == KeyEvent.KEYCODE_BUTTON_START) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    startHeld = true;
                    used = false;
                    startDownAt = SystemClock.uptimeMillis();
                }
                return true;
            }
            if (action == KeyEvent.ACTION_UP && startHeld) {
                startHeld = false;
                long held = SystemClock.uptimeMillis() - startDownAt;
                if (used) return true;                       // a move already happened
                if (held < HOLD_MS) replayStart();           // a normal Start press
                else run(this::swap, true);                   // hold and let go
                return true;
            }
            return true;
        }

        boolean dpad = code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_UP;
        if (dpad && startHeld) {                          // any D-pad press while Start is held
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                used = true;
                swallowUp.add(code);
                if (code == KeyEvent.KEYCODE_DPAD_DOWN) run(this::moveDown, true);
                else run(this::moveUp, false);
            }
            return true;
        }
        return false;
    }

    private void replayStart() {
        replayUntil = SystemClock.uptimeMillis() + 1_500L;
        worker.execute(RateController::sendStartPress);
    }

    // ------------------------------------------------------------ moves

    /**
     * Reads the screens on the main thread, then moves on the worker. A move
     * that puts an app on the bottom screen first switches that screen on if
     * it is off (top-only mode); a black "asleep" bottom screen is woken too.
     */
    private void run(Move move, boolean toBottom) {
        Display bottom = bottomDisplay();
        if (bottom == null || bottom.getState() != Display.STATE_ON) {
            if (!toBottom) return;                    // nothing on a switched-off screen to move up
            worker.execute(() -> {
                if (!RateController.turnBottomScreenOn()) return;
                long until = SystemClock.uptimeMillis() + WAKE_TIMEOUT_MS;
                while (SystemClock.uptimeMillis() < until) {
                    Display d = bottomDisplay();
                    if (d != null && d.getState() == Display.STATE_ON) {
                        sleepQuietly(300);            // let the screen settle
                        main.post(() -> runOnScreens(move));
                        return;
                    }
                    if (!sleepQuietly(100)) return;
                }
                Log.w(TAG, "Bottom screen did not come on; not moving");
            });
            return;
        }
        runOnScreens(move);
    }

    /** Both screens are on: find the front apps and move. Main thread. */
    private void runOnScreens(Move move) {
        Display bottom = bottomDisplay();
        if (bottom == null || bottom.getState() != Display.STATE_ON) return;
        Set<String> ignored = ignoredPackages();
        String topPkg = frontApp(Display.DEFAULT_DISPLAY, ignored);
        String bottomPkg = frontApp(bottom.getDisplayId(), ignored);
        int bottomId = bottom.getDisplayId();
        worker.execute(() -> {
            String list = RateController.taskList();
            if (list == null) return;
            List<RootTask> tasks = RootTask.parse(list);
            RootTask top = RootTask.find(tasks, Display.DEFAULT_DISPLAY, topPkg);
            RootTask low = RootTask.find(tasks, bottomId, bottomPkg);
            move.run(top, low, bottomId);
        });
    }

    private interface Move { void run(RootTask top, RootTask bottom, int bottomId); }

    private void swap(RootTask top, RootTask bottom, int bottomId) {
        if (top == null && bottom == null) return;
        if (top != null) wakeBottom();
        if (top != null) RateController.moveTask(top.id, bottomId);
        if (bottom != null) RateController.moveTask(bottom.id, Display.DEFAULT_DISPLAY);
        Log.i(TAG, "Screens swapped");
    }

    private void moveDown(RootTask top, RootTask bottom, int bottomId) {
        if (top == null) return;
        wakeBottom();
        RateController.moveTask(top.id, bottomId);
        Log.i(TAG, "Moved top app to the bottom screen");
    }

    private void moveUp(RootTask top, RootTask bottom, int bottomId) {
        if (bottom == null) return;
        RateController.moveTask(bottom.id, Display.DEFAULT_DISPLAY);
        Log.i(TAG, "Moved bottom app to the top screen");
    }

    /** Removes bottom screen sleep's black layer (main thread). */
    private void wakeBottom() {
        if (sleeper != null) main.post(sleeper::wake);
    }

    private static boolean sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // ------------------------------------------------------------ screens

    /** Package of the app actually shown in front on a display (not a launcher or system UI). */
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
                return ignored.contains(pkg) ? null : pkg;   // front window is a launcher: nothing to move
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read the screens", e);
        }
        return null;
    }

    /** Launchers (incl. the bottom screen's home) and system UI never move. */
    private Set<String> ignoredPackages() {
        Set<String> result = new HashSet<>();
        result.add("com.android.systemui");
        result.add("com.odin.dualscreen.assistant");
        result.add("com.odin.gameassistant");
        result.add("com.google.android.inputmethod.latin");
        PackageManager pm = service.getPackageManager();
        for (String category : new String[] { Intent.CATEGORY_HOME, Intent.CATEGORY_SECONDARY_HOME }) {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(category);
            for (ResolveInfo info : pm.queryIntentActivities(home, PackageManager.MATCH_ALL))
                if (info.activityInfo != null) result.add(info.activityInfo.packageName);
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

    /** One entry of "am stack list": a root task, its screen and the apps in it. */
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
                    current = new RootTask(Integer.parseInt(header.group(1)), Integer.parseInt(header.group(2)));
                    result.add(current);
                    continue;
                }
                if (current == null) continue;
                Matcher app = APP.matcher(line);
                while (app.find()) current.packages.add(app.group(1));
            }
            return result;
        }

        /** Front-most root task on the display holding the package (the list is front first). */
        static RootTask find(List<RootTask> tasks, int displayId, String pkg) {
            if (pkg == null) return null;
            for (RootTask task : tasks)
                if (task.displayId == displayId && task.packages.contains(pkg)) return task;
            return null;
        }
    }
}
