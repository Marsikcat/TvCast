package com.neon.tvcast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class StreamSenderTest {
    private static void check(boolean value, String test) {
        if (!value) throw new AssertionError(test);
    }

    private static void audio() throws Exception {
        Random random = new Random(21);
        for (int length : new int[]{4, 8, 1920, 1924, 4096, Wire.MAX_AUDIO}) {
            byte[] pcm = new byte[length];
            for (int expected : new int[]{Wire.SILENCE, Wire.MONO, Wire.AUDIO}) {
                if (expected == Wire.MONO) {
                    random.nextBytes(pcm);
                    for (int i = 0; i < length; i += 4) {
                        pcm[i+2] = pcm[i];
                        pcm[i+3] = pcm[i+1];
                    }
                }
                // A single different byte at the very end must preserve the entire stereo packet.
                if (expected == Wire.AUDIO) pcm[length-1] ^= 1;
                byte[] original = pcm.clone();
                int kind = PcmPacking.pack(pcm, length);
                check(kind == expected, "packet type");
                int bytes = PcmPacking.encodedSize(kind, length);
                Arrays.fill(pcm, bytes, length, (byte) 123);
                check(PcmPacking.unpack(pcm, bytes, kind) == length, "PCM size");
                check(Arrays.equals(pcm, original), "byte-exact PCM");
            }
        }
        byte[] bad = new byte[Wire.MAX_AUDIO];
        Arrays.fill(bad, (byte) 255);
        for (int[] test : new int[][]{{Wire.SILENCE, 2}, {Wire.SILENCE, 3}, {Wire.MONO, 3},
                {Wire.MONO, Wire.MAX_AUDIO}, {Wire.AUDIO, 0}, {Wire.AUDIO, 7}, {Wire.CONFIG, 4}}) {
            try {
                PcmPacking.unpack(bad, test[1], test[0]);
                throw new AssertionError("accepted malformed audio");
            } catch (IOException expected) {}
        }
    }

    private static final class Gate extends ByteArrayOutputStream {
        final CountDownLatch blocked = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final CountDownLatch delivered = new CountDownLatch(1);
        int flushed;

        @Override public void flush() throws IOException {
            if (++flushed == 1) {
                blocked.countDown();
                try {
                    if (!release.await(3, TimeUnit.SECONDS)) throw new IOException("test timeout");
                } catch (InterruptedException error) { throw new IOException(error); }
            }
            if (flushed == 5) delivered.countDown();
        }
    }

    private static void stall(boolean packed) throws Exception {
        Gate wire = new Gate();
        StreamSender sender = new StreamSender(new DataOutputStream(wire), new StreamQuality());
        sender.packAudio = packed;
        Thread worker = new Thread(sender);
        worker.start();
        try {
            byte[] bytes = new byte[1920];
            sender.offer(bytes, 10, 0, 0, true);
            check(wire.blocked.await(1, TimeUnit.SECONDS), "writer is held");
            for (int i = 1; i < 80; i++) {
                sender.offer(bytes, 50, 0, i * 16667L, false);
                sender.offer(bytes, bytes.length, Wire.AUDIO, i * 10000L, false);
            }
            check(sender.requestSync(StreamSender.now()), "fresh IDR needed after overflow");
            check(!sender.requestSync(StreamSender.now()), "limit IDR requests");
            Thread.sleep(160); // Simulate network backpressure longer than the send budget.
            sender.offer(Wire.dimensions(720, 960, 60), 5, Wire.FORMAT, 0, false);
            sender.offer(bytes, 7, Wire.CONFIG, 0, false);
            sender.offer(bytes, 33, 0, 1000000, true);
            sender.offer(bytes, bytes.length, Wire.AUDIO, 1000000, false);
            Arrays.fill(bytes, (byte) 77);
            wire.release.countDown();
            check(wire.delivered.await(1, TimeUnit.SECONDS), "fresh packets delivered");
        } finally {
            wire.release.countDown();
            sender.close();
            worker.join(1500);
        }
        check(!worker.isAlive(), "worker stopped");
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(wire.toByteArray()));
        for (int[] pair : new int[][]{{0,10}, {Wire.FORMAT,5}, {Wire.CONFIG,7}, {0,33},
                {packed ? Wire.SILENCE : Wire.AUDIO, packed ? 2 : 1920}}) {
            int length = in.readInt();
            int flags = in.readInt();
            check(length == pair[1] && flags == pair[0], "no stale packets after stall");
            in.readLong();
            byte[] data = new byte[length];
            in.readFully(data);
            if (flags == Wire.CONFIG || flags == 0) check(data[0] == 0, "immutable packet copy");
        }
        check(in.available() == 0, "clean end");
    }

    public static void main(String[] args) throws Exception {
        audio();
        stall(false);
        stall(true);
        System.out.println("OK: PCM round trip, malformed input, legacy and packed streams under backpressure");
    }
}
