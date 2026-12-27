package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.*;
import org.objectweb.asm.tree.*;

public class VoxyFluidSurfaceTest {
    private static final long WATER=1L<<52|1L<<49|1L<<53, MODEL=7L<<26;
    public static class NativeFactory {
        public static boolean VERIFY_MESHING=false;
        public int droppedQuads,quadCount,minX=99,minY=99,minZ=99,maxX,maxY,maxZ;
        public long quadBufferPtr;
        public int[] quadCounters=new int[8];
    }
    public static final Map<Long,Long> WRITES=new HashMap<>();
    public static void memPutLong(long address,long value) {WRITES.put(address,value);}
    @Test void releasedNativeEmitterPreservesRemaindersAndAllFourTransitionFaceCoordinates() throws Exception {
        var node=new ClassNode();String owner="me/cortex/voxy/client/core/rendering/building/RenderDataFactory";
        try(var jar=new ZipFile(System.getProperty("vss.voxyJar"))) {
            new ClassReader(jar.getInputStream(jar.getEntry(owner+"$Mesher.class"))).accept(node,0);
        }
        String target="VssReleasedLiquidEmitter";
        var remap=new SimpleRemapper(Map.of(node.name,target,owner,Type.getInternalName(NativeFactory.class),
                "org/lwjgl/system/MemoryUtil",Type.getInternalName(VoxyFluidSurfaceTest.class)));
        var writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,target,null,"java/lang/Object",null);
        for(var field:node.fields)writer.visitField(Opcodes.ACC_PUBLIC,field.name,remap.mapDesc(field.desc),null,null).visitEnd();
        var ctor=writer.visitMethod(Opcodes.ACC_PUBLIC,"<init>","()V",null,null);ctor.visitCode();ctor.visitVarInsn(Opcodes.ALOAD,0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false);ctor.visitInsn(Opcodes.RETURN);ctor.visitMaxs(1,1);ctor.visitEnd();
        // Some meshers delegate the five-argument entry point to an encoded-size overload.
        for (var emit : node.methods) if (emit.name.equals("emitQuad"))
            emit.accept(new MethodRemapper(writer.visitMethod(Opcodes.ACC_PUBLIC,emit.name,emit.desc,null,null),remap));
        writer.visitEnd();
        Class<?> type=new ClassLoader(getClass().getClassLoader()) {Class<?> make(byte[] b){return defineClass(target,b,0,b.length);}}.make(writer.toByteArray());
        Object emitter=type.getConstructor().newInstance();var factory=new NativeFactory();type.getField("this$0").set(emitter,factory);
        var method=type.getMethod("emitQuad",int.class,int.class,int.class,int.class,long.class);
        for(int face:new int[]{2,3,4,5})for(int drop:new int[]{0,1,15}) {
            int axis=face>>1;type.getField("axis").setInt(emitter,axis);
            type.getField("auxiliaryPosition").setInt(emitter,axis==1?19:7);
            type.getField("doAuxiliaryFaceOffset").setBoolean(emitter,false);
            WRITES.clear();method.invoke(emitter,axis==1?7:19,11,1,1,MODEL|(long)drop<<42|(face&1));
            assertEquals(1,WRITES.size());long quad=WRITES.values().iterator().next();
            assertEquals(face,quad&7);assertEquals(7,quad>>>21&31);assertEquals(11,quad>>>16&31);assertEquals(19,quad>>>11&31);
            assertEquals(drop,quad>>>42&15);assertEquals(7,quad>>>26&65535);
        }
    }
    @Test void nativePackerPreservesMaterialLightBiomeAndAddsOnlyPureLiquidRemainders() throws Exception {
        var node=new ClassNode();
        try(var jar=new ZipFile(System.getProperty("vss.voxyJar"))) {
            new ClassReader(jar.getInputStream(jar.getEntry("me/cortex/voxy/client/core/rendering/building/RenderDataFactory.class"))).accept(node,0);
        }
        var methods=new ArrayList<MethodNode>();
        methods.add(node.methods.stream().filter(m->m.name.equals("packPartialQuadData")&&m.desc.equals("(IJJ)J")).findFirst().orElseThrow());
        for(int i=0;i<methods.size();i++)for(var insn:methods.get(i).instructions)
            if(insn instanceof MethodInsnNode c && c.owner.equals(node.name)) {
                var helper=node.methods.stream().filter(m->m.name.equals(c.name)&&m.desc.equals(c.desc)).findFirst().orElseThrow();
                if(!methods.contains(helper))methods.add(helper);
            }
        String target="VssNativeLiquidPacker";
        var writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,target,null,"java/lang/Object",null);
        String queries="me/cortex/voxy/client/core/model/ModelQueries",qt="VssNativeFluidQueries";
        var remap=new SimpleRemapper(Map.of(node.name,target,queries,qt));
        var queryNode=new ClassNode();
        try(var jar=new ZipFile(System.getProperty("vss.voxyJar"))) {
            new ClassReader(jar.getInputStream(jar.getEntry(queries+".class"))).accept(queryNode,0);
        }
        var qw=new ClassWriter(ClassWriter.COMPUTE_MAXS);qw.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,qt,null,"java/lang/Object",null);
        for(var m:queryNode.methods)if((m.access&Opcodes.ACC_STATIC)!=0)m.accept(new MethodRemapper(
                qw.visitMethod(m.access,m.name,m.desc,null,null),remap));
        qw.visitEnd();
        for(var method:methods) {
            method.access=Opcodes.ACC_PUBLIC|Opcodes.ACC_STATIC;
            method.accept(new MethodRemapper(writer.visitMethod(method.access,method.name,method.desc,null,null),remap));
        }
        // Run the production redirect against this build's own packer, not a copied implementation.
        var mixin = new ClassNode();
        try (var in = getClass().getResourceAsStream("/dev/xantha/vss/mixin/voxy/PredictionVoxyNeighborSourceMixin.class")) {
            new ClassReader(Objects.requireNonNull(in)).accept(mixin, ClassReader.SKIP_DEBUG);
        }
        var redirect = mixin.methods.stream().filter(m -> m.name.equals("vss$packFluidHeight")).findFirst().orElseThrow();
        for (String field : List.of("vss$legacyFluid", "vss$hasFluidHeights"))
            writer.visitField(Opcodes.ACC_PUBLIC, field, "Z", null, null).visitEnd();
        var init = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        init.visitCode();
        init.visitVarInsn(Opcodes.ALOAD, 0);
        init.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        init.visitInsn(Opcodes.RETURN);
        init.visitMaxs(0, 0);
        init.visitEnd();
        redirect.accept(new MethodRemapper(writer.visitMethod(Opcodes.ACC_PUBLIC, redirect.name, redirect.desc, null, null),
                new SimpleRemapper(Map.of(mixin.name, target))));
        writer.visitEnd();
        try(var loader=new java.net.URLClassLoader(new java.net.URL[]{java.nio.file.Path.of(System.getProperty("vss.voxyJar")).toUri().toURL()},getClass().getClassLoader()) {
            Class<?> define(byte[] bytes){byte[] qb=qw.toByteArray();defineClass(qt,qb,0,qb.length);return defineClass(target,bytes,0,bytes.length);}
        }) {
            var factory = loader.define(writer.toByteArray());
            var pack = factory.getMethod("packPartialQuadData",int.class,long.class,long.class);
            var instance = factory.getConstructor().newInstance();
            var hook = factory.getMethod(redirect.name, int.class, long.class, long.class);
            var legacy = factory.getField("vss$legacyFluid");
            var heights = factory.getField("vss$hasFluidHeights");
            for (boolean enabled : new boolean[]{false, true}) {
                legacy.setBoolean(instance, enabled);
                for (int bits = 0; bits < 32; bits++) for (long meta : new long[]{WATER, 1L << 51, 0}) {
                    long state = (0xe7L << 56) | (123L << 47) | (54321L << 27) | bits;
                    long original = (long) pack.invoke(null, 65530, state, meta);
                    boolean liquid = enabled && (meta & (1L << 52)) != 0;
                    long expected = liquid ? original | ((state & 15L) << 42) : original;
                    for (boolean prior : new boolean[]{false, true}) {
                        heights.setBoolean(instance, prior);
                        assertEquals(expected, (long) hook.invoke(instance, 65530, state, meta));
                        assertEquals(prior || liquid && (bits & 16) != 0, heights.getBoolean(instance));
                    }
                }
            }
            for(long meta:new long[]{WATER,1L<<54,1L<<51,0})for(int drop=0;drop<16;drop++) {
                long raw=0xe7L<<56|123L<<47|54321L<<27;
                long before=(long)pack.invoke(null,65530,raw,meta);
                long nativeTagged=(long)pack.invoke(null,65530,raw|drop,meta);
                assertEquals(before,nativeTagged,"Native material/light/biome decoding ignores raw remainder bits");
                long after=VoxyFluidSurface.pack(nativeTagged,raw|drop,meta);
                assertEquals(before,after&~(15L<<42));
                assertEquals((meta&(1L<<52))!=0?drop:0,after>>>42&15);
            }
        }
    }
}
