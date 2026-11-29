package com.thor.controls;

import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Display;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Sets the Thor's refresh rate. Deliberately small (v1.0.12).
 *
 * One rule: min/peak_refresh_rate are only written while BOTH screens are on
 * and settled, because these settings apply to both panels and writing them
 * while the 60 Hz lower panel is off can leave it black. In top-only mode the
 * lower screen is switched on for the write and switched off again afterwards
 * (the proven v1.0.4 behaviour). To keep that to one wake per real change: the
 * target must hold 1.5 s first (passing screens don't count), the lower screen
 * stays on 3 s so a quick follow-up change reuses it. Every screen change still
 * restarts the 2 s settle time before a write (writing sooner can leave the
 * lower screen black). Nothing else: no key presses, no overlays.
 *
 * Everything runs on one background thread; public methods only post to it.
 */
final class RateController {
    private static final String TAG = "ThorControls";
    private static final String MIN = "min_refresh_rate";
    private static final String PEAK = "peak_refresh_rate";
    static final String DUAL_SCREEN_MODE = "dual_screen_display_mode";
    private static final int MODE_BOTH = 0;
    private static final int MODE_TOP_ONLY = 1;

    /** A new target is applied once it has been stable this long. */
    private static final long SWITCH_DELAY_MS = 500L;
    /** No writes for this long after any screen/mode change. */
    private static final long SETTLE_MS = 2000L;
    /** While waiting for a woken lower screen, check again this often. */
    private static final long RETRY_MS = 1000L;
    /** Give up waiting for the lower screen after this long. */
    private static final long WAKE_TIMEOUT_MS = 8000L;
    /** Keep a woken lower screen on this long after the write, so a quick follow-up
     *  change (e.g. an emulator's menu, then its game) reuses the same wake. */
    private static final long RESTORE_DELAY_MS = 3000L;
    /** In top-only mode a target must hold this long before the lower screen is woken,
     *  so passing screens (launcher, splash) never cause a wake. */
    private static final long WAKE_STABLE_MS = 1500L;


    // Same keys as v1.0.4 so an update keeps its state.
    private static final String OWNED = "controller.owned";
    private static final String OWNED_HZ = "controller.ownedHz";
    private static final String BASE_MIN = "controller.baselineMin";
    private static final String BASE_PEAK = "controller.baselinePeak";
    private static final String WOKE_AT = "controller.temporaryBottomWakeAt";

    private final Context context;
    private final ContentResolver resolver;
    private final SharedPreferences prefs;
    private final Handler worker;
    private final Runnable apply = this::apply;
    private final Runnable restoreBottom = this::restoreBottom;

    private volatile int target;
    /** A target that failed (write rejected / screen never came on). Not retried
     * until a different target is requested, so failures can never loop. */
    private volatile int failedTarget = -1;
    private volatile long settleUntil;
    private volatile long targetSince;
    // Worker thread only.
    private boolean wokeBottom;
    private long wokeAt;

    RateController(Context context) {
        this.context = context.getApplicationContext();
        this.resolver = this.context.getContentResolver();
        this.prefs = new ProfileStore(context).preferences();
        HandlerThread thread = new HandlerThread("ThorControls-Rate");
        thread.start();
        this.worker = new Handler(thread.getLooper());
        postponeDisplayChanges();
        worker.post(this::recoverAfterRestart);
    }

    // ---------------------------------------------------------------- API

    void onTargetChanged(int hz) {
        if (hz != 0 && hz != 60 && hz != 120) return;
        if (hz != target) {
            failedTarget = -1;
            targetSince = SystemClock.uptimeMillis();
        }
        target = hz;
        worker.removeCallbacks(apply);
        worker.postDelayed(apply, SWITCH_DELAY_MS);
    }

    void relinquish() { onTargetChanged(0); }

    /** Called by the service on screen on/off and display-mode changes. */
    void postponeDisplayChanges() {
        settleUntil = SystemClock.uptimeMillis() + SETTLE_MS;
    }

    /** Called after screen-on; lets a pending switch finish. */
    void resumeTemporaryRestore() {
        worker.removeCallbacks(apply);
        worker.post(apply);
    }

    /** Service is going away: release the override if it can be done safely now. */
    void onServiceStopping() {
        CountDownLatch done = new CountDownLatch(1);
        worker.removeCallbacks(apply);
        worker.post(() -> {
            try {
                target = 0;
                if (bothScreensReady()) apply();
                if (wokeBottom) restoreBottom();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    boolean canWrite() { return Settings.System.canWrite(context); }

    // ---------------------------------------------------- worker thread

    private void apply() {
        if (!canWrite()) return;
        int hz = target;
        if (hz == failedTarget) { done(); return; }
        String curMin = read(MIN);
        String curPeak = read(PEAK);

        // A manual change in AYN's control center ends our override.
        boolean owned = prefs.getBoolean(OWNED, false);
        if (owned && !isOurs(curMin, curPeak, prefs.getInt(OWNED_HZ, 0))) {
            Log.i(TAG, "Rate changed outside the app; leaving it alone");
            prefs.edit().putBoolean(OWNED, false).remove(OWNED_HZ)
                    .remove(BASE_MIN).remove(BASE_PEAK).commit();
            owned = false;
        }

        String wantMin;
        String wantPeak;
        if (hz == 0) {
            if (!owned) { done(); return; }          // nothing of ours to undo
            wantMin = prefs.getString(BASE_MIN, null);
            wantPeak = prefs.getString(BASE_PEAK, null);
        } else {
            wantMin = wantPeak = hz == 120 ? "120.00001" : "60.0";
        }
        if (same(curMin, wantMin) && same(curPeak, wantPeak)) {
            if (hz != 0 && owned) prefs.edit().putInt(OWNED_HZ, hz).commit();
            done();
            return;
        }

        if (!topScreenOn()) return;                  // screen-on event retries

        if (!bothScreensReady()) {
            int mode = displayMode();
            if (mode == MODE_TOP_ONLY && !wokeBottom) {
                long wait = targetSince + WAKE_STABLE_MS - SystemClock.uptimeMillis();
                if (wait > 0) {                      // not settled yet: no wake for passing screens
                    worker.removeCallbacks(apply);
                    worker.postDelayed(apply, wait);
                    return;
                }
                if (!wakeBottom()) { failedTarget = hz; return; }
            } else if (wokeBottom && SystemClock.uptimeMillis() - wokeAt > WAKE_TIMEOUT_MS) {
                Log.w(TAG, "Lower screen did not come on; giving up this switch");
                failedTarget = hz;
                restoreBottom();
                return;
            } else if (!wokeBottom) {
                // Lower screen off some other way (e.g. AYN button long-press):
                // wait until it is on again; the service retries then.
                Log.i(TAG, "Waiting for the lower screen (mode " + mode + ")");
                return;
            }
            worker.removeCallbacks(apply);
            worker.postDelayed(apply, RETRY_MS);
            return;
        }

        // Both screens on and settled: write.
        if (hz != 0 && !owned) {
            prefs.edit().putString(BASE_MIN, curMin).putString(BASE_PEAK, curPeak).commit();
        }
        long started = SystemClock.uptimeMillis();
        boolean ok = writePair(wantMin, wantPeak, curMin, curPeak);
        if (ok && hz != 0) {
            prefs.edit().putBoolean(OWNED, true).putInt(OWNED_HZ, hz).commit();
        } else if (ok) {
            prefs.edit().putBoolean(OWNED, false).remove(OWNED_HZ)
                    .remove(BASE_MIN).remove(BASE_PEAK).commit();
        }
        if (!ok) failedTarget = hz;
        Log.i(TAG, String.format(Locale.ROOT, "%s %s in %d ms",
                hz == 0 ? "Restored manual rate" : "Set " + hz + " Hz",
                ok ? "ok" : "FAILED", SystemClock.uptimeMillis() - started));
        done();
    }

    /** After a switch: switch a lower screen we turned on back off. */
    private void done() {
        if (!wokeBottom) return;
        worker.removeCallbacks(restoreBottom);
        worker.postDelayed(restoreBottom, RESTORE_DELAY_MS);
    }

    private boolean wakeBottom() {
        if (!ThorBridge.run("settings put system " + DUAL_SCREEN_MODE + " " + MODE_BOTH)) {
            Log.w(TAG, "Could not turn the lower screen on");
            return false;
        }
        Log.i(TAG, "Lower screen on for the switch");
        wokeBottom = true;
        wokeAt = SystemClock.uptimeMillis();
        prefs.edit().putLong(WOKE_AT, System.currentTimeMillis()).commit();
        postponeDisplayChanges();
        return true;
    }

    private void restoreBottom() {
        worker.removeCallbacks(restoreBottom);
        if (!wokeBottom) return;
        wokeBottom = false;
        prefs.edit().remove(WOKE_AT).commit();
        // Only undo our own change; if the user changed the mode meanwhile, keep it.
        if (displayMode() == MODE_BOTH && topScreenOn()) {
            ThorBridge.run("settings put system " + DUAL_SCREEN_MODE + " " + MODE_TOP_ONLY);
            postponeDisplayChanges();
            Log.i(TAG, "Lower screen off again");
        }
    }

    /** If the app died while the lower screen was temporarily on, switch it off. */
    private void recoverAfterRestart() {
        long at = prefs.getLong(WOKE_AT, 0L);
        if (at == 0L) return;
        long age = System.currentTimeMillis() - at;
        if (age >= 0 && age < 30_000L && displayMode() == MODE_BOTH) {
            wokeBottom = true;
            restoreBottom();
        } else {
            prefs.edit().remove(WOKE_AT).commit();
        }
    }

    // -------------------------------------------------------- screens

    private boolean topScreenOn() {
        PowerManager power = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        if (power == null || !power.isInteractive()) return false;
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        Display top = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        return top != null && top.getState() == Display.STATE_ON;
    }

    private boolean bothScreensReady() {
        if (!topScreenOn() || displayMode() != MODE_BOTH) return false;
        if (SystemClock.uptimeMillis() < settleUntil) return false;
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        Display bottom = lowerScreen(dm);
        return bottom != null && bottom.getState() == Display.STATE_ON;
    }

    /** Display 4 on stock firmware; otherwise any other non-default display. */
    private static Display lowerScreen(DisplayManager dm) {
        if (dm == null) return null;
        Display d = dm.getDisplay(4);
        if (d != null) return d;
        for (Display other : dm.getDisplays()) {
            if (other.getDisplayId() != Display.DEFAULT_DISPLAY) return other;
        }
        return null;
    }

    private int displayMode() {
        return Settings.System.getInt(resolver, DUAL_SCREEN_MODE, -1);
    }

    // ------------------------------------------------------- settings

    private String read(String key) { return Settings.System.getString(resolver, key); }

    /** Ours = min = peak = Hz (also accepts the 60/120 range written by v1.0.7-1.0.11). */
    private static boolean isOurs(String min, String peak, int hz) {
        if (hz == 0) return false;
        if (near(min, hz) && near(peak, hz)) return true;
        return hz == 120 && near(min, 60) && near(peak, 120);
    }

    /** Raise peak before min, lower min before peak: never min > peak in between. */
    private boolean writePair(String min, String peak, String oldMin, String oldPeak) {
        boolean raising = parse(peak) > parse(oldPeak) || parse(min) > parse(oldMin);
        boolean ok = raising
                ? write(PEAK, peak) && write(MIN, min)
                : write(MIN, min) && write(PEAK, peak);
        return ok && same(read(MIN), min) && same(read(PEAK), peak);
    }

    private boolean write(String key, String value) {
        if (!MIN.equals(key) && !PEAK.equals(key)) return false;
        if (value != null && !value.matches("[0-9]{1,3}(\\.[0-9]{1,5})?")) return false;
        String cmd = value == null ? "settings delete system " + key
                : "settings put system " + key + " " + value;
        if (ThorBridge.run(cmd)) return true;
        try {
            return Settings.System.putString(resolver, key, value);
        } catch (RuntimeException e) {
            Log.w(TAG, "Could not write " + key, e);
            return false;
        }
    }

    private static boolean near(String value, int hz) {
        return value != null && Math.abs(parse(value) - hz) < 0.1f;
    }

    private static float parse(String value) {
        try { return value == null ? 0f : Float.parseFloat(value); }
        catch (NumberFormatException e) { return 0f; }
    }

    private static boolean same(String a, String b) {
        if (a == null || b == null) return a == null && b == null;
        return Math.abs(parse(a) - parse(b)) < 0.01f;
    }

    // --------------------------------------------------------- bridge

    // ---------------------------------------------- screen gestures (bridge)

    /**
     * The AYN bridge only hands back the first line a command prints, so output is joined into
     * one line (tabs) first. Which way works depends on whether the bridge runs a shell; it is
     * found once, with the task list, and remembered. Commands here never contain quotes.
     */
    private static volatile int shellForm = -1;   // 0 shell, 1 no shell, 2 first line only

    /** Android's task list, front-most first per screen, lines joined by tabs. Background thread. */
    static String taskList() { return oneLine("am stack list"); }

    /** Runs a pipeline ("dumpsys window", "grep X") and returns all its output. Background thread. */
    static String oneLine(String... stages) {
        if (shellForm < 0) findShellForm();
        return ThorBridge.output(shellCommand(shellForm, stages));
    }

    private static synchronized void findShellForm() {
        if (shellForm >= 0) return;
        for (int form = 0; form <= 2; form++) {
            String out = ThorBridge.output(shellCommand(form, "am stack list"));
            if (out == null) return;                     // no bridge: try again next time
            if (form == 2 || out.contains("taskId=")) {
                shellForm = form;
                return;
            }
        }
    }

    private static String shellCommand(int form, String... stages) {
        String pipeline = String.join(" | ", stages);
        if (form == 0) return pipeline + " | tr '\\n' '\\t'";
        if (form == 1) return "sh -c " + (String.join("|", stages) + "|tr \\\\n \\\\t").replace(" ", "${IFS}");
        return pipeline;
    }

    /** Moves a root task (an app) to a display. Background thread. */
    static boolean moveTask(int rootTaskId, int displayId) {
        if (rootTaskId <= 0 || displayId < 0) return false;
        String out = ThorBridge.output("am display move-stack " + rootTaskId + " " + displayId);
        if (out == null) return false;
        String text = out.toLowerCase(Locale.ROOT);
        return !text.contains("exception") && !text.contains("error")
                && !text.contains("permission denied") && !text.contains("unknown");
    }

    /** Switches the bottom screen on (both screens mode). Background thread. */
    static boolean turnBottomScreenOn() {
        return ThorBridge.run("settings put system " + DUAL_SCREEN_MODE + " " + MODE_BOTH);
    }

    /** Presses Back on one screen (to whatever window has focus there). Background thread. */
    static void pressBack(int displayId) {
        ThorBridge.run("input -d " + displayId + " keyevent " + android.view.KeyEvent.KEYCODE_BACK);
    }

    /** AYN's "Charging separation" switch (0 = off, 1 = on). Background thread. */
    static boolean setChargingSeparation(boolean on) {
        return ThorBridge.run("settings put system " + ChargingLoopGuard.SETTING + " " + (on ? 1 : 0));
    }

    /**
     * Android's "Force activities to be resizable" developer option. On, every app gets the new
     * screen's size when it moves; off, some apps keep the old size (cut off, or side bars).
     */
    static final String APPS_RESIZABLE = "force_resizable_activities";

    static boolean appsResizable(Context context) {
        return Settings.Global.getInt(context.getContentResolver(), APPS_RESIZABLE, 0) != 0;
    }

    /** Background thread. Android picks it up after a restart. */
    static boolean setAppsResizable(boolean on) {
        return ThorBridge.run("settings put global " + APPS_RESIZABLE + " " + (on ? 1 : 0));
    }

    /** One-time grant of our own DUMP permission (DroidDeck detection). Background thread. */
    static boolean grantOwnDumpPermission() {
        return ThorBridge.run("pm grant com.thor.controls android.permission.DUMP");
    }

    /** AYN's built-in privileged command service; only fixed commands are sent. */
    private static final class ThorBridge {
        private static IBinder service;

        static boolean run(String command) {
            String text = output(command);
            return text != null && !text.toLowerCase(Locale.ROOT).contains("permission denied");
        }

        /** What the command printed ("" if nothing), or null if the bridge isn't there. */
        static synchronized String output(String command) {
            try {
                if (service == null || !service.isBinderAlive()) {
                    Method get = Class.forName("android.os.ServiceManager")
                            .getDeclaredMethod("getService", String.class);
                    service = (IBinder) get.invoke(null, "PServerBinder");
                }
                if (service == null) return null;
                Parcel data = Parcel.obtain();
                Parcel reply = Parcel.obtain();
                try {
                    data.writeStringArray(new String[] {command, "1"});
                    if (!service.transact(0, data, reply, 0)) return null;
                    byte[] out = reply.createByteArray();
                    return out == null ? "" : new String(out, StandardCharsets.UTF_8);
                } finally {
                    reply.recycle();
                    data.recycle();
                }
            } catch (Exception | LinkageError e) {
                Log.w(TAG, "AYN bridge unavailable: " + command, e);
                return null;
            }
        }
    }
}
