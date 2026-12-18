package com.neon.tvcast;

import android.content.Context;
import android.graphics.Canvas;
import android.text.InputFilter;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;

/** One native input for TalkBack, paste and the numeric keyboard. */
final class PhoneCode extends EditText {
    private final PinCells cells = new PinCells(false);

    PhoneCode(Context context) {
        super(context);
        setSingleLine(true);
        setInputType(InputType.TYPE_CLASS_NUMBER);
        setFilters(new InputFilter[] { new InputFilter.LengthFilter(6) });
        setContentDescription("Код с экрана ТВ, шесть цифр");
        setImeOptions(EditorInfo.IME_ACTION_DONE);
        setBackground(null);
        setCursorVisible(false);
        setPadding(0, 0, 0, 0);
        setOnClickListener(v -> setSelection(length()));
    }

    @Override protected void onDraw(Canvas canvas) {
        canvas.save();
        canvas.translate(getScrollX(), getScrollY());
        cells.draw(canvas, getWidth(), getHeight(), getText(), hasFocus());
        canvas.restore();
    }
}
