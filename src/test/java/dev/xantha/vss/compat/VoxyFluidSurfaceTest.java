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
        public int quadCount,minX=99,minY=99,minZ=99,maxX,maxY,maxZ;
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
        var emit=node.methods.stream().filter(m->m.name.equals("emitQuad")).findFirst().orElseThrow();
        String target="VssReleasedLiquidEmitter";
        var remap=new SimpleRemapper(Map.of(node.name,target,owner,Type.getInternalName(NativeFactory.class),
                "org/lwjgl/system/MemoryUtil",Type.getInternalName(VoxyFluidSurfaceTest.class)));
        var writer=new ClassWriter(ClassWriter.COMPUTE_FRAMES|ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17,Opcodes.ACC_PUBLIC,target,null,"java/lang/Object",null);
        for(var field:node.fields)writer.visitField(Opcodes.ACC_PUBLIC,field.name,remap.mapDesc(field.desc),null,null).visitEnd();
        var ctor=writer.visitMethod(Opcodes.ACC_PUBLIC,"<init>","()V",null,null);ctor.visitCode();ctor.visitVarInsn(Opcodes.ALOAD,0);
        ctor.visitMethodInsn(Opcodes.INVOKESPECIAL,"java/lang/Object","<init>","()V",false);ctor.visitInsn(Opcodes.RETURN);ctor.visitMaxs(1,1);ctor.visitEnd();
        emit.accept(new MethodRemapper(writer.visitMethod(Opcodes.ACC_PUBLIC,emit.name,emit.desc,null,null),remap));writer.visitEnd();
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
    @Test void unequalCapsProduceOneNativeWallAndEqualWaterProducesNone() {
        long[] data=new long[65536],raw=new long[32768],neighbors=new long[6144];
        int i=4<<10|8<<5|7;
        data[i*2]=MODEL|2|1L<<42;data[i*2+1]=WATER;
        data[(i+1)*2]=MODEL|2|5L<<42;data[(i+1)*2+1]=WATER;
        data[(i+32)*2]=MODEL|2|1L<<42;data[(i+32)*2+1]=WATER;
        var walls=new ArrayList<String>();
        VoxyFluidSurface.transitions(data,raw,neighbors,(f,x,y,z,q)->walls.add(f+":"+x+":"+y+":"+z));
        assertEquals(List.of("5:7:4:8"),walls,"Higher liquid gets one outward strip; solids/equal caps keep native culling");
        data[i*2]=MODEL|2|7L<<42;
        walls.clear();VoxyFluidSurface.transitions(data,raw,neighbors,(f,x,y,z,q)->walls.add(f+":"+x+":"+y+":"+z));
        assertEquals(Set.of("4:8:4:8","2:7:4:9"),new HashSet<>(walls));
    }
    private record Strip(int face,int x,int y,int z,long quad) {}

    @Test void groupedScanMatchesScalarWallsInEmissionOrder() {
        var random=new Random(0x51face);
        long[] data=new long[65536],raw=new long[32768],neighbors=new long[6144];
        for(int density:new int[]{0,1,16,50,100}) {
            for(int i=0;i<raw.length;i++) {
                int drop=random.nextInt(16);
                data[2*i]=(random.nextLong()&~(0xfffffL<<26))|((7L+random.nextInt(2))<<26)|((long)drop<<42);
                data[2*i+1]=(random.nextLong()&~(1L<<52))|(random.nextInt(100)<density?1L<<52:0);
                raw[i]=(9L+random.nextInt(2))<<27|16|drop;
            }
            for(int i=0;i<neighbors.length;i++)neighbors[i]=(9L+random.nextInt(2))<<27|16|random.nextInt(16);
            var actual=new ArrayList<Strip>();
            VoxyFluidSurface.transitions(data,raw,neighbors,(f,x,y,z,q)->actual.add(new Strip(f,x,y,z,q)));
            var expected=scalarWalls(data,raw,neighbors);
            assertEquals(expected.size(),actual.size(),"density="+density);
            for(int i=0;i<expected.size();i++)assertEquals(expected.get(i),actual.get(i));
        }
    }

    private static List<Strip> scalarWalls(long[] data,long[] raw,long[] neighbors) {
        var walls=new ArrayList<Strip>();
        int[] strides={1,32};
        for(int y=0;y<32;y++)for(int z=0;z<32;z++)for(int x=0;x<32;x++) {
            int i=y*1024+z*32+x;
            if((data[2*i+1]>>>52&1)==0)continue;
            long a=data[2*i];
            for(int stride:strides) {
                if(stride==1?x==31:z==31)continue;
                int j=i+stride;
                long b=data[2*j];
                if((data[2*j+1]>>>52&1)==0 || (a>>>26&65535)!=(b>>>26&65535))continue;
                long left=a>>>42&15,right=b>>>42&15;
                if(left<right)walls.add(new Strip(stride==1?5:3,x,y,z,a));
                if(left>right)walls.add(new Strip(stride==1?4:2,j%32,y,j/32%32,b));
            }
            if(x==0)scalarBorder(walls,4,x,y,z,a,raw[i],neighbors[y*32+z]);
            if(x==31)scalarBorder(walls,5,x,y,z,a,raw[i],neighbors[1024+y*32+z]);
            if(z==0)scalarBorder(walls,2,x,y,z,a,raw[i],neighbors[4096+y*32+x]);
            if(z==31)scalarBorder(walls,3,x,y,z,a,raw[i],neighbors[5120+y*32+x]);
        }
        return walls;
    }
    private static void scalarBorder(List<Strip> walls,int face,int x,int y,int z,long quad,long self,long other) {
        if((self>>>27&0xfffff)==(other>>>27&0xfffff) && (self&15)<(other&15))
            walls.add(new Strip(face,x,y,z,quad));
    }

    @Test void everyDropPairKeepsHigherPayloadRegardlessOfLightAndBiome() {
        for(int stride:new int[]{1,32}) {
            long[] data=new long[65536];
            var expected=new ArrayList<Strip>();
            for(int a=0;a<16;a++)for(int b=0;b<16;b++) {
                int x=2+b%8*3,z=2+b/8*3,i=a<<10|z<<5|x;
                long left=MODEL|2L|(long)a<<42|0xf123000000000000L;
                long right=MODEL|2L|(long)b<<42|0x0745000000000000L;
                data[2*i]=left;data[2*i+1]=WATER;
                data[2*(i+stride)]=right;data[2*(i+stride)+1]=WATER;
                if(a<b)expected.add(new Strip(stride==1?5:3,x,a,z,left));
                if(a>b)expected.add(stride==1?new Strip(4,x+1,a,z,right):new Strip(2,x,a,z+1,right));
            }
            var actual=new ArrayList<Strip>();
            VoxyFluidSurface.transitions(data,new long[32768],new long[6144],
                    (f,x,y,z,q)->actual.add(new Strip(f,x,y,z,q)));
            assertEquals(expected,actual);
        }
    }
    @Test void unequalDropsStillRequireFluidAndMatchingModelOrRawState() {
        long[] data=new long[65536],raw=new long[32768],neighbors=new long[6144];
        data[0]=MODEL;data[1]=WATER;raw[0]=9L<<27;
        data[2]=MODEL|1L<<42;data[3]=WATER&~(1L<<52);
        data[64]=MODEL|1L<<41|1L<<42;data[65]=WATER;
        neighbors[0]=raw[0]|1L<<46|16|15;
        neighbors[4096]=raw[0]|1L<<60|16|15;
        var faces=new ArrayList<Integer>();
        VoxyFluidSurface.transitions(data,raw,neighbors,(f,x,y,z,q)->faces.add(f));
        assertEquals(List.of(2),faces);
    }
    @Test void opaqueShorelineFacesRemainOwnedByNativeOpaqueMeshing() {
        long[] data=new long[65536],raw=new long[32768],neighbors=new long[6144];
        int i=4<<10|8<<5|7;data[i*2]=MODEL|2|1L<<42;data[i*2+1]=WATER;
        data[(i+1)*2]=11L<<26|4;data[(i+1)*2+1]=1L<<54;
        var walls=new ArrayList<String>();
        VoxyFluidSurface.transitions(data,raw,neighbors,(f,x,y,z,q)->walls.add(f+":"+x+":"+(q>>>26&65535)+":"+(q>>>42&15)));
        assertTrue(walls.isEmpty(),"Native opaque culling already emits the full bank face; do not duplicate it");
        Arrays.fill(data,0);i=4<<10|8<<5;data[i*2]=11L<<26|4;data[i*2+1]=1L<<54;
        neighbors[4*32+8]=9L<<27|16|1;
        walls.clear();VoxyFluidSurface.transitions(data,raw,neighbors,(f,x,y,z,q)->walls.add(f+":"+x));
        assertTrue(walls.isEmpty(),"Native outer opaque faces also remain unchanged");
    }
    @Test void allHorizontalSectionBordersUseNativePlaneCoordinatesAndOneOwner() {
        for(int face:new int[]{0,1,4,5}) {
            int x=face<2?(face&1)*31:13,z=face>=4?(face&1)*31:19,y=8;
            int i=y<<10|z<<5|x,plane=face<2?y*32+z:y*32+x;
            long[] data=new long[65536],raw=new long[32768],neighbors=new long[6144];
            data[i*2]=MODEL|2|1L<<42;data[i*2+1]=WATER;raw[i]=9L<<27|1;
            neighbors[face*1024+plane]=9L<<27|7;
            var walls=new ArrayList<Integer>();
            VoxyFluidSurface.transitions(data,raw,neighbors,(f,xx,yy,zz,q)-> {assertEquals(x,xx);assertEquals(y,yy);assertEquals(z,zz);walls.add(f);});
            assertEquals(List.of(face<2?face+4:face-2),walls);
            neighbors[face*1024+plane]=9L<<27;
            walls.clear();VoxyFluidSurface.transitions(data,raw,neighbors,(f,xx,yy,zz,q)->walls.add(f));
            assertTrue(walls.isEmpty(),"Lower side never duplicates its neighbor's wall");
        }
    }
    public static class FixtureMesher {
        public int axis,auxiliaryPosition;public boolean doAuxiliaryFaceOffset;
        final List<String> walls=new ArrayList<>();
        protected void emitQuad(int x,int z,int length,int width,long data) {
            assertFalse(doAuxiliaryFaceOffset);assertEquals(1,length);assertEquals(1,width);
            walls.add(axis+":"+auxiliaryPosition+":"+x+":"+z+":"+(data&1));
        }
    }
    public static class FixtureFactory {
        private final long[] sectionData=new long[65536],neighboringFaces=new long[6144];
        private final FixtureMesher blockMesher=new FixtureMesher();
    }
    @Test void neighborScanRequiresBothPredictionMarkerAndNonzeroDropOnHorizontalPlanes() {
        var factory=new FixtureFactory();
        long[] raw=new long[32768];
        // An unmarked drop can produce a wall, but cannot trigger the scan by itself.
        factory.sectionData[0]=MODEL;
        factory.sectionData[1]=WATER;
        raw[0]=9L<<27;
        factory.neighboringFaces[0]=raw[0]|1;
        for(int plane=0;plane<6;plane++)for(int bits=0;bits<32;bits++) {
            int index=plane*1024+1023;
            factory.neighboringFaces[index]=~31L|bits;
            factory.blockMesher.walls.clear();
            VoxyFluidSurface.meshTransitions(factory,raw,false);
            boolean scan=plane!=2 && plane!=3 && (bits&16)!=0 && (bits&15)!=0;
            assertEquals(scan?List.of("2:0:0:0:0"):List.of(),factory.blockMesher.walls);
            factory.neighboringFaces[index]=0;
        }
    }
    @Test void realLiquidSectionCanOwnTheHigherSideNextToPredictedWater() {
        var factory=new FixtureFactory();int i=4<<10|8<<5;
        factory.sectionData[i*2]=MODEL|2;factory.sectionData[i*2+1]=WATER;
        long[] raw=new long[32768];raw[i]=9L<<27;
        factory.neighboringFaces[4*32+8]=9L<<27|16|1;
        VoxyFluidSurface.meshTransitions(factory,raw,false);
        assertEquals(List.of("2:0:8:4:0"),factory.blockMesher.walls);
    }
    public static class NativeFluidFactory {private void applyBiomeBlend() {}}
    public static class LegacyFluidFactory {private void generateFluidFaces() {}}
    @Test void nativePaletteOwnerIsExcludedWhileLegacyFluidEntryPointsRemainSupported() {
        assertFalse(VoxyFluidSurface.legacyMesher(NativeFluidFactory.class));
        assertTrue(VoxyFluidSurface.legacyMesher(LegacyFluidFactory.class));
    }
    @Test void nativeEmitterReceivesCorrectAxesAndCoordinatesWithoutScanningBuiltGeometry() {
        var factory=new FixtureFactory();int i=4<<10|8<<5|7;
        factory.sectionData[i*2]=MODEL|2|1L<<42;factory.sectionData[i*2+1]=WATER;
        for(int d:new int[]{1,32}) {factory.sectionData[(i+d)*2]=MODEL|2|7L<<42;factory.sectionData[(i+d)*2+1]=WATER;}
        VoxyFluidSurface.meshTransitions(factory,new long[32768],true);
        assertEquals(Set.of("2:7:8:4:1","1:8:7:4:1"),new HashSet<>(factory.blockMesher.walls));
        assertTrue(factory.blockMesher.doAuxiliaryFaceOffset);
    }
}
