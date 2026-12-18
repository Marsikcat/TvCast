package com.neon.tvcast;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.util.Log;
import java.io.IOException;

/** The network thread never waits for space in AudioTrack. All counts are stereo PCM bytes. */
final class PcmOutput implements AutoCloseable {
    private static final int BYTES_MS = Wire.AUDIO_RATE * 4 / 1000;
    private static final int START_BYTES = 95 * BYTES_MS;
    private static final int MAX_TAIL = 25 * BYTES_MS;
    private final byte[] pending = new byte[Wire.MAX_AUDIO + MAX_TAIL];
    private final AudioTrack track;
    private int tail;
    private boolean playing;
    private long written, discarded, lastArrivalUs, lastPts, lateUs;
    private int underrunsDuringInput;

    PcmOutput() throws IOException {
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
                .setBufferSizeInBytes(Math.max(minimum, 120 * BYTES_MS))
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build();
    }

    void write(byte[] pcm, int size, long pts) throws IOException {
        // After a long gap discard only the old part of a rapidly arriving burst.
        // Rebase when the source itself paused or resumed at normal speed.
        long now = System.nanoTime() / 1000;
        long gap = now - lastArrivalUs;
        long span = pts - lastPts;
        // A sender can leave the connection open after its final packet. Account
        // for the drain separately so it does not count as a mid-stream stall.
        if (playing) {
            int current = track.getUnderrunCount();
            if (current != underrunsDuringInput) {
                Log.i("TvCast", "PCM underrun atMs=" + written / BYTES_MS + " gapMs=" + gap / 1000
                        + " count=" + current);
                underrunsDuringInput = current;
            }
        }
        lastArrivalUs = now;
        lastPts = pts;
        if (span <= 0 || !playing) lateUs = 0;
        else if (gap > 150000) lateUs = Math.max(0, gap - span);
        else if (gap >= span / 2) lateUs = 0;
        else lateUs = Math.max(0, lateUs - span + gap);
        if (lateUs > 100000) {
            discarded += tail + size;
            tail = 0;
            return;
        }

        // Retain short partial writes. On prolonged overload keep the freshest samples.
        System.arraycopy(pcm, 0, pending, tail, size);
        int total = tail + size;
        int n = track.write(pending, 0, total, AudioTrack.WRITE_NON_BLOCKING);
        if (n < 0) throw new IOException("Audio output failed: " + n);
        written += n;
        tail = Math.min(MAX_TAIL, total - n);
        discarded += total - n - tail;
        if (tail > 0) System.arraycopy(pending, total - tail, pending, 0, tail);
        if (!playing && (written >= START_BYTES || n < total)) {
            track.play();
            playing = true;
        }
    }

    @Override public void close() {
        try {
            int total = track.getUnderrunCount();
            Log.i("TvCast", "PCM ms=" + written / BYTES_MS + " droppedMs=" + (discarded + tail) / BYTES_MS
                    + " underruns=" + total + " duringInput=" + underrunsDuringInput
                    + " afterInput=" + Math.max(0, total - underrunsDuringInput));
        } finally {
            track.release();
        }
    }
}
