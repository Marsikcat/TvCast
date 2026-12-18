package com.neon.tvcast;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Runs on a host JVM, without opening a codec or connecting to a device. */
public final class LiveQueueTest {
    private static final byte[] IDR = {0, 0, 0, 1, 9, 0x10, 0, 0, 1, 0x67, 1, 0, 0, 1, 0x65};
    private static final byte[] P = {0, 0, 1, 0x41};
    private static final byte[] CONFIG = {0, 0, 0, 1, 0x67};

    public static void main(String[] args) throws Exception {
        check(LiveQueue.keyFrame(IDR, IDR.length), "IDR after AUD and SPS");
        check(!LiveQueue.keyFrame(IDR, IDR.length - 1), "ignore bytes outside packet");
        check(!LiveQueue.keyFrame(P, P.length), "non-IDR");
        check(!LiveQueue.keyFrame(CONFIG, CONFIG.length), "SPS is not an IDR");

        LiveQueue q = new LiveQueue();
        for (int i = 0; i < 1000; i++) {
            byte[] data = i % 60 == 0 ? IDR : P;
            long pts = i * 1000000L / 60;
            check(q.offer(data, data.length, 0, pts) == 0, "no pressure on drained queue");
            LiveQueue.Frame f = q.take(true);
            check(f.pts == pts && f.size == data.length && q.display(pts), "steady output");
            q.recycle(f);
        }

        q = new LiveQueue();
        q.offer(CONFIG, CONFIG.length, Wire.CONFIG, 0);
        q.offer(IDR, IDR.length, 0, 0);
        boolean requested = false;
        for (int i = 1; i <= 50; i++) {
            requested |= q.offer(P, P.length, 0, i * 16667L) == Wire.REQUEST_SYNC;
        }
        check(requested, "sync request on overflow");
        q.offer(IDR, IDR.length, 0, 1000000);
        check(q.take(true).flags == Wire.CONFIG, "preserve setup after seek");
        check(q.take(true).pts == 1000000, "purge stale pictures on IDR");
        check(q.take(true) == null, "stale queue empty");

        byte[] large = new byte[Wire.MAX_FRAME];
        System.arraycopy(P, 0, large, 0, P.length);
        q.offer(large, large.length, 0, 1010000);
        q.offer(large, large.length, 0, 1020000);
        check(q.take(true).pts == 1010000, "first large packet kept");
        q.offer(P, P.length, 0, 1030000);
        check(q.take(true) == null, "ignore dependent frames after byte cap");
        q.offer(IDR, IDR.length, 0, 1040000);
        check(q.take(true).pts == 1040000, "resume from sync");

        LiveQueue waiting = new LiveQueue();
        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try { check(waiting.take(false) == null, "closed queue should return null"); }
            catch (Throwable t) { error.set(t); }
        });
        thread.start();
        waiting.close();
        thread.join(TimeUnit.SECONDS.toMillis(1));
        check(!thread.isAlive() && error.get() == null, "stop wakes consumer");
        System.out.println("LiveQueue OK: steady, resync, configuration, memory cap, close");
    }

    private static void check(boolean test, String message) {
        if (!test) throw new AssertionError(message);
    }
}
