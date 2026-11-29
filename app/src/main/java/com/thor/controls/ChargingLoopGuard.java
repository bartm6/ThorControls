package com.thor.controls;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import java.util.ArrayDeque;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Breaks the Thor's charging loop: the charger keeps "connecting" and
 * "disconnecting" (charging animation over and over; fans pulsing with the
 * lid closed). Switching AYN's Charging separation off and on again stops it,
 * so this does exactly that, automatically:
 *
 *   4 power events within 30 s  ->  flip is_charging_separation and back
 *   -> watch 8 s; still looping -> try again (up to 3 rounds, longer pauses)
 *   -> the user's own setting is always restored; then a 60 s cooldown.
 *
 * Power events are received on the main thread; settings are written through
 * AYN's system bridge on a worker thread.
 */
final class ChargingLoopGuard {
    static final String SETTING = "is_charging_separation";
    private static final String TAG = "ThorControls";
    private static final long WINDOW_MS = 30_000L;
    private static final int LOOP_EVENTS = 4;
    private static final int MAX_ROUNDS = 3;
    private static final long QUIET_MS = 8_000L;
    private static final long SETTLE_MS = 2_500L;
    private static final long COOLDOWN_MS = 60_000L;

    private static volatile ChargingLoopGuard running;

    /** The guard of the running service, or null if App detection is off. */
    static ChargingLoopGuard current() { return running; }

    private final Context context;
    private final ProfileStore profiles;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ThorControls-Charging");
        t.setDaemon(true);
        return t;
    });
    private final ArrayDeque<Long> events = new ArrayDeque<>();   // main thread only
    private BroadcastReceiver receiver;
    private boolean fixing;                                         // main thread only
    private long cooldownUntil;                                     // main thread only
    /** Power events caused by our own toggling are ignored until then. */
    private volatile long ignoreUntil;
    private volatile long lastEventAt;

    ChargingLoopGuard(Context context, ProfileStore profiles) {
        this.context = context.getApplicationContext();
        this.profiles = profiles;
    }

    void start() {
        receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) { onPowerEvent(); }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_POWER_CONNECTED);
        filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
        context.registerReceiver(receiver, filter, null, main);
        running = this;
    }

    void stop() {
        if (running == this) running = null;
        if (receiver != null) {
            try { context.unregisterReceiver(receiver); } catch (IllegalArgumentException ignored) { }
            receiver = null;
        }
        worker.shutdownNow();
    }

    /** Settings > Run now. */
    void fixNow() { fix(true); }

    private void onPowerEvent() {
        long now = SystemClock.elapsedRealtime();
        if (now < ignoreUntil) return;          // caused by our own toggling
        lastEventAt = now;
        events.addLast(now);
        while (!events.isEmpty() && now - events.peekFirst() > WINDOW_MS) events.removeFirst();
        if (!profiles.chargeFixEnabled() || fixing || now < cooldownUntil) return;
        if (events.size() >= LOOP_EVENTS) {
            Log.i(TAG, "Charging loop detected (" + events.size() + " power events in 30 s)");
            fix(false);
        }
    }

    private void fix(boolean manual) {
        if (fixing) return;
        Integer original = readSetting();
        if (original == null) {
            if (manual) toast("Can't read Charging separation on this firmware");
            return;
        }
        fixing = true;
        events.clear();
        worker.execute(() -> {
            boolean stopped = false;
            boolean wrote = true;
            for (int round = 1; round <= MAX_ROUNDS && !stopped && wrote; round++) {
                long flipped = 1_500L * round;
                ignoreUntil = SystemClock.elapsedRealtime() + flipped + 1_500L + SETTLE_MS;
                wrote = RateController.setChargingSeparation(original == 0);
                if (!sleep(flipped)) break;
                // Always put the user's own setting back, even if the first write failed.
                wrote &= RateController.setChargingSeparation(original == 1);
                if (!sleep(1_500L + SETTLE_MS)) break;
                long since = SystemClock.elapsedRealtime();
                if (!sleep(QUIET_MS)) break;
                stopped = lastEventAt < since;   // no new connect/disconnect since the toggle
                Log.i(TAG, "Charging fix round " + round + ": " + (stopped ? "loop stopped" : "still looping"));
            }
            boolean ok = stopped && wrote;
            boolean bridgeFailed = !wrote;
            main.post(() -> {
                fixing = false;
                cooldownUntil = SystemClock.elapsedRealtime() + COOLDOWN_MS;
                events.clear();
                profiles.setChargeFixLast(System.currentTimeMillis());
                if (bridgeFailed) toast("Couldn't change Charging separation (AYN bridge unavailable)");
                else if (manual) toast(ok ? "Charging separation switched off and on again"
                        : "Switched Charging separation; the charger is still reconnecting");
            });
        });
    }

    private Integer readSetting() {
        try {
            return Settings.System.getInt(context.getContentResolver(), SETTING, 0) == 1 ? 1 : 0;
        } catch (RuntimeException e) {
            Log.w(TAG, "Can't read " + SETTING, e);
            return null;
        }
    }

    private static boolean sleep(long ms) {
        try {
            Thread.sleep(ms);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private void toast(String text) { Toast.makeText(context, text, Toast.LENGTH_LONG).show(); }
}
