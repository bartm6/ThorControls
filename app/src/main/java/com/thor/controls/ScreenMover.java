package com.thor.controls;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.ActivityManager;
import android.content.Context;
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
import android.view.Gravity;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Button gestures for moving apps between the Thor's screens. The hold button
 * is Start or Back (Settings):
 *
 *   hold it (1.2 s, Settings) and let go   swap the top and bottom screens' front apps
 *   hold it + D-pad down (or A)            move the top screen's app to the bottom
 *   hold it + D-pad up (or Y)              move the bottom screen's app to the top
 *
 * Shorter presses are never touched: the game gets them as usual. Once the
 * hold time is reached, a tiny focused window takes the controller: the game
 * gets its press cancelled and no input until the button is let go. That
 * window also reads the D-pad, which the Thor reports as a joystick axis that
 * an accessibility service can't see.
 * One move runs at a time; a second after the last one, apps that didn't take
 * their new screen's size are nudged (moved over and back) so they resize.
 * The default launchers never move. With gestures off, button presses don't
 * pass through ThorControls at all (the key filter is switched off).
 */
final class ScreenMover {
    private static final String TAG = "ThorControls";
    private static final int THOR_BOTTOM_DISPLAY = 4;
    private static final int MOVE_DOWN_BUTTON = KeyEvent.KEYCODE_BUTTON_A;
    private static final int MOVE_UP_BUTTON = KeyEvent.KEYCODE_BUTTON_Y;
    /** How long to wait for a switched-off bottom screen to come on. */
    private static final long WAKE_TIMEOUT_MS = 3_000L;
    /** After a move, gestures wait this long for the app to resize. */
    private static final long SETTLE_MS = 400L;
    /** Sizes are checked once no move has happened for this long. */
    private static final long CHECK_AFTER_MS = 1_000L;
    /** After a move down, when to check that the bottom screen shows the app. */
    private static final long OVERLAY_CHECK_MS = 700L;
    /** AYN's panel reacting within this long after an unfamiliar key: that's the AYN button. */
    private static final long LEARN_WINDOW_MS = 1_000L;
    /** A wrongly sized app sits this long on the other screen before it moves back. */
    private static final long RESIZE_BOUNCE_MS = 400L;

