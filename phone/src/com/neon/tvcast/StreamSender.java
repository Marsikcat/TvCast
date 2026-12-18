package com.neon.tvcast;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Iterator;

/** One socket writer. Producers never hold the socket lock or wait for network I/O. */
final class StreamSender implements Runnable, AutoCloseable {
    private static final int MAX_PICTURES = 6, MAX_PCM = 10;
    private static final int POOL_BYTES = 512 * 1024;
    private static final long MAX_AGE_MS = 120;
    private static final class Packet {
        byte[] data;
        long pts, queuedMs;
        int size, flags;
        boolean key;
    }

    private final DataOutputStream out;
    private final ArrayDeque<Packet> pending = new ArrayDeque<>();
    private final ArrayDeque<Packet> pool = new ArrayDeque<>();
    final StreamQuality quality;
    private int poolBytes, pictures, pictureBytes, pcm;
    private boolean closed, needKey;
    private long nextSync, writingSince = -1;
    private IOException error;
    private int framesSent, syncRequests;
    private long longestWrite;
    private long bytesSent;
    volatile boolean packAudio;

    StreamSender(DataOutputStream out, StreamQuality quality) {
        this.out = out;
        this.quality = quality;
    }

    static long now() { return System.nanoTime() / 1000000; }

    synchronized boolean requestSync(long time) throws IOException {
        check(time);
        if (!needKey || time < nextSync) return false;
        nextSync = time + 250;
        syncRequests++;
        return true;
    }

    private void check(long time) throws IOException {
        if (error != null) throw error;
        if (closed) throw new IOException("Sender closed");
        if (writingSince != -1 && time - writingSince >= 5000) {
            throw new IOException("TV stopped reading");
        }
    }

    synchronized void sample(long[] result) {
        result[0] = framesSent;
        result[1] = bytesSent;
        result[2] = longestWrite;
        result[3] = syncRequests;
        framesSent = syncRequests = 0;
        bytesSent = longestWrite = 0;
    }

    synchronized void offer(byte[] data, int size, int flags, long pts, boolean key)
            throws IOException {
        long time = now();
        check(time);
        if (size <= 0 || size > Wire.MAX_FRAME || size > data.length
                || (flags == Wire.AUDIO && (size > Wire.MAX_AUDIO || size % 4 != 0))) {
            throw new IOException("Invalid outgoing packet");
        }
        if (flags == Wire.FORMAT) {
            // A new configuration supersedes all unsent pictures and headers.
            discardVideo(true);
            needKey = false;
            nextSync = 0;
        } else if (flags == 0) {
            if (pictures >= MAX_PICTURES || pictureBytes + size > Wire.MAX_FRAME) {
                discardVideo(false);
                needKey = true;
            }
            if (needKey && !key) return;
            if (key) needKey = false;
            pictures++;
            pictureBytes += size;
        } else if (flags == Wire.AUDIO) {
            if (pcm >= MAX_PCM) {
                for (Iterator<Packet> it = pending.iterator(); it.hasNext();) {
                    Packet old = it.next();
                    if (old.flags == Wire.AUDIO) {
                        it.remove();
                        recycle(old);
                        pcm--;
                        break;
                    }
                }
            }
            pcm++;
        }
        // One FORMAT and CONFIG per encoder start.
        if (pending.size() >= MAX_PICTURES + MAX_PCM + 2) throw new IOException("Header overflow");
        Packet p = pool.pollFirst();
        if (p == null) p = new Packet();
        else poolBytes -= p.data.length;
        if (p.data == null || p.data.length < size) {
            p.data = new byte[(size + 2047) & ~2047];
        }
        System.arraycopy(data, 0, p.data, 0, size);
        p.flags = flags;
        p.pts = pts;
        p.size = size;
        p.key = key;
        p.queuedMs = time;
        pending.addLast(p);
        notifyAll();
    }

    private void discardVideo(boolean headers) {
        for (Iterator<Packet> it = pending.iterator(); it.hasNext();) {
            Packet p = it.next();
            if (p.flags == 0 || (headers && p.flags != Wire.AUDIO)) {
                it.remove();
                recycle(p);
            }
        }
        pictures = pictureBytes = 0;
    }

    private void recycle(Packet p) {
        if (poolBytes + p.data.length <= POOL_BYTES && pool.size() < MAX_PICTURES + MAX_PCM + 2) {
            pool.addLast(p);
            poolBytes += p.data.length;
        }
    }

    @Override public void run() {
        long heartbeat = now() + 2000;
        boolean brokenChain = false;
        try {
            while (true) {
                Packet p;
                synchronized (this) {
                    long remaining;
                    while (!closed && pending.isEmpty() && (remaining = heartbeat - now()) > 0) {
                        wait(remaining);
                    }
                    if (closed) return;
                    p = pending.pollFirst();
                    if (p != null) {
                        boolean stale = now() - p.queuedMs > MAX_AGE_MS;
                        if (p.flags == 0) {
                            pictures--;
                            pictureBytes -= p.size;
                            if (stale || (brokenChain && !p.key)) {
                                brokenChain = true;
                                needKey = true;
                                recycle(p);
                                continue;
                            }
                            if (p.key) {
                                brokenChain = false;
                                needKey = false;
                            }
                        } else if (p.flags == Wire.AUDIO) {
                            pcm--;
                            if (stale) {
                                recycle(p);
                                continue;
                            }
                        } else if (p.flags == Wire.FORMAT) {
                            brokenChain = false;
                        }
                    }
                    writingSince = now();
                }
                if (p == null) {
                    Wire.heartbeat(out);
                } else {
                    int flags = p.flags == Wire.AUDIO && packAudio
                            ? PcmPacking.pack(p.data, p.size) : p.flags;
                    Wire.frame(out, p.data, PcmPacking.encodedSize(flags, p.size), flags, p.pts);
                }
                long sent = now();
                synchronized (this) {
                    longestWrite = Math.max(longestWrite, sent - writingSince);
                    quality.sent(sent, sent - writingSince);
                    writingSince = -1;
                    if (p != null) {
                        if (p.flags == 0) {
                            framesSent++;
                            bytesSent += p.size;
                        }
                        recycle(p);
                    }
                }
                heartbeat = sent + 2000;
            }
        } catch (IOException e) {
            synchronized (this) { error = e; }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } finally {
            close();
        }
    }

    @Override public synchronized void close() {
        closed = true;
        pending.clear();
        pool.clear();
        notifyAll();
    }
}
