package com.neon.tvcast;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.View;

/** A static overlay. It never crops the image that the QR reader receives. */
final class ScanGuide extends View {
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path mask = new Path();
    private final Path corners = new Path();

    ScanGuide(Context context) {
        super(context);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        brush.setStrokeWidth(PhoneUi.dp(context, 4));
        brush.setStrokeCap(Paint.Cap.ROUND);
    }

    @Override protected void onSizeChanged(int width, int height, int oldWidth, int oldHeight) {
        float side = Math.min(PhoneUi.dp(getContext(), 300), Math.min(width * .72f, height * .54f));
        float x = (width-side)/2f, y = (height-side)/2f;
        float radius = side * .08f;
        mask.reset();
        mask.setFillType(Path.FillType.EVEN_ODD);
        mask.addRect(0, 0, width, height, Path.Direction.CW);
        mask.addRoundRect(new RectF(x,y,x+side,y+side),radius,radius,Path.Direction.CW);
        corners.reset();
        for (int i = 0; i < 4; i++) {
            float cx = (i&1)==0 ? x : x+side, cy = i<2 ? y : y+side;
            float dx = (i&1)==0 ? radius : -radius, dy = i<2 ? radius : -radius;
            corners.moveTo(cx+2*dx, cy);
            corners.lineTo(cx+dx, cy);
            corners.quadTo(cx,cy,cx,cy+dy);
            corners.lineTo(cx,cy+2*dy);
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        brush.setStyle(Paint.Style.FILL);
        brush.setColor(0x9510111C);
        canvas.drawPath(mask, brush);
        brush.setStyle(Paint.Style.STROKE);
        brush.setColor(PhoneUi.ACCENT);
        canvas.drawPath(corners, brush);
    }
}
