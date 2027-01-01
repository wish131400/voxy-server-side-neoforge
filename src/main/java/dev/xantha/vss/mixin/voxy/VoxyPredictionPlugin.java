package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.thebeyond.BeyondHandlerPatch;
import dev.xantha.vss.compat.transform.C2meSplineTransformer;
import dev.xantha.vss.compat.transform.ReTerraForgedFeatureHooks;
import dev.xantha.vss.compat.VoxyFaceData.Reader;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import org.spongepowered.asm.service.MixinService;

/** Selects the render overlay as one unit before any of its target classes are loaded. */
public final class VoxyPredictionPlugin implements IMixinConfigPlugin {
    private Reader overlay;
    private static final String VIEW = "me/cortex/voxy/common/world/SurfaceWorldView";
    private static final String COPY_FACE = "(I[JIJ)Z";
    private Boolean capacity;
    private static final String ROOT = "me/cortex/voxy/";
    private static final String SECTION = "L" + ROOT + "common/world/WorldSection;";

    @FunctionalInterface public interface Classes { ClassNode get(String name) throws Exception; }

    public static boolean supports(Classes classes) throws Exception {
        return detect(classes) != Reader.UNSUPPORTED;
    }

    private static Reader detect(Classes classes) throws Exception {
        ClassNode sections = classes.get(ROOT + "common/world/WorldSection");
        boolean data = method(sections, "_unsafeGetRawDataArray", "()[J")
                || method(sections, "_rawOrNull", "()[J") && method(sections, "getUniformValue", "()J")
                && method(sections, "materialize", "()[J");
        if (!data || !method(sections, "_createRawUntrackedUnsafeSection", "(IIII)" + SECTION)) return Reader.UNSUPPORTED;
        ClassNode render = classes.get(ROOT + "client/core/VoxyRenderSystem");
        if (!method(render, "setRenderDistance", "(F)V") && !method(render, "setRenderDistance", "(I)V")) return Reader.UNSUPPORTED;
        ClassNode mesh = classes.get(ROOT + "client/core/rendering/building/RenderGenerationService");
        if (!method(mesh, "acquireSection", "(J)" + SECTION)
                || !method(mesh, "setResultConsumer", "(Ljava/util/function/Consumer;)V")
                || !calls(mesh, "processJob", ROOT + "client/core/rendering/building/RenderDataFactory",
                        "generateMesh", "(" + SECTION + ")L" + ROOT + "client/core/rendering/building/BuiltSection;")) return Reader.UNSUPPORTED;
        ClassNode factory = classes.get(ROOT + "client/core/rendering/building/RenderDataFactory");
        // Liquid remainders must enter before merging; never enable a partial mesher hook.
        if(!method(factory,"prepareSectionData","([J)I") || !method(factory,"packPartialQuadData","(IJJ)J")
                || !method(factory,"generateXFaces","()V"))return Reader.UNSUPPORTED;
        Reader reader = neighborReader(factory, classes);
        if (reader == Reader.UNSUPPORTED) return Reader.UNSUPPORTED;
        ClassNode nodes = classes.get(ROOT + "client/core/rendering/hierachical/NodeManager");
        return method(nodes, "processRequest", "(J)V") && method(nodes, "makeLeafChildRequest", "(I)V")
                && method(classes.get(ROOT + "client/core/gl/shader/ShaderLoader"), "parse", "(Ljava/lang/String;)Ljava/lang/String;")
                && method(nodes, "invalidateNode", "(I)V")
                && method(nodes, "writeNode", "(IJ)V") && method(nodes, "processChildChange", "(JB)V")
                && method(nodes, "_recurseRemoveNode", "(JZ)V")
                && method(classes.get(ROOT + "client/core/rendering/hierachical/AsyncNodeManager"),
                        "submitRequestBatch", "(L" + ROOT + "common/util/MemoryBuffer;)V")
                && calls(classes.get(ROOT + "client/core/rendering/hierachical/AsyncNodeManager"),
                        "worldEvent", ROOT + "client/core/rendering/SectionUpdateRouter", "forwardEvent", "(" + SECTION + "I)V")
                ? reader : Reader.UNSUPPORTED;
    }
    private static Reader neighborReader(ClassNode factory, Classes classes) throws Exception {
        String faceArgs = "(" + SECTION + "I)";
        var readers = factory.methods.stream().filter(m -> m.name.equals("acquireNeighborData")).toList();
        if (readers.size() != 1) return Reader.UNSUPPORTED;
        MethodNode read = readers.get(0);
        if (!read.desc.equals(faceArgs + "V") && !read.desc.equals(faceArgs + "I")) return Reader.UNSUPPORTED;
        int acquire = 0, exists = 0, copies = 0;
        for (var i : read.instructions) if (i instanceof MethodInsnNode call) {
            if (call.owner.equals(ROOT + "common/world/WorldEngine") && call.desc.equals("(IIII)" + SECTION)) {
                if (call.name.equals("acquire")) acquire++;
                if (call.name.equals("acquireIfExists")) exists++;
            }
            if (call.owner.equals(VIEW) && call.name.equals("copyFace") && call.desc.equals(COPY_FACE)) copies++;
        }
        if (copies == 0) return (acquire == 6 && exists == 0 || exists == 6 && acquire == 0)
                ? Reader.DIRECT : Reader.UNSUPPORTED;
        // The loop keeps Voxy's availability mask and resolves surface data before copying each plane.
        if (copies != 1 || acquire + exists != 0 || !read.desc.equals(faceArgs + "I")
                || factory.fields.stream().noneMatch(f -> f.name.equals("surfaceView") && f.desc.equals("L" + VIEW + ";")
                        && (f.access & org.objectweb.asm.Opcodes.ACC_STATIC) == 0)) return Reader.UNSUPPORTED;
        ClassNode view = classes.get(VIEW);
        String world = ROOT + "common/world/WorldEngine";
        if (!method(view, "close", "()V") || !method(view, "copyFace", COPY_FACE)
                || !calls(view, "copyFace", VIEW, "sectionAt", "(III)" + SECTION)
                || !calls(factory, "generateMesh", VIEW, "open", "(L" + world + ";" + SECTION + ")L" + VIEW + ";"))
            return Reader.UNSUPPORTED;
        ClassNode engine = classes.get(world);
        if (!method(engine, "acquireIfExists", "(IIII)" + SECTION)
                || !method(engine, "acquire", "(IIII)" + SECTION)) return Reader.UNSUPPORTED;
        int reads = 0;
        for (var m : view.methods) if (m.name.equals("sectionAt") && m.desc.equals("(III)" + SECTION))
            for (var i : m.instructions) if (i instanceof MethodInsnNode call
                    && call.owner.equals(ROOT + "common/world/WorldEngine") && call.desc.equals("(IIII)" + SECTION)) {
                if (!call.name.equals("acquireIfExists")) return Reader.UNSUPPORTED;
                reads++;
            }
        if (reads != 1) return Reader.UNSUPPORTED;
        String migrate = "(" + SECTION + ")V";
        if (calls(view, "open", world, "requestSurfaceMigration", migrate))
            return method(engine, "requestSurfaceMigration", migrate) ? Reader.SURFACE_MIGRATION : Reader.UNSUPPORTED;
        return Reader.SURFACE;
    }

