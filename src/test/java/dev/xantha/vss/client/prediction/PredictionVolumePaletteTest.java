package dev.xantha.vss.client.prediction;

import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionVolumePaletteTest {
    // Exercise the actual production class without exhausting the process-wide
    // palette shared by unrelated tests. No production reset hook is needed.
    private static final class Isolated implements AutoCloseable {
        final URLClassLoader loader = new URLClassLoader(new URL[]{
                PredictionColumnVolume.class.getProtectionDomain().getCodeSource().getLocation(),
                ClientColumnSample.class.getProtectionDomain().getCodeSource().getLocation()
        }, ClassLoader.getPlatformClassLoader());
        final Method factory, block, bytes;

        Isolated() throws Exception {
            Class<?> type = loader.loadClass(PredictionColumnVolume.class.getName());
            factory = type.getMethod("ofRuns", int[].class);
            block = type.getDeclaredMethod("block", int.class);
            block.setAccessible(true);
            bytes = type.getDeclaredMethod("bytes");
            bytes.setAccessible(true);
        }

        Object make(int... words) throws Exception {
            return factory.invoke(null, (Object) words);
        }

        Object single(int id) throws Exception {
            return make(-96, 415, id, 2);
        }

        @Override public void close() throws java.io.IOException { loader.close(); }
    }

    @Test void saturationKeepsOldCodesAndPreservesEveryIdInMixedColumns() throws Exception {
        try (var p = new Isolated()) {
            Object first = p.single(Integer.MAX_VALUE);
            assertEquals(48L, p.bytes.invoke(first));
            for (int i = 0; i < 4095; i++) {
                Object value = p.single(i);
                assertEquals(48L, p.bytes.invoke(value));
                assertEquals(i, p.block.invoke(value, 0));
            }
            var mixed = p.make(-96, -2, 0, 0, 0, 1, 30000, 1, 1, 415, Integer.MAX_VALUE, 2);
            assertEquals(0, p.block.invoke(mixed, 0));
            assertEquals(30000, p.block.invoke(mixed, 1));
            assertEquals(Integer.MAX_VALUE, p.block.invoke(mixed, 2));
            assertEquals(88L, p.bytes.invoke(mixed));
            assertEquals(mixed, p.make(-96, -2, 0, 0, 0, 1, 30000, 1, 1, 415, Integer.MAX_VALUE, 2));
            assertNotEquals(mixed, p.make(-96, -2, 0, 0, 0, 1, 30001, 1, 1, 415, Integer.MAX_VALUE, 2));
            assertEquals(Arrays.hashCode(new int[]{-96,415,Integer.MAX_VALUE,2}), first.hashCode());
            assertEquals(first, p.single(Integer.MAX_VALUE));
            assertEquals(Integer.MAX_VALUE, p.block.invoke(first, 0));
            assertEquals(48L, p.bytes.invoke(p.single(4094)));
        }
    }

    @Test void concurrentWritersPublishOneStableCodePerId() throws Exception {
        try (var p = new Isolated(); var pool = Executors.newFixedThreadPool(4)) {
            var gate = new CyclicBarrier(4);
            var futures = new ArrayList<Future<Object[]>>();
            for (int worker = 0; worker < 4; worker++) {
                final int lane = worker;
                futures.add(pool.submit(() -> {
                    var columns = new Object[4096];
                    gate.await();
                    for (int n = 0; n < columns.length; n++) {
                        int i = n < 512 ? n : (n-512 + 887*lane) % 3584 + 512;
                        int id = 30000 + i*65537;
                        var column = p.single(id);
                        assertEquals(id, p.block.invoke(column, 0));
                        columns[i] = column;
                    }
                    return columns;
                }));
            }
            Object[] expected = futures.getFirst().get();
            for (var future : futures) {
                Object[] columns = future.get();
                for (int i = 0; i < columns.length; i++) {
                    assertEquals(expected[i], columns[i]);
                    assertEquals(30000 + i*65537, p.block.invoke(columns[i], 0));
                    assertEquals(48L, p.bytes.invoke(columns[i]));
                }
            }
        }
    }
}
