package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;

class VoxyQuadCompressionTest {
    @Test void mixedPagesAndTailsPreserveAllBits() {
        var codec = new VoxyQuadPages();
        var random = new Random(42);
        for (int n : new int[]{1, 2, 127, 128, 129, 255, 256, 257, 513, 4095, 65536}) {
            for (int types : new int[]{1, 8, 64, 65, 256}) {
                long[] high = random.longs(types).toArray();
                for (int i = 0; i < n; i++)
                    codec.input[i] = ((i >> 8 & 1) == 1 ? random.nextLong() : high[i % types]) & ~0x3ffffffL
                            | random.nextInt(1 << 26);
                long pos = random.nextLong();
                int size = codec.encode(pos, n);
                assertEquals(pos, Long.rotateLeft(codec.packed[0], 32));
                for (int i = 0; i < n; i++) {
                    int page = i >>> 8, slot = i & 255;
                    int descriptor = (int)(codec.packed[1 + page / 2] >>> (32 * (page & 1)));
                    int offset = descriptor & 0xffffff, distance = descriptor >>> 24;
                    assertTrue(offset < size);
                    long decoded;
                    if (distance == 0) {
                        assertTrue(offset + slot < size);
                        decoded = codec.packed[offset + slot];
                    } else {
                        int word = (int)(codec.packed[offset + slot / 2] >>> (32 * (slot & 1)));
                        int key = offset + distance + (word >>> 26);
                        assertTrue(key < size);
                        decoded = codec.packed[key] | (word & 0x3ffffff);
                    }
                    assertEquals(codec.input[i], decoded);
                }
            }
        }
    }

    @Test void paletteKeepsCanonicalIdentityAndScratchOwnership() {
        for (int kinds : new int[]{2, 64, 255, 256, 257}) {
            long[] input = new long[32768], values = new long[8192];
            int[] ends = new int[values.length];
            for (int i = 0; i < values.length; i++) {
                values[i] = Long.MIN_VALUE | ((long)(i % kinds) << 47) | (i % kinds);
                ends[i] = (i + 1) * 4;
                Arrays.fill(input, i * 4, ends[i], values[i]);
            }
            var data = VoxySectionData.compactCopy(input);
            var expected = input.clone();
            Arrays.fill(input, -1);
            assertEquals(VoxySectionSignature.compact(values, ends), data.contentIdentity());
            assertArrayEquals(expected, data.array());
            if (kinds <= 256) assertTrue(data.bytes() < 30000);
            for (int face = 0; face < 6; face++) {
                long[] plane = new long[1024];
                data.copyFace(face, plane);
                for (int i = 0; i < 1024; i++) assertEquals(expected[VoxyFaceData.index(face, i)], plane[i]);
            }
        }
    }

    @Test void incompleteShaderPairNeverEnablesPacking() {
        VoxyQuadShaders.takeReady();
        String other = "void main() {}";
        assertSame(other, VoxyQuadShaders.patch("voxy:lod/gl46/quads3.vert", other));
        assertFalse(VoxyQuadShaders.takeReady());
    }
}
