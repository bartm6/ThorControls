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
        drawScreens();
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

    // ------------------------------------------------------------ screens

    private void drawScreens() {
        body.addView(ui.heading("Screens"));
        boolean on = profiles.screenGesturesEnabled();
        TextView toggle = ui.onOff(on);
        toggle.setContentDescription("Start button gestures");
        toggle.setOnClickListener(v -> {
            profiles.setScreenGesturesEnabled(!on);
            refresh();
        });
        row("Start button gestures", "Hold Start and let go to swap the screens. Hold Start and "
                + "press down (or A) to move the top app down, or up (or Y) to move the bottom app "
                + "up. While Start is held, the game gets no other input. A quick Start tap still "
                + "works in games.", toggle, null);
        if (on && !isMonitoringEnabled(activity))
            note("Needs App detection, below. After updating, turn App detection off and on once.");
        boolean fit = RateController.appsResizable(activity);
        TextView fitToggle = ui.onOff(fit);
        fitToggle.setContentDescription("Fit apps to each screen");
        fitToggle.setOnClickListener(v -> new Thread(() -> {
            boolean done = RateController.setAppsResizable(!fit);
            activity.runOnUiThread(() -> {
                if (!done) android.widget.Toast.makeText(activity, "Couldn't change it (AYN bridge)",
                        android.widget.Toast.LENGTH_SHORT).show();
                else if (!fit) android.widget.Toast.makeText(activity, "Restart the Thor once to apply",
                        android.widget.Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "fit-apps").start());
        row("Fit apps to each screen", "Apps take the size of the screen they move to, instead of "
                + "being cut off or getting side bars. Android's \"Force activities to be resizable\" "
                + "option; needs one restart of the Thor. Some apps restart when moved.", fitToggle, null);
        TextView test = ui.textButton("Test", Ui.ACCENT);
        test.setOnClickListener(v -> buttonTest());
        row("Button test", "Shows how the Thor reports each button you press.", test, null);
        TextView last = ui.textButton("Show", Ui.ACCENT);
        last.setOnClickListener(v -> new AlertDialog.Builder(activity)
                .setTitle("Last gesture")
                .setMessage(ScreenMover.lastReport())
                .setPositiveButton("OK", null)
                .show());
        row("Last gesture", "What happened, step by step.", last, null);
    }

    /**
     * Lists every input while open: buttons the service sees (key filter) and
     * joystick-style input only the app sees (a D-pad reported as a "hat" axis).
     */
    private void buttonTest() {
        TextView log = ui.text("Press Start and the bottom and top face buttons…\n", 14, Ui.WHITE, false);
        log.setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(12));
        log.setMinLines(10);
        log.setFocusable(true);
        log.setFocusableInTouchMode(true);
        java.util.ArrayDeque<String> lines = new java.util.ArrayDeque<>();
        Runnable show = () -> log.setText(String.join("\n", lines));
        java.util.function.Consumer<String> add = line -> {
            if (lines.size() >= 12) lines.removeFirst();
            lines.addLast(line);
            show.run();
        };
        float[] hat = new float[2];
        log.setOnGenericMotionListener((v, e) -> {
            float x = e.getAxisValue(android.view.MotionEvent.AXIS_HAT_X);
            float y = e.getAxisValue(android.view.MotionEvent.AXIS_HAT_Y);
            if (x != hat[0] || y != hat[1]) {
                hat[0] = x;
                hat[1] = y;
                String dir = y > 0.5f ? "down" : y < -0.5f ? "up" : x > 0.5f ? "right" : x < -0.5f ? "left" : "released";
                add.accept("App: D-pad as joystick axis (hat): " + dir);
            }
            return true;
        });
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Button test")
                .setView(log)
                .setPositiveButton("Done", null)
                .create();
        dialog.setOnShowListener(d -> {
            log.requestFocus();
            ScreenMover.watch(event -> {
                if (event.getAction() != android.view.KeyEvent.ACTION_DOWN || event.getRepeatCount() > 0) return;
                add.accept("Service: button " + android.view.KeyEvent.keyCodeToString(event.getKeyCode())
                        .replace("KEYCODE_", "") + " (" + event.getKeyCode() + ")");
            });
        });
        dialog.setOnDismissListener(d -> ScreenMover.stopWatching());
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (keyCode == android.view.KeyEvent.KEYCODE_BACK) return false;
            return true;                                // keep buttons inside the test
        });
        dialog.show();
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
        boolean games = DroidDeckProbe.hasPermission(activity);
        permission("Game detection", "Optional. Separate rates per DroidDeck Steam game.",
                games, "Enable", this::grantGameDetection);
        if (!games && grantResult != null) note(grantResult);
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
            boolean granted = DroidDeckProbe.hasPermission(activity.getApplicationContext());
            activity.runOnUiThread(() -> {
                if (!isShowing()) return;
                grantResult = granted ? null
                        : "Couldn't enable it: AYN's system bridge didn't grant the permission.";
                refresh();
            });
        }, "ThorPermissionGrant").start();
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
