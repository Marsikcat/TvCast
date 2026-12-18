package com.neon.tvcast;

/** Session-local adaptation. All timestamps are monotonic milliseconds. */
final class StreamQuality {
    static final int KEEP = 0, CHANGE_RATE = 1, CHANGE_FORMAT = 2;
    private static final long CLEAR_MS = 25000;
    private final int preset;
    int level;
    boolean rateLimited;
    private int beforeFpsLimit, stalls;
    private long blockedMs, windowStart, allowChange, lastPressure;
    private long retryMs = CLEAR_MS, lastUpgrade = -1;

    StreamQuality() { this(0); }

    StreamQuality(int preset) {
        this.preset = preset >= 0 && preset <= 2 ? preset : 0;
        level = beforeFpsLimit = this.preset;
    }

    boolean adapted() { return level > preset || rateLimited; }

    synchronized void sent(long now, long durationMs) {
        if (durationMs < 45) return;
        if (now - windowStart >= 5000) resetWindow(now);
        stalls++;
        blockedMs += durationMs;
        // An isolated scheduling hiccup must not keep an otherwise stable stream at 30 fps.
        if (durationMs >= 300 || (stalls >= 3 && blockedMs >= 400)) lastPressure = now;
    }

    private void resetWindow(long now) {
        stalls = 0;
        blockedMs = 0;
        windowStart = now;
    }

    synchronized void reconfigured(long now) {
        rateLimited = false;
        lastPressure = now;
        allowChange = now + 6000;
        resetWindow(now);
    }

    synchronized int update(long now, boolean sync, boolean decoderBusy, boolean canDownsize, int fps) {
        if (now - windowStart >= 5000) resetWindow(now);
        boolean networkBusy = stalls >= 3 && blockedMs >= 400;
        if (sync || decoderBusy || networkBusy) lastPressure = now;
        if (now < allowChange) return KEEP;
        if (networkBusy || decoderBusy) {
            if (lastUpgrade >= 0 && now - lastUpgrade < 15000) {
                retryMs = Math.min(120000, retryMs * 2);
                lastUpgrade = -1;
            }
            allowChange = now + 6000;
            resetWindow(now);
            if (networkBusy && !decoderBusy && !rateLimited) {
                rateLimited = true;
                return CHANGE_RATE;
            }
            return reduceFormat(canDownsize, fps);
        }
        if (!adapted() || now - lastPressure < retryMs) return KEEP;
        lastPressure = lastUpgrade = now;
        allowChange = now + 6000;
        if (rateLimited) {
            rateLimited = false;
            return CHANGE_RATE;
        }
        level = level == 2 ? beforeFpsLimit : 0;
        return CHANGE_FORMAT;
    }

    int rateUnsupported(boolean canDownsize, int fps) {
        if (!rateLimited) return CHANGE_FORMAT;
        rateLimited = false;
        return reduceFormat(canDownsize, fps);
    }

    private int reduceFormat(boolean canDownsize, int fps) {
        if (level == 0 && canDownsize && fps > 30) {
            level = 1;
        } else if (level < 2 && (fps > 30 || canDownsize)) {
            beforeFpsLimit = level;
            level = 2;
        } else return KEEP;
        return CHANGE_FORMAT;
    }
}
