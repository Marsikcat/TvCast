package com.neon.tvcast;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.widget.Toast;
import java.util.Locale;

public final class CaptureService extends Service {
    private static final String CHANNEL = "screen_cast";
    private static final String STOP = "com.neon.tvcast.phone.STOP";
    private static volatile CastProgress progress = new CastProgress(false, "");
    private final Handler main = new Handler(Looper.getMainLooper());
    private ScreenCapture active;

    private static volatile long sessionStart;
    static long sessionStart() { return sessionStart; }
    static CastProgress progress() { return progress; }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        startForeground(81, notification());
        if (active != null) {
            Toast.makeText(this, "Сначала останови текущую трансляцию", Toast.LENGTH_SHORT).show();
            return START_NOT_STICKY;
        }
        sessionStart = android.os.SystemClock.elapsedRealtime();
        progress = new CastProgress(true, "Подключаюсь к телевизору…");
        active = new ScreenCapture(this, intent);
        new Thread(active, "TvCastCapture").start();
        return START_NOT_STICKY;
    }

    void finished(ScreenCapture source, String message) {
        main.post(() -> {
            if (active != source) return;
            active = null;
            progress = new CastProgress(false, message == null ? "Трансляция завершена" : message);
            if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            stopSelf();
        });
    }

    void streaming(ScreenCapture source, VideoEncoder video, boolean audio,
                   boolean adapted, int frames, long bytes, long intervalMs) {
        main.post(() -> {
            if (active != source) return;
            String quality = video.width + " × " + video.height + " · до " + video.fps + " кадр/с";
            String rate = intervalMs > 0 ? String.format(Locale.getDefault(),
                    "\nОтправка  %.0f кадр/с · %.1f Мбит/с", 1000d * frames / intervalMs,
                    bytes * 0.008d / intervalMs) : "";
            progress = new CastProgress(true, "Идёт трансляция\n" + quality
                    + (audio ? "\nЗвук включён" : "\nБез звука") + rate
                    + (adapted ? "\nКачество снижено для плавности" : ""));
        });
    }

    @Override public void onDestroy() {
        if (active != null) {
            active.stop();
            active = null;
            progress = new CastProgress(false, "Трансляция остановлена");
        }
        stopForeground(STOP_FOREGROUND_REMOVE);
        super.onDestroy();
    }

    private Notification notification() {
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(
                CHANNEL, "Трансляция экрана", NotificationManager.IMPORTANCE_LOW));
        Intent open = new Intent(this, SenderActivity.class);
        PendingIntent openPending = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(this, CaptureService.class).setAction(STOP);
        PendingIntent stopPending = PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setContentTitle("Экран на ТВ")
                .setContentText("Экран передаётся по локальной сети")
                .setSmallIcon(android.R.drawable.ic_menu_slideshow)
                .setContentIntent(openPending)
                .addAction(new Notification.Action.Builder(null, "Остановить", stopPending).build())
                .setOngoing(true)
                .build();
    }
}

final class CastProgress {
    final boolean active;
    final String message;

    CastProgress(boolean active, String message) {
        this.active = active;
        this.message = message;
    }
}
