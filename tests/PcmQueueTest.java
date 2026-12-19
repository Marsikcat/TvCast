package com.neon.tvcast;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

public class PcmQueueTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) throws Exception {
        PcmQueue q = new PcmQueue();
        ArrayDeque<Byte> expected = new ArrayDeque<>();
        Random rng = new Random(900);
        byte[] source = new byte[Wire.MAX_AUDIO];
        byte[] chunk = new byte[1920];
        long lost = 0;
        for (int i=0; i<500; i++) {
            int len = i % 53 == 0 ? source.length : 4 * (1+rng.nextInt(850));
            rng.nextBytes(source);
            q.offer(source,len);
            for (int j=0; j<len; j++) expected.add(source[j]);
            while (expected.size()>Math.max(len,PcmQueue.BACKLOG)) { expected.remove(); lost++; }
            if (i%4!=0) {
                int n=q.take(chunk);
                check(n==Math.min(chunk.length,expected.size()));
                for (int j=0;j<n;j++) check(chunk[j]==expected.remove());
            }
        }
        try {
            q.offer(source,7);
            throw new AssertionError();
        } catch (IOException expectedError) {}
        q.finish(null);
        while (!expected.isEmpty()) {
            int n=q.take(chunk);
            check(n>0 && n%4==0);
            for (int j=0;j<n;j++) check(chunk[j]==expected.remove());
        }
        check(q.take(chunk)==0 && q.droppedBytes()==lost);
        PcmQueue empty=new PcmQueue();
        AtomicInteger result=new AtomicInteger(-1);
        Thread consumer=new Thread(() -> {
            try { result.set(empty.take(chunk)); }
            catch (InterruptedException interrupted) { throw new AssertionError(interrupted); }
        });
        consumer.start();
        empty.finish(null);
        consumer.join(TimeUnit.SECONDS.toMillis(2));
        check(result.get()==0);
        System.out.println("PCM queue OK: FIFO, wrap, partial frames, overload, accounting and shutdown");
    }
}
