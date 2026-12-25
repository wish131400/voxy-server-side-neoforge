package dev.xantha.vss.client.prediction;

import java.lang.management.ManagementFactory;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;

/** Standalone JNI probe. Compile outside the mod classpath, one JVM per library.
 * Arguments: native-library chunk-count (complete-world.json height seed)+.
 * Optional -Ddump=path writes the raw little-endian buffers for a byte comparison.
 */
public final class RustWorldgenBackend {
    private static native long create(long seed, long zoom, String doc);
    private static native int close(long handle);
    private static native int rawChunk(long handle, int x, int z, ByteBuffer out);

    public static void main(String[] args) throws Exception {
        if (args.length < 5 || (args.length - 2) % 3 != 0) throw new IllegalArgumentException();
        int count = Integer.parseInt(args[1]);
        if (count < 1 || count > 20000) throw new IllegalArgumentException("chunk count");
        System.load(Path.of(args[0]).toAbsolutePath().toString());
        var cpu = ManagementFactory.getThreadMXBean();
        if (!cpu.isCurrentThreadCpuTimeSupported()) throw new UnsupportedOperationException("thread CPU");
        if (!cpu.isThreadCpuTimeEnabled()) cpu.setThreadCpuTimeEnabled(true);
        String dump = System.getProperty("dump");
        try (var file = dump == null ? null : FileChannel.open(Path.of(dump),
                StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            for (int i = 2; i < args.length; i += 3) {
                Path doc = Path.of(args[i]);
                int height = Integer.parseInt(args[i + 1]);
                if (height < 1 || height > 4096) throw new IllegalArgumentException("noise height");
                long seed = Long.parseLong(args[i + 2]);
                var output = ByteBuffer.allocateDirect(height * 256 * 4);
                long h = create(seed, 0, Files.readString(doc));
                if (h == 0) throw new IllegalStateException("create failed: " + doc);
                try {
                    var digest = MessageDigest.getInstance("SHA-256");
                    long ns = 0, wall = 0;
                    long[] times = new long[count];
                    for (int k = -6; k < count; k++) {
                        int x = k < 8 ? k - 1 : k % 2 == 0 ? k * 79 % 337 - 179 : k * 65407 % 1800000 - 900000;
                        int z = k < 8 ? 1 - k : k % 2 == 0 ? k * 149 % 617 - 288 : k * 78179 % 1800000 - 900000;
                        output.clear();
                        long t = cpu.getCurrentThreadCpuTime(), w = System.nanoTime();
                        if (rawChunk(h, x, z, output) != 256) throw new IllegalStateException("chunk " + x + "," + z);
                        if (k < 0) continue;
                        times[k] = System.nanoTime() - w;
                        wall += times[k];
                        ns += cpu.getCurrentThreadCpuTime() - t;
                        digest.update(output.duplicate());
                        if (file != null) while (output.hasRemaining()) file.write(output);
                    }
                    Arrays.sort(times);
                    System.out.println(doc.getFileName() + "," + seed + "," + count + "," + ns / 1e6 / count
                            + "," + wall / 1e6 / count + "," + times[(95 * count - 1) / 100] / 1e6
                            + "," + HexFormat.of().formatHex(digest.digest()));
                } finally {
                    close(h);
                }
            }
        }
    }
}
