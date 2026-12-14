package com.muse.questvoice;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * Cyberpunk/gaming theme helpers (v0.5.0 UI redesign).
 *
 * Everything is programmatic — GradientDrawable/StateListDrawable and
 * built-in fonts only, no AndroidX, no image assets — because the build
 * is a manual aapt/javac/d8 pipeline with nothing vendored.
 *
 * Palette: near-black blue background, neon cyan primary, neon magenta
 * secondary, acid yellow + matrix green accents. High contrast and big
 * targets on purpose: the primary user is a kid glancing at the phone
 * while wearing a Quest headset.
 */
final class CyberUi {

    static final int BG        = 0xFF05070D;   // near-black blue
    static final int PANEL     = 0xFF0B1120;   // panel fill
    static final int PANEL_ALT = 0xFF0E1628;
    static final int CYAN      = 0xFF00E5FF;
    static final int MAGENTA   = 0xFFFF2E9E;
    static final int YELLOW    = 0xFFFFE600;
    static final int GREEN     = 0xFF39FF6A;
    static final int RED       = 0xFFFF3B3B;
    static final int TEXT      = 0xFFE8F6FF;
    static final int DIM       = 0xFF8FA8BC;
    static final int FAINT     = 0xFF54687A;

    /** Accent cycle for soundboard pads. */
    static final int[] PAD_ACCENTS = {CYAN, MAGENTA, YELLOW, GREEN};

    private CyberUi() { }

    static int dp(Context c, float v) {
        return (int) TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v,
                c.getResources().getDisplayMetrics());
    }

    /** Same color at a given alpha (0..255). */
    static int alpha(int color, int a) {
        return (a << 24) | (color & 0x00FFFFFF);
    }

    /** Dark panel with a neon outline and clipped-corner feel (small radius). */
    static GradientDrawable panel(Context c, int strokeColor, int fill) {
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.RECTANGLE);
        d.setColor(fill);
        d.setCornerRadius(dp(c, 6));
        d.setStroke(Math.max(2, dp(c, 1.5f)), strokeColor);
        return d;
    }

    /**
     * Soundboard pad background: dark fill, thick neon border; pressed
     * state floods with the accent color so a tap is unmistakable even
     * in peripheral vision.
     */
    static StateListDrawable padBackground(Context c, int accent) {
        GradientDrawable normal = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{alpha(accent, 0x2E), PANEL});
        normal.setCornerRadius(dp(c, 10));
        normal.setStroke(Math.max(3, dp(c, 2.5f)), accent);

        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(accent);
        pressed.setCornerRadius(dp(c, 10));
        pressed.setStroke(Math.max(3, dp(c, 2.5f)), Color.WHITE);

        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{}, normal);
        return states;
    }

    /** Big soundboard pad: emoji + name, huge touch target. */
    static Button pad(Context c, String text, int accent) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(19);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextColor(TEXT);
        b.setGravity(Gravity.CENTER);
        b.setBackground(padBackground(c, accent));
        b.setPadding(dp(c, 8), dp(c, 10), dp(c, 8), dp(c, 10));
        return b;
    }

    /** Wide neon action button (bridge start/stop, local, export...). */
    static Button actionButton(Context c, String text, int accent) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        b.setTextColor(accent);
        b.setGravity(Gravity.CENTER);
        GradientDrawable normal = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{alpha(accent, 0x33), PANEL});
        normal.setCornerRadius(dp(c, 8));
        normal.setStroke(Math.max(3, dp(c, 2f)), accent);
        GradientDrawable pressed = new GradientDrawable();
        pressed.setColor(alpha(accent, 0x99));
        pressed.setCornerRadius(dp(c, 8));
        pressed.setStroke(Math.max(3, dp(c, 2f)), Color.WHITE);
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_pressed}, pressed);
        states.addState(new int[]{}, normal);
        b.setBackground(states);
        b.setPadding(dp(c, 12), dp(c, 14), dp(c, 12), dp(c, 14));
        return b;
    }

    /** Smaller selectable option (gadget profiles). Selected = flooded. */
    static void styleOption(Context c, Button b, boolean selected, int accent) {
        b.setTextColor(selected ? BG : TEXT);
        GradientDrawable d = new GradientDrawable();
        d.setColor(selected ? accent : PANEL_ALT);
        d.setCornerRadius(dp(c, 6));
        d.setStroke(Math.max(2, dp(c, 1.5f)),
                selected ? accent : alpha(accent, 0x88));
        b.setBackground(d);
    }

    static Button optionButton(Context c, String text) {
        Button b = new Button(c);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(15);
        b.setTypeface(Typeface.MONOSPACE);
        b.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        b.setPadding(dp(c, 14), dp(c, 12), dp(c, 14), dp(c, 12));
        styleOption(c, b, false, CYAN);
        return b;
    }

    /** Section heading: monospace, letter-spaced, neon. */
    static TextView heading(Context c, String text, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(16);
        t.setTextColor(color);
        t.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        if (Build.VERSION.SDK_INT >= 21) t.setLetterSpacing(0.18f);
        t.setPadding(0, dp(c, 18), 0, dp(c, 8));
        return t;
    }

    static TextView body(Context c, String text, float sp, int color) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    static void tintSlider(SeekBar s, int accent) {
        if (Build.VERSION.SDK_INT >= 21) {
            ColorStateList tint = ColorStateList.valueOf(accent);
            s.setProgressTintList(tint);
            s.setThumbTintList(tint);
            s.setProgressBackgroundTintList(
                    ColorStateList.valueOf(alpha(accent, 0x40)));
        }
    }

    static void tintCheckBox(CheckBox c, int accent) {
        c.setTextColor(TEXT);
        c.setTextSize(15);
        if (Build.VERSION.SDK_INT >= 21) {
            c.setButtonTintList(ColorStateList.valueOf(accent));
        }
    }
}
