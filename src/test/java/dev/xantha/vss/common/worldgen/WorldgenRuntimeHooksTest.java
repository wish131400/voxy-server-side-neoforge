package dev.xantha.vss.common.worldgen;

import java.util.HashMap;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.Shadow;
import static org.junit.jupiter.api.Assertions.*;

class WorldgenRuntimeHooksTest {
    interface Reads {
        int value();
        Object object();
        int calculated();
        int write();
        int annotated();
        int local();
    }

    static class Source implements Reads {
        @Shadow private int field;
        @Shadow private Object ref;
        private int added;
        public int value() { return field; }
        public Object object() { return ref; }
        public int calculated() { return field + 1; }
        public int write() { return ++field; }
        @Deprecated public int annotated() { return field; }
        public int local() { return added; }
    }

    private static boolean added(String name) throws Exception {
        var sources = new HashMap<String, ClassNode>();
        // Model the target before weaving: no interface and no prior method.
        sources.put(Source.class.getName(), new ClassNode());
        var method = Source.class.getDeclaredMethod(name);
        var bytes = new ClassNode();
        try (var stream = Source.class.getResourceAsStream("WorldgenRuntimeHooksTest$Source.class")) {
            new org.objectweb.asm.ClassReader(stream).accept(bytes,
                    org.objectweb.asm.ClassReader.SKIP_DEBUG | org.objectweb.asm.ClassReader.SKIP_FRAMES);
        }
        sources.put("external.Mixin", bytes);
        return WorldgenRuntimeHooks.addedReader(method, "external.Mixin", sources);
    }

    @Test void onlyPlainShadowReadsAreIgnored() throws Exception {
        assertTrue(added("value"));
        assertTrue(added("object"));
        assertFalse(added("calculated"));
        assertFalse(added("write"));
        assertFalse(added("annotated"));
        assertFalse(added("local"));
    }

    @Test void existingMethodAndMissingResourcesStayConservative() throws Exception {
        var method = Source.class.getDeclaredMethod("value");
        assertFalse(WorldgenRuntimeHooks.addedReader(method, Source.class.getName(), new HashMap<>()));
        assertFalse(WorldgenRuntimeHooks.addedReader(method, "unavailable.Mixin", new HashMap<>()));
    }
}
