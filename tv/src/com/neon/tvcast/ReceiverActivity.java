package com.neon.tvcast;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.WriterException;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.Enumeration;
import java.util.Locale;

public final class ReceiverActivity extends Activity implements SurfaceHolder.Callback {
    private FrameLayout root;
    private SurfaceView video;
    private FrameLayout panel, qrPane;
    private TextView code, address, status, intro, heading;
    private View dot;
    private Button miracast;
    private ImageView qr;
    private float scale;
    private static final int APRICOT = 0xFFFFAA76;
    private Receiver server;
    private boolean resumed;

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        video = new SurfaceView(this);
        video.getHolder().addCallback(this);
        root.addView(video, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        android.util.DisplayMetrics metrics = new android.util.DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(metrics);
        scale = Math.min(metrics.widthPixels / 960f, metrics.heightPixels / 540f);
        panel = new FrameLayout(this);
        panel.addView(new Horizon(this, false), new FrameLayout.LayoutParams(-1,-1));
        FrameLayout content = new FrameLayout(this);
        panel.addView(content, new FrameLayout.LayoutParams(px(960),px(540),Gravity.CENTER));
        root.addView(panel, new FrameLayout.LayoutParams(-1,-1));

        TextView logo = label("Экран по сети",22,Color.WHITE,true);
        decorate(logo, Glyph.CAST, APRICOT,32);
        content.addView(logo,box(57,30,320,44));
        LinearLayout indicator = new LinearLayout(this);
        indicator.setGravity(Gravity.CENTER);
        indicator.setBackground(rect(0x9C181622,20,0x33FFFFFF));
        dot = new View(this);
        indicator.addView(dot,new LinearLayout.LayoutParams(px(8),px(8)));
        status = label("Запуск приёмника…",14,Color.WHITE,false);
        status.setPadding(px(9),0,0,0);
        indicator.addView(status);
        content.addView(indicator,box(653,34,250,36));

        heading = label("Подключите\nустройство",49,Color.WHITE,true);
        heading.setLetterSpacing(-.035f);
        heading.setLineSpacing(0,.95f);
        content.addView(heading,box(56,121,398,122));
        intro = label("Введите код на телефоне или компьютере",17,0xFFE6DFEF,false);
        content.addView(intro,box(58,255,424,35));
        code = new TvCode(this);
        content.addView(code,box(57,302,363,65));
        address = label("",17,0xFFFFCEAB,true);
        decorate(address,Glyph.WIFI,APRICOT,20);
        content.addView(address,box(59,381,420,32));

        qrPane = new FrameLayout(this);
        qrPane.setBackground(rect(0xFFFFFFFF,24,0));
        qr = new ImageView(this);
        qr.setContentDescription("QR-код подключения");
        qrPane.addView(qr,box(11,9,228,228));
        TextView scan = label("Сканируйте QR-код",17,0xFF171626,true);
        scan.setGravity(Gravity.CENTER);
        qrPane.addView(scan,box(6,231,238,25));
        TextView app = label("в приложении «Экран на ТВ»",14,0xFF5F596D,false);
        app.setGravity(Gravity.CENTER);
        qrPane.addView(app,box(6,257,238,22));
        qrPane.setVisibility(View.GONE);
        content.addView(qrPane,box(653,116,250,302));

        View rule = new View(this);
        rule.setBackgroundColor(0x39FFFFFF);
        content.addView(rule,box(57,452,846,1));
        TextView network=label("Телевизор и устройство должны быть в одной сети",15,0xFFDED9E8,false);
        content.addView(network,box(58,466,625,42));
        miracast = new Button(this);
        miracast.setText("Miracast");
        miracast.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(16));
        miracast.setAllCaps(false);
        miracast.setMinWidth(0);
        miracast.setMinHeight(0);
        miracast.setStateListAnimator(null);
        miracast.setPadding(0,0,0,0);
        miracast.setVisibility(View.GONE);
        miracast.setOnClickListener(v -> openMiracast());
        miracast.setOnFocusChangeListener((v,focus) -> styleMiracast(focus));
        styleMiracast(false);
        content.addView(miracast,box(759,466,144,42));
        setContentView(root);
    }

    private void styleMiracast(boolean focus) {
        miracast.setTextColor(focus ? 0xFF251729 : Color.WHITE);
        miracast.setBackground(rect(focus ? APRICOT : 0xFF292737,13,focus ? 0 : 0x48FFFFFF));
    }

    private void decorate(TextView label,int kind,int color,int size) {
        label.setCompoundDrawables(new Glyph(kind,color,px(size)),null,null,null);
        label.setCompoundDrawablePadding(px(10));
    }

    private android.graphics.drawable.GradientDrawable rect(int color,int radius,int border) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(px(radius));
        if(border!=0)d.setStroke(Math.max(1,px(1)),border);
        return d;
    }

    private FrameLayout.LayoutParams box(int x,int y,int width,int height) {
        FrameLayout.LayoutParams params=new FrameLayout.LayoutParams(px(width),px(height));
        params.leftMargin=px(x);
        params.topMargin=px(y);
        return params;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        updateMiracastButton();
        startServer();
    }

    @Override protected void onPause() {
        resumed = false;
        stopServer();
        super.onPause();
    }

    @Override public void surfaceCreated(SurfaceHolder holder) { startServer(); }
    @Override public void surfaceChanged(SurfaceHolder holder, int format, int w, int h) {}
    @Override public void surfaceDestroyed(SurfaceHolder holder) { stopServer(); }

    @Override public void onBackPressed() {
        if (panel.getVisibility() == View.GONE && server != null) {
            server.disconnect();
        } else {
            super.onBackPressed();
        }
    }

    private void startServer() {
        if (!resumed || server != null || !video.getHolder().getSurface().isValid()) return;
        panel.setVisibility(View.VISIBLE);
        status.setText("Запуск приёмника…");
        qrPane.setVisibility(View.GONE);
        server = new Receiver(this, video.getHolder().getSurface());
        new Thread(server, "TvCastReceiver").start();
    }

    private void stopServer() {
        Receiver old = server;
        server = null;
        if (old != null) old.stop();
    }

    private Intent miracastIntent() {
        return new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
                .setClassName("com.mediatek.androidbox", "com.mediatek.androidbox.BoxActivity");
    }

    private void updateMiracastButton() {
        boolean available = getPackageManager().resolveActivity(miracastIntent(), 0) != null;
        miracast.setVisibility(available ? View.VISIBLE : View.GONE);
        if (available) miracast.requestFocus();
    }

    private void openMiracast() {
        try {
            startActivity(miracastIntent());
        } catch (ActivityNotFoundException | SecurityException ignored) {
            Toast.makeText(this, "Системный приёмник Miracast недоступен", Toast.LENGTH_SHORT).show();
            updateMiracastButton();
        }
    }

    void waiting(Receiver source, String pin, String message) {
        runOnUiThread(() -> {
            if (server != source) return;
            panel.setVisibility(View.VISIBLE);
            String ip = localAddress();
            boolean ready = pin.matches("[0-9]{6}");
            boolean joining = !ready && message.startsWith("Ожидание");
            String payload = Pairing.encode(ip, pin);
            heading.setText(joining ? "Ожидаем\nизображение" : ready ? "Подключите\nустройство" : "Нет\nподключения");
            intro.setText(joining ? "Трансляция начнётся автоматически" :
                    ready ? "Введите код на телефоне или компьютере" : "Откройте приложение ещё раз");
            address.setText(ip.isEmpty() ? "Проверьте подключение к сети" : "IP-адрес   " + ip);
            code.setText(pin);
            code.setVisibility(ready ? View.VISIBLE : View.INVISIBLE);
            status.setText(ip.isEmpty() && ready ? "Нет подключения к сети" : message);
            dot.setBackground(rect(payload == null ? APRICOT : 0xFF80E4B3,8,0));
            showQr(payload);
            if (miracast.getVisibility() == View.VISIBLE) miracast.requestFocus();
        });
    }

    private void showQr(String payload) {
        qrPane.setVisibility(View.GONE);
        if (payload == null) {
            qr.setImageDrawable(null);
            return;
        }
        try {
            int size = px(228);
            BitMatrix matrix = new QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size);
            int[] pixels = new int[size * size];
            for (int y = 0; y < size; y++) {
                for (int x = 0; x < size; x++) {
                    pixels[y * size + x] = matrix.get(x, y) ? Color.BLACK : Color.WHITE;
                }
            }
            qr.setImageBitmap(Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888));
            qrPane.setVisibility(View.VISIBLE);
        } catch (WriterException error) {
            qr.setImageDrawable(null);
        }
    }

    void playing(Receiver source, int width, int height) {
        runOnUiThread(() -> {
            if (server != source) return;
            int w = root.getWidth(), h = root.getHeight();
            if (w > 0 && h > 0) {
                // Keep the surface at a constant size. Only its centered visible bounds change.
                float scale = Math.min((float) w / width, (float) h / height);
                video.setScaleX(width * scale / w);
                video.setScaleY(height * scale / h);
            }
            panel.setVisibility(View.GONE);
        });
    }

    private TextView label(String text, int size, int color, boolean strong) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size));
        view.setTextColor(color);
        view.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        view.setIncludeFontPadding(false);
        view.setTypeface(Typeface.create(strong ? "sans-serif-medium" : "sans-serif", Typeface.NORMAL));
        return view;
    }

    private int px(int logical) { return Math.round(logical*scale); }

    private String localAddress() {
        String fallback = "";
        try {
            Enumeration<NetworkInterface> adapters = NetworkInterface.getNetworkInterfaces();
            while (adapters != null && adapters.hasMoreElements()) {
                NetworkInterface adapter = adapters.nextElement();
                if (!adapter.isUp() || adapter.isLoopback()) continue;
                Enumeration<InetAddress> addresses = adapter.getInetAddresses();
                while (addresses.hasMoreElements()) {
                    InetAddress ip = addresses.nextElement();
                    if (!(ip instanceof Inet4Address) || !ip.isSiteLocalAddress()) continue;
                    String name = adapter.getName().toLowerCase(Locale.ROOT);
                    if (name.startsWith("eth") || name.startsWith("wlan")) return ip.getHostAddress();
                    fallback = ip.getHostAddress();
                }
            }
        } catch (SocketException ignored) {
        }
        return fallback;
    }
}
