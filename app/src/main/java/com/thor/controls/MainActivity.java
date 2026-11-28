package com.thor.controls;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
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
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Main screen: a slim top bar and one list of the chosen apps. Each row has
 * the app's refresh-rate switch; tapping a row shows its details (gameplay
 * rate, detected games, category). Everything else lives in Settings.
 *
 * Rows are built only when scrolled into view and cached; a change rebuilds
 * only the rows of the app it belongs to.
 */
public final class MainActivity extends Activity {
    static final String MY_APPS = "Apps";
    private static final int EXPORT_SETTINGS = 4701;
    private static final int IMPORT_SETTINGS = 4702;

    private ProfileStore profiles;
    private AppUpdater updater;
    private Ui ui;
    private IconCache icons;
    private SettingsSheet settings;
    private Switch power;
    private ListView list;
    private LinearLayout setupBanner;

    private final RowAdapter adapter = new RowAdapter();
    private final List<Row> rows = new ArrayList<>();
    private final Map<String, CachedRow> rowCache = new HashMap<>();
    /** App names by package; null value = not installed. */
    private final Map<String, String> labels = new HashMap<>();
    private final Set<String> expanded = new HashSet<>();
    private final Set<String> collapsedCategories = new HashSet<>();
    private final Set<String> queuedTitles = new HashSet<>();
    private ExecutorService titleExecutor;

    // ------------------------------------------------------------ lifecycle

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        profiles = new ProfileStore(this);
        updater = new AppUpdater(this);
        ui = new Ui(this);
        icons = new IconCache(this, ui.dp(36));
        settings = new SettingsSheet(this, profiles);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.addView(topBar());

