package com.thor.controls;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.ColorDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Full-screen list of every launchable app with a checkmark. Only checked apps
 * appear in My apps and get profiles. Saved when the picker closes.
 */
final class AppPicker {
    private final Activity activity;
    private final ProfileStore profiles;
    private final IconCache icons;
    private final Runnable onChanged;
    private final Ui ui;
    private final Set<String> selected;
    private final Set<String> initial;
    private final List<AppCatalog.App> all = new ArrayList<>();
    private final List<AppCatalog.App> shown = new ArrayList<>();
    private String query = "";
    private boolean onlySelected;

    private Dialog dialog;
    private TextView count;
    private TextView status;
    private TextView allChip;
    private TextView selectedChip;
    private final Adapter adapter = new Adapter();

    private AppPicker(Activity activity, ProfileStore profiles, IconCache icons, Runnable onChanged) {
        this.activity = activity;
        this.profiles = profiles;
        this.icons = icons;
        this.onChanged = onChanged;
        this.ui = new Ui(activity);
        this.selected = profiles.selectedApps();
        this.initial = profiles.selectedApps();
    }

    static void show(Activity activity, ProfileStore profiles, IconCache icons, Runnable onChanged) {
        new AppPicker(activity, profiles, icons, onChanged).open();
    }

    private void open() {
        dialog = new Dialog(activity, R.style.FullScreenDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);
        root.setPadding(ui.dp(20), ui.dp(18), ui.dp(20), 0);
        // Keep the keyboard closed until the search field is tapped.
        root.setFocusableInTouchMode(true);

        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout titles = new LinearLayout(activity);
        titles.setOrientation(LinearLayout.VERTICAL);
        titles.addView(ui.title("Choose apps"));
        count = ui.text("", 12, Ui.MUTED, false);
        titles.addView(count);
        bar.addView(titles, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView done = ui.textButton("Done", Ui.ACCENT);
        done.setOnClickListener(v -> dialog.dismiss());
        bar.addView(done);
        root.addView(bar);

        EditText search = new EditText(activity);
        search.setSingleLine(true);
        search.setHint("Search apps");
        search.setTextColor(Ui.WHITE);
        search.setHintTextColor(Ui.MUTED);
        search.setTextSize(15);
        search.setBackground(ui.rounded(Ui.CARD, 20, 0));
        search.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10));
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) { }
            @Override public void afterTextChanged(Editable s) {
                query = s.toString().trim().toLowerCase(Locale.ROOT);
                filter();
            }
        });
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sp.topMargin = ui.dp(14);
        root.addView(search, sp);

        LinearLayout chips = new LinearLayout(activity);
        chips.setPadding(0, ui.dp(10), 0, ui.dp(6));
        allChip = ui.chip("All apps", true, Ui.ACCENT, 13, 8);
        selectedChip = ui.chip("Selected", false, Ui.ACCENT, 13, 8);
        allChip.setOnClickListener(v -> setOnlySelected(false));
        selectedChip.setOnClickListener(v -> setOnlySelected(true));
        chips.addView(allChip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cp.leftMargin = ui.dp(8);
        chips.addView(selectedChip, cp);
        root.addView(chips);

        status = ui.text("Loading apps…", 13, Ui.MUTED, false);
        status.setPadding(ui.dp(2), ui.dp(12), 0, ui.dp(12));
        root.addView(status);

        ListView list = new ListView(activity);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(0));   // nothing lights up on touch
        list.setCacheColorHint(0);
        Ui.still(list);
        list.setClipToPadding(false);
        list.setPadding(0, 0, 0, ui.dp(24));
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> toggle(shown.get(position)));
        root.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            Ui.paintBars(window);
            window.setBackgroundDrawable(new ColorDrawable(Ui.BG));
        }
        Ui.still(dialog);
        dialog.setOnDismissListener(d -> {
            if (!selected.equals(initial)) {
                profiles.setSelectedApps(selected);
                onChanged.run();
            }
        });
        dialog.show();
        updateCount();

        new Thread(() -> {
            List<AppCatalog.App> apps = AppCatalog.launchableApps(activity.getApplicationContext());
            activity.runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                all.clear();
                all.addAll(apps);
                List<String> packages = new ArrayList<>();
                for (AppCatalog.App app : apps) packages.add(app.packageName);
                icons.preload(packages);   // every icon ready before you scroll to it
                filter();
            });
        }, "ThorControls-AppList").start();
    }

    private void setOnlySelected(boolean only) {
        onlySelected = only;
        allChip.setBackground(ui.pressable(ui.rounded(only ? Ui.CARD : Ui.ACCENT, 16, 0), 16));
        allChip.setTextColor(only ? Ui.WHITE : Ui.BG);
        selectedChip.setBackground(ui.pressable(ui.rounded(only ? Ui.ACCENT : Ui.CARD, 16, 0), 16));
        selectedChip.setTextColor(only ? Ui.BG : Ui.WHITE);
        filter();
    }

    private void filter() {
        shown.clear();
        for (AppCatalog.App app : all) {
            if (onlySelected && !selected.contains(app.packageName)) continue;
            if (!query.isEmpty() && !app.label.toLowerCase(Locale.ROOT).contains(query)
                    && !app.packageName.toLowerCase(Locale.ROOT).contains(query)) continue;
            shown.add(app);
        }
        adapter.notifyDataSetChanged();
        if (all.isEmpty()) status.setText("Loading apps…");
        else if (shown.isEmpty()) status.setText(onlySelected ? "No apps selected yet." : "No apps match.");
        status.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        updateCount();
    }

    private void toggle(AppCatalog.App app) {
        if (!selected.remove(app.packageName)) selected.add(app.packageName);
        adapter.notifyDataSetChanged();
        updateCount();
    }

    private void updateCount() {
        int installed = 0;
        for (AppCatalog.App app : all) if (selected.contains(app.packageName)) installed++;
        count.setText(all.isEmpty() ? selected.size() + " selected"
                : installed + " of " + all.size() + " apps selected");
    }

    private final class Adapter extends BaseAdapter {
        @Override public int getCount() { return shown.size(); }
        @Override public Object getItem(int position) { return shown.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row row = convertView == null ? new Row() : (Row) convertView.getTag();
            AppCatalog.App app = shown.get(position);
            row.name.setText(app.label);
            row.pkg.setText(app.packageName);
            ui.setTicked(row.check, selected.contains(app.packageName));
            icons.load(row.icon, app.packageName);
            return row.view;
        }
    }

    /** One recycled list row: icon, name and package, checkmark at the end. */
    private final class Row {
        final LinearLayout view = new LinearLayout(activity);
        final ImageView icon = new ImageView(activity);
        final TextView name = ui.text("", 15, Ui.WHITE, true);
        final TextView pkg = ui.text("", 11, Ui.MUTED, false);
        final TextView check = ui.tickBox(false);

        Row() {
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(ui.dp(2), ui.dp(8), ui.dp(2), ui.dp(8));
            view.setMinimumHeight(ui.dp(60));
            view.setBackground(ui.pressable(null, 12));
            view.setLayoutParams(new AbsListView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(ui.dp(36), ui.dp(36));
            ip.rightMargin = ui.dp(14);
            view.addView(icon, ip);
            LinearLayout labels = new LinearLayout(activity);
            labels.setOrientation(LinearLayout.VERTICAL);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            pkg.setSingleLine(true);
            pkg.setEllipsize(TextUtils.TruncateAt.MIDDLE);
            labels.addView(name);
            labels.addView(pkg);
            view.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            // The whole row toggles; the box only shows the state.
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(ui.dp(24), ui.dp(24));
            cp.leftMargin = ui.dp(12);
            cp.rightMargin = ui.dp(6);
            view.addView(check, cp);
            view.setTag(this);
        }
    }
}
