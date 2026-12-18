package com.neon.tvcast;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.View;
import java.util.Random;

/** Static resizable landscape. All geometry is built only when the view changes size. */
final class Horizon extends View {
    private static final Shader.TileMode CLAMP = Shader.TileMode.CLAMP;
    private final Paint brush = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean phone;
    private final Path[] ridges = new Path[5];
    private final Paint[] layers = new Paint[5];
    private final Path stars = new Path();
    private final Path birds = new Path();
    private Shader sky, glow, sun, shade, mist;
    private float x, y, radius;

    Horizon(Context context, boolean phone) {
        super(context);
        this.phone = phone;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        if (w == 0 || h == 0) return;
        x = w * (phone ? .77f : .574f);
        y = h * (phone ? .46f : .493f);
        radius = Math.min(h * (phone ? .205f : .125f), w*.132f);
        sky = new LinearGradient(0,0,0,h,new int[]{0xFF171930,0xFF574371,0xFFB05F7C,0xFFFF9867,0xFFFFCA82},
                new float[]{0f,.26f,.43f,.57f,1}, CLAMP);
        glow = new RadialGradient(x, y, radius*3.35f,
                new int[]{0xFFFFCF78,0xCCFF9861,0x44FA7472,0x00FF7D63},
                new float[]{0,.32f,.65f,1},CLAMP);
        sun = new LinearGradient(x,y-radius,x,y+radius,0xFFFFF0BC,0xFFFFAD68,CLAMP);
        shade = new LinearGradient(0,0,w,0,
                new int[]{0xFF10101E,0xF5121222,0xB2111121,0x00121222,0x300E0F1E},
                phone ? new float[]{0,.14f,.38f,.76f,1} : new float[]{0,.16f,.34f,.568f,1},CLAMP);
        mist = new LinearGradient(0,0,0,h,new int[]{0x4D0E0D1A,0x000D0E18,0x000D0E18,0xFF10111C},
                new float[]{0,.27f,.61f,1}, CLAMP);
        Random random = new Random(81);
        stars.reset();
        for (int i=0; i<125; i++) {
            stars.addCircle(random.nextFloat()*w, random.nextFloat()*h*.38f,
                    (.35f+random.nextFloat()*.8f)*h/500f, Path.Direction.CW);
        }
        birds.reset();
        for (int i=0; i<3; i++) {
            float bx=x-radius*(1.54f-i*.24f);
            float by=y-radius*(.68f+(i==1?.22f:i==2?.09f:0));
            float r=radius*(i==0?.102f:.072f);
            birds.moveTo(bx-r,by-r*.45f);
            birds.quadTo(bx-r*.36f,by-r*.46f,bx,by);
            birds.quadTo(bx+r*.23f,by-r*.58f,bx+r,by-r*.62f);
            birds.quadTo(bx+r*.35f,by-r*.31f,bx,by+r*.3f);
            birds.close();
        }
        int[] tops = {0xFFBE6977,0xFF904F72,0xFF633C66,0xFF3A2D54,0xFF201F39};
        int[] bottoms = {0xFFF49A72,0xFFC26977,0xFF89516D,0xFF53385F,0xFF131728};
        for (int i=0; i<ridges.length; i++) {
            float base=.51f+i*.093f;
            Path p=new Path();
            p.moveTo(0,h);
            float rough=0;
            for (int j=0; j<=640; j++) {
                float t=j/640f;
                rough=rough*.88f+(random.nextFloat()-.5f)*.006f;
                float crest=(float)(.052*Math.sin(13*t+1.6*i)+.018*Math.cos(34*t+4*i)
                        +.009*Math.sin(71*t+2*i));
                float a=w*t, b=h*(base+crest+rough);
                if (i==0) b=h*((phone?.531f:.562f)+.70f*(crest+rough));
                p.lineTo(a,b);
                if (i>=3 && j%2==0) {
                    float tree=h*(.005f+random.nextFloat()*(i==3?.025f:.085f));
                    for (int k=0;k<4;k++) {
                        float sy=b-tree*k*.19f, sw=tree*(.17f-k*.032f);
                        p.lineTo(a-sw,sy);
                        p.lineTo(a,sy-tree*.38f);
                        p.lineTo(a+sw,sy);
                        p.lineTo(a,sy);
                    }
                    p.lineTo(a,b);
                }
            }
            p.lineTo(w,h);
            p.close();
            ridges[i]=p;
            layers[i]=new Paint(Paint.ANTI_ALIAS_FLAG);
            layers[i].setShader(new LinearGradient(0,(base-.055f)*h,0,(base+.2f)*h,tops[i],bottoms[i],CLAMP));
        }
    }

    @Override protected void onDraw(Canvas c) {
        if (sky == null) return;
        brush.setShader(sky);
        c.drawPaint(brush);
        brush.setShader(null);
        brush.setColor(0xB0FFF4DF);
        c.drawPath(stars,brush);
        brush.setColor(0xFFFFFFFF);
        brush.setShader(glow);
        c.drawPaint(brush);
        brush.setShader(sun);
        c.drawCircle(x,y,radius,brush);
        for (int i=0;i<ridges.length;i++) c.drawPath(ridges[i],layers[i]);
        brush.setShader(null);
        brush.setColor(0xD833203E);
        c.drawPath(birds,brush);
        brush.setColor(0xFFFFFFFF);
        brush.setShader(shade);
        c.drawPaint(brush);
        brush.setShader(mist);
        c.drawPaint(brush);
    }
}
