package com.neon.tvcast;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.DisplayMetrics;
import android.util.Size;
import android.view.Display;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

final class ScreenCapture implements Runnable {
    private static final String TAG = "TvCastPhone";
    private final CaptureService service;
    private final Intent request;
    private final Socket socket = new Socket();
    private volatile boolean stopped;
    private volatile Size contentSize;
    private final Size initialSize;

    ScreenCapture(CaptureService service, Intent request) {
        this.service = service;
        this.request = request;
        initialSize = new Size(request.getIntExtra("width", 0), request.getIntExtra("height", 0));
        contentSize = initialSize;
    }

    @Override public void run() {
        String result = null;
        StreamQuality quality = new StreamQuality(request.getIntExtra("preset", 0));
        try (VideoEncoder encoder = VideoEncoder.open(initialSize.getWidth(), initialSize.getHeight(), quality.level)) {
            socket.setSendBufferSize(65536);
            socket.connect(new InetSocketAddress(request.getStringExtra("host"), Wire.PORT), 4500);
            socket.setTcpNoDelay(true);
            socket.setSoTimeout(5000);
            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(socket.getOutputStream(), 32768));
            Wire.hello(out, request.getStringExtra("pin"), encoder.width, encoder.height, encoder.fps);
            if (socket.getInputStream().read() != Wire.ACCEPT) {
                result = "Проверь код и версию «Экран по сети» на телевизоре";
                return;
            }
            Wire.heartbeat(out);
            try (StreamSender sender = new StreamSender(out, quality)) {
                new Thread(sender, "TvCastSend").start();
                capture(sender, encoder);
            }
        } catch (IOException error) {
            if (!stopped) result = "Связь с телевизором прервалась. Проверь адрес и сеть";
            Log.i(TAG, "Connection ended", error);
        } catch (RuntimeException error) {
            if (!stopped) result = "Захват экрана не запустился";
            Log.e(TAG, "Capture failed", error);
        } finally {
            stop();
            service.finished(this, result);
        }
    }

    private void capture(StreamSender out, VideoEncoder encoder) throws IOException {
        MediaProjection projection = null;
        VirtualDisplay display = null;
        PlaybackAudio audio = null;
        DisplayManager displays = service.getSystemService(DisplayManager.class);
        ProjectionCallback callback = new ProjectionCallback(this, displays);
        Handler main = new Handler(Looper.getMainLooper());
        try {
            MediaProjectionManager manager = service.getSystemService(MediaProjectionManager.class);
            Intent permission = request.getParcelableExtra("permission");
            projection = manager.getMediaProjection(request.getIntExtra("result", 0), permission);
            if (projection == null) throw new IllegalStateException("MediaProjection unavailable");
            projection.registerCallback(callback, main);
            display = projection.createVirtualDisplay("Экран на ТВ", encoder.width, encoder.height,
                    request.getIntExtra("dpi", 160), DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    encoder.surface, null, null);
            if (display == null) throw new IllegalStateException("Virtual display unavailable");
            if (Build.VERSION.SDK_INT < 34) {
                displays.registerDisplayListener(callback, main);
                callback.onDisplayChanged(Display.DEFAULT_DISPLAY);
            }
            if (request.getBooleanExtra("audio", true) && Build.VERSION.SDK_INT >= 29
                    && service.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED) audio = PlaybackAudio.start(projection, out);
            service.streaming(this, encoder, audio != null, false, 0, 0, 0);
            sendVideo(encoder, display, out, audio != null);
        } finally {
            if (Build.VERSION.SDK_INT < 34) displays.unregisterDisplayListener(callback);
            if (audio != null) audio.close();
            if (display != null) display.release();
            if (projection != null) {
                projection.unregisterCallback(callback);
                projection.stop();
            }
        }
    }

    private void sendVideo(VideoEncoder original, VirtualDisplay display, StreamSender out,
                           boolean audio) throws IOException {
        byte[] bytes = new byte[Wire.MAX_FRAME];
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        VideoEncoder current = original;
        Size configured = initialSize;
        long base = -1;
        boolean configSent = false;
        long[] sample = new long[4];
        long sampleStart = StreamSender.now();
        InputStream feedback = socket.getInputStream();
        StreamQuality quality = out.quality;
        long nextPoll = 0;
        try {
            while (!stopped) {
                long now = StreamSender.now();
                if (now - sampleStart >= 3000) {
                    out.sample(sample);
                    if (sample[2] >= 45 || sample[3] > 0) {
                        Log.i(TAG, "Send peakMs=" + sample[2] + " sync=" + sample[3]);
                    }
                    service.streaming(this, current, audio, quality.adapted(), (int) sample[0], sample[1],
                            now - sampleStart);
                    sampleStart = now;
                }
                boolean localSync = out.requestSync(now);
                boolean sync = false, reduce = false;
                if (now >= nextPoll) {
                    nextPoll = now + 20;
                    int count = Math.min(16, feedback.available());
                    while (count-- > 0) {
                        int signal = feedback.read();
                        if (signal == Wire.AUDIO_PACKING) out.packAudio = true;
                        sync |= signal == Wire.REQUEST_SYNC;
                        reduce |= signal == Wire.REDUCE_LOAD;
                    }
                }
                Size resized = contentSize;
                boolean canDownsize = current.width >= current.height
                        ? current.width > 1280 || current.height > 720 : current.height > 960;
                int action = configured.equals(resized)
                        ? quality.update(now, sync, reduce, canDownsize, current.fps)
                        : StreamQuality.CHANGE_FORMAT;
                if (action == StreamQuality.CHANGE_RATE && !current.limitRate(quality.rateLimited)) {
                    // A fixed-rate encoder needs a format change to adapt or restore its rate.
                    action = quality.rateUnsupported(canDownsize, current.fps);
                }
                if (action == StreamQuality.CHANGE_FORMAT) {
                    Log.i(TAG, "Adaptive stream level " + quality.level);
                    display.setSurface(null);
                    current.close();
                    current = VideoEncoder.open(resized.getWidth(), resized.getHeight(), quality.level);
                    display.resize(current.width, current.height, request.getIntExtra("dpi", 160));
                    byte[] dimensions = Wire.dimensions(current.width, current.height, current.fps);
                    out.offer(dimensions, dimensions.length, Wire.FORMAT, 0, false);
                    display.setSurface(current.surface);
                    configured = resized;
                    configSent = false;
                    base = -1;
                    sampleStart = StreamSender.now();
                    quality.reconfigured(sampleStart);
                    out.sample(sample);
                    service.streaming(this, current, audio, quality.adapted(), 0, 0, 0);
                } else if (localSync || sync || reduce) {
                    current.requestSync();
                }
                MediaCodec encoder = current.codec;
                int index = encoder.dequeueOutputBuffer(info, 20000);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED && !configSent) {
                    MediaFormat format = encoder.getOutputFormat();
                    int size = 0;
                    for (String key : new String[] { "csd-0", "csd-1" }) {
                        ByteBuffer config = format.getByteBuffer(key);
                        if (config == null) continue;
                        int count = config.remaining();
                        if (count > bytes.length - size) throw new IOException("Bad AVC configuration");
                        config.duplicate().get(bytes, size, count);
                        size += count;
                    }
                    if (size > 0) {
                        out.offer(bytes, size, Wire.CONFIG, 0, false);
                        configSent = true;
                    }
                } else if (index >= 0) {
                    boolean config = (info.flags & Wire.CONFIG) != 0;
                    try {
                        if (info.size > 0 && !(config && configSent)) {
                            ByteBuffer buffer = encoder.getOutputBuffer(index);
                            if (buffer == null || info.size > bytes.length) {
                                throw new IOException("Invalid output buffer");
                            }
                            buffer.position(info.offset);
                            buffer.get(bytes, 0, info.size);
                            if (!config && base < 0) base = info.presentationTimeUs;
                            out.offer(bytes, info.size, config ? Wire.CONFIG : 0,
                                    config ? 0 : Math.max(0, info.presentationTimeUs - base),
                                    (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0);
                            configSent |= config;
                        }
                    } finally {
                        encoder.releaseOutputBuffer(index, false);
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                }
            }
        } finally {
            try {
                display.setSurface(null);
            } finally {
                if (current != original) current.close();
            }
        }
    }

    void resize(int width, int height) {
        if (width >= 64 && height >= 64) contentSize = new Size(width, height);
    }

    void stop() {
        stopped = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }
}

final class ProjectionCallback extends MediaProjection.Callback implements DisplayManager.DisplayListener {
    private final ScreenCapture capture;
    private final DisplayManager displays;

    ProjectionCallback(ScreenCapture capture, DisplayManager displays) {
        this.capture = capture;
        this.displays = displays;
    }

    @Override public void onStop() { capture.stop(); }

    @Override public void onCapturedContentResize(int width, int height) {
        capture.resize(width, height);
    }

    @Override public void onDisplayAdded(int id) {}
    @Override public void onDisplayRemoved(int id) {}

    @Override public void onDisplayChanged(int id) {
        if (id != Display.DEFAULT_DISPLAY) return;
        Display display = displays.getDisplay(id);
        if (display == null) return;
        DisplayMetrics metrics = new DisplayMetrics();
        display.getRealMetrics(metrics);
        capture.resize(metrics.widthPixels, metrics.heightPixels);
    }
}