    private static boolean calls(ClassNode node, String method, String owner, String name, String desc) {
        for (var m : node.methods) if (m.name.equals(method))
            for (var i : m.instructions) if (i instanceof MethodInsnNode c
                    && c.owner.equals(owner) && c.name.equals(name) && c.desc.equals(desc)) return true;
        return false;
    }
    private static boolean method(ClassNode node, String name, String desc) {
        return node.methods.stream().anyMatch(m -> m.name.equals(name) && m.desc.equals(desc));
    }
    private Boolean flightHooks;
    @Override public boolean shouldApplyMixin(String target, String mixin) {
        if (mixin.contains(".minecraft.PlayerFlight") || mixin.contains(".minecraft.Flight")) {
            if (flightHooks == null) flightHooks = dev.xantha.vss.compat.transform.FlightCompatibility.allowHooks();
            if (flightHooks && mixin.endsWith(".PlayerFlightInBlockMixin")) {
                // Sable owns this read in sublevels. Do not override its collision semantics.
                try (var owner = org.spongepowered.asm.service.MixinService.getService().getResourceAsStream(
                        "dev/ryanhcode/sable/mixin/entity/entity_sublevel_collision/EntityMixin.class")) {
                    return owner == null;
                } catch (java.io.IOException | RuntimeException unavailable) {
                    return false;
                }
            }
            return flightHooks;
        }
        if (mixin.endsWith(".VoxyColdSectionMixin")) {
            try {
                return dev.xantha.vss.compat.transform.VoxyResidencyTransformer.supportsSection(
                        MixinService.getService().getBytecodeProvider().getClassNode(target));
            } catch (Exception | LinkageError unavailable) { return false; }
        }
        if (mixin.endsWith(".ReTerraForgedPredictionFeatureMixin")) return ReTerraForgedFeatureHooks.released(target);
        if (mixin.endsWith(".C2meSplineSupportMixin")) {
            try {
                return C2meSplineTransformer.supports(MixinService.getService().getBytecodeProvider().getClassNode(target));
            } catch (Exception | LinkageError unavailable) { return false; }
        }
        if (mixin.endsWith(".LithostitchedBiomeInjectorMixin")) {
            try {
                var node = MixinService.getService().getBytecodeProvider().getClassNode(target);
                return node.methods.stream().anyMatch(m -> m.name.equals("applyBiomeInjectors")
                        && org.objectweb.asm.Type.getArgumentTypes(m.desc).length >= 3);
            } catch (Exception absent) { return false; }
        }
        if (mixin.endsWith(".VoxyTraversalCapacityMixin") || mixin.endsWith(".VoxyTraversalQueueShaderMixin")) {
            if (capacity == null) {
                try { capacity = supportsCapacity(name -> MixinService.getService().getBytecodeProvider().getClassNode(name.replace('/', '.'))); }
                catch (Exception missing) { capacity = false; }
            }
            return capacity;
        }
        if (mixin.endsWith(".VoxyRootOrderMixin")) {
            try { return supportsRootOrder(MixinService.getService().getBytecodeProvider().getClassNode(target)); }
            catch (Exception missing) { return false; }
        }
        if (mixin.endsWith(".VoxyRenderDistanceMixin")) {
            try {
                ClassNode render = MixinService.getService().getBytecodeProvider().getClassNode(target);
                if (method(render, "currentFarPlane", "()F") || method(render, "getLodFarPlane", "()F")) return true;
                if (calls(render, "setupViewport", ROOT + "client/core/VoxyRenderSystem", "computeProjectionMat",
                        "(Lorg/joml/Matrix4fc;F)Lorg/joml/Matrix4f;")
                        || calls(render, "setupViewport", ROOT + "client/core/VoxyRenderSystem", "computeProjectionMat",
                        "(L" + ROOT + "client/core/RenderProperties;Lorg/joml/Matrix4fc;FF)Lorg/joml/Matrix4f;")) return true;
                return render.methods.stream().filter(m -> m.name.equals("computeProjectionMat"))
                        .flatMap(m -> java.util.stream.StreamSupport.stream(m.instructions.spliterator(), false))
                        .anyMatch(i -> i instanceof LdcInsnNode ldc && Float.valueOf(48000F).equals(ldc.cst));
            } catch (Exception unavailable) { return false; }
        }
        if (mixin.endsWith(".PredictionVoxyNodeCommitMixin")) {
            try {
                var provider = MixinService.getService().getBytecodeProvider();
                if (!supportsNodeCommit(name -> provider.getClassNode(name.replace('/', '.')))) return false;
            } catch (Exception unavailable) { return false; }
        }
        if (!mixin.substring(mixin.lastIndexOf('.') + 1).startsWith("PredictionVoxy")) return true;
        if (overlay == null) {
            String reason = "unsupported renderer or acquireNeighborData/SurfaceWorldView layout";
            try { overlay = detect(name -> MixinService.getService().getBytecodeProvider().getClassNode(name.replace('/', '.'))); }
            catch (Exception | LinkageError missing) {
                overlay = Reader.UNSUPPORTED;
                reason = missing.toString();
            }
            if (overlay == Reader.UNSUPPORTED)
                dev.xantha.vss.common.VSSLogger.warn("VSS prediction disabled for this Voxy build: " + reason
                        + ". Server LOD remains independent.");
        }
        if (mixin.endsWith(".PredictionVoxyDirectNeighborMixin")) return overlay == Reader.DIRECT;
        if (mixin.endsWith(".PredictionVoxySurfaceNeighborMixin"))
            return overlay == Reader.SURFACE || overlay == Reader.SURFACE_MIGRATION;
        if (mixin.endsWith(".PredictionVoxySurfaceMigrationMixin") || mixin.endsWith(".PredictionVoxySnapshotMixin"))
            return overlay == Reader.SURFACE_MIGRATION;
        return overlay != Reader.UNSUPPORTED;
    }

