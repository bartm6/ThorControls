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

/** Full-screen settings: missing permissions, bottom screen, charging, screens, app. */
final class SettingsSheet {
    private final MainActivity activity;
    private final ProfileStore profiles;
    private final Ui ui;
    private Dialog dialog;
    private LinearLayout body;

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
        drawPermissions();
        drawBottomScreen();
        drawCharging();
        drawScreens();
        drawApp();
    }

    // ------------------------------------------------------------ sections

    private void drawBottomScreen() {
        body.addView(ui.heading("Bottom screen"));
        boolean on = profiles.bottomSleepEnabled();
        row("Sleep when idle", on ? "Double-tap to wake" : null,
                onOff(on, "Bottom screen sleep", () -> profiles.setBottomSleepEnabled(!on)), null);
        if (on) row("Sleep after", null,
                ui.text(shortSeconds(profiles.bottomSleepSeconds()), 15, Ui.ACCENT, true), this::editSleepSeconds);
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
    private static String shortSeconds(int seconds) {
        if (seconds < 60) return seconds + " s";
        int h = seconds / 3600, m = (seconds % 3600) / 60, s = seconds % 60;
        StringBuilder out = new StringBuilder();
        if (h > 0) out.append(h).append(" h");
        if (m > 0) out.append(out.length() > 0 ? " " : "").append(m).append(" min");
        if (s > 0) out.append(out.length() > 0 ? " " : "").append(s).append(" s");
        return out.toString();
    }

    private void drawCharging() {
        body.addView(ui.heading("Charging"));
        boolean on = profiles.chargeFixEnabled();
        long last = profiles.chargeFixLast();
        String detail = !on ? "Stops connect/disconnect loops" : last == 0 ? "Hasn't run yet"
                : "Last run " + android.text.format.DateUtils.getRelativeTimeSpanString(last,
                        System.currentTimeMillis(), android.text.format.DateUtils.MINUTE_IN_MILLIS);
        row("Fix charging loop", detail,
                onOff(on, "Fix charging loop", () -> profiles.setChargeFixEnabled(!on)), null);
    }

    private void drawScreens() {
        body.addView(ui.heading("Screens"));
        boolean on = profiles.screenGesturesEnabled();
        int button = profiles.gestureButton();
        String hold = button == ProfileStore.HOLD_BACK ? "Back" : "Start";
        row("Screen gestures", on ? "Hold " + hold + ": let go to swap, add down or up to move" : null,
                onOff(on, "Screen gestures", () -> {
                    if (!on && !RateController.appsResizable(activity))
                        toast("Restart the Thor once so apps fit both screens");
                    profiles.setScreenGesturesEnabled(!on);
                }), null);
        if (on) row("Hold button", null, ui.segments(new String[] { "Start", "Back" },
                button == ProfileStore.HOLD_BACK ? 1 : 0, "Hold button", index -> {
                    profiles.setGestureButton(index == 1 ? ProfileStore.HOLD_BACK : ProfileStore.HOLD_START);
                    refresh();
                }), null);
        if (on) {
            int[] times = ProfileStore.HOLD_TIMES_MS;
            String[] labels = new String[times.length];
            int current = 0;
            for (int i = 0; i < times.length; i++) {
                labels[i] = String.format(java.util.Locale.ROOT, "%.1f s", times[i] / 1000f);
                if (times[i] == profiles.gestureHoldMs()) current = i;
            }
            row("Hold for", "Shorter presses go to the game as usual", ui.segments(labels, current,
                    "Hold for", index -> {
                        profiles.setGestureHoldMs(times[index]);
                        refresh();
                    }), null);
        }
    }

    /** Only what still needs allowing; nothing when all is set. */
    private void drawPermissions() {
        boolean write = Settings.System.canWrite(activity);
        boolean detection = isMonitoringEnabled(activity);
        boolean games = DroidDeckProbe.hasPermission(activity);
        if (write && detection && games) return;
        body.addView(ui.heading("Allow"));
        if (!write) permission("Modify system settings", "Allow",
                () -> activity.startActivity(new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + activity.getPackageName()))));
        if (!detection) permission("App detection", "Turn on",
                () -> activity.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        if (!games) permission("Game detection (optional)", "Enable", this::grantGameDetection);
    }

    private void permission(String name, String actionLabel, Runnable action) {
        Button button = ui.action(actionLabel);
        button.setOnClickListener(v -> action.run());
        row(name, null, button, null);
    }

    private void grantGameDetection() {
        new Thread(() -> {
            RateController.grantOwnDumpPermission();
            boolean granted = DroidDeckProbe.hasPermission(activity.getApplicationContext());
            activity.runOnUiThread(() -> {
                if (!granted) toast("AYN's bridge didn't grant it");
                if (isShowing()) refresh();
            });
        }, "ThorPermissionGrant").start();
    }

    private void drawApp() {
        body.addView(ui.heading("App"));
        TextView check = ui.textButton("Check for updates", Ui.ACCENT);
        check.setOnClickListener(v -> activity.checkForUpdates());
        row("Version " + activity.installedVersionName(), null, check, null);
        boolean pre = profiles.prereleaseUpdates();
        row("Prereleases", pre ? "Test builds and full releases" : "Full releases only",
                onOff(pre, "Prerelease updates", () -> profiles.setPrereleaseUpdates(!pre)), null);
        LinearLayout end = new LinearLayout(activity);
        TextView backup = ui.textButton("Back up", Ui.ACCENT);
        backup.setOnClickListener(v -> activity.startBackup());
        TextView restore = ui.textButton("Restore", Ui.ACCENT);
        restore.setOnClickListener(v -> activity.startRestore());
        end.addView(backup);
        end.addView(restore);
        row("Settings file", null, end, null);
    }

    // ------------------------------------------------------------ building blocks

    private TextView onOff(boolean on, String description, Runnable toggle) {
        TextView v = ui.onOff(on);
        v.setContentDescription(description);
        v.setOnClickListener(x -> {
            toggle.run();
            refresh();
        });
        return v;
    }

    private void toast(String text) {
        android.widget.Toast.makeText(activity, text, android.widget.Toast.LENGTH_SHORT).show();
    }

    /** A settings row: name (and a short detail) on the left, an optional control on the right. */
    private void row(String name, String detail, View end, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.dp(48));
        row.setPadding(0, ui.dp(4), 0, ui.dp(4));
        LinearLayout labels = new LinearLayout(activity);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(ui.singleLine(name, 15, Ui.WHITE, true));
        if (detail != null) labels.addView(ui.singleLine(detail, 12, Ui.MUTED, false));
        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        if (end != null) {
            LinearLayout.LayoutParams ep = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ep.leftMargin = ui.dp(8);
            row.addView(end, ep);
        }
        if (onClick != null) {
            ui.makePressable(row, 10);
            row.setOnClickListener(v -> onClick.run());
        }
        body.addView(row);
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