        list = new ListView(this);
        list.setDivider(null);
        list.setSelector(Ui.clear());
        list.setCacheColorHint(Color.TRANSPARENT);
        list.setItemsCanFocus(true);
        list.setClipToPadding(false);
        list.setScrollBarStyle(View.SCROLLBARS_OUTSIDE_OVERLAY);
        list.setVerticalScrollBarEnabled(false);
        list.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(32));
        setupBanner = new LinearLayout(this);
        setupBanner.setOrientation(LinearLayout.VERTICAL);
        list.addHeaderView(setupBanner, null, false);
        list.setAdapter(adapter);
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
    }

    @Override
    protected void onResume() {
        super.onResume();
        labels.clear();
        rowCache.clear();
        showPower(profiles.enabled());
        drawSetupBanner();
        rebuildRows();
        if (settings.isShowing()) settings.refresh();
        updater.onResume();
    }

    @Override
    protected void onDestroy() {
        if (titleExecutor != null) titleExecutor.shutdownNow();
        icons.shutdown();
        super.onDestroy();
    }

    // ------------------------------------------------------------ top bar

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(20), ui.dp(18), ui.dp(12), ui.dp(6));
        bar.addView(ui.title(getString(R.string.app_name)),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        ImageButton gear = new ImageButton(this);
        gear.setImageResource(R.drawable.ic_settings);
        gear.setImageTintList(ColorStateList.valueOf(Ui.MUTED));
        gear.setBackground(ui.pressable(null, 22));
        gear.setContentDescription("Settings");
        gear.setOnClickListener(v -> settings.show());
        bar.addView(gear, new LinearLayout.LayoutParams(ui.dp(44), ui.dp(44)));

        power = ui.toggle(profiles.enabled());
        power.setContentDescription("Automatic refresh rate switching");
        power.setOnCheckedChangeListener((b, on) -> {
            if (profiles.enabled() != on) profiles.setEnabled(on);
            showPower(on);
        });
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.leftMargin = ui.dp(8);
        bar.addView(power, pp);
        return bar;
    }

    /** Off: the list fades back, so it is obvious nothing is being switched. */
    private void showPower(boolean on) {
        if (power.isChecked() != on) power.setChecked(on);
        if (list != null) list.setAlpha(on ? 1f : 0.45f);
    }

    /** Shown only while a required permission is missing. */
    private void drawSetupBanner() {
        setupBanner.removeAllViews();
        boolean write = Settings.System.canWrite(this);
        boolean detection = SettingsSheet.isMonitoringEnabled(this);
        if (write && detection) return;
        LinearLayout card = ui.card();
        card.addView(ui.text("Finish setup", 15, Ui.WHITE, true));
        String missing = !write && !detection ? "Allow Modify system settings and turn on App detection"
                : !write ? "Allow Modify system settings" : "Turn on App detection";
        TextView detail = ui.text(missing + " so refresh rates can switch.", 13, Ui.MUTED, false);
        detail.setPadding(0, ui.dp(4), 0, ui.dp(12));
        card.addView(detail);
        Button open = ui.action("Open settings");
        open.setOnClickListener(v -> settings.show());
        card.addView(open, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = ui.dp(10);
        setupBanner.addView(card, lp);
    }

    // ------------------------------------------------------------ settings hooks

    void onSettingsClosed() {
        drawSetupBanner();
        refresh(null);   // the keep-awake checkboxes follow the bottom screen setting
    }

    void checkForUpdates() { updater.checkForUpdates(); }

    void startBackup() {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .setType("application/json").addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_TITLE, "ThorControls-backup.json");
        startActivityForResult(intent, EXPORT_SETTINGS);
    }

    void startRestore() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .setType("application/json").addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(intent, IMPORT_SETTINGS);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri file = data.getData();
        if (requestCode == EXPORT_SETTINGS) {
            try {
                SettingsBackup.exportTo(this, file);
                Toast.makeText(this, "Settings backed up", Toast.LENGTH_SHORT).show();
            } catch (Exception e) {
                showError("Backup failed", e);
            }
        } else if (requestCode == IMPORT_SETTINGS) {
            new AlertDialog.Builder(this)
                    .setTitle("Restore settings?")
                    .setMessage("This replaces your apps, categories and rates with the backup.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Restore", (d, w) -> {
                        try {
                            SettingsBackup.restoreFrom(this, file);
                            showPower(profiles.enabled());
                            drawSetupBanner();
                            if (settings.isShowing()) settings.refresh();
                            refresh(null);
                            Toast.makeText(this, "Settings restored", Toast.LENGTH_SHORT).show();
                        } catch (Exception e) {
                            showError("Restore failed", e);
                        }
                    }).show();
        }
    }

    private void showError(String title, Exception e) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(e.getMessage())
                .setPositiveButton("OK", null).show();
    }

    String installedVersionName() {
        try {
            String name = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return name == null ? "?" : name;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    // ------------------------------------------------------------ list model

    private static final int ROW_APPS_HEADING = 0;
    private static final int ROW_CATEGORY = 1;
    private static final int ROW_APP = 2;
    private static final int ROW_EMPTY = 3;

    private static final class Row {
        final int type;
        final String key;
        final String category;   // "" = uncategorised
        final Profile app;

        Row(int type, String key, String category, Profile app) {
            this.type = type;
            this.key = key;
            this.category = category;
            this.app = app;
        }
    }

    private static final class CachedRow {
        final View view;
        final String pkg;

        CachedRow(View view, String pkg) {
            this.view = view;
            this.pkg = pkg;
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

    /** Uncategorised apps under Apps, then one section per category. */
    private void rebuildRows() {
        rows.clear();
        List<Profile> apps = chosenApps();
        rows.add(new Row(ROW_APPS_HEADING, "heading", "", null));
        if (apps.isEmpty()) {
            rows.add(new Row(ROW_EMPTY, "empty", "", null));
        } else {
            for (Profile app : apps)
                if (profiles.categoryFor(app.packageName).isEmpty())
                    rows.add(new Row(ROW_APP, "app::" + app.packageName, "", app));
            for (String category : profiles.categories()) {
                rows.add(new Row(ROW_CATEGORY, "cat:" + category, category, null));
                if (collapsedCategories.contains(category)) continue;
                boolean any = false;
                for (Profile app : apps) {
                    if (!category.equals(profiles.categoryFor(app.packageName))) continue;
                    rows.add(new Row(ROW_APP, "app:" + category + ":" + app.packageName, category, app));
                    any = true;
                }
                if (!any) rows.add(new Row(ROW_EMPTY, "empty:" + category, category, null));
            }
        }
        adapter.notifyDataSetChanged();
    }

    /** An app changed (null = everything): rebuild only the rows that show it. */
    private void refresh(String pkg) {
        if (pkg == null) rowCache.clear();
        else rowCache.values().removeIf(row -> pkg.equals(row.pkg));
        rebuildRows();
    }

    private final class RowAdapter extends BaseAdapter {
        @Override public int getCount() { return rows.size(); }
        @Override public Object getItem(int position) { return rows.get(position); }
        @Override public long getItemId(int position) { return position; }
        @Override public boolean areAllItemsEnabled() { return false; }
        @Override public boolean isEnabled(int position) { return false; }
        @Override public int getViewTypeCount() { return 1; }
        // Rows are cached by this activity, not recycled by the ListView.
        @Override public int getItemViewType(int position) { return AdapterView.ITEM_VIEW_TYPE_IGNORE; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = rows.get(position);
            switch (row.type) {
                case ROW_APPS_HEADING: return appsHeading();
                case ROW_CATEGORY: return categoryHeading(row.category);
                case ROW_EMPTY: return row.category.isEmpty() ? emptyApps() : emptyCategory();
                default:
                    CachedRow cached = rowCache.get(row.key);
                    if (cached == null) {
                        cached = new CachedRow(appRow(row.app), row.app.packageName);
                        rowCache.put(row.key, cached);
                    }
                    return cached.view;
            }
        }
    }

    private static AbsListView.LayoutParams fullWidth() {
        return new AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    // ------------------------------------------------------------ headings

    private View appsHeading() {
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(0, ui.dp(14), 0, ui.dp(2));
        heading.setLayoutParams(fullWidth());
        heading.addView(ui.text(MY_APPS, 15, Ui.WHITE, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView choose = ui.textButton("Choose apps", Ui.ACCENT);
        choose.setOnClickListener(v -> openPicker());
        heading.addView(choose);
        return heading;
    }

    private View categoryHeading(String category) {
        boolean open = !collapsedCategories.contains(category);
        LinearLayout heading = new LinearLayout(this);
        heading.setGravity(Gravity.CENTER_VERTICAL);
        heading.setPadding(0, ui.dp(22), 0, ui.dp(2));
        heading.setLayoutParams(fullWidth());

        TextView name = ui.singleLine((open ? "▾  " : "▸  ") + category, 15, Ui.WHITE, true);
        name.setMinHeight(ui.dp(40));
        name.setGravity(Gravity.CENTER_VERTICAL);
        ui.makePressable(name, 10);
        name.setContentDescription((open ? "Collapse " : "Expand ") + category);
        name.setOnClickListener(v -> {
            if (!collapsedCategories.add(category)) collapsedCategories.remove(category);
            rebuildRows();
        });
        heading.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView more = ui.textButton("Edit", Ui.MUTED);
        more.setContentDescription("Rename or delete the group " + category);
        more.setOnClickListener(v -> {
            PopupMenu menu = new PopupMenu(this, more);
            menu.getMenu().add(0, 1, 0, "Rename");
            menu.getMenu().add(0, 2, 1, "Delete group");
            menu.setOnMenuItemClickListener(item -> {
                if (item.getItemId() == 1) editCategory(category, null);
                else confirmRemoveCategory(category);
                return true;
            });
            menu.show();
        });
        heading.addView(more);
        return heading;
    }

    private View emptyApps() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        box.setPadding(ui.dp(12), ui.dp(48), ui.dp(12), ui.dp(24));
        box.setLayoutParams(fullWidth());
        TextView title = ui.text("Choose the apps to control", 17, Ui.WHITE, true);
        title.setGravity(Gravity.CENTER);
        box.addView(title);
        TextView detail = ui.text("Pick your games and apps, then give each one 60 or 120 Hz.",
                14, Ui.MUTED, false);
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, ui.dp(6), 0, ui.dp(18));
        box.addView(detail);
        Button choose = ui.action("Choose apps");
        choose.setOnClickListener(v -> openPicker());
        box.addView(choose);
        return box;
    }

    private View emptyCategory() {
        TextView empty = ui.text("Empty. Tap an app's name to move it here.", 13, Ui.MUTED, false);
        empty.setPadding(0, ui.dp(8), 0, ui.dp(8));
        empty.setLayoutParams(fullWidth());
        return empty;
    }

    private void openPicker() {
        AppPicker.show(this, profiles, icons, () -> refresh(null));
    }

    // ------------------------------------------------------------ app row

    private View appRow(Profile app) {
        String pkg = app.packageName;
        boolean session = ProfileStore.hasSessionProfile(pkg);
        List<Profile> games = profiles.gamesOf(pkg);
        boolean hasDetails = session || !games.isEmpty();
        boolean open = hasDetails && expanded.contains(pkg);

        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setLayoutParams(fullWidth());

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(60));
        row.setPadding(ui.dp(2), ui.dp(8), 0, ui.dp(8));
        if (hasDetails) {
            ui.makePressable(row, 12);
            row.setContentDescription(app.name + (open ? ", hide details" : ", show details"));
            row.setOnClickListener(v -> {
                if (!expanded.add(pkg)) expanded.remove(pkg);
                refresh(pkg);
            });
        }

        ImageView icon = new ImageView(this);
        icons.load(icon, pkg);
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36));
        ip.rightMargin = ui.dp(14);
        row.addView(icon, ip);

        LinearLayout names = new LinearLayout(this);
        names.setOrientation(LinearLayout.VERTICAL);
        // "RetroArch/Emulators": the group in a slightly grayer colour. Tap for the app menu.
        String group = profiles.categoryFor(pkg);
        TextView name = ui.singleLine("", 15, Ui.WHITE, true);
        android.text.SpannableStringBuilder title = new android.text.SpannableStringBuilder(app.name);
        if (!group.isEmpty()) {
            int start = title.length();
            title.append('/').append(group);
            title.setSpan(new android.text.style.ForegroundColorSpan(Ui.SOFT), start, title.length(),
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        name.setText(title);
        name.setPadding(0, ui.dp(2), ui.dp(6), ui.dp(2));
        ui.makePressable(name, 8);
        name.setContentDescription(app.name + (group.isEmpty() ? "" : ", group " + group)
                + ". Open menu");
        name.setOnClickListener(v -> showAppMenu(app, name));
        names.addView(name, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (session) names.addView(ui.singleLine("Menu rate", 12, Ui.MUTED, false));
        row.addView(names, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        if (profiles.bottomSleepEnabled()) {
            // Ticked: the bottom screen never sleeps while this app is open.
            android.widget.CheckBox awake = new android.widget.CheckBox(this);
            awake.setText("Keep bottom on");
            awake.setTextSize(12);
            awake.setTextColor(Ui.MUTED);
            awake.setButtonTintList(ColorStateList.valueOf(Ui.ACCENT));
            awake.setChecked(profiles.keepAwake(pkg));
            awake.setContentDescription("Keep the bottom screen awake while " + app.name + " is open");
            awake.setOnCheckedChangeListener((b, on) -> profiles.setKeepAwake(pkg, on));
            LinearLayout.LayoutParams ap = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ap.rightMargin = ui.dp(10);
            row.addView(awake, ap);
        }
        row.addView(ui.rateSwitch("Manual", profiles.rate(app.id), hz -> setRate(pkg, app.id, hz)));
        TextView chevron = ui.text(hasDetails ? (open ? "▴" : "▾") : "", 14, Ui.MUTED, false);
        chevron.setGravity(Gravity.CENTER);
        row.addView(chevron, new LinearLayout.LayoutParams(ui.dp(28), ViewGroup.LayoutParams.WRAP_CONTENT));
        block.addView(row);

        if (open) block.addView(details(app, session, games));
        block.addView(ui.divider(ui.dp(52)));
        return block;
    }

    private View details(Profile app, boolean session, List<Profile> games) {
        String pkg = app.packageName;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(ui.dp(52), 0, ui.dp(28), ui.dp(12));

        if (session) {
            String gameplay = ProfileStore.gameplayId(pkg);
            subRow(box, ActivityModeDetector.isDroidDeck(pkg) ? "Steam games" : "Gameplay",
                    null, ui.rateSwitch("Menu", profiles.rate(gameplay), hz -> setRate(pkg, gameplay, hz)));
        }

        for (Profile game : games) {
            TextView name = ui.singleLine(GameTitles.display(game.name), 14, Ui.WHITE, false);
            name.setContentDescription("Rename " + GameTitles.display(game.name));
            name.setOnClickListener(v -> renameGame(game));
            View find = null;
            if (GameTitles.unresolved(game.name) && isSteamGame(game)) {
                TextView f = ui.textButton("Find name", Ui.ACCENT);
                f.setOnClickListener(v -> lookupTitle(game, f));
                find = f;
            }
            subRow(box, null, name, ui.rateSwitch("Default", profiles.rate(game.id),
                    hz -> setRate(pkg, game.id, hz)), find);
        }

        return box;
    }

    private void subRow(LinearLayout box, String label, View nameView, View control) {
        subRow(box, label, nameView, control, null);
    }

    private void subRow(LinearLayout box, String label, View nameView, View control, View extra) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(48));
        View name = nameView != null ? nameView : ui.singleLine(label, 14, Ui.MUTED, true);
        row.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (extra != null) row.addView(extra);
        row.addView(control);
        box.addView(row);
    }

    private void setRate(String pkg, String id, int hz) {
        profiles.setRate(id, hz);
        if (hz != 0 && !Settings.System.canWrite(this))
            Toast.makeText(this, "Allow Modify system settings in Settings first", Toast.LENGTH_LONG).show();
        refresh(pkg);
    }

    // ------------------------------------------------------------ games

    private boolean isSteamGame(Profile game) {
        return ActivityModeDetector.isDroidDeck(game.packageName)
                && game.id.startsWith("game:" + game.packageName + ":steam-");
    }

    /** Only on tap: DroidDeck's local library, then Steam's API. */
    private void lookupTitle(Profile game, TextView button) {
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
                    Toast.makeText(this, "No name found. Tap the game to name it.", Toast.LENGTH_SHORT).show();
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
        new AlertDialog.Builder(this)
                .setTitle("Rename game")
                .setView(padded(field))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", (d, w) -> {
                    profiles.renameGame(game.id, field.getText().toString());
                    refresh(game.packageName);
                }).show();
    }

    private View padded(View field) {
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        wrapper.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrapper;
    }

    // ------------------------------------------------------------ categories

    /** New group (optionally moving an app into it) or rename. */
    private void editCategory(String current, String movePkg) {
        boolean rename = current != null;
        EditText field = new EditText(this);
        field.setSingleLine(true);
        field.setHint("Group name");
        field.setFilters(new android.text.InputFilter[] { new android.text.InputFilter.LengthFilter(32) });
        if (rename) {
            field.setText(current);
            field.setSelection(current.length());
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(rename ? "Rename group" : "New group")
                .setView(padded(field))
                .setNegativeButton("Cancel", null)
                .setPositiveButton(rename ? "Save" : "Create", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String next = field.getText().toString().trim();
            boolean saved = rename ? profiles.renameCategory(current, next) : profiles.addCategory(next);
            if (!saved) {
                field.setError("Use a new name of 1 to 32 characters");
                return;
            }
            if (rename && collapsedCategories.remove(current)) collapsedCategories.add(next);
            if (movePkg != null) {
                expanded.remove(movePkg);   // moving closes the dropdown
                profiles.setCategory(movePkg, next);
            }
            dialog.dismiss();
            refresh(null);
        }));
        dialog.show();
    }

    private void confirmRemoveCategory(String category) {
        new AlertDialog.Builder(this)
                .setTitle("Delete " + category + "?")
                .setMessage("Its apps move back to Apps and keep their rates.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Delete", (d, w) -> {
                    profiles.removeCategory(category);
                    collapsedCategories.remove(category);
                    refresh(null);
                }).show();
    }

    /** Tap on an app's name: groups and remove. */
    private void showAppMenu(Profile app, View anchor) {
        String pkg = app.packageName;
        PopupMenu menu = new PopupMenu(this, anchor);
        android.view.Menu items = menu.getMenu();
        final int newGroupId = 2, leaveGroupId = 3, removeId = 4, firstGroupId = 100;
        String current = profiles.categoryFor(pkg);
        List<String> groups = profiles.categories();
        for (int i = 0; i < groups.size(); i++)
            if (!groups.get(i).equals(current))
                items.add(1, firstGroupId + i, i, "Move to " + groups.get(i));
        items.add(1, newGroupId, groups.size(), "New group…");
        if (!current.isEmpty()) items.add(1, leaveGroupId, groups.size() + 1, "Remove from " + current);
        items.add(2, removeId, 0, "Remove from list");
        menu.setOnMenuItemClickListener(item -> {
            int id = item.getItemId();
            if (id == newGroupId) {
                editCategory(null, pkg);
            } else if (id == leaveGroupId) {
                expanded.remove(pkg);
                profiles.setCategory(pkg, "");
                refresh(pkg);
            } else if (id == removeId) {
                Set<String> chosen = profiles.selectedApps();
                chosen.remove(pkg);
                profiles.setSelectedApps(chosen);
                expanded.remove(pkg);
                refresh(pkg);
                Toast.makeText(this, app.name + " removed. Add it again with Choose apps.",
                        Toast.LENGTH_SHORT).show();
            } else if (id >= firstGroupId) {
                expanded.remove(pkg);   // moving closes the dropdown
                profiles.setCategory(pkg, groups.get(id - firstGroupId));
                refresh(pkg);
            }
            return true;
        });
        menu.show();
    }
}
