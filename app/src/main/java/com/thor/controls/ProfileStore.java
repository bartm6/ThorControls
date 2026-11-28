package com.thor.controls;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * All saved settings, in one SharedPreferences file.
 *
 * STABLE SCHEMA: future updates must keep these keys so settings carry over.
 *   monitor.enabled          boolean  master switch
 *   apps.selected            set      packages the user picked in "Choose apps"
 *   hz.<profile>             int      60 or 120 (absent = manual / inherit)
 *   screen.<profile>         int      SCREEN_BOTH or SCREEN_TOP_ONLY (absent = no change)
 *   categories               set      category names
 *   category.<package>       string   category of an app
 *   games                    set      detected game profile ids
 *   game.name.<profile>      string   title of a detected game
 *
 * Profile ids: app:<pkg> (the app / menu), play:<pkg> (emulator gameplay
 * default) and game:<pkg>:<key> (one detected game).
 */
final class ProfileStore {
    static final String PREFS = "thor_controls_profiles";

    static final String MONITOR_ENABLED = "monitor.enabled";
    static final String SELECTED = "apps.selected";
    private static final String HZ = "hz.";
    private static final String SCREEN = "screen.";
    private static final String CATEGORIES = "categories";
    private static final String CATEGORY = "category.";
    private static final String GAMES = "games";
    private static final String GAME_NAME = "game.name.";

    static final int SCREEN_KEEP = 0;
    static final int SCREEN_BOTH = 1;
    static final int SCREEN_TOP_ONLY = 2;

    private static final int MAX_CATEGORY_LENGTH = 32;
    private static final String DROIDDECK_STEAM = "game:com.droiddeck.launcher:steam-";

    private final Context context;
    private final SharedPreferences p;

