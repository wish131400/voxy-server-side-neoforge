package dev.xantha.vss.client.prediction;

import com.google.gson.JsonParser;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.Lifecycle;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.Registry;
import net.minecraft.data.worldgen.BootstrapContext;
import net.minecraft.resources.ResourceKey;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;

/**
 * Run in a fresh test JVM per RTF jar: main <rtf.jar> <preset.json> <native library>.
 * The host generates both tiles. Only the prediction instance is registered with VSS.
 */
public final class FreeTerraForgedFilterEquivalenceTest {
    private static final String ROOT = "raccoonman.reterraforged.";
    private static final String WG = ROOT + "world.worldgen.";
    private static final String FILTERS = WG + "WorldFilters";
    private static final String GENERATOR = WG + "densityfunction.tile.generation.TileGenerator";
    // Seed 42, tile factor 3. Sixteen coordinates each from coast, mountain, plains and river samples.
    private static final int[] COORDINATES = {
            -20, -302, -280, -294, -225, -68, 20, 356, -425, 502, -226, -65, 402, 272, 127, 186,
            177, 0, -238, -241, 402, 493, -362, 150, 364, 261, 20, -13, 192, 2, -344, -209,
            122, 300, -499, -224, -200, 32, -506, -236, -11, -111, 51, 111, 203, 166, 417, 491,
            -488, -495, 79, 63, -157, -244, -466, -490, 157, 491, -230, -41, -131, -259, 123, 167,
            -254, -46, -300, -135, 161, 26, -206, -355, -445, -256, 409, 200, 505, 323, -305, -440,
            -432, 369, -190, 127, -376, -226, 158, 145, 194, 30, 506, 412, 416, 197, 364, 383,
            388, 165, 161, 391, -175, -349, 54, 307, -223, -261, 190, 159, 139, 61, -200, 137,
            450, 104, -459, 377, 178, 360, -484, 339, -69, -111, 45, 347, 167, 183, 400, 369,
    };

    private static final StringBuilder trace = new StringBuilder();
    private static Boundary[] boundary;
    private static boolean prediction;
    private record Boundary(int height, int sediment, int heightErosion, int gradient, Object terrain) {}

    public static boolean handled(boolean result) {
        if (result) trace.append('N');
        return result;
    }

    public static void stage(String name) {
        trace.append(name);
    }

    public static void finishing(Object tile) throws Exception {
        stage("F");
        Object[] cells = cells(tile);
        Class<?> type = cells.getClass().getComponentType();
        Field height = type.getField("height"), sediment = type.getField("sediment");
        Field erosion = type.getField("heightErosion"), gradient = type.getField("gradient"), terrain = type.getField("terrain");
        if (!prediction) boundary = new Boundary[cells.length];
        for (int i = 0; i < cells.length; i++) {
            Object c = cells[i];
            Boundary b = new Boundary(bits(height, c), bits(sediment, c), bits(erosion, c), bits(gradient, c), terrain.get(c));
            if (!prediction) boundary[i] = b;
            else if (!b.equals(boundary[i])) throw new AssertionError("Before finishTerrain at cell " + i + ": " + boundary[i] + " vs " + b);
        }
    }

