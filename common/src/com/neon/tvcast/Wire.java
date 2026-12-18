package com.neon.tvcast;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

final class Wire {
    static final int PORT = 8765;
    static final int MAGIC = 0x544C4B31; // TLK1
    static final int AV_MAGIC = 0x544C4B32; // TLK2
    static final int SCREEN_MAGIC = 0x544C4B33; // TLK3
    static final int ACCEPT = 6;
    static final int REJECT = 21;
    // TLK3: a heartbeat before the first packet opts in to one-byte feedback.
    // Earlier receivers simply ignore the heartbeat.
    static final int REQUEST_SYNC = 0x31;
    static final int REDUCE_LOAD = 0x32;
    static final int AUDIO_PACKING = 0x33; // TV supports compact lossless PCM
    static final int MAX_FRAME = 1024 * 1024;
    static final int CONFIG = 2; // MediaCodec.BUFFER_FLAG_CODEC_CONFIG
    static final int AUDIO = 4;
    static final int FORMAT = 8;
    static final int MONO = 16;
    static final int SILENCE = 32;
    static final int AUDIO_RATE = 48000;
    static final int MAX_AUDIO = 32768;

    static void hello(DataOutputStream out, String code, int width, int height, int fps)
            throws IOException {
        out.writeInt(SCREEN_MAGIC);
        out.write(code.getBytes(StandardCharsets.US_ASCII));
        out.writeShort(width);
        out.writeShort(height);
        out.writeByte(fps);
        out.flush();
    }

    static int checkCode(DataInputStream in, String expected) throws IOException {
        int magic = in.readInt();
        if (magic != MAGIC && magic != AV_MAGIC && magic != SCREEN_MAGIC) return 0;
        byte[] code = new byte[6];
        in.readFully(code);
        return MessageDigest.isEqual(code, expected.getBytes(StandardCharsets.US_ASCII)) ? magic : 0;
    }

    static boolean validSize(int width, int height) {
        return width >= 64 && height >= 64 && width <= 1280 && height <= 1280
                && width % 2 == 0 && height % 2 == 0 && width * height <= 1280 * 720;
    }

    static boolean validAvSize(int width, int height, int fps) {
        return width >= 64 && height >= 64 && width <= 1920 && height <= 1088
                && width % 2 == 0 && height % 2 == 0 && (fps == 24 || fps == 30 || fps == 60);
    }

    static void frame(DataOutputStream out, byte[] bytes, int size, int flags, long micros)
            throws IOException {
        if (size <= 0 || size > MAX_FRAME) throw new IOException("Слишком большой кадр");
        synchronized (out) {
            out.writeInt(size);
            out.writeInt(flags);
            out.writeLong(micros);
            out.write(bytes, 0, size);
            out.flush();
        }
    }

    static void heartbeat(DataOutputStream out) throws IOException {
        synchronized (out) {
            out.writeInt(0);
            out.flush();
        }
    }

    static byte[] dimensions(int width, int height, int fps) {
        return ByteBuffer.allocate(5).putShort((short) width)
                .putShort((short) height).put((byte) fps).array();
    }
}
