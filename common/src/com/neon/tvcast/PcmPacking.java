package com.neon.tvcast;

import java.io.IOException;
import java.util.Arrays;

/** Byte-exact special cases for signed 16-bit stereo PCM. Stereo never loses a channel. */
final class PcmPacking {
    private PcmPacking() {}

    // Mutate only after the whole packet has been checked.
    static int pack(byte[] pcm, int size) {
        boolean silent = true;
        for (int i = 0; i < size; i += 4) {
            if (pcm[i] != pcm[i+2] || pcm[i+1] != pcm[i+3]) return Wire.AUDIO;
            if (pcm[i] != 0 || pcm[i+1] != 0) silent = false;
        }
        if (silent) {
            int samples = size / 4;
            pcm[0] = (byte) (samples >> 8);
            pcm[1] = (byte) samples;
            return Wire.SILENCE;
        }
        for (int i = 4; i < size; i += 4) {
            pcm[i / 2] = pcm[i];
            pcm[i / 2 + 1] = pcm[i+1];
        }
        return Wire.MONO;
    }

    static int encodedSize(int flags, int size) {
        return flags == Wire.SILENCE ? 2 : flags == Wire.MONO ? size / 2 : size;
    }

    static int unpack(byte[] data, int size, int flags) throws IOException {
        int limit = Math.min(data.length, Wire.MAX_AUDIO);
        if (size <= 0 || size > limit) throw new IOException("Invalid PCM size");
        if (flags == Wire.AUDIO && size % 4 == 0) return size;
        if (flags == Wire.SILENCE && size == 2) {
            int count = ((data[0] & 255) << 8) | (data[1] & 255);
            if (count < 1 || count > limit / 4) throw new IOException("Invalid silence length");
            Arrays.fill(data, 0, count * 4, (byte) 0);
            return count * 4;
        }
        if (flags == Wire.MONO && size % 2 == 0 && size <= limit / 2) {
            for (int i = size - 2; i >= 0; i -= 2) {
                byte lo = data[i], hi = data[i+1];
                data[2*i] = data[2*i+2] = lo;
                data[2*i+1] = data[2*i+3] = hi;
            }
            return 2 * size;
        }
        throw new IOException("Invalid PCM packet");
    }
}