    ProfileStore(Context context) {
        this.context = context.getApplicationContext();
        p = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    SharedPreferences preferences() { return p; }

    // ------------------------------------------------------------- ids

    static String appId(String pkg) { return "app:" + pkg; }
    static String gameplayId(String pkg) { return "play:" + pkg; }
    static String gameId(String pkg, String gameKey) { return "game:" + pkg + ":" + gameKey; }

    static boolean isRetroArch(String pkg) {
        return pkg != null && (pkg.equals("com.retroarch") || pkg.startsWith("com.retroarch."));
    }

    /** Emulators/launchers with a separate gameplay profile. */
    static boolean hasSessionProfile(String pkg) {
        return isRetroArch(pkg) || ActivityModeDetector.supports(pkg);
    }

    /** Package of a game:<pkg>:<key> id (package names never contain ':'). */
    static String packageOfGame(String gameId) {
        if (gameId == null || !gameId.startsWith("game:")) return null;
        int end = gameId.indexOf(':', 5);
        return end > 5 ? gameId.substring(5, end) : null;
    }

    // ---------------------------------------------------- master switch

    boolean enabled() { return p.getBoolean(MONITOR_ENABLED, true); }

    void setEnabled(boolean enabled) { p.edit().putBoolean(MONITOR_ENABLED, enabled).apply(); }

    // ---------------------------------------------------- selected apps

    Set<String> selectedApps() {
        return new HashSet<>(p.getStringSet(SELECTED, Collections.emptySet()));
    }

    boolean isSelected(String pkg) {
        return pkg != null && p.getStringSet(SELECTED, Collections.emptySet()).contains(pkg);
    }

    void setSelectedApps(Set<String> packages) {
        p.edit().putStringSet(SELECTED, new HashSet<>(packages)).apply();
    }

    // ------------------------------------------------- rate and screen

    int rate(String id) {
        int hz = p.getInt(HZ + id, 0);
        return (hz == 60 || hz == 120) ? hz : 0;
    }

    void setRate(String id, int hz) {
        if (hz != 0 && hz != 60 && hz != 120) throw new IllegalArgumentException("Unsupported Hz");
        if (hz == 0) p.edit().remove(HZ + id).apply();
        else p.edit().putInt(HZ + id, hz).apply();
    }

    int screen(String id) {
        int mode = p.getInt(SCREEN + id, SCREEN_KEEP);
        return (mode == SCREEN_BOTH || mode == SCREEN_TOP_ONLY) ? mode : SCREEN_KEEP;
    }

    void setScreen(String id, int mode) {
        if (mode != SCREEN_KEEP && mode != SCREEN_BOTH && mode != SCREEN_TOP_ONLY)
            throw new IllegalArgumentException("Unsupported screen mode");
        if (mode == SCREEN_KEEP) p.edit().remove(SCREEN + id).apply();
        else p.edit().putInt(SCREEN + id, mode).apply();
    }

    /** Effective rate: game, then emulator gameplay default, then the app. Unselected apps: 0. */
    int rateFor(String pkg, String activeGameId) {
        if (!isSelected(pkg)) return 0;
        if (activeGameId != null) {
            int game = rate(activeGameId);
            if (game != 0) return game;
            if (hasSessionProfile(pkg)) {
                int gameplay = rate(gameplayId(pkg));
                if (gameplay != 0) return gameplay;
            }
        }
        return rate(appId(pkg));
    }

    /** Effective lower-screen mode, same priority as rateFor. Unselected apps: no change. */
    int screenFor(String pkg, String activeGameId) {
        if (!isSelected(pkg)) return SCREEN_KEEP;
        if (activeGameId != null) {
            int game = screen(activeGameId);
            if (game != SCREEN_KEEP) return game;
            if (hasSessionProfile(pkg)) {
                int gameplay = screen(gameplayId(pkg));
                if (gameplay != SCREEN_KEEP) return gameplay;
            }
        }
        return screen(appId(pkg));
    }

    // ------------------------------------------------------------ games

    /** Remember a detected game of a selected app. A title never overwrites a user's name. */
    void recordGame(String gameId, String title) {
        String pkg = packageOfGame(gameId);
        if (pkg == null || !isSelected(pkg)) return;
        Set<String> games = p.getStringSet(GAMES, Collections.emptySet());
        boolean known = games.contains(gameId);
        String current = p.getString(GAME_NAME + gameId, null);
        boolean betterName = !GameTitles.unresolved(title) && GameTitles.unresolved(current);
        if (known && !betterName) return;
        SharedPreferences.Editor edit = p.edit();
        if (!known) {
            Set<String> next = new HashSet<>(games);
            next.add(gameId);
            edit.putStringSet(GAMES, next);
        }
        if (title != null && (current == null || betterName))
            edit.putString(GAME_NAME + gameId, title.trim());
        edit.apply();
    }

    /** Detected games of one app, sorted by title. */
    List<Profile> gamesOf(String pkg) {
        List<Profile> result = new ArrayList<>();
        for (String id : p.getStringSet(GAMES, Collections.emptySet())) {
            if (pkg.equals(packageOfGame(id))) result.add(new Profile(id, pkg, gameName(id), true));
        }
        result.sort((a, b) -> GameTitles.display(a.name)
                .compareToIgnoreCase(GameTitles.display(b.name)));
        return result;
    }

    String gameName(String id) {
        String name = p.getString(GAME_NAME + id, null);
        if (GameTitles.unresolved(name) && id.startsWith(DROIDDECK_STEAM)) {
            String cached = SteamNameFile.get(context.getFilesDir(), id.substring(DROIDDECK_STEAM.length()));
            if (!GameTitles.unresolved(cached)) return cached;
        }
        return name;
    }

    /** The user's own name for a game (also used for Steam lookups). */
    void renameGame(String id, String title) {
        if (GameTitles.unresolved(title)) return;
        p.edit().putString(GAME_NAME + id, title.trim()).apply();
        if (id.startsWith(DROIDDECK_STEAM))
            SteamNameFile.put(context.getFilesDir(), id.substring(DROIDDECK_STEAM.length()), title);
    }

    // ------------------------------------------------------- categories

    List<String> categories() {
        List<String> names = new ArrayList<>(p.getStringSet(CATEGORIES, Collections.emptySet()));
        names.sort(String.CASE_INSENSITIVE_ORDER);
        return names;
    }

    static boolean validCategoryName(String name) {
        return name != null && !name.isEmpty() && name.length() <= MAX_CATEGORY_LENGTH
                && !name.equalsIgnoreCase(MainActivity.MY_APPS);
    }

    boolean addCategory(String name) {
        String next = name == null ? "" : name.trim();
        if (!validCategoryName(next)) return false;
        Set<String> all = new HashSet<>(p.getStringSet(CATEGORIES, Collections.emptySet()));
        for (String existing : all) if (existing.equalsIgnoreCase(next)) return false;
        all.add(next);
        p.edit().putStringSet(CATEGORIES, all).apply();
        return true;
    }

    /** Renames the category and moves every app in it, in one write. */
    boolean renameCategory(String previous, String name) {
        String next = name == null ? "" : name.trim();
        if (!validCategoryName(next)) return false;
        Set<String> all = new HashSet<>(p.getStringSet(CATEGORIES, Collections.emptySet()));
        if (!all.contains(previous)) return false;
        for (String existing : all)
            if (!existing.equals(previous) && existing.equalsIgnoreCase(next)) return false;
        if (previous.equals(next)) return true;
        all.remove(previous);
        all.add(next);
        SharedPreferences.Editor edit = p.edit().putStringSet(CATEGORIES, all);
        for (String key : p.getAll().keySet())
            if (key.startsWith(CATEGORY) && previous.equals(p.getString(key, "")))
                edit.putString(key, next);
        edit.apply();
        return true;
    }

    /** Deletes the category; its apps stay in My apps with their settings. */
    void removeCategory(String category) {
        Set<String> all = new HashSet<>(p.getStringSet(CATEGORIES, Collections.emptySet()));
        if (!all.remove(category)) return;
        SharedPreferences.Editor edit = p.edit().putStringSet(CATEGORIES, all);
        for (String key : p.getAll().keySet())
            if (key.startsWith(CATEGORY) && category.equals(p.getString(key, "")))
                edit.remove(key);
        edit.apply();
    }

    /** "" = no category. */
    String categoryFor(String pkg) {
        String category = p.getString(CATEGORY + pkg, "");
        return p.getStringSet(CATEGORIES, Collections.emptySet()).contains(category) ? category : "";
    }

    void setCategory(String pkg, String category) {
        if (category == null || category.isEmpty()) p.edit().remove(CATEGORY + pkg).apply();
        else if (p.getStringSet(CATEGORIES, Collections.emptySet()).contains(category))
            p.edit().putString(CATEGORY + pkg, category).apply();
    }
}
