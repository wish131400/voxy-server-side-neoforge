package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.config.VSSClientConfig;
import java.lang.ref.WeakReference;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;

/** Exercise notification -> event hook -> router, including the real snapshot/version maps. */
class VoxyPredictionNotificationTest {
    private Object context;
    private Engine engine;
    private final AtomicInteger reads = new AtomicInteger();
    private boolean enabled;
    private boolean faceLayout;
    private final long pos = VoxyPredictionBridge.position(2,0,0,0);

    @BeforeAll static void bootstrap() throws Exception {
        var method=Class.forName("dev.xantha.vss.client.prediction.ClientTerrainSamplerTest")
                .getDeclaredMethod("bootstrapMinecraft");
        method.setAccessible(true); method.invoke(null);
    }
    @BeforeEach void setup() throws Exception {
        faceLayout=VoxyFaceData.nativeLayoutVerified;VoxyFaceData.nativeLayoutVerified=true;
        VoxyPredictionBridge.patchSubdivisionRequests("voxy:lod/hierarchical/traversal_dev.comp","void addRequest(inout UnpackedNode node) {}");
        enabled=VSSClientConfig.CONFIG.enablePrediction; VSSClientConfig.CONFIG.enablePrediction=true;
        engine=new Engine();
        Class<?> type=Class.forName(VoxyPredictionBridge.class.getName()+"$Context");
        context=mock(type,CALLS_REAL_METHODS);
        set("self", new WeakReference<>(context));
        set("engine",engine); set("nodes",engine); set("supported",true);
        set("audit", new VoxyMeshAudit());
        set("feedback", new VoxyPublicationFeedback()); set("fastFaces",true);
        set("dimension",net.minecraft.world.level.Level.OVERWORLD);
        set("requested",new VoxySectionVersions());
        set("pruner",new VoxySectionPruner());
        set("cachedSections",new LinkedHashMap<>());
        set("delivered",new ConcurrentHashMap<>());
        set("predictionOnly",ConcurrentHashMap.<Long>newKeySet());
        set("subdivisionWaiters",new VoxySubdivisionWaiters());
        set("dirty",ConcurrentHashMap.<Long>newKeySet()); set("scheduled",new AtomicBoolean());
        set("predictionEnabled",true); set("withdrawals",new ConcurrentLinkedQueue<Long>());
        set("source",(VoxyPredictionBridge.Source)(position,mapper)->{reads.incrementAndGet();return new long[32768];});
        set("acquireReal",Engine.class.getMethod("acquireIfExists",long.class));
        set("voxels",new VoxyRenderAccess.Sections(Section.class));
        set("children",Section.class.getMethod("getNonEmptyChildren"));
        set("create",Section.class.getMethod("create",int.class,int.class,int.class,int.class));
        set("acquire",Section.class.getMethod("acquire")); set("release",Section.class.getMethod("release"));
        set("setChildren",Section.class.getMethod("_unsafeSetNonEmptyChildren",byte.class));
        set("worldEvent",Engine.class.getMethod("worldEvent",Section.class,int.class,int.class));
        worlds().put(engine,context);
    }
    @AfterEach void cleanup() throws Exception {
        VoxyFaceData.nativeLayoutVerified=faceLayout;
        var clear=context.getClass().getDeclaredMethod("clearCached");clear.setAccessible(true);clear.invoke(context);
        worlds().remove(engine); VSSClientConfig.CONFIG.enablePrediction=enabled;
    }
    @SuppressWarnings("unchecked") private Map<Object,Object> worlds() throws Exception {
        Field f=VoxyPredictionBridge.class.getDeclaredField("WORLDS"); f.setAccessible(true); return (Map<Object,Object>)f.get(null);
    }
    private void set(String name,Object value) throws Exception {
        Field f=context.getClass().getDeclaredField(name); f.setAccessible(true); f.set(context,value);
    }
    @SuppressWarnings("unchecked") private Map<Long,AtomicLong> versions() throws Exception {
        Field f=context.getClass().getDeclaredField("requested");f.setAccessible(true);return (Map<Long,AtomicLong>)f.get(context);
    }
    @Test void rendererCloseReleasesMappingsAndANewRendererAttachesTheSameSource() throws Exception {
        var releases=new AtomicInteger();var leases=new AtomicInteger();
        var source=new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper mapper){reads.incrementAndGet();return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes){leases.incrementAndGet();return leases::decrementAndGet;}
            public void releaseMapper(VoxyPredictionBridge.Mapper mapper){assertFalse(mapper.isOpen());releases.incrementAndGet();}
        };
        set("source",source);
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,null);snapshot.release();assertEquals(1,leases.get());
        var current=VoxyPredictionBridge.class.getDeclaredField("current");current.setAccessible(true);
        Object previous=current.get(null);var hookValues=new HashMap<Field,Boolean>();
        try {
            current.set(null,context);Object stopped=context;
            var ownerField = stopped.getClass().getDeclaredField("self");
            ownerField.setAccessible(true);
            var owner = (WeakReference<?>) ownerField.get(stopped);
            assertSame(stopped, owner.get());
            VoxyPredictionBridge.renderClosed(new Renderer(engine));
            assertNull(owner.get(), "Closing clears mesh ownership while the context is still live");
            assertNull(current.get(null));assertFalse(worlds().containsKey(engine));
            assertEquals(1,releases.get());assertEquals(0,leases.get());assertEquals(0,snapshot.references);
            assertFalse(((VoxyPredictionBridge.Mapper)stopped).isOpen());
            boolean originalEnabled=enabled;setup();enabled=originalEnabled;
            set("source",null);
            var level=mock(net.minecraft.client.multiplayer.ClientLevel.class);
            when(level.dimension()).thenReturn(net.minecraft.world.level.Level.OVERWORLD);set("level",level);
            current.set(null,context);
            for(String name:List.of("meshHook","neighborHook","eventHook","detailHook")) {
                var hook=VoxyPredictionBridge.class.getDeclaredField(name);hook.setAccessible(true);
                hookValues.put(hook,hook.getBoolean(null));hook.setBoolean(null,true);
            }
            assertTrue(VoxyPredictionBridge.attach(net.minecraft.world.level.Level.OVERWORLD,source));
            var fresh=(Section)VoxyPredictionBridge.compose(engine,pos,null);fresh.release();
            assertNotSame(snapshot,fresh);assertEquals(2,reads.get());assertEquals(1,leases.get());
            VoxyPredictionBridge.renderClosed(new Renderer(engine));
            assertEquals(2,releases.get());assertEquals(0,leases.get());assertEquals(0,fresh.references);
        } finally {
            current.set(null,previous);
            for(var entry:hookValues.entrySet())entry.getKey().setBoolean(null,entry.getValue());
        }
    }
    public static final class Renderer {
        public final Engine worldIn;
        Renderer(Engine engine){worldIn=engine;}
    }
    @Test void retiredRendererContextIsNotKeptReachableByOutstandingBuildStamps() throws Exception {
        var retired=usePlainContext();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper) {return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes) {return ()->{};}
        });
        // The borrowed snapshot keeps its map entry live and the mesh attempt keeps its thread stamp:
        // both outlive the renderer, as entries enqueued after reset() or a stale thread stamp do.
        var borrowed=(Section)VoxyPredictionBridge.meshSection(new MeshService(engine),pos,null);
        try {retireAndCollect(retired);}
        finally {VoxyPredictionBridge.meshAttemptFinished();borrowed.release();}
    }
    @Test void meshBuiltForACollectedContextIsFreedWithoutRequeue() throws Exception {
        var retired=usePlainContext();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper) {return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes) {return ()->{};}
        });
        var service=new QueueService(engine);var accepted=new ArrayList<Object>();
        var consumer=VoxyPredictionBridge.meshConsumer(service,accepted::add);
        var borrowed=(Section)VoxyPredictionBridge.meshSection(service,pos,null);
        try {
            retireAndCollect(retired);
            var mesh=new BuiltMesh();consumer.accept(mesh);
            assertEquals(1,mesh.frees);assertTrue(accepted.isEmpty());
            assertEquals(0,service.requeued,"A collected renderer must not requeue its position");
        } finally {VoxyPredictionBridge.meshAttemptFinished();borrowed.release();}
    }
    /** Mockito's own bookkeeping may hold a mock; reachability needs a plain instance with the same state. */
    private WeakReference<Object> usePlainContext() throws Exception {
        var unsafeField=sun.misc.Unsafe.class.getDeclaredField("theUnsafe");unsafeField.setAccessible(true);
        Object plain=((sun.misc.Unsafe)unsafeField.get(null)).allocateInstance(context.getClass());
        for(Field field:context.getClass().getDeclaredFields())if(!Modifier.isStatic(field.getModifiers())) {
            field.setAccessible(true);field.set(plain,field.get(context));
        }
        context=plain;
        set("self", new WeakReference<>(plain));
        worlds().put(engine,plain);
        return new WeakReference<>(plain);
    }
    private void retireAndCollect(WeakReference<Object> retired) throws Exception {
        VoxyPredictionBridge.renderClosed(new Renderer(engine));
        assertFalse(worlds().containsKey(engine));
        boolean originalEnabled=enabled,originalLayout=faceLayout;setup();enabled=originalEnabled;faceLayout=originalLayout;
        for(int attempt=0;attempt<100 && retired.get()!=null;attempt++) {System.gc();Thread.sleep(10);}
        assertNull(retired.get(),"A retired overlay context, its renderer and world must not stay reachable from build stamps");
    }
    public static final class QueueService {
        final Engine world;int requeued;
        QueueService(Engine world) {this.world=world;}
        public void enqueueTask(long position) {requeued++;}
    }
    public static final class BuiltMesh {
        int frees;
        public void free() {frees++;}
    }
    @Test void meshAcquisitionRecordsDemandEvenWithACachedSnapshotAndNoSubdivisionRequest() throws Exception {
        var requests=new ArrayList<Long>();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper) {return new long[32768];}
            public void requestMeshDetail(long position,VoxyPredictionBridge.RealColumn real) {requests.add(position);}
            public VoxyPredictionBridge.Retention retainSection(long bytes) {return ()->{};}
        });
        long bottom=VoxyPredictionBridge.position(0,64,1,0);
        var service=new MeshService(engine);
        ((Section)VoxyPredictionBridge.meshSection(service,bottom,null)).release();
        ((Section)VoxyPredictionBridge.meshSection(service,bottom,null)).release();
        assertEquals(List.of(bottom,bottom),requests,"Cached native leaves must renew evicted demand too");
        ((Section)VoxyPredictionBridge.compose(engine,bottom,null)).release();
        assertEquals(2,requests.size(),"Notification and border reads must not create mesh demand");
        VSSClientConfig.CONFIG.enablePrediction=false;
        assertNull(VoxyPredictionBridge.meshSection(service,bottom,null));
        assertEquals(2,requests.size());
        VoxyPredictionBridge.meshAttemptFinished();
    }
    public record ChildMesh(long position, byte children) {
        public static ChildMesh emptyWithChildren(long position, byte children) {
            return new ChildMesh(position, children);
        }
    }
    private Object tryAir(Object section, Class<?> mesh, long version) throws Exception {
        var stamps = VoxyPredictionBridge.class.getDeclaredField("SNAPSHOTS");
        stamps.setAccessible(true);
        var stamp = ((Map<?,?>)stamps.get(null)).get(section);
        var method = Arrays.stream(VoxyPredictionBridge.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("airMesh")).findFirst().orElseThrow();
        method.setAccessible(true);
        return method.invoke(null, mesh, context, pos, version, stamp);
    }
    @Test void onlyCurrentMergedAirCanBypassMeshingAndMustKeepNativeDescendants() throws Exception {
        versions().put(pos, new AtomicLong(7));
        var real = new Section(pos);
        real.children = (byte)0x82;
        var air = (Section)VoxyPredictionBridge.compose(engine, pos, real);
        try {
            assertEquals(new ChildMesh(pos, (byte)0x82), tryAir(air, ChildMesh.class, 7));
            assertNull(tryAir(air, ChildMesh.class, 8));
            assertNull(tryAir(air, EmptyMesh.class, 7), "empty(long) would erase child occupancy");
            assertNull(tryAir(real, ChildMesh.class, 7));
        } finally { air.release(); }
        versions().get(pos).incrementAndGet();
        var occupied = new Section(pos);
        occupied.data[32767] = 1L << 27;
        var mixed = (Section)VoxyPredictionBridge.compose(engine, pos, occupied);
        try {
            assertEquals(1L << 27, mixed.data[32767]);
            assertNull(tryAir(mixed, ChildMesh.class, 8));
        } finally { mixed.release(); }
    }
    public static final class MeshService {
        final Engine world;
        MeshService(Engine world) {this.world=world;}
    }
    @Test void publicationDuringDemandObservationCannotBeMistakenForAnAlreadyCheckedVersion() throws Exception {
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper) {return new long[32768];}
            public void requestMeshDetail(long position,VoxyPredictionBridge.RealColumn real) {
                try {
                    assertNotNull(versions().get(position),"Register the change token before checking missing samples");
                    versions().get(position).incrementAndGet(); // Publication races the observation.
                } catch(Exception e) {throw new AssertionError(e);}
            }
        });
        try {
            ((Section)VoxyPredictionBridge.meshSection(new MeshService(engine),pos,null)).release();
            var field=VoxyPredictionBridge.class.getDeclaredField("ACQUIRED");field.setAccessible(true);
            Object stamp=((ThreadLocal<?>)field.get(null)).get();
            var version=stamp.getClass().getDeclaredMethod("version");version.setAccessible(true);
            assertNotEquals(versions().get(pos).get(),version.invoke(stamp),
                    "The actual build must recheck demand when publication changed after the first observation");
        } finally {VoxyPredictionBridge.meshAttemptFinished();}
    }
    @Test void syntheticSnapshotIsForwardedOnceWithoutChangingItsVersion() throws Exception {
        Router router=new Router(3);
        Section snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,null);
        long version=versions().get(pos).get();
        VoxyPredictionBridge.forwardEvent(engine,router,snapshot,3);
        assertSame(snapshot,router.received,"An already-composed notification must keep its snapshot");
        assertEquals(1,reads.get()); assertEquals(version,versions().get(pos).get());
        assertEquals(0,snapshot.releases); snapshot.release();
    }
    @Test void waitingParentSuppressesGpuRetriesWithoutInventingANativeChildRequestAndPublicationWakesIt() throws Exception {
        var nodes=new Nodes(pos); set("refinementNodes",nodes);
        var ready=new AtomicBoolean(); var requests=new AtomicInteger();
        set("source",detailSource(ready,requests));
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,null);
        VoxyPredictionBridge.requestDetail(nodes,pos);
        assertFalse(VoxyPredictionBridge.allowSubdivision(nodes,3));
        assertFalse(nodes.nodeData.inFlight); assertEquals(1,nodes.invalidations);
        assertEquals(2,requests.get()); assertEquals(0,snapshot.releases);
        long address=org.lwjgl.system.MemoryUtil.nmemAlloc(16);
        try {
            writeNode(address,pos,0x10123456,0x34ffffff);
            VoxyPredictionBridge.writeSubdivisionState(nodes,address);
            assertEquals(0x12123456,org.lwjgl.system.MemoryUtil.memGetInt(address+8),
                    "Waiting uses its own bit and leaves the native request bit clear for cleaning");
            assertEquals(0x34ffffff,org.lwjgl.system.MemoryUtil.memGetInt(address+12));
            assertFalse(VoxyPredictionBridge.requestDetail(nodes,pos),"Readback duplicates must not spin a new request");
            assertFalse(nodes.nodeData.inFlight);
            ready.set(true);
            VoxyPredictionBridge.resumeSubdivision(nodes,pos);
            assertEquals(1,nodes.subdivisions);assertTrue(nodes.nodeData.inFlight);
            assertEquals(2,nodes.invalidations);
            writeNode(address,pos,0x10123456,0x34ffffff);
            VoxyPredictionBridge.writeSubdivisionState(nodes,address);
            assertEquals(0x10123456,org.lwjgl.system.MemoryUtil.memGetInt(address+8));
            VoxyPredictionBridge.resumeSubdivision(nodes,pos);
            assertEquals(1,nodes.subdivisions,"Repeated publication must not restart a completed wait");
        } finally { org.lwjgl.system.MemoryUtil.nmemFree(address); }
        snapshot.release();
    }
    @Test void emptyNonRootWaitsWithoutRepeatingSourceDemandAndChildPublicationResumesIt() throws Exception {
        var nodes=new Nodes(pos);set("refinementNodes",nodes);nodes.nodeData.children=0;
        var requests=new AtomicInteger();set("source",detailSource(new AtomicBoolean(true),requests));
        nodes.processRequest(pos);
        assertEquals(0,nodes.subdivisions);assertFalse(nodes.nodeData.inFlight);
        int observed=requests.get();
        for(int retry=0;retry<1000;retry++) assertFalse(VoxyPredictionBridge.requestDetail(nodes,pos));
        var flight = (Map<?, ?>) ((VoxyPublicationFeedback) get("feedback")).snapshot().get("inFlight");
        assertEquals(1L, ((Map<?, ?>) flight.get("occupancy")).get("emptyNonRootWaits"));
        assertEquals(observed,requests.get(),"A known empty node must not repeatedly resubmit identical demand");
        VoxyPredictionBridge.resumeSubdivision(nodes,pos);assertEquals(0,nodes.subdivisions);
        nodes.nodeData.children=(byte)128;
        VoxyPredictionBridge.resumeSubdivision(nodes,pos);
        assertEquals(1,nodes.subdivisions);assertTrue(nodes.nodeData.inFlight);
        assertEquals(0,((VoxySubdivisionWaiters)get("subdivisionWaiters")).size());
    }
    @Test void emptyOccupancyCannotSuppressReadmissionOfMissingOrEvictedSamples() throws Exception {
        var nodes=new Nodes(pos);set("refinementNodes",nodes);nodes.nodeData.children=0;
        var ready=new AtomicBoolean();var requests=new AtomicInteger();set("source",detailSource(ready,requests));
        nodes.processRequest(pos);assertEquals(0,nodes.subdivisions);
        var waits=(VoxySubdivisionWaiters)get("subdivisionWaiters");assertTrue(waits.needsSamples(pos));
        int before=requests.get();
        assertFalse(VoxyPredictionBridge.requestDetail(nodes,pos));
        assertTrue(requests.get()>before,"Missing sample demand must be readmitted while native occupancy is empty");
        ready.set(true);assertFalse(VoxyPredictionBridge.requestDetail(nodes,pos));assertFalse(waits.needsSamples(pos));
        before=requests.get();
        for(int n=0;n<1000;n++)assertFalse(VoxyPredictionBridge.requestDetail(nodes,pos));
        assertEquals(before,requests.get());
        nodes.nodeData.children=1;VoxyPredictionBridge.resumeSubdivision(nodes,pos);
        assertEquals(1,nodes.subdivisions);assertEquals(0,waits.size());
    }
    @Test void emptyTopLevelExpansionIsAllowedAndDisabledPredictionReleasesEmptyWaits() throws Exception {
        var nodes=new Nodes(pos);set("refinementNodes",nodes);nodes.nodeData.children=0;
        nodes.topLevelNodes.add(pos);nodes.processRequest(pos);assertEquals(1,nodes.subdivisions);
        nodes.topLevelNodes.clear();nodes.processRequest(pos);assertEquals(1,nodes.subdivisions);
        VSSClientConfig.CONFIG.enablePrediction=false;
        assertTrue(VoxyPredictionBridge.requestDetail(nodes,pos));
        assertEquals(0,((VoxySubdivisionWaiters)get("subdivisionWaiters")).size());
        VSSClientConfig.CONFIG.enablePrediction=true;
        nodes.processRequest(pos);VoxyPredictionBridge.forgetSubdivision(nodes,pos);
        assertEquals(0,((VoxySubdivisionWaiters)get("subdivisionWaiters")).size());
    }
    private static void writeNode(long address,long pos,int mesh,int children) {
        org.lwjgl.system.MemoryUtil.memPutInt(address,(int)(pos>>>32));
        org.lwjgl.system.MemoryUtil.memPutInt(address+4,(int)pos);
        org.lwjgl.system.MemoryUtil.memPutInt(address+8,mesh);
        org.lwjgl.system.MemoryUtil.memPutInt(address+12,children);
    }
    @Test void fiftyUnavailableCoarseParentsCannotConsumeTheNextFramesRequestSlotsAgain() throws Exception {
        var nodes=new Nodes(pos);set("refinementNodes",nodes);
        var requests=new AtomicInteger();set("source",detailSource(new AtomicBoolean(),requests));
        @SuppressWarnings("unchecked") var predicted=(Set<Long>)get("predictionOnly");
        long[] addresses=new long[51];
        try {
            for(int i=0;i<addresses.length;i++) {
                long p=VoxyPredictionBridge.position(i<50?4:1,i,0,0);
                predicted.add(p);nodes.nodeData.position=p;nodes.nodeData.inFlight=true;
                addresses[i]=org.lwjgl.system.MemoryUtil.nmemAlloc(16);
                if(i<50)assertFalse(VoxyPredictionBridge.allowSubdivision(nodes,3));
                writeNode(addresses[i],p,123,0xffffff);
                VoxyPredictionBridge.writeSubdivisionState(nodes,addresses[i]);
            }
            int slots=50,nearRequests=0;
            for(int i=0;i<addresses.length&&slots>0;i++)
                if((org.lwjgl.system.MemoryUtil.memGetInt(addresses[i]+8)&3<<24)==0) {
                    slots--;if(i==50)nearRequests++;
                }
            assertEquals(1,nearRequests,"The following LOD1 request must get a slot after the first coarse batch waits");
            assertEquals(49,slots);
        } finally {for(long address:addresses)if(address!=0)org.lwjgl.system.MemoryUtil.nmemFree(address);}
    }
    @Test void unrelatedPublicationDoesNotWakeAWaitAndDisabledPredictionOrNativeDataReleasesIt() throws Exception {
        var nodes=new Nodes(pos);set("refinementNodes",nodes);
        set("source",detailSource(new AtomicBoolean(),new AtomicInteger()));
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,null);
        assertFalse(VoxyPredictionBridge.allowSubdivision(nodes,3));
        VoxyPredictionBridge.resumeSubdivision(nodes,VoxyPredictionBridge.position(2,100,0,0));
        assertEquals(0,nodes.subdivisions);
        VSSClientConfig.CONFIG.enablePrediction=false;
        VoxyPredictionBridge.resumeSubdivision(nodes,pos);
        assertEquals(1,nodes.subdivisions);
        VSSClientConfig.CONFIG.enablePrediction=true;nodes.nodeData.inFlight=true;
        assertFalse(VoxyPredictionBridge.allowSubdivision(nodes,3));
        @SuppressWarnings("unchecked") var predictionOnly=(Set<Long>)get("predictionOnly");predictionOnly.remove(pos);
        VoxyPredictionBridge.resumeSubdivision(nodes,pos);
        assertEquals(2,nodes.subdivisions,"Native takeover must not wait for synthetic detail");
        snapshot.release();
    }
    @Test void recycledNodeIdsAndWorldCloseCannotKeepAnOldGpuWaitFlag() throws Exception {
        var nodes=new Nodes(pos);set("refinementNodes",nodes);
        set("source",detailSource(new AtomicBoolean(),new AtomicInteger()));
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,null);
        assertFalse(VoxyPredictionBridge.allowSubdivision(nodes,3));
        long address=org.lwjgl.system.MemoryUtil.nmemAlloc(16);
        try {
            long other=VoxyPredictionBridge.position(1,-12,-1,7);
            writeNode(address,other,123,0xffffff);VoxyPredictionBridge.writeSubdivisionState(nodes,address);
            assertEquals(123,org.lwjgl.system.MemoryUtil.memGetInt(address+8));
            VoxyPredictionBridge.forgetSubdivision(nodes,pos);
            writeNode(address,pos,123,0xffffff);VoxyPredictionBridge.writeSubdivisionState(nodes,address);
            assertEquals(123,org.lwjgl.system.MemoryUtil.memGetInt(address+8));
            nodes.nodeData.inFlight=true;assertFalse(VoxyPredictionBridge.allowSubdivision(nodes,3));
            var close=context.getClass().getDeclaredMethod("close");close.setAccessible(true);close.invoke(context);
            VoxyPredictionBridge.writeSubdivisionState(nodes,address);
            assertEquals(123,org.lwjgl.system.MemoryUtil.memGetInt(address+8));
        } finally {org.lwjgl.system.MemoryUtil.nmemFree(address);snapshot.release();}
    }
    @Test void unknownTraversalLayoutKeepsOrdinaryRetriesWithoutInstallingAWaitFlag() throws Exception {
        var shader=VoxyPredictionBridge.class.getDeclaredField("subdivisionShaderReady");shader.setAccessible(true);
        boolean before=shader.getBoolean(null);shader.setBoolean(null,false);
        long address=org.lwjgl.system.MemoryUtil.nmemAlloc(16);
        Section snapshot=null;
        try {
            String unknown="void submitRequest(inout OtherNode node) {}";
            assertEquals(unknown,VoxyPredictionBridge.patchSubdivisionRequests("voxy:lod/hierarchical/traversal_dev.comp",unknown));
            assertFalse(shader.getBoolean(null));
            var nodes=new Nodes(pos);set("refinementNodes",nodes);
            set("source",detailSource(new AtomicBoolean(),new AtomicInteger()));
            snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,null);
            assertFalse(VoxyPredictionBridge.allowSubdivision(nodes,3));
            assertFalse(nodes.nodeData.inFlight);assertEquals(1,nodes.invalidations);
            writeNode(address,pos,123,0xffffff);VoxyPredictionBridge.writeSubdivisionState(nodes,address);
            assertEquals(123,org.lwjgl.system.MemoryUtil.memGetInt(address+8));
            assertTrue(VoxyPredictionBridge.requestDetail(nodes,pos),"Unpatched traversal must retain native retries");
        } finally {
            shader.setBoolean(null,before);org.lwjgl.system.MemoryUtil.nmemFree(address);
            if(snapshot!=null)snapshot.release();
        }
    }
    @Test void missingLastHeightKeepsPredictionEvenWithAllChildrenPresent() throws Exception {
        var coverage=VoxyRealCoverage.of(engine);
        for(int x=0;x<8;x++)for(int z=0;z<8;z++)for(int y=0;y<8;y++)
            if(x!=7 || y!=7 || z!=7)coverage.mark(x,y,z);
        set("source",(VoxyPredictionBridge.Source)(position,mapper)->{
            long[] data=new long[32768];Arrays.fill(data,3L<<27);return data;
        });
        var real=new Section(pos); real.children=(byte)255;
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,real);
        assertNotSame(real,snapshot);
        assertEquals(0,real.references);
        assertEquals(0,snapshot.data[0]);
        assertEquals(3L<<27,snapshot.data[32767]);
        snapshot.release();
    }

    @Test void completeCoverageStillRepairsMissingNativeChildBits() {
        var coverage=VoxyRealCoverage.of(engine);
        for(int x=0;x<8;x++)for(int z=0;z<8;z++)for(int y=0;y<8;y++)coverage.mark(x,y,z);
        var real=new Section(pos); real.children=127; real.data[32767]=2L<<27;
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,real);
        assertNotSame(real,snapshot);
        assertEquals(0,real.references);
        assertEquals((byte)255,snapshot.children);
        snapshot.release();
    }

    @Test void residentCoverageOnlyFiltersPredictedSurfaceEdits() throws Exception {
        set("keyPublication", true);
        set("skyLight", 15);
        var source = (VoxyPredictionBridge.Source) get("source");
        var coverage = VoxyRealCoverage.of(engine);
        for (int x = -2; x < 4; x++) for (int y = -2; y < 4; y++) for (int z = -2; z < 4; z++)
            coverage.mark(x, y, z);
        long key = VoxyPredictionBridge.position(0, 0, 0, 0);
        var token = new VoxyFaceDependencies(1234);
        versions().put(key, token);
        token.begin(1234);
        token.commit(1234, 63, true);
        VoxyPredictionBridge.surfaceChanged(source, -16, -16, -16, 32, 32, 32, p -> true);
        assertEquals(1234, token.get());
        assertTrue(((Set<?>) get("dirty")).isEmpty());
        VoxyPredictionBridge.realSectionCommitted(engine, 0, 0, 0);
        assertFalse(token.hasCoveredMesh());
        assertTrue(((Set<?>) get("dirty")).contains(key));

        token.set(2345);
        token.begin(2345);
        token.commit(2345, 63, true);
        VoxyPredictionBridge.horizonChanged(source, -16, -16, -16, 32, 32, 32, p -> true);
        assertFalse(token.hasCoveredMesh());
        token.set(3456);
        token.begin(3456);
        token.commit(3456, 63, true);
        set("skyLight", 0);
        VoxyPredictionBridge.surfaceChanged(source, -16, -16, -16, 32, 32, 32, p -> true);
        assertFalse(token.hasCoveredMesh());
    }

    @Test void fullyCoveredNativeSectionSkipsPredictionAndHandsBackItsReference() {
        var coverage=VoxyRealCoverage.of(engine);
        for(int x=0;x<8;x++)for(int z=0;z<8;z++)for(int y=0;y<8;y++)coverage.mark(x,y,z);
        var real=new Section(pos);
        real.children=(byte)255;
        assertSame(real,VoxyPredictionBridge.compose(engine,pos,real));
        assertEquals(0,reads.get());
        assertEquals(1,real.references);
        real.release();
    }

    @Test void mixedNativeGeometryAndDisabledPredictionNeverWaitForSyntheticDetail() throws Exception {
        var nodes=new Nodes(pos); set("refinementNodes",nodes);
        var requests=new AtomicInteger();set("source",detailSource(new AtomicBoolean(),requests));
        var real=new Section(pos);real.data[0]=2L<<27;
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,real);
        assertTrue(VoxyPredictionBridge.allowSubdivision(nodes,3));
        assertTrue(nodes.nodeData.inFlight); assertEquals(0,nodes.invalidations);
        VSSClientConfig.CONFIG.enablePrediction=false;
        int before=requests.get();
        assertTrue(VoxyPredictionBridge.allowSubdivision(nodes,3));
        VoxyPredictionBridge.requestDetail(nodes,pos);
        assertEquals(before,requests.get()); snapshot.release();
    }
    private static VoxyPredictionBridge.Source detailSource(AtomicBoolean ready,AtomicInteger requests) {
        return new VoxyPredictionBridge.Source() {
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper) {
                long[] data=new long[32768];Arrays.fill(data,1L<<27);return data;
            }
            public boolean requestDetail(long position,VoxyPredictionBridge.RealColumn real) {
                requests.incrementAndGet();return ready.get();
            }
        };
    }
    public static final class Nodes {
        final Store nodeData;
        final Set<Long> topLevelNodes = new HashSet<>();
        final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap activeSectionMap=new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        int invalidations,subdivisions;
        Nodes(long position){nodeData=new Store(position);activeSectionMap.defaultReturnValue(-1);activeSectionMap.put(position,3);}
        public void processRequest(long position) {
            if(!VoxyPredictionBridge.requestDetail(this,position))return;
            if(activeSectionMap.get(position)==-1)return;
            nodeData.inFlight=true;
            if(VoxyPredictionBridge.allowSubdivision(this,3))subdivisions++;
        }
        private void invalidateNode(int node){assertEquals(3,node);invalidations++;}
    }
    public static final class Store {
        long position;boolean inFlight=true;byte children=(byte)255;
        public byte getNodeChildExistence(int node) { return children; }
        Store(long position){this.position=position;}
        public long nodePosition(int node){assertEquals(3,node);return position;}
        public void unmarkRequestInFlight(int node){assertEquals(3,node);inFlight=false;}
    }
    @Test void unobservedRealEventsDoNotCreatePredictionSnapshotsOrRetainSectionVersions() throws Exception {
        Router router=new Router(0); Section real=new Section(pos);
        VoxyPredictionBridge.forwardEvent(engine,router,real,3);
        assertSame(real,router.received); assertEquals(0,reads.get()); assertTrue(versions().isEmpty());
        assertEquals(0,engine.acquires); assertEquals(0,real.releases);
    }
    @Test void observedRealEventsComposeAndAdvanceTheVersion() throws Exception {
        Router router=new Router(3); Section real=new Section(pos);
        versions().put(pos,new AtomicLong(-1));
        VoxyPredictionBridge.forwardEvent(engine,router,real,3);
        assertNotSame(real,router.received); assertEquals(1,reads.get());
        assertTrue(versions().get(pos).get()>-1); assertEquals(1,router.received.releases);
        assertEquals(0,real.releases,"The real event section is borrowed");
    }
    @Test void regionRefreshDoesNotBroadcastTheSameUpdateToSixNeighborsAgain() throws Exception {
        versions().put(pos,new AtomicLong(1));
        VoxyPredictionBridge.changed((VoxyPredictionBridge.Source)get("source"),-16,-16,48,48);
        var flush=context.getClass().getDeclaredMethod("flushUpdates");flush.setAccessible(true);flush.invoke(context);
        assertTrue(engine.event.await(5,TimeUnit.SECONDS));
        // worldEvent has synchronously run the event hook before completing the latch.
        assertEquals(0,engine.neighborMask); assertEquals(1,reads.get());
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
        AtomicBoolean scheduled=(AtomicBoolean)get("scheduled");
        while(scheduled.get()&&System.nanoTime()<deadline)Thread.sleep(1);
        assertFalse(scheduled.get());
    }
    @Test void finalComposedContentSkipsUnchangedUpdatesButKeepsFacesOccupancyDeletionAndRealTakeover() throws Exception {
        var data=new long[32768];data[0]=1L<<27;
        var faceValue=new AtomicLong();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m){return data.clone();}
            public boolean compareNotificationFaces(){return true;}
            public boolean copyFace(long p,VoxyPredictionBridge.Mapper m,int face,long[] target) {
                Arrays.fill(target,faceValue.get());return true;
            }
        });
        versions().put(pos,new AtomicLong(1));
        publishNotification();assertEquals(1,engine.events.get());assertEquals(3,engine.flags);
        for(int i=0;i<5;i++)publishNotification();
        assertEquals(1,engine.events.get(),"Duplicate composed blocks, occupancy and neighbor faces must settle");
        assertEquals(0,((Map<?,?>)get("cachedSections")).size(),"One-shot notifications must not evict the mesh snapshot working set");
        data[0]=2L<<27;publishNotification();assertEquals(2,engine.events.get());assertEquals(1,engine.flags);
        faceValue.set(3L<<27);publishNotification();assertEquals(3,engine.events.get());assertEquals(1,engine.flags,"A neighbor-only border change must remesh the center");
        data[16]=1L<<27;publishNotification();assertEquals(4,engine.events.get());assertEquals(3,engine.flags,"A new octant must deliver child occupancy too");
        Arrays.fill(data,0);publishNotification();assertEquals(5,engine.events.get());assertEquals(3,engine.flags,"Removing all blocks must withdraw child occupancy");
        var real=new Section(pos);real.data[0]=7L<<27;engine.real=real;
        publishNotification();assertEquals(6,engine.events.get());assertEquals(7L<<27,engine.lastEvent.data[0]);
        publishNotification();assertEquals(6,engine.events.get());
        VoxyPredictionBridge.forwardEvent(engine,new Router(3),real,3);
        publishNotification();assertEquals(7,engine.events.get(),"An external real event revokes comparison evidence");
    }
    private void publishNotification() throws Exception {
        VoxyPredictionBridge.changed((VoxyPredictionBridge.Source)get("source"),-16,-16,48,48);
        flush();drainUpdates();
    }
    @Test void identicalPredictionInputsSkipCompositionButNativeEventsAndRealAirRevokeEvidence() throws Exception {
        var data=new long[32768];data[0]=1L<<27;
        var revision=new AtomicLong();var centers=new AtomicInteger();var faces=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m){centers.incrementAndGet();return data.clone();}
            public Object notificationIdentity(long p,VoxyPredictionBridge.Mapper m){return revision.get();}
            public boolean compareNotificationFaces(){return true;}
            public boolean copyFace(long p,VoxyPredictionBridge.Mapper m,int f,long[] target){faces.incrementAndGet();Arrays.fill(target,0);return true;}
        });
        versions().put(pos,new AtomicLong(1));
        publishNotification();
        int nativeReads=engine.acquires;
        for(int i=0;i<24;i++)publishNotification();
        assertEquals(1,centers.get());assertEquals(6,faces.get());assertEquals(nativeReads,engine.acquires);
        assertEquals(1,engine.events.get());
        data[0]=2L<<27;revision.incrementAndGet();publishNotification();
        assertEquals(2,centers.get());assertEquals(2,engine.events.get());
        var real=new Section(pos);real.data[0]=7L<<27;engine.real=real;
        VoxyPredictionBridge.forwardEvent(engine,new Router(0),real,3);
        publishNotification();assertEquals(7L<<27,engine.lastEvent.data[0]);assertEquals(3,engine.events.get());
        var settled=context.getClass().getDeclaredMethod("revokeInput",long.class);settled.setAccessible(true);settled.invoke(context,pos);
        publishNotification();assertEquals(4,centers.get(),"Real-column authority changes require fresh composition even with identical prediction");
    }
    @Test void nativeEventDuringEvidenceReadCannotSkipAnUpdateUsingAnOldIdentity() throws Exception {
        var race=new AtomicBoolean();var centers=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m){centers.incrementAndGet();return new long[32768];}
            public Object notificationIdentity(long p,VoxyPredictionBridge.Mapper m) {
                if(race.compareAndSet(true,false))try {
                    VoxyPredictionBridge.forwardEvent(engine,new Router(0),new Section(pos),1);
                }
                catch(Exception e){throw new AssertionError(e);}
                return 1;
            }
        });
        versions().put(pos,new AtomicLong(1));publishNotification();
        race.set(true);publishNotification();
        flush();drainUpdates();
        assertEquals(2,centers.get());
    }
    @Test void continuousUnrelatedNativeEventsDoNotHoldPredictionDeliveryBehindAGlobalQuietPeriod() throws Exception {
        var data=new long[32768];data[0]=1L<<27;
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m){return data.clone();}
            public Object notificationIdentity(long p,VoxyPredictionBridge.Mapper m) {
                VoxyPredictionBridge.forwardEvent(engine,new Router(0),new Section(VoxyPredictionBridge.position(2,100,0,100)),1);
                return data[0];
            }
        });
        versions().put(pos,new AtomicLong(1));
        for(int i=1;i<=8;i++) {
            data[0]=(long)i<<27;publishNotification();
            assertEquals(i,engine.events.get());
        }
    }
    @Test void distantNativeEventsPreserveReuseButEachNeighborRevokesIt() throws Exception {
        var centers=new AtomicInteger();var probes=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m){centers.incrementAndGet();return new long[32768];}
            public Object notificationIdentity(long p,VoxyPredictionBridge.Mapper m){probes.incrementAndGet();return 1;}
        });
        versions().put(pos,new AtomicLong(1));publishNotification();
        assertEquals(1,probes.get(),"First publication only records evidence after composition");
        for(int i=0;i<10;i++) {
            VoxyPredictionBridge.forwardEvent(engine,new Router(0),new Section(VoxyPredictionBridge.position(2,100+i,0,100)),1);
            publishNotification();
        }
        assertEquals(1,centers.get(),"Unrelated native ingest must preserve reuse");
        assertEquals(1,versions().size(),"Distant ingest must not retain unobserved sections");
        int lod=VoxyPredictionBridge.level(pos),sx=VoxyPredictionBridge.x(pos),sy=VoxyPredictionBridge.y(pos),sz=VoxyPredictionBridge.z(pos);
        VoxyPredictionBridge.forwardEvent(engine,new Router(0),new Section(VoxyPredictionBridge.position(lod,sx+1,sy,sz)),2);
        publishNotification();assertEquals(1,centers.get(),"Neighbor child occupancy cannot change the center's border voxels");
        for(int face=0;face<6;face++) {
            long neighbor=VoxyPredictionBridge.position(lod,sx+(face==0?-1:face==1?1:0),
                    sy+(face==2?-1:face==3?1:0),sz+(face==4?-1:face==5?1:0));
            VoxyPredictionBridge.forwardEvent(engine,new Router(0),new Section(neighbor),1);
            flush();drainUpdates();
            assertEquals(face+2,centers.get(),"Every changed neighbor must revoke the center's reuse");
            publishNotification();assertEquals(face+2,centers.get());
        }
    }
    @Test void nativeInteriorChangesKeepNeighborEvidenceButEachChangedBorderRevokesIt() throws Exception {
        var centers=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m){centers.incrementAndGet();return new long[32768];}
            public Object notificationIdentity(long p,VoxyPredictionBridge.Mapper m){return 1;}
            public boolean compareNotificationFaces(){return true;}
            public boolean copyFace(long p,VoxyPredictionBridge.Mapper m,int f,long[] target){Arrays.fill(target,0);return true;}
        });
        versions().put(pos,new AtomicLong(1));publishNotification();
        for(int face=0;face<6;face++) {
            int sx=face==0?-1:face==1?1:0,sy=face==2?-1:face==3?1:0,sz=face==4?-1:face==5?1:0;
            var real=new Section(VoxyPredictionBridge.position(2,sx,sy,sz));
            int baseline=centers.get();long version=versions().get(pos).get();
            for(int i=0;i<20;i++) {
                real.data[16<<10|16<<5|16]=(long)(i+1)<<27;
                VoxyPredictionBridge.forwardEvent(engine,new Router(0),real,1);flush();drainUpdates();
            }
            assertEquals(baseline,centers.get());assertEquals(version,versions().get(pos).get());
            real.data[VoxyFaceData.index(face^1,10)]=2L<<27;
            VoxyPredictionBridge.forwardEvent(engine,new Router(0),real,1);flush();drainUpdates();
            assertEquals(baseline+1,centers.get(),"Changed border must invalidate its consumer: face "+face);
            assertTrue(versions().get(pos).get()!=version);
            // Fixture raw reads return air, so another border change must be tested again.
        }
        System.out.println("NEIGHBOR_REPAIR_REPLAY unchangedNativeEvents=120 extraCompositions=0 changedFaces=6 compositions=6");
    }
    @Test void realColumnSettlementRevokesOnlyIntersectingEvidence() throws Exception {
        var centers=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m){centers.incrementAndGet();return new long[32768];}
            public Object notificationIdentity(long p,VoxyPredictionBridge.Mapper m){return 1;}
        });
        versions().put(pos,new AtomicLong(1));publishNotification();
        try(var compat=mockStatic(VoxyCompat.class)) {
            compat.when(()->VoxyCompat.confirmedPredictionColumn(engine,100,100)).thenReturn(true);
            VoxyPredictionBridge.realColumnSettled(100,100);
        }
        publishNotification();assertEquals(1,centers.get());
        try(var compat=mockStatic(VoxyCompat.class)) {
            compat.when(()->VoxyCompat.confirmedPredictionColumn(engine,0,0)).thenReturn(true);
            VoxyPredictionBridge.realColumnSettled(0,0);
        }
        flush();drainUpdates();assertEquals(2,centers.get(),"Authoritative real air requires fresh local composition");
    }
    @Test void maskedPublicationsKeepCoveredVersionsAndStillInvalidateContributingSections() throws Exception {
        long adjacent=VoxyPredictionBridge.position(0,1,0,0);
        versions().put(pos,new AtomicLong(1));versions().put(adjacent,new AtomicLong(1));
        VoxyPredictionBridge.changed((VoxyPredictionBridge.Source)get("source"),-16,-16,-16,80,80,80,p->p==adjacent);
        assertEquals(1,versions().get(pos).get());assertTrue(versions().get(adjacent).get()>1);
        @SuppressWarnings("unchecked") var dirty=(Set<Long>)get("dirty");
        assertFalse(dirty.contains(pos));assertTrue(dirty.contains(adjacent));assertEquals(0,reads.get());
    }
    @Test void publicationsBeforeAFrameInvalidateImmediatelyAndDeliverOnlyTheLatestNotification() throws Exception {
        versions().put(pos,new AtomicLong(1));
        for(int update=0;update<40;update++)
            VoxyPredictionBridge.changed((VoxyPredictionBridge.Source)get("source"),-16,-16,48,48);
        assertEquals(0,reads.get(),"Publications must not eagerly reconstruct the same section repeatedly");
        assertTrue(versions().get(pos).get()>1);
        assertTrue(VoxyPredictionBridge.notificationsPending(net.minecraft.world.level.Level.OVERWORLD,0,0,1,1));
        var flush=context.getClass().getDeclaredMethod("flushUpdates");flush.setAccessible(true);flush.invoke(context);
        assertTrue(engine.event.await(5,TimeUnit.SECONDS));assertEquals(1,reads.get());
    }
    @Test void terrainAndVegetationShareTheNativeRequestUntilLatestCommit() throws Exception {
        var node = new LazyNode();
        set("refinementNodes", node);
        set("keyPublication", true);
        var block = new AtomicLong(1L << 27);
        VoxyPredictionBridge.Source source = (position, mapper) -> {
            long[] data = new long[32768];
            data[0] = block.get();
            return data;
        };
        set("source", source);
        versions().put(pos, new AtomicLong(1));
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        flush(); drainUpdates();
        assertEquals(List.of(pos), engine.router.remeshes);
        var service = new QueueService(engine);
        var accepted = new ArrayList<Object>();
        var consumer = VoxyPredictionBridge.meshConsumer(service, accepted::add);
        var section = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
        var old = new LazyMesh(section.children);
        section.release();
        block.set(9L << 27);
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        flush(); drainUpdates();
        assertEquals(List.of(pos), engine.router.remeshes);
        assertEquals(List.of(pos, pos), engine.geometryCache.cleared);
        var feedback = (VoxyPublicationFeedback) get("feedback");
        assertTrue(feedback.pending(0, 0, 1, 1));
        var duplicate = new LazyMesh(section.children);
        try {
            consumer.accept(old);
            consumer.accept(duplicate);
        } finally { VoxyPredictionBridge.meshAttemptFinished(); }
        assertEquals(1, old.frees);
        assertEquals(1, duplicate.frees);
        assertEquals(1, service.requeued);
        assertEquals(1L, ((Map<?, ?>) feedback.snapshot().get("inFlight")).get("staleCoalesced"));
        assertTrue(accepted.isEmpty());
        section = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
        assertEquals(block.get(), section.data[0]);
        var latest = new LazyMesh(section.children);
        section.release();
        try { consumer.accept(latest); }
        finally { VoxyPredictionBridge.meshAttemptFinished(); }
        VoxyPredictionBridge.commitMesh(node, latest, () -> { });
        assertEquals(List.of(latest), accepted);
        assertFalse(feedback.pending(0, 0, 1, 1));
        assertFalse(feedback.due(Long.MAX_VALUE));
    }

    @Test void editBetweenClaimAndDispatchDoesNotCreatePhantomTimeoutRemesh() throws Exception {
        set("keyPublication", true);
        set("dirty", new VoxyPendingSections());
        var source = (VoxyPredictionBridge.Source) get("source");
        versions().put(pos, new AtomicLong(1));
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        // First interest read is invalidateUnwatched, after poll but before publishByKey.
        engine.router.beforeInterest = () -> VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        flush(); drainUpdates();
        var feedback = (VoxyPublicationFeedback) get("feedback");
        assertEquals(List.of(pos), engine.router.remeshes);
        assertEquals(List.of(pos), engine.geometryCache.cleared);
        assertFalse(feedback.pending(0, 0, 1, 1));
        var expired = new VoxyPendingSections();
        feedback.expire(System.nanoTime() + VoxyPublicationFeedback.REMESH_TIMEOUT, expired);
        assertTrue(expired.isEmpty(), "A covered edit must not force a second native build");
    }

    @Test void claimedEditStillRetriesWhenNativeCacheInvalidationFails() throws Exception {
        set("keyPublication", true);
        set("dirty", new VoxyPendingSections());
        var source = (VoxyPredictionBridge.Source) get("source");
        versions().put(pos, new AtomicLong(1));
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        engine.geometryCache.failOnce = true;
        engine.router.beforeInterest = () -> VoxyPredictionBridge.realSectionCommitted(engine, 0, 0, 0);
        flush(); drainUpdates();
        assertEquals(List.of(pos), engine.router.remeshes);
        assertEquals(List.of(pos), engine.geometryCache.cleared);
        assertEquals(1L, ((VoxyPublicationFeedback) get("feedback")).snapshot().get("retries"));
    }

    @Test void editsDuringNativeDispatchStillHaveAFinalRefreshAndRealEditsBypassIt() throws Exception {
        set("keyPublication", true);
        set("dirty", new VoxyPendingSections());
        var source = (VoxyPredictionBridge.Source) get("source");
        versions().put(pos, new AtomicLong(1));
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        engine.router.afterRemesh = () -> VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        flush(); drainUpdates();
        var feedback = (VoxyPublicationFeedback) get("feedback");
        assertTrue(feedback.pending(0, 0, 1, 1));
        VoxyPredictionBridge.realSectionCommitted(engine, 0, 0, 0);
        flush(); drainUpdates();
        assertEquals(List.of(pos, pos), engine.router.remeshes);
        assertFalse(feedback.pending(0, 0, 1, 1));
    }

    @Test void failedCacheInvalidationDoesNotMergeAwayTheRetry() throws Exception {
        set("keyPublication", true);
        var source = (VoxyPredictionBridge.Source) get("source");
        versions().put(pos, new AtomicLong(1));
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        flush(); drainUpdates();
        engine.geometryCache.failOnce = true;
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        flush(); drainUpdates();
        assertEquals(List.of(pos, pos), engine.router.remeshes);
        var feedback = (VoxyPublicationFeedback) get("feedback");
        assertEquals(1L, feedback.snapshot().get("retries"));
        assertFalse(feedback.pending(0, 0, 1, 1));
        VSSClientConfig.CONFIG.enablePrediction = false;
        VoxyPredictionBridge.updatePredictionState();
        drainUpdates();
        assertTrue(engine.withdrawn.contains(pos));
        assertEquals(0, feedback.snapshot().get("pendingCommitSamples"));
    }

    @Test void missingCallbackReissuesOnlyDeferredEditsAndNeverExtendsTheirDeadline() {
        var feedback = new VoxyPublicationFeedback();
        var dirty = new VoxyPendingSections();
        long deadline = 100 + VoxyPublicationFeedback.REMESH_TIMEOUT;
        feedback.remesh(pos, 100);
        feedback.remesh(pos + 1, 101);
        assertTrue(feedback.merge(pos, 105));
        assertTrue(feedback.merge(pos, deadline - 1));
        feedback.expire(deadline - 1, dirty);
        assertTrue(dirty.isEmpty());
        feedback.expire(deadline, dirty);
        assertEquals(Set.of(pos), dirty);
        dirty.clear();
        feedback.remesh(pos, deadline + 1);
        feedback.expire(3 * deadline, dirty);
        assertTrue(dirty.isEmpty(), "No new content: no perpetual remesh loop");
        feedback.remesh(pos, 4 * deadline);
        assertTrue(feedback.merge(pos, 4 * deadline + 1));
        feedback.resetPending();
        feedback.expire(6 * deadline, dirty);
        assertTrue(dirty.isEmpty());
        assertFalse(feedback.pending(0, 0, 1, 1));
    }

    private void commitRequest(VoxyPredictionBridge.NodeCommit node, byte mask, Runnable nativeCommit) throws Exception {
        set("refinementNodes", node);
        set("keyPublication", true);
        versions().put(pos, new AtomicLong(1));
        var service = new QueueService(engine);
        var consumer = VoxyPredictionBridge.meshConsumer(service,
                mesh -> VoxyPredictionBridge.commitMesh(node, mesh, nativeCommit));
        try {
            var section = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
            try { consumer.accept(new LazyMesh(mask)); }
            finally { section.release(); }
        } finally { VoxyPredictionBridge.meshAttemptFinished(); }
    }

    @Test void pendingRequestConsumingEmptyMaskNeedsNoDuplicateNotification() throws Exception {
        var node = new RequestNode();
        commitRequest(node, (byte) 0, () -> {
            assertNull(node.mask);
            node.mask = (byte) 0; // Native copies an unset slot while waiting for siblings.
        });
        assertEquals(Byte.valueOf((byte) 0), node.mask);
        assertTrue(node.masks.isEmpty());
    }

    @Test void finalSiblingUsesCorrectedMaskBeforeNativeFinish() throws Exception {
        var node = new RequestNode();
        node.mask = (byte) 0;
        commitRequest(node, (byte) 128, () -> {
            node.nodeData.children = node.mask;
            node.activeSectionMap.put(pos, 0);
        });
        assertEquals(0, node.activeSectionMap.get(pos));
        assertEquals((byte) 128, node.nodeData.children);
        assertEquals(List.of((byte) 128), node.masks);
    }

    @Test void pendingRequestPreservesRealClearExactlyOnce() throws Exception {
        var node = new RequestNode();
        node.mask = (byte) 1;
        commitRequest(node, (byte) 0, () -> assertEquals(Byte.valueOf((byte) 0), node.mask));
        assertEquals(List.of((byte) 0), node.masks);
    }

    @Test void unknownRequestLayoutKeepsPostMeshNotification() throws Exception {
        var node = new LazyNode();
        node.activeSectionMap.put(pos, 0xa0000007);
        var uploads = new AtomicInteger();
        commitRequest(node, (byte) 0, () -> {
            assertTrue(node.masks.isEmpty());
            uploads.incrementAndGet();
        });
        assertEquals(1, uploads.get());
        assertEquals(List.of((byte) 0), node.masks);
    }

    @Test void pendingMaskRejectsReusedSatisfiedAndSingleRequests() {
        var node = new RequestNode();
        node.mask = (byte) 1;
        assertNull(VoxyNodeChildren.pendingMask(node, 0x80000007, pos));
        assertNull(VoxyNodeChildren.pendingMask(node, 0xa0000007, VoxyPredictionBridge.position(2, 2, 0, 0)));
        node.satisfied = true;
        assertNull(VoxyNodeChildren.pendingMask(node, 0xa0000007, pos));
    }

    private static final class RequestNode implements VoxyPredictionBridge.NodeCommit {
        private static final int NODE_TYPE_MSK = 0xc0000000, REQUEST_TYPE_MSK = 0x20000000,
                NODE_TYPE_REQUEST = 0x80000000, REQUEST_TYPE_CHILD = 0x20000000, NODE_ID_MSK = 0xffffff;
        private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap activeSectionMap =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        private final LazyNodeStore nodeData = new LazyNodeStore();
        private final RequestNode childRequests = this;
        private final List<Byte> masks = new ArrayList<>();
        private Byte mask;
        private boolean satisfied;
        RequestNode() {
            activeSectionMap.defaultReturnValue(-1);
            activeSectionMap.put(VoxyPredictionBridge.position(2, 0, 0, 0), 0xa0000007);
        }
        public RequestNode get(int id) { return id == 7 ? this : null; }
        public long getPosition() { return VoxyPredictionBridge.position(3, 0, 0, 0); }
        public boolean isSatisfied() { return satisfied; }
        private static int getChildIdx(long pos) { return VoxyPredictionBridge.x(pos) & 1; }
        private static long makeChildPos(long parent, int index) {
            return VoxyPredictionBridge.position(2, 2 * VoxyPredictionBridge.x(parent) + index, 0, 0);
        }
        public boolean hasChildChildExistence(int index) { return index == 0 && mask != null; }
        public byte getChildChildExistence(int index) { return mask; }
        public void processChildChange(long position, byte children) {
            masks.add(children);
            mask = children;
        }
    }

    @Test void repeatedEmptyParentMeshesStillReachNativeWithoutRepeatingChildChange() throws Exception {
        var node = new LazyNode();
        node.activeSectionMap.put(pos, 0x40000000); // Inner node with a real last-child removal.
        node.nodeData.children = (byte) 128;
        set("refinementNodes", node);
        set("keyPublication", true);
        versions().put(pos, new AtomicLong(1));
        var service = new QueueService(engine);
        var uploads = new AtomicInteger();
        var consumer = VoxyPredictionBridge.meshConsumer(service,
                mesh -> VoxyPredictionBridge.commitMesh(node, mesh, uploads::incrementAndGet));
        for (int i = 0; i < 2; i++) {
            try {
                var section = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
                try { consumer.accept(new LazyMesh(section.children)); }
                finally { section.release(); }
            } finally { VoxyPredictionBridge.meshAttemptFinished(); }
        }
        assertEquals(2, uploads.get());
        assertEquals(List.of((byte) 0), node.masks);
        var flight = (Map<?, ?>) ((VoxyPublicationFeedback) get("feedback")).snapshot().get("inFlight");
        var occupancy = (Map<?, ?>) flight.get("occupancy");
        assertEquals(2L, occupancy.get("emptyMasks"));
        assertEquals(1L, occupancy.get("sameVersionSameMask"));
    }

    @Test void keyPublicationCommitsGeometryAndOccupancyTogetherAndRejectsStaleQueuedMeshes() throws Exception {
        var node = new LazyNode();
        set("refinementNodes", node);
        set("keyPublication", true);
        var mask = new AtomicInteger(1);
        var faces = new AtomicInteger();
        VoxyPredictionBridge.Source source = new VoxyPredictionBridge.Source() {
            public long[] section(long position, VoxyPredictionBridge.Mapper mapper) {
                reads.incrementAndGet();
                long[] data = new long[32768];
                if (mask.get() != 0) data[0] = 1L << 27;
                return data;
            }
            public boolean compareNotificationFaces() { return true; }
            public boolean copyFace(long position, VoxyPredictionBridge.Mapper mapper, int face, long[] target) {
                faces.incrementAndGet();
                return false;
            }
        };
        set("source", source);
        versions().put(pos, new AtomicLong(1));
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        long pendingVersion = versions().get(pos).get();
        for (int update = 1; update < 8; update++)
            VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        assertEquals(pendingVersion, versions().get(pos).get(), "Unobserved edits share the same pending version");
        flush();
        drainUpdates();
        assertEquals(List.of(pos), engine.router.remeshes);
        assertEquals(List.of(pos), engine.geometryCache.cleared);
        assertEquals(0, reads.get());
        assertEquals(0, faces.get());
        assertEquals(0, engine.acquires);
        assertTrue(node.masks.isEmpty());

        var service = new QueueService(engine);
        var accepted = new ArrayList<Object>();
        var consumer = VoxyPredictionBridge.meshConsumer(service, accepted::add);
        var section = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
        var first = new LazyMesh(section.children);
        section.release();
        try { consumer.accept(first); }
        finally { VoxyPredictionBridge.meshAttemptFinished(); }
        var nativeAccepts = new AtomicInteger();
        VoxyPredictionBridge.commitMesh(node, first, nativeAccepts::incrementAndGet);
        var feedback = ((VoxyPublicationFeedback) get("feedback")).snapshot();
        assertEquals(1L, feedback.get("remeshCommitSamples"));
        assertEquals(0, feedback.get("pendingCommitSamples"));
        assertEquals(1, nativeAccepts.get());
        assertEquals(List.of((byte) 1), node.masks);
        assertEquals(1, reads.get());

        section = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
        var obsolete = new LazyMesh(section.children);
        section.release();
        try { consumer.accept(obsolete); }
        finally { VoxyPredictionBridge.meshAttemptFinished(); }
        mask.set(0);
        VoxyPredictionBridge.changed(source, -16, -16, 48, 48);
        VoxyPredictionBridge.commitMesh(node, obsolete, () -> fail("An obsolete mesh must never reach native upload"));
        assertEquals(1, obsolete.frees);
        assertEquals(List.of((byte) 1), node.masks);

        engine.router.watched = 2;
        flush();
        drainUpdates();
        assertEquals(List.of(pos), engine.router.remeshes);
        assertEquals(1, engine.events.get());
        assertEquals(0, engine.lastEvent.children);
        assertTrue((engine.flags & 2) != 0, "Child-only subscribers must receive exact empty occupancy");
        assertEquals(0, faces.get(), "Child-only publication never rasterizes neighbors");
    }

    @Test void realIngestBetweenMeshQueueAndNodeCommitCannotBeOverwrittenByPrediction() throws Exception {
        var node = new LazyNode();
        set("refinementNodes", node);
        set("keyPublication", true);
        VoxyPredictionBridge.Source source = (position, mapper) -> {
            var data = new long[32768];
            data[0] = 1L << 27;
            return data;
        };
        set("source", source);
        var service = new QueueService(engine);
        var results = new ArrayList<Object>();
        var consumer = VoxyPredictionBridge.meshConsumer(service, results::add);
        var old = new LazyMesh((byte) 1);
        var section = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
        section.release();
        try { consumer.accept(old); }
        finally { VoxyPredictionBridge.meshAttemptFinished(); }
        assertEquals(List.of(old), results);

        var real = new Section(pos);
        real.data[0] = 9L << 27;
        real.children = 2;
        engine.real = real;
        VoxyPredictionBridge.forwardEvent(engine, engine.router, real, 3);
        VoxyPredictionBridge.commitMesh(node, old, () -> fail("The stale prediction reached native geometry"));
        assertEquals(1, old.frees);
        assertTrue(node.masks.isEmpty());

        real.acquire();
        section = (Section) VoxyPredictionBridge.meshSection(service, pos, real);
        assertEquals(9L << 27, section.data[0]);
        var latest = new LazyMesh(section.children);
        section.release();
        try { consumer.accept(latest); }
        finally { VoxyPredictionBridge.meshAttemptFinished(); }
        assertEquals(List.of(old, latest), results);
        var commits = new AtomicInteger();
        VoxyPredictionBridge.commitMesh(node, latest, commits::incrementAndGet);
        assertEquals(1, commits.get());
        assertEquals(List.of(latest.childExistence), node.masks);
        assertEquals(0, latest.frees);
        drainUpdates();
    }

    public static final class LazyNode implements VoxyPredictionBridge.NodeCommit {
        final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap activeSectionMap =
                new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
        final LazyNodeStore nodeData = new LazyNodeStore();
        LazyNode() {
            activeSectionMap.defaultReturnValue(-1);
            activeSectionMap.put(VoxyPredictionBridge.position(2,0,0,0), 0);
        }
        final List<Byte> masks = new ArrayList<>();
        public void processChildChange(long position, byte children) {
            masks.add(children);
            nodeData.children = children;
        }
    }
    public static final class LazyNodeStore {
        byte children;
        public byte getNodeChildExistence(int id) { return children; }
    }

    public static final class LazyMesh {
        public final byte childExistence;
        int frees;
        LazyMesh(byte childExistence) { this.childExistence = childExistence; }
        public void free() { frees++; }
    }

    @Test void pendingSourceNotificationsRevokeOnlyIntersectingWorldAndFootprint() throws Exception {
        set("dimension",net.minecraft.world.level.Level.OVERWORLD);
        @SuppressWarnings("unchecked") var dirty=(Set<Long>)get("dirty");
        dirty.add(pos);
        assertTrue(VoxyPredictionBridge.notificationsPending(net.minecraft.world.level.Level.OVERWORLD,0,0,1,1));
        assertFalse(VoxyPredictionBridge.notificationsPending(net.minecraft.world.level.Level.OVERWORLD,100,100,101,101));
        assertFalse(VoxyPredictionBridge.notificationsPending(net.minecraft.world.level.Level.NETHER,0,0,1,1));
        set("notifying",pos); dirty.clear();
        assertTrue(VoxyPredictionBridge.notificationsPending(net.minecraft.world.level.Level.OVERWORLD,0,0,1,1),
                "taking the notification off the queue must not expose stale uploaded readiness");
        set("notifying",null);
        assertFalse(VoxyPredictionBridge.notificationsPending(net.minecraft.world.level.Level.OVERWORLD,0,0,1,1));
    }
    @Test void queueToWorkerHandoffCannotExposeAnEmptyNotificationWindow() throws Exception {
        set("dimension",net.minecraft.world.level.Level.OVERWORLD);
        Field inFlight=context.getClass().getDeclaredField("notifying"); inFlight.setAccessible(true);
        set("dirty",new AbstractSet<Long>() {
            public int size() { return 0; }
            public Iterator<Long> iterator() {
                try { inFlight.set(context,pos); }
                catch(IllegalAccessException failure) { throw new AssertionError(failure); }
                return Collections.emptyIterator();
            }
        });
        assertTrue(VoxyPredictionBridge.notificationsPending(net.minecraft.world.level.Level.OVERWORLD,0,0,1,1),
                "a worker taking the last queued notification must remain observable");
    }
    @Test void changedNotificationHandsTheSnapshotToTheMeshAndRetiresItOnNewContent() throws Exception {
        var leases = new AtomicInteger();
        var block = new AtomicLong(1L << 27);
        set("source", new VoxyPredictionBridge.Source() {
            public long[] section(long position, VoxyPredictionBridge.Mapper mapper) {
                reads.incrementAndGet();
                var data = new long[32768];
                data[0] = block.get();
                return data;
            }
            public VoxyPredictionBridge.Retention retainSection(long bytes) {
                leases.incrementAndGet();
                return leases::decrementAndGet;
            }
            public boolean compareNotificationFaces() { return true; }
            public boolean copyFace(long position, VoxyPredictionBridge.Mapper mapper, int face, long[] target) {
                Arrays.fill(target, 0);
                return true;
            }
        });
        versions().put(pos, new AtomicLong(1));
        var service = new MeshService(engine);
        try {
            publishNotification();
            var notified = engine.lastEvent;
            var borrowed = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
            try {
                assertSame(notified, borrowed);
                assertEquals(1, reads.get());
                assertEquals(1, leases.get());
            } finally { borrowed.release(); }

            block.set(2L << 27);
            publishNotification();
            assertEquals(0, notified.references);
            var replacement = (Section) VoxyPredictionBridge.meshSection(service, pos, null);
            try {
                assertSame(engine.lastEvent, replacement);
                assertEquals(block.get(), replacement.data[0]);
                assertEquals(2, reads.get());
            } finally { replacement.release(); }

            publishNotification();
            assertEquals(2, engine.events.get());
            assertEquals(0, leases.get(), "Unchanged output does not occupy the mesh cache");
        } finally { VoxyPredictionBridge.meshAttemptFinished(); }
    }

    @Test void cachedNotificationAndMeshReadsShareOneImmutableSectionAndReleaseAllReferencesOnClose() throws Exception {
        var leases=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source(){
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper){reads.incrementAndGet();var data=new long[32768];Arrays.fill(data,1L<<27);return data;}
            public VoxyPredictionBridge.Retention retainSection(long bytes){assertEquals(262160L,bytes);leases.incrementAndGet();return leases::decrementAndGet;}
        });
        var first=(Section)VoxyPredictionBridge.compose(engine,pos,null);
        var real=new Section(pos);
        var second=(Section)VoxyPredictionBridge.compose(engine,pos,real);
        assertSame(first,second);assertEquals(1,reads.get());assertEquals(1,real.releases);assertEquals(1,leases.get());
        first.release();second.release();
        var close=context.getClass().getDeclaredMethod("close");close.setAccessible(true);close.invoke(context);
        assertEquals(0,leases.get());assertEquals(3,first.releases,"Two consumer references and one cache reference are released");
    }
    @Test void heightBoundedChangeKeepsGroundSnapshotAndRevokesOnlyIntersectingSections() throws Exception {
        var leases=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source(){
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper){reads.incrementAndGet();return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes){leases.incrementAndGet();return leases::decrementAndGet;}
        });
        long low=VoxyPredictionBridge.position(0,0,0,0), high=VoxyPredictionBridge.position(0,0,2,0);
        var ground=(Section)VoxyPredictionBridge.compose(engine,low,null);
        var plants=(Section)VoxyPredictionBridge.compose(engine,high,null);
        ((AtomicBoolean)get("scheduled")).set(true); // Keep notification queued so its exact dirty set is observable.
        VoxyPredictionBridge.changed((VoxyPredictionBridge.Source)get("source"),-16,60,-16,48,100,48);
        @SuppressWarnings("unchecked") var dirty=(Set<Long>)get("dirty");
        assertEquals(Set.of(high),dirty);assertEquals(1,leases.get());
        assertSame(ground,VoxyPredictionBridge.compose(engine,low,null));ground.release();
        var replacement=(Section)VoxyPredictionBridge.compose(engine,high,null);
        assertNotSame(plants,replacement);replacement.release();
        ground.release();plants.release();
    }
    @Test void realEventRevokesACachedNeighborEvenWhenTheNodeRouterDoesNotWatchIt() throws Exception {
        set("source",new VoxyPredictionBridge.Source(){
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper){reads.incrementAndGet();return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes){return ()->{};}
        });
        var old=(Section)VoxyPredictionBridge.compose(engine,pos,null);long version=versions().get(pos).get();
        var real=new Section(pos);var router=new Router(0);
        VoxyPredictionBridge.forwardEvent(engine,router,real,3);
        assertSame(real,router.received);assertEquals(0,real.releases);
        assertTrue(versions().get(pos).get()>version);
        var fresh=(Section)VoxyPredictionBridge.compose(engine,pos,null);
        assertNotSame(old,fresh);assertEquals(2,reads.get());old.release();fresh.release();
    }
    @Test void concurrentNativeReadsShareOneBuildAndEvictionKeepsBorrowedSnapshotsAlive() throws Exception {
        var leases=new AtomicInteger();var entered=new CountDownLatch(1);var resume=new CountDownLatch(1);
        set("source",new VoxyPredictionBridge.Source(){
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper){
                if(reads.incrementAndGet()==1){entered.countDown();try{assertTrue(resume.await(5,TimeUnit.SECONDS));}
                    catch(InterruptedException e){throw new AssertionError(e);}}
                return new long[32768];
            }
            public VoxyPredictionBridge.Retention retainSection(long bytes){leases.incrementAndGet();return leases::decrementAndGet;}
        });
        var workers=Executors.newFixedThreadPool(2);
        try {
            var one=workers.submit(()->(Section)VoxyPredictionBridge.compose(engine,pos,null));
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            var two=workers.submit(()->(Section)VoxyPredictionBridge.compose(engine,pos,null));resume.countDown();
            var first=one.get(5,TimeUnit.SECONDS);var second=two.get(5,TimeUnit.SECONDS);
            assertSame(first,second);assertEquals(1,reads.get());assertEquals(3,first.references);
            var invalidate=context.getClass().getDeclaredMethod("invalidateCached",long.class);invalidate.setAccessible(true);invalidate.invoke(context,pos);
            assertEquals(2,first.references);assertEquals(0,leases.get());
            first.release();second.release();assertEquals(0,first.references);
        }finally{resume.countDown();workers.shutdownNow();}
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={2,512})
    void aFullSharedBudgetStillAllowsTheSnapshotWorkingSetToMove(int capacity) throws Exception {
        var leases=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m) {reads.incrementAndGet();return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes) {
                if(leases.get()>=capacity)return null;leases.incrementAndGet();return leases::decrementAndGet;
            }
        });
        for(int i=0;i<capacity;i++)((Section)VoxyPredictionBridge.compose(engine,pos+i*16,null)).release();
        assertEquals(capacity,leases.get());
        var first=(Section)VoxyPredictionBridge.compose(engine,pos+capacity*16,null);
        var repeat=(Section)VoxyPredictionBridge.compose(engine,pos+capacity*16,null);
        assertSame(first,repeat);assertEquals(capacity+1,reads.get());assertEquals(capacity,leases.get());
        first.release();repeat.release();
        var clear=context.getClass().getDeclaredMethod("clearCached");clear.setAccessible(true);clear.invoke(context);
        assertEquals(0,leases.get());
    }
    @Test void nativeIngestAfterTheWithdrawalProbeCancelsThatObsoleteEmptyResult() throws Exception {
        nonemptySource(new AtomicInteger());((Section)VoxyPredictionBridge.compose(engine,pos,null)).release();
        var nativeData=new Section(pos);nativeData.data[0]=11L<<27;
        engine.beforeAcquireReturn=()->{
            engine.real=nativeData;
            VoxyPredictionBridge.forwardEvent(engine,new Router(3),nativeData,1);
        };
        VSSClientConfig.CONFIG.enablePrediction=false;VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertTrue(engine.withdrawn.isEmpty());assertSame(nativeData,engine.lastEvent);
        assertEquals(1,nativeData.references);assertTrue((boolean)get("supported"));
    }

    @Test void wholeSectionReaderKeepsSnapshotsInsteadOfUnreachableFaces() throws Exception {
        VoxyFaceData.nativeLayoutVerified = false;
        var budget = new AtomicLong();
        var owner = new VoxyPredictionBridge.Source() {
            public long[] section(long position, VoxyPredictionBridge.Mapper mapper) { return null; }
            public VoxyPredictionBridge.Retention retainSection(long bytes) {
                budget.addAndGet(bytes);
                return () -> budget.addAndGet(-bytes);
            }
        };
        set("source", owner);
        var put = context.getClass().getDeclaredMethod("cache", VoxyPredictionBridge.Source.class, long.class, long.class, Object.class);
        put.setAccessible(true);
        var first = new Section(pos);
        for (int i = 0; i <= 512; i++) {
            if (i == 512) assertEquals(1, first.references);
            versions().put(pos + i, new AtomicLong(7));
            var s = i == 0 ? first : new Section(pos + i);
            put.invoke(context, owner, pos + i, 7L, s);
            s.release();
        }
        assertEquals(0, first.references);
        assertNull(get("cold"));
        assertEquals(512, ((Map<?,?>)get("cachedSections")).size());
        assertEquals(512 * 262160L, budget.get());
        var clear = context.getClass().getDeclaredMethod("clearCached");
        clear.setAccessible(true);
        clear.invoke(context);
        assertEquals(0, budget.get());
    }

    @Test void losingFastFacesReturnsPlaneBudgetAndKeepsWholeSections() throws Exception {
        var budget = new AtomicLong();
        var owner = new VoxyPredictionBridge.Source() {
            public long[] section(long position, VoxyPredictionBridge.Mapper mapper) { return null; }
            public VoxyPredictionBridge.Retention retainSection(long bytes) {
                budget.addAndGet(bytes);
                return () -> budget.addAndGet(-bytes);
            }
        };
        set("source", owner);
        var put = context.getClass().getDeclaredMethod("cache", VoxyPredictionBridge.Source.class, long.class, long.class, Object.class);
        var disable = context.getClass().getDeclaredMethod("disableFastFaces");
        put.setAccessible(true);
        disable.setAccessible(true);
        for (int i = 0; i < 66; i++) {
            if (i == 65) {
                assertEquals(64 * 262160L + 49168L, budget.get());
                disable.invoke(context);
                assertNull(get("cold"));
                assertEquals(64 * 262160L, budget.get());
            }
            versions().put(pos+i, new AtomicLong(7));
            var section = new Section(pos+i);
            put.invoke(context, owner, pos+i, 7L, section);
            section.release();
        }
        assertEquals(65 * 262160L, budget.get());
        assertNull(get("cold"));
    }

    @Test void coldPlanesRetireWithTheirGenerationAndNeverSatisfyWholeReads() throws Exception {
        var budget = new java.util.concurrent.atomic.AtomicLong();
        var owner = new VoxyPredictionBridge.Source() {
            public long[] section(long position, VoxyPredictionBridge.Mapper mapper) { return null; }
            public VoxyPredictionBridge.Retention retainSection(long bytes) {
                budget.addAndGet(bytes);
                return () -> budget.addAndGet(-bytes);
            }
        };
        set("source", owner);
        var clazz = context.getClass();
        var put = clazz.getDeclaredMethod("cache", VoxyPredictionBridge.Source.class, long.class, long.class, Object.class);
        var faces = clazz.getDeclaredMethod("cachedFaces", VoxyPredictionBridge.Source.class, long.class, long.class);
        var get = clazz.getDeclaredMethod("cached", VoxyPredictionBridge.Source.class, long.class, long.class);
        var clear = clazz.getDeclaredMethod("clearCached");
        var invalidate = clazz.getDeclaredMethod("invalidateCached", long.class);
        for (var method : java.util.List.of(put, faces, get, clear, invalidate)) method.setAccessible(true);
        for (int i = 0; i < 65; i++) {
            long p = pos + i;
            versions().put(p, new AtomicLong(7));
            var section = new Section(p);
            if (i == 0) for (int j = 0; j < section.data.length; j++) section.data[j] = Long.MIN_VALUE + j;
            put.invoke(context, owner, p, 7L, section);
            section.release();
        }
        assertEquals(64 * 262160L + 49168L, budget.get());
        assertNull(get.invoke(context, owner, pos, 7L));
        assertNull(faces.invoke(context, owner, pos, 8L));
        long[] data = (long[]) faces.invoke(context, owner, pos, 7L);
        for (int face = 0; face < 6; face++) for (int i = 0; i < 1024; i++)
            assertEquals(Long.MIN_VALUE + VoxyFaceData.index(face, i), data[face * 1024 + i]);
        invalidate.invoke(context, pos);
        assertNull(faces.invoke(context, owner, pos, 7L));
        assertEquals(64 * 262160L, budget.get());
        clear.invoke(context);
        assertEquals(0L, budget.get());
    }
    @Test void slowRetentionReleaseCannotHoldTheSnapshotMapLock() throws Exception {
        var entered=new CountDownLatch(1);var resume=new CountDownLatch(1);var releases=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m) {return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes) {return ()->{releases.incrementAndGet();entered.countDown();awaitLatch(resume);};}
        });
        var section=(Section)VoxyPredictionBridge.compose(engine,pos,null);section.release();
        var invalidate=context.getClass().getDeclaredMethod("invalidateCached",long.class);invalidate.setAccessible(true);
        var count=context.getClass().getDeclaredMethod("cachedCount");count.setAccessible(true);
        var pool=Executors.newSingleThreadExecutor();
        try {
            var removal=pool.submit(()->{try {invalidate.invoke(context,pos);}catch(Exception e){throw new RuntimeException(e);}});
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(1),()->assertEquals(0,count.invoke(context)));
            resume.countDown();removal.get(5,TimeUnit.SECONDS);
            assertEquals(1,releases.get());assertEquals(0,section.references);
        } finally {resume.countDown();pool.shutdownNow();}
    }
    @Test void steadyDisplayStateAndAlreadyScheduledWorkDoNotWaitForNotificationDelivery() throws Exception {
        set("scheduled",new AtomicBoolean(true));
        synchronized(context) {
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(1),VoxyPredictionBridge::updatePredictionState);
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(1),this::flush);
        }
        set("scheduled",new AtomicBoolean(false));
    }
    @Test void emptyRetiredPredictionWithdrawsWithoutReadingPredictionButPreservesNativeBlocks() throws Exception {
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m) {reads.incrementAndGet();return null;}
            public boolean mayHavePrediction(long p,VoxyPredictionBridge.Mapper m) {return false;}
        });
        versions().put(pos,new AtomicLong(1));publishNotification();
        assertEquals(List.of(pos),engine.withdrawn);assertEquals(0,reads.get());
        var nativeData=new Section(pos);nativeData.data[0]=9L<<27;engine.real=nativeData;
        publishNotification();assertEquals(1,engine.withdrawn.size());assertEquals(9L<<27,engine.lastEvent.data[0]);
        assertEquals(1,nativeData.references);assertTrue((boolean)get("supported"));
    }

    @Test void snapshotCacheDoesNotWaitForTheWorldNotificationMonitor() throws Exception {
        var entered=new CountDownLatch(1);var workers=Executors.newSingleThreadExecutor();
        set("source",new VoxyPredictionBridge.Source(){
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper){entered.countDown();return new long[32768];}
            public VoxyPredictionBridge.Retention retainSection(long bytes){return ()->{};}
        });
        Future<Section> pending=null;
        try {
            synchronized(context) {
                pending=workers.submit(()->(Section)VoxyPredictionBridge.compose(engine,pos,null));
                assertTrue(entered.await(2,TimeUnit.SECONDS),"A section reader must not wait for the lifecycle monitor held during notification delivery");
                pending.get(5,TimeUnit.SECONDS).release();pending=null;
            }
        } finally {
            try {if(pending!=null)pending.get(5,TimeUnit.SECONDS).release();}
            finally {workers.shutdownNow();}
        }
    }
    @Test @SuppressWarnings("unchecked")
    void frameFlushSchedulesNewWorkWhileTheContextIsBusy() throws Exception {
        usePlainContext();
        var dirty = (Set<Long>) get("dirty");
        var scheduled = (AtomicBoolean) get("scheduled");
        versions().put(pos, new AtomicLong(1));
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        updates().execute(() -> { entered.countDown(); awaitLatch(resume); });
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            dirty.add(pos);
            synchronized (context) {
                assertTimeoutPreemptively(java.time.Duration.ofSeconds(1), this::flush);
                assertTrue(scheduled.get());
            }
        } finally {
            resume.countDown();
            drainUpdates();
        }
        assertFalse(scheduled.get());
        assertTrue(dirty.isEmpty());
    }

    @Test void faceProofDoesNotQueueBehindSectionComposition() throws Exception {
        var proof = new VoxyFaceDependencies(7);
        versions().put(pos, proof);
        proof.begin(7);
        proof.commit(7, 1);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        set("source", (VoxyPredictionBridge.Source) (position, mapper) -> {
            entered.countDown();
            awaitLatch(resume);
            return new long[32768];
        });
        var pool = Executors.newFixedThreadPool(2);
        try {
            var mesh = pool.submit(() -> (Section) VoxyPredictionBridge.compose(engine, pos, null));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(pool.submit(() -> proof.canSkip(1)).get(1, TimeUnit.SECONDS));
                assertFalse(proof.canSkip(0));
            } finally {
                resume.countDown();
                mesh.get(5, TimeUnit.SECONDS).release();
            }
        } finally { pool.shutdownNow(); }
    }

    @Test void levelUnloadCancelsAQueuedBatchWithoutRebuildingTheOldScene() throws Exception {
        var level=mock(net.minecraft.client.multiplayer.ClientLevel.class);
        set("level",level);holdWorldReference();
        var source=(VoxyPredictionBridge.Source)get("source");
        for(int x=0;x<150;x++)versions().put(VoxyPredictionBridge.position(0,x,0,0),new AtomicLong(1));
        var worker=updates();var entered=new CountDownLatch(1);var resume=new CountDownLatch(1);
        worker.execute(()->{entered.countDown();awaitLatch(resume);});
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            VoxyPredictionBridge.changed(source,Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE);
            flush();
            assertTrue(((AtomicBoolean)get("scheduled")).get());
            VoxyPredictionBridge.levelUnloaded(level);
            VoxyPredictionBridge.detach(source);
            assertTrue(((Set<?>)get("dirty")).isEmpty());
            assertTrue(versions().isEmpty());assertFalse(worlds().containsKey(engine));
            assertFalse(VoxyPredictionBridge.isLevelActive(level));
            assertTrue(VoxyPredictionBridge.isLevelActive(mock(net.minecraft.client.multiplayer.ClientLevel.class)));
            assertEquals(0,engine.worldReleases,"The queued worker still owns the world reference");
        } finally {resume.countDown();drainUpdates();}
        assertEquals(0,engine.events.get());assertEquals(0,reads.get());
        assertEquals(1,engine.worldReleases);assertFalse((boolean)get("worldHeld"));
        VoxyPredictionBridge.renderClosed(new Renderer(engine));
        assertEquals(1,engine.worldReleases,"Later renderer shutdown cannot release the reference twice");
    }

    @Test void levelUnloadDuringCompositionStopsDeliveryAndReleasesTheBorrowedSection() throws Exception {
        var level=mock(net.minecraft.client.multiplayer.ClientLevel.class);set("level",level);holdWorldReference();
        var entered=new CountDownLatch(1);var resume=new CountDownLatch(1);
        var real=new Section(pos);engine.real=real;
        var source=new VoxyPredictionBridge.Source() {
            public long[] section(long position,VoxyPredictionBridge.Mapper mapper) {
                entered.countDown();awaitLatch(resume);return new long[32768];
            }
        };
        set("source",source);versions().put(pos,new AtomicLong(1));
        VoxyPredictionBridge.changed(source,-16,-16,48,48);flush();
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            VoxyPredictionBridge.levelUnloaded(level);
            VoxyPredictionBridge.detach(source);
            assertEquals(0,engine.worldReleases);
        } finally {resume.countDown();drainUpdates();}
        assertEquals(0,engine.events.get());assertEquals(1,real.references,"engine retains its own reference");
        assertEquals(1,engine.worldReleases);assertFalse(((VoxyPredictionBridge.Mapper)context).isOpen());
    }

    @Test void sourceRemovalRestoresAllNativeDataAfterOneFrameStartsTheBackgroundDrain() throws Exception {
        for(int x=0;x<150;x++)versions().put(VoxyPredictionBridge.position(0,x,0,0),new AtomicLong(1));
        VoxyPredictionBridge.detach((VoxyPredictionBridge.Source)get("source"));
        drainUpdates();assertEquals(0,engine.events.get());
        flush();drainUpdates();assertEquals(150,engine.events.get());
        assertEquals(0,reads.get());assertTrue(((Set<?>)get("dirty")).isEmpty());
    }

    @Test void sourceRemovalPublishesTheAuthoritativeSectionWithoutOverlay() throws Exception {
        versions().put(pos,new AtomicLong(1));var real=new Section(pos);real.data[0]=17L<<27;engine.real=real;
        VoxyPredictionBridge.detach((VoxyPredictionBridge.Source)get("source"));flush();drainUpdates();
        assertSame(real,engine.lastEvent);assertEquals(17L<<27,engine.lastEvent.data[0]);
        assertEquals(0,reads.get());assertEquals(1,real.references,"engine retains its own reference");
    }

    @Test void failedCompositionRetriesOnlyTheBadPositionAndNeverPublishesFalseAir() throws Exception {
        var bad = new AtomicInteger();
        var real = new Section(pos);
        engine.real = real;
        long other = VoxyPredictionBridge.position(2, 1, 0, 0);
        VoxyPredictionBridge.Source source = (position, mapper) -> {
            if (position == pos && bad.incrementAndGet() <= 3) throw new IllegalStateException("bad local sample");
            return new long[32768];
        };
        set("source", source);
        set("dirty", new VoxyPendingSections());
        versions().put(pos, new AtomicLong(1));
        versions().put(other, new AtomicLong(2));
        VoxyPredictionBridge.changed(source, 0, 0, 256, 128);
        flush(); drainUpdates();
        assertEquals(3, bad.get());
        assertEquals(Set.of(other), engine.delivered);
        assertTrue((boolean) get("supported"));
        assertEquals(1, real.references);
        var feedback = ((VoxyPublicationFeedback) get("feedback")).snapshot();
        assertEquals(2L, feedback.get("retries"));
        assertEquals(1L, feedback.get("exhausted"));
        var queue = ((VoxyPendingSections) get("dirty")).coverageDiagnostics();
        assertEquals(4L, queue.get("claimed"));
        assertEquals(0L, queue.get("oldestPendingNanos"));
        VoxyPredictionBridge.changed(source, 0, 0, 32, 32);
        flush(); drainUpdates();
        assertEquals(Set.of(other, pos), engine.delivered);
        assertEquals(1, real.references);
    }

    @Test void failedWithdrawalKeepsTheOtherRemovalsAndRetriesTheFailedOne() throws Exception {
        long other = VoxyPredictionBridge.position(2, 1, 0, 0);
        versions().put(pos, new AtomicLong(1));
        versions().put(other, new AtomicLong(2));
        engine.beforeAcquireReturn = () -> { throw new IllegalStateException("temporary renderer failure"); };
        VSSClientConfig.CONFIG.enablePrediction = false;
        VoxyPredictionBridge.updatePredictionState(); drainUpdates();
        assertEquals(2, engine.withdrawn.size());
        assertEquals(Set.of(pos, other), new HashSet<>(engine.withdrawn));
        assertTrue(((Queue<?>) get("withdrawals")).isEmpty());
        assertTrue((boolean) get("supported"));
    }

    @Test void failedNeighborReadFallsBackWithoutRetiringOtherMeshes() throws Exception {
        var calls = new AtomicInteger();
        set("source", (VoxyPredictionBridge.Source) (p, mapper) -> {
            if (calls.incrementAndGet() == 1) throw new IllegalArgumentException("bad face");
            return new long[32768];
        });
        assertFalse(VoxyPredictionBridge.copyNeighborFaces(new FaceFactory(engine), new Section(pos), 1));
        assertTrue(VoxyPredictionBridge.copyNeighborFaces(new FaceFactory(engine), new Section(pos), 1));
        assertTrue((boolean) get("supported"));
    }

    @Test void activePredictionPublicationsYieldBetweenSlicesAndFinishWithoutMoreFrames() throws Exception {
        set("renderSystem",new BusyRenderer());
        for(int x=0;x<150;x++)versions().put(VoxyPredictionBridge.position(0,x,0,0),new AtomicLong(1));
        VoxyPredictionBridge.changed((VoxyPredictionBridge.Source)get("source"),Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE);
        var marker=new CountDownLatch(1);var atYield=new AtomicInteger();
        flush();updates().execute(()->{atYield.set(engine.events.get());marker.countDown();});
        assertTrue(marker.await(5,TimeUnit.SECONDS));assertTrue(atYield.get()<150,"A busy native mesh queue must get time between slices");
        drainUpdates();assertEquals(150,engine.events.get());assertTrue(((Set<?>)get("dirty")).isEmpty());
    }
    public static final class BusyRenderer { private final Tasks renderGen=new Tasks(); }
    public static final class Tasks { public int getTaskCount() { return 600; } }

    @Test void continuousPublicationsCannotStarveSectionsBehindTheFirstBatch() throws Exception {
        set("dirty",new ConcurrentSkipListSet<Long>());
        for(int x=0;x<150;x++)versions().put(VoxyPredictionBridge.position(0,x,0,0),new AtomicLong(1));
        for(int frame=0;frame<3;frame++) {
            VoxyPredictionBridge.changed((VoxyPredictionBridge.Source)get("source"),Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE);
            flush();drainUpdates();
        }
        assertEquals(150,engine.delivered.size(),"New publications cannot repeatedly crowd out the tail of the queue");
    }


    @Test void disablingPredictionWithdrawsNativeEmptyMeshesWithoutBakingAndReenableReusesSource() throws Exception {
        var releases=new AtomicInteger();nonemptySource(releases);
        var original=(VoxyPredictionBridge.Source)get("source");
        var snapshot=(Section)VoxyPredictionBridge.compose(engine,pos,null);snapshot.release();
        long before=versions().get(pos).get();
        VSSClientConfig.CONFIG.enablePrediction=false;
        VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertEquals(List.of(pos),engine.withdrawn);
        assertSame(original,get("source"),"resident samples and reduced columns survive display off");
        assertTrue(versions().get(pos).get()>before);
        assertEquals(1,reads.get(),"withdrawal must not ask prediction to remesh");
        assertTrue(((VoxyPredictionBridge.Mapper)context).isOpen());assertEquals(0,releases.get());
        assertTrue((boolean)get("supported"));assertTrue(((Set<?>)get("dirty")).isEmpty());
        VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertEquals(1,engine.withdrawn.size(),"steady disabled ticks must not clear the scene repeatedly");
        VSSClientConfig.CONFIG.enablePrediction=true;
        VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertSame(original,get("source"));assertTrue(reads.get()>1);
        assertEquals(1,engine.withdrawn.size());
    }

    @Test void newlyIngestedNativeBlocksCannotBeWithdrawnUsingAnOldPredictionOnlyFlag() throws Exception {
        nonemptySource(new AtomicInteger());
        ((Section)VoxyPredictionBridge.compose(engine,pos,null)).release();
        var real=new Section(pos);real.data[0]=3L<<27;engine.real=real;
        VSSClientConfig.CONFIG.enablePrediction=false;
        VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertTrue(engine.withdrawn.isEmpty());
        assertSame(real,engine.lastEvent,"native data continues through the ordinary update path");
        assertEquals(1,real.references);assertTrue((boolean)get("supported"));
    }

    @Test void aMeshBuiltBeforeDisableCannotReachTheNativeUploadConsumer() throws Exception {
        var type=Class.forName(VoxyPredictionBridge.class.getName()+"$BuildStamp");
        var constructor=type.getDeclaredConstructors()[0];constructor.setAccessible(true);
        versions().put(pos,new AtomicLong(7));
        var stamp=constructor.newInstance(context,pos,7L);
        var field=VoxyPredictionBridge.class.getDeclaredField("BUILDS");field.setAccessible(true);
        var mesh=new Mesh();((Map<Object,Object>)field.get(null)).put(mesh,stamp);
        VSSClientConfig.CONFIG.enablePrediction=false;
        var service=new Service();var delivered=new AtomicInteger();
        VoxyPredictionBridge.meshConsumer(service,m->delivered.incrementAndGet()).accept(mesh);
        assertEquals(0,delivered.get());assertEquals(1,mesh.frees);assertEquals(1,service.requests);
    }
    public static final class Mesh { int frees; public void free(){frees++;} }
    public static final class Service { int requests; public void enqueueTask(long position){requests++;} }
    public static final class EmptyMesh {
        final long position; EmptyMesh(long p){position=p;}
        public static EmptyMesh empty(long position){return new EmptyMesh(position);}
    }

    private void nonemptySource(AtomicInteger releases) throws Exception {
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper mapper) {
                reads.incrementAndGet();var data=new long[32768];Arrays.fill(data,1L<<27);return data;
            }
            public void releaseMapper(VoxyPredictionBridge.Mapper mapper){releases.incrementAndGet();}
        });
    }

    @Test void nativeChildrenWithoutBlocksAlsoPreventPredictionWithdrawal() throws Exception {
        nonemptySource(new AtomicInteger());
        ((Section)VoxyPredictionBridge.compose(engine,pos,null)).release();
        var real=new Section(pos);real.children=1;engine.real=real;
        VSSClientConfig.CONFIG.enablePrediction=false;VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertTrue(engine.withdrawn.isEmpty());assertSame(real,engine.lastEvent);
        assertEquals(1,real.references);assertTrue((boolean)get("supported"));
    }

    @Test void displayWithdrawalDoesNotWaitBehindTheSixtyFourRemeshBudget() throws Exception {
        nonemptySource(new AtomicInteger());
        for(int x=0;x<150;x++)((Section)VoxyPredictionBridge.compose(engine,VoxyPredictionBridge.position(2,x,0,0),null)).release();
        VSSClientConfig.CONFIG.enablePrediction=false;VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertEquals(150,engine.withdrawn.size());assertEquals(150,engine.events.get());
        assertEquals(150,reads.get(),"removal never recomputes prediction samples");
        assertTrue(((Set<?>)get("dirty")).isEmpty());assertTrue((boolean)get("supported"));
    }

    @Test void anOlderResidentMeshIsWithdrawnEvenAfterItsLastCompositionBecameEmpty() throws Exception {
        nonemptySource(new AtomicInteger());
        ((Section)VoxyPredictionBridge.compose(engine,pos,null)).release();
        set("source",(VoxyPredictionBridge.Source)(p,m)->null);
        assertNull(VoxyPredictionBridge.compose(engine,pos,null));
        assertTrue(((Set<?>)get("predictionOnly")).isEmpty());
        VSSClientConfig.CONFIG.enablePrediction=false;VoxyPredictionBridge.updatePredictionState();drainUpdates();
        assertEquals(List.of(pos),engine.withdrawn);assertTrue((boolean)get("supported"));
    }

    @Test void detachedSourceCannotLeaveAnUndrainableWithdrawalQueueOnReenable() throws Exception {
        var queue=(Queue<Long>)get("withdrawals");queue.add(pos);
        set("predictionEnabled",false);set("source",null);
        VoxyPredictionBridge.updatePredictionState();
        assertTrue(queue.isEmpty());assertFalse(((AtomicBoolean)get("scheduled")).get());
    }

    @Test void quickReenableCancelsQueuedWithdrawalAndPublishesWarmSamples() throws Exception {
        nonemptySource(new AtomicInteger());
        ((Section)VoxyPredictionBridge.compose(engine,pos,null)).release();
        var entered=new CountDownLatch(1);var resume=new CountDownLatch(1);
        updates().execute(()->{entered.countDown();awaitLatch(resume);});
        try {
            assertTrue(entered.await(5,TimeUnit.SECONDS));
            VSSClientConfig.CONFIG.enablePrediction=false;VoxyPredictionBridge.updatePredictionState();
            VSSClientConfig.CONFIG.enablePrediction=true;VoxyPredictionBridge.updatePredictionState();
        } finally {resume.countDown();drainUpdates();}
        assertTrue(engine.withdrawn.isEmpty());assertEquals(2,reads.get());
        assertTrue((boolean)get("supported"));
    }

    private void holdWorldReference() throws Exception {
        set("worldHeld",true);set("refRelease",Engine.class.getMethod("releaseRef"));
    }
    private static ExecutorService updates() throws Exception {
        var field=VoxyPredictionBridge.class.getDeclaredField("UPDATES");field.setAccessible(true);
        return (ExecutorService)field.get(null);
    }
    private void drainUpdates() throws Exception {
        long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        do {
            updates().submit(()->{}).get(5,TimeUnit.SECONDS);
            Thread.sleep(2);
            if(!((AtomicBoolean)get("scheduled")).get()) return;
        } while(System.nanoTime()<until);
        fail("Notification slices did not settle");
    }
    private void flush() throws Exception {
        var method=context.getClass().getDeclaredMethod("flushUpdates");method.setAccessible(true);method.invoke(context);
    }
    private static void awaitLatch(CountDownLatch latch) {
        try {assertTrue(latch.await(5,TimeUnit.SECONDS));}
        catch(InterruptedException failure){Thread.currentThread().interrupt();throw new AssertionError(failure);}
    }

    private Object get(String name) throws Exception {
        Field f=context.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(context);
    }
    public static final class FaceFactory {
        final Engine world;final long[] neighboringFaces=new long[6144];
        FaceFactory(Engine world) {this.world=world;Arrays.fill(neighboringFaces,-1);}
    }
    @Test void onlyUniformSolidCanSkipPredictedNeighborAndStillReleasesNativeReference() throws Exception {
        var access = mock(VoxyRenderAccess.Sections.class);
        set("voxels", access);
        var real = new Section(VoxyPredictionBridge.position(2, -1, 0, 0));
        engine.real = real;
        long solid = (13L << 56) | (4L << 27) | 17L;
        org.mockito.Mockito.when(access.read(real)).thenReturn(new VoxyRenderAccess.Voxels(null, solid),
                new VoxyRenderAccess.Voxels(null, 13L << 56));
        var factory = new FaceFactory(engine);
        assertTrue(VoxyPredictionBridge.copyNeighborFaces(factory, new Section(pos), 1));
        assertEquals(0, reads.get());
        for (int i = 0; i < 1024; i++) assertEquals(solid, factory.neighboringFaces[i]);
        assertTrue(VoxyPredictionBridge.copyNeighborFaces(factory, new Section(pos), 1));
        assertEquals(1, reads.get());
        assertEquals(1, real.references);
        assertEquals(2, real.releases);
    }

    @Test void compositionMaterializesDestinationOnce() {
        var snapshot = (Section) VoxyPredictionBridge.compose(engine, pos, null);
        try { assertEquals(1, snapshot.rawReads); }
        finally { snapshot.release(); }
    }

    @Test void coldNeighborFacesSkipSectionCompositionAndOnlyTouchRequestedPlanes() throws Exception {
        var calls=new AtomicInteger();
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m) {fail("Face read must not compose a full block");return null;}
            public long[] face(long p,VoxyPredictionBridge.Mapper m,int face) {
                calls.incrementAndGet();long[] data=new long[1024];for(int i=0;i<1024;i++)data[i]=(p^face^i)<<27;return data;
            }
        });
        var factory=new FaceFactory(engine);var center=new Section(pos);
        assertTrue(VoxyPredictionBridge.copyNeighborFaces(factory,center,1|8|32));assertEquals(3,calls.get());
        assertEquals(3,engine.acquires);assertEquals(0,reads.get());assertEquals(3,versions().size());
        for(int direction=0;direction<6;direction++) {
            long neighbor=VoxyPredictionBridge.position(2,direction==0?-1:direction==1?1:0,
                    direction==2?-1:direction==3?1:0,direction==4?-1:direction==5?1:0);
            for(int i=0;i<1024;i++)assertEquals((direction==0||direction==3||direction==5)?(neighbor^(direction^1)^i)<<27:-1,
                    factory.neighboringFaces[direction*1024+i]);
        }
    }
    @Test void differentFacesOfOneNeighborDoNotBlockEachOtherAndStaleReadsFallBack() throws Exception {
        set("keyPublication", true);
        var started = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        long neighbor = VoxyPredictionBridge.position(2, -1, 0, 0);
        long secondCenter = VoxyPredictionBridge.position(2, -1, 1, 0);
        set("source", new VoxyPredictionBridge.Source() {
            public long[] section(long p, VoxyPredictionBridge.Mapper mapper) {
                return fail("Face read must not compose a full section");
            }
            public long[] face(long p, VoxyPredictionBridge.Mapper mapper, int face) {
                assertEquals(neighbor, p);
                if (face == 1) {
                    started.countDown();
                    awaitLatch(resume);
                }
                long[] data = new long[1024];
                Arrays.fill(data, (face + 1L) << 27);
                return data;
            }
        });
        var secondFactory = new FaceFactory(engine);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(() -> VoxyPredictionBridge.copyNeighborFaces(
                    new FaceFactory(engine), new Section(pos), 1));
            try {
                awaitLatch(started);
                var second = workers.submit(() -> VoxyPredictionBridge.copyNeighborFaces(
                        secondFactory, new Section(secondCenter), 1 << 2));
                assertTrue(second.get(2, TimeUnit.SECONDS));
                assertEquals(4L << 27, secondFactory.neighboringFaces[2 * 1024]);
                versions().get(neighbor).incrementAndGet();
            } finally {
                resume.countDown();
            }
            assertFalse(first.get(5, TimeUnit.SECONDS));
        }
    }
    @Test void cachedNeighborSnapshotAvoidsSourceAndNativeAcquisitionAndUnknownLayoutsUseFallback() throws Exception {
        set("source",new VoxyPredictionBridge.Source() {
            public long[] section(long p,VoxyPredictionBridge.Mapper m) {reads.incrementAndGet();var data=new long[32768];Arrays.fill(data,5L<<27);return data;}
            public VoxyPredictionBridge.Retention retainSection(long bytes) {return ()->{};}
        });
        long neighbor=VoxyPredictionBridge.position(2,-1,0,0);
        ((Section)VoxyPredictionBridge.compose(engine,neighbor,null)).release();
        var factory=new FaceFactory(engine);assertTrue(VoxyPredictionBridge.copyNeighborFaces(factory,new Section(pos),1));
        assertEquals(1,reads.get());assertEquals(0,engine.acquires);
        for(int i=0;i<1024;i++)assertEquals(5L<<27,factory.neighboringFaces[i]);
        VoxyFaceData.nativeLayoutVerified=false;
        assertFalse(VoxyPredictionBridge.copyNeighborFaces(factory,new Section(pos),1));
    }
    public static final class Engine {
        private final Router router = new Router(3);
        private final GeometryCache geometryCache = new GeometryCache();
        final List<Long> withdrawn=new CopyOnWriteArrayList<>();
        private void submitGeometryResult(EmptyMesh mesh) { withdrawn.add(mesh.position); }
        int acquires; volatile int neighborMask=-1,flags; volatile int worldReleases;
        final AtomicInteger events=new AtomicInteger(); final Set<Long> delivered=ConcurrentHashMap.newKeySet(); volatile Section real,lastEvent;
        public void releaseRef() { worldReleases++; }
        final CountDownLatch event=new CountDownLatch(1);
        volatile Runnable beforeAcquireReturn;
        public Section acquireIfExists(long position) {
            acquires++;var section=real;if(section!=null)section.acquire();
            var callback=beforeAcquireReturn;beforeAcquireReturn=null;if(callback!=null)callback.run();return section;
        }
        public void worldEvent(Section section,int flags,int neighbors) {
            this.flags=flags;
            events.incrementAndGet();delivered.add(section.key);lastEvent=section;neighborMask=neighbors;
            try { VoxyPredictionBridge.forwardEvent(this,new Router(3),section,flags); }
            finally { event.countDown(); }
        }
    }
    public static final class Router {
        volatile int watched;
        Section received;
        final List<Long> remeshes = new CopyOnWriteArrayList<>();
        Router(int watched) { this.watched=watched; }
        volatile Runnable beforeInterest, afterRemesh;
        public int get(long position) {
            var callback = beforeInterest; beforeInterest = null;
            if (callback != null) callback.run();
            return watched;
        }
        public void triggerRemesh(long position) {
            if ((watched & 1) == 0) return;
            remeshes.add(position);
            var callback = afterRemesh; afterRemesh = null;
            if (callback != null) callback.run();
        }
        public void forwardEvent(Section section,int flags) { received=section; }
    }
    public static final class GeometryCache {
        final List<Long> cleared = new CopyOnWriteArrayList<>();
        volatile boolean failOnce;
        public void clear(long position) {
            if (failOnce) {
                failOnce = false;
                throw new IllegalStateException("transient cache failure");
            }
            cleared.add(position);
        }
    }
    public static final class Section {
        public final long key; final long[] data=new long[32768]; int releases, references=1;
        Section(long key) { this.key=key; }
        public static Section create(int lod,int x,int y,int z) { var section=new Section(VoxyPredictionBridge.position(lod,x,y,z));section.references=0;return section; }
        int rawReads;
        public long[] _unsafeGetRawDataArray() { rawReads++; return data; }
        byte children;
        public byte getNonEmptyChildren() { return children; }
        public void _unsafeSetNonEmptyChildren(byte children) { this.children=children; }
        public synchronized void acquire() { references++; }
        public synchronized void release() { releases++;assertTrue(--references>=0,"Section reference released twice"); }
    }
}
