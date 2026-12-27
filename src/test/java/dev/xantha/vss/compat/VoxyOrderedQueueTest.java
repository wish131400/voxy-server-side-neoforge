package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.mixin.voxy.StrictVoxyIngestPlugin;
import it.unimi.dsi.fastutil.objects.Object2ObjectLinkedOpenHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;

public class VoxyOrderedQueueTest {
    public static class Engine { }
    public static class Voxels { public int x, y, z; }
    public static class Updater {
        public static void insertUpdate(Engine engine, Voxels section) { }
    }
    public static class Queue {
        public record IngestSection(int key) { }
        public final Object2ObjectLinkedOpenHashMap<Integer, IngestSection> ingestQueue =
                new Object2ObjectLinkedOpenHashMap<>();
        public boolean rawIngest0(int key) { return queueIngest(new IngestSection(key)); }
        private synchronized boolean queueIngest(IngestSection task) {
            Integer key = task.key();
            if (ingestQueue.replace(key, task) != null) return true;
            ingestQueue.put(key, task);
            return true;
        }
        public void processJob() {
            IngestSection task;
            synchronized (this) { task = ingestQueue.removeFirst(); }
            Updater.insertUpdate(new Engine(), new Voxels());
        }
        public void shutdown() {
            while (!ingestQueue.isEmpty()) ingestQueue.removeFirst().key();
        }
    }

    private static ClassNode input() throws Exception {
        var mapping = Map.of(Type.getInternalName(Engine.class), "me/cortex/voxy/common/world/WorldEngine",
                Type.getInternalName(Updater.class), "me/cortex/voxy/common/world/WorldUpdater",
                Type.getInternalName(Voxels.class), "me/cortex/voxy/common/voxelization/VoxelizedSection");
        ClassNode node = new ClassNode();
        try (var in = Queue.class.getResourceAsStream("/" + Type.getInternalName(Queue.class) + ".class")) {
            new ClassReader(in).accept(new ClassRemapper(node, new SimpleRemapper(mapping)), 0);
        }
        return node;
    }

    @Test void noPartialHooksOnUnknownQueue() throws Exception {
        var node = input();
        node.methods.removeIf(m -> m.name.equals("shutdown"));
        assertFalse(StrictVoxyIngestPlugin.instrument(node));
        assertFalse(node.methods.stream().anyMatch(m -> m.name.startsWith("vss$")));
    }

    @Test void replacementWriteAndDrainSettleEachTicketOnce() throws Throwable {
        var node = input();
        assertTrue(StrictVoxyIngestPlugin.instrument(node));
        var writer = new ClassWriter(0);
        node.accept(new ClassRemapper(writer, new SimpleRemapper(Map.of(
                "me/cortex/voxy/common/world/WorldEngine", Type.getInternalName(Engine.class),
                "me/cortex/voxy/common/world/WorldUpdater", Type.getInternalName(Updater.class),
                "me/cortex/voxy/common/voxelization/VoxelizedSection", Type.getInternalName(Voxels.class)))));
        byte[] bytes = writer.toByteArray();
        Class<?> type = new ClassLoader(getClass().getClassLoader()) {
            Class<?> define() { return defineClass(null, bytes, 0, bytes.length); }
        }.define();
        Object queue = type.getConstructor().newInstance();
        var raw = type.getMethod("rawIngest0", int.class);
        var results = new ArrayList<Boolean>();
        VoxyIngestTracker.resetWorld();
        try {
            for (int key : new int[]{1, 1, 2})
                assertTrue(VoxyIngestTracker.runRawIngest(null, new Object(), key, 0, results::add,
                        () -> (boolean) raw.invoke(queue, key)));
            assertEquals(List.of(false), results);
            assertFalse(VoxyIngestTracker.hasEvictedColumns());
            type.getMethod("processJob").invoke(queue);
            assertEquals(List.of(false, true), results);
            type.getMethod("shutdown").invoke(queue);
            assertEquals(List.of(false, true, false), results);
            assertArrayEquals(new long[]{dev.xantha.vss.common.PositionUtil.packPosition(2,0)},
                    VoxyIngestTracker.evictedColumnsOnceIdle());
        } finally { VoxyIngestTracker.resetWorld(); }
    }
}
