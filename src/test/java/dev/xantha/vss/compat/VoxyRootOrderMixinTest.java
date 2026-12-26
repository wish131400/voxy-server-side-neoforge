package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** Runs the real ring of the bundled Voxy with the VSS mixin applied. Units are root columns of 512 blocks. */
class VoxyRootOrderMixinTest {
    private static final String RING = "me.cortex.voxy.client.core.util.RingTracker";
    private static final int RADIUS = 65, COLUMNS_PER_FRAME = 12;
    private record Column(int x, int z) {
        long distanceSquared(Column centre) {
            long dx = x - centre.x, dz = z - centre.z;
            return dx * dx + dz * dz;
        }
    }
    private static Class<?> ringType, consumerType;

    @BeforeAll static void applyMixin() throws Exception {
        var harness = new VoxyMixinHarness(System.getProperty("vss.voxyJar"), """
            {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin",
             "plugin":"dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin","compatibilityLevel":"JAVA_17",
             "client":["voxy.VoxyRootOrderMixin"],"injectors":{"defaultRequire":1}}
            """);
        byte[] ring = loadable(harness.apply(RING)), consumer = loadable(harness.apply(RING + "$IUpdateConsumer"));
        class Loader extends ClassLoader {
            Loader() { super(VoxyRootOrderMixinTest.class.getClassLoader()); }
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                byte[] bytes = name.equals(RING) ? ring : name.equals(RING + "$IUpdateConsumer") ? consumer : null;
                if (bytes == null) return super.loadClass(name, resolve);
                Class<?> loaded = findLoadedClass(name);
                return loaded != null ? loaded : defineClass(name, bytes, 0, bytes.length);
            }
        }
        var loader = new Loader();
        ringType = loader.loadClass(RING);
        consumerType = loader.loadClass(RING + "$IUpdateConsumer");
    }

    /** Some Voxy builds target Java 25. Their ring uses nothing newer, so this JVM can run it under its own version. */
    private static byte[] loadable(byte[] type) {
        var bytes = java.nio.ByteBuffer.wrap(type);
        bytes.putShort(6, (short) Math.min(bytes.getShort(6), Runtime.version().feature() + 44));
        return type;
    }

    /** The native ring plus the roots its callbacks left alive. */
    private static final class Ring {
        final Object tracker;
        final Method process, move;
        final Set<Column> alive = new HashSet<>();
        final List<Column> added = new ArrayList<>();
        int mostAlive;

        Ring(Column centre) throws Exception {
            tracker = ringType.getConstructor(int.class, int.class, int.class, boolean.class)
                    .newInstance(RADIUS, centre.x, centre.z, true);
            process = ringType.getMethod("process", int.class, consumerType, consumerType);
            move = ringType.getMethod("moveCenter", int.class, int.class);
        }
        Object consumer(java.util.function.Consumer<Column> action) {
            InvocationHandler handler = (proxy, method, args) -> {
                action.accept(new Column((int) args[0], (int) args[1]));
                return null;
            };
            return Proxy.newProxyInstance(ringType.getClassLoader(), new Class<?>[]{consumerType}, handler);
        }
        int frame() throws Exception {
            int handled = (int) process.invoke(tracker, COLUMNS_PER_FRAME, consumer(column -> {
                assertTrue(alive.add(column), "A root is added once");
                added.add(column);
                mostAlive = Math.max(mostAlive, alive.size());
            }), consumer(column -> assertTrue(alive.remove(column), "Only a live root is removed")));
            assertTrue(handled <= COLUMNS_PER_FRAME);
            return handled;
        }
        void finish() throws Exception { while (frame() != 0) { } }
    }

    private static void assertNearestFirst(List<Column> added, Column centre) {
        for (int i = 1; i < added.size(); i++)
            assertTrue(added.get(i - 1).distanceSquared(centre) <= added.get(i).distanceSquared(centre),
                    "Root " + i + " of " + added.size() + " at " + added.get(i) + " is nearer than the one before it");
    }

    private static Set<Column> disc(Column centre) throws Exception {
        var ring = new Ring(centre);
        ring.finish();
        return ring.alive;
    }

    @Test void theGroundAroundThePlayerIsAddedFirst() throws Exception {
        var centre = new Column(-44, 12);
        var ring = new Ring(centre);
        ring.frame();
        assertTrue(ring.alive.contains(centre), "The player's own column belongs to the first frame");
        ring.finish();
        assertEquals(13_273, ring.alive.size());
        assertNearestFirst(ring.added, centre);
    }

    @Test void aTeleportWhileLoadingStartsAtTheNewPlaceAndNeverPilesUpRoots() throws Exception {
        var ring = new Ring(new Column(34, 36));
        for (int i = 0; i < 250; i++) ring.frame();
        int loadedBefore = ring.alive.size();
        ring.added.clear();
        ring.mostAlive = 0;
        var centre = new Column(-300, 11);
        ring.move.invoke(ring.tracker, centre.x, centre.z);
        for (int i = 0; i < 250; i++) ring.frame();
        assertTrue(ring.mostAlive <= loadedBefore + 1, ring.mostAlive + " roots alive after " + loadedBefore);
        ring.finish();
        assertNearestFirst(ring.added, centre);
        assertEquals(disc(centre), ring.alive);
    }

    @Test void flyingOneColumnFurtherWhileLoadingReordersWhatIsLeft() throws Exception {
        var ring = new Ring(new Column(0, 0));
        for (int i = 0; i < 20; i++) ring.frame();
        ring.added.clear();
        var centre = new Column(1, 1);
        ring.move.invoke(ring.tracker, centre.x, centre.z);
        ring.finish();
        assertNearestFirst(ring.added, centre);
        assertEquals(disc(centre), ring.alive);
    }
}
