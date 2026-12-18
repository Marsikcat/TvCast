package com.neon.tvcast;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.RadioButton;
import android.widget.TextView;

final class PhoneUi {
    static final int BACK = 0xFF10111C;
    static final int CARD = 0xFF1C1D2B;
    static final int FIELD = 0xFF11121C;
    static final int BORDER = 0xFF343446;
    static final int TEXT = 0xFFFFFBF9;
    static final int MUTED = 0xFFBBBBCD;
    static final int ACCENT = 0xFFFFAA76;
    static final int ON_ACCENT = 0xFF291B1C;

    static int dp(Context context, int value) {
        return Math.round(context.getResources().getDisplayMetrics().density * value);
    }

    static GradientDrawable shape(Context context, int color, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radius));
        if (stroke != Color.TRANSPARENT) shape.setStroke(dp(context, 1), stroke);
        return shape;
    }

    static TextView label(Context context, String text, int size, int color, boolean strong) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setTypeface(Typeface.create(strong ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        view.setIncludeFontPadding(false);
        return view;
    }

    static Button button(Context context, String title, boolean primary) {
        Button button = new Button(context);
        button.setText(title);
        button.setAllCaps(false);
        button.setLetterSpacing(0);
        button.setTextSize(15);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setTextColor(primary ? ON_ACCENT : ACCENT);
        button.setStateListAnimator(null);
        button.setPadding(dp(context, 14), 0, dp(context, 14), 0);
        int fill = primary ? ACCENT : 0xFF382A31;
        int stroke = primary ? Color.TRANSPARENT : 0xFF5A4041;
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFE0C8),
                shape(context, fill, 13, stroke), null));
        return button;
    }

    static ColorStateList toggleColors(int checked, int normal) {
        return new ColorStateList(new int[][] { { android.R.attr.state_checked }, {} },
                new int[] { checked, normal });
    }

    static RadioButton choice(Context context, String title) {
        RadioButton button = new RadioButton(context);
        button.setId(View.generateViewId());
        button.setButtonDrawable(null);
        button.setGravity(Gravity.CENTER);
        button.setPadding(0, 0, 0, 0);
        button.setMinWidth(0);
        button.setText(title);
        button.setTextSize(14);
        button.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        button.setTextColor(toggleColors(ON_ACCENT, MUTED));
        StateListDrawable fill = new StateListDrawable();
        fill.addState(new int[]{ android.R.attr.state_checked }, shape(context, ACCENT, 10, Color.TRANSPARENT));
        fill.addState(new int[]{ android.R.attr.state_focused }, shape(context, CARD, 10, ACCENT));
        fill.addState(new int[]{}, shape(context, FIELD, 10, Color.TRANSPARENT));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFBB93), fill, null));
        return button;
    }
}
