package com.neon.tvcast;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.projection.MediaProjection;
import android.util.Log;
import java.io.IOException;

final class PlaybackAudio implements Runnable {
    private static final String TAG = "TvCastPhone";
    private final AudioRecord record;
    private final StreamSender out;
    private volatile boolean closed;

    private PlaybackAudio(AudioRecord record, StreamSender out) {
        this.record = record;
        this.out = out;
    }

    static PlaybackAudio start(MediaProjection projection, StreamSender out) {
        AudioRecord record = null;
        try {
            AudioPlaybackCaptureConfiguration playback = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .build();
            int channelMask = AudioFormat.CHANNEL_IN_STEREO;
            int encoding = AudioFormat.ENCODING_PCM_16BIT;
            int minimum = AudioRecord.getMinBufferSize(Wire.AUDIO_RATE, channelMask, encoding);
            record = new AudioRecord.Builder()
                    .setAudioFormat(new AudioFormat.Builder().setSampleRate(Wire.AUDIO_RATE)
                            .setEncoding(encoding).setChannelMask(channelMask).build())
                    .setBufferSizeInBytes(Math.max(19200, minimum * 2))
                    .setAudioPlaybackCaptureConfig(playback)
                    .build();
            record.startRecording();
            PlaybackAudio audio = new PlaybackAudio(record, out);
            new Thread(audio, "TvCastPlaybackAudio").start();
            return audio;
        } catch (RuntimeException error) {
            if (record != null) record.release();
            Log.w(TAG, "Playback capture unavailable", error);
            return null;
        }
    }

    @Override public void run() {
        byte[] pcm = new byte[Wire.AUDIO_RATE * 4 / 100];
        long start = System.nanoTime();
        try {
            while (!closed) {
                int size = record.read(pcm, 0, pcm.length, AudioRecord.READ_BLOCKING);
                if (size < 0) break;
                size -= size % 4;
                if (size > 0 && !closed) {
                    out.offer(pcm, size, Wire.AUDIO, (System.nanoTime() - start) / 1000, false);
                }
            }
        } catch (IOException error) {
            if (!closed) Log.i(TAG, "Audio connection ended", error);
        } finally {
            synchronized (this) {
                if (!closed) {
                    closed = true;
                    stopRecord();
                }
                record.release();
            }
        }
    }

    synchronized void close() {
        if (closed) return;
        closed = true;
        stopRecord();
    }

    private void stopRecord() {
        try {
            record.stop();
        } catch (IllegalStateException ignored) {
        }
    }
}
