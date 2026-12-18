package com.neon.tvcast;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;

final class PinCells {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean tv;
    PinCells(boolean tv) {
        this.tv = tv;
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        p.setTextAlign(Paint.Align.CENTER);
    }
    void draw(Canvas c, int width, int height, CharSequence digits, boolean focused) {
        float gap = width * .020f;
        float slot = (width - 6*gap) / 6f;
        float radius = Math.min(slot*.23f, height*.2f);
        p.setTextSize(Math.min(height*.68f, slot*.83f));
        float y = height*.5f - (p.descent()+p.ascent())*.5f;
        for(int i=0;i<6;i++) {
            float x=i*(slot+gap)+(i>=3?gap:0);
            boolean cursor = focused && Math.min(digits.length(),5) == i;
            p.setStyle(Paint.Style.FILL);
            p.setColor(tv ? 0xC5272439 : 0xFF10111B);
            c.drawRoundRect(x+1,1,x+slot-1,height-1,radius,radius,p);
            p.setStyle(Paint.Style.STROKE);
            p.setColor(cursor ? 0xFFFFAA76 : (tv?0x50FFE7D8:0xFF383846));
            p.setStrokeWidth(Math.max(1f, slot*(cursor?.038f:.015f)));
            c.drawRoundRect(x+1,1,x+slot-1,height-1,radius,radius,p);
            p.setStyle(Paint.Style.FILL);
            if(i<digits.length()) {
                p.setColor(0xFFFFFAF7);
                c.drawText(digits,i,i+1,x+slot*.5f,y,p);
            } else if (cursor) {
                p.setColor(0xFFFFAA76);
                c.drawRoundRect(x+slot*.48f,height*.28f,x+slot*.52f,height*.72f,2,2,p);
            } else {
                p.setColor(0xFF5C5B6E);
                c.drawCircle(x+slot*.5f,height*.5f,slot*.045f,p);
            }
        }
    }
}
