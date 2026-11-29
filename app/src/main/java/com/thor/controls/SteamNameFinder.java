package com.thor.controls;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Finds DroidDeck Steam game names on its own, the first time a game is
 * noticed: the saved names file, then DroidDeck's local library, then
 * Steam's store API. A found name is saved, so that game is never looked up
 * again. If nothing is found, it tries again the next time the game is
 * noticed, at most once every few minutes. Main thread in, worker thread out.
 */
final class SteamNameFinder {
    private static final long RETRY_AFTER_MS = 5 * 60_000L;

    private final Context context;
    private final ProfileStore profiles;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ThorControls-SteamNames");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private final Map<String, Long> lastTry = new HashMap<>();
    private final Set<String> running = new HashSet<>();

    SteamNameFinder(Context context, ProfileStore profiles) {
        this.context = context.getApplicationContext();
        this.profiles = profiles;
    }

    /** A game came to the front. Looks its name up if it has none yet. */
    void onGameNoticed(String gameId) {
        String steamId = ProfileStore.steamIdOf(gameId);
        if (steamId == null || running.contains(gameId)) return;
        String pkg = ProfileStore.packageOfGame(gameId);
        if (!profiles.isSelected(pkg)) return;
        if (!GameTitles.unresolved(profiles.gameName(gameId))) return;   // already known
        long now = SystemClock.elapsedRealtime();
        Long last = lastTry.get(gameId);
        if (last != null && now - last < RETRY_AFTER_MS) return;
        lastTry.put(gameId, now);
        running.add(gameId);
        worker.execute(() -> {
            String title = SteamTitleResolver.resolve(context, steamId);   // also saves it to the names file
            main.post(() -> {
                running.remove(gameId);
                if (title != null) {
                    profiles.storeFoundName(gameId, title);
                    lastTry.remove(gameId);
                }
            });
        });
    }

    void stop() { worker.shutdownNow(); }
}
