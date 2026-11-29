package com.thor.controls;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Design tokens and view builders.
 *
 * Very dark gray, never pure black: on OLED panels, pixels that are fully
 * off switch back on slowly, which smears moving dark shapes while
 * scrolling ("black smear"). Colour carries meaning: 60 Hz is blue, 120 Hz
 * is amber, so a glance down the list shows how each app runs.
 */
final class Ui {
    static final int BG = Color.rgb(0x14, 0x16, 0x1A);        // page (not #000: no OLED smear)
    static final int CARD = Color.rgb(0x1F, 0x22, 0x28);      // raised surface
    static final int DIVIDER = Color.rgb(0x30, 0x35, 0x3D);   // hairlines, idle controls
    static final int WHITE = Color.rgb(0xEC, 0xEF, 0xF3);     // primary text
    static final int MUTED = Color.rgb(0x8A, 0x92, 0x9C);     // secondary text
    static final int SOFT = Color.rgb(0xA6, 0xAD, 0xB6);      // the /group after an app's name
    static final int TOGGLE_ON = Color.rgb(0x48, 0x4F, 0x59); // filled on/off pill
    static final int HZ60 = Color.rgb(0x7F, 0xB2, 0xFF);      // 60 Hz, also the UI accent
    static final int HZ120 = Color.rgb(0xFF, 0xB5, 0x47);     // 120 Hz
    static final int ACCENT = HZ60;
    static final int SUCCESS = Color.rgb(0x6F, 0xD3, 0xA0);
    private static final int PRESS = 0x24FFFFFF;

    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface NUMERALS = Typeface.create("sans-serif-condensed", Typeface.BOLD);

    private final Context context;
    private final float density;

    Ui(Context context) {
        this.context = context;
        this.density = context.getResources().getDisplayMetrics().density;
    }

    int dp(int value) { return Math.round(density * value); }

    // ------------------------------------------------------------ text

    TextView text(String value, int sp, int color, boolean bold) {
        TextView v = new TextView(context);
        v.setText(value);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(MEDIUM);
        return v;
    }

    TextView title(String value) {
        TextView v = text(value, 20, WHITE, true);
        v.setLetterSpacing(-0.01f);
        return v;
    }

    /** Sentence-case section heading. */
    TextView heading(String value) {
        TextView v = text(value, 13, MUTED, true);
        v.setPadding(0, dp(22), 0, dp(6));
        return v;
    }

    TextView singleLine(String value, int sp, int color, boolean bold) {
        TextView v = text(value, sp, color, bold);
        v.setSingleLine(true);
        v.setEllipsize(TextUtils.TruncateAt.END);
        return v;
    }

    // ------------------------------------------------------------ surfaces

