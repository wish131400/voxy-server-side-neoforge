import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;

/** Offline replay of big-endian (section key, 32768 packed voxels) records.
 * Only solid/air transitions. No occlusion metadata, model lookup, fluids,
 * transparent material interfaces, AO, quad merging, or GPU submission.
 * Outer planes are measured against air, not assumed to be visible in-game.
 * Run: java ColumnMaskReplay.java path/to/vol.bin ...
 */
class ColumnMaskReplay {
    static final long BLOCK = 0xfffffL << 27;
    static volatile long sink;
    record Sample(long[] dense, int[] starts, int[] runs, long[] states) {
        static Sample encode(long[] dense) {
            int[] starts = new int[1025], runs = new int[32768];
            long[] states = new long[32768];
            int n = 0;
            for (int i = 0; i < 1024; i++) {
                for (int y = 0; y < 32;) {
                    long state = dense[i + y * 1024];
                    int start = y++;
                    while (y < 32 && dense[i + y * 1024] == state) y++;
                    if ((state & BLOCK) == 0) continue;
                    runs[n] = (-1 << start) & (-1 >>> (32 - y));
                    states[n++] = state;
                }
                starts[i + 1] = n;
            }
            return new Sample(dense, starts, Arrays.copyOf(runs, n), Arrays.copyOf(states, n));
        }
        void masks(int[] columns, boolean sparse) {
            Arrays.fill(columns, 0);
            if (sparse) {
                for (int i = 0; i < 1024; i++) {
                    int bits = 0;
                    for (int j = starts[i]; j < starts[i+1]; j++) bits |= runs[j];
                    columns[i] = bits;
                }
            } else {
                for (int y = 0; y < 32; y++) for (int i = 0; i < 1024; i++)
                    if ((dense[i + y * 1024] & BLOCK) != 0) columns[i] |= 1 << y;
            }
        }
        long emit(int[] columns, boolean sparse, long[] verify) {
            masks(columns, sparse);
            long sum = 0;
            for (int i = 0; i < 1024; i++) {
                int a = columns[i];
                if (a == 0) continue;
                for (int face = 0; face < 6; face++) {
                    int neighbor = switch (face) {
                        case 0 -> (i & 31) == 0 ? 0 : columns[i-1];
                        case 1 -> (i & 31) == 31 ? 0 : columns[i+1];
                        case 2 -> a << 1;
                        case 3 -> a >>> 1;
                        case 4 -> i < 32 ? 0 : columns[i-32];
                        default -> i >= 992 ? 0 : columns[i+32];
                    };
                    int bits = a & ~neighbor, j = starts[i];
                    while (bits != 0) {
                        int y = Integer.numberOfTrailingZeros(bits), pos = i + y * 1024;
                        if (sparse) while ((runs[j] & (1 << y)) == 0) j++;
                        long state = sparse ? states[j] : dense[pos];
                        if (verify != null) verify[pos * 6 + face] = state;
                        sum += state ^ (pos * 6L + face);
                        bits &= bits - 1;
                    }
                }
            }
            return sum;
        }
    }
    static long run(Collection<Sample> samples, boolean sparse) {
        int[] temp = new int[1024];
        long sum = 0, start = System.nanoTime();
        for (int pass = 0; pass < 4; pass++) for (var s : samples) sum += s.emit(temp, sparse, null);
        sink = sum;
        return System.nanoTime() - start;
    }
    public static void main(String[] args) throws IOException {
        for (String path : args) {
            Map<Long, Sample> samples = new LinkedHashMap<>();
            try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(Path.of(path))))) {
                byte[] bytes = new byte[262144];
                while (in.available() > 0) {
                    long key = in.readLong();
                    if (in.readNBytes(bytes, 0, bytes.length) != bytes.length) {
                        System.out.println("Skipped incomplete final record"); break;
                    }
                    long[] dense = new long[32768];
                    ByteBuffer.wrap(bytes).asLongBuffer().get(dense);
                    samples.put(key, Sample.encode(dense));
                }
            }
            long[] a = new long[32768*6], b = a.clone();
            for (var s : samples.values()) {
                Arrays.fill(a, 0); Arrays.fill(b, 0);
                s.emit(new int[1024], false, a); s.emit(new int[1024], true, b);
                if (!Arrays.equals(a, b)) throw new AssertionError("material or face differs");
            }
            long[] dense = new long[15], sparse = dense.clone();
            for (int i = -12; i < dense.length; i++) {
                boolean reverse = (i & 1) != 0;
                long x = run(samples.values(), reverse), y = run(samples.values(), !reverse);
                if (i >= 0) { dense[i] = reverse ? y : x; sparse[i] = reverse ? x : y; }
            }
            Arrays.sort(dense); Arrays.sort(sparse);
            double scale = samples.size() * 4000.;
            System.out.printf("%s: %d sections, exact faces/states, dense %.2f us vs runs %.2f us (%.2fx)%n",
                    path, samples.size(), dense[7]/scale, sparse[7]/scale, (double)dense[7]/sparse[7]);
        }
    }
}