    private final AccessibilityService service;
    private final ProfileStore profiles;
    private final BottomScreenSleeper sleeper;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable grab = this::grabController;
    private final Runnable checkSizes = this::checkSizes;
    private final Runnable showMovedApp = this::showMovedApp;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ThorControls-Screens");
        t.setDaemon(true);
        return t;
    });
    /** True while ThorControls holds the controller (the service ignores that window). */
    private static volatile boolean grabbing;

    // Main thread only.
    private boolean enabled;
    private int holdButton = ProfileStore.HOLD_START;
    private long holdMs = ProfileStore.DEFAULT_HOLD_MS;
    private boolean pressed;                      // the hold button is down
    private boolean held;                         // ...and has been for holdMs: a gesture
    private boolean used;                         // a move happened during this hold
    private final Set<Integer> swallowUp = new HashSet<>();
    private final List<View> grabbers = new ArrayList<>();
    private final List<WindowManager> grabberWindows = new ArrayList<>();
    private float hatY;
    private boolean moving;                       // a move is running on the worker
    private long settledAt;                       // no gestures before then (app resizing)
    private String movedDown;                     // app just moved to the bottom screen
    private int unknownKey;                       // learning the AYN button
    private long unknownKeyAt;
    private boolean aynPanelShown;
    /** Where and how big each moved app was before its last move (main thread). */
    private final Map<String, Front> placedBefore = new HashMap<>();

    static boolean isGrabbing() { return grabbing; }

    ScreenMover(AccessibilityService service, ProfileStore profiles, BottomScreenSleeper sleeper) {
        this.service = service;
        this.profiles = profiles;
        this.sleeper = sleeper;
        settingsChanged();
    }

    /**
     * Gestures on: buttons pass through the key filter and apps are made resizable, so they
     * fit the screen they move to. Off: neither, so nothing runs per button press.
     */
    void settingsChanged() {
        enabled = profiles.screenGesturesEnabled();
        holdButton = profiles.gestureButton();
        holdMs = profiles.gestureHoldMs();
        pressed = false;
        held = false;
        releaseController();
        AccessibilityServiceInfo info = service.getServiceInfo();
        if (info != null) {
            int flags = enabled ? info.flags | AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
                    : info.flags & ~AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS;
            if (flags != info.flags) {
                info.flags = flags;
                service.setServiceInfo(info);
            }
        }
        boolean fit = enabled;
        Context context = service.getApplicationContext();
        worker.execute(() -> {
            if (RateController.appsResizable(context) != fit) RateController.setAppsResizable(fit);
        });
    }

    void stop() {
        main.removeCallbacks(checkSizes);
        main.removeCallbacks(showMovedApp);
        releaseController();
        worker.shutdownNow();
    }

    // ------------------------------------------------------------ buttons

    /** From AccessibilityService.onKeyEvent. True = consume the event. Keep it fast. */
    boolean onKeyEvent(KeyEvent event) {
        if (!enabled) return false;
        int code = event.getKeyCode();
        int action = event.getAction();
        if (action == KeyEvent.ACTION_UP && swallowUp.remove(code)) return true;
        // Injected keys (e.g. the on-screen Back button) aren't the controller.
        if (event.getDeviceId() == KeyCharacterMap.VIRTUAL_KEYBOARD) return false;
        if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && !isFamiliar(code)) {
            noteUnknownKey(code);
            return false;
        }

        if (code == holdButton) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    pressed = true;
                    held = false;
                    used = false;
                    main.removeCallbacks(grab);
                    main.postDelayed(grab, holdMs);
                }
                return held;                              // short so far: the game gets it
            }
            if (action != KeyEvent.ACTION_UP) return held;
            pressed = false;
            main.removeCallbacks(grab);
            if (!held) return false;                      // a normal press, untouched
            held = false;
            releaseController();
            if (!used) run(this::swap, true);
            return true;
        }
        if (!held) return false;
        if (action == KeyEvent.ACTION_DOWN) {
            swallowUp.add(code);                          // nothing reaches the game meanwhile
            if (event.getRepeatCount() == 0) {
                if (code == MOVE_DOWN_BUTTON || code == KeyEvent.KEYCODE_DPAD_DOWN) gestureDown();
                else if (code == MOVE_UP_BUTTON || code == KeyEvent.KEYCODE_DPAD_UP) gestureUp();
            }
        }
        return true;
    }

    private void gestureDown() {
        used = true;
        run(this::moveDown, true);
    }

    private void gestureUp() {
        used = true;
        run(this::moveUp, false);
    }

    // ------------------------------------------------------------ taking the controller

    /**
     * Held long enough: a gesture. A tiny focused window on each screen takes all controller
     * input; the game loses focus, so Android cancels its press of the button.
     */
    private void grabController() {
        if (!pressed || !grabbers.isEmpty()) return;
        held = true;
        DisplayManager dm = service.getSystemService(DisplayManager.class);
        if (dm == null) return;
        hatY = 0f;
        grabbing = true;
        for (Display display : dm.getDisplays()) {
            if (display.getState() != Display.STATE_ON) continue;
            try {
                Context context = display.getDisplayId() == Display.DEFAULT_DISPLAY ? service
                        : service.createWindowContext(display,
                                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null);
                WindowManager wm = context.getSystemService(WindowManager.class);
                View view = grabWindow(context);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(1, 1,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                wm.addView(view, lp);
                grabbers.add(view);
                grabberWindows.add(wm);
                view.requestFocus();
            } catch (RuntimeException e) {
                Log.w(TAG, "Couldn't take the controller on display " + display.getDisplayId(), e);
            }
        }
    }

    /** Swallows all controller input and reads the D-pad (a joystick "hat" axis). */
    private View grabWindow(Context context) {
        View view = new View(context);
        view.setFocusable(true);
        view.setFocusableInTouchMode(true);
        view.setOnGenericMotionListener((v, e) -> {
            float y = e.getAxisValue(MotionEvent.AXIS_HAT_Y);
            if (held && y != hatY) {
                if (y > 0.5f && hatY <= 0.5f) gestureDown();
                else if (y < -0.5f && hatY >= -0.5f) gestureUp();
                hatY = y;
            }
            return true;
        });
        view.setOnKeyListener((v, keyCode, e) -> true);
        return view;
    }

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

    // ------------------------------------------------------------ moves

    private interface Move { void run(RootTask top, RootTask bottom, int bottomId); }

    /**
     * Reads the screens on the main thread, then moves on the worker. One move at a time: a
     * gesture during a move (or right after, while the app resizes) is dropped, so spamming
     * can't pile up moves. Moving an app to a switched-off bottom screen switches it on first;
     * a black "asleep" one is woken.
     */
    private void run(Move move, boolean toBottom) {
        if (moving || SystemClock.uptimeMillis() < settledAt) return;
        Display bottom = bottomDisplay();
        if (bottom != null && bottom.getState() == Display.STATE_ON) {
            runOnScreens(move, toBottom);
            return;
        }
        if (!toBottom) return;                            // nothing on a screen that's off
        moving = true;
        worker.execute(() -> {
            boolean on = false;
            if (RateController.turnBottomScreenOn()) {
                long until = SystemClock.uptimeMillis() + WAKE_TIMEOUT_MS;
                while (SystemClock.uptimeMillis() < until && !on) {
                    Display d = bottomDisplay();
                    on = d != null && d.getState() == Display.STATE_ON;
                    if (!sleepQuietly(on ? 300 : 100)) break;   // on: let it settle
                }
            }
            boolean ready = on;
            main.post(() -> {
                moving = false;
                if (ready) runOnScreens(move, true);
            });
        });
    }

    /** Both screens are on: find the front apps and move them. Main thread. */
    private void runOnScreens(Move move, boolean topGoesDown) {
        Display bottom = bottomDisplay();
        if (bottom == null || bottom.getState() != Display.STATE_ON) return;
        int bottomId = bottom.getDisplayId();
        Set<String> launchers = defaultLaunchers();
        Front topApp = frontApp(Display.DEFAULT_DISPLAY, launchers);
        Front bottomApp = frontApp(bottomId, launchers);
        if (topApp == null && bottomApp == null) return;
        if (topApp != null) placedBefore.put(topApp.pkg, topApp);
        if (bottomApp != null) placedBefore.put(bottomApp.pkg, bottomApp);
        movedDown = topGoesDown && topApp != null ? topApp.pkg : null;
        moving = true;
        worker.execute(() -> {
            // Android moves apps by task number: find them in its task list (AYN's bridge).
            String list = RateController.taskList();
            if (list != null) {
                List<RootTask> tasks = RootTask.parse(list);
                move.run(RootTask.find(tasks, Display.DEFAULT_DISPLAY, topApp == null ? null : topApp.pkg),
                        RootTask.find(tasks, bottomId, bottomApp == null ? null : bottomApp.pkg), bottomId);
            }
            main.post(this::moveDone);
        });
    }

    /** Main thread. Gestures wait for the app to resize; sizes are checked once things are quiet. */
    private void moveDone() {
        moving = false;
        settledAt = SystemClock.uptimeMillis() + SETTLE_MS;
        if (movedDown != null) {
            main.removeCallbacks(showMovedApp);
            main.postDelayed(showMovedApp, OVERLAY_CHECK_MS);
        }
        main.removeCallbacks(checkSizes);
        main.postDelayed(checkSizes, CHECK_AFTER_MS);
    }

    /**
     * A second after the last move: an app that kept the size it had on its old screen (or is
     * bigger than its new one) is moved over and straight back, which makes it resize. Once.
     */
    private void checkSizes() {
        if (moving || placedBefore.isEmpty()) return;
        Display bottom = bottomDisplay();
        Map<String, Front> before = new HashMap<>(placedBefore);
        placedBefore.clear();
        if (bottom == null || bottom.getState() != Display.STATE_ON) return;
        int bottomId = bottom.getDisplayId();
        Set<String> launchers = defaultLaunchers();
        List<Front> wrong = new ArrayList<>();
        for (int displayId : new int[] { Display.DEFAULT_DISPLAY, bottomId }) {
            Front now = frontApp(displayId, launchers);
            Front was = now == null ? null : before.get(now.pkg);
            if (was == null || was.displayId == displayId) continue;   // didn't move
            Point screen = new Point();
            Display display = displayId == bottomId ? bottom
                    : service.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
            if (display == null) continue;
            display.getRealSize(screen);
            boolean keptOldSize = now.bounds.width() == was.bounds.width()
                    && now.bounds.height() == was.bounds.height();
            boolean tooBig = now.bounds.width() > screen.x || now.bounds.height() > screen.y;
            if (keptOldSize || tooBig) wrong.add(now);
        }
        if (wrong.isEmpty()) return;
        moving = true;
        worker.execute(() -> {
            String list = RateController.taskList();
            if (list != null) {
                List<RootTask> tasks = RootTask.parse(list);
                for (Front app : wrong) {
                    RootTask task = RootTask.find(tasks, app.displayId, app.pkg);
                    if (task == null) continue;
                    int other = app.displayId == Display.DEFAULT_DISPLAY ? bottomId : Display.DEFAULT_DISPLAY;
                    if (RateController.moveTask(task.id, other) && sleepQuietly(RESIZE_BOUNCE_MS))
                        RateController.moveTask(task.id, app.displayId);
                }
            }
            main.post(() -> {
                moving = false;
                settledAt = SystemClock.uptimeMillis() + SETTLE_MS;
            });
        });
    }

    /**
     * The app just moved to the bottom screen should be what it shows. If AYN's own panel
     * (Game Assistant: rates, temperatures) is in front of it: an AYN screen in a task of its
     * own is put behind the app; AYN's floating panel is closed the way the AYN button does
     * it (that button's key, once ThorControls has seen it toggle the panel).
     */
    private void showMovedApp() {
        String pkg = movedDown;
        movedDown = null;
        Display bottom = bottomDisplay();
        if (pkg == null || moving || bottom == null || bottom.getState() != Display.STATE_ON) return;
        int bottomId = bottom.getDisplayId();
        AccessibilityWindowInfo ayn = aynWindowAbove(bottomId, pkg);
        if (ayn == null) return;
        if (ayn.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
            worker.execute(() -> {
                String list = RateController.taskList();
                RootTask task = list == null ? null : RootTask.find(RootTask.parse(list), bottomId, pkg);
                ActivityManager am = service.getSystemService(ActivityManager.class);
                if (task == null || am == null) return;
                try {
                    am.moveTaskToFront(task.frontTaskId(), 0);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Couldn't bring " + pkg + " to the front", e);
                }
            });
        } else {
            int key = profiles.aynKey();
            if (key > 0) worker.execute(() -> RateController.pressKey(key));
        }
    }

    /** An AYN window in front of the app on that display (windows come front first), or null. */
    private AccessibilityWindowInfo aynWindowAbove(int displayId, String pkg) {
        try {
            List<AccessibilityWindowInfo> windows = service.getWindowsOnAllDisplays().get(displayId);
            if (windows == null) return null;
            for (AccessibilityWindowInfo window : windows) {
                String owner = packageOf(window);
                if (owner == null) continue;
                if (owner.equals(pkg)) return null;           // the app is in front
                if (isAyn(owner)) return window;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read the screens", e);
        }
        return null;
    }

    private static String packageOf(AccessibilityWindowInfo window) {
        AccessibilityNodeInfo root = window.getRoot();
        return root == null || root.getPackageName() == null ? null : root.getPackageName().toString();
    }

    private static boolean isAyn(String pkg) {
        return pkg.startsWith("com.odin.") || pkg.startsWith("com.ayn.");
    }

    // ------------------------------------------------------------ learning the AYN button

    /**
     * The AYN button's key code isn't known up front. When an unfamiliar key is pressed and
     * AYN's panel appears or disappears right after, that key is the AYN button: remembered.
     * Costs nothing until such a key is pressed.
     */
    private void noteUnknownKey(int code) {
        if (profiles.aynKey() > 0) return;
        unknownKey = code;
        unknownKeyAt = SystemClock.uptimeMillis();
        aynPanelShown = aynPanelShown();
    }

    /** From the service on every TYPE_WINDOWS_CHANGED. Main thread; returns at once normally. */
    void onWindowsChanged() {
        if (unknownKey <= 0 || SystemClock.uptimeMillis() - unknownKeyAt > LEARN_WINDOW_MS) return;
        if (aynPanelShown() != aynPanelShown) {
            profiles.setAynKey(unknownKey);
            unknownKey = 0;
        }
    }

    private boolean aynPanelShown() {
        try {
            SparseArray<List<AccessibilityWindowInfo>> all = service.getWindowsOnAllDisplays();
            for (int i = 0; i < all.size(); i++)
                for (AccessibilityWindowInfo window : all.valueAt(i)) {
                    String owner = packageOf(window);
                    if (owner != null && isAyn(owner)
                            && window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) return true;
                }
        } catch (RuntimeException ignored) {
            // No windows: treat as not shown.
        }
        return false;
    }

    private static boolean isFamiliar(int code) {
        return KeyEvent.isGamepadButton(code) || code == KeyEvent.KEYCODE_BACK
                || (code >= KeyEvent.KEYCODE_DPAD_UP && code <= KeyEvent.KEYCODE_DPAD_CENTER)
                || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_POWER;
    }

    private void swap(RootTask top, RootTask bottom, int bottomId) {
        if (top != null) {
            wakeBottom();
            RateController.moveTask(top.id, bottomId);
        }
        if (bottom != null) RateController.moveTask(bottom.id, Display.DEFAULT_DISPLAY);
    }

    private void moveDown(RootTask top, RootTask bottom, int bottomId) {
        if (top == null) return;
        wakeBottom();
        RateController.moveTask(top.id, bottomId);
    }

    private void moveUp(RootTask top, RootTask bottom, int bottomId) {
        if (bottom != null) RateController.moveTask(bottom.id, Display.DEFAULT_DISPLAY);
    }

    /** Removes bottom screen sleep's black layer. */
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

    /** The app in front on a screen: its package, screen and window size. */
    private static final class Front {
        final String pkg;
        final int displayId;
        final Rect bounds;

        Front(String pkg, int displayId, Rect bounds) {
            this.pkg = pkg;
            this.displayId = displayId;
            this.bounds = bounds;
        }
    }

    /** The front app on a display, or null if that is a launcher or system UI. Main thread. */
    private Front frontApp(int displayId, Set<String> launchers) {
        try {
            SparseArray<List<AccessibilityWindowInfo>> all = service.getWindowsOnAllDisplays();
            List<AccessibilityWindowInfo> windows = all.get(displayId);
            if (windows == null) return null;
            for (AccessibilityWindowInfo window : windows) {
                if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null || root.getPackageName() == null) continue;
                String pkg = root.getPackageName().toString();
                if (launchers.contains(pkg)) return null;         // only the launcher: nothing to move
                if (passesOver(pkg)) continue;                   // AYN's panel etc.: the app is below
                Rect bounds = new Rect();
                window.getBoundsInScreen(bounds);
                return new Front(pkg, displayId, bounds);
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not read the screens", e);
        }
        return null;
    }

    /** The default launchers (top and bottom screen): never moved, and nothing is behind them. */
    private Set<String> defaultLaunchers() {
        Set<String> result = new HashSet<>();
        // Only the default launchers: other apps that can be a launcher (ES-DE…) still move.
        PackageManager pm = service.getPackageManager();
        for (String category : new String[] { Intent.CATEGORY_HOME, Intent.CATEGORY_SECONDARY_HOME }) {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(category);
            ResolveInfo info = pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && info.activityInfo != null && !"android".equals(info.activityInfo.packageName))
                result.add(info.activityInfo.packageName);   // "android" = no default picked yet
        }
        return result;
    }

    /** System UI, the keyboard and AYN's panels sit over apps: never moved, looked past. */
    private static boolean passesOver(String pkg) {
        return isAyn(pkg) || pkg.equals("com.android.systemui")
                || pkg.equals("com.google.android.inputmethod.latin");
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

    /** One entry of "am stack list": a root task, its screen, its kind and the apps in it. */
    static final class RootTask {
        private static final Pattern HEADER =
                Pattern.compile("^\\s*(?:RootTask|Stack) id=(\\d+)\\b.*?\\bdisplayId=(\\d+)");
        private static final Pattern TYPE = Pattern.compile("mActivityType=(\\w+)");
        private static final Pattern TASK = Pattern.compile("taskId=(\\d+): ");
        private static final Pattern APP =
                Pattern.compile("(?:taskId=\\d+: |topActivity=ComponentInfo\\{)([A-Za-z0-9_.]+)/");

        final int id;
        final int displayId;
        String type = "standard";   // home, recents, assistant… never move
        int leafTaskId = -1;        // the task inside it (usually the same number)
        final List<String> packages = new ArrayList<>();

        RootTask(int id, int displayId) {
            this.id = id;
            this.displayId = displayId;
        }

        int frontTaskId() { return leafTaskId > 0 ? leafTaskId : id; }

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
                if (current.leafTaskId < 0) {
                    Matcher task = TASK.matcher(line);
                    if (task.find()) current.leafTaskId = Integer.parseInt(task.group(1));
                }
                Matcher app = APP.matcher(line);
                while (app.find()) current.packages.add(app.group(1));
            }
            return result;
        }

        /** Front-most movable root task on the display holding the package (the list is front first). */
        static RootTask find(List<RootTask> tasks, int displayId, String pkg) {
            if (pkg == null) return null;
            for (RootTask task : tasks)
                if (task.displayId == displayId && task.movable() && task.packages.contains(pkg)) return task;
            return null;
        }
    }
}
