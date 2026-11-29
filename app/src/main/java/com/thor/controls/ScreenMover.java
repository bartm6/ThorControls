package com.thor.controls;

import android.accessibilityservice.AccessibilityService;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;
import android.view.KeyCharacterMap;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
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
 *   hold Start + D-pad down (or A)  move the top screen's app to the bottom
 *   hold Start + D-pad up (or Y)    move the bottom screen's app to the top
 *
 * While Start is held (after 0.2 s), ThorControls takes the controller: a
 * tiny focused window receives all controller input, so nothing reaches the
 * game until Start is let go. That window also reads the D-pad, which the
 * Thor reports as a joystick axis (an accessibility service only sees buttons
 * on Android 13). A quick Start tap never takes the controller.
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
    /** Holding Start this long takes the controller (a tap stays a tap). */
    private static final long GRAB_MS = 200L;
    /** After a move, how long apps get to resize before the size check in the report. */
    private static final long FIT_CHECK_MS = 1_500L;
    private static final int THOR_BOTTOM_DISPLAY = 4;
    /** Bottom and top face buttons in the Thor's Xbox-style layout. */
    static final int MOVE_DOWN_BUTTON = KeyEvent.KEYCODE_BUTTON_A;
    static final int MOVE_UP_BUTTON = KeyEvent.KEYCODE_BUTTON_Y;
    /** How long to wait for a switched-off bottom screen to come on. */
    private static final long WAKE_TIMEOUT_MS = 3_000L;

    private final AccessibilityService service;
    private final ProfileStore profiles;
    private final BottomScreenSleeper sleeper;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable grab = this::grabController;
    /** Controller-grab windows, one per screen (whichever has controller focus). Main thread. */
    private final List<View> grabbers = new ArrayList<>();
    private final List<WindowManager> grabberWindows = new ArrayList<>();
    private float hatY;                           // main thread only
    private boolean sawHat;                       // main thread only
    /** True while ThorControls holds the controller (the service ignores that window). */
    private static volatile boolean grabbing;

    static boolean isGrabbing() { return grabbing; }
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

    /** What happened during the last gesture, step by step (Settings > Last gesture). */
    private static volatile String lastReport = "No gesture yet.";

    static String lastReport() { return lastReport; }

    private static void report(String text) {
        lastReport = text;
        Log.i(TAG, "Gesture: " + text.replace('\n', ' '));
    }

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

    void stop() {
        releaseController();
        worker.shutdownNow();
    }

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
            releaseController();
            return false;                               // pass everything through while testing
        }
        if (action == KeyEvent.ACTION_UP && swallowUp.remove(code)) return true;
        if (!profiles.screenGesturesEnabled()) {
            startHeld = false;
            releaseController();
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
                    main.removeCallbacks(grab);
                    main.postDelayed(grab, GRAB_MS);
                }
                return true;
            }
            if (action == KeyEvent.ACTION_UP && startHeld) {
                startHeld = false;
                releaseController();
                long held = SystemClock.uptimeMillis() - startDownAt;
                if (used) return true;                       // a move already happened
                if (held < HOLD_MS) replayStart();           // a normal Start press
                else run(this::swap, true, "Swap (Start held " + held + " ms)");
                return true;
            }
            return true;
        }

        boolean down = code == MOVE_DOWN_BUTTON || code == KeyEvent.KEYCODE_DPAD_DOWN;
        boolean up = code == MOVE_UP_BUTTON || code == KeyEvent.KEYCODE_DPAD_UP;
        if ((down || up) && startHeld) {                  // pressed while Start is held
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                used = true;
                swallowUp.add(code);
                if (down) run(this::moveDown, true, "Move down");
                else run(this::moveUp, false, "Move up");
            }
            return true;
        }
        if (startHeld) {                                  // nothing else reaches the game meanwhile
            if (action == KeyEvent.ACTION_DOWN) swallowUp.add(code);
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------ taking the controller

    /**
     * Start is still held: put a tiny focused window in front of the game, so
     * the D-pad (a joystick axis) and every other input come to us instead.
     */
    private void grabController() {
        if (!startHeld || !grabbers.isEmpty()) return;
        hatY = 0f;
        sawHat = false;
        grabbing = true;
        DisplayManager dm = service.getSystemService(DisplayManager.class);
        if (dm == null) return;
        for (Display display : dm.getDisplays()) {
            if (display.getState() != Display.STATE_ON) continue;
            try {
                android.content.Context context = display.getDisplayId() == Display.DEFAULT_DISPLAY
                        ? service : service.createWindowContext(display,
                                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
                WindowManager wm = context.getSystemService(WindowManager.class);
                View view = grabWindow(context);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.setTitle("ThorControls controller grab");
                wm.addView(view, lp);
                grabbers.add(view);
                grabberWindows.add(wm);
                view.requestFocus();
            } catch (RuntimeException e) {
                Log.w(TAG, "Couldn't take the controller on display " + display.getDisplayId(), e);
            }
        }
    }

    /** A tiny focusable window that swallows all controller input and reads the D-pad. */
    private View grabWindow(android.content.Context context) {
        View view = new View(context);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setOnGenericMotionListener((v, e) -> {
            float y = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            if (startHeld && y != hatY) {
                sawHat = true;
                if (y > 0.5f && hatY <= 0.5f) {
                    used = true;
                    run(this::moveDown, true, "Move down (D-pad)");
                } else if (y < -0.5f && hatY >= -0.5f) {
                    used = true;
                    run(this::moveUp, false, "Move up (D-pad)");
                }
                hatY = y;
            }
            return true;                                  // the game gets no stick or D-pad input
        });
        view.setOnKeyListener((v, keyCode, e) -> true);   // nor any other button
        return view;
    }

    /** Start let go: hand the controller back to the game. */
    private void releaseController() {
        main.removeCallbacks(grab);
        for (int i = 0; i < grabbers.size(); i++) {
            try {
                grabberWindows.get(i).removeViewImmediate(grabbers.get(i));
            } catch (RuntimeException ignored) {
                // Already gone with its display.
            }
        }
        grabbers.clear();
        grabberWindows.clear();
        // Let the focus change settle before the service listens to us again.
        main.postDelayed(() -> { if (grabbers.isEmpty()) grabbing = false; }, 300);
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
    private void run(Move move, boolean toBottom, String what) {
        Display bottom = bottomDisplay();
        if (bottom == null || bottom.getState() != Display.STATE_ON) {
            if (!toBottom) {
                report(what + "\nBottom screen is off: nothing to move up.");
                return;
            }
            worker.execute(() -> {
                if (!RateController.turnBottomScreenOn()) {
                    report(what + "\nCouldn't switch the bottom screen on (bridge).");
                    return;
                }
                long until = SystemClock.uptimeMillis() + WAKE_TIMEOUT_MS;
                while (SystemClock.uptimeMillis() < until) {
                    Display d = bottomDisplay();
                    if (d != null && d.getState() == Display.STATE_ON) {
                        sleepQuietly(300);            // let the screen settle
                        main.post(() -> runOnScreens(move, what));
                        return;
                    }
                    if (!sleepQuietly(100)) return;
                }
                report(what + "\nThe bottom screen didn't come on within 3 s.");
            });
            return;
        }
        runOnScreens(move, what);
    }

    /** Both screens are on: find the front apps and move. Main thread. */
    private void runOnScreens(Move move, String what) {
        Display bottom = bottomDisplay();
        if (bottom == null || bottom.getState() != Display.STATE_ON) return;
        Set<String> ignored = ignoredPackages();
        String topApp = frontApp(Display.DEFAULT_DISPLAY, ignored);
        String bottomApp = frontApp(bottom.getDisplayId(), ignored);
        int bottomId = bottom.getDisplayId();
        String controller = grabbers.isEmpty() ? "not taken" : "taken on " + grabbers.size()
                + " screen(s), D-pad " + (sawHat ? "seen" : "not seen");
        worker.execute(() -> {
            StringBuilder r = new StringBuilder(what)
                    .append("\nController: ").append(controller)
                    .append("\nTop app: ").append(topApp == null ? "none (launcher)" : topApp)
                    .append("\nBottom app (display ").append(bottomId).append("): ")
                    .append(bottomApp == null ? "none (launcher)" : bottomApp);
            RootTask top = null;
            RootTask low = null;
            if (topApp != null || bottomApp != null) {
                // Android moves apps by task number: look them up in its task list (AYN's bridge).
                String list = RateController.taskList();
                if (list == null) {
                    report(r.append("\nTask list: no answer from AYN's bridge").toString());
                    return;
                }
                List<RootTask> tasks = RootTask.parse(list);
                r.append("\nTask list: ").append(tasks.size()).append(" root tasks");
                for (int i = 0; i < Math.min(6, tasks.size()); i++) {
                    RootTask t = tasks.get(i);
                    r.append("\n  ").append(t.id).append(" on ").append(t.displayId)
                            .append(" (").append(t.type).append("): ").append(t.packages);
                }
                if (tasks.isEmpty()) {
                    String head = list.trim();
                    r.append("\nList starts with: ").append(head.isEmpty() ? "(empty)"
                            : head.substring(0, Math.min(200, head.length())));
                }
                top = RootTask.find(tasks, Display.DEFAULT_DISPLAY, topApp);
                low = RootTask.find(tasks, bottomId, bottomApp);
            }
            r.append("\nTop task: ").append(top == null ? "none" : top.id)
                    .append(", bottom task: ").append(low == null ? "none" : low.id);
            String result = move.run(top, low, bottomId);
            report(r.append("\nResult: ").append(result).toString());
            main.postDelayed(() -> reportFit(r, topApp, bottomApp), FIT_CHECK_MS);
        });
    }

    /** Adds to the report whether each moved app took its new screen's size. Main thread. */
    private void reportFit(StringBuilder r, String... packages) {
        DisplayManager dm = service.getSystemService(DisplayManager.class);
        SparseArray<List<AccessibilityWindowInfo>> all;
        try {
            all = service.getWindowsOnAllDisplays();
        } catch (RuntimeException e) {
            return;
        }
        for (String pkg : packages) {
            if (pkg == null) continue;
            for (int i = 0; i < all.size(); i++) {
                Rect window = windowOf(all.valueAt(i), pkg);
                Display display = dm == null ? null : dm.getDisplay(all.keyAt(i));
                if (window == null || display == null) continue;
                Point screen = new Point();
                display.getRealSize(screen);
                boolean fits = window.width() == screen.x;
                r.append("\nSize of ").append(pkg).append(": ").append(window.width()).append('x')
                        .append(window.height()).append(" on a ").append(screen.x).append('x')
                        .append(screen.y).append(" screen").append(fits ? " (fits)" : " (kept its old size)");
                break;
            }
        }
        report(r.toString());
    }

    private static Rect windowOf(List<AccessibilityWindowInfo> windows, String pkg) {
        for (AccessibilityWindowInfo window : windows) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || root.getPackageName() == null) continue;
            if (!pkg.contentEquals(root.getPackageName())) continue;
            Rect bounds = new Rect();
            window.getBoundsInScreen(bounds);
            return bounds;
        }
        return null;
    }

    /** Returns a short result for the report. */
    private interface Move { String run(RootTask top, RootTask bottom, int bottomId); }

    private String swap(RootTask top, RootTask bottom, int bottomId) {
        if (top == null && bottom == null) return "nothing to move";
        if (top != null) wakeBottom();
        boolean down = top == null || RateController.moveTask(top.id, bottomId);
        boolean up = bottom == null || RateController.moveTask(bottom.id, Display.DEFAULT_DISPLAY);
        return "swap " + (down && up ? "done" : "failed (down " + down + ", up " + up + ")");
    }

    private String moveDown(RootTask top, RootTask bottom, int bottomId) {
        if (top == null) return "no top app to move";
        wakeBottom();
        return RateController.moveTask(top.id, bottomId) ? "moved down" : "move failed";
    }

    private String moveUp(RootTask top, RootTask bottom, int bottomId) {
        if (bottom == null) return "no bottom app to move";
        return RateController.moveTask(bottom.id, Display.DEFAULT_DISPLAY) ? "moved up" : "move failed";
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

    /** The front app on a display (not a launcher or system UI), or null. */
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
                if (ignored.contains(pkg)) return null;   // front window is a launcher: nothing to move
                return pkg;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read the screens", e);
        }
        return null;
    }

    /** The default launchers (top and bottom screen) and system UI never move. */
    private Set<String> ignoredPackages() {
        Set<String> result = new HashSet<>();
        result.add("com.android.systemui");
        result.add("com.odin.dualscreen.assistant");
        result.add("com.odin.gameassistant");
        result.add("com.google.android.inputmethod.latin");
        PackageManager pm = service.getPackageManager();
        // Only the default launchers: other apps that can be a launcher (ES-DE…) still move.
        for (String category : new String[] { Intent.CATEGORY_HOME, Intent.CATEGORY_SECONDARY_HOME }) {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(category);
            ResolveInfo info = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && info.activityInfo != null && !"android".equals(info.activityInfo.packageName))
                result.add(info.activityInfo.packageName);   // "android" = no default picked yet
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

        private static final Pattern TYPE = Pattern.compile("mActivityType=(\\w+)");

        final int id;
        final int displayId;
        String type = "standard";   // home, recents, assistant… never move
        final List<String> packages = new ArrayList<>();

        RootTask(int id, int displayId) {
            this.id = id;
            this.displayId = displayId;
        }

        /** Only normal apps move; launchers and system screens stay where they are. */
        boolean movable() {
            return "standard".equals(type) || "undefined".equals(type);
        }

        static List<RootTask> parse(String text) {
            List<RootTask> result = new ArrayList<>();
            RootTask current = null;
            for (String line : text.split("[\r\n\t]+")) {
                Matcher header = HEADER.matcher(line);
                if (header.find()) {
                    current = new RootTask(Integer.parseInt(header.group(1)), Integer.parseInt(header.group(2)));
                    result.add(current);
                    continue;
                }
                if (current == null) continue;
                if (current.packages.isEmpty()) {
                    Matcher type = TYPE.matcher(line);
                    if (type.find()) current.type = type.group(1);
                }
                Matcher app = APP.matcher(line);
                while (app.find()) current.packages.add(app.group(1));
            }
            return result;
        }

        /** Front-most root task on the display holding the package (the list is front first). */
        static RootTask find(List<RootTask> tasks, int displayId, String pkg) {
            if (pkg == null) return null;
            for (RootTask task : tasks)
                if (task.displayId == displayId && task.movable() && task.packages.contains(pkg)) return task;
            return null;
        }
    }
}
