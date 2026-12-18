package com.neon.tvcast;

import android.content.Context;
import android.graphics.Canvas;
import android.widget.TextView;

final class TvCode extends TextView {
    private final PinCells cells = new PinCells(true);
    TvCode(Context context) { super(context); }
    @Override protected void onDraw(Canvas canvas) {
        cells.draw(canvas, getWidth(), getHeight(), getText(), false);
    }
}
