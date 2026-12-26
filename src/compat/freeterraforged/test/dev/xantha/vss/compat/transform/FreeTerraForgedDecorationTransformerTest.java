package dev.xantha.vss.compat.transform;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

class FreeTerraForgedDecorationTransformerTest {
    @Test
    @EnabledIfSystemProperty(named="vss.freeTerraForgedJar", matches=".+")
    void releasedPlacementKeepsAlgorithmsAndGetsOnlyReadOnlyContextBridges() throws Exception {
        int classes = 0, changes = 0, riverReads = 0;
        var bridges = new java.util.TreeMap<String, String>();
        boolean reTerraForged;
        try (var jar = new JarFile(Path.of(System.getProperty("vss.freeTerraForgedJar")).toFile())) {
            reTerraForged = jar.getEntry("raccoonman/reterraforged/world/worldgen/feature/chance/ElevationChanceModifier.class") != null;
            for (var entry : jar.stream().filter(e -> e.getName().endsWith(".class")).toList()) {
                var node = new ClassNode();
                try (var in = jar.getInputStream(entry)) { new ClassReader(in).accept(node, 0); }
                int replaced = FreeTerraForgedDecorationTransformer.instrument(node);
                if (replaced == 0) continue;
                classes++; changes += replaced;
                var river = node.methods.stream().filter(m -> node.name.endsWith("/feature/template/TemplateFeature")
                        && m.name.equals("standsInRiver") && m.desc.equals("(Lnet/minecraft/world/level/WorldGenLevel;Lnet/minecraft/core/BlockPos;[J)Z"))
                        .findFirst();
                if (river.isPresent()) {
                    riverReads++;
                    assertEquals(1, java.util.stream.StreamSupport.stream(river.get().instructions.spliterator(), false)
                            .filter(i -> i instanceof MethodInsnNode c && c.owner.endsWith("/FreeTerraForgedDecorationContext")
                                    && c.name.equals("positionState")).count());
                }
                assertEquals(river.isPresent() ? 2 : 1, replaced, node.name);
                assertEquals(0, FreeTerraForgedDecorationTransformer.instrument(node), "adaptation is idempotent");
                for (var method : node.methods) {
                    var bridge = java.util.stream.StreamSupport.stream(method.instructions.spliterator(), false)
                            .filter(i -> i instanceof MethodInsnNode c && c.owner.endsWith("/FreeTerraForgedDecorationContext"))
                            .map(i -> ((MethodInsnNode) i).name).findFirst();
                    bridge.ifPresent(name -> bridges.put(node.name.substring(node.name.lastIndexOf('/') + 1), name));
                    if (bridge.isPresent()) new Analyzer<>(new BasicVerifier()).analyze(node.name, method);
                }
            }
        }
        assertTrue(classes >= 1, "released template/poisson classes must expose the verified context contract");
        assertEquals(classes + riverReads, changes);
        if (reTerraForged) {
            // A chance asks about its own place, which a template's origin is not.
            assertEquals("positionState", bridges.get("BiomeEdgeChanceModifier"));
            assertEquals("positionState", bridges.get("ElevationChanceModifier"));
        }
    }

    @Test void unknownClassesAndLookalikeCallsAreUntouched() {
        var node = new ClassNode();node.name = "example/mod/world/worldgen/feature/RiverGasketFeature";
        assertEquals(0, FreeTerraForgedDecorationTransformer.instrument(node));
        node.name = "etcodehome/freeterraforged/world/worldgen/feature/RiverGasketFeature";
        var method = new MethodNode(1,"place","(Ljava/lang/Object;)Z",null,null);
        node.methods.add(method);
        assertEquals(0, FreeTerraForgedDecorationTransformer.instrument(node));
    }

    @Test void onlyAHookThatAsksForTheServerWorldIsReportedWhenItsLookupIsUnknown() {
        var asks = new MethodNode(1, "hook", "(Lnet/minecraft/world/level/WorldGenLevel;)V", null, null);
        asks.instructions.add(new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEINTERFACE, "net/minecraft/world/level/WorldGenLevel",
                "getLevel", "()Lnet/minecraft/server/level/ServerLevel;", true));
        var other = new MethodNode(1, "hook", "(Lnet/minecraft/world/level/WorldGenLevel;)V", null, null);
        other.instructions.add(new MethodInsnNode(org.objectweb.asm.Opcodes.INVOKEINTERFACE, "net/minecraft/world/level/WorldGenLevel",
                "getSeed", "()J", true));
        assertEquals(0, FreeTerraForgedDecorationTransformer.instrumentHooks(java.util.List.of(asks, other)));
        assertTrue(FreeTerraForgedDecorationTransformer.askServerWorld(java.util.List.of(other, asks)));
        assertFalse(FreeTerraForgedDecorationTransformer.askServerWorld(java.util.List.of(other)));
    }
}