    public static boolean supportsNodeCommit(Classes classes) throws Exception {
        String rendering = ROOT + "client/core/rendering/";
        String section = rendering + "building/BuiltSection";
        String hierarchy = rendering + "hierachical/";
        ClassNode nodes = classes.get(hierarchy + "NodeManager");
        String mesh = "L" + section + ";";
        return method(nodes, "processGeometryResult", "(" + mesh + ")V")
                && calls(nodes, "processGeometryResult", nodes.name, "updateNodeGeometry", "(I" + mesh + ")I")
                && nodes.fields.stream().anyMatch(field -> field.name.equals("activeSectionMap")
                        && (field.desc.equals("Lit/unimi/dsi/fastutil/longs/Long2IntOpenHashMap;")
                        || field.desc.equals("Lit/unimi/dsi/fastutil/longs/Long2IntMap;")))
                && method(classes.get(hierarchy + "NodeStore"), "getNodeChildExistence", "(I)B")
                && classes.get(section).fields.stream()
                        .anyMatch(field -> field.name.equals("childExistence") && field.desc.equals("B"));
    }
    public static boolean supportsRootOrder(ClassNode ring) {
        return java.util.stream.Stream.of("centerX", "centerZ").allMatch(
                        name -> ring.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals("I")))
                && ring.fields.stream().anyMatch(f -> f.name.equals("operations")
                        && f.desc.equals("Lit/unimi/dsi/fastutil/longs/Long2ByteOpenHashMap;"))
                && method(ring, "fillRing", "(Z)V") && method(ring, "moveX", "(I)V") && method(ring, "moveZ", "(I)V")
                && calls(ring, "process", "it/unimi/dsi/fastutil/longs/Long2ByteMap$FastEntrySet",
                        "fastIterator", "()Lit/unimi/dsi/fastutil/objects/ObjectIterator;");
    }
    public static boolean supportsCapacity(Classes classes) throws Exception {
        ClassNode node = classes.get(ROOT + "client/core/rendering/hierachical/HierarchicalOcclusionTraverser");
        String buffer = "L" + ROOT + "client/core/gl/GlBuffer;";
        return node.fields.stream().anyMatch(f -> f.name.equals("idx2topNodeMapping") && f.desc.equals("[I"))
                && node.fields.stream().anyMatch(f -> f.name.equals("topNodeCount") && f.desc.equals("I"))
                && node.fields.stream().anyMatch(f -> f.name.equals("topNode2idxMapping")
                        && f.desc.equals("Lit/unimi/dsi/fastutil/ints/Int2IntOpenHashMap;"))
                && node.fields.stream().anyMatch(f -> f.name.equals("nodeManager")
                        && f.desc.equals("L" + ROOT + "client/core/rendering/hierachical/AsyncNodeManager;"))
                && java.util.stream.Stream.of("topNodeIds", "scratchQueueA", "scratchQueueB").allMatch(
                        name -> node.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(buffer)))
                && constants(node, Integer.valueOf(200000)) == 1 && constants(node, Long.valueOf(800000)) == 3
                && classes.get(ROOT + "client/core/VoxyRenderSystem").fields.stream().anyMatch(f -> f.name.equals("traversal")
                        && f.desc.equals("L" + ROOT + "client/core/rendering/hierachical/HierarchicalOcclusionTraverser;"))
                && method(node, "addTLN", "(I)V") && method(node, "remTLN", "(I)V")
                && method(node, "traverseInternal", "()V")
                && method(classes.get(ROOT + "client/core/rendering/hierachical/AsyncNodeManager"), "getCurrentMaxNodeId", "()I")
                && method(classes.get(ROOT + "client/core/gl/shader/ShaderLoader"), "parse", "(Ljava/lang/String;)Ljava/lang/String;");
    }
    private static long constants(ClassNode node, Object value) {
        return node.methods.stream().filter(m -> m.name.equals("<init>"))
                .flatMap(m -> java.util.stream.StreamSupport.stream(m.instructions.spliterator(), false))
                .filter(i -> i instanceof LdcInsnNode c && value.equals(c.cst)).count();
    }
    @Override public void onLoad(String mixinPackage) { }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) { }
    @Override public List<String> getMixins() { return null; }
    /** Only this optional fast path requires an exact verified plane-reader contract. */
    public static String faceLayoutFingerprint(ClassNode node) {
        var method=node.methods.stream().filter(m->m.name.equals("acquireNeighborData")).findFirst().orElseThrow();
        var labels=new java.util.IdentityHashMap<LabelNode,Integer>();int label=0;
        for(var i:method.instructions)if(i instanceof LabelNode l)labels.put(l,label++);
        var text=new StringBuilder();
        for(var i:method.instructions) {
            if(i.getOpcode()<0)continue;
            text.append(i.getOpcode()).append(':');
            if(i instanceof VarInsnNode v)text.append(v.var);
            else if(i instanceof IntInsnNode v)text.append(v.operand);
            else if(i instanceof IincInsnNode v)text.append(v.var).append(',').append(v.incr);
            else if(i instanceof FieldInsnNode v)text.append(v.owner).append('.').append(v.name).append(v.desc);
            else if(i instanceof MethodInsnNode v)text.append(v.owner).append('.').append(v.name).append(v.desc);
            else if(i instanceof JumpInsnNode v)text.append(labels.get(v.label));
            else if(i instanceof LdcInsnNode v)text.append(v.cst);
            else if(i instanceof TypeInsnNode v)text.append(v.desc);
            else if(i instanceof TableSwitchInsnNode || i instanceof LookupSwitchInsnNode || i instanceof InvokeDynamicInsnNode)
                return "unsupported";
            text.append(';');
        }
        try {return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(text.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)));}
        catch(java.security.NoSuchAlgorithmException impossible) {throw new AssertionError(impossible);}
    }
    public static boolean supportsFaceLayout(ClassNode node) {
        return node.methods.stream().anyMatch(m->m.name.equals("acquireNeighborData") && m.desc.endsWith(")V"))
                && VERIFIED_FACE_READERS.contains(faceLayoutFingerprint(node));
    }
    private static final Set<String> VERIFIED_FACE_READERS=Set.of(
            "3b02a023d767e48f34a9d3fef4df5493bd6818be986676f758cb6e49e75ee1dc",
            "3657673b4c1f290b56d712a4f0056986935f6eebb336afc15d2f5cec7bcd33e2",
            "9d57c81f5eff892ce8b76caf4bc5bf9e0492a8d194fba0f3ab8c4575d334aa1c",
            "a0a4bb3e4bbf46c757a902d3878cc2ff70390712f9cca900d0459796e67717f5",
            "972e02c5767f0cd86d67ea269a9154dcaa6529ce22a42348f445bdab86c496b6",
            "e525a19803d0589d9c2a7c03d7e797e67b0bd4489d063600801cffc8e812790e",
            "37eedd25cbbb473b74d026e99bf657688d1ba77202e69df4edb00d974cc3b039");
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        if (mixin.endsWith(".VoxyResidencyMixin"))
            dev.xantha.vss.compat.transform.VoxyResidencyTransformer.instrument(node);
        if (mixin.endsWith(".VoxyQuadUploadMixin"))
            dev.xantha.vss.compat.transform.VoxyGeometryTransformer.instrument(node);
        if (mixin.endsWith(".C2meSplineSupportMixin")) C2meSplineTransformer.instrument(node);
        if(mixin.endsWith(".FreeTerraForgedPredictionDecorationMixin"))
            dev.xantha.vss.compat.transform.FreeTerraForgedDecorationTransformer.instrument(node);
        if (mixin.endsWith(".PredictionVoxyNeighborSourceMixin")) {
            dev.xantha.vss.compat.VoxyFaceData.surfaceReader = overlay == Reader.SURFACE || overlay == Reader.SURFACE_MIGRATION;
            dev.xantha.vss.compat.VoxyFaceData.nativeLayoutVerified = overlay == Reader.DIRECT && supportsFaceLayout(node);
        }
    }
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        // The other mods' mixins of this class are merged by now.
        if (mixin.endsWith(".ReTerraForgedPredictionFeatureMixin"))
            ReTerraForgedFeatureHooks.adapt(target, BeyondHandlerPatch.mergedFrom(node, ReTerraForgedFeatureHooks.mixin(target)));
        if (mixin.endsWith(".VoxyTraversalCapacityMixin")) {
            // Mutable resource handles are updated together on the render thread during growth.
            var handles = Set.of("idx2topNodeMapping", "topNodeIds", "scratchQueueA", "scratchQueueB");
            node.fields.stream().filter(f -> handles.contains(f.name)).forEach(f -> f.access &= ~org.objectweb.asm.Opcodes.ACC_FINAL);
        }
    }
}
