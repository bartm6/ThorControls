package com.thor.controls;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityManager;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.PopupMenu;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main screen: a fixed top bar, then one recycling list with the permissions
 * panel, My apps (the apps chosen in the picker) and the user's categories.
 * Cards are built only when scrolled into view and cached; a change rebuilds
 * only the card it belongs to.
 */
public final class MainActivity extends Activity {
    static final String MY_APPS = "My apps";
    private static final int EXPORT_SETTINGS = 4701;
    private static final int IMPORT_SETTINGS = 4702;

    private ProfileStore profiles;
    private AppUpdater updater;
    private Ui ui;
    private IconCache icons;
    private Switch power;
    private LinearLayout permissionsPanel;
    private LinearLayout sleepPanel;
    private LinearLayout swapPanel;
    private final RowAdapter adapter = new RowAdapter();
    private final List<Row> rows = new ArrayList<>();
    /** Built card rows by row key; dropped when one of their apps changes. */
    private final Map<String, CachedRow> cardCache = new HashMap<>();

    private static final class CachedRow {
        final View view;
        final List<String> packages = new ArrayList<>();

        CachedRow(View view, List<Profile> apps) {
            this.view = view;
            for (Profile app : apps) packages.add(app.packageName);
        }
    }
    /** App names by package; null value = not installed. */
    private final Map<String, String> labels = new HashMap<>();
    private final Set<String> expandedGames = new HashSet<>();
    private final Set<String> collapsedGroups = new HashSet<>();

    private boolean showManualPermissionFallback;
    private String permissionSetupResult;
    private Boolean permissionsExpanded;
    private boolean previousPermissionsComplete;
    private final Set<String> queuedTitles = new HashSet<>();
    private ExecutorService titleExecutor;

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        profiles = new ProfileStore(this);
        updater = new AppUpdater(this);
        ui = new Ui(this);
        icons = new IconCache(this, ui.dp(40));
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.addView(buildTopBar());

