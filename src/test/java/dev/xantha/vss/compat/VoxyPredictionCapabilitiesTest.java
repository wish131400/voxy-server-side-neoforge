package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin;
import dev.xantha.vss.testutil.VoxyMixinHarness;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.MethodInsnNode;

class VoxyPredictionCapabilitiesTest {
    private VoxyMixinHarness jar() throws Exception {
        return new VoxyMixinHarness(System.getProperty("vss.voxyJar"), "{}");
    }
    @Test void nativeZeroQuadPathUsesChildPreservingFactory() throws Exception {
        var backend = jar();
        String root = "me/cortex/voxy/client/core/rendering/building/";
        String type = root + "BuiltSection", desc = "(JB)L" + type + ";";
        var mesh = backend.getClassNode(type);
        int required = org.objectweb.asm.Opcodes.ACC_PUBLIC | org.objectweb.asm.Opcodes.ACC_STATIC;
        assertTrue(mesh.methods.stream().anyMatch(m -> m.name.equals("emptyWithChildren")
                && m.desc.equals(desc) && (m.access & required) == required));
        var factory = backend.getClassNode(root + "RenderDataFactory");
        boolean delegates = factory.methods.stream().filter(m -> m.name.equals("generateMesh"))
                .flatMap(m -> java.util.stream.StreamSupport.stream(m.instructions.spliterator(), false))
                .anyMatch(i -> i instanceof MethodInsnNode call && call.owner.equals(factory.name)
                        && call.name.equals("generateMeshWithView"));
        for (var method : factory.methods) {
            if (!method.name.equals("generateMesh") && !(delegates && method.name.equals("generateMeshWithView"))) continue;
            for (var insn : method.instructions) if (insn instanceof MethodInsnNode call
                    && call.owner.equals(type) && call.name.equals("emptyWithChildren") && call.desc.equals(desc)) return;
        }
        fail("Verify this backend's native zero-quad handling before enabling the air shortcut");
    }
    @Test void missingRendererIsRejectedAsAWhole() throws Exception {
        var jar = jar();
        assertFalse(VoxyPredictionPlugin.supports(name -> {
            var node = jar.getClassNode(name);
            if (name.endsWith("RenderGenerationService")) node.methods.removeIf(m -> m.name.equals("acquireSection"));
            return node;
        }));
    }
    @Test void missingLiquidMesherHooksRejectsTheOverlayAsAWhole() throws Exception {
        for(String hook:new String[]{"prepareSectionData","packPartialQuadData","generateXFaces"}) {
            var jar=jar();
            assertFalse(VoxyPredictionPlugin.supports(name->{
                var node=jar.getClassNode(name);
                if(name.endsWith("/RenderDataFactory"))node.methods.removeIf(m->m.name.equals(hook));
                return node;
            }),hook);
        }
    }
    @Test void partialNeighborCoverageIsRejected() throws Exception {
        var jar = jar();
        assertFalse(VoxyPredictionPlugin.supports(name -> {
            var node = jar.getClassNode(name);
            if (name.endsWith("RenderDataFactory")) for (var method : node.methods) {
                if (!method.name.equals("acquireNeighborData")) continue;
                for (var instruction : method.instructions) if (instruction instanceof MethodInsnNode call
                        && (call.name.equals("copyFace") || call.owner.endsWith("/WorldEngine")
                            && (call.name.equals("acquire") || call.name.equals("acquireIfExists")))) {
                    call.name = "unsupportedNeighbor";
                    break;
                }
            }
            return node;
        }));
    }
    @Test void incompleteSurfaceReaderMustNotActivatePrediction() throws Exception {
        var backend = jar();
        assertFalse(VoxyPredictionPlugin.supports(name -> {
            var node = backend.getClassNode(name);
            if (name.endsWith("/RenderDataFactory")) {
                for (var m : node.methods) if (m.name.equals("acquireNeighborData"))
                    for (var ins : m.instructions) if (ins instanceof MethodInsnNode call
                            && call.owner.endsWith("/WorldEngine")) call.name = "missing";
            }
            if (name.endsWith("/SurfaceWorldView")) node.methods.removeIf(m -> m.name.equals("sectionAt"));
            return node;
        }));
    }

    @Test void missingWorldEventForwardingDoesNotLeaveAPartialOverlay() throws Exception {
        var jar = jar();
        assertFalse(VoxyPredictionPlugin.supports(name -> {
            var node = jar.getClassNode(name);
            if (name.endsWith("AsyncNodeManager")) node.methods.removeIf(m -> m.name.equals("worldEvent"));
            return node;
        }));
    }
    @Test void missingWaitLifecycleOrNodeUploadHooksRejectsTheOverlayAsAWhole() throws Exception {
        for(String required:new String[]{"writeNode","processChildChange","_recurseRemoveNode","submitRequestBatch"}) {
            var jar=jar();
            assertFalse(VoxyPredictionPlugin.supports(name->{
                var node=jar.getClassNode(name);
                if(name.endsWith(required.equals("submitRequestBatch")?"/AsyncNodeManager":"/NodeManager"))
                    node.methods.removeIf(m->m.name.equals(required));
                return node;
            }),required);
        }
    }
}
