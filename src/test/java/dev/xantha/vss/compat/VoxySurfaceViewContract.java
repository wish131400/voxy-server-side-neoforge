package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.util.Arrays;
import java.util.Map;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.objectweb.asm.tree.*;

/** Execute the transformed view and the real mask loop with a missing sky neighbor. */
public final class VoxySurfaceViewContract {
    public static final class Section {
        public static int RELEASE_HINT_POSSIBLE_REUSE = 1;
        public int lvl, x, y, z;
        final long[] data = new long[32768];
        int releases;
        Section(int x, int y, int z) {
            this.x = x; this.y = y; this.z = z;
            for (int i = 0; i < data.length; i++) data[i] = marker(x, y, z, i);
        }
        public long[] _rawOrNull() { return data; }
        public int release(int hint) { return ++releases; }
    }

    public static final class World {
        int reads;
        final java.util.List<Section> held = new java.util.ArrayList<>();
        public void requestSurfaceMigration(Section origin) { }
        public Section acquire(int level, int x, int y, int z) { throw new AssertionError(); }
        public Section acquireIfExists(int level, int x, int y, int z) {
            reads++;
            if (y == 1) return null;
            var section = new Section(x, y, z);
            held.add(section);
            return section;
        }
    }

    private static long marker(int x, int y, int z, int i) {
        return ((x + 2L) << 40) | ((y + 2L) << 32) | ((z + 2L) << 24) | i;
    }
    public static long airWithLight(int light) { return (long) light << 56; }

    static void verify(ClassNode factory, MethodNode reader) throws Exception {
        var harness = new VoxyMixinHarness(System.getProperty("vss.voxyJar"), """
            {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin",
             "plugin":"dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin","compatibilityLevel":"JAVA_17",
             "client":["voxy.PredictionVoxyNeighborSourceMixin","voxy.PredictionVoxySurfaceNeighborMixin"]}
            """);
        String world = "me/cortex/voxy/common/world/", view = world + "SurfaceWorldView";
        var remap = new SimpleRemapper(Map.of(factory.name, "VssFaceProbe", view, "VssViewProbe",
                world + "WorldSection", Type.getInternalName(Section.class),
                world + "WorldEngine", Type.getInternalName(World.class),
                world + "other/Mapper", Type.getInternalName(VoxySurfaceViewContract.class)));
        var loader = new ClassLoader(VoxySurfaceViewContract.class.getClassLoader()) {
            Class<?> define(ClassWriter out) {
                byte[] data = out.toByteArray();
                return defineClass(null, data, 0, data.length);
            }
        };
        harness.apply(factory.name.replace('/', '.'));
        var transformed = new ClassWriter(0);
        var viewClass = new ClassNode();
        new ClassReader(harness.apply(view.replace('/', '.'))).accept(viewClass, 0);
        // Run only the remapped fixture on the Forge test JVM, which is Java 17.
        viewClass.version = Opcodes.V17;
        viewClass.accept(new ClassRemapper(transformed, remap));
        Class<?> type = loader.define(transformed);
        var writer = new ClassWriter(0);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, "VssFaceProbe", null, "java/lang/Object", null);
        writer.visitField(Opcodes.ACC_PUBLIC, "surfaceView", "LVssViewProbe;", null, null).visitEnd();
        writer.visitField(Opcodes.ACC_PUBLIC, "neighboringFaces", "[J", null, null).visitEnd();
        var init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(1, 1);
        init.visitEnd();
        reader.accept(new MethodRemapper(writer.visitMethod(Opcodes.ACC_PUBLIC, reader.name,
                remap.mapMethodDesc(reader.desc), null, null), remap));
        writer.visitEnd();
        var probe = loader.define(writer);
        Object instance = probe.getConstructor().newInstance();
        var surface = type.getConstructor().newInstance();
        probe.getField("surfaceView").set(instance, surface);
        assertTrue(VoxyFaceData.surfaceReader);
        VoxyPredictionBridge.neighborFactoryReady(instance);
        var read = probe.getMethod(reader.name, Section.class, int.class);
        for (int mask : new int[]{0, 1, 2, 4, 8, 16, 32, 21, 63}) {
            var engine = new World();
            var center = new Section(-4, 0, 7);
            long[] output = new long[6144];
            Arrays.fill(output, -1);
            probe.getField("neighboringFaces").set(instance, output);
            type.getMethod("open", World.class, Section.class).invoke(surface, engine, center);
            try {
                for (int pass = 0; pass < 2; pass++)
                    assertEquals(mask & 8, read.invoke(instance, center, mask));
                assertEquals(Integer.bitCount(mask), engine.reads);
                for (int face = 0; face < 6; face++) for (int i = 0; i < 1024; i++) {
                    int delta = (face & 1) == 0 ? -1 : 1;
                    long expected = (mask & 1 << face) == 0 ? -1 : face == 3 ? airWithLight(15)
                            : marker(-4 + (face < 2 ? delta : 0), face == 2 ? -1 : 0,
                                    7 + (face >= 4 ? delta : 0), VoxyFaceData.index(face ^ 1, i));
                    assertEquals(expected, output[face * 1024 + i]);
                }
            } finally { ((AutoCloseable) surface).close(); }
            assertEquals(0, center.releases);
            for (var neighbor : engine.held) assertEquals(1, neighbor.releases);
        }
    }
}
