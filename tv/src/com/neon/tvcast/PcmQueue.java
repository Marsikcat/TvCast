package com.neon.tvcast;

import java.io.IOException;

/** Ring of interleaved stereo frames. The reader never calls Android audio APIs. */
final class PcmQueue {
    static final int BYTES_MS = Wire.AUDIO_RATE * 4 / 1000;
    static final int BACKLOG = 80 * BYTES_MS;
    // A single valid packet may be longer than the normal queue budget.
    private final byte[] ring = new byte[Math.max(Wire.MAX_AUDIO, BACKLOG)];
    private int head, used;
    private long dropped;
    private boolean done;
    private IOException error;

    synchronized void offer(byte[] data, int length) throws IOException {
        if (error != null) throw error;
        if (done) throw new IOException("Audio queue closed");
        if (length <= 0 || length > data.length || length > Wire.MAX_AUDIO || length % 4 != 0)
            throw new IOException("Invalid stereo frame");
        int overflow = used + length - Math.max(BACKLOG, length);
        if (overflow > 0) {
            head = (head + overflow) % ring.length;
            used -= overflow;
            dropped += overflow;
        }
        int end = (head + used) % ring.length;
        int first = Math.min(length, ring.length - end);
        System.arraycopy(data, 0, ring, end, first);
        System.arraycopy(data, first, ring, 0, length-first);
        used += length;
        notifyAll();
    }

    synchronized int take(byte[] out) throws InterruptedException {
        while (!done && used == 0) wait();
        if (used == 0) return 0;
        int n = Math.min(used, out.length);
        int first = Math.min(n, ring.length - head);
        System.arraycopy(ring, head, out, 0, first);
        System.arraycopy(ring, 0, out, first, n-first);
        head = (head+n) % ring.length;
        used -= n;
        return n;
    }

    synchronized void finish(IOException cause) {
        if (cause != null) error = cause;
        done = true;
        notifyAll();
    }

    synchronized long droppedBytes() { return dropped + used; }
}
