package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

import java.util.HashMap;
import java.util.Map;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Type;

/**
 * Class layouts of the released C2ME DFC module, reduced to what the climate adapter reads: the type names, their
 * parents and the owner of getFallback. C2meDensityMemoCompatTest covers a real jar when one is passed in.
 */
class PredictionCompiledClimateTest {
    private static final String PACKAGE = "com.ishland.c2me.opts.dfc.common.gen.jvm.";
    private static final String COMPILED = "CompiledDensityFunction", SUB = "SubCompiledDensityFunction",
            ABSTRACT = "AbstractCompiledDensityFunction";

    static { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    /** The base of every generated type; the adapter must read the graph through the DFC class that declares it. */
    public abstract static class Evaluator implements DensityFunction.SimpleFunction {
        public final DensityFunction graph;
        protected Evaluator(DensityFunction graph) { this.graph = graph; }
        @Override public double compute(FunctionContext point) { return point.blockX() * 31.0 + point.blockZ(); }
        @Override public double minValue() { return -1.0e9; }
        @Override public double maxValue() { return 1.0e9; }
        @Override public net.minecraft.util.KeyDispatchDataCodec<? extends DensityFunction> codec() {
            throw new UnsupportedOperationException();
        }
    }

    private static final class Loader extends ClassLoader {
        private final Map<String, byte[]> types = new HashMap<>();
        Loader() { super(PredictionCompiledClimateTest.class.getClassLoader()); }

        Loader type(String name, String parent, boolean ownsFallback) {
            String base = Type.getInternalName(Evaluator.class);
            String owner = parent == null ? base : (PACKAGE + parent).replace('.', '/');
            var writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
            writer.visit(V21, ACC_PUBLIC, (PACKAGE + name).replace('.', '/'), null, owner, null);
            String graph = Type.getDescriptor(DensityFunction.class);
            var constructor = writer.visitMethod(ACC_PUBLIC, "<init>", "(" + graph + ")V", null, null);
            constructor.visitCode();
            constructor.visitVarInsn(ALOAD, 0);
            constructor.visitVarInsn(ALOAD, 1);
            constructor.visitMethodInsn(INVOKESPECIAL, owner, "<init>", "(" + graph + ")V", false);
            constructor.visitInsn(RETURN);
            constructor.visitMaxs(0, 0);
            constructor.visitEnd();
            if (ownsFallback) {
                var getter = writer.visitMethod(ACC_PUBLIC, "getFallback", "()" + graph, null, null);
                getter.visitCode();
                getter.visitVarInsn(ALOAD, 0);
                getter.visitFieldInsn(GETFIELD, base, "graph", graph);
                getter.visitInsn(ARETURN);
                getter.visitMaxs(0, 0);
                getter.visitEnd();
            }
            writer.visitEnd();
            types.put(PACKAGE + name, writer.toByteArray());
            return this;
        }

        @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
            byte[] bytes = types.get(name);
            if (bytes == null) throw new ClassNotFoundException(name);
            return defineClass(name, bytes, 0, bytes.length);
        }

        DensityFunction create(String name, DensityFunction graph) throws Exception {
            return (DensityFunction) loadClass(PACKAGE + name).getConstructor(DensityFunction.class).newInstance(graph);
        }
    }

    private static final DensityFunction FLAT = DensityFunctions.constant(7);
    private static final DensityFunction SLOPED = DensityFunctions.yClampedGradient(-64, 320, -1, 1);

    private static void assertColumnReuse(DensityFunction source) {
        var climate = new PredictionCompiledClimate();
        var wrapped = climate.wrap(source, source);
        assertNotSame(source, wrapped, "a flat graph lets the whole column share one answer");
        for (int y = -64; y < 320; y += 4) for (int x = 0; x < 16; x += 4) for (int z = 0; z < 16; z += 4) {
            var point = new DensityFunction.SinglePointContext(x, y, z);
            assertEquals(source.compute(point), wrapped.compute(point));
        }
        assertEquals(16L, climate.snapshot().get("misses"));
        assertEquals(16L * 95, climate.snapshot().get("hits"));
    }

    private static void assertUnchanged(DensityFunction source) {
        assertSame(source, new PredictionCompiledClimate().wrap(source, source));
    }

    @Test void bothTypesMayInheritTheirFallbackFromOneAbstractParent() throws Exception {
        var types = new Loader().type(ABSTRACT, null, true).type(COMPILED, ABSTRACT, false).type(SUB, ABSTRACT, false);
        for (String name : new String[]{COMPILED, SUB}) {
            assertColumnReuse(types.create(name, FLAT));
            assertUnchanged(types.create(name, SLOPED));
            assertUnchanged(types.create(name, null));
        }
    }

    @Test void theCompiledTypeMayExtendTheSubType() throws Exception {
        var types = new Loader().type(SUB, null, true).type(COMPILED, SUB, false);
        for (String name : new String[]{COMPILED, SUB}) {
            assertColumnReuse(types.create(name, FLAT));
            assertUnchanged(types.create(name, SLOPED));
        }
    }

    @Test void otherTypesAndParentsAreNotRead() throws Exception {
        assertUnchanged(new Loader().type("GeneratedCache", null, true).create("GeneratedCache", FLAT));
        assertUnchanged(new Loader().type(ABSTRACT, null, true).type("GeneratedCache", ABSTRACT, false).create("GeneratedCache", FLAT));
        assertUnchanged(new Loader().type("OtherParent", null, true).type(COMPILED, "OtherParent", false).create(COMPILED, FLAT));
    }
}
