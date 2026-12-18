package com.neon.tvcast;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Surface;
import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.DatagramSocket;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Locale;

final class Receiver implements Runnable {
    private static final String TAG = "TvCast";
    private final ReceiverActivity activity;
    private final Surface surface;
    private final SecureRandom random = new SecureRandom();
    private volatile boolean stopped;
    private ServerSocket listener;
    private DatagramSocket discovery;
    private Socket client;

    Receiver(ReceiverActivity activity, Surface surface) {
        this.activity = activity;
        this.surface = surface;
    }

    @Override public void run() {
        String pin = newPin();
        try (ServerSocket next = new ServerSocket()) {
            synchronized (this) {
                if (stopped) return;
                listener = next;
            }
            next.setReuseAddress(true);
            next.setReceiveBufferSize(128 * 1024);
            next.bind(new InetSocketAddress(Wire.PORT), 1);
            startDiscovery();
            activity.waiting(this, pin, "Готов к подключению");
            while (!stopped) {
                String result = null;
                try (Socket accepted = next.accept()) {
                    synchronized (this) {
                        if (stopped) return;
                        client = accepted;
                    }
                    accepted.setSoTimeout(3500);
                    accepted.setTcpNoDelay(true);
                    DataInputStream input = new DataInputStream(
                            new BufferedInputStream(accepted.getInputStream(), 32768));
                    int protocol = Wire.checkCode(input, pin);
                    if (protocol == 0) {
                        accepted.getOutputStream().write(Wire.REJECT);
                        Thread.sleep(400);
                        continue;
                    }
                    pin = newPin();
                    int width = input.readUnsignedShort();
                    int height = input.readUnsignedShort();
                    boolean av = protocol == Wire.AV_MAGIC || protocol == Wire.SCREEN_MAGIC;
                    int fps = av ? input.readUnsignedByte() : 24;
                    if (!(av ? Wire.validAvSize(width, height, fps) : Wire.validSize(width, height))) {
                        accepted.getOutputStream().write(Wire.REJECT);
                        result = "Размер изображения не поддерживается";
                        continue;
                    }
                    accepted.getOutputStream().write(Wire.ACCEPT);
                    accepted.setSoTimeout(10000);
                    activity.waiting(this, "······", "Ожидание изображения…");
                    receiveStream(input, accepted, width, height, fps, av, protocol == Wire.SCREEN_MAGIC);
                    result = "Готов к подключению";
                } catch (EOFException quiet) {
                    result = "Готов к подключению";
                } catch (IOException | RuntimeException error) {
                    if (!stopped) Log.i(TAG, "Connection ended", error);
                    result = "Готов к подключению";
                } finally {
                    synchronized (this) { client = null; }
                    if (!stopped && result != null) activity.waiting(this, pin, result);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException error) {
            if (!stopped) {
                Log.e(TAG, "Unable to listen", error);
                activity.waiting(this, "······", "Не удалось запустить приёмник");
            }
        } finally {
            synchronized (this) { close(discovery); }
        }
    }

    private synchronized void startDiscovery() {
        if (stopped) return;
        try {
            DatagramSocket datagrams = new DatagramSocket(Wire.PORT);
            discovery = datagrams;
            new Thread(() -> {
                try {
                    Discovery.respond(datagrams, Build.MODEL);
                } catch (IOException error) {
                    if (!datagrams.isClosed()) Log.i(TAG, "Discovery stopped", error);
                } finally {
                    datagrams.close();
                }
            }, "TvCastDiscovery").start();
        } catch (IOException error) {
            Log.i(TAG, "Discovery unavailable", error);
        }
    }

    private void receiveStream(DataInputStream input, Socket connection, int width, int height,
                               int fps, boolean av, boolean canResize) throws IOException {
        Playback video = new Playback(width, height, fps);
        PcmOutput audio = null;
        boolean first = true, feedback = false;
        long pcmRaw = 0, pcmWire = 0;
        try {
            byte[] frame = new byte[Wire.MAX_FRAME];
            while (!stopped) {
                int size = input.readInt();
                if (size < 0 || size > Wire.MAX_FRAME) throw new IOException("Bad packet length");
                if (first && canResize && size == 0) {
                    feedback = true;
                    connection.getOutputStream().write(Wire.AUDIO_PACKING);
                }
                first = false;
                if (size == 0) continue;
                int flags = input.readInt();
                long micros = input.readLong();
                boolean pcm = (av && flags == Wire.AUDIO)
                        || (feedback && (flags == Wire.MONO || flags == Wire.SILENCE));
                if ((flags != 0 && flags != Wire.CONFIG && !pcm
                        && !(canResize && flags == Wire.FORMAT)) || micros < 0) {
                    throw new IOException("Bad video packet");
                }
                if (pcm && size > Wire.MAX_AUDIO) throw new IOException("Bad audio packet length");
                input.readFully(frame, 0, size);
                if (flags == Wire.FORMAT) {
                    if (size != 5) throw new IOException("Bad video format");
                    ByteBuffer dimensions = ByteBuffer.wrap(frame, 0, size);
                    width = dimensions.getShort() & 65535;
                    height = dimensions.getShort() & 65535;
                    fps = dimensions.get() & 255;
                    if (!Wire.validAvSize(width, height, fps)) {
                        throw new IOException("Unsupported video format change");
                    }
                    video.resize(width, height, fps);
                } else if (pcm) {
                    pcmWire += size;
                    size = PcmPacking.unpack(frame, size, flags);
                    pcmRaw += size;
                    if (audio == null) audio = new PcmOutput();
                    audio.write(frame, size, micros);
                } else {
                    int signal = video.target.queue.offer(frame, size, flags, micros);
                    if (feedback && signal != 0) {
                        connection.getOutputStream().write(signal);
                        Log.i(TAG, signal == Wire.REDUCE_LOAD ? "Request lighter format" : "Request IDR");
                    }
                }
            }
        } finally {
            video.close();
            if (audio != null) {
                audio.close();
                Log.i(TAG, "PCM bytes=" + pcmRaw + " wireBytes=" + pcmWire);
            }
        }
    }

    private static final class VideoMode {
        final LiveQueue queue = new LiveQueue();
        final int width, height, fps;
        boolean shown;

        VideoMode(int width, int height, int fps) {
            this.width = width;
            this.height = height;
            this.fps = fps;
        }
    }

    private final class Playback implements Runnable {
        final Thread worker = new Thread(this, "TvCastDecode");
        final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        volatile VideoMode target;
        volatile boolean closed;

        Playback(int width, int height, int fps) {
            target = new VideoMode(width, height, fps);
            worker.start();
        }

        void resize(int width, int height, int fps) {
            // Only the worker touches MediaCodec. Keep receiving audio during teardown.
            VideoMode old = target;
            target = new VideoMode(width, height, fps);
            old.queue.close();
        }

        @Override public void run() {
            while (!closed && !stopped) {
                VideoMode mode = target;
                try {
                    if (!mode.queue.isClosed()) decode(mode);
                } catch (IOException | RuntimeException | InterruptedException error) {
                    if (mode != target) continue;
                    if (!closed && !stopped) {
                        Log.e(TAG, "Playback failed", error);
                        disconnect();
                    }
                    return;
                }
            }
        }

        private void decode(VideoMode mode) throws IOException, InterruptedException {
            LiveQueue queue = mode.queue;
            MediaCodec decoder = openDecoder(mode);
            try {
                Log.i(TAG, "Decoder " + decoder.getName() + " for " + mode.width + "x" + mode.height);
                queue.stats.attach(decoder);
                long drainUntil = 0;
                while (!stopped && !queue.isClosed()) {
                    LiveQueue.Frame frame = queue.take(System.nanoTime() < drainUntil);
                    if (queue.isClosed()) break;
                    if (frame != null) {
                        int index = decoder.dequeueInputBuffer(0);
                        for (int attempt = 0; index < 0 && attempt < 80; attempt++) {
                            if (queue.isClosed()) return;
                            drain(decoder, mode);
                            index = decoder.dequeueInputBuffer(5000);
                        }
                        if (index < 0) throw new IOException("Decoder input is stalled");
                        ByteBuffer buffer = decoder.getInputBuffer(index);
                        if (buffer == null || buffer.capacity() < frame.size) {
                            throw new IOException("Frame exceeds decoder buffer");
                        }
                        buffer.clear();
                        buffer.put(frame.bytes, 0, frame.size);
                        decoder.queueInputBuffer(index, 0, frame.size, frame.pts, frame.flags);
                        queue.recycle(frame);
                        drainUntil = System.nanoTime() + 200000000L;
                    }
                    drain(decoder, mode);
                }
            } finally {
                queue.stats.finish();
                decoder.release();
            }
        }

        private void drain(MediaCodec decoder, VideoMode mode) {
            LiveQueue queue = mode.queue;
            while (!queue.isClosed()) {
                int index = decoder.dequeueOutputBuffer(info, 0);
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                        || index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue;
                if (index < 0) break;
                boolean image = info.size > 0 && (info.flags & Wire.CONFIG) == 0;
                boolean render = image && queue.display(info.presentationTimeUs);
                decoder.releaseOutputBuffer(index, render);
                if (image) queue.stats.output(info.presentationTimeUs, render);
                if (render && !mode.shown && mode == target) {
                    activity.playing(Receiver.this, mode.width, mode.height);
                    mode.shown = true;
                }
            }
        }

        void close() {
            closed = true;
            target.queue.close();
            boolean interrupted = false;
            while (worker.isAlive()) {
                try { worker.join(); }
                catch (InterruptedException ignored) { interrupted = true; }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    private MediaCodec openDecoder(VideoMode mode) throws IOException {
        IOException last = new IOException("No AVC decoder");
        MediaCodecInfo[] codecs = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
        for (int pass = 0; pass <= 1; pass++) {
            for (MediaCodecInfo codec : codecs) {
                if (codec.isEncoder()) continue;
                String name = codec.getName();
                boolean software = Build.VERSION.SDK_INT >= 29 ? codec.isSoftwareOnly()
                        : name.startsWith("OMX.google.") || name.startsWith("c2.android.");
                if (software != (pass == 1)) continue;
                MediaCodecInfo.CodecCapabilities caps;
                try {
                    caps = codec.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC);
                } catch (IllegalArgumentException notAvc) {
                    continue;
                }
                MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                if (!video.isSizeSupported(mode.width, mode.height)) continue;
                MediaFormat format = MediaFormat.createVideoFormat(
                        MediaFormat.MIMETYPE_VIDEO_AVC, mode.width, mode.height);
                format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Wire.MAX_FRAME);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, mode.fps);
                if (Build.VERSION.SDK_INT >= 30 && caps.isFeatureSupported(
                        MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
                    format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
                }
                MediaCodec decoder = null;
                try {
                    decoder = MediaCodec.createByCodecName(name);
                    decoder.configure(format, surface, null, 0);
                    decoder.start();
                    return decoder;
                } catch (IOException | IllegalStateException | IllegalArgumentException error) {
                    if (decoder != null) decoder.release();
                    last = new IOException("Decoder " + name, error);
                }
            }
        }
        throw last;
    }

    private String newPin() {
        return String.format(Locale.US, "%06d", random.nextInt(1000000));
    }

    synchronized void disconnect() { close(client); }

    synchronized void stop() {
        stopped = true;
        close(client);
        close(listener);
        close(discovery);
    }

    private static void close(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (IOException ignored) {
        }
    }
}
