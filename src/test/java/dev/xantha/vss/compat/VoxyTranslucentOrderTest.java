package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.lwjgl.system.MemoryUtil;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;

/** The meshes are the ones of the Voxy jar under test, in native memory. */
class VoxyTranslucentOrderTest {
    private static final int DOWN = 0, UP = 1, NORTH = 2, WEST = 4;
    private static final int WATER = 7, ICE = 8, GLASS = 9;

    /** Voxy itself, but for the class that wants a running game. */
    private static final class Voxy extends URLClassLoader {
        private static final String COMMON = "me.cortex.voxy.commonImpl.VoxyCommon", FORMAT = "assets/voxy/shaders/lod/quad_format.glsl";
        private final String from, to;

        /** The quad format reads as if its author had written the second text for the first. */
        Voxy(String from, String to) throws Exception {
            super(new URL[]{Path.of(System.getProperty("vss.voxyJar")).toUri().toURL()}, VoxyTranslucentOrderTest.class.getClassLoader());
            this.from = from;
            this.to = to;
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!name.equals(COMMON)) try (var in = super.getResourceAsStream(name.replace('.', '/') + ".class")) {
                if (in == null) throw new ClassNotFoundException(name);
                byte[] code = in.readAllBytes();
                // Some Voxy builds target Java 25. Their meshes use nothing newer, so this JVM can run them under its own version.
                var version = ByteBuffer.wrap(code);
                version.putShort(6, (short) Math.min(version.getShort(6), Runtime.version().feature() + 44));
                return defineClass(name, code, 0, code.length);
            } catch (java.io.IOException failure) { throw new ClassNotFoundException(name, failure); }
            var writer = new ClassWriter(0);
            writer.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, COMMON.replace('.', '/'), null, "java/lang/Object", null);
            for (String arguments : new String[]{"(Ljava/lang/String;)Z", "(Ljava/lang/String;Z)Z"}) {
                var method = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "isVerificationFlagOn", arguments, null, null);
                method.visitCode();
                method.visitInsn(Opcodes.ICONST_0);
                method.visitInsn(Opcodes.IRETURN);
                method.visitMaxs(1, 2);
                method.visitEnd();
            }
            writer.visitEnd();
            byte[] code = writer.toByteArray();
            return defineClass(name, code, 0, code.length);
        }

        @Override public InputStream getResourceAsStream(String name) {
            var in = super.getResourceAsStream(name);
            if (!name.equals(FORMAT)) return in;
            try (in) {
                String source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(source.contains(from));
                return new ByteArrayInputStream(source.replace(from, to).getBytes(StandardCharsets.UTF_8));
            } catch (java.io.IOException failure) { throw new AssertionError(failure); }
        }

        Object mesh(int[] offsets, long... faces) throws Exception {
            var memory = loadClass("me.cortex.voxy.common.util.MemoryBuffer");
            Object buffer = memory.getConstructor(long.class).newInstance((long) faces.length * Long.BYTES);
            MemoryUtil.memLongBuffer(memory.getField("address").getLong(buffer), faces.length).put(faces);
            return loadClass("me.cortex.voxy.client.core.rendering.building.BuiltSection")
                    .getConstructor(long.class, byte.class, int.class, memory, int[].class, memory).newInstance(1L, (byte) 0, 0, buffer, offsets, null);
        }
    }

    private static long[] faces(Object mesh) throws Exception {
        Object buffer = mesh.getClass().getField("geometryBuffer").get(mesh);
        var faces = new long[(int) (buffer.getClass().getField("size").getLong(buffer) / Long.BYTES)];
        MemoryUtil.memLongBuffer(buffer.getClass().getField("address").getLong(buffer), faces.length).get(faces);
        return faces;
    }

    /** The first size runs along x, but up a face to the west; the second along z, but up a face to the north. */
    private static long face(int side, int x, int y, int z, int first, int second, int model) {
        return side | first - 1 << 3 | second - 1 << 7 | z << 11 | y << 16 | (long) x << 21 | (long) model << 26 | 0x55L << 55;
    }

    private static int[] offsets(int seeThrough, int all) {
        var offsets = new int[8];
        Arrays.fill(offsets, 1, 8, seeThrough);
        offsets[7] = all;
        return offsets;
    }

    @Test void whatLiesHigherIsDrawnLater() throws Exception {
        try (var voxy = new Voxy("", "")) {
            long ice = face(UP, 0, 30, 0, 16, 16, ICE), iceSide = face(NORTH, 0, 30, 0, 16, 1, ICE), iceBelow = face(DOWN, 0, 30, 0, 16, 16, ICE);
            long nextIce = face(UP, 16, 30, 0, 16, 16, ICE);
            long water = face(UP, 0, 29, 0, 16, 16, WATER), waterSide = face(WEST, 0, 14, 0, 16, 16, WATER);
            long sunken = face(UP, 3, 20, 3, 1, 1, GLASS), post = face(NORTH, 5, 16, 5, 1, 16, GLASS), roof = face(UP, 5, 31, 5, 1, 1, GLASS);
            long high = face(UP, 1, 31, 1, 1, 1, ICE), low = face(UP, 1, 2, 1, 1, 1, WATER);
            var mesh = voxy.mesh(offsets(9, 11), roof, ice, iceSide, post, iceBelow, water, nextIce, waterSide, sunken, high, low);
            VoxyTranslucentOrder.sort(mesh);
            // The other buckets keep their order.
            assertArrayEquals(new long[]{sunken, waterSide, water, iceSide, iceBelow, ice, nextIce, post, roof, high, low}, faces(mesh));
        }
    }

    @Test void meshesWithoutASecondKindAreLeftAlone() throws Exception {
        try (var voxy = new Voxy("", "")) {
            long[] sea = {face(UP, 0, 29, 0, 16, 16, WATER), face(WEST, 0, 4, 0, 1, 1, WATER), face(UP, 0, 3, 0, 1, 1, ICE)};
            var mesh = voxy.mesh(offsets(2, 3), sea);
            VoxyTranslucentOrder.sort(mesh);
            assertArrayEquals(sea, faces(mesh));
            VoxyTranslucentOrder.sort(null);
            VoxyTranslucentOrder.sort(voxy.loadClass("me.cortex.voxy.client.core.rendering.building.BuiltSection").getMethod("empty", long.class).invoke(null, 1L));
        }
    }

    @Test void facesOfAnotherFormatKeepTheirOrder() throws Exception {
        try (var voxy = new Voxy("Eu32(quad, 5, 16)", "Eu32(quad, 6, 16)")) {
            long[] sea = {face(UP, 0, 30, 0, 16, 16, ICE), face(UP, 0, 29, 0, 16, 16, WATER)};
            var mesh = voxy.mesh(offsets(2, 2), sea);
            VoxyTranslucentOrder.sort(mesh);
            assertArrayEquals(sea, faces(mesh));
        }
    }

    @Test void everyMeshFromTheBridgeIsPutInOrder() throws Exception {
        var bridge = new ClassNode();
        try (var in = VoxyPredictionBridge.class.getResourceAsStream("VoxyPredictionBridge.class")) { new ClassReader(in).accept(bridge, 0); }
        int meshed = 0, sorted = 0;
        for (var method : bridge.methods) if (method.name.equals("generateMesh")) for (var insn : method.instructions)
            if (insn instanceof MethodInsnNode call) {
                if (call.name.equals("invoke") && call.owner.endsWith("/VoxyPredictionBridge")) { meshed++; assertEquals(0, sorted); }
                if (call.name.equals("sort") && call.owner.endsWith("/VoxyTranslucentOrder")) sorted++;
            }
        assertTrue(meshed > 0);
        assertEquals(1, sorted);
    }
}
