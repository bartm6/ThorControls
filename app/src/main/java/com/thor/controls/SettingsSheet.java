package com.thor.controls;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Full-screen settings: bottom screen, permissions, updates and backups. */
final class SettingsSheet {
    private final MainActivity activity;
    private final ProfileStore profiles;
    private final Ui ui;
    private Dialog dialog;
    private LinearLayout body;

    private boolean showPairing;
    private String grantResult;

    SettingsSheet(MainActivity activity, ProfileStore profiles) {
        this.activity = activity;
        this.profiles = profiles;
        this.ui = new Ui(activity);
    }

    boolean isShowing() { return dialog != null && dialog.isShowing(); }

    void show() {
        dialog = new Dialog(activity, R.style.FullScreenDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Ui.BG);

        LinearLayout bar = new LinearLayout(activity);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(20), ui.dp(18), ui.dp(12), ui.dp(4));
        bar.addView(ui.title("Settings"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView done = ui.textButton("Done", Ui.ACCENT);
        done.setOnClickListener(v -> dialog.dismiss());
        bar.addView(done);
        root.addView(bar);

        ScrollView scroll = new ScrollView(activity);
        scroll.setClipToPadding(false);
        Ui.still(scroll);
        body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(32));
        scroll.addView(body);
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            Ui.paintBars(window);
            window.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(Ui.BG));
        }
        dialog.setOnDismissListener(d -> activity.onSettingsClosed());
        Ui.still(dialog);
        refresh();
        dialog.show();
    }

    /** Redraws everything (e.g. after returning from Android's permission screens). */
    void refresh() {
        if (body == null) return;
        body.removeAllViews();
        drawBottomScreen();
        drawCharging();
        drawScreensTest();
        drawPermissions();
        drawApp();
    }

    // ------------------------------------------------------------ bottom screen

    private void drawBottomScreen() {
        body.addView(ui.heading("Bottom screen"));
        boolean on = profiles.bottomSleepEnabled();
        TextView toggle = ui.onOff(on);
        toggle.setContentDescription("Bottom screen sleep");
        toggle.setOnClickListener(v -> {
            profiles.setBottomSleepEnabled(!on);
            refresh();
        });
        row("Sleep when not touched", on
                ? "Double-tap the black screen to wake it."
                : "Turns the bottom screen black after a while without a touch.", toggle, null);
        if (on) {
            TextView value = ui.text(shortSeconds(profiles.bottomSleepSeconds()), 15, Ui.ACCENT, true);
            row("Sleep after", null, value, this::editSleepSeconds);
            note("To keep it awake for a game, turn on Sleep off next to it in your list.");
            if (!isMonitoringEnabled(activity))
                note("Needs App detection, below.");
        }
    }

    private void editSleepSeconds() {
        EditText field = new EditText(activity);
        field.setSingleLine(true);
        field.setInputType(InputType.TYPE_CLASS_NUMBER);
        String current = String.valueOf(profiles.bottomSleepSeconds());
        field.setText(current);
        field.setSelection(current.length());
        LinearLayout wrapper = new LinearLayout(activity);
        wrapper.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        wrapper.addView(field, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog ask = new AlertDialog.Builder(activity)
                .setTitle("Sleep after (seconds)")
                .setView(wrapper)
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Save", null)
                .create();
        ask.setOnShowListener(d -> ask.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            int seconds;
            try {
                seconds = Integer.parseInt(field.getText().toString().trim());
            } catch (NumberFormatException e) {
                seconds = -1;
            }
            if (seconds < ProfileStore.MIN_SLEEP_SECONDS || seconds > ProfileStore.MAX_SLEEP_SECONDS) {
                field.setError("Use " + ProfileStore.MIN_SLEEP_SECONDS + " to "
                        + ProfileStore.MAX_SLEEP_SECONDS + " seconds");
                return;
            }
            profiles.setBottomSleepSeconds(seconds);
            ask.dismiss();
            refresh();
        }));
        ask.show();
    }

    /** 45 → "45 s", 90 → "1 min 30 s", 3600 → "1 h". */
    static String shortSeconds(int seconds) {
        if (seconds < 60) return seconds + " s";
        int h = seconds / 3600, m = (seconds % 3600) / 60, s = seconds % 60;
        StringBuilder out = new StringBuilder();
        if (h > 0) out.append(h).append(" h");
        if (m > 0) out.append(out.length() > 0 ? " " : "").append(m).append(" min");
        if (s > 0) out.append(out.length() > 0 ? " " : "").append(s).append(" s");
        return out.toString();
    }

    // ------------------------------------------------------------ charging

    private void drawCharging() {
        body.addView(ui.heading("Charging"));
        boolean on = profiles.chargeFixEnabled();
        TextView toggle = ui.onOff(on);
        toggle.setContentDescription("Fix charging loop");
        toggle.setOnClickListener(v -> {
            profiles.setChargeFixEnabled(!on);
            refresh();
        });
        row("Fix charging loop", "If the charger keeps connecting and disconnecting, Charging "
                + "separation is switched off and on again automatically. Your setting is put back.",
                toggle, null);

        long last = profiles.chargeFixLast();
        String when = last == 0 ? "Hasn't run yet."
                : "Last run " + android.text.format.DateUtils.getRelativeTimeSpanString(last,
                        System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS) + ".";
        TextView run = ui.textButton("Run now", Ui.ACCENT);
        run.setOnClickListener(v -> {
            ChargingLoopGuard guard = ChargingLoopGuard.current();
            if (guard == null) {
                android.widget.Toast.makeText(activity, "Turn on App detection first, below",
                        android.widget.Toast.LENGTH_LONG).show();
                return;
            }
            guard.fixNow();
            android.widget.Toast.makeText(activity, "Fixing… this takes up to a minute",
                    android.widget.Toast.LENGTH_SHORT).show();
        });
        row("Fix it now", when, run, null);
        if (on && !isMonitoringEnabled(activity)) note("Needs App detection, below.");
    }

    // ------------------------------------------------------------ screens (test)

    /** Temporary: does AYN's bridge have the rights to move apps between screens? */
    private void drawScreensTest() {
        body.addView(ui.heading("Screens (test)"));
        TextView down = ui.textButton("Move down", Ui.ACCENT);
        down.setOnClickListener(v -> testMove(true));
        row("Move this app to the bottom screen", "Tests moving apps through AYN's system bridge.",
                down, null);
        TextView up = ui.textButton("Move up", Ui.ACCENT);
        up.setOnClickListener(v -> testMove(false));
        row("Move this app to the top screen", null, up, null);
    }

    private void testMove(boolean toBottom) {
        int task = activity.getTaskId();
        int display = toBottom ? bottomDisplayId() : android.view.Display.DEFAULT_DISPLAY;
        new Thread(() -> {
            String list = RateController.taskList();
            String moved = RateController.moveTaskToDisplay(task, display);
            String report = "Task " + task + " to display " + display + "\n\n"
                    + "App list via bridge: " + (list == null ? "no answer"
                            : list.trim().isEmpty() ? "empty" : list.trim().split("\n").length + " lines")
                    + "\nMove result: " + (moved == null ? "no answer"
                            : moved.trim().isEmpty() ? "nothing printed (usually means it worked)" : moved.trim());
            android.util.Log.i("ThorControls", "Screen move test: " + report.replace("\n", " | ")
                    + (list == null ? "" : "\n" + list));
            activity.runOnUiThread(() -> new AlertDialog.Builder(activity)
                    .setTitle("Screen move test")
                    .setMessage(report)
                    .setPositiveButton("OK", null)
                    .show());
        }, "ThorControls-ScreenTest").start();
    }

    private int bottomDisplayId() {
        android.hardware.display.DisplayManager dm =
                activity.getSystemService(android.hardware.display.DisplayManager.class);
        if (dm == null) return 4;
        if (dm.getDisplay(4) != null) return 4;
        for (android.view.Display d : dm.getDisplays())
            if (d.getDisplayId() != android.view.Display.DEFAULT_DISPLAY) return d.getDisplayId();
        return 4;
    }

    // ------------------------------------------------------------ permissions

    private void drawPermissions() {
        body.addView(ui.heading("Permissions"));
        permission("Modify system settings", "Lets the app change the refresh rate.",
                Settings.System.canWrite(activity), "Allow",
                () -> activity.startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + activity.getPackageName()))));
        permission("App detection", "Sees which app is open (accessibility).",
                isMonitoringEnabled(activity), "Turn on",
                () -> activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        boolean games = LocalAdbGrant.granted(activity);
        permission("Game detection", "Optional. Separate rates per RetroArch or Steam game.",
                games, "Enable", this::grantGameDetection);
        if (!games && grantResult != null) note(grantResult);
        if (!games && showPairing) drawPairing();
    }

    private void permission(String name, String detail, boolean granted, String actionLabel,
                            Runnable action) {
        View end;
        if (granted) {
            end = ui.text("Allowed", 13, Ui.SUCCESS, true);
        } else {
            Button button = ui.action(actionLabel);
            button.setOnClickListener(v -> action.run());
            end = button;
        }
        row(name, detail, end, null);
    }

    private void grantGameDetection() {
        grantResult = "Setting up…";
        refresh();
        new Thread(() -> {
            RateController.grantOwnDumpPermission();
            boolean granted = LocalAdbGrant.granted(activity.getApplicationContext());
            activity.runOnUiThread(() -> {
                if (!isShowing()) return;
                showPairing = !granted;
                grantResult = granted ? null
                        : "Automatic setup isn't available on this firmware. Pair over wireless debugging instead:";
                refresh();
            });
        }, "ThorPermissionGrant").start();
    }

    private void drawPairing() {
        LinearLayout box = ui.card();
        TextView open = ui.textButton("Open Wireless debugging", Ui.ACCENT);
        open.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        open.setPadding(0, 0, 0, 0);
        open.setOnClickListener(v -> activity.startActivity(
                new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)));
        box.addView(open);
        EditText port = input("Pairing port", false);
        EditText code = input("Pairing code (6 digits)", true);
        EditText connect = input("Connection port (optional)", false);
        box.addView(port);
        box.addView(code);
        box.addView(connect);
        TextView result = ui.text("", 12, Ui.MUTED, false);
        box.addView(result);
        Button pair = ui.action("Pair and enable");
        pair.setOnClickListener(v -> {
            pair.setEnabled(false);
            LocalAdbGrant.pairAndGrant(activity, port.getText().toString(),
                    code.getText().toString(), connect.getText().toString(),
                    (message, granted) -> activity.runOnUiThread(() -> {
                        if (!isShowing()) return;
                        pair.setEnabled(true);
                        result.setText(message);
                        if (granted && LocalAdbGrant.granted(activity)) {
                            showPairing = false;
                            grantResult = null;
                            refresh();
                        }
                    }));
        });
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pp.topMargin = ui.dp(10);
        box.addView(pair, pp);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bp.topMargin = ui.dp(8);
        body.addView(box, bp);
    }

    private EditText input(String hint, boolean secret) {
        EditText field = new EditText(activity);
        field.setSingleLine(true);
        field.setHint(hint);
        field.setHintTextColor(Ui.MUTED);
        field.setTextColor(Ui.WHITE);
        field.setTextSize(15);
        field.setInputType(InputType.TYPE_CLASS_NUMBER
                | (secret ? InputType.TYPE_NUMBER_VARIATION_PASSWORD : 0));
        return field;
    }

    // ------------------------------------------------------------ app

    private void drawApp() {
        body.addView(ui.heading("App"));
        TextView check = ui.textButton("Check for updates", Ui.ACCENT);
        check.setOnClickListener(v -> activity.checkForUpdates());
        row("Version " + activity.installedVersionName(), null, check, null);
        row("Back up settings", "Saves your apps and rates to a file.", null, activity::startBackup);
        row("Restore settings", "Replaces everything with a backup file.", null, activity::startRestore);
    }

    // ------------------------------------------------------------ building blocks

    /** A settings row: name (and detail) on the left, an optional control on the right. */
    private void row(String name, String detail, View end, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(56));
        row.setPadding(0, ui.dp(8), 0, ui.dp(8));
        LinearLayout labels = new LinearLayout(activity);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(ui.text(name, 15, Ui.WHITE, true));
        if (detail != null) {
            TextView d = ui.text(detail, 13, Ui.MUTED, false);
            d.setPadding(0, ui.dp(2), 0, 0);
            labels.addView(d);
        }
        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (end != null) {
            LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ep.leftMargin = ui.dp(12);
            row.addView(end, ep);
        }
        if (onClick != null) {
            ui.makePressable(row, 10);
            row.setOnClickListener(v -> onClick.run());
        }
        body.addView(row);
        body.addView(ui.divider(0));
    }

    private void note(String text) {
        TextView v = ui.text(text, 13, Ui.MUTED, false);
        v.setPadding(0, ui.dp(8), 0, ui.dp(4));
        body.addView(v);
    }

    static boolean isMonitoringEnabled(Context context) {
        AccessibilityManager manager = context.getSystemService(AccessibilityManager.class);
        if (manager == null) return false;
        ComponentName required = new ComponentName(context, AppMonitorService.class);
        for (AccessibilityServiceInfo info : manager.getEnabledAccessibilityServiceList(
                AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
            if (info.getResolveInfo() == null || info.getResolveInfo().serviceInfo == null) continue;
            ComponentName actual = new ComponentName(info.getResolveInfo().serviceInfo.packageName,
                    info.getResolveInfo().serviceInfo.name);
            if (actual.equals(required)) return true;
        }
        return false;
    }
}
