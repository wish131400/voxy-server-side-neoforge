package dev.xantha.vss.compat;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.lwjgl.system.MemoryUtil;

/** Render-only overlay. Never enters WorldEngine's section tracker, ingest or save queues. */
public final class VoxyPredictionBridge {
    public interface Mapper {
        long map(BlockState state, String biome);
        default boolean hasSkyLight() { return true; }
        /** Opt in only if mapping is order-independent and every feature (including air) has sky 15. */
        default boolean fullSkyFeatures() { return false; }
        /** A closed renderer must not regain ownership of a source's mapped cache. */
        default boolean isOpen() { return true; }
    }
    public interface Retention extends AutoCloseable { @Override void close(); }
    /** Horizontal travel ahead in 512-block native root regions. */
    public record FlightLead(int x, int z) {
        public static final FlightLead NONE = new FlightLead(0, 0);
    }
    public interface Source {
        default FlightLead flightLead() { return FlightLead.NONE; }
        /** Immutable mapped section, or null outside available prediction. */
        long[] section(long position, Mapper mapper);
        default VoxySectionData mappedSection(long position, Mapper mapper) {
            long[] data = section(position, mapper);
            return data == null ? null : VoxySectionData.compact(data);
        }
        /** Notification reads must not promote one-shot sections over mesh center/border data. */
        default VoxySectionData mappedSection(long position, Mapper mapper, boolean promote) {
            return mappedSection(position,mapper);
        }
        /** Obtain the destination lazily: unavailable prediction must not allocate a native section. */
        default boolean copySection(long position,Mapper mapper,boolean promote,java.util.function.Supplier<long[]> target) {
            var data=mappedSection(position,mapper,promote);
            if(data==null)return false;
            data.copyTo(target.get());return true;
        }
        default long[] face(long position,Mapper mapper,int face) {
            var data=mappedSection(position,mapper);
            if(data==null)return null;
            long[] result=new long[1024];data.copyFace(face,result);return result;
        }
        /** Caller owns the destination; implementations keep cached face arrays immutable. */
        default boolean copyFace(long position,Mapper mapper,int face,long[] target) {
            var result=face(position,mapper,face);if(result==null)return false;
            System.arraycopy(result,0,target,0,1024);return true;
        }
        /** Record visible child demand; true only when published samples support that spacing.
         * Real-only regions and sources without prediction refinement remain unrestricted. */
        default boolean requestDetail(long position, RealColumn real) { return true; }
        /** Meshes also need samples when their native parent was subdivided before prediction arrived. */
        default void requestMeshDetail(long position, RealColumn real) { }
        /** Optional shared memory allowance for retaining an immutable native snapshot. */
        default Retention retainSection(long bytes) { return null; }
        /** Release renderer-specific mappings while preserving sampled voxel content. */
        default void releaseMapper(Mapper mapper) { }
        /** Full prediction sources provide cheap face reads for final composed-content comparison. */
        default boolean compareNotificationFaces() { return false; }
        /** False proves the section and its lighting halo have no prediction coverage. */
        default boolean mayHavePrediction(long position, Mapper mapper) { return true; }
        /** An empty source will invalidate affected sections when its first tile is published. */
        default boolean hasPublishedSections() { return true; }
        /** Cache-only immutable input evidence, or null to use final composition.
         * Covers center and six neighbor planes, including light and biome.
         * Must not construct missing voxels or wait for an in-flight build. */
        default Object notificationIdentity(long position,Mapper mapper) { return null; }
    }
    private static final Map<Object, Context> WORLDS = Collections.synchronizedMap(new IdentityHashMap<>());
    private static final ScheduledExecutorService UPDATES = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "vss-voxy-overlay-updates"); t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1); return t;
    });
    private static volatile Context current;
    private static volatile java.lang.ref.WeakReference<net.minecraft.client.multiplayer.ClientLevel> unloadedLevel;
    private static volatile boolean meshHook, neighborHook, eventHook, detailHook;
    private static volatile boolean subdivisionShaderReady;
    private static final java.util.regex.Pattern ADD_REQUEST = java.util.regex.Pattern.compile(
            "void\\s+addRequest\\s*\\(\\s*inout\\s+UnpackedNode\\s+node\\s*\\)\\s*\\{");
    private static volatile String status = "waiting-for-voxy";
    private static final LongAdder composed = new LongAdder(), notified = new LongAdder(),
            cacheHits = new LongAdder(), acquisitions = new LongAdder(), neighborRefreshes = new LongAdder(),
            neighborAlreadyDirty = new LongAdder(), neighborUnreadSkipped = new LongAdder(), borderSkipped = new LongAdder(),
            coveredPredictionSkipped = new LongAdder(), faceReads=new LongAdder(),faceSnapshotHits=new LongAdder(),
            unchangedNotifications=new LongAdder(),blockNotifications=new LongAdder(),childNotifications=new LongAdder(),
            earlyUnchangedNotifications=new LongAdder(), updateBatches=new LongAdder(),
            updateNanos=new LongAdder(), emptyWithdrawals=new LongAdder(), unwatchedNotifications=new LongAdder();
    private static final int SNAPSHOT_SLOTS = 512;
    private static final int FULL_WITH_FACES = 64;
    private static final boolean DISABLE_COLD_FACES = Boolean.getBoolean("vss.disableColdFaces");
    private static final long FACE_BYTES = 16L + 6L * 1024 * Long.BYTES;
    private static final LongAdder coldHits = new LongAdder(), demotions = new LongAdder();
    private record ColdFaces(Source source, long version, long[] planes, Retention lease) { }
    private static final int NOTIFICATIONS_PER_BATCH = 256;
    private static final long UPDATE_SLICE_NANOS = 4_000_000L;

    private record Maintenance(double x, double z, int radius) { }
    private record CachedSection(Source source, long version, Object section, Retention retention) { }
    private record NotificationInput(Source source,Object prediction) { }
    private record Delivered(VoxySectionSignature.Value blocks,byte children,VoxySectionSignature.Value faces,
                             VoxySectionSignature.Value[] realFaces,NotificationInput input) {
        int changes(Delivered previous) {
            if(previous==null)return 3;
            int flags=children==previous.children?0:2;
            if(!blocks.equals(previous.blocks) || faces==null || previous.faces==null || !faces.equals(previous.faces))flags|=1;
            return flags;
        }
    }
    private static final LongAdder foldedKeyNotifications = new LongAdder();
    private static final LongAdder keyRemeshNotifications = new LongAdder(), meshOccupancyNotifications = new LongAdder();
    private static final LongAdder staleNodeResults = new LongAdder(), mergedInvalidations = new LongAdder();
    private static final ThreadLocal<Object> NOTIFICATION_SECTION=new ThreadLocal<>();
    private static final ThreadLocal<Boolean> NATIVE_EVENT = new ThreadLocal<>();
    private static final LongAdder predictionMeshTasks = new LongAdder(), nativeEventMeshTasks = new LongAdder(),
            otherMeshTasks = new LongAdder(), emptyAfterDelivery = new LongAdder(), emptyAfterComposition = new LongAdder();

    /** Called by the existing mesh hook only when Voxy inserts a new queue entry. */
    public static void meshTaskQueued() {
        if (NOTIFICATION_SECTION.get() != null) predictionMeshTasks.increment();
        else if (NATIVE_EVENT.get() != null) nativeEventMeshTasks.increment();
        else otherMeshTasks.increment();
    }
    private static final java.util.concurrent.atomic.AtomicLong EPOCH = new java.util.concurrent.atomic.AtomicLong();
    private static final LongAdder nativeOnly = new LongAdder(), predictionOnlyMerges = new LongAdder(),
            sparseMerges = new LongAdder();
    private static final LongAdder versionInvalidations = new LongAdder(), snapshotCacheMisses = new LongAdder(),
            notificationCompositions = new LongAdder();

    private static void invalidateVersion(java.util.concurrent.atomic.AtomicLong token) {
        if (token.getAndSet(EPOCH.incrementAndGet()) != 0) versionInvalidations.increment();
    }

    private static long observeVersion(java.util.concurrent.atomic.AtomicLong token) {
        long version = token.get();
        while (version < 0) {
            if (token.compareAndSet(version, version & Long.MAX_VALUE)) return version & Long.MAX_VALUE;
            version = token.get();
        }
        return version;
    }

    private static final Map<Object, BuildStamp> BUILDS = Collections.synchronizedMap(new WeakHashMap<>());
    private static final LongAdder airMeshBypasses = new LongAdder(), airMeshFallbacks = new LongAdder();
    // Proof belongs to one immutable composed snapshot, never to a mutable native section or position.
    private record SnapshotStamp(java.lang.ref.WeakReference<Context> owner, long position, long version,
                                 boolean allAir, byte children) {
        boolean ownedBy(Context context) { return owner == context.self(); }
    }
    private static final Map<Object, SnapshotStamp> SNAPSHOTS = Collections.synchronizedMap(new WeakHashMap<>());
    /** Stamps can outlive their renderer in the weak maps' reference queues or a worker's thread-local,
     * so they must not keep a retired context, its renderer and its world reachable. */
    private record BuildStamp(java.lang.ref.WeakReference<Context> owner, long position, long version, boolean display, VoxyMeshAudit.Faces faces) {
        BuildStamp(Context context, long position, long version) { this(context.self(), position, version, enabled(), null); }
        boolean ownedBy(Context context) { return owner == context.self(); }
        /** Retirement clears the shared reference; only live owners are needed by mesh completions. */
        Context context() { return owner.get(); }
    }
    private static final ThreadLocal<BuildStamp> ACQUIRED = new ThreadLocal<>();
    private VoxyPredictionBridge() { }

    private static final ClassValue<java.lang.reflect.Field> WORLD_FIELDS = new ClassValue<>() {
        protected java.lang.reflect.Field computeValue(Class<?> type) {
            try { var f = type.getDeclaredField("world"); f.setAccessible(true); return f; }
            catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    };
    private record NeighborMethods(Method acquire, Method exists) { }
    private static final ClassValue<NeighborMethods> ACQUIRES = new ClassValue<>() {
        protected NeighborMethods computeValue(Class<?> type) {
            try { return new NeighborMethods(type.getMethod("acquire", int.class, int.class, int.class, int.class),
                    type.getMethod("acquireIfExists", int.class, int.class, int.class, int.class)); }
            catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    };
    private static final ClassValue<java.lang.reflect.Field> NEIGHBOR_FACES=new ClassValue<>() {
        protected java.lang.reflect.Field computeValue(Class<?> type) {
            try {var field=type.getDeclaredField("neighboringFaces");field.setAccessible(true);return field;}
            catch(ReflectiveOperationException e) {throw new IllegalStateException(e);}
        }
    };
    /** Verified native face layout; the original six acquisition redirects remain the fallback. */
    private static final ThreadLocal<long[]> NEIGHBOR_BUFFER=ThreadLocal.withInitial(()->new long[1024]);
    // A uniform solid replaces every prediction bit regardless of coverage. Uniform
    // air is different: its authority still depends on the column index.
    private static boolean uniformSolid(VoxyRenderAccess.Voxels raw) {
        return raw != null && raw.data() == null && !air(raw.uniform());
    }

    static void copyNativeFace(VoxyRenderAccess.Voxels raw, int face, long[] target, int offset) {
        if (raw == null || raw.data() == null)
            Arrays.fill(target, offset, offset + 1024, raw == null ? 0L : raw.uniform());
        else VoxySectionData.copyDenseFace(raw.data(), face, target, offset);
    }

    public static boolean copyNeighborFaces(Object factory,Object section,int mask) {
        var building = VoxyMeshAudit.building();
        boolean copied = copyVerifiedFaces(factory, section, mask);
        if (!copied && building != null) building.fallback = true;
        return copied;
    }

    private static boolean copyVerifiedFaces(Object factory, Object section, int mask) {
        if(!VoxyFaceData.nativeLayoutVerified)return false;
        Context ctx=null;
        try {
            Object world=WORLD_FIELDS.get(factory.getClass()).get(factory);ctx=WORLDS.get(world);
            if(ctx==null || ctx.closed || !ctx.supported || !ctx.fastFaces || ctx.source==null || !enabled())return false;
            Source source=ctx.source;
            long center=((Number)field(section,"key")).longValue();
            var audit = VoxyMeshAudit.current(center, ctx.audit);
            int lod=level(center),sx=x(center),sy=y(center),sz=z(center);
            long[] output=(long[])NEIGHBOR_FACES.get(factory.getClass()).get(factory);
            for(int direction=0;direction<6;direction++)if((mask&1<<direction)!=0) {
                int nx=sx+(direction==0?-1:direction==1?1:0),ny=sy+(direction==2?-1:direction==3?1:0),
                        nz=sz+(direction==4?-1:direction==5?1:0);
                long pos=position(lod,nx,ny,nz);
                var token=ctx.requested.computeIfAbsent(pos,ignored->new VoxyFaceDependencies(EPOCH.incrementAndGet()));
                // Snapshot references survive cache removal. The source shares builds of
                // the same face, so different faces can be read without the section lock.
                long version=ctx.keyPublication ? observeVersion(token) : token.get();
                int face=direction^1;
                long[] planes = ctx.cachedFaces(source, pos, version);
                Object cached = planes == null ? ctx.cached(source,pos,version) : null;
                if (planes != null) {
                    System.arraycopy(planes, face * 1024, output, direction * 1024, 1024);
                    coldHits.increment();
                    faceSnapshotHits.increment();
                } else if(cached!=null) {
                    try {var raw=ctx.voxels.read(cached);
                        copyNativeFace(raw,face,output,direction*1024);
                    } finally {ctx.release.invoke(cached);}
                    faceSnapshotHits.increment();
                } else {
                    // Acquire the real section only on a cache miss; keep its reference through the copy.
                    Object real=ctx.acquireReal.invoke(ctx.engine,pos);
                    try {
                        var raw=real==null?null:ctx.voxels.read(real);
                        if (audit != null) audit.record(direction, raw);
                        long[] predicted=NEIGHBOR_BUFFER.get();
                        if(uniformSolid(raw) || !source.copyFace(pos,ctx,face,predicted)) {
                            copyNativeFace(raw,face,output,direction*1024);
                        } else {
                            mergeRealFace(predicted,raw,face,lod,nx,ny,nz,VoxyCompat.confirmedPredictionColumns(ctx.engine),(long)ctx.skyLight<<56);
                            System.arraycopy(predicted,0,output,direction*1024,1024);
                        }
                    } finally {if(real!=null)ctx.release.invoke(real);}
                }
                if(ctx.closed || ctx.source!=source || ctx.version(pos)!=version)return false;
                faceReads.increment();
            }
            if (audit != null) {
                audit.directions |= mask;
                audit.complete = true;
            } else if (VoxyMeshAudit.building() != null) VoxyMeshAudit.building().fallback = true;
            return true;
        } catch(ReflectiveOperationException | RuntimeException failure) {
            // The native redirect will read the full neighbor instead. A missing optional
            // face layout disables only this shortcut, not the entire overlay.
            if (ctx != null) {
                if (missingBinding(failure)) ctx.disableFastFaces();
                ctx.feedback.fallbackFace();
                if (ctx.feedback.shouldLog()) VSSLogger.warn("VSS neighbor face read failed; using section fallback", failure);
            }
            return false;
        }
    }
    public static Object meshSection(Object service, long pos, Object real) {
        try {
            Object engine=WORLD_FIELDS.get(service.getClass()).get(service);
            Context ctx=WORLDS.get(engine);
            Source source=ctx==null ? null : ctx.source;
            if(ctx!=null && !ctx.closed && ctx.supported && source!=null && enabled()) {
                ctx.requested.computeIfAbsent(pos,ignored->new VoxyFaceDependencies(EPOCH.incrementAndGet()));
                long version=ctx.observe(pos);
                if (ctx.dirty instanceof VoxyPendingSections indexed) indexed.promote(pos);
                source.requestMeshDetail(pos,ctx);
                ACQUIRED.set(new BuildStamp(ctx,pos,version));
            } else if (ctx != null && ctx.keyPublication && ctx.requested.containsKey(pos)) {
                ACQUIRED.set(new BuildStamp(ctx, pos, ctx.observe(pos)));
            }
            return compose(engine, pos, real);
        }
        catch (IllegalAccessException e) { throw new IllegalStateException(e); }
    }
    public static Object neighborSection(Object world, int lod, int x, int y, int z) {
        try { return compose(world, position(lod, x, y, z), ACQUIRES.get(world.getClass()).acquire.invoke(world, lod, x, y, z)); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    public static Object neighborSectionIfExists(Object world, int lod, int x, int y, int z) {
        return surfaceNeighbor(world, lod, x, y, z, true);
    }

    public interface RenderView { void vss$markRenderView(); }

    /** A migration may outlive a frame or a world. The marker follows the section itself. */
    public interface RenderSnapshot {
        void vss$markRenderOnly();
        boolean vss$renderOnly();
    }

    public static void neighborFactoryReady(Object factory) {
        if (VoxyFaceData.surfaceReader) {
            try {
                if (!(field(factory, "surfaceView") instanceof RenderView view)) {
                    VSSLogger.warn("VSS prediction disabled: Voxy surface view did not receive the neighbor hook");
                    return;
                }
                view.vss$markRenderView();
            } catch (ReflectiveOperationException failure) {
                VSSLogger.warn("VSS prediction disabled: cannot bind Voxy surface view: " + failure);
                return;
            }
        }
        hookSeen(true);
    }

    public static Object surfaceNeighbor(Object world, int lod, int x, int y, int z, boolean render) {
        try {
            Object real = ACQUIRES.get(world.getClass()).exists.invoke(world, lod, x, y, z);
            return render ? compose(world, position(lod, x, y, z), real) : real;
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
    }

    /** Called by the two distinct, verified render-only acquisition hooks. */
    public static void hookSeen(boolean neighbor) { if (neighbor) neighborHook = true; else meshHook = true; }
    public static void eventHookSeen() { eventHook = true; }
    public static void detailHookSeen() { detailHook = true; }

    public static boolean allowNodeWarning(Object nodes, Object[] args) {
        Context ctx = nodeContext(nodes);
        return ctx == null || ctx.closed || !ctx.supported || ctx.source == null || !enabled()
                || ctx.nodeWarnings.allow(args, System.nanoTime());
    }

    private static Context nodeContext(Object nodes) {
        Context active = current;
        if (active != null && active.refinementNodes == nodes) return active;
        synchronized (WORLDS) {
            for (Context ctx : WORLDS.values()) if (ctx.refinementNodes == nodes) return ctx;
        }
        return null;
    }
    /** Runs on the node thread, including bounded rechecks submitted by the render thread. */
    public static boolean requestDetail(Object nodes, long position) {
        Context ctx = nodeContext(nodes);
        boolean waiting = ctx != null && ctx.subdivisionWaiters.contains(position);
        boolean empty = false;
        if (waiting && ctx.source != null && !ctx.closed && ctx.supported && enabled()) {
            try {
                int encoded = ((it.unimi.dsi.fastutil.longs.Long2IntMap) field(nodes, "activeSectionMap")).get(position);
                empty = encoded != -1 && (encoded & 0x80000000) == 0
                        && VoxyNodeChildren.emptyNonRoot(nodes, field(nodes, "nodeData"), encoded & 0xffffff, position);
                if (empty && !ctx.subdivisionWaiters.needsSamples(position)) return false;
            } catch (ReflectiveOperationException e) { throw new IllegalStateException("Voxy child occupancy", e); }
        }
        boolean ready = requestDetail(ctx, position);
        if (!waiting) return true;
        if (empty) {
            // An evicted/deferred demand still needs bounded source rechecks even
            // while native occupancy is zero. Only ready empty nodes can sleep on occupancy alone.
            ctx.subdivisionWaiters.add(position, !ready);
            return false;
        }
        if (ctx.predictionOnly.contains(position) && !ready) return false;
        ctx.subdivisionWaiters.remove(position);
        try {
            // The node can have moved or been replaced while waiting: resolve its current ID.
            int encoded = ((it.unimi.dsi.fastutil.longs.Long2IntMap) field(nodes, "activeSectionMap")).get(position);
            if (encoded != -1 && (encoded & 0x80000000) == 0)
                invoke(NODE_METHODS.get(nodes.getClass()).invalidate, nodes, encoded & 0xffffff);
        } catch (ReflectiveOperationException e) { throw new IllegalStateException("Voxy detail wakeup", e); }
        return true;
    }
    private static boolean requestDetail(Context ctx, long position) {
        Source source = ctx == null ? null : ctx.source;
        return source == null || ctx.closed || !ctx.supported || !enabled()
                || source.requestDetail(position, ctx);
    }
    /** Keep the parent drawable without inventing a native child request while samples are absent. */
    public static boolean allowSubdivision(Object nodes, int nodeId) {
        Context ctx = nodeContext(nodes);
        if (ctx == null || ctx.source == null || ctx.closed || !ctx.supported || !enabled()) return true;
        try {
            Object store = field(nodes, "nodeData");
            NodeMethods methods = NODE_METHODS.get(nodes.getClass());
            long pos = ((Number) invoke(methods.position, store, nodeId)).longValue();
            boolean empty = VoxyNodeChildren.emptyNonRoot(nodes, store, nodeId, pos);
            boolean ready = !ctx.predictionOnly.contains(pos) && !empty || requestDetail(ctx, pos);
            if (empty) ctx.feedback.emptyNonRootWait();
            // Native rejects empty non-root expansion and asks the GPU to try again.
            // Retain the parent and wake on occupancy publication or bounded recheck.
            if (ready && !empty) {
                ctx.subdivisionWaiters.remove(pos);
                return true;
            }
            ctx.subdivisionWaiters.add(pos, !ready);
            // Unknown shader layouts retain ordinary native retries instead of suppressing an unwakeable node.
            if (!subdivisionShaderReady) ctx.subdivisionWaiters.remove(pos);
            invoke(methods.unmark, store, nodeId);
            invoke(methods.invalidate, nodes, nodeId);
            return false;
        } catch (ReflectiveOperationException e) { throw new IllegalStateException("Voxy detail request bridge", e); }
    }
    private record NodeMethods(Method position, Method unmark, Method invalidate) { }
    private static final ClassValue<NodeMethods> NODE_METHODS = new ClassValue<>() {
        protected NodeMethods computeValue(Class<?> type) {
            try {
                var store = type.getDeclaredField("nodeData").getType();
                var invalidate = type.getDeclaredMethod("invalidateNode", int.class); invalidate.setAccessible(true);
                return new NodeMethods(store.getMethod("nodePosition", int.class),
                        store.getMethod("unmarkRequestInFlight", int.class), invalidate);
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    };

    /** Bit 1 is reserved by Voxy. Keep waiting separate from bit 0, which also excludes native cleaning. */
    public static void writeSubdivisionState(Object nodes, long address) {
        Context ctx = nodeContext(nodes);
        if (ctx == null || !enabled() || ctx.subdivisionWaiters.size() == 0) return;
        long position = (long) MemoryUtil.memGetInt(address) << 32
                | Integer.toUnsignedLong(MemoryUtil.memGetInt(address + 4));
        if (ctx.subdivisionWaiters.contains(position))
            MemoryUtil.memPutInt(address + 8, MemoryUtil.memGetInt(address + 8) | 2 << 24);
    }

    public static String patchSubdivisionRequests(String path, String source) {
        if (!"voxy:lod/hierarchical/traversal_dev.comp".equals(path)) return source;
        if (source.contains("// VSS deferred subdivision")) return source;
        var match = ADD_REQUEST.matcher(source);
        if (!match.find()) return source;
        int end = match.end();
        if (match.find()) return source;
        subdivisionShaderReady = true;
        return source.substring(0, end) + "\n    // VSS deferred subdivision\n"
                + "    if ((node.flags & 2u) != 0u) return;\n" + source.substring(end);
    }

    /** Publication already delivers a child event, even when occupancy did not change. */
    public static void resumeSubdivision(Object nodes, long position) {
        Context ctx = nodeContext(nodes);
        if (ctx == null || !ctx.subdivisionWaiters.contains(position)) return;
        try { invoke(nodes.getClass().getMethod("processRequest", long.class), nodes, position); }
        catch (ReflectiveOperationException e) { throw new IllegalStateException("Voxy detail publication", e); }
    }

    public static void forgetSubdivision(Object nodes, long position) {
        Context ctx = nodeContext(nodes);
        if (ctx != null) ctx.subdivisionWaiters.remove(position);
    }

    private record RequestBatches(java.lang.reflect.Constructor<?> create, java.lang.reflect.Field address,
                                  Method submit, Method free) {
        void submit(Object nodes, long[] positions) throws ReflectiveOperationException {
            Object batch = create.newInstance(8L + positions.length * 8L);
            boolean transferred = false;
            try {
                long ptr = address.getLong(batch);
                MemoryUtil.memPutInt(ptr, positions.length);
                MemoryUtil.memPutInt(ptr + 4, 0);
                for (int i = 0; i < positions.length; i++) {
                    MemoryUtil.memPutInt(ptr + 8L + i * 8L, (int) (positions[i] >>> 32));
                    MemoryUtil.memPutInt(ptr + 12L + i * 8L, (int) positions[i]);
                }
                invoke(submit, nodes, batch);
                transferred = true;
            } finally { if (!transferred) invoke(free, batch); }
        }
    }
    private static final ClassValue<RequestBatches> REQUEST_BATCHES = new ClassValue<>() {
        protected RequestBatches computeValue(Class<?> type) {
            try {
                Class<?> batch = Class.forName("me.cortex.voxy.common.util.MemoryBuffer", true, type.getClassLoader());
                return new RequestBatches(batch.getConstructor(long.class), batch.getField("address"),
                        type.getMethod("submitRequestBatch", batch), batch.getMethod("free"));
            } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    };

    private static void recheckSubdivisions(Context ctx) throws ReflectiveOperationException {
        if (ctx.subdivisionWaiters.size() == 0) return;
        long now = System.nanoTime();
        if (now - ctx.lastSubdivisionCheck < 250_000_000L) return;
        ctx.lastSubdivisionCheck = now;
        // Re-admit evicted/deferred demands and release disabled prediction without per-frame scans/remeshing.
        long[] positions = ctx.subdivisionWaiters.nextBatch(32);
        if (positions.length != 0) REQUEST_BATCHES.get(ctx.nodes.getClass()).submit(ctx.nodes, positions);
    }

    private static final ClassValue<Method> GENERATES = new ClassValue<>() {
        protected Method computeValue(Class<?> type) {
            try { return type.getMethod("generateMesh", Class.forName("me.cortex.voxy.common.world.WorldSection")); }
            catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        }
    };
    /** Model-bake retries may hold an older snapshot. Refresh immediately before every actual mesh build. */
    public static Object generateMesh(Object service, Object factory, Object held) {
        Object fresh = null;
        Context ctx = null;
        try {
            Object engine = WORLD_FIELDS.get(service.getClass()).get(service);
            ctx = WORLDS.get(engine);
            long pos = ((Number) field(held, "key")).longValue();
            Source source=ctx==null ? null : ctx.source;
            boolean display = enabled();
            boolean overlay = ctx != null && !ctx.closed && ctx.supported && source != null && display;
            if (overlay) {
                // Model-bake retries can reuse held sections without acquiring them again.
                BuildStamp acquired=ACQUIRED.get();
                if(acquired==null || !acquired.ownedBy(ctx) || acquired.position!=pos || acquired.version!=ctx.version(pos))
                    source.requestMeshDetail(pos,ctx);
                ctx.requested.computeIfAbsent(pos, ignored -> new VoxyFaceDependencies(EPOCH.incrementAndGet()));
            }
            long version = ctx == null ? -1 : ctx.observe(pos);
            SnapshotStamp heldStamp = SNAPSHOTS.get(held);
            if (ctx != null && !ctx.closed && (heldStamp != null
                    ? !heldStamp.ownedBy(ctx) || heldStamp.version != version || !overlay : overlay)) {
                fresh = compose(engine, pos, ctx.acquireReal.invoke(engine, pos));
                if (fresh == null) fresh = ctx.empty(pos);
            }
            Method generate = GENERATES.get(factory.getClass());
            Object mesh = null;
            if (overlay && version >= 0) {
                mesh = airMesh(generate.getReturnType(), ctx, pos, version,
                        fresh == null ? heldStamp : SNAPSHOTS.get(fresh));
            }
            // Empty results must follow the very same version, delivery and retirement path.
            VoxyMeshAudit.Faces faces = null;
            if (overlay && ctx.keyPublication && version >= 0) {
                faces = new VoxyMeshAudit.Faces(pos, ctx.audit);
                if (ctx.requested.get(pos) instanceof VoxyFaceDependencies deps) deps.begin(version);
                if (mesh != null) faces.complete = true; // proven empty, no neighbors
                else {
                    if (level(pos) == 0 && ctx.fastFaces && ctx.hasSkyLight())
                        faces.coveredLod0 = coveredLod0Neighborhood(pos, VoxyCompat.confirmedPredictionColumns(engine));
                    VoxyMeshAudit.enter(faces);
                    try { mesh = invoke(generate, factory, fresh == null ? held : fresh); }
                    finally { VoxyMeshAudit.leave(); }
                }
            } else if (mesh == null) mesh = invoke(generate, factory, fresh == null ? held : fresh);
            VoxyTranslucentOrder.sort(mesh);
            if (overlay || ctx != null && ctx.keyPublication && version >= 0) {
                BUILDS.put(mesh, new BuildStamp(ctx.self(), pos, version, display, faces));
            }
            return mesh;
        } catch (ReflectiveOperationException e) { throw new IllegalStateException("Voxy prediction mesh bridge", e); }
        finally { if (fresh != null) try { ctx.release.invoke(fresh); } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); } }
    }

    private static Object airMesh(Class<?> meshType, Context ctx, long pos, long version,
                                  SnapshotStamp stamp) {
        if (stamp == null || !stamp.allAir || stamp.position != pos || stamp.version != version
                || !stamp.ownedBy(ctx)) return null;
        Object mesh = VoxyRenderAccess.emptyMesh(meshType, pos, stamp.children);
        if (mesh != null) airMeshBypasses.increment(); else airMeshFallbacks.increment();
        return mesh;
    }

    public static java.util.function.Consumer<Object> meshConsumer(Object service, java.util.function.Consumer<Object> consumer) {
        if (consumer == null) return null;
        return mesh -> {
            BuildStamp stamp = BUILDS.remove(mesh);
            if(stamp==null) stamp=ACQUIRED.get();
            if (stamp == null) { consumer.accept(mesh); return; }
            // A collected owner was closed before it became unreachable: discard its mesh like a closed one.
            Context owner = stamp.context();
            // Serialize native queue publication with display-state revocation. An old
            // mesh must be enqueued before withdrawal, or rejected after the toggle.
            synchronized (owner == null ? stamp : owner) {
                if (owner == null || owner.closed || !owner.supported
                        || stamp.display != enabled() || stamp.version != owner.version(stamp.position)) {
                    try {
                        if (mesh instanceof StrictVoxyPipeline.Mesh tracked && tracked.vss$work() != null) tracked.vss$work().rejected();
                        invoke(mesh.getClass().getMethod("free"), mesh);
                        if (owner != null && !owner.closed && owner.supported) {
                            long current = owner.version(stamp.position);
                            boolean track = owner.keyPublication && enabled() && current >= 0;
                            if (track && owner.feedback.replacementPending(stamp.position, current, System.nanoTime())) return;
                            invoke(service.getClass().getMethod("enqueueTask", long.class), service, stamp.position);
                            if (track) owner.feedback.remesh(stamp.position, System.nanoTime(), current);
                        }
                    } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
                    return;
                }
                // The node thread can apply the exact mask extracted by this mesh build.
                if (owner.keyPublication) BUILDS.put(mesh, stamp);
                consumer.accept(mesh);
            }
        };
    }

    public interface NodeCommit {
        void processChildChange(long position, byte children);
    }

    /** The node thread owns geometry, occupancy and the native in-flight request. */
    public static void commitMesh(NodeCommit nodes, Object mesh, Runnable accept) {
        BuildStamp stamp = BUILDS.remove(mesh);
        if (stamp == null) {
            accept.run();
            return;
        }
        Context ctx = stamp.context();
        synchronized (ctx == null ? stamp : ctx) {
            try {
                long pos = stamp.position;
                var work = mesh instanceof StrictVoxyPipeline.Mesh tracked ? tracked.vss$work() : null;
                if (ctx == null || ctx.refinementNodes != nodes || ctx.closed || !ctx.supported
                        || stamp.version != ctx.version(pos) || stamp.display != enabled()) {
                    // The replacement resolves the same native request; clearing its
                    // in-flight bit here would also clear a newer request for this key.
                    if (ctx != null && ctx.refinementNodes == nodes && !ctx.closed && ctx.supported
                            && !(enabled() && ctx.feedback.replacementPending(pos, ctx.version(pos), System.nanoTime()))) {
                        ctx.dirty.add(pos);
                        ctx.feedback.cancelRemesh(pos);
                        ctx.schedule();
                    }
                    if (work != null) work.rejected();
                    invoke(mesh.getClass().getMethod("free"), mesh);
                    staleNodeResults.increment();
                    return;
                }
                var active = (it.unimi.dsi.fastutil.longs.Long2IntMap) field(nodes, "activeSectionMap");
                int before = active.get(pos);
                byte children = ((Number) field(mesh, "childExistence")).byteValue();
                boolean accepted = before != -1 && VoxyRenderAccess.watchesBlocks(ctx.nodes, pos);
                // A child request only copies the mesh mask if the slot was unset. Correct a
                // proven older mask before the last sibling can finish with stale occupancy.
                if (accepted && before < 0 && level(pos) != 0 && VoxyRenderAccess.watchesChildren(ctx.nodes, pos)) {
                    Byte prior = VoxyNodeChildren.pendingMask(nodes, before, pos);
                    if (prior != null && prior != children) publishChildren(nodes, pos, children);
                }
                if (accepted && VoxyMeshAudit.sample(pos)) {
                    int causes = ctx.audit.commit(pos, stamp.faces);
                    if (work != null) work.causes(causes);
                }
                accept.run();
                if (ctx.requested.get(pos) instanceof VoxyFaceDependencies deps) {
                    var f = stamp.faces;
                    if (f != null) {
                        int mask = accepted && f.complete && !f.fallback ? f.directions : -1;
                        // A pending child request is not a resident mesh. Do not retain
                        // coverage first acquired between the build and its delivery.
                        boolean covered = before >= 0 && mask > 0 && f.coveredLod0
                                && coveredLod0Neighborhood(pos, VoxyCompat.confirmedPredictionColumns(ctx.engine));
                        deps.commit(stamp.version, mask, covered);
                    } else deps.forget(stamp.version);
                }
                if (accepted) ctx.feedback.committed(pos, stamp.version, children);
                else ctx.feedback.cancelRemesh(pos);
                if (!accepted || level(pos) == 0 || !VoxyRenderAccess.watchesChildren(ctx.nodes, pos)) return;
                int after = active.get(pos);
                if (after == -1) return;
                // The native request usually consumes this mask itself. Use the
                // live node or unfinished request to reconcile previously supplied occupancy.
                Byte current = after < 0 ? VoxyNodeChildren.pendingMask(nodes, after, pos)
                        : Byte.valueOf(VoxyNodeChildren.children(field(nodes, "nodeData"), after & 0xffffff));
                if (current == null || current != children) publishChildren(nodes, pos, children);
                else if (ctx.subdivisionWaiters.contains(pos)) resumeSubdivision(nodes, pos);
            } catch (ReflectiveOperationException failure) {
                throw new IllegalStateException("Voxy mesh commit", failure);
            }
        }
    }

    private static void publishChildren(NodeCommit nodes, long pos, byte children) {
        nodes.processChildChange(pos, children);
        meshOccupancyNotifications.increment();
        childNotifications.increment();
    }

    public static void meshAttemptFinished() { ACQUIRED.remove(); }

    /** Real ingest events must preserve predicted child occupancy in the render tree only. */
    public static void forwardEvent(Object nodes, Object router, Object borrowed, int flags) {
        Context ctx = null;
        synchronized (WORLDS) { for (Context candidate : WORLDS.values()) if (candidate.nodes == nodes) { ctx = candidate; break; } }
        Object snapshot = null;
        try {
            if (ctx != null && (ctx.source != null || ctx.keyPublication) && !ctx.closed && ctx.supported) {
                long pos = ((Number) field(borrowed, "key")).longValue();
                SnapshotStamp stamp = SNAPSHOTS.get(borrowed);
                // Synthetic updates already carry the composed data and its change version.
                // Re-composing here both copies the section twice and invalidates in-flight meshes again.
                boolean composedEvent = stamp != null && stamp.ownedBy(ctx) || NOTIFICATION_SECTION.get() == borrowed;
                int watched = ((Number) invoke(router.getClass().getMethod("get", long.class), router, pos)).intValue();
                if (!composedEvent) {
                    synchronized (ctx) {
                        if((flags&1)!=0)ctx.revokeNeighborInputs(pos,ctx.voxels.read(borrowed));
                        ctx.delivered.remove(pos);
                        // Border readers can observe sections without a native watcher.
                        var version = ctx.requested.get(pos);
                        if (version != null || (watched & flags) != 0) {
                            if (version == null) version = ctx.requested.computeIfAbsent(pos, ignored -> new VoxyFaceDependencies(0));
                            ctx.audit.mark(pos, VoxyMeshAudit.REAL);
                            ctx.invalidate(pos, version);
                        }
                    }
                    if (ctx.keyPublication && (watched & 1) != 0 && (watched & flags) != 0)
                        flags = 1;
                    else if ((watched & flags) != 0)
                        snapshot = compose(ctx.engine, pos, ctx.acquireReal.invoke(ctx.engine, pos));
                }
            }
            Boolean previousEvent = NATIVE_EVENT.get();
            NATIVE_EVENT.set(Boolean.TRUE);
            try {
                invoke(router.getClass().getMethod("forwardEvent", borrowed.getClass(), int.class), router,
                        snapshot == null ? borrowed : snapshot, flags);
            } finally {
                if (previousEvent == null) NATIVE_EVENT.remove();
                else NATIVE_EVENT.set(previousEvent);
            }
        } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); }
        finally { if (snapshot != null) try { ctx.release.invoke(snapshot); } catch (ReflectiveOperationException e) { throw new IllegalStateException(e); } }
    }

    private static Object invoke(Method method, Object owner, Object... args) throws ReflectiveOperationException {
        try { return method.invoke(owner, args); }
        catch (java.lang.reflect.InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException runtime) throw runtime;
            if (e.getCause() instanceof Error error) throw error;
            throw e;
        }
    }

    /** Actual current renderer horizon, including VSS range expansion. */
    static int renderDistanceChunks() {
        Context ctx = current;
        return ctx == null || ctx.closed || !ctx.supported ? 0 : Math.max(0, (int) Math.ceil(ctx.distance * 32.0));
    }

    /** Called while Voxy constructs its normal/reverse-Z projection. */
    public static float farPlane(float original) {
        return VoxyRenderAccess.farPlane(original, renderDistanceChunks());
    }

    private static boolean missingBinding(Throwable failure) {
        // InvocationTargetException means a bound method ran and failed; its cause
        // may belong to an unrelated mod, not the renderer API.
        if (failure instanceof IllegalStateException && failure.getCause() != null) failure = failure.getCause();
        return failure instanceof NoSuchFieldException || failure instanceof NoSuchMethodException
                || failure instanceof ClassNotFoundException || failure instanceof IllegalAccessException
                || failure instanceof java.lang.reflect.InaccessibleObjectException;
    }

    public static void beginFrame(Object renderSystem) {
        VoxyNativeCache.maintain(renderSystem);
        Minecraft mc = Minecraft.getInstance();
        if (!isLevelActive(mc.level)) return;
        Context ctx = null;
        try {
            Object engine = field(renderSystem, "worldIn"), nodes = field(renderSystem, "nodeManager");
            synchronized (WORLDS) {
                ctx = WORLDS.get(engine);
                if (ctx == null) {
                    ctx = new Context(engine, nodes, mc.level);
                    WORLDS.put(engine, ctx);
                }
            }
            // Render-system replacement invalidates old callbacks without reusing another world's data.
            boolean binding = ctx.refinementNodes == null || ctx.nodes != nodes;
            if (binding) synchronized (ctx) {
                if (ctx.nodes != nodes) {
                    ctx.feedback.resetPending();
                    ctx.delivered.clear();
                    ctx.requested.values().forEach(VoxyPredictionBridge::invalidateVersion);
                    ctx.clearCached();
                }
                Object manager = field(nodes, "manager");
                ctx.nodes = nodes;
                ctx.refinementNodes = manager;
                ctx.supported = true;
                ctx.fastFaces = true;
                ctx.keyPublication = ctx.refinementNodes instanceof NodeCommit && VoxyRenderAccess.supportsKeyRemesh(nodes);
            }
            ctx.level = mc.level; ctx.dimension = mc.level.dimension();
            current = ctx;
            if (binding && ctx.keyPublication && ctx.dirty instanceof VoxyPendingSections pending)
                StrictLodVisibility.seedPublicationCoverage(nodes, pending);
            updatePredictionState();
            recheckSubdivisions(ctx);
            if (ctx.supported) status = meshHook && neighborHook && eventHook && detailHook ? "ready" : "waiting-for-render-hooks";
            int distance = VSSClientConfig.CONFIG.predictionDistanceBlocks;
            var session = dev.xantha.vss.api.VSSApi.clientSession();
            int serverDistance = session.isClientLodSessionActive() ? session.getEffectiveLodDistanceChunks() : 0;
            float desired = VoxyRenderAccess.renderDistance(ctx.configDistance(), serverDistance,
                    ctx.source != null && enabled() ? distance : 0);
            if (ctx.renderSystem != renderSystem || Float.compare(ctx.distance, desired) != 0) {
                ctx.capacity = VoxyTraversalCapacity.prepare(renderSystem, ctx.configDistance(), serverDistance,
                        ctx.source != null && enabled() ? distance : 0);
                ctx.setDistance.set(renderSystem, desired);
                ctx.distance = desired; ctx.renderSystem = renderSystem;
            }
            if (mc.player != null) {
                var look = mc.player.getLookAngle();
                ctx.vanillaRadius = mc.options.getEffectiveRenderDistance() * 16;
                ctx.view = new Maintenance(mc.player.getX(), mc.player.getZ(),
                        Math.max(distance, (int) Math.ceil(desired * 512)) + 1024);
                if (ctx.dirty instanceof VoxyPendingSections indexed) {
                    Source activeSource = ctx.source;
                    indexed.view(mc.player.getX(), mc.player.getZ(), look.x, look.z, distance,
                            activeSource == null || !enabled() ? FlightLead.NONE : activeSource.flightLead());
                }
            }
            ctx.flushUpdates();
        } catch (ReflectiveOperationException | java.lang.reflect.InaccessibleObjectException failure) {
            boolean structural = missingBinding(failure);
            status = (structural ? "unsupported:" : "binding-retry:") + failure.getClass().getSimpleName();
            if (structural && ctx != null) ctx.supported = false;
        }
    }

    static void rootUploaded(Object owner, long pos, boolean drawable) {
        Context ctx = current;
        if (ctx != null && ctx.keyPublication && ctx.nodes == owner && !ctx.closed
                && ctx.dirty instanceof VoxyPendingSections pending) pending.rootUploaded(pos, drawable);
    }

    /** Unload fires before Minecraft's forced loading-screen frame and renderer replacement. */
    public static boolean isLevelActive(net.minecraft.client.multiplayer.ClientLevel level) {
        var unloaded = unloadedLevel;
        return level != null && (unloaded == null || !unloaded.refersTo(level));
    }

    /** The client tick sees the installed level after the unload and forced loading-screen frame. */
    public static void levelLoaded(net.minecraft.client.multiplayer.ClientLevel level) {
        var unloaded = unloadedLevel;
        if (level != null && unloaded != null && !unloaded.refersTo(level)) unloadedLevel = null;
    }

    public static void levelUnloaded(net.minecraft.client.multiplayer.ClientLevel level) {
        unloadedLevel = new java.lang.ref.WeakReference<>(level);
        for (Context ctx : contexts()) if (ctx.level == level) {
            WORLDS.remove(ctx.engine, ctx);
            ctx.close();
            if (current == ctx) current = null;
            synchronized (SNAPSHOTS) { SNAPSHOTS.values().removeIf(stamp -> stamp.ownedBy(ctx)); }
        }
    }

    public static void renderClosed(Object renderSystem) {
        try {
            Object engine = field(renderSystem, "worldIn");
            Context ctx = WORLDS.remove(engine);
            if (ctx != null) { ctx.close(); if (current == ctx) current = null; }
        } catch (ReflectiveOperationException failure) { throw new IllegalStateException(failure); }
    }

    private static boolean canAttach(Context ctx, ResourceKey<Level> dimension) {
        return enabled() && meshHook && neighborHook && eventHook && detailHook && ctx != null && ctx.supported
                && !ctx.closed && ctx.level.dimension().equals(dimension);
    }

    /** Read-only check for the client tick. Null means the manager currently has no attachment. */
    public static boolean attachmentCurrent(ResourceKey<Level> dimension, Source source) {
        Context ctx = current;
        if (!canAttach(ctx, dimension)) return source == null;
        return source != null && ctx.attachedSource == source && ctx.source == source && !ctx.closed;
    }

    public static boolean attach(ResourceKey<Level> dimension, Source source) {
        Context ctx = current;
        if (!canAttach(ctx, dimension)) return false;
        // The overlay worker may hold this monitor for a whole publication batch.
        // Only skip it after the previous attachment has finished invalidating old meshes.
        if (source != null && ctx.attachedSource == source && ctx.source == source && !ctx.closed) return true;
        synchronized (ctx) {
            if (ctx.closed || current != ctx) return false;
            if (ctx.source != source) {
                ctx.attachedSource = null;
                Source previous = ctx.source;
                ctx.feedback.resetPending();
                ctx.source = source;
                if (ctx.range != null) ctx.range.clear();
                ctx.delivered.clear();
                if (previous != null) {
                    ctx.requested.values().forEach(VoxyPredictionBridge::invalidateVersion);
                    ctx.clearCached();
                    previous.releaseMapper(ctx);
                }
                // Publish the source before checking for its first tiles.
                if (previous != null || source.hasPublishedSections())
                    changed(source, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
                ctx.attachedSource = source;
                VSSLogger.info("VSS prediction now uses Voxy voxel meshing and rendering: " + dimension.location());
            }
        }
        return true;
    }

    public static boolean active(ResourceKey<Level> dimension) {
        Context ctx = current;
        return enabled() && ctx != null && ctx.supported && ctx.source != null
                && ctx.level.dimension().equals(dimension);
    }
    private static boolean enabled() { return VSSClientConfig.CONFIG.enablePrediction; }

    /** A display toggle changes native residency, not the lifetime of reusable prediction samples. */
    public static void updatePredictionState() {
        boolean enabled = enabled();
        for (Context ctx : contexts()) {
            if (ctx.closed || ctx.predictionEnabled == enabled) continue;
            synchronized (ctx) {
                if (ctx.closed || ctx.predictionEnabled == enabled) continue;
                ctx.predictionEnabled = enabled;
                ctx.feedback.resetPending();
                ctx.delivered.clear();
                ctx.withdrawals.clear();
                if (ctx.source == null) continue;
                // Revoke builds already running with the previous display state. Keep the
                // source/mapper and its reduced columns warm for a subsequent enable.
                ctx.requested.values().forEach(VoxyPredictionBridge::invalidateVersion);
                ctx.clearCached();
                ctx.notificationCursor = null;
                if (!enabled) {
                    // A last composition can be empty while an older predicted mesh is
                    // still resident. Check every observed position against current real data.
                    var positions = new ArrayList<>(ctx.requested.keySet());
                    // Removing an empty native parent also retires its predicted descendants.
                    positions.sort(Comparator.comparingInt(VoxyPredictionBridge::level).reversed());
                    ctx.withdrawals.addAll(positions);
                }
                ctx.dirty.addAll(ctx.requested.keySet());
                if (ctx.dirty instanceof VoxyPendingSections queue) {
                    var camera = ctx.view;
                    if (enabled && camera != null) queue.restoreRing(camera.x(), camera.z(), ctx.vanillaRadius);
                    else queue.cancelRestore();
                }
                ctx.flushUpdates();
            }
        }
    }

    /** real carries one acquired reference. Replacement transfers it to a raw untracked snapshot. */
    public static Object compose(Object engine, long pos, Object real) {
        return compose(engine,pos,real,true);
    }
    private static Object compose(Object engine, long pos, Object real, boolean promote) {
        Context ctx = WORLDS.get(engine);
        if (ctx == null || !ctx.supported || ctx.closed) return real;
        var token = ctx.requested.computeIfAbsent(pos, ignored -> new VoxyFaceDependencies(EPOCH.incrementAndGet()));
        Source source = enabled() ? ctx.source : null;
        if (source == null) return real;
        acquisitions.increment();
        // Center, border and notification reads of one version share the same immutable section.
        long version = token.get();
        if (ctx.keyPublication) version &= Long.MAX_VALUE;
        try {
            Object result;
            synchronized (token instanceof VoxyFaceDependencies deps ? deps.composition : token) {
                result = composeLocked(ctx, source, token, pos, real, promote);
            }
            if (promote && ctx.keyPublication) ctx.feedback.succeeded(pos, version, false);
            return result;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            if (!promote) {
                // A failed notification must not publish a fake empty section or cache
                // the native fallback as evidence of successful composition.
                if (real != null) try { ctx.release.invoke(real); }
                catch (ReflectiveOperationException release) { failure.addSuppressed(release); }
                throw new IllegalStateException("Voxy notification composition", failure);
            }
            ctx.failedPublication(pos, version, false, source, failure);
            return real;
        }
    }
    private static Object composeLocked(Context ctx, Source source, java.util.concurrent.atomic.AtomicLong token,
                                        long pos, Object real, boolean promote) throws ReflectiveOperationException {
        Object snapshot = null;
        SnapshotTarget target=null;
        try {
            long version = ctx.keyPublication ? observeVersion(token) : token.get();
            Object cached = ctx.cached(source, pos, version);
            if (cached != null) {
                if (real != null) ctx.release.invoke(real);
                cacheHits.increment(); return cached;
            }
            snapshotCacheMisses.increment();
            // Only bypass the overlay when native occupancy already contains every
            // child. Otherwise composition also repairs child bits and must still run.
            RealColumn authority = null;
            byte realChildren = real == null ? 0 : (byte) ctx.children.invoke(real);
            if (realChildren == (byte) 255) {
                authority = VoxyCompat.confirmedPredictionColumns(ctx.engine);
                if (fullyCovered(authority, level(pos), x(pos), y(pos), z(pos))) {
                    ctx.predictionOnly.remove(pos);
                    nativeOnly.increment();
                    return real;
                }
            }
            target=new SnapshotTarget(ctx,pos);
            if(!source.copySection(pos,ctx,promote,target)) {ctx.predictionOnly.remove(pos);return real;}
            snapshot=target.section;
            long[] result = target.get();
            VoxyRenderAccess.Voxels raw = real == null ? null : ctx.voxels.read(real);
            if (authority == null) authority = VoxyCompat.confirmedPredictionColumns(ctx.engine);
            // An authoritative empty column may have no stored section at all.
            NativeBlocks blocks = mergeAndInspect(result, raw, level(pos), x(pos), y(pos), z(pos),
                    authority, (long) ctx.skyLight << 56);
            // Voxy's child mask means occupancy, not permission to subdivide. Its traversal owns refinement.
            byte predictedChildren = children(result, level(pos));
            ctx.setChildren.invoke(snapshot, (byte) (predictedChildren | realChildren));
            // Do not hold native data's traversal behind prediction. Mixed nodes may
            // subdivide; their prediction-only descendants wait on their own samples.
            if (predictedChildren != 0 && realChildren == 0 && blocks.empty(raw))
                ctx.predictionOnly.add(pos);
            else ctx.predictionOnly.remove(pos);
            // children() scans the final merged block IDs, not just prediction occupancy.
            // An all-air parent can still have native descendants; keep the complete mask.
            SNAPSHOTS.put(snapshot, new SnapshotStamp(ctx.self(), pos, version, predictedChildren == 0,
                    (byte) (predictedChildren | realChildren)));
            if (promote && ctx.requested.get(pos) == token && ctx.version(pos) == version && ctx.source == source && !ctx.closed)
                ctx.cache(source, pos, version, snapshot);
            if (real != null) ctx.release.invoke(real);
            composed.increment();
            if (!promote) notificationCompositions.increment();
            return snapshot;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            if (target!=null && target.section != null) try { ctx.release.invoke(target.section); } catch (ReflectiveOperationException ignored) { }
            throw failure;
        }
    }
    private static final class SnapshotTarget implements java.util.function.Supplier<long[]> {
        final Context context;final long position;Object section;private long[] writable;
        SnapshotTarget(Context context,long position) {this.context=context;this.position=position;}
        public long[] get() {
            try {
                if (section == null) section = context.newSnapshot(position);
                if (writable == null) writable = context.voxels.writable(section);
                return writable;
            } catch(ReflectiveOperationException failure) {throw new IllegalStateException(failure);}
        }
    }

    static void mergeRealFace(long[] target,VoxyRenderAccess.Voxels real,int face,int lod,int sx,int sz,
                              RealColumn authoritative,long emptyAir) {
        mergeRealFace(target,real,face,lod,sx,0,sz,authoritative,emptyAir);
    }
    static void mergeRealFace(long[] target,VoxyRenderAccess.Voxels real,int face,int lod,int sx,int sy,int sz,
                              RealColumn authoritative,long emptyAir) {
        long[] data = real == null ? null : real.data();
        long uniform = real == null ? emptyAir : real.uniform();
        if (data == null && !air(uniform)) {
            Arrays.fill(target, 0, 1024, uniform);
            return;
        }
        // LOD 0 can infer ownership from blocks inside the octant, off the face.
        if (lod <= 4 && (data == null || lod > 0) && !authoritative.mayHaveCoverage(sx,sy,sz,lod)) {
            if (data == null) return;
            // Coverage-free coarse faces only need occupied cells. Keep the
            // strided X plane separate from contiguous Y planes and Z rows.
            int first = VoxyFaceData.index(face, 0);
            switch (face >> 1) {
                case 0 -> {
                    for (int i = 0; i < 1024; i++) {
                        long value = data[first + (i << 5)];
                        if (!air(value)) target[i] = value;
                    }
                }
                case 1 -> overlayBlocks(target, data, 0, first, 1024);
                case 2 -> {
                    for (int y = 0; y < 32; y++)
                        overlayBlocks(target, data, y << 5, first + (y << 10), 32);
                }
            }
            return;
        }
        int step = 1 << lod, span = 32 << lod;
        int group = Math.max(1, 16 / step), chunkSpan = Math.max(1, step / 16);
        boolean vertical = (face >> 1) != 1 && lod <= 4;
        for (int column = 0; column < 32; column += group) {
            int base = VoxyFaceData.index(face, column);
            int chunkX = Math.floorDiv(sx * span + (base & 31) * step, 16);
            int chunkZ = Math.floorDiv(sz * span + (base >> 5 & 31) * step, 16);
            int baseY = Math.floorDiv(sy * span + (base >> 10) * step, 16);
            // All heights on this strip share one native coverage lookup.
            int coverage = vertical ? authoritative.coverageMask(chunkX, baseY, chunkZ, 32 / group, lod) : 0;
            if (vertical && data == null && coverage == 0) continue;
            for (int row = 0; row < 32; row += group) {
                int first = VoxyFaceData.index(face, row * 32 + column);
                boolean replaceAir = vertical ? (coverage & 1 << (row / group)) != 0
                        : coversFaceCell(authoritative, first, sx, sy, sz, span, step, chunkSpan, lod);
                if (!replaceAir && data != null && lod == 0) {
                    replaceAir = hasRealBlocksInOctant(data, first);
                }
                if (data == null && !replaceAir) continue;
                for (int r = row; r < row + group; r++) {
                    for (int i = r * 32 + column, end = i + group; i < end; i++) {
                        long value = data == null ? uniform : data[VoxyFaceData.index(face, i)];
                        if (replaceAir || !air(value)) target[i] = value;
                    }
                }
            }
        }
    }

    private static boolean coversFaceCell(RealColumn authority, int index, int sx, int sy, int sz,
                                          int span, int step, int chunkSpan, int lod) {
        return authority.covers(Math.floorDiv(sx * span + (index & 31) * step, 16),
                Math.floorDiv(sy * span + (index >> 10) * step, 16),
                Math.floorDiv(sz * span + (index >> 5 & 31) * step, 16), chunkSpan, lod);
    }

    private static boolean hasRealBlocksInOctant(long[] data, int index) {
        int start = index & (16 << 10 | 16 << 5 | 16);
        for (int y = start; y < start + (16 << 10); y += 32 * 32) {
            for (int z = y; z < y + (16 << 5); z += 32) {
                for (int i = z; i < z + 16; i++) {
                    if (!air(data[i])) return true;
                }
            }
        }
        return false;
    }

    public interface RealColumn {
        boolean contains(int chunkX, int chunkZ);
        /** False proves no authoritative air for this aligned native section. */
        default boolean mayHaveCoverage(int sx,int sy,int sz,int lod) { return true; }
        default boolean containsSection(int chunkX,int sectionY,int chunkZ) { return contains(chunkX,chunkZ); }
        default boolean containsSectionAtLod(int x,int y,int z,int lod) { return containsSection(x,y,z); }
        default int coverageMask(int x,int firstY,int z,int count,int lod) {
            if(contains(x,z))return -1;
            int result=0;
            for(int i=0;i<count;i++)if(containsSectionAtLod(x,firstY+i,z,lod))result|=1<<i;
            return result;
        }
        default boolean covers(int x,int y,int z,int span) {
            return covers(x,y,z,span,0);
        }
        default boolean covers(int x,int y,int z,int span,int lod) {
            for(int dz=0;dz<span;dz++)for(int dx=0;dx<span;dx++)for(int dy=0;dy<span;dy++)
                if(!containsSectionAtLod(x+dx,y+dy,z+dz,lod))return false;
            return true;
        }
    }
    /** Known real air wins too. Non-air data always wins while the presence index is warming. */
    static void mergeReal(long[] target, long[] real, int lod, int sx, int sy, int sz, RealColumn authoritative) {
        mergeRealVoxels(target, real == null ? null : new VoxyRenderAccess.Voxels(real, 0), lod, sx, sy, sz, authoritative);
    }
    private static boolean hasBlocks(VoxyRenderAccess.Voxels real) {
        if (real.data() == null) return !air(real.uniform());
        return occupancy(real.data(), true) != 0;
    }
    static void mergeRealVoxels(long[] target, VoxyRenderAccess.Voxels real, int lod, int sx, int sy, int sz, RealColumn authoritative) {
        mergeRealVoxels(target, real, lod, sx, sy, sz, authoritative, 15L << 56);
    }
    static void mergeRealVoxels(long[] target, VoxyRenderAccess.Voxels real, int lod, int sx, int sy, int sz, RealColumn authoritative, long emptyAir) {
        mergeAndInspect(target, real, lod, sx, sy, sz, authoritative, emptyAir);
    }

    // Evidence belongs to this acquired native section only. Covered bulk copies
    // don't inspect their payload, so defer that scan until prediction-only is possible.
    enum NativeBlocks {
        EMPTY, PRESENT, UNCHECKED;
        boolean empty(VoxyRenderAccess.Voxels raw) {
            return this == EMPTY || this == UNCHECKED && !hasBlocks(raw);
        }
    }
    static NativeBlocks mergeAndInspect(long[] target, VoxyRenderAccess.Voxels real, int lod,
                                        int sx, int sy, int sz, RealColumn authoritative, long emptyAir) {
        int step = 1 << lod, bx = sx * (32 << lod), by = sy * (32 << lod), bz = sz * (32 << lod);
        long[] realData = real == null ? null : real.data();
        long uniform = real == null ? emptyAir : real.uniform();
        boolean uniformAir = realData == null && (real == null || air(uniform));
        if (realData == null && !uniformAir) {
            Arrays.fill(target, uniform);
            return NativeBlocks.PRESENT;
        }
        int populated = realData != null && lod == 0 ? occupancy(realData, false) : 0;
        if (populated == 255) {
            System.arraycopy(realData,0,target,0,32768);
            return NativeBlocks.PRESENT;
        }
        if (lod <= 4 && !authoritative.mayHaveCoverage(sx,sy,sz,lod)) {
            if (uniformAir || lod==0 && populated==0) { predictionOnlyMerges.increment(); return NativeBlocks.EMPTY; }
            if (lod>0) { sparseMerges.increment(); return overlayBlocks(target,realData,0,0,32768); }
        }
        int group = Math.max(1, 16 / step);
        for (int gz=0; gz<32; gz+=group) for (int gx=0; gx<32; gx+=group) {
            int cx=Math.floorDiv(bx+gx*step,16),cz=Math.floorDiv(bz+gz*step,16);
            int known=lod<=4?authoritative.coverageMask(cx,Math.floorDiv(by,16),cz,32/group,lod):0;
            if(lod<=4 && known==0 && uniformAir)continue;
            for (int gy=0; gy<32; gy+=group) {
                boolean exact=lod<=4?(known&1<<(gy/group))!=0:authoritative.covers(cx,Math.floorDiv(by+gy*step,16),cz,Math.max(1,step/16),lod);
                int octant = (gx >> 4) | (gz >> 4) << 1 | (gy >> 4) << 2;
                if (exact || lod == 0 && (populated & 1 << octant) != 0) {
                    for (int y=gy;y<gy+group;y++) for (int z=gz;z<gz+group;z++) {
                        int start=y<<10|z<<5|gx;
                        if (realData != null) System.arraycopy(realData,start,target,start,group);
                        else Arrays.fill(target,start,start+group,uniform);
                    }
                    continue;
                }
                if (uniformAir) continue;
                for (int y=gy; y<gy+group; y++) for (int z=gz; z<gz+group; z++) for (int x=gx; x<gx+group; x++) {
                    int i=y<<10|z<<5|x;
                    long value=realData[i];
                    if (!air(value)) target[i]=value;
                }
            }
        }
        if (uniformAir) return NativeBlocks.EMPTY;
        if (lod == 0) return populated == 0 ? NativeBlocks.EMPTY : NativeBlocks.PRESENT;
        return NativeBlocks.UNCHECKED;
    }
    // Coverage of the center alone does not establish the six boundary planes.
    // Coarser levels can still change geometry even with full native coverage.
    static boolean coveredLod0Neighborhood(long pos, RealColumn authority) {
        if (level(pos) != 0 || authority == null) return false;
        int x = x(pos), y = y(pos), z = z(pos);
        return fullyCovered(authority, 0, x, y, z)
                && fullyCovered(authority, 0, x - 1, y, z) && fullyCovered(authority, 0, x + 1, y, z)
                && fullyCovered(authority, 0, x, y - 1, z) && fullyCovered(authority, 0, x, y + 1, z)
                && fullyCovered(authority, 0, x, y, z - 1) && fullyCovered(authority, 0, x, y, z + 1);
    }

    static boolean fullyCovered(RealColumn authority, int lod, int sx, int sy, int sz) {
        if (lod < 0 || lod > 4 || !authority.mayHaveCoverage(sx,sy,sz,lod)) return false;
        int width = 2 << lod, all = -1 >>> (32-width);
        for (int z=0; z<width; z++) for (int x=0; x<width; x++) {
            int mask = authority.coverageMask(sx*width+x,sy*width,sz*width+z,width,lod);
            if ((mask & all) != all) return false;
        }
        return true;
    }

    // No authority for air: scan contiguous native storage, not 32K vertical
    // one-voxel groups. Ignore metadata/light when skipping an all-air run.
    // All callers supply whole eight-cell groups. Reuse the block-ID reduction
    // for native occupancy instead of rescanning 32K cells after composition.
    private static NativeBlocks overlayBlocks(long[] target, long[] data, int out, int start, int count) {
        NativeBlocks blocks = NativeBlocks.EMPTY;
        int delta = out - start;
        for (int i=start; i<start+count; i+=8) {
            long bits = data[i] | data[i+1] | data[i+2] | data[i+3]
                    | data[i+4] | data[i+5] | data[i+6] | data[i+7];
            if (air(bits)) continue;
            blocks = NativeBlocks.PRESENT;
            for (int j=i; j<i+8; j++) if (!air(data[j])) target[j+delta]=data[j];
        }
        return blocks;
    }

    static boolean air(long value) { return (value & (0xfffffL << 27)) == 0; }
    static byte children(long[] data, int lod) {
        return (byte) occupancy(data, lod == 0);
    }

    // X is contiguous: each aligned half-row belongs to exactly one octant. OR
    // preserves every block-ID bit without letting light or biome bits count.
    // Native LOD 0 merges need the exact mask, even though leaf traversal only
    // needs to know whether any block exists.
    private static int occupancy(long[] data, boolean anyBlock) {
        int mask = 0, i = 0;
        for (; i <= data.length - 16; i += 16) {
            long bits = data[i] | data[i+1] | data[i+2] | data[i+3]
                    | data[i+4] | data[i+5] | data[i+6] | data[i+7]
                    | data[i+8] | data[i+9] | data[i+10] | data[i+11]
                    | data[i+12] | data[i+13] | data[i+14] | data[i+15];
            if (air(bits)) continue;
            if (anyBlock) return 255;
            mask |= octantBit(i);
            if (mask == 255) return mask;
        }
        for (; i < data.length; i++) if (!air(data[i])) {
            if (anyBlock) return 255;
            mask |= octantBit(i);
        }
        return mask;
    }

    static int octantBit(int index) {
        int x = index & 31, z = index >> 5 & 31, y = index >> 10;
        return 1 << ((x >> 4) | (z >> 4) << 1 | (y >> 4) << 2);
    }

    public static void changed(Source source, int minX, int minZ, int maxX, int maxZ) {
        changed(source, minX, Integer.MIN_VALUE, minZ, maxX, Integer.MAX_VALUE, maxZ);
    }
    public static void changed(Source source, int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        changed(source,minX,minY,minZ,maxX,maxY,maxZ,pos->true);
    }
    public static void changed(Source source, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                               java.util.function.LongPredicate affects) {
            for (Context ctx : contexts()) if (ctx.source == source)
                changed(ctx,minX,minY,minZ,maxX,maxY,maxZ,affects,false);
    }
    /** Voxel source notifications include a 16-block face halo on every axis. */
    public static void surfaceChanged(Source source, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                      java.util.function.LongPredicate affects) {
        for (Context ctx : contexts()) if (ctx.source == source)
            changed(ctx,minX,minY,minZ,maxX,maxY,maxZ,affects,false,VoxyMeshAudit.PREDICTION,ctx.hasSkyLight());
    }
    public static void horizonChanged(Source source, int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                      java.util.function.LongPredicate affects) {
        for (Context ctx : contexts()) if (ctx.source == source)
            changed(ctx,minX,minY,minZ,maxX,maxY,maxZ,affects,false,VoxyMeshAudit.HORIZON,false);
    }
    private static void changed(Context ctx,int minX,int minY,int minZ,int maxX,int maxY,int maxZ,
                                java.util.function.LongPredicate affects,boolean real) {
        changed(ctx,minX,minY,minZ,maxX,maxY,maxZ,affects,real,real ? VoxyMeshAudit.REAL : VoxyMeshAudit.PREDICTION,real);
    }
    private static void changed(Context ctx,int minX,int minY,int minZ,int maxX,int maxY,int maxZ,
                                java.util.function.LongPredicate affects,boolean real,int cause,boolean faceHalo) {
        for (var entry : ctx.requested.intersect(minX,minY,minZ,maxX,maxY,maxZ)) {
            long pos = entry.getKey();
            if(!affects.test(pos))continue;
            synchronized (ctx) {
                if (ctx.closed || ctx.requested.get(pos) != entry.getValue()) continue;
                if (faceHalo && ctx.keyPublication && enabled() && entry.getValue() instanceof VoxyFaceDependencies deps) {
                    if (deps.skipsBorder(pos, minX + 16, minY == Integer.MIN_VALUE ? minY : minY + 16, minZ + 16,
                            maxX - 16, maxY == Integer.MAX_VALUE ? maxY : maxY - 16, maxZ - 16)) {
                        borderSkipped.increment();
                        continue;
                    }
                    if (!real && cause == VoxyMeshAudit.PREDICTION && ctx.fastFaces && deps.hasCoveredMesh()
                            && deps.skipsPrediction(pos, VoxyCompat.confirmedPredictionColumns(ctx.engine))) {
                        coveredPredictionSkipped.increment();
                        continue;
                    }
                }
                ctx.audit.mark(pos, cause);
                ctx.invalidate(pos, entry.getValue());
                if (real) {
                    ctx.revokeInput(pos);
                    ctx.feedback.cancelRemesh(pos);
                }
                ctx.dirty.add(pos);
            }
        }
        // The first change revokes the old inputs immediately. Further prediction
        // publications share the pending version until a reader borrows inputs.
    }
    /** A source update is pending before Voxy has even queued its mesh task. */
    static boolean notificationsPending(ResourceKey<Level> dimension, int minX, int minZ, int maxX, int maxZ) {
        for (Context ctx : contexts()) if (!ctx.closed && dimension.equals(ctx.dimension)) {
            // Expiry moves deferred -> dirty; publication moves dirty -> notifying -> deferred.
            // Check both sides of that cycle without taking the renderer lock.
            if (ctx.keyPublication && ctx.feedback.pending(minX, minZ, maxX, maxZ)) return true;
            if (ctx.dirty instanceof VoxyPendingSections indexed) {
                if (indexed.intersects(minX,minZ,maxX,maxZ)) return true;
            } else for (long pos : ctx.dirty) if (intersectsChunks(pos, minX, minZ, maxX, maxZ)) return true;
            // Read after the queue: the worker sets notifying before removing its dirty entry.
            Long notifying = ctx.notifying;
            if (notifying != null && intersectsChunks(notifying, minX, minZ, maxX, maxZ)) return true;
            if (ctx.keyPublication && ctx.feedback.pending(minX, minZ, maxX, maxZ)) return true;
        }
        return false;
    }
    private static boolean intersectsChunks(long pos, int minX, int minZ, int maxX, int maxZ) {
        long span = 2L << level(pos), bx = (long)x(pos)*span, bz = (long)z(pos)*span;
        return bx <= maxX && bz <= maxZ && bx + span > minX && bz + span > minZ;
    }
    /** Ingest events run before their ticket settles. Publish real air after the last pending section too. */
    public static void realColumnSettled(int chunkX, int chunkZ) {
        VoxyCompat.settlePredictionColumn(chunkX, chunkZ);
        for (Context ctx : contexts()) if (ctx.source != null && !ctx.closed && ctx.supported
                && VoxyCompat.confirmedPredictionColumn(ctx.engine, chunkX, chunkZ)) {
            changed(ctx,chunkX*16-16,Integer.MIN_VALUE,chunkZ*16-16,
                    chunkX*16+32,Integer.MAX_VALUE,chunkZ*16+32,pos->true,true);
        }
    }
    /** Native community transports must never settle a same-coordinate column in another engine. */
    public static void realColumnSettled(Object engine, int chunkX, int chunkZ) {
        VoxyCompat.settlePredictionColumn(engine, chunkX, chunkZ);
        for (Context ctx : contexts()) if (ctx.engine == engine && ctx.source != null && !ctx.closed && ctx.supported
                && VoxyCompat.confirmedPredictionColumn(engine, chunkX, chunkZ)) {
            changed(ctx,chunkX*16-16,Integer.MIN_VALUE,chunkZ*16-16,
                    chunkX*16+32,Integer.MAX_VALUE,chunkZ*16+32,pos->true,true);
        }
    }
    /** Revoke composition evidence after the native update, including unchanged/all-air writes. */
    static void rangeSectionWritten(Object engine, int x, int y, int z) {
        Context ctx = WORLDS.get(engine);
        if (ctx != null && ctx.range != null && ctx.range.used())
            ctx.range.invalidate(position(0, x >> 1, y >> 1, z >> 1));
    }

    static void realSectionCommitted(Object engine,int x,int y,int z) {
        for(Context ctx:contexts())if(ctx.engine==engine && ctx.source!=null && !ctx.closed && ctx.supported) {
            changed(ctx,x*16-16,y*16-16,z*16-16,x*16+32,y*16+32,z*16+32,pos->true,true);
        }
    }
    public static void detach(Source source) {
        // This path restores native data in a world that remains visible. World unload
        // retires the context first, so it never queues a rebuild of a disappearing scene.
        for (Context ctx : contexts()) synchronized (ctx) {
            if (ctx.closed || ctx.source != source) continue;
            ctx.attachedSource = null;
            ctx.source = null; source.releaseMapper(ctx);
            if (ctx.range != null) ctx.range.clear();
            ctx.feedback.resetPending();
            ctx.delivered.clear();
            ctx.clearCached(); ctx.requested.values().forEach(VoxyPredictionBridge::invalidateVersion);
            ctx.dirty.addAll(ctx.requested.keySet());
        }
    }
    private static List<Context> contexts() { synchronized (WORLDS) { return List.copyOf(WORLDS.values()); } }
    public static void reset() {
        var contexts = contexts();
        synchronized (WORLDS) { WORLDS.clear(); }
        contexts.forEach(Context::close);
        current = null; SNAPSHOTS.clear();
    }
    public static Map<String, Object> diagnostics() {
        Context ctx = current;
        long predictionQueued = predictionMeshTasks.sum(), nativeQueued = nativeEventMeshTasks.sum();
        long otherQueued = otherMeshTasks.sum();
        return Map.ofEntries(Map.entry("status", status), Map.entry("active", ctx != null && active(ctx.level.dimension())),
                Map.entry("nativeOnlyBypasses", nativeOnly.sum()), Map.entry("predictionOnlyMerges", predictionOnlyMerges.sum()),
                Map.entry("blockOnlyMerges", sparseMerges.sum()),
                Map.entry("sectionsComposed", composed.sum()), Map.entry("remeshNotifications", notified.sum()),
                Map.entry("requestedSections", ctx == null ? 0 : ctx.requested.size()), Map.entry("sectionAcquisitions", acquisitions.sum()),
                Map.entry("keyPublication", ctx != null && ctx.keyPublication),
                Map.entry("foldedKeyNotifications", foldedKeyNotifications.sum()),
                Map.entry("keyRemeshNotifications", keyRemeshNotifications.sum()),
                Map.entry("meshOccupancyNotifications", meshOccupancyNotifications.sum()),
                Map.entry("staleNodeResults", staleNodeResults.sum()),
                Map.entry("mergedInvalidations", mergedInvalidations.sum()),
                Map.entry("versionInvalidations", versionInvalidations.sum()),
                Map.entry("notificationCompositions", notificationCompositions.sum()),
                Map.entry("snapshotCacheMisses", snapshotCacheMisses.sum()),
                Map.entry("snapshotCacheHits", cacheHits.sum()), Map.entry("cachedSnapshots", ctx == null ? 0 : ctx.cachedCount()),
                Map.entry("unchangedNotifications",unchangedNotifications.sum()),Map.entry("blockNotifications",blockNotifications.sum()),
                Map.entry("earlyUnchangedNotifications",earlyUnchangedNotifications.sum()),
                Map.entry("childNotifications",childNotifications.sum()),
                Map.entry("neighborRefreshes", neighborRefreshes.sum()),
                Map.entry("neighborAlreadyDirty", neighborAlreadyDirty.sum()),
                Map.entry("neighborUnreadSkipped", neighborUnreadSkipped.sum()),
                Map.entry("borderSkipped", borderSkipped.sum()),
                Map.entry("coveredPredictionSkipped", coveredPredictionSkipped.sum()),
                Map.entry("neighborFaceReads",faceReads.sum()),Map.entry("neighborFaceSnapshotHits",faceSnapshotHits.sum()),
                Map.entry("cachedSnapshotBytes", ctx == null ? 0L : ctx.snapshotBytes()),
                Map.entry("coldSnapshots", ctx == null ? 0 : ctx.coldCount()),
                Map.entry("coldFaceHits", coldHits.sum()), Map.entry("snapshotDemotions", demotions.sum()),
                Map.entry("quadCompression", VoxyQuadCompression.diagnostics()),
                Map.entry("nativeCache", VoxyNativeCache.diagnostics(ctx == null ? null : ctx.engine)),
                Map.entry("bufferResidency", VoxyBufferResidency.diagnostics()),
                Map.entry("subdivisionWaiters", ctx == null ? 0 : ctx.subdivisionWaiters.size()),
                Map.entry("pendingNotifications", ctx == null ? 0 : ctx.dirty.size()),
                Map.entry("nodeWarnings", ctx == null ? Map.of() : ctx.nodeWarnings.snapshot()),
                Map.entry("publicationFeedback", ctx == null ? Map.of() : ctx.feedback.snapshot()),
                Map.entry("publicationCoverage", ctx != null && ctx.dirty instanceof VoxyPendingSections pending
                        ? pending.coverageDiagnostics() : Map.of()),
                Map.entry("pendingWithdrawals", ctx == null ? 0 : ctx.withdrawals.size()),
                Map.entry("unwatchedNotifications",unwatchedNotifications.sum()),
                Map.entry("updateBatches", updateBatches.sum()), Map.entry("updateNanos", updateNanos.sum()),
Map.entry("emptyWithdrawals", emptyWithdrawals.sum()),
                Map.entry("meshTasksQueuedTotal", predictionQueued + nativeQueued + otherQueued),
                Map.entry("meshResults", StrictVoxyPipeline.diagnostics()),
                Map.entry("meshLifetime", StrictVoxyPipeline.lifetimeDiagnostics()),
                Map.entry("meshAudit", VoxyMeshAudit.metrics()),
                Map.entry("meshTasksQueued", Map.of("predictionNotification", predictionQueued,
                        "nativeSectionEvent", nativeQueued, "other", otherQueued)),
                Map.entry("emptyAfterDelivery", emptyAfterDelivery.sum()),
                Map.entry("emptyAfterComposition", emptyAfterComposition.sum()),
                Map.entry("airMeshBypasses", airMeshBypasses.sum()),
                Map.entry("airMeshFallbacks", airMeshFallbacks.sum()),
                Map.entry("nativeMeshBacklog", ctx == null ? -1 : ctx.nativeMeshBacklog),
                Map.entry("traversalCapacity", ctx == null || ctx.capacity == null ? Map.of() : ctx.capacity.snapshot()));
    }

    /** Probe only the active world's native LOD 0. No section acquisition on the render thread. */
    public static VoxyRangeCache.Section rangeSection(Level level, int x, int y, int z) {
        Context ctx = current;
        if (ctx == null || ctx.level != level || !ctx.isOpen() || ctx.range == null)
            return VoxyRangeCache.UNKNOWN;
        if (level.isOutsideBuildHeight(y)) return VoxyRangeCache.UNKNOWN;
        return ctx.range.lookup(position(0, x >> 5, y >> 5, z >> 5));
    }

    private static final class Context implements Mapper, RealColumn {
        final VoxyRangeCache range;

        private VoxyRangeCache.Section readRange(long pos, Method state) throws ReflectiveOperationException {
            synchronized (this) {
                if (closed || source == null) return VoxyRangeCache.UNKNOWN;
                refAcquire.invoke(engine);
            }
            try {
                Object section = acquireReal.invoke(engine, pos);
                try {
                    return VoxyRangeCache.decode(section == null ? null : voxels.read(section),
                            id -> (BlockState)state.invoke(mapper, id), VoxyCompat.confirmedPredictionColumns(engine),
                            x(pos), y(pos), z(pos));
                } finally {
                    if (section != null) release.invoke(section);
                }
            } finally {
                refRelease.invoke(engine);
            }
        }

        final VoxyMeshAudit audit = new VoxyMeshAudit();
        final VoxyNodeWarnings nodeWarnings = new VoxyNodeWarnings();
        final Object engine, mapper;
        final int skyLight;
        volatile Object nodes;
        volatile Object refinementNodes;
        volatile boolean keyPublication;
        volatile net.minecraft.client.multiplayer.ClientLevel level;
        volatile ResourceKey<Level> dimension;
        volatile Source source, attachedSource;
        volatile boolean supported = true, closed;
        volatile boolean fastFaces = true;
        final VoxyPublicationFeedback feedback = new VoxyPublicationFeedback();
        volatile boolean predictionEnabled = enabled();
        final java.util.concurrent.ConcurrentLinkedQueue<Long> withdrawals = new java.util.concurrent.ConcurrentLinkedQueue<>();
        float distance = Float.NaN;
        volatile Object renderSystem;
        volatile int vanillaRadius = 192;
        volatile Maintenance view;
        volatile long nextMaintenance;
        volatile int nativeMeshBacklog = -1;
        VoxyTraversalCapacity capacity;
        VoxySectionPruner pruner = new VoxySectionPruner();
        final VoxyRenderAccess.Sections voxels;
        final Method children, create, acquire, release, setChildren, acquireReal, worldEvent, blockId, biomeId;
        final Method refAcquire, refRelease;
        final VoxyRenderAccess.Distance setDistance;
        final Object config;
        final java.lang.reflect.Field configDistance;
        boolean worldHeld;
        final VoxySectionVersions requested = new VoxySectionVersions();
        final Set<Long> dirty = new VoxyPendingSections();
        final Map<Long,Delivered> delivered = new ConcurrentHashMap<>();
        volatile Long notifying;
        Iterator<Long> notificationCursor;
        final Set<Long> predictionOnly = ConcurrentHashMap.newKeySet();
        final VoxySubdivisionWaiters subdivisionWaiters = new VoxySubdivisionWaiters();
        long lastSubdivisionCheck;
        final java.util.concurrent.atomic.AtomicBoolean scheduled = new java.util.concurrent.atomic.AtomicBoolean();
        final Map<BlockState, Integer> blocks = new ConcurrentHashMap<>();
        final Map<String, Integer> biomes = new ConcurrentHashMap<>();
        final LinkedHashMap<Long, CachedSection> cachedSections = new LinkedHashMap<>(64, .75f, true);
        private final java.lang.ref.WeakReference<Context> self = new java.lang.ref.WeakReference<>(this);
        Context(Object engine, Object nodes, net.minecraft.client.multiplayer.ClientLevel level) throws ReflectiveOperationException {
            this.engine = engine; this.nodes = nodes; this.level = level; this.dimension = level.dimension();
            realSections = VoxyRealCoverage.of(engine);
            realSections.verticalRange(level.getMinSection(),level.getSectionsCount());
            skyLight = level.dimensionType().hasSkyLight() ? 15 : 0;
            Class<?> section = Class.forName("me.cortex.voxy.common.world.WorldSection");
            voxels = new VoxyRenderAccess.Sections(section); children = section.getMethod("getNonEmptyChildren");
            VoxySectionPosition.bind(engine.getClass());
            create = section.getMethod("_createRawUntrackedUnsafeSection", int.class, int.class, int.class, int.class);
            acquire = section.getMethod("acquire"); release = section.getMethod("release");
            setChildren = section.getMethod("_unsafeSetNonEmptyChildren", byte.class);
            acquireReal = engine.getClass().getMethod("acquireIfExists", long.class);
            worldEvent = nodes.getClass().getMethod("worldEvent", section, int.class, int.class);
            mapper = engine.getClass().getMethod("getMapper").invoke(engine);
            VoxyRangeCache reader = null;
            try {
                Method state = mapper.getClass().getMethod("getBlockStateFromBlockId", int.class);
                if (BlockState.class.isAssignableFrom(state.getReturnType()))
                    reader = new VoxyRangeCache(pos -> readRange(pos, state));
            } catch (NoSuchMethodException | SecurityException ignored) { }
            range = reader;
            blockId = mapper.getClass().getMethod("getIdForBlockState", BlockState.class);
            biomeId = mapper.getClass().getMethod("getIdForBiome", net.minecraft.core.Holder.class);
            refAcquire = engine.getClass().getMethod("acquireRef"); refRelease = engine.getClass().getMethod("releaseRef");
            setDistance = VoxyRenderAccess.Distance.bind(Class.forName("me.cortex.voxy.client.core.VoxyRenderSystem"));
            Class<?> configType = Class.forName("me.cortex.voxy.client.config.VoxyConfig");
            config = configType.getField("CONFIG").get(null); configDistance = configType.getField("sectionRenderDistance");
            refAcquire.invoke(engine); worldHeld = true;
        }
        float configDistance() throws IllegalAccessException { return ((Number) configDistance.get(config)).floatValue(); }
        /** A single token still identifies its stamps after its referent has been cleared. */
        java.lang.ref.WeakReference<Context> self() { return self; }
        synchronized void close() {
            if (closed) return;
            closed = true;
            if (range != null) range.clear();
            self.clear();
            attachedSource = null;
            Source previous = source; source = null;
            if (previous != null) previous.releaseMapper(this);
            dirty.clear(); withdrawals.clear(); notificationCursor = null; requested.clear(); predictionOnly.clear();
            feedback.resetPending();
            delivered.clear();
            synchronized (pruner) { pruner.reset(); }
            subdivisionWaiters.clear();
            clearCached();
            if (!scheduled.get()) releaseWorld();
        }
        private synchronized void releaseWorld() {
            if (!worldHeld) return;
            worldHeld = false;
            try { refRelease.invoke(engine); }
            catch (ReflectiveOperationException e) { VSSLogger.error("VSS overlay world reference release failed", e); }
        }
        public boolean isOpen() { return !closed && source != null; }
        public boolean hasSkyLight() { return skyLight != 0; }
        @Override public boolean fullSkyFeatures() { return skyLight == 15; }
        public long map(BlockState state, String biome) {
            if (state == null || state.isAir()) return (long) skyLight << 56;
            Integer block = blocks.get(state);
            if (block == null) block = blocks.computeIfAbsent(state, s -> number(blockId, s));
            Integer bio = biomes.get(biome);
            if (bio == null) bio = biomes.computeIfAbsent(biome, b -> {
                var registry = level.registryAccess().registryOrThrow(net.minecraft.core.registries.Registries.BIOME);
                var key = net.minecraft.resources.ResourceLocation.tryParse(b);
                var holder = key == null ? null : registry.getHolder(net.minecraft.resources.ResourceKey.create(
                        net.minecraft.core.registries.Registries.BIOME, key)).orElse(null);
                if (holder == null) holder = registry.getHolder(net.minecraft.world.level.biome.Biomes.PLAINS).orElseThrow();
                return number(biomeId, holder);
            });
            int light = Math.min(15, state.getLightEmission()) << 4 | skyLight;
            return (long) light << 56 | (long) bio << 47 | (long) block << 27;
        }
        private final VoxyRealCoverage realSections;
        public boolean contains(int chunkX, int chunkZ) {
            return VoxyCompat.coveredForRefinement(engine, realSections, chunkX, chunkZ);
        }
        // Notification delivery holds Context's lifecycle monitor and may request a section.
        // Cache readers already own a per-position token: never acquire that lifecycle monitor here.
        // Guard both tiers with cachedSections. Never release a lease or invoke native methods
        // while holding this lock. A plane remains immutable after eviction.
        private LinkedHashMap<Long, ColdFaces> cold;
        // Availability-returning meshers acquire whole sections and never consume these planes.
        private int hotLimit() {
            return !DISABLE_COLD_FACES && fastFaces && VoxyFaceData.nativeLayoutVerified ? FULL_WITH_FACES : SNAPSHOT_SLOTS;
        }
        private void disableFastFaces() {
            LinkedHashMap<Long, ColdFaces> retired;
            synchronized (cachedSections) {
                fastFaces = false;
                retired = cold;
                cold = null;
            }
            if (retired != null) retired.values().forEach(f -> f.lease.close());
        }
        int coldCount() { synchronized (cachedSections) { return cold == null ? 0 : cold.size(); } }
        long snapshotBytes() {
            synchronized (cachedSections) { return cachedSections.size() * 262160L + coldCount() * FACE_BYTES; }
        }
        long[] cachedFaces(Source owner, long pos, long version) {
            synchronized (cachedSections) {
                ColdFaces hit = cold == null ? null : cold.get(pos);
                return hit != null && hit.source == owner && hit.version == version && !closed && source == owner
                        ? hit.planes : null;
            }
        }
        private void demote(long pos, CachedSection entry) throws ReflectiveOperationException {
            try {
                if (hotLimit() == SNAPSHOT_SLOTS || closed || source != entry.source || version(pos) != entry.version) return;
                Retention lease = entry.source.retainSection(FACE_BYTES);
                if (lease == null) return;
                ColdFaces retired = null;
                try {
                    long[] planes = new long[6144];
                    var raw = voxels.read(entry.section);
                    for (int face = 0; face < 6; face++) copyNativeFace(raw, face, planes, face * 1024);
                    synchronized (cachedSections) {
                        if (hotLimit() == SNAPSHOT_SLOTS || closed || source != entry.source
                                || version(pos) != entry.version || cachedSections.containsKey(pos)) return;
                        if (cold == null) cold = new LinkedHashMap<>(64, .75f, true);
                        retired = cold.put(pos, new ColdFaces(entry.source, entry.version, planes, lease));
                        lease = null;
                        if (cold.size() > SNAPSHOT_SLOTS - FULL_WITH_FACES) retired = cold.remove(cold.keySet().iterator().next());
                        demotions.increment();
                    }
                } finally {
                    if (lease != null) lease.close();
                    if (retired != null) retired.lease.close();
                }
            } finally { releaseCached(entry); }
        }
        int cachedCount() { synchronized (cachedSections) { return cachedSections.size(); } }
        Object cached(Source owner, long pos, long version) throws ReflectiveOperationException {
            CachedSection stale;
            synchronized (cachedSections) {
                CachedSection entry = cachedSections.get(pos);
                if (entry == null) return null;
                if (entry.source == owner && entry.version == version && !closed) {
                    // Keep reference acquisition atomic with removal from the cache.
                    acquire.invoke(entry.section); return entry.section;
                }
                // A concurrent face reader may have captured an older version than this entry.
                if (source != owner || version != version(pos)) return null;
                stale = cachedSections.remove(pos);
            }
            releaseCached(stale); return null;
        }
        void cache(Source owner, long pos, long version, Object section) throws ReflectiveOperationException {
            // Make room before reserving the replacement: a full shared budget
            // must still allow the cache working set to follow a teleport.
            CachedSection displaced;
            ColdFaces oldFaces;
            long oldest = pos;
            synchronized (cachedSections) {
                if (closed || source != owner || version != version(pos)) return;
                CachedSection current = cachedSections.get(pos);
                if (current != null && current.source == owner && current.version == version) return;
                oldFaces = cold == null ? null : cold.remove(pos);
                if (current == null && cachedSections.size() >= hotLimit())
                    oldest = cachedSections.keySet().iterator().next();
                displaced = cachedSections.remove(oldest);
            }
            if (oldFaces != null) { oldFaces.lease.close(); oldFaces = null; }
            if (oldest == pos) releaseCached(displaced);
            else demote(oldest, displaced);
            Retention lease = owner.retainSection(262160L);
            if (lease == null) {
                synchronized (cachedSections) {
                    displaced = cachedSections.isEmpty() ? null
                            : cachedSections.remove(cachedSections.keySet().iterator().next());
                }
                if (displaced == null) return;
                releaseCached(displaced); lease = owner.retainSection(262160L);
                if (lease == null) return;
            }
            try { acquire.invoke(section); }
            catch (ReflectiveOperationException | RuntimeException failure) { lease.close(); throw failure; }
            var entry = new CachedSection(owner, version, section, lease);
            var retired = new ArrayList<CachedSection>(2);
            synchronized (cachedSections) {
                if (closed || source != owner || version != version(pos)) retired.add(entry);
                else {
                    oldFaces = cold == null ? null : cold.remove(pos);
                    CachedSection previous = cachedSections.put(pos, entry);
                    if (previous != null) retired.add(previous);
                    while (cachedSections.size() > hotLimit())
                        retired.add(cachedSections.remove(cachedSections.keySet().iterator().next()));
                }
            }
            if (oldFaces != null) oldFaces.lease.close();
            retired.forEach(this::releaseCached);
        }
        private void releaseCached(CachedSection entry) {
            if (entry == null) return;
            try { release.invoke(entry.section); }
            catch (ReflectiveOperationException failure) { throw new IllegalStateException("Voxy snapshot release", failure); }
            finally { entry.retention.close(); }
        }
        void invalidateCached(long pos) {
            CachedSection retired;
            ColdFaces old;
            synchronized (cachedSections) {
                retired = cachedSections.remove(pos);
                old = cold == null ? null : cold.remove(pos);
            }
            if (old != null) old.lease.close();
            releaseCached(retired);
        }
        void invalidate(long pos, java.util.concurrent.atomic.AtomicLong token) {
            if (keyPublication) {
                long previous = token.get();
                if (previous < 0) {
                    mergedInvalidations.increment();
                    return;
                }
                token.getAndSet(EPOCH.incrementAndGet() | Long.MIN_VALUE);
                if (previous != 0) versionInvalidations.increment();
            } else {
                invalidateVersion(token);
            }
            invalidateCached(pos);
        }
        void clearCached() {
            List<CachedSection> retired;
            LinkedHashMap<Long, ColdFaces> old;
            synchronized (cachedSections) {
                retired = new ArrayList<>(cachedSections.values());
                cachedSections.clear();
                old = cold;
                cold = null;
            }
            if (old != null) old.values().forEach(f -> f.lease.close());
            retired.forEach(this::releaseCached);
        }
        private int number(Method method, Object value) {
            try { return ((Number) method.invoke(mapper, value)).intValue(); }
            catch (ReflectiveOperationException failure) { throw new IllegalStateException("Voxy mapper call", failure); }
        }
        void flushUpdates() {
            if (!dirty.isEmpty() || !withdrawals.isEmpty() || view != null && System.nanoTime() >= nextMaintenance
                    || keyPublication && feedback.due(System.nanoTime())) schedule();
        }
        Delivered notificationContent(long pos,Object section,NotificationInput input) throws ReflectiveOperationException {
            Source owner=source;
            VoxySectionSignature.Value faces=null;
            VoxySectionSignature.Value[] realFaces=null;
            if(owner!=null && enabled() && owner.compareNotificationFaces()) {
                realFaces=new VoxySectionSignature.Value[6];
                try(var scratch=VoxyNotificationScratch.borrow()) {
                long[][] border=scratch.faces;
                int lod=level(pos),sx=x(pos),sy=y(pos),sz=z(pos);
                for(int direction=0;direction<6;direction++) {
                    int nx=sx+(direction==0?-1:direction==1?1:0),ny=sy+(direction==2?-1:direction==3?1:0),
                            nz=sz+(direction==4?-1:direction==5?1:0);
                    long neighbor=position(lod,nx,ny,nz);int face=direction^1;
                    Object real=acquireReal.invoke(engine,neighbor);
                    try {
                        var raw=real==null?null:voxels.read(real);
                        realFaces[direction]=VoxySectionSignature.face(raw,face);
                        if(!uniformSolid(raw) && owner.copyFace(neighbor,this,face,border[direction]))
                            mergeRealFace(border[direction],raw,face,lod,nx,ny,nz,VoxyCompat.confirmedPredictionColumns(engine),(long)skyLight<<56);
                        else copyNativeFace(raw,face,border[direction],0);
                    } finally {if(real!=null)release.invoke(real);}
                }
                faces=VoxySectionSignature.faces(border);
                }
            }
            return new Delivered(VoxySectionSignature.section(voxels.read(section)),(byte)children.invoke(section),faces,realFaces,input);
        }
        void revokeInput(long pos) {
            delivered.computeIfPresent(pos,(key,previous)->previous.input==null?previous:
                    new Delivered(previous.blocks,previous.children,previous.faces,previous.realFaces,null));
        }
        void revokeNeighborInputs(long pos,VoxyRenderAccess.Voxels real) {
            int lod=level(pos),sx=x(pos),sy=y(pos),sz=z(pos);
            for(int face=0;face<6;face++) {
                long neighbor=position(lod,sx+(face==0?-1:face==1?1:0),
                        sy+(face==2?-1:face==3?1:0),sz+(face==4?-1:face==5?1:0));
                var token=requested.get(neighbor);
                if(token==null)continue;
                // Native center/occupancy events still flow. Only omit VSS's synthetic
                // reverse edge if this exact consumer never read that direction.
                if (keyPublication && enabled() && token instanceof VoxyFaceDependencies deps && deps.canSkip(face ^ 1)) {
                    neighborUnreadSkipped.increment();
                    continue;
                }
                var previous=delivered.get(neighbor);
                // Evidence belongs to this consumer's last delivered output. A global
                // native-face cache could let another reader hide its stale border.
                if(previous!=null && previous.realFaces!=null
                        && previous.realFaces[face^1].equals(VoxySectionSignature.face(real,face)))continue;
                audit.neighbor(neighbor, face ^ 1, real);
                invalidate(neighbor, token);
                revokeInput(neighbor);
                if (dirty.add(neighbor)) neighborRefreshes.increment();
                else neighborAlreadyDirty.increment();
            }
        }
        void notifySection(Object section,int flags) throws ReflectiveOperationException {
            NOTIFICATION_SECTION.set(section);
            try {worldEvent.invoke(nodes,section,flags,0);} finally {NOTIFICATION_SECTION.remove();}
        }
        void withdraw(long pos) throws ReflectiveOperationException {
            if (keyPublication) {
                BuildStamp stamp = new BuildStamp(this, pos, observe(pos));
                VoxyRenderAccess.withdraw(nodes, pos, mesh -> BUILDS.put(mesh, stamp));
            } else {
                VoxyRenderAccess.withdraw(nodes, pos);
            }
        }
        private boolean publishByKey(long pos, long version, Source owner) throws ReflectiveOperationException {
            synchronized (this) {
                if (closed) return false;
                if (version != version(pos) || owner != (enabled() ? source : null)) {
                    dirty.add(pos);
                    return false;
                }
                // Keep the existing enqueue-origin telemetry for the native router callback.
                NOTIFICATION_SECTION.set(this);
                try {
                    boolean track = owner != null && version >= 0;
                    boolean merged = track && feedback.merge(pos, System.nanoTime());
                    // A second edit can queue the claimed key before we enter this lock.
                    // A fresh dispatch covers everything up to this point; notifying still
                    // fences the handoff. Never drain after native calls (reentrant edits),
                    // on deferred requests, or when restoring/withdrawing real geometry.
                    Long claimed = notifying;
                    boolean duplicate = track && !merged && claimed != null && claimed == pos && dirty.remove(claimed);
                    if (VoxyRenderAccess.remeshWatched(nodes, pos, !merged)) {
                        if (merged) return false;
                        if (duplicate) foldedKeyNotifications.increment();
                        if (track) feedback.remesh(pos, System.nanoTime(), version);
                        keyRemeshNotifications.increment();
                        notified.increment();
                        blockNotifications.increment();
                        return true;
                    }
                    // Watch changes can divert this attempt away from native remeshing.
                    if (duplicate) dirty.add(claimed);
                    feedback.cancelRemesh(pos);
                    if (!VoxyRenderAccess.watchesChildren(nodes, pos)) return false;
                } finally {
                    NOTIFICATION_SECTION.remove();
                }
            }
            // A native child-only watcher has no mesh request to carry its mask.
            // Only compose its center. The ordinary publication path never reads faces here.
            Object section = compose(engine, pos, acquireReal.invoke(engine, pos), false);
            if (section == null) section = empty(pos);
            try {
                synchronized (this) {
                    if (closed) return false;
                    if (version != version(pos) || owner != (enabled() ? source : null)
                            || VoxyRenderAccess.watchesBlocks(nodes, pos)) {
                        dirty.add(pos);
                    } else if (VoxyRenderAccess.watchesChildren(nodes, pos)) {
                        notifySection(section, 2);
                        feedback.succeeded(pos, version, false);
                        notified.increment();
                        childNotifications.increment();
                        return true;
                    }
                }
            } finally {
                release.invoke(section);
            }
            return false;
        }

        private synchronized void failedPublication(long pos, long version, boolean withdrawal, Source owner, Exception failure) {
            if (closed || owner != (enabled() ? source : null) || version != version(pos)) return;
            if (withdrawal && enabled()) return;
            feedback.cancelRemesh(pos);
            if (feedback.retry(pos, version, withdrawal)) {
                if (withdrawal) withdrawals.add(pos);
                else {
                    // A previous signature cannot prove delivery after a failed mesh read.
                    delivered.remove(pos);
                    dirty.add(pos);
                }
            }
            if (feedback.shouldLog()) VSSLogger.warn("VSS overlay publication failed at " + pos
                    + " (version=" + version + ", withdrawal=" + withdrawal + ")", failure);
        }

        void schedule() { schedule(0); }
        private void schedule(long delayMillis) {
            if (closed || !(supported || source == null) || !scheduled.compareAndSet(false, true)) return;
            UPDATES.schedule(() -> {
                long started = System.nanoTime();
                int backlog = -1;
                long until = started + UPDATE_SLICE_NANOS;
                Long claimed = null;
                long claimedVersion = -1;
                Source claimedOwner = null;
                boolean withdrawal = true;
                try {
                    // A close before the CAS may already have released the world. A later close
                    // leaves the reference to this task, including the early return through finally.
                    if (closed) return;
                    backlog = nativeMeshBacklog = VoxyRenderAccess.meshBacklog(renderSystem);
                    int limit = VoxyPublicationFeedback.batchLimit(backlog, NOTIFICATIONS_PER_BATCH);
                    Maintenance camera = view;
                    if (camera != null && started >= nextMaintenance) {
                        prune(camera.x, camera.z, camera.radius);
                        nextMaintenance = System.nanoTime() + 50_000_000L;
                    }
                    // Empty prediction meshes need no model baking or expensive meshing.
                    // Use the native result queue so its node thread owns every removal.
                    for (int i = 0; i < NOTIFICATIONS_PER_BATCH && !closed && !enabled() && System.nanoTime() < until; i++) {
                        Long position = withdrawals.poll();
                        if (position == null) break;
                        claimed = position;
                        long version = claimedVersion = version(position);
                        Object real = acquireReal.invoke(engine, position);
                        try {
                            if (real != null && ((byte) children.invoke(real) != 0 || hasBlocks(voxels.read(real)))) continue;
                            Object section = real == null ? empty(position) : real;
                            try { synchronized (this) {
                                if (closed || enabled()) break;
                                if (version != version(position)) { dirty.add(position); continue; }
                                dirty.remove(position);
                                // Clear Voxy's geometry cache and child occupancy first,
                                // then retire resident geometry on its native node thread.
                                notifySection(section,keyPublication && VoxyRenderAccess.watchesBlocks(nodes, position) ? 1 : 3);
                                notified.increment();
                                withdraw(position);
                                feedback.succeeded(position, version, true);
                            } } finally { if (real == null) release.invoke(section); }
                        } finally { if (real != null) release.invoke(real); }
                    }
                    // Continue independently of render FPS, without outrunning native mesh generation.
                    withdrawal = false;
                    if (keyPublication && feedback.due(started)) synchronized (this) {
                        if (!closed) feedback.expire(started, dirty);
                    }
                    // Bound scanning separately: dropped and coalesced keys create no native pressure.
                    int dispatched = 0;
                    for (int count = 0; count < NOTIFICATIONS_PER_BATCH && dispatched < limit
                            && !closed && System.nanoTime() < until; count++) {
                        claimed = null;
                        if (count > 0 && (count & 15) == 0) {
                            backlog = nativeMeshBacklog = VoxyRenderAccess.meshBacklog(renderSystem);
                            limit = Math.min(limit, VoxyPublicationFeedback.batchLimit(backlog, NOTIFICATIONS_PER_BATCH));
                            if (dispatched >= limit) {
                                feedback.pressureYield();
                                break;
                            }
                        }
                        Long next = nextNotification();
                        if (next == null) break;
                        claimed = next;
                        long pos = next;
                        long version = claimedVersion = version(pos);
                        Source owner = claimedOwner = enabled() ? source : null;
                        if(owner!=null && VoxyRenderAccess.invalidateUnwatched(nodes,pos)) {
                            delivered.remove(pos);
                            feedback.retire(pos);
                            unwatchedNotifications.increment(); notifying=null;
                            continue;
                        }
                        if (keyPublication) {
                            if (publishByKey(pos, version, owner)) dispatched++;
                            notifying = null;
                            continue;
                        }
                        dispatched++;
                        Delivered previous=delivered.get(pos);
                        // First publication and revoked evidence go straight to the
                        // direct-write path. The optional probe never builds missing data.
                        Object prediction=owner==null || previous==null || previous.input==null
                                ? null : owner.notificationIdentity(pos,this);
                        NotificationInput input=prediction==null?null:new NotificationInput(owner,prediction);
                        synchronized(this) {
                            if(closed)break;
                            if(version!=version(pos) || owner!=(enabled()?source:null)) {
                                dirty.add(pos);continue;
                            }
                            previous=delivered.get(pos);
                            if(input!=null && previous!=null && input.equals(previous.input)) {
                                earlyUnchangedNotifications.increment();unchangedNotifications.increment();
                                notifying=null;continue;
                            }
                        }
                        boolean retired = owner != null && !owner.mayHavePrediction(pos, this);
                        Object real = acquireReal.invoke(engine, pos);
                        boolean retireEmpty;
                        try {
                            retireEmpty = retired && (real == null || (byte) children.invoke(real) == 0 && !hasBlocks(voxels.read(real)));
                        } catch (ReflectiveOperationException | RuntimeException failure) {
                            if (real != null) release.invoke(real);
                            throw failure;
                        }
                        if (retireEmpty) {
                            try {
                                Object empty = real == null ? empty(pos) : real;
                                try { synchronized (this) {
                                    if (closed) break;
                                    if (version != version(pos) || owner != (enabled() ? source : null)) { dirty.add(pos); continue; }
                                    notifySection(empty, 3); withdraw(pos);
                                    notified.increment(); emptyWithdrawals.increment();
                                    if (delivered.remove(pos) != null) emptyAfterDelivery.increment();
                                    else if (predictionOnly.contains(pos)) emptyAfterComposition.increment();
                                    predictionOnly.remove(pos);
                                    feedback.succeeded(pos, version, false);
                                } } finally { if (real == null) release.invoke(empty); }
                            } finally { if (real != null) release.invoke(real); notifying = null; }
                            continue;
                        }
                        // A retired overlay restores native data directly. Calling compose
                        // here would recreate the request token just removed by pruning.
                        Object section = retired ? real : compose(engine, pos, real, false);
                        if (section == null) section = empty(pos);
                        // changed() already includes the voxel-border halo at every native LOD.
                        // All affected requested neighbors are in dirty; broadcasting again rebuilds them repeatedly.
                        try {
                            var content=notificationContent(pos,section,input);
                            // Reuse the data just prepared by composition and its
                            // face comparison. Cache eviction simply disables reuse;
                            // it cannot cause another rasterization for this check.
                            if(input==null && owner!=null) {
                                prediction=owner.notificationIdentity(pos,this);
                                if(prediction!=null)content=new Delivered(content.blocks,content.children,content.faces,content.realFaces,
                                        new NotificationInput(owner,prediction));
                            }
                            synchronized(this) {if(!closed) {
                                if(version!=version(pos) || owner!=(enabled()?source:null)) {dirty.add(pos);continue;}
                                int flags=content.changes(delivered.get(pos));
                                if(flags!=0) {
                                    // The mesh requested by this event can consume the same immutable
                                    // snapshot. Leave no-op and child-only notifications out of the cache.
                                    SnapshotStamp stamp = SNAPSHOTS.get(section);
                                    if ((flags & 1) != 0 && owner != null && stamp != null
                                            && stamp.ownedBy(this) && stamp.version == version) {
                                        cache(owner, pos, version, section);
                                    }
                                    notifySection(section,flags);
                                    notified.increment();
                                    if((flags&1)!=0)blockNotifications.increment();
                                    if((flags&2)!=0)childNotifications.increment();
                                } else unchangedNotifications.increment();
                                if(version>=0)delivered.put(pos,content);
                                feedback.succeeded(pos, version, false);
                            }}
                        }
                        finally { release.invoke(section); notifying = null; }
                    }
                } catch (ReflectiveOperationException | RuntimeException failure) {
                    if (claimed != null) failedPublication(claimed, claimedVersion, withdrawal, claimedOwner, failure);
                    else if (feedback.shouldLog()) VSSLogger.warn("VSS overlay update interrupted; retaining queued work", failure);
                } finally {
                    updateBatches.increment(); updateNanos.add(System.nanoTime() - started);
                    synchronized (this) {
                        notifying = null;
                        scheduled.set(false);
                        if (closed) { notificationCursor = null; releaseWorld(); }
                    }
                    if (!closed && (!dirty.isEmpty() || !enabled() && !withdrawals.isEmpty()))
                        schedule(backlog >= 128 ? 4 : 1);
                }
            }, delayMillis, TimeUnit.MILLISECONDS);
        }
        private Long nextNotification() {
            if (dirty instanceof VoxyPendingSections indexed) return indexed.poll(pos -> notifying = pos);
            // Legacy set adapters retain a cursor so continuous publication cannot starve the tail.
            if (notificationCursor == null || !notificationCursor.hasNext()) notificationCursor = dirty.iterator();
            while (notificationCursor.hasNext()) {
                long pos = notificationCursor.next(); notifying = pos;
                if (dirty.remove(pos)) return pos;
            }
            notifying = null; return null;
        }
        synchronized void prune(double cameraX, double cameraZ, int radius) {
            if (closed) return;
            pruner.prune(requested, cameraX, cameraZ, radius, System.nanoTime(), pos -> {
                feedback.retire(pos);
                invalidateCached(pos);
                boolean published = predictionOnly.remove(pos);
                published |= delivered.remove(pos) != null;
                subdivisionWaiters.remove(pos);
                // A native watcher can outlive its prediction request.
                if (published || keyPublication) dirty.add(pos);
            });
        }
        long version(long pos) {
            var token = requested.get(pos);
            if (token == null) return -1;
            long version = token.get();
            return keyPublication ? version & Long.MAX_VALUE : version;
        }
        long observe(long pos) {
            var token = requested.get(pos);
            if (token == null) return -1;
            return keyPublication ? observeVersion(token) : token.get();
        }
        Object newSnapshot(long pos) throws ReflectiveOperationException {
            Object result = create.invoke(null, level(pos), x(pos), y(pos), z(pos));
            if (result instanceof RenderSnapshot snapshot) snapshot.vss$markRenderOnly();
            acquire.invoke(result);
            return result;
        }
        Object empty(long pos) throws ReflectiveOperationException {
            Object result = newSnapshot(pos);
            try {
                Arrays.fill(voxels.writable(result), 0L); setChildren.invoke(result, (byte) 0);
                return result;
            } catch (ReflectiveOperationException | RuntimeException failure) {
                release.invoke(result);
                throw failure;
            }
        }
    }
    private static final ClassValue<Map<String, java.lang.reflect.Field>> FIELDS = new ClassValue<>() {
        protected Map<String, java.lang.reflect.Field> computeValue(Class<?> type) { return new ConcurrentHashMap<>(); }
    };
    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var fields = FIELDS.get(owner.getClass());
        var field = fields.get(name);
        if (field == null) {
            field = owner.getClass().getDeclaredField(name); field.setAccessible(true); fields.put(name, field);
        }
        return field.get(owner);
    }
    public static long position(int lod, int x, int y, int z) {
        return VoxySectionPosition.key(lod, x, y, z);
    }
    public static int level(long p) { return VoxySectionPosition.level(p); }
    public static int x(long p) { return VoxySectionPosition.x(p); }
    public static int y(long p) { return VoxySectionPosition.y(p); }
    public static int z(long p) { return VoxySectionPosition.z(p); }
}
