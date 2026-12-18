package com.neon.tvcast;

import android.media.MediaCodec;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

/** Per-format counters. Relative drift excludes the initial network transit time. */
final class PlaybackStats {
    private final AtomicInteger presented = new AtomicInteger();
    private long startUs, originUs, maxDelayUs, lastDelayUs, firstUs, lastRenderUs, maxGapUs;
    private int received, submitted, skipped, discarded, renderCount;

    void attach(MediaCodec decoder) {
        decoder.setOnFrameRenderedListener((codec, pts, time) -> presented.incrementAndGet(),
                new Handler(Looper.getMainLooper()));
    }

    synchronized void input(long pts) {
        long now = System.nanoTime() / 1000;
        if (startUs == 0) {
            startUs = now;
            firstUs = now;
            originUs = now - pts;
        }
        originUs = Math.min(originUs, now - pts);
        received++;
    }

    synchronized void discard(int count) { discarded += count; }

    synchronized void output(long pts, boolean render) {
        if (startUs == 0) return;
        if (render) submitted++;
        else skipped++;
        long now = System.nanoTime() / 1000;
        if (render) {
            if (renderCount++ == 0) Log.i("TvCastPerf", "First output ms=" + (now - firstUs) / 1000);
            else maxGapUs = Math.max(maxGapUs, now - lastRenderUs);
            lastRenderUs = now;
        }
        lastDelayUs = Math.max(0, now - originUs - pts);
        maxDelayUs = Math.max(maxDelayUs, lastDelayUs);
        long elapsed = now - startUs;
        if (elapsed < 5000000L) return;
        double rate = 1000000d / elapsed;
        Log.i("TvCastPerf", String.format(Locale.ROOT,
                "in=%.1f out=%.1f rendered=%.1f skip=%d discard=%d lagMs=%d peakMs=%d",
                received * rate, submitted * rate, presented.getAndSet(0) * rate, skipped, discarded,
                lastDelayUs / 1000, maxDelayUs / 1000));
        received = submitted = skipped = discarded = 0;
        maxDelayUs = 0;
        startUs = now;
    }

    synchronized void finish() {
        if (lastRenderUs <= firstUs) return;
        Log.i("TvCastPerf", String.format(Locale.ROOT,
                "Mode frames=%d avgOut=%.1f maxGapMs=%d", renderCount,
                (renderCount - 1) * 1000000.0 / (lastRenderUs - firstUs), maxGapUs / 1000));
    }
}
