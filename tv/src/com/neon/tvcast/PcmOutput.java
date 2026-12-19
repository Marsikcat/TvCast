package com.neon.tvcast;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;
import java.io.IOException;

/** All AudioTrack operations, including initialization, belong to one worker. */
final class PcmOutput implements AutoCloseable, Runnable {
    private static final int BYTES_MS = PcmQueue.BYTES_MS;
    private static final int START_BYTES = 76 * BYTES_MS;
    private final PcmQueue queue = new PcmQueue();
    private final Thread worker = new Thread(this, "TvCastPCM");
    private AudioTrack track;
    private boolean playing;
    private long written, discarded, lastWrite, maxWriteNs;
    private int underrunsDuringInput;

    PcmOutput() { worker.start(); }

    void offer(byte[] data, int length) throws IOException { queue.offer(data, length); }

    private void open() throws IOException {
        int minimum = AudioTrack.getMinBufferSize(Wire.AUDIO_RATE, AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IOException("Stereo audio output is unavailable");
        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(Wire.AUDIO_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(Math.max(minimum, 100 * BYTES_MS))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
    }

    @Override public void run() {
        try {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO);
            open();
            byte[] chunk = new byte[10 * BYTES_MS];
            int n;
            while ((n = queue.take(chunk)) > 0) write(chunk, n);
        } catch (IOException | RuntimeException e) {
            queue.finish(new IOException("Audio output failed", e));
            Log.e("TvCast", "Audio output failed", e);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            if (track != null) {
                try {
                    int total = track.getUnderrunCount();
                    Log.i("TvCast", "PCM ms=" + written/BYTES_MS
                            + " droppedMs=" + (discarded + queue.droppedBytes())/BYTES_MS
                            + " underruns=" + total + " duringInput=" + underrunsDuringInput
                            + " afterInput=" + Math.max(0, total-underrunsDuringInput)
                            + " maxWriteMs=" + maxWriteNs/1000000);
                } finally {
                    track.release();
                }
            }
        }
    }

    private void write(byte[] pcm, int size) throws IOException, InterruptedException {
        long now = System.nanoTime();
        if (playing) {
            int current = track.getUnderrunCount();
            if (current != underrunsDuringInput) {
                Log.i("TvCast", "PCM underrun atMs=" + written/BYTES_MS
                        + " gapMs=" + (now-lastWrite)/1000000 + " count=" + current);
                underrunsDuringInput = current;
            }
        }
        lastWrite = now;
        int offset = 0;
        while (offset < size) {
            long before = System.nanoTime();
            int n = track.write(pcm, offset, size-offset, AudioTrack.WRITE_NON_BLOCKING);
            maxWriteNs = Math.max(maxWriteNs, System.nanoTime()-before);
            if (n < 0) throw new IOException("AudioTrack error " + n);
            written += n;
            offset += n;
            if (!playing && (written >= START_BYTES || (written > 0 && n == 0))) {
                track.play();
                playing = true;
            }
            if (offset >= size) break;
            // Do not spin on a full track, or hold on to a stale chunk after a stall.
            if (System.nanoTime()-now >= 20000000L) {
                discarded += size-offset;
                break;
            }
            if (n == 0) Thread.sleep(2);
        }
    }

    @Override public void close() {
        queue.finish(null);
        try {
            worker.join(300);
            if (worker.isAlive()) worker.interrupt();
        } catch (InterruptedException interrupted) {
            worker.interrupt();
            Thread.currentThread().interrupt();
        }
    }
}