    GradientDrawable rounded(int fill, int radius, int border) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(radius));
        if (border != 0) bg.setStroke(dp(1), border);
        return bg;
    }

    /** Touch ripple and d-pad focus highlight on top of an optional background. */
    Drawable pressable(Drawable content, int radius) {
        GradientDrawable mask = rounded(Color.WHITE, radius, 0);
        return new RippleDrawable(ColorStateList.valueOf(PRESS), content, mask);
    }

    /** No motion at all on a scrolling container: no stretch, no fading scroll bar or edges. */
    static void still(View scroller) {
        scroller.setOverScrollMode(View.OVER_SCROLL_NEVER);
        scroller.setVerticalScrollBarEnabled(false);
        scroller.setHorizontalScrollBarEnabled(false);
        scroller.setVerticalFadingEdgeEnabled(false);
        scroller.setHorizontalFadingEdgeEnabled(false);
    }

    /** Dialogs appear and disappear instantly. */
    static void still(android.app.Dialog dialog) {
        if (dialog.getWindow() != null) dialog.getWindow().setWindowAnimations(0);
    }

    /** Status and navigation bars in the app's background colour (while this window shows). */
    static void paintBars(android.view.Window window) {
        if (window == null) return;
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                | android.view.WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
        window.setStatusBarColor(BG);
        window.setNavigationBarColor(BG);
    }

    void makePressable(View view, int radius) {
        view.setBackground(pressable(null, radius));
        view.setFocusable(true);
    }

    View divider(int insetLeft) {
        View line = new View(context);
        line.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1) / 2));
        lp.leftMargin = insetLeft;
        line.setLayoutParams(lp);
        return line;
    }

    LinearLayout card() {
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(14), dp(16), dp(14));
        panel.setBackground(rounded(CARD, 14, 0));
        return panel;
    }

    // ------------------------------------------------------------ controls

    /** Filled pill button for the main action of a screen. */
    Button action(String label) {
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setTypeface(MEDIUM);
        button.setTextSize(14);
        button.setTextColor(BG);
        button.setStateListAnimator(null);
        button.setBackground(pressable(rounded(ACCENT, 20, 0), 20));
        button.setMinHeight(dp(40));
        button.setMinimumHeight(dp(40));
        button.setPadding(dp(18), 0, dp(18), 0);
        return button;
    }

    /** Quiet text-only button. */
    TextView textButton(String label, int color) {
        TextView v = text(label, 14, color, true);
        v.setGravity(Gravity.CENTER);
        v.setMinHeight(dp(40));
        v.setPadding(dp(12), 0, dp(12), 0);
        makePressable(v, 20);
        return v;
    }

    /** Small selectable pill (filters). */
    TextView chip(String label, boolean selected, int selectedColor, int sp, int vPad) {
        TextView chip = text(label, sp, selected ? BG : WHITE, true);
        chip.setGravity(Gravity.CENTER);
        chip.setMaxLines(1);
        chip.setPadding(dp(14), dp(vPad), dp(14), dp(vPad));
        chip.setBackground(pressable(rounded(selected ? selectedColor : CARD, 16, 0), 16));
        chip.setFocusable(true);
        return chip;
    }

    /** Static On/Off pill (no sliding knob). Update it with {@link #setOnOff}. */
    TextView onOff(boolean on) {
        TextView v = text("", 13, WHITE, true);
        v.setGravity(Gravity.CENTER);
        v.setMinWidth(dp(56));
        v.setMinHeight(dp(32));
        v.setPadding(dp(12), 0, dp(12), 0);
        v.setFocusable(true);
        setOnOff(v, on);
        return v;
    }

    void setOnOff(TextView v, boolean on) {
        v.setText(on ? "On" : "Off");
        v.setTextColor(on ? BG : MUTED);
        v.setBackground(pressable(rounded(on ? SUCCESS : CARD, 16, on ? 0 : DIVIDER), 16));
    }

    /** Static tick box (no animated check). Update it with {@link #setTicked}. */
    TextView tickBox(boolean ticked) {
        TextView v = text("", 14, BG, true);
        v.setGravity(Gravity.CENTER);
        setTicked(v, ticked);
        return v;
    }

    void setTicked(TextView v, boolean ticked) {
        v.setText(ticked ? "✓" : "");
        v.setBackground(rounded(ticked ? ACCENT : Color.TRANSPARENT, 6, ticked ? 0 : MUTED));
    }

    /** Colour of a refresh rate; 0 (manual / inherit) is neutral. */
    static int rateColor(int hz) {
        return hz == 120 ? HZ120 : hz == 60 ? HZ60 : DIVIDER;
    }

    interface RatePick { void onPick(int hz); }

    /**
     * The refresh-rate switch: [inherit | 60 | 120] in one pill. The chosen
     * segment fills with its rate's colour.
     */
    LinearLayout rateSwitch(String inheritLabel, int current, RatePick onPick) {
        LinearLayout pill = new LinearLayout(context);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setPadding(dp(3), dp(3), dp(3), dp(3));
        pill.setBackground(rounded(CARD, 18, DIVIDER));
        String[] labels = { inheritLabel, "60", "120" };
        int[] values = { 0, 60, 120 };
        for (int i = 0; i < values.length; i++) {
            int hz = values[i];
            boolean on = current == hz;
            TextView seg = text(labels[i], hz == 0 ? 12 : 15, on ? (hz == 0 ? WHITE : BG) : MUTED, false);
            seg.setTypeface(hz == 0 ? MEDIUM : NUMERALS);
            seg.setGravity(Gravity.CENTER);
            seg.setMaxLines(1);
            seg.setMinWidth(dp(hz == 0 ? 62 : 46));
            seg.setMinHeight(dp(32));
            seg.setPadding(dp(8), 0, dp(8), 0);
            seg.setBackground(pressable(on ? rounded(rateColor(hz), 15, 0) : null, 15));
            seg.setFocusable(true);
            seg.setContentDescription("Refresh rate " + (hz == 0 ? inheritLabel : hz + " hertz")
                    + (on ? ", selected" : ""));
            seg.setOnClickListener(v -> { if (!on) onPick.onPick(hz); });
            pill.addView(seg, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return pill;
    }

    interface Pick { void onPick(int index); }

    /** A choice between a few options, in the same pill style as the rate switch. */
    LinearLayout segments(String[] labels, int selected, String description, Pick onPick) {
        LinearLayout pill = new LinearLayout(context);
        pill.setPadding(dp(3), dp(3), dp(3), dp(3));
        pill.setBackground(rounded(CARD, 18, DIVIDER));
        for (int i = 0; i < labels.length; i++) {
            int index = i;
            boolean on = i == selected;
            TextView seg = text(labels[i], 13, on ? BG : MUTED, true);
            seg.setGravity(Gravity.CENTER);
            seg.setMaxLines(1);
            seg.setMinWidth(dp(56));
            seg.setMinHeight(dp(32));
            seg.setPadding(dp(10), 0, dp(10), 0);
            seg.setBackground(pressable(on ? rounded(ACCENT, 15, 0) : null, 15));
            seg.setFocusable(true);
            seg.setContentDescription(description + " " + labels[i] + (on ? ", selected" : ""));
            seg.setOnClickListener(v -> { if (!on) onPick.onPick(index); });
            pill.addView(seg, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        return pill;
    }

    /**
     * An on/off option in the same pill style as the rate switch. On: filled,
     * with a tick, so it reads as something switched on.
     */
    LinearLayout togglePill(String label, boolean on, String description, Runnable onToggle) {
        LinearLayout pill = new LinearLayout(context);
        pill.setPadding(dp(3), dp(3), dp(3), dp(3));
        pill.setBackground(rounded(CARD, 18, DIVIDER));
        TextView seg = text((on ? "✓ " : "") + label, 12, on ? WHITE : MUTED, true);
        seg.setGravity(Gravity.CENTER);
        seg.setMaxLines(1);
        seg.setMinHeight(dp(32));
        seg.setPadding(dp(12), 0, dp(12), 0);
        seg.setBackground(pressable(on ? rounded(TOGGLE_ON, 15, 0) : null, 15));
        seg.setFocusable(true);
        seg.setContentDescription(description + (on ? ", on" : ", off"));
        seg.setOnClickListener(v -> onToggle.run());
        pill.addView(seg, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return pill;
    }

}
