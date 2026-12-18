package com.neon.tvcast;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

final class Glyph extends Drawable {
    static final int CAST=0, SCAN=1, SCREEN=2, AUDIO=3, WIFI=4, REFRESH=5, HELP=6, STOP=7, VIDEO=8;
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path line = new Path();
    private final int kind, size;

    Glyph(int kind, int color, int size) {
        this.kind=kind;
        this.size=size;
        p.setColor(color);
        p.setStrokeWidth(1.9f);
        p.setStrokeCap(Paint.Cap.ROUND);
        p.setStrokeJoin(Paint.Join.ROUND);
        setBounds(0,0,size,size);
    }

    @Override public int getIntrinsicWidth() { return size; }
    @Override public int getIntrinsicHeight() { return size; }
    @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    @Override public void setAlpha(int alpha) { p.setAlpha(alpha); }
    @Override public void setColorFilter(ColorFilter f) { p.setColorFilter(f); }

    @Override public void draw(Canvas c) {
        int base=c.save();
        c.translate(getBounds().left,getBounds().top);
        c.scale(getBounds().width()/24f,getBounds().height()/24f);
        p.setStyle(Paint.Style.STROKE);
        line.reset();
        switch(kind) {
            case CAST:
                line.moveTo(2,10); line.lineTo(2,6); line.quadTo(2,4,4,4);
                line.lineTo(20,4); line.quadTo(22,4,22,6); line.lineTo(22,17);
                line.quadTo(22,19,20,19); line.lineTo(13,19);
                c.drawPath(line,p);
                c.drawArc(-6,12,10,28,-90,90,false,p);
                c.drawArc(-2,16,6,24,-90,90,false,p);
                p.setStyle(Paint.Style.FILL);
                c.drawCircle(2,20,1.25f,p);
                line.reset(); line.moveTo(10,8); line.lineTo(16,11.5f); line.lineTo(10,15); line.close();
                c.drawPath(line,p); break;
            case SCAN:
                for (int i=0;i<4;i++) {
                    c.drawLine(2,7,2,4,p); c.drawArc(2,2,6,6,180,90,false,p); c.drawLine(4,2,7,2,p);
                    c.rotate(90,12,12);
                }
                c.drawRoundRect(6.5f,6.5f,10,10,.5f,.5f,p);
                c.drawRoundRect(14,6.5f,17.5f,10,.5f,.5f,p);
                c.drawRoundRect(6.5f,14,10,17.5f,.5f,.5f,p);
                c.drawLine(14,14,17,14,p); c.drawPoint(14,17,p); c.drawPoint(18,18,p); break;
            case SCREEN:
                c.drawRoundRect(2,4,22,17,2,2,p); c.drawLine(8,20.5f,16,20.5f,p); break;
            case WIFI:
                for(int r=7;r<=17;r+=5)c.drawArc(12-r,21-r,12+r,21+r,225,90,false,p);
                p.setStyle(Paint.Style.FILL); c.drawCircle(12,19,1.6f,p); break;
            case AUDIO:
                line.moveTo(2,9); line.lineTo(6,9); line.lineTo(11,5); line.lineTo(11,19);
                line.lineTo(6,15); line.lineTo(2,15); line.close(); c.drawPath(line,p);
                c.drawArc(5,6,17,18,-34,68,false,p); c.drawArc(1,2,21,22,-37,74,false,p); break;
            case REFRESH:
                c.drawArc(4,4,20,20,-42,283,false,p);
                c.drawLine(19,3,19,7,p); c.drawLine(15,7,19,7,p);break;
            case HELP:
                c.drawCircle(12,12,9.5f,p);
                line.moveTo(9,9.3f); line.cubicTo(9,5.5f,15.2f,5.5f,15.2f,9.3f);
                line.cubicTo(15.2f,12,12,11.8f,12,14); c.drawPath(line,p);
                c.drawPoint(12,17.2f,p); break;
            case STOP:
                p.setStyle(Paint.Style.FILL); c.drawRoundRect(5,5,19,19,3,3,p);break;
            case VIDEO:
                c.drawRoundRect(2,5,16,19,2,2,p);
                line.moveTo(16,10);line.lineTo(22,6);line.lineTo(22,18);line.lineTo(16,14);c.drawPath(line,p);
                break;
        }
        c.restoreToCount(base);
    }
}