    // Observe successful cancellation, Java stages and the actual callback, without replacing the host algorithms.
    private static byte[] observe(byte[] bytes) {
        ClassNode node = new ClassNode();
        new ClassReader(bytes).accept(node, 0);
        String observer = FreeTerraForgedFilterEquivalenceTest.class.getName().replace('.', '/');
        for (MethodNode method : node.methods) {
            String label = switch (method.name) {
                case "applyOptionalFilters" -> "O";
                case "applyRequiredFilters" -> "R";
                case "applyCorrections" -> "C";
                default -> null;
            };
            if (label != null) {
                method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, observer, "stage", "(Ljava/lang/String;)V"));
                method.instructions.insert(new LdcInsnNode(label));
            }
            if (method.name.equals("finishTerrain")) {
                method.instructions.insert(new MethodInsnNode(Opcodes.INVOKESTATIC, observer, "finishing", "(Ljava/lang/Object;)V"));
                method.instructions.insert(new VarInsnNode(Opcodes.ALOAD, 1));
            }
            boolean hooked = false;
            for (var insn : method.instructions.toArray()) {
                if (!(insn instanceof MethodInsnNode call)) continue;
                if (call.owner.equals(node.name) && call.name.contains("vss$native")) hooked = true;
                if (call.owner.endsWith("/FreeTerraForgedNativeFilters") && call.name.equals("apply"))
                    method.instructions.insert(call, new MethodInsnNode(Opcodes.INVOKESTATIC, observer, "handled", "(Z)Z"));
            }
            // The overload with a TileCost is where the hooked ones go on; only RTF's cost samples enter there. Each tile's stages prove it.
            if (node.name.endsWith("/WorldFilters") && (method.name.equals("apply") || method.name.equals("reapplyRequiredFilters"))
                    && !method.desc.contains("/TileCost;") && !hooked) throw new AssertionError("No prediction injector in " + method.name + method.desc);
        }
        ClassWriter out = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        node.accept(out);
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        var jar = Path.of(args[0]);
        var harness = new VoxyMixinHarness(jar.toString(), """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin.client",
                 "compatibilityLevel":"JAVA_21","client":["FreeTerraForgedPredictionFiltersMixin"]}
                """);
        var filters = observe(harness.apply(FILTERS));
        byte[] generator;
        try (var stream = harness.getResourceAsStream(GENERATOR.replace('.', '/') + ".class")) {
            generator = observe(stream.readAllBytes());
        }
        FreeTerraForgedCompatTest.bootstrap();
        RustWorldgenBackend.load(Path.of(args[2]));
        try (var loader = new URLClassLoader(new URL[]{jar.toUri().toURL()}, FreeTerraForgedFilterEquivalenceTest.class.getClassLoader()) {
            @Override protected Class<?> findClass(String name) throws ClassNotFoundException {
                if (name.equals(FILTERS)) return defineClass(name, filters, 0, filters.length);
                if (name.equals(GENERATOR)) return defineClass(name, generator, 0, generator.length);
                return super.findClass(name);
            }
        }) {
            Object context = context(loader, Path.of(args[1]));
            try {
                compare(loader, context);
            } finally {
                context.getClass().getMethod("close").invoke(context);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Object context(ClassLoader loader, Path path) throws Exception {
        Class<?> type = loader.loadClass(ROOT + "data.worldgen.preset.settings.Preset");
        var codec = (Codec<?>) type.getField("DIRECT_CODEC").get(null);
        Object preset = codec.parse(JsonOps.INSTANCE, JsonParser.parseString(Files.readString(path))).getOrThrow();
        var key = (ResourceKey<Registry<Object>>) loader.loadClass(ROOT + "registries.RTFRegistries").getField("NOISE").get(null);
        var registry = new MappedRegistry<>(key, Lifecycle.stable());
        var lookup = registry.createRegistrationLookup();
        loader.loadClass(ROOT + "data.worldgen.preset.PresetNoiseData").getMethod("bootstrap", type, BootstrapContext.class)
                .invoke(null, preset, new BootstrapContext<Object>() {
                    public Holder.Reference<Object> register(ResourceKey<Object> name, Object value, Lifecycle lifecycle) {
                        return registry.register(name, value, RegistrationInfo.BUILT_IN);
                    }
                    public <T> HolderGetter<T> lookup(ResourceKey<? extends Registry<? extends T>> name) {
                        if (!key.equals(name)) throw new IllegalArgumentException(name.toString());
                        return (HolderGetter<T>) lookup;
                    }
                });
        registry.freeze();
        return loader.loadClass(WG + "GeneratorContext").getMethod("makeCached", type, HolderGetter.class,
                int.class, int.class, int.class, boolean.class).invoke(null, preset, registry.asLookup(), 42, 3, 6, false);
    }

    private static void compare(ClassLoader loader, Object context) throws Exception {
        Object generator = context.getClass().getField("generator").get(context);
        var generate = generator.getClass().getMethod("generate", int.class, int.class);
        generator.getClass().getMethod("setExecutor", Executor.class).invoke(generator, (Executor) Runnable::run);
        var slot = generator.getClass().getDeclaredField("filters");
        slot.setAccessible(true);
        Object registered = slot.get(generator);
        Object reference = slot.getType().getConstructor(context.getClass()).newInstance(context);
        FreeTerraForgedNativeFilters.register(context);
        boolean round6 = Arrays.stream(slot.getType().getMethods()).anyMatch(m -> m.getName().equals("apply") && m.getParameterCount() == 3);
        Field[] fields = Arrays.stream(loader.loadClass(WG + "cell.Cell").getFields())
                .filter(f -> !Modifier.isStatic(f.getModifiers())).toArray(Field[]::new);
        long count = 0;
        try {
            for (int i = 0; i < COORDINATES.length; i += 2) {
                int x = COORDINATES[i], z = COORDINATES[i + 1];
                slot.set(generator, reference);
                prediction = false;
                var javaTile = ((CompletableFuture<?>) generate.invoke(generator, x, z)).join();
                expect(round6 ? "OFRC" : "ORC");
                slot.set(generator, registered);
                prediction = true;
                var nativeTile = ((CompletableFuture<?>) generate.invoke(generator, x, z)).join();
                expect(round6 ? "FN" : "N");
                count += same(fields, javaTile, nativeTile, x, z);
                if (round6 && i < 4) {
                    // Reuse two of the pairs to check the null forwarder and overlay entry once each.
                    var tile = javaTile.getClass();
                    if (i == 0) {
                        var apply = slot.getType().getMethod("apply", tile, boolean.class);
                        apply.invoke(reference, javaTile, true);
                        expect("ORC");
                        apply.invoke(registered, nativeTile, true);
                    } else {
                        var reapply = slot.getType().getMethod("reapplyRequiredFilters", tile);
                        reapply.invoke(reference, javaTile);
                        expect("R");
                        reapply.invoke(registered, nativeTile);
                    }
                    expect("N");
                    same(fields, javaTile, nativeTile, x, z);
                }
                javaTile.getClass().getMethod("close").invoke(javaTile);
                nativeTile.getClass().getMethod("close").invoke(nativeTile);
            }
        } finally {
            slot.set(generator, registered);
            reference.getClass().getMethod("close").invoke(reference);
        }
        System.out.println("FILTER_EQ_PASS tiles=" + COORDINATES.length / 2 + " cells=" + count + " fields=" + fields.length
                + " differences=0 nativePerTile=1 javaStagesOnPrediction=0 finishPerTile=" + (round6 ? 1 : 0)
                + (round6 ? " forwarder=1 reapply=1" : ""));
    }

    private static void expect(String expected) {
        if (!expected.contentEquals(trace)) throw new AssertionError("Expected " + expected + ", observed " + trace);
        trace.setLength(0);
    }

    private static int bits(Field f, Object cell) throws IllegalAccessException {
        return Float.floatToRawIntBits(f.getFloat(cell));
    }

    private static Object[] cells(Object tile) throws Exception {
        return (Object[]) tile.getClass().getMethod("getBacking").invoke(tile);
    }

    private static int same(Field[] fields, Object expected, Object actual, int x, int z) throws Exception {
        Object[] a = cells(expected), b = cells(actual);
        if (a.length != b.length || a.length == 0) throw new AssertionError("Tile dimensions");
        for (Field f : fields) for (int i = 0; i < a.length; i++) {
            boolean equal = f.getType() == float.class ? bits(f, a[i]) == bits(f, b[i])
                    : f.getType().isPrimitive() ? f.get(a[i]).equals(f.get(b[i])) : f.get(a[i]) == f.get(b[i]);
            if (!equal) throw new AssertionError(x + "," + z + " cell " + i + " " + f.getName() + ": "
                    + f.get(a[i]) + " vs " + f.get(b[i]));
        }
        return a.length;
    }
}