        ListView list = new ListView(this);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setCacheColorHint(Color.TRANSPARENT);
        list.setItemsCanFocus(true);
        list.setClipToPadding(false);
        list.setScrollBarStyle(View.SCROLLBARS_OUTSIDE_OVERLAY);
        list.setPadding(ui.dp(18), 0, ui.dp(18), ui.dp(28));
        permissionsPanel = new LinearLayout(this);
        permissionsPanel.setOrientation(LinearLayout.VERTICAL);
        list.addHeaderView(permissionsPanel, null, false);
        sleepPanel = new LinearLayout(this);
        sleepPanel.setOrientation(LinearLayout.VERTICAL);
        sleepPanel.setPadding(0, ui.dp(10), 0, 0);
        list.addHeaderView(sleepPanel, null, false);
        swapPanel = new LinearLayout(this);
        swapPanel.setOrientation(LinearLayout.VERTICAL);
        swapPanel.setPadding(0, ui.dp(10), 0, 0);
        list.addHeaderView(swapPanel, null, false);
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Apps may have been installed, renamed or removed meanwhile.
        labels.clear();
        cardCache.clear();
        showPower(profiles.enabled());
        drawPermissions();
        drawSleepSettings();
        drawSwapSettings();
        rebuildRows();
        updater.onResume();
    }

    @Override
    protected void onDestroy() {
        if (titleExecutor != null) titleExecutor.shutdownNow();
        icons.shutdown();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        try {
            if (requestCode == EXPORT_SETTINGS) {
                SettingsBackup.exportTo(this, data.getData());
                Toast.makeText(this, "Settings backup saved", Toast.LENGTH_LONG).show();
            } else if (requestCode == IMPORT_SETTINGS) {
                new AlertDialog.Builder(this)
                        .setTitle("Restore settings?")
                        .setMessage("Replace all apps, categories and refresh rates "
                                + "with the ones in this backup?")
                        .setNegativeButton("Cancel", null)
                        .setPositiveButton("Restore", (dialog, which) -> {
                            try {
                                SettingsBackup.restoreFrom(this, data.getData());
                                profiles = new ProfileStore(this);
                                showPower(profiles.enabled());
                                drawSleepSettings();
                                drawSwapSettings();
                                refresh(null);
                                Toast.makeText(this, "Settings restored", Toast.LENGTH_LONG).show();
                            } catch (Exception e) {
                                showError("Restore failed", e);
                            }
                        }).show();
            }
        } catch (Exception e) {
            showError("Backup failed", e);
        }
    }

    private void showError(String title, Exception e) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(e.getMessage())
                .setPositiveButton("OK", null).show();
    }

    // ------------------------------------------------------------ top bar

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(18), ui.dp(24), ui.dp(18), ui.dp(12));
        bar.addView(ui.text(getString(R.string.app_name), 22, Ui.WHITE, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView version = ui.text("Current version: " + installedVersionName(), 12, Ui.MUTED, false);
        version.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        bar.addView(version);

        TextView update = ui.text("↻", 25, Ui.ACCENT, false);
        update.setGravity(Gravity.CENTER);
        update.setMinWidth(ui.dp(44));
        update.setMinHeight(ui.dp(44));
        update.setContentDescription("Check for updates (long-press: backup or restore)");
        update.setOnClickListener(v -> updater.checkForUpdates());
        update.setOnLongClickListener(v -> {
            PopupMenu menu = new PopupMenu(this, update);
            menu.getMenu().add(0, 1, 0, "Backup settings");
            menu.getMenu().add(0, 2, 1, "Restore settings");
            menu.setOnMenuItemClickListener(item -> {
                Intent intent = new Intent(item.getItemId() == 1
                        ? Intent.ACTION_CREATE_DOCUMENT : Intent.ACTION_OPEN_DOCUMENT);
                intent.setType("application/json");
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                if (item.getItemId() == 1)
                    intent.putExtra(Intent.EXTRA_TITLE, "ThorControls-backup.json");
                startActivityForResult(intent, item.getItemId() == 1 ? EXPORT_SETTINGS : IMPORT_SETTINGS);
                return true;
            });
            menu.show();
            return true;
        });
        bar.addView(update);

        power = new Switch(this);
        power.setContentDescription("Automatic switching");
        power.setTextSize(14);
        power.setOnCheckedChangeListener((button, enabled) -> {
            if (profiles.enabled() != enabled) profiles.setEnabled(enabled);
            showPower(enabled);
        });
        bar.addView(power);
        return bar;
    }

    private void showPower(boolean enabled) {
        if (power.isChecked() != enabled) power.setChecked(enabled);
        power.setText(enabled ? "On" : "Off");
        power.setTextColor(enabled ? Ui.SUCCESS : Ui.MUTED);
    }

    // ------------------------------------------------------------ list model

    private static final int ROW_GROUP = 0;
    private static final int ROW_CARDS = 1;
    private static final int ROW_EMPTY = 2;

    private static final class Row {
        final int type;
        final String key;
        final String group;          // "" = My apps, otherwise a category
        final List<Profile> apps;    // ROW_CARDS: one or two apps
        final String message;        // ROW_EMPTY

        Row(int type, String key, String group, List<Profile> apps, String message) {
            this.type = type;
            this.key = key;
            this.group = group;
            this.apps = apps;
            this.message = message;
        }
    }

    /** Chosen apps that are installed, sorted by name. */
    private List<Profile> chosenApps() {
        PackageManager pm = getPackageManager();
        List<Profile> apps = new ArrayList<>();
        for (String pkg : profiles.selectedApps()) {
            if (!labels.containsKey(pkg)) labels.put(pkg, AppCatalog.labelOrNull(pm, pkg));
            String label = labels.get(pkg);
            if (label != null) apps.add(new Profile(ProfileStore.appId(pkg), pkg, label, false));
        }
        apps.sort((a, b) -> {
            int byName = a.name.compareToIgnoreCase(b.name);
            return byName != 0 ? byName : a.packageName.compareTo(b.packageName);
        });
        return apps;
    }

    private void rebuildRows() {
        rows.clear();
        List<Profile> apps = chosenApps();
        addGroup("", apps, apps.isEmpty()
                ? "No apps yet. Tap Choose apps to pick the apps and games to control."
                : null);
        for (String category : profiles.categories()) {
            List<Profile> assigned = new ArrayList<>();
            for (Profile app : apps)
                if (category.equals(profiles.categoryFor(app.packageName))) assigned.add(app);
            addGroup(category, assigned, assigned.isEmpty()
                    ? "Use the category button on an app's card to add it here." : null);
        }
        adapter.notifyDataSetChanged();
    }

    private void addGroup(String group, List<Profile> apps, String emptyMessage) {
        rows.add(new Row(ROW_GROUP, "group:" + group, group, null, null));
        if (collapsedGroups.contains(group)) return;
        if (emptyMessage != null) {
            rows.add(new Row(ROW_EMPTY, "empty:" + group, group, null, emptyMessage));
            return;
        }
        int perRow = twoColumns() ? 2 : 1;
        for (int i = 0; i < apps.size(); i += perRow) {
            List<Profile> slice = new ArrayList<>(apps.subList(i, Math.min(i + perRow, apps.size())));
            StringBuilder key = new StringBuilder("cards:");
            for (Profile p : slice) key.append(p.packageName).append('|');
            key.append("in:").append(group);
            rows.add(new Row(ROW_CARDS, key.toString(), group, slice, null));
        }
    }

    /** Something about an app changed (null = everything): rebuild only what shows it. */
    private void refresh(String pkg) {
        if (pkg == null) cardCache.clear();
        else cardCache.values().removeIf(row -> row.packages.contains(pkg));
        rebuildRows();
    }

    private boolean twoColumns() {
        return getResources().getConfiguration().screenWidthDp >= 640;
    }

    private final class RowAdapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return rows.get(position).key.hashCode(); }
        @Override public boolean hasStableIds() { return false; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return false; }
        @Override public int getViewTypeCount() { return 1; }
        // Rows are cached by this activity, not recycled by the ListView.
        @Override public int getItemViewType(int position) { return AdapterView.ITEM_VIEW_TYPE_IGNORE; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = rows.get(position);
            if (row.type == ROW_GROUP) return groupHeading(row.group);
            if (row.type == ROW_EMPTY) return emptyRow(row);
            CachedRow cached = cardCache.get(row.key);
            if (cached == null) {
                cached = new CachedRow(cardRow(row.apps), row.apps);
                cardCache.put(row.key, cached);
            }
            return cached.view;
        }
    }

    // ------------------------------------------------------------ list rows

    private View groupHeading(String group) {
        boolean myApps = group.isEmpty();
        String name = myApps ? MY_APPS : group;
        boolean expanded = !collapsedGroups.contains(group);
        LinearLayout heading = new LinearLayout(this);
        heading.setOrientation(LinearLayout.HORIZONTAL);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(ui.dp(2), ui.dp(16), ui.dp(2), ui.dp(2));
        heading.setLayoutParams(new AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView arrow = ui.text(expanded ? "▾" : "▸", 17, Ui.MUTED, false);
        arrow.setGravity(Gravity.CENTER_VERTICAL);
        arrow.setMinWidth(ui.dp(28));
        arrow.setMinHeight(ui.dp(40));
        arrow.setContentDescription((expanded ? "Collapse " : "Expand ") + name);
        arrow.setOnClickListener(v -> toggleGroup(group));
        heading.addView(arrow);

        TextView title = ui.text(name.toUpperCase(Locale.ROOT), 12, Ui.WHITE, true);
        title.setLetterSpacing(0.09f);
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setMinHeight(ui.dp(40));
        title.setContentDescription(myApps ? "Expand or collapse My apps" : "Rename " + name);
        title.setOnClickListener(v -> {
            if (myApps) toggleGroup(group);
            else showRenameMenu(group, title);
        });
        heading.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (myApps) {
            TextView choose = ui.chip("Choose apps", false, Ui.ACCENT, 12, 9);
            choose.setTextColor(Ui.ACCENT);
            choose.setPadding(ui.dp(12), ui.dp(9), ui.dp(12), ui.dp(9));
            choose.setOnClickListener(v -> openPicker());
            heading.addView(choose);
            TextView add = ui.text("+", 22, Ui.ACCENT, false);
            add.setGravity(Gravity.CENTER);
            add.setMinWidth(ui.dp(44));
            add.setMinHeight(ui.dp(40));
            add.setContentDescription("New category");
            add.setOnClickListener(v -> editCategory(null, null));
            heading.addView(add);
        } else {
            ImageButton delete = new ImageButton(this);
            delete.setImageResource(android.R.drawable.ic_menu_delete);
            delete.setColorFilter(Ui.DANGER);
            delete.setBackgroundColor(Color.TRANSPARENT);
            delete.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
            delete.setContentDescription("Delete category " + name);
            delete.setOnClickListener(v -> confirmRemoveCategory(group));
            heading.addView(delete, new LinearLayout.LayoutParams(ui.dp(40), ui.dp(40)));
        }
        return heading;
    }

    private View emptyRow(Row row) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(ui.dp(28), ui.dp(6), 0, ui.dp(10));
        box.setLayoutParams(new AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        box.addView(ui.text(row.message, 13, Ui.MUTED, false));
        if (row.group.isEmpty()) {
            Button choose = ui.action("Choose apps");
            choose.setOnClickListener(v -> openPicker());
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = ui.dp(10);
            box.addView(choose, lp);
        }
        return box;
    }

    private View cardRow(List<Profile> apps) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, ui.dp(9), 0, 0);
        row.setLayoutParams(new AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        int columns = twoColumns() ? 2 : 1;
        for (int i = 0; i < columns; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) lp.leftMargin = ui.dp(10);
            row.addView(i < apps.size() ? appCard(apps.get(i)) : new View(this), lp);
        }
        return row;
    }

    private void toggleGroup(String group) {
        if (!collapsedGroups.add(group)) collapsedGroups.remove(group);
        rebuildRows();
    }

    private void openPicker() {
        AppPicker.show(this, profiles, icons, () -> refresh(null));
    }

    // ------------------------------------------------------------ app card

    private View appCard(Profile app) {
        String pkg = app.packageName;
        LinearLayout card = ui.card();

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView icon = new ImageView(this);
        icons.load(icon, pkg);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ui.dp(38), ui.dp(38));
        ip.rightMargin = ui.dp(12);
        top.addView(icon, ip);
        TextView name = ui.text(app.name, 16, Ui.WHITE, true);
        name.setMaxLines(2);
        name.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        String category = profiles.categoryFor(pkg);
        TextView selector = ui.text(category.isEmpty() ? "+" : category + " ▾",
                category.isEmpty() ? 22 : 12, Ui.ACCENT, true);
        selector.setMaxLines(1);
        selector.setEllipsize(TextUtils.TruncateAt.END);
        selector.setGravity(Gravity.CENTER);
        selector.setPadding(ui.dp(7), 0, ui.dp(7), 0);
        selector.setMinHeight(ui.dp(40));
        selector.setMinWidth(ui.dp(40));
        selector.setMaxWidth(ui.dp(110));
        if (!category.isEmpty()) selector.setBackground(ui.rounded(Ui.DIVIDER, 9, 0));
        selector.setContentDescription((category.isEmpty() ? "Add " : "Change ")
                + "category for " + app.name);
        selector.setOnClickListener(v -> showCategoryMenu(pkg, selector));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.leftMargin = ui.dp(8);
        top.addView(selector, sp);
        card.addView(top);

        boolean droidDeck = ActivityModeDetector.isDroidDeck(pkg);
        boolean session = ProfileStore.hasSessionProfile(pkg);
        if (session) caption(card, droidDeck ? "FRONTEND / STEAM MENU" : "MENU / LIBRARY");
        rateChoices(card, pkg, app.id, "Manual");
        if (session) {
            String gameplay = ProfileStore.gameplayId(pkg);
            caption(card, droidDeck ? "STEAM GAMEPLAY (DEFAULT)" : "GAMEPLAY (ALL GAMES)");
            rateChoices(card, pkg, gameplay, "Menu rate");
        }

        List<Profile> games = profiles.gamesOf(pkg);
        if (!games.isEmpty()) {
            boolean open = expandedGames.contains(pkg);
            TextView toggle = ui.text((open ? "▾  " : "▸  ") + "Individual games ("
                    + games.size() + ")", 14, Ui.ACCENT, true);
            toggle.setPadding(0, ui.dp(16), 0, ui.dp(8));
            toggle.setOnClickListener(v -> {
                if (!expandedGames.add(pkg)) expandedGames.remove(pkg);
                refresh(pkg);
            });
            card.addView(toggle);
            if (open) {
                String inherit = session ? "Gameplay default" : "App default";
                for (Profile game : games) {
                    TextView title = ui.text(GameTitles.display(game.name), 13, Ui.MUTED, true);
                    title.setPadding(0, ui.dp(14), 0, 0);
                    title.setOnClickListener(v -> renameGame(game));
                    card.addView(title);
                    if (GameTitles.unresolved(game.name) && isSteamGame(game)) {
                        Button find = ui.action("Find name");
                        find.setOnClickListener(v -> lookupTitle(game, find));
                        card.addView(find);
                    }
                    rateChoices(card, pkg, game.id, inherit);
                }
            }
        }
        return card;
    }

    private void caption(LinearLayout card, String label) {
        TextView caption = ui.text(label, 11, Ui.MUTED, true);
        caption.setPadding(0, ui.dp(14), 0, 0);
        card.addView(caption);
    }

    private void rateChoices(LinearLayout card, String pkg, String id, String inheritLabel) {
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, ui.dp(8), 0, 0);
        String[] labels = { inheritLabel, "60 Hz", "120 Hz" };
        int[] values = { 0, 60, 120 };
        int current = profiles.rate(id);
        for (int i = 0; i < values.length; i++) {
            int hz = values[i];
            TextView chip = ui.chip(labels[i], current == hz, Ui.ACCENT, 12, 12);
            chip.setContentDescription("Refresh rate: " + labels[i]);
            chip.setOnClickListener(v -> {
                profiles.setRate(id, hz);
                if (hz != 0 && !Settings.System.canWrite(this))
                    Toast.makeText(this, "First grant Modify system settings", Toast.LENGTH_LONG).show();
                refresh(pkg);
            });
            row.addView(chip, weighted(i));
        }
        card.addView(row);
    }

    private LinearLayout.LayoutParams weighted(int index) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        if (index > 0) lp.leftMargin = ui.dp(6);
        return lp;
    }

    // ------------------------------------------------------------ games

    private boolean isSteamGame(Profile game) {
        return ActivityModeDetector.isDroidDeck(game.packageName)
                && game.id.startsWith("game:" + game.packageName + ":steam-");
    }

    /** Only on tap: DroidDeck's local library, then Steam's API. */
    private void lookupTitle(Profile game, Button button) {
        if (!isSteamGame(game) || !queuedTitles.add(game.id)) return;
        button.setEnabled(false);
        button.setText("Finding…");
        if (titleExecutor == null) titleExecutor = Executors.newSingleThreadExecutor();
        String steamId = game.id.substring(("game:" + game.packageName + ":steam-").length());
        titleExecutor.execute(() -> {
            String resolved = SteamTitleResolver.resolve(getApplicationContext(), steamId);
            runOnUiThread(() -> {
                queuedTitles.remove(game.id);
                if (isFinishing() || isDestroyed()) return;
                if (resolved == null) {
                    button.setEnabled(true);
                    button.setText("Find name");
                    Toast.makeText(this, "Name not found", Toast.LENGTH_SHORT).show();
                } else {
                    profiles.renameGame(game.id, resolved);
                    refresh(game.packageName);
                }
            });
        });
    }

    private void renameGame(Profile game) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint("Game name");
        if (!GameTitles.unresolved(game.name)) field.setText(game.name);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        wrapper.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        new AlertDialog.Builder(this)
                .setTitle("Game name")
                .setView(wrapper)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (dialog, which) -> {
                    profiles.renameGame(game.id, field.getText().toString());
                    refresh(game.packageName);
                }).show();
    }

    // ------------------------------------------------------------ categories

    private void showRenameMenu(String category, View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add("Rename");
        menu.setOnMenuItemClickListener(item -> {
            editCategory(category, null);
            return true;
        });
        menu.show();
    }

    /** New category (optionally assigning an app to it) or rename. */
    private void editCategory(String current, String assignPkg) {
        boolean rename = current != null;
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint("Category name");
        field.setFilters(new android.text.InputFilter[] {
                new android.text.InputFilter.LengthFilter(32) });
        if (rename) {
            field.setText(current);
            field.setSelection(current.length());
        }
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        wrapper.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(rename ? "Rename category" : "New category")
                .setView(wrapper)
                .setNegativeButton("Cancel", null)
                .setPositiveButton(rename ? "Save" : "Add", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    String next = field.getText().toString().trim();
                    boolean saved = rename ? profiles.renameCategory(current, next)
                            : profiles.addCategory(next);
                    if (!saved) {
                        field.setError("Use a unique name (1–32 characters, not " + MY_APPS + ")");
                        return;
                    }
                    if (rename && collapsedGroups.remove(current)) collapsedGroups.add(next);
                    if (assignPkg != null) profiles.setCategory(assignPkg, next);
                    dialog.dismiss();
                    refresh(null);
                }));
        dialog.show();
    }

    private void confirmRemoveCategory(String category) {
        new AlertDialog.Builder(this)
                .setTitle("Delete " + category + "?")
                .setMessage("Its apps stay in " + MY_APPS + " with all their settings.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (dialog, which) -> {
                    profiles.removeCategory(category);
                    collapsedGroups.remove(category);
                    refresh(null);
                }).show();
    }

    private void showCategoryMenu(String pkg, View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        String current = profiles.categoryFor(pkg);
        List<String> categories = profiles.categories();
        if (!current.isEmpty()) menu.getMenu().add(0, 0, 0, "Remove from category");
        for (int i = 0; i < categories.size(); i++)
            menu.getMenu().add(0, i + 1, i + 1, categories.get(i));
        menu.getMenu().add(0, categories.size() + 1, categories.size() + 1, "+ New category");
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == categories.size() + 1) {
                editCategory(null, pkg);
            } else {
                profiles.setCategory(pkg, id == 0 ? "" : categories.get(id - 1));
                refresh(pkg);
            }
            return true;
        });
        menu.show();
    }

    // ------------------------------------------------------------ bottom screen sleep

    private void drawSleepSettings() {
        sleepPanel.removeAllViews();
        boolean enabled = profiles.bottomSleepEnabled();
        LinearLayout card = ui.card();

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(ui.text("Bottom screen sleep", 16, Ui.WHITE, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(this);
        toggle.setChecked(enabled);
        toggle.setText(enabled ? "On" : "Off");
        toggle.setTextColor(enabled ? Ui.SUCCESS : Ui.MUTED);
        toggle.setContentDescription("Bottom screen sleep");
        toggle.setOnCheckedChangeListener((button, on) -> {
            profiles.setBottomSleepEnabled(on);
            if (on && !isMonitoringEnabled())
                Toast.makeText(this, "Also enable App detection under Permissions",
                        Toast.LENGTH_LONG).show();
            drawSleepSettings();
        });
        top.addView(toggle);
        card.addView(top);

        int seconds = profiles.bottomSleepSeconds();
        TextView info = ui.text("Turns the bottom screen black after " + formatSeconds(seconds)
                + " without a touch. Double-tap it to wake it.", 13, Ui.MUTED, false);
        info.setPadding(0, ui.dp(6), 0, ui.dp(10));
        card.addView(info);

        TextView time = ui.chip("After " + formatSeconds(seconds) + "  ▾", false, Ui.ACCENT, 13, 10);
        time.setTextColor(Ui.ACCENT);
        time.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        time.setContentDescription("Change bottom screen sleep time");
        time.setOnClickListener(v -> editSleepSeconds());
        card.addView(time, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        sleepPanel.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void editSleepSeconds() {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        field.setHint("Seconds");
        String current = String.valueOf(profiles.bottomSleepSeconds());
        field.setText(current);
        field.setSelection(current.length());
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setPadding(ui.dp(16), 0, ui.dp(16), 0);
        wrapper.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Seconds without a touch")
                .setView(wrapper)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    int value;
                    try {
                        value = Integer.parseInt(field.getText().toString().trim());
                    } catch (NumberFormatException e) {
                        value = -1;
                    }
                    if (value < ProfileStore.MIN_SLEEP_SECONDS || value > ProfileStore.MAX_SLEEP_SECONDS) {
                        field.setError("Enter " + ProfileStore.MIN_SLEEP_SECONDS + " to "
                                + ProfileStore.MAX_SLEEP_SECONDS + " seconds");
                        return;
                    }
                    profiles.setBottomSleepSeconds(value);
                    dialog.dismiss();
                    drawSleepSettings();
                }));
        dialog.show();
    }

    /** 45 → "45 seconds", 90 → "90 seconds (1 min 30 s)". */
    private static String formatSeconds(int seconds) {
        String text = seconds + (seconds == 1 ? " second" : " seconds");
        if (seconds < 60) return text;
        int minutes = seconds / 60;
        int rest = seconds % 60;
        String longer = minutes >= 60
                ? (minutes / 60) + " h" + (minutes % 60 > 0 ? " " + (minutes % 60) + " min" : "")
                : minutes + " min" + (rest > 0 ? " " + rest + " s" : "");
        return text + " (" + longer + ")";
    }

    // ------------------------------------------------------------ swap screens

    private void drawSwapSettings() {
        swapPanel.removeAllViews();
        boolean enabled = profiles.swapEnabled();
        int key = profiles.swapKey();
        boolean longPress = profiles.swapLongPress();
        LinearLayout card = ui.card();

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.addView(ui.text("Swap screens", 16, Ui.WHITE, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch toggle = new Switch(this);
        toggle.setChecked(enabled);
        toggle.setText(enabled ? "On" : "Off");
        toggle.setTextColor(enabled ? Ui.SUCCESS : Ui.MUTED);
        toggle.setContentDescription("Swap screens");
        toggle.setOnCheckedChangeListener((button, on) -> {
            profiles.setSwapEnabled(on);
            if (on && !isMonitoringEnabled())
                Toast.makeText(this, "Also enable App detection under Permissions",
                        Toast.LENGTH_LONG).show();
            if (on && profiles.swapKey() == 0) recordSwapButton();
            drawSwapSettings();
        });
        top.addView(toggle);
        card.addView(top);

        TextView info = ui.text("Moves the app on the top screen to the bottom screen and the "
                + "bottom screen's app to the top.", 13, Ui.MUTED, false);
        info.setPadding(0, ui.dp(6), 0, ui.dp(10));
        card.addView(info);

        TextView button = ui.chip(key == 0 ? "Set button  ▾" : "Button: " + keyName(key) + "  ▾",
                false, Ui.ACCENT, 13, 10);
        button.setTextColor(Ui.ACCENT);
        button.setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10));
        button.setContentDescription("Choose the swap button");
        button.setOnClickListener(v -> recordSwapButton());
        card.addView(button, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout press = new LinearLayout(this);
        press.setPadding(0, ui.dp(10), 0, 0);
        TextView shortChip = ui.chip("Short press", !longPress, Ui.ACCENT, 12, 10);
        TextView longChip = ui.chip("Long press", longPress, Ui.ACCENT, 12, 10);
        shortChip.setOnClickListener(v -> {
            profiles.setSwapLongPress(false);
            drawSwapSettings();
        });
        longChip.setOnClickListener(v -> {
            profiles.setSwapLongPress(true);
            drawSwapSettings();
        });
        press.addView(shortChip, weighted(0));
        press.addView(longChip, weighted(1));
        card.addView(press);

        TextView mode = ui.text(longPress
                ? "Hold the button for half a second to swap. A quick press still works as normal."
                : "One press swaps. The button does nothing else while this is on.",
                12, Ui.MUTED, false);
        mode.setPadding(0, ui.dp(8), 0, 0);
        card.addView(mode);

        Button test = ui.action("Swap now");
        test.setOnClickListener(v -> {
            ScreenSwapper swapper = ScreenSwapper.current();
            if (swapper == null) {
                Toast.makeText(this, "Enable App detection under Permissions first",
                        Toast.LENGTH_LONG).show();
            } else swapper.swap();
        });
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tp.topMargin = ui.dp(12);
        card.addView(test, tp);
        swapPanel.addView(card, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /** Waits for the next button press and saves it as the swap button. */
    private void recordSwapButton() {
        TextView message = ui.text("Press the button you want to use for Swap screens.\n\n"
                + "Back cancels.", 15, Ui.WHITE, false);
        message.setPadding(ui.dp(24), ui.dp(16), ui.dp(24), ui.dp(8));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Choose a button")
                .setView(message)
                .setNegativeButton("Cancel", null)
                .setNeutralButton(profiles.swapKey() == 0 ? null : "Remove button", (d, w) -> {
                    profiles.setSwapKey(0);
                    drawSwapSettings();
                })
                .create();
        ScreenSwapper.Recorder save = keyCode -> {
            if (!dialog.isShowing()) return;
            profiles.setSwapKey(keyCode);
            dialog.dismiss();
            Toast.makeText(this, "Swap button: " + keyName(keyCode), Toast.LENGTH_SHORT).show();
            drawSwapSettings();
        };
        // The service sees every button first; the dialog is a fallback if it is off.
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK) return false;
            if (event.getAction() == android.view.KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0)
                save.onButton(keyCode);
            return true;
        });
        dialog.setOnShowListener(d -> ScreenSwapper.startRecording(save));
        dialog.setOnDismissListener(d -> ScreenSwapper.stopRecording());
        dialog.show();
    }

    /** KEYCODE_BUTTON_L1 -> "L1", KEYCODE_VOLUME_UP -> "Volume up". */
    private static String keyName(int keyCode) {
        String name = android.view.KeyEvent.keyCodeToString(keyCode);
        if (name.startsWith("KEYCODE_")) name = name.substring(8);
        if (name.startsWith("BUTTON_")) name = name.substring(7);
        name = name.replace('_', ' ').toLowerCase(Locale.ROOT);
        if (name.length() <= 3) return name.toUpperCase(Locale.ROOT);
        return Character.toUpperCase(name.charAt(0)) + name.substring(1);
    }

    // ------------------------------------------------------------ permissions

    /** Shown until everything is granted, then collapsible. */
    private void drawPermissions() {
        permissionsPanel.removeAllViews();
        boolean write = Settings.System.canWrite(this);
        boolean monitoring = isMonitoringEnabled();
        boolean gameAccess = LocalAdbGrant.granted(this);
        boolean complete = write && monitoring && gameAccess;
        if (!complete) permissionsExpanded = true;
        else if (permissionsExpanded == null || !previousPermissionsComplete) permissionsExpanded = false;
        previousPermissionsComplete = complete;

        LinearLayout panel = ui.card();
        TextView heading = ui.text((complete ? "✓  Permissions granted" : "Permissions")
                + (permissionsExpanded ? "   ▾" : "   ▸"), 16, complete ? Ui.SUCCESS : Ui.WHITE, true);
        heading.setPadding(0, ui.dp(2), 0, permissionsExpanded ? ui.dp(9) : ui.dp(2));
        heading.setOnClickListener(v -> {
            if (complete) {
                permissionsExpanded = !permissionsExpanded;
                drawPermissions();
            }
        });
        panel.addView(heading);
        if (permissionsExpanded) {
            permissionRow(panel, "Modify system settings", write, "Allow",
                    () -> startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                            Uri.parse("package:" + getPackageName()))));
            permissionRow(panel, "App detection", monitoring, "Enable",
                    () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
            permissionRow(panel, "Game detection", gameAccess, null, null);
            if (!gameAccess) addGameDetectionSetup(panel);
        }
        permissionsPanel.addView(panel, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void permissionRow(LinearLayout panel, String label, boolean granted,
                               String actionLabel, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = ui.text((granted ? "✓  " : "○  ") + label, 13,
                granted ? Ui.SUCCESS : Ui.WHITE, false);
        name.setPadding(0, ui.dp(8), 0, ui.dp(8));
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (!granted && actionLabel != null && action != null) {
            Button button = ui.action(actionLabel);
            button.setOnClickListener(v -> action.run());
            row.addView(button);
        }
        panel.addView(row);
    }

    private TextView mutedLine(String text) {
        TextView line = ui.text(text, 13, Ui.MUTED, false);
        line.setPadding(0, ui.dp(9), 0, ui.dp(6));
        return line;
    }

    private void addGameDetectionSetup(LinearLayout panel) {
        Button enable = ui.action("Enable game detection");
        panel.addView(enable);
        if (permissionSetupResult != null)
            panel.addView(ui.text(permissionSetupResult, 12, Ui.MUTED, false));
        enable.setOnClickListener(v -> {
            enable.setEnabled(false);
            new Thread(() -> {
                RateController.grantOwnDumpPermission();
                boolean granted = LocalAdbGrant.granted(getApplicationContext());
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    showManualPermissionFallback = !granted;
                    permissionSetupResult = granted ? null
                            : "Automatic setup unavailable on this firmware.";
                    drawPermissions();
                });
            }, "ThorPermissionGrant").start();
        });
        if (!showManualPermissionFallback) return;
        panel.addView(mutedLine("Alternative: enable Wireless debugging and pair locally."));
        Button settings = ui.action("Open Wireless debugging settings");
        settings.setOnClickListener(v -> startActivity(
                new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)));
        panel.addView(settings);
        EditText pairingPort = input("Pairing port", false);
        EditText pairingCode = input("Six-digit pairing code", true);
        EditText connectionPort = input("Connection port (optional)", false);
        panel.addView(pairingPort);
        panel.addView(pairingCode);
        panel.addView(connectionPort);
        TextView result = ui.text("", 12, Ui.MUTED, false);
        panel.addView(result);
        Button pair = ui.action("Pair on this Thor");
        pair.setOnClickListener(v -> {
            pair.setEnabled(false);
            LocalAdbGrant.pairAndGrant(this, pairingPort.getText().toString(),
                    pairingCode.getText().toString(), connectionPort.getText().toString(),
                    (message, granted) -> runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        pair.setEnabled(true);
                        result.setText(message);
                        if (granted && LocalAdbGrant.granted(this)) {
                            showManualPermissionFallback = false;
                            permissionSetupResult = null;
                            drawPermissions();
                        }
                    }));
        });
        panel.addView(pair);
    }

    private EditText input(String hint, boolean code) {
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setHintTextColor(Ui.MUTED);
        field.setTextColor(Ui.WHITE);
        field.setTextSize(14);
        field.setInputType(InputType.TYPE_CLASS_NUMBER
                | (code ? InputType.TYPE_NUMBER_VARIATION_PASSWORD : 0));
        field.setPadding(ui.dp(4), ui.dp(10), ui.dp(4), ui.dp(10));
        return field;
    }

    private boolean isMonitoringEnabled() {
        AccessibilityManager manager = (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
        if (manager == null) return false;
        ComponentName required = new ComponentName(this, AppMonitorService.class);
        for (AccessibilityServiceInfo info : manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            if (info.getResolveInfo() == null || info.getResolveInfo().serviceInfo == null) continue;
            ComponentName actual = new ComponentName(info.getResolveInfo().serviceInfo.packageName,
                    info.getResolveInfo().serviceInfo.name);
            if (actual.equals(required)) return true;
        }
        return false;
    }

    private String installedVersionName() {
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return name == null ? "?" : name;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }
}
