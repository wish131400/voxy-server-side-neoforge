package dev.xantha.vss.networking.server.hints;

import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InvokeDynamicInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Verifies PlayerFlightMovementMixin and FlightRiderMixin weave cleanly into vanilla Entity alongside a
 * higher-priority @Overwrite on Entity#getInBlockState (such as Sable's priority-1100 EntityMixin).
 */
class PlayerFlightMovementMixinTest {
    private static final String TARGET = "net.minecraft.world.entity.Entity";
    @TempDir static Path directory;
    private static ClassNode transformed;

    @BeforeAll
    static void weaveWithHigherPriorityOverwrite() throws Exception {
        Path empty = directory.resolve("classpath.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(empty))) { }
        var harness = new VoxyMixinHarness(empty.toString(), """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin",
                 "compatibilityLevel":"JAVA_21",
                 "mixins":["minecraft.FlightRiderMixin","minecraft.PlayerFlightMovementMixin"],
                 "injectors":{"defaultRequire":1}}
                """);
        harness.addConfiguration("sable.fixture.mixins.json", """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.testmixin",
                 "compatibilityLevel":"JAVA_21",
                 "mixins":["SableEntityOverwriteFixtureMixin"],
                 "injectors":{"defaultRequire":1}}
                """);
        harness.initialize();
        Class.forName("com.llamalad7.mixinextras.MixinExtrasBootstrap").getMethod("init").invoke(null);
        byte[] bytes = harness.apply(TARGET);
        transformed = new ClassNode();
        new ClassReader(bytes).accept(transformed, 0);
    }

    private static MethodNode method(String name, String desc) {
        return transformed.methods.stream()
                .filter(m -> m.name.equals(name) && m.desc.equals(desc))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing method " + name + desc));
    }

    private static Set<String> calledNames(MethodNode method) {
        Set<String> calls = new LinkedHashSet<>();
        for (AbstractInsnNode insn : method.instructions) {
            if (insn instanceof MethodInsnNode call) calls.add(call.name);
            else if (insn instanceof InvokeDynamicInsnNode indy) {
                for (Object arg : indy.bsmArgs) {
                    if (arg instanceof Handle handle) calls.add(handle.getName());
                }
            }
        }
        return calls;
    }

    @Test
    void getInBlockStateKeepsHigherPriorityOverwriteAndBothHeadGuards() {
        MethodNode getInBlockState = method("getInBlockState", "()Lnet/minecraft/world/level/block/state/BlockState;");
        assertNotNull(getInBlockState.visibleAnnotations);
        assertTrue(getInBlockState.visibleAnnotations.stream().anyMatch(a ->
                a.desc.contains("MixinMerged")
                        && a.values != null
                        && a.values.toString().contains("SableEntityOverwriteFixtureMixin")
                        && a.values.contains(1100)),
                "Higher-priority @Overwrite on getInBlockState must remain merged");

        Set<String> calls = calledNames(getInBlockState);
        assertTrue(calls.stream().anyMatch(name -> name.contains("vss$flightFeet")),
                "PlayerFlightMovementMixin HEAD guard missing: " + calls);
        assertTrue(calls.stream().anyMatch(name -> name.contains("vss$feet")),
                "FlightRiderMixin HEAD guard missing: " + calls);
        assertFalse(calls.stream().anyMatch(name -> name.contains("vss$flightBlock")),
                "getInBlockState must not use @At(\"INVOKE\") WrapOperation: " + calls);
    }

    @Test
    void remainingPlayerFlightHooksStillApplyAlongsideHigherPriorityEntityMixin() {
        assertCalls("isInWall", "()Z", List.of("vss$wall", "vss$flightWall"));
        assertCalls("move", "(Lnet/minecraft/world/entity/MoverType;Lnet/minecraft/world/phys/Vec3;)V",
                List.of("vss$flightRay", "vss$flightBlock"));
        assertCalls("getBlockSpeedFactor", "()F", List.of("vss$flightBlock"));
        assertCalls("getBlockStateOnLegacy", "()Lnet/minecraft/world/level/block/state/BlockState;",
                List.of("vss$flightBlock"));
        assertCalls("getBlockStateOn", "()Lnet/minecraft/world/level/block/state/BlockState;",
                List.of("vss$flightBlock"));
        assertCalls("updateFluidOnEyes", "()V", List.of("vss$flightFluid", "sableFixture$occludeFluidOnEyes"));
    }

    private static void assertCalls(String name, String desc, List<String> expected) {
        Set<String> calls = calledNames(method(name, desc));
        for (String token : expected) {
            assertTrue(calls.stream().anyMatch(c -> c.contains(token)),
                    name + desc + " missing hook '" + token + "' in " + calls);
        }
    }
}
