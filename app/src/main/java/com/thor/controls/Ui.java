package com.thor.controls;

import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Shared colours and small view builders for the app's screens. */
final class Ui {
    static final int BG = Color.rgb(16, 20, 27);
    static final int CARD = Color.rgb(28, 35, 45);
    static final int MUTED = Color.rgb(153, 167, 184);
    static final int ACCENT = Color.rgb(133, 187, 255);
    static final int SUCCESS = Color.rgb(87, 207, 145);
    static final int WHITE = Color.rgb(242, 246, 251);
    static final int DIVIDER = Color.rgb(49, 60, 73);
    static final int DANGER = Color.rgb(240, 92, 107);

    private final Context context;
    private final float density;

    Ui(Context context) {
        this.context = context;
        this.density = context.getResources().getDisplayMetrics().density;
    }

    int dp(int value) { return Math.round(density * value); }

    TextView text(String value, int sp, int color, boolean bold) {
        TextView v = new TextView(context);
        v.setText(value);
        v.setTextSize(sp);
        v.setTextColor(color);
        if (bold) v.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return v;
    }

    GradientDrawable rounded(int fill, int radius, int border) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fill);
        bg.setCornerRadius(dp(radius));
        if (border != 0) bg.setStroke(dp(1), border);
        return bg;
    }

    LinearLayout card() {
        LinearLayout panel = new LinearLayout(context);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(dp(16), dp(16), dp(16), dp(16));
        panel.setBackground(rounded(CARD, 15, DIVIDER));
        return panel;
    }

    Button action(String label) {
        Button button = new Button(context);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextColor(BG);
        button.setBackground(rounded(ACCENT, 10, 0));
        button.setPadding(dp(12), dp(10), dp(12), dp(10));
        return button;
    }

    /** A selectable chip: filled when selected. */
    TextView chip(String label, boolean selected, int selectedColor, int sp, int vPad) {
        TextView chip = text(label, sp, selected ? BG : WHITE, true);
        chip.setGravity(Gravity.CENTER);
        chip.setMaxLines(1);
        chip.setPadding(dp(4), dp(vPad), dp(4), dp(vPad));
        chip.setBackground(rounded(selected ? selectedColor : DIVIDER, 9, 0));
        return chip;
    }
}
