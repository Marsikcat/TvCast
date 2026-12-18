package com.neon.tvcast;

import java.io.IOException;
import java.util.ArrayDeque;

/** Single producer (TCP) and single consumer (decoder). Never wait for the codec in offer(). */
final class LiveQueue {
    static final class Frame {
        byte[] bytes;
        int size, flags;
        long pts;
    }

    private static final int CAPACITY = 16;
    private static final int BYTE_LIMIT = 1536 * 1024;
    private final ArrayDeque<Frame> pending = new ArrayDeque<>();
    private final ArrayDeque<Frame> pool = new ArrayDeque<>();
    private int queuedBytes, poolBytes;
    private boolean needIdr, closed;
    private long lastSyncNs, lastStrikeNs, firstPressureNs;
    private int strikes;
    private volatile long newestPts;
    private volatile long outputPts = -1;
    private long lastDisplayNs, windowNs;
    private int skippedInWindow;
    private volatile long slowUntilNs;
    final PlaybackStats stats = new PlaybackStats();

    synchronized int offer(byte[] data, int size, int flags, long pts) throws IOException {
        if (closed) throw new IOException("Playback stopped");
        int request = 0;
        if (flags == 0) {
            stats.input(pts);
            newestPts = pts;
            boolean idr = keyFrame(data, size);
            Frame first = pending.peek();
            long backlog = first == null || first.flags != 0 ? 0 : pts - first.pts;
            if (idr) {
                // Switch only at an independent picture. Keep decoder configuration.
                if (needIdr || backlog >= 100000) discardPictures();
                needIdr = false;
            }
            if (pending.size() >= CAPACITY || queuedBytes + size > BYTE_LIMIT) {
                if (idr) discardPictures();
                else needIdr = true;
            }
            long decoded = outputPts;
            boolean late = needIdr || backlog >= 150000 || (decoded >= 0 && pts - decoded >= 200000
                    && pending.size() >= 3);
            long now = System.nanoTime();
            if (late || now < slowUntilNs) request = pressure(now, late && !idr);
            if (needIdr) {
                stats.discard(1);
                return request;
            }
        }
        if (pending.size() >= CAPACITY || queuedBytes + size > BYTE_LIMIT) {
            throw new IOException("Too much decoder configuration");
        }
        Frame next = pool.pollFirst();
        if (next == null) next = new Frame();
        else poolBytes -= next.bytes.length;
        if (next.bytes == null || next.bytes.length < size) {
            next.bytes = new byte[(size + 4095) & ~4095];
        }
        System.arraycopy(data, 0, next.bytes, 0, size);
        next.pts = pts;
        next.flags = flags;
        next.size = size;
        pending.addLast(next);
        queuedBytes += size;
        notifyAll();
        return request;
    }

    private int pressure(long now, boolean sync) {
        // A single burst needs a fresh IDR, not a lasting quality change.
        if (lastStrikeNs == 0 || now - lastStrikeNs >= 1000000000L) {
            lastStrikeNs = now;
            if (strikes == 0 || now - firstPressureNs > 6000000000L) {
                firstPressureNs = now;
                strikes = 0;
            }
            if (++strikes >= 4) {
                strikes = 0;
                return Wire.REDUCE_LOAD;
            }
        }
        if (sync && (lastSyncNs == 0 || now - lastSyncNs >= 350000000L)) {
            lastSyncNs = now;
            return Wire.REQUEST_SYNC;
        }
        return 0;
    }

    private void discardPictures() {
        int count = pending.size();
        while (count-- > 0) {
            Frame frame = pending.removeFirst();
            if (frame.flags == Wire.CONFIG) pending.addLast(frame);
            else {
                queuedBytes -= frame.size;
                stats.discard(1);
                recycle(frame);
            }
        }
    }

    synchronized Frame take(boolean draining) throws InterruptedException {
        if (pending.isEmpty() && !closed) wait(draining ? 3 : 0);
        if (closed) return null;
        Frame frame = pending.pollFirst();
        if (frame != null) queuedBytes -= frame.size;
        return frame;
    }

    synchronized void recycle(Frame frame) {
        if (pool.size() < CAPACITY && poolBytes + frame.bytes.length <= BYTE_LIMIT) {
            pool.addLast(frame);
            poolBytes += frame.bytes.length;
        }
    }

    boolean display(long pts) {
        outputPts = pts;
        long now = System.nanoTime();
        // Keep decoding references, but avoid filling the display with obsolete pictures.
        if (now - windowNs >= 1000000000L) {
            windowNs = now;
            skippedInWindow = 0;
        }
        if (newestPts - pts > 85000 && now - lastDisplayNs < 45000000) {
            if (++skippedInWindow == 7) slowUntilNs = now + 500000000L;
            return false;
        }
        lastDisplayNs = now;
        return true;
    }

    synchronized boolean isClosed() { return closed; }

    synchronized void close() {
        closed = true;
        notifyAll();
    }

    // Annex B: either length of start code, including AUD/SPS/PPS preceding the IDR.
    static boolean keyFrame(byte[] data, int size) {
        for (int i = 2; i + 1 < size; i++) {
            if (data[i] == 1 && data[i-1] == 0 && data[i-2] == 0) {
                int type = data[i+1] & 31;
                if (type == 5) return true;
                if (type == 1) return false;
            }
        }
        return false;
    }
}
