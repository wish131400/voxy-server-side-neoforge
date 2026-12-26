package dev.xantha.vss.compat;

import dev.xantha.vss.common.VSSLogger;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import org.lwjgl.system.MemoryUtil;

/**
 * Puts the see-through faces of a finished Voxy mesh in order of height, the lowest first. Voxy draws the faces of a section in
 * the order of its mesh and lets each write its depth, so the ice of a frozen sea, meshed before the liquids, hid the water
 * under it. Seen from above, as distant terrain is, what lies on top has to come last. Only the order changes.
 * Any mesh worker may call this for a mesh that it has not handed on yet.
 */
final class VoxyTranslucentOrder {
    private static final String FORMAT = "/assets/voxy/shaders/lod/quad_format.glsl";
    /** What the shader has to say about a face for the bits below to be the right ones. */
    private static final String[] KNOWN = {
        "vec3extractPos(uint64_tquad){returnvec3(Eu32(quad,5,21),Eu32(quad,5,16),Eu32(quad,5,11));}",
        "ivec2extractSize(uint64_tquad){returnivec2(Eu32(quad,4,3),Eu32(quad,4,7))+ivec2(1);}",
        "uintextractFace(uint64_tquad){returnEu32(quad,3,0);}",
        "uintextractStateId(uint64_tquad){returnEu32(quad,16,26);}"};
    private static final int SECTION_CELLS = 32, UP = 1;
    private static volatile boolean disabled;

    private record Access(Field geometry, Field offsets, Field address, Field size) { }
    /** Null for a Voxy whose meshes have another form. */
    private static final ClassValue<Access> ACCESS = new ClassValue<>() {
        @Override protected Access computeValue(Class<?> mesh) {
            try {
                var geometry = mesh.getField("geometryBuffer");
                var access = new Access(geometry, mesh.getField("offsets"), geometry.getType().getField("address"), geometry.getType().getField("size"));
                if (access.offsets.getType() == int[].class && access.address.getType() == long.class
                        && access.size.getType() == long.class && knownFormat(mesh)) return access;
                VSSLogger.warn("VSS leaves Voxy's see-through faces in their order, because this Voxy packs them in another way");
            } catch (ReflectiveOperationException | IOException other) {
                VSSLogger.warn("VSS leaves Voxy's see-through faces in their order, because it does not know this Voxy's meshes", other);
            }
            return null;
        }
    };

    private VoxyTranslucentOrder() { }

    private static boolean knownFormat(Class<?> mesh) throws IOException {
        try (var in = mesh.getResourceAsStream(FORMAT)) {
            if (in == null) return false;
            String source = new String(in.readAllBytes(), StandardCharsets.UTF_8).replaceAll("//[^\\r\\n]*", "").replaceAll("\\s+", "");
            for (String part : KNOWN) if (!source.contains(part)) return false;
            return true;
        }
    }

    /** @param mesh a BuiltSection. Its first bucket holds the see-through faces. Null and empty ones are left alone. */
    static void sort(Object mesh) {
        if (disabled || mesh == null) return;
        var access = ACCESS.get(mesh.getClass());
        if (access == null) return;
        try {
            Object geometry = access.geometry.get(mesh);
            var offsets = (int[]) access.offsets.get(mesh);
            if (geometry == null || offsets == null || offsets.length < 2 || offsets[1] - offsets[0] < 2) return;
            if (offsets[0] < 0 || (long) offsets[1] * Long.BYTES > access.size.getLong(geometry)
                    || !sort(access.address.getLong(geometry) + (long) offsets[0] * Long.BYTES, offsets[1] - offsets[0])) {
                disabled = true;
                VSSLogger.warn("VSS leaves Voxy's see-through faces in their order, because it cannot read them");
            }
        } catch (IllegalAccessException closed) { throw new IllegalStateException("Voxy mesh", closed); }
    }

    /** False, with nothing changed, if one of these is no face of a section. */
    private static boolean sort(long address, int count) {
        // Faces of a single kind, such as an open sea, hide nothing of another kind.
        int kind = model(MemoryUtil.memGetLong(address)), i = 1;
        while (i < count && model(MemoryUtil.memGetLong(address + (long) i * Long.BYTES)) == kind) i++;
        if (i == count) return true;
        var faces = new long[count];
        MemoryUtil.memLongBuffer(address, count).get(faces);
        var next = new int[2 * SECTION_CELLS + 1];
        boolean ordered = true;
        int last = 0;
        for (long face : faces) {
            int height = height(face);
            if (height < 0) return false;
            next[height + 1]++;
            ordered &= height >= last;
            last = height;
        }
        if (ordered) return true;
        for (int h = 1; h < next.length; h++) next[h] += next[h - 1];
        for (long face : faces) MemoryUtil.memPutLong(address + (long) next[height(face)]++ * Long.BYTES, face);
        return true;
    }

    private static int model(long face) { return (int) (face >>> 26) & 0xffff; }

    /** Of the highest cell that the face touches, in half cells: its top face comes after its sides. Negative for no face. */
    private static int height(long face) {
        int side = (int) face & 7, y = (int) (face >>> 16) & 31;
        if (side > 5) return -1;
        // Sides to the north and south are as high as they are wide in the second size, those to the west and east in the first.
        if (side > UP) y += (int) (face >>> (side < 4 ? 7 : 3)) & 15;
        return y >= SECTION_CELLS ? -1 : 2 * y + (side == UP ? 1 : 0);
    }
}
