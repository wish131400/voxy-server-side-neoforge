package dev.xantha.vss.client.prediction;

import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.compat.XaeroPredictionBridge;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import java.util.*;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

/** Immutable column runs shared by Voxy's mesh workers. Air/unknown never become stored world data. */
final class PredictionVoxySource implements VoxyPredictionBridge.Source, XaeroPredictionBridge.Source, AutoCloseable {
    record Run(int bottom, int top, BlockState state) { }
    record Column(List<Run> runs, String biome, boolean cityGround) {
        Column(List<Run> runs, String biome) { this(runs, biome, false); }
    }
    record Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, BlockState state) { }
    record Tile(PredictionTileKey key, int baseX, int baseZ, int span, int axis, int step,
                Column[] columns, List<Box> features, long terrainBytes, boolean surfaceComplete, int cityFeatures,
                PredictionVoxyFeatures featureIndex,boolean approximateDecorations,int decorationStep,int templateFeatures) {
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures,PredictionVoxyFeatures featureIndex,boolean approximateDecorations) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,featureIndex,
                    approximateDecorations,approximateDecorations?step:1,approximateDecorations?features.size()-cityFeatures:0);
        }
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures,PredictionVoxyFeatures featureIndex) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,featureIndex,false);
        }
        Tile {
            features=PredictionVoxyBoxes.of(features);
            if(featureIndex==null)featureIndex=PredictionVoxyFeatures.of(features);
        }
        PredictionVoxyBoxes boxes() {return (PredictionVoxyBoxes)features;}
        Tile(PredictionTileKey key,int baseX,int baseZ,int span,int axis,int step,Column[] columns,
             List<Box> features,long terrainBytes,boolean surfaceComplete,int cityFeatures) {
            this(key,baseX,baseZ,span,axis,step,columns,features,terrainBytes,surfaceComplete,cityFeatures,null);
        }
        public long bytes() {return Math.max(256L+columns.length*4L,terrainBytes)+boxes().bytes()+featureIndex.bytes();}
        Tile(PredictionTileKey key, int baseX, int baseZ, int span, int axis, int step,
             Column[] columns, List<Box> features, long terrainBytes) {
            this(key, baseX, baseZ, span, axis, step, columns, features, terrainBytes, false, 0);
        }

        /** Terrain refinement does not prove that previously visible plants disappeared.
         * The caller excludes placement-invalidated records, independently of ground dirtiness. */
        Tile retainFeatures(Tile previous) {
            if (surfaceComplete || previous == null || !key.equals(previous.key)
                    || baseX != previous.baseX || baseZ != previous.baseZ || span != previous.span
                    || !previous.surfaceComplete && !previous.hasVegetation() && !previous.approximateDecorations) return this;
            if (!previous.approximateDecorations && !previous.surfaceComplete && hasVegetation()) {
                var retained=boxes().retainVegetation(cityFeatures,previous.boxes(),previous.cityFeatures);
                if (retained==features) return this;
                return new Tile(key,baseX,baseZ,span,axis,step,columns,retained,terrainBytes,false,cityFeatures,null,approximateDecorations || previous.approximateDecorations);
            }
            var builder = new PredictionVoxyBoxes.Builder();
            builder.addRange(features,0,cityFeatures);
            copyTemplates(builder, previous);
            int keptTemplates = builder.size() - cityFeatures;
            builder.addRange(previous.features,previous.cityFeatures+previous.templateFeatures,previous.features.size());
            var retained=builder.build();
            return new Tile(key, baseX, baseZ, span, axis, step, columns, retained,
                    terrainBytes, previous.surfaceComplete, cityFeatures,null,previous.approximateDecorations,previous.decorationStep,keptTemplates);
        }

        // The terrain dependency halo is much wider than a single edited chunk.
        // Keep unaffected exact blocks as partial evidence until placement finishes.
        Tile afterLocalEdit(Tile old, java.util.function.LongPredicate edited) {
            if (surfaceComplete || old == null || old.approximateDecorations || !old.hasVegetation()
                    || !key.equals(old.key) || baseX != old.baseX || baseZ != old.baseZ || span != old.span) return this;
            var previous = old.boxes();
            var keep = new PredictionVoxyBoxes.Builder();
            long last = Long.MIN_VALUE;
            boolean excluded = false;
            for (int i=old.cityFeatures; i<previous.size(); i++) {
                int cx=(baseX+previous.coordinate(i,0))>>4, cz=(baseZ+previous.coordinate(i,2))>>4;
                long chunk=((long)cx<<32) | (cz & 0xffffffffL);
                if (chunk!=last) { last=chunk; excluded=edited.test(chunk); }
                if (excluded) continue;
                // Exact placement normally emits one column. Never carry a box across an edit boundary.
                if (((baseX+previous.coordinate(i,3)-1)>>4)!=cx || ((baseZ+previous.coordinate(i,5)-1)>>4)!=cz) continue;
                keep.addRange(previous,i,i+1);
            }
            if (keep.size()==0) return this;
            var retained = boxes().retainVegetation(cityFeatures, keep.build(), 0);
            return new Tile(key,baseX,baseZ,span,axis,step,columns,retained,terrainBytes,false,cityFeatures);
        }

        // A refinement may acquire city ground after the preview was scattered.
        // Keep templates on the natural side of a boundary and leave the separate
        // structure suffix untouched. Terrain tiles are aligned to whole chunks.
        void copyTemplates(PredictionVoxyBoxes.Builder target, Tile from) {
            int end = from.cityFeatures + from.templateFeatures;
            if (cityFeatures == 0) {
                target.addRange(from.features, from.cityFeatures, end);
                return;
            }
            var source = from.boxes();
            for (int i = from.cityFeatures; i < end; i++) {
                int minX = Math.max(0, source.coordinate(i,0)), minZ = Math.max(0, source.coordinate(i,2));
                int maxX = Math.min(span, source.coordinate(i,3)), maxZ = Math.min(span, source.coordinate(i,5));
                for (int z = minZ; z < maxZ; z = (z | 15) + 1)
                    for (int x = minX; x < maxX; x = (x | 15) + 1) {
                        if (cityGroundAt(baseX+x, baseZ+z)) continue;
                        target.add(x, source.coordinate(i,1), z, Math.min(maxX,(x | 15)+1),
                                source.coordinate(i,4), Math.min(maxZ,(z | 15)+1), source.state(i));
                    }
            }
        }

        boolean cityGroundAt(int x, int z) {
            int dx = x - baseX, dz = z - baseZ;
            return dx >= 0 && dz >= 0 && dx < span && dz < span
                    && columns[(dz / step) * axis + dx / step].cityGround();
        }

        boolean needsDecorationRefinement() { return approximateDecorations && decorationStep > step; }
        // Retained crowns keep their original grid even when the ground has refined.
        int templatePriority() { return approximateDecorations ? Math.max(step, decorationStep) : step; }
        boolean templateFits(int voxelStep) {
            return !approximateDecorations || Math.min(16, decorationStep) <= 2 * voxelStep;
        }
        boolean template(int index) { return approximateDecorations && index>=cityFeatures && index<cityFeatures+templateFeatures; }
        boolean hasVegetation() { return features.size() > cityFeatures; }

        /** Content identity is decided before manager versions or parent dependencies change. */
        Tile reuseContent(Tile previous) {
            if (previous == null || !key.equals(previous.key) || baseX != previous.baseX || baseZ != previous.baseZ
                    || span != previous.span || axis != previous.axis || step != previous.step) return this;
            boolean ground = Arrays.equals(columns, previous.columns);
            boolean plants = decorationStep == previous.decorationStep && templateFeatures == previous.templateFeatures
                    && approximateDecorations == previous.approximateDecorations
                    && surfaceComplete == previous.surfaceComplete && cityFeatures == previous.cityFeatures
                    && features.equals(previous.features);
            if (ground && plants) return previous;
            return new Tile(key,baseX,baseZ,span,axis,step,ground ? previous.columns : columns,
                    plants ? previous.features : features,ground ? previous.terrainBytes : terrainBytes,
                    surfaceComplete,cityFeatures,plants ? previous.featureIndex : featureIndex,approximateDecorations,decorationStep,templateFeatures);
        }

        Tile withVegetation(PredictionVegetation.Tile plants, dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities) {
            return withVegetation(plants,cities,true);
        }
        Tile withVegetation(PredictionVegetation.Tile plants, dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean complete) {
            var builder = new PredictionVoxyBoxes.Builder();
            builder.addRange(features,0,cityFeatures);
            vegetation(builder, plants, cities, baseX, baseZ);
            var completed=builder.build();
            return new Tile(key, baseX, baseZ, span, axis, step, columns, completed,
                    terrainBytes, complete, cityFeatures);
        }
    }
    private final Map<PredictionTileKey, Tile> tiles = new HashMap<>();
    private final PredictionRetirementQueue<PredictionTileKey> retirements = new PredictionRetirementQueue<>();
    @Override public boolean compareNotificationFaces() { return true; }
    private final Map<Integer, Map<Long, Tile>> spatial = new HashMap<>();
    private long mapRevision;
    private long terrainRangeReductions;
    private long tileBytes;
    private long featureBytes,featureIndexBytes,featureCount;
    private final Map<PredictionTileKey, Long> mapVersions = new HashMap<>();

    @Override public synchronized long mapRevision() { return mapRevision; }
    @Override public synchronized List<XaeroPredictionBridge.Area> mapAreas() {
        return tiles.values().stream().sorted(Comparator.comparingInt(Tile::step)
                .thenComparingDouble(t -> Math.pow(t.baseX()+t.span()*.5-cameraX,2)
                        + Math.pow(t.baseZ()+t.span()*.5-cameraZ,2))).map(t ->
                new XaeroPredictionBridge.Area(t.key(), Math.floorDiv(t.baseX(),16), Math.floorDiv(t.baseZ(),16),
                        Math.floorDiv(t.baseX()+t.span()-1,16)+1, Math.floorDiv(t.baseZ()+t.span()-1,16)+1,
                        mapVersions.get(t.key()))).toList();
    }

    /** Snapshot under the source lock; projecting the surface never holds it or maps Voxy IDs. */
    @Override public XaeroPredictionBridge.Surface mapChunk(int chunkX, int chunkZ) {
        int bx=chunkX*16, bz=chunkZ*16;
        List<Tile> snapshot;
        synchronized (this) { if (closed) return null; snapshot=intersect(bx,bz,16); }
        if (snapshot.isEmpty()) return null;
        var templateTiles=snapshot.stream().filter(t -> t.approximateDecorations() || t.surfaceComplete())
                .sorted(TEMPLATE_ORDER).toList();
        var featureTiles=snapshot.stream().filter(Tile::surfaceComplete).toList();
        // Cull boxes once per chunk; do not walk an entire distant forest for each map pixel.
        record Feature(Box box, boolean city,boolean template) { }
        var boxes=new IdentityHashMap<Tile,List<Feature>>();
        for (Tile t:snapshot) {
            var selected=new ArrayList<Feature>();
            for (int i:t.featureIndex().intersect(bx-t.baseX(),Integer.MIN_VALUE,bz-t.baseZ(),
                    bx+16-t.baseX(),Integer.MAX_VALUE,bz+16-t.baseZ()))
                selected.add(new Feature(t.features().get(i),i<t.cityFeatures(),t.template(i)));
            boxes.put(t,selected);
        }
        var pixels=new XaeroPredictionBridge.Pixel[256];
        var terrainPixels=new IdentityHashMap<Column,XaeroPredictionBridge.Pixel>();
        int terrainStep=0, featureStep=0; boolean complete=true;
        for (int x=0;x<16;x++) for (int z=0;z<16;z++) {
            int wx=bx+x,wz=bz+z;
            Tile owner=null,plants=null,templates=null;
            for (Tile t:snapshot) if (covers(t,wx,wz)) { owner=t; break; }
            if (owner==null) return null; // never turn unknown portions of a chunk into saved air
            for (Tile t:featureTiles) if (covers(t,wx,wz)) { plants=t; break; }
            for(Tile t:templateTiles) if(covers(t,wx,wz)) {templates=t;break;}
            int cx=Math.floorDiv(wx-owner.baseX(),owner.step()), cz=Math.floorDiv(wz-owner.baseZ(),owner.step());
            Column column=owner.columns()[cz*owner.axis()+cx];
            if (column.cityGround()) templates=null;
            var base=terrainPixels.computeIfAbsent(column,c -> new XaeroPredictionBridge.Pixel(c.runs().stream()
                    .map(r -> new XaeroPredictionBridge.Run(r.bottom(),r.top(),r.state())).toList(),c.biome()));
            ArrayList<XaeroPredictionBridge.Run> runs=null;
            // Incomplete cache snapshots cannot establish absence. Merge their known
            // plants coarse-to-fine until a completed surface owns this column.
            int partialStep=Integer.MAX_VALUE;
            for (int i=snapshot.size()-1;i>=0;i--) {
            Tile t=snapshot.get(i);
            boolean fallback=!t.surfaceComplete() && t.hasVegetation() && vegetationVisible(t,plants,wx,wz);
            if(fallback)partialStep=Math.min(partialStep,t.step());
            for (Feature f:boxes.get(t)) {
                Box b=f.box();
                if (f.city() ? owner!=t : f.template() ? templates!=t : plants!=t && !fallback) continue;
                if (wx>=t.baseX()+b.minX() && wx<t.baseX()+b.maxX()
                        && wz>=t.baseZ()+b.minZ() && wz<t.baseZ()+b.maxZ()) {
                    if (!f.city() && PredictionPlantSupport.needsCheck(b.state(),f.template())
                            && PredictionPlantSupport.rejects(owner,t,wx,wz,b.state(),b.minY(),f.template(),1)) continue;
                    if(runs==null) runs=new ArrayList<>(base.runs());
                    runs.add(new XaeroPredictionBridge.Run(b.minY(),b.maxY(),b.state()));
                }
            }
            }
            pixels[x*16+z]=runs==null ? base : new XaeroPredictionBridge.Pixel(List.copyOf(runs),column.biome());
            terrainStep=Math.max(terrainStep,owner.step());
            featureStep=Math.max(featureStep,plants!=null ? plants.step() : partialStep);
            complete &= plants!=null && plants.surfaceComplete();
        }
        return new XaeroPredictionBridge.Surface(pixels,
                new XaeroPredictionBridge.Quality(terrainStep,featureStep,complete), () -> {
                    synchronized (this) { return !closed && snapshot.equals(intersect(bx,bz,16)); }
                });
    }
    // Stable ties preserve terrain order. A ground-only upgrade cannot promote stale templates.
    private static final Comparator<Tile> TEMPLATE_ORDER = Comparator.comparingInt(Tile::templatePriority);
    private static boolean covers(Tile t,int x,int z) {
        return x>=t.baseX() && z>=t.baseZ() && x<(long)t.baseX()+t.span() && z<(long)t.baseZ()+t.span();
    }
    private static boolean vegetationVisible(Tile tile,Tile completed,int x,int z) {
        return completed==tile || !tile.surfaceComplete() && covers(tile,x,z)
                && (completed==null || (tile.approximateDecorations() || completed.approximateDecorations())
                    && (tile.step()<completed.step() || tile.step()==completed.step() && tile.key().lod()<completed.key().lod()));
    }
    record Detail(int x, int z, int lod) {
        @Override public int hashCode() { return PredictionKeyHash.hash(x,z,lod); }
    }
    // Requests come from the node thread, never call the manager while holding this lock.
    // Y requests share one horizontal sampling job. Keep detail until leaving the horizon.
    private final PredictionVoxyDetailQueue details = new PredictionVoxyDetailQueue(4096);
    private double cameraX, cameraZ;
    private int radius = VssLodLayout.MAX_DISTANCE_BLOCKS;
    private volatile PredictionVoxyHorizon horizon;
    private final Object windowUpdates=new Object();
    private PredictionWorkView detailView;
    private VssLodLayout detailLayout;
    private VssLodFocus detailFocus;
    private double detailMinY,detailMaxY;
    private double detailPriorityX=Double.NaN, detailPriorityZ=Double.NaN;
    // Mapped snapshots are disposable, bounded and scoped to the actual mapper identity.
    // Compact sections are governed by bytes; a low entry ceiling needlessly evicts tiny runs.
    private static final int MAX_MAPPED = 32768;
    private static final long MAX_MAPPED_BYTES = 128L * 1024 * 1024;
    private static final int MAX_SECTION_BUILDS = 32;
    private static final java.util.concurrent.ArrayBlockingQueue<long[]> SECTION_BUFFERS =
            new java.util.concurrent.ArrayBlockingQueue<>(4);
    private long mappedBytes;

    private record ColumnKey(Column[] columns,int axis,VoxyPredictionBridge.Mapper mapper,int step,int minX,int minZ,int maxX,int maxZ,boolean paged) {
        @Override public boolean equals(Object other) {
            return other instanceof ColumnKey k && columns==k.columns && axis==k.axis && mapper==k.mapper && step==k.step && minX==k.minX
                    && minZ==k.minZ && maxX==k.maxX && maxZ==k.maxZ && paged==k.paged;
        }
        @Override public int hashCode() {
            int footprint=PredictionKeyHash.hash(minX,minZ,step)
                    ^ Integer.rotateLeft(PredictionKeyHash.hash(maxX,maxZ,axis),13);
            return footprint ^ (System.identityHashCode(columns)*31+System.identityHashCode(mapper));
        }
    }
    private static final class CachedColumn {
        final ColumnKey key;
        final PredictionVoxyColumnRuns.Page runs;
        final VoxyPredictionBridge.Retention lease;
        CachedColumn previous,next;
        volatile boolean referenced;
        CachedColumn(ColumnKey key,PredictionVoxyColumnRuns.Page runs,VoxyPredictionBridge.Retention lease) {
            this.key=key;this.runs=runs;this.lease=lease;
        }
        long bytes() {return runs.bytes()+384L;}
    }
    private static final class ColumnProbe {
        Column[] columns;VoxyPredictionBridge.Mapper mapper;int axis,step,minX,minZ,maxX,maxZ;boolean paged;
        @Override public int hashCode() {
            return PredictionKeyHash.hash(minX,minZ,step)^Integer.rotateLeft(PredictionKeyHash.hash(maxX,maxZ,axis),13)
                    ^(System.identityHashCode(columns)*31+System.identityHashCode(mapper));
        }
        @Override public boolean equals(Object other) {
            return other instanceof ColumnKey k && columns==k.columns && mapper==k.mapper && axis==k.axis && step==k.step
                    && minX==k.minX && minZ==k.minZ && maxX==k.maxX && maxZ==k.maxZ && paged==k.paged;
        }
    }
    private static final ThreadLocal<ColumnProbe> COLUMN_PROBE=ThreadLocal.withInitial(ColumnProbe::new);
    private static final class ColumnScratch {
        boolean busy;
        final PredictionVoxyColumnRuns.Builder builder=new PredictionVoxyColumnRuns.Builder(15L<<56);
        final PredictionVoxyColumnRuns.Coverage coverage=new PredictionVoxyColumnRuns.Coverage();
    }
    private static final ThreadLocal<ColumnScratch> COLUMN_SCRATCH=ThreadLocal.withInitial(ColumnScratch::new);
    private static final class VolumeScratch {
        boolean busy;
        Tile[] owners=new Tile[1024],featureOwners=new Tile[1024],templateOwners=new Tile[1024];
        final ArrayList<Tile> featureTiles=new ArrayList<>(),templateTiles=new ArrayList<>();
        PredictionFeatureProjection.Builder projector;
        final PredictionVoxyMaterials materials=new PredictionVoxyMaterials();
        final it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<Column> mappedColumns=
                new it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap<>();
        long[] mappedRuns=new long[4096];
        int mappedRunCount, ownerArea, vegetationArea;
        final IdentityHashMap<Tile,Integer> featureContributors=new IdentityHashMap<>();
        final HashMap<ColumnKey,PredictionVoxyColumnRuns.Page> columnPages=new HashMap<>();
        final it.unimi.dsi.fastutil.ints.IntArrayList hits=new it.unimi.dsi.fastutil.ints.IntArrayList();
        VolumeScratch() {mappedColumns.defaultReturnValue(-1);}
        int mapColumn(Column column) {
            int offset=mappedColumns.getInt(column);
            if(offset>=0)return offset;
            offset=mappedRunCount;int end=offset+column.runs().size();
            if(end>mappedRuns.length)mappedRuns=Arrays.copyOf(mappedRuns,Math.max(end,mappedRuns.length*2));
            for(int r=0;r<column.runs().size();r++)
                mappedRuns[offset+r]=materials.map(column.runs().get(r).state(),column.biome());
            mappedColumns.put(column,offset);mappedRunCount=end;return offset;
        }
        void clear() {
            int columns=mappedColumns.size();
            // Only the selected footprint can hold references (32 cells for a side face).
            Arrays.fill(owners,0,ownerArea,null);
            Arrays.fill(featureOwners,0,vegetationArea,null);
            Arrays.fill(templateOwners,0,vegetationArea,null);
            ownerArea=vegetationArea=0;
            featureTiles.clear();templateTiles.clear();mappedColumns.clear();featureContributors.clear();columnPages.clear();
            materials.clear();mappedRunCount=0;
            if(mappedRuns.length>65536)mappedRuns=new long[4096];
            if(columns>4096)mappedColumns.trim(4096);
            hits.clear();if(hits.elements().length>65536)hits.trim(65536);busy=false;
        }
    }
    private static final ThreadLocal<VolumeScratch> VOLUME_SCRATCH=ThreadLocal.withInitial(VolumeScratch::new);
    private final java.util.concurrent.ConcurrentHashMap<ColumnKey,CachedColumn> reducedColumns=new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ConcurrentHashMap<ColumnKey,java.util.concurrent.CompletableFuture<PredictionVoxyColumnRuns.Page>>
            reducingColumns=new java.util.concurrent.ConcurrentHashMap<>();
    // Admission/retirement owns the source lock; hits read immutable entries without it.
    private CachedColumn columnClock;
    private final IdentityHashMap<Column[],Set<ColumnKey>> tileColumns=new IdentityHashMap<>();
    private long columnBytes,columnCachedCount;
    private static final int MAX_FACES=32768;
    private static final java.util.concurrent.ArrayBlockingQueue<long[]> FACE_BUFFERS=
            new java.util.concurrent.ArrayBlockingQueue<>(8);
    private record FaceKey(long position,int face) { }
    private static final class FaceBuild {
        final java.util.concurrent.CompletableFuture<dev.xantha.vss.compat.VoxySectionData> result=new java.util.concurrent.CompletableFuture<>();
        VoxyPredictionBridge.Retention retention;
        long bytes;
    }
    private final LinkedHashMap<FaceKey,FaceBuild> mappedFaces=new LinkedHashMap<>(64,.75f,true);
    private long faceBytes,faceCacheHits,faceCacheEvictions;
    private final java.util.concurrent.atomic.LongAdder columnBuilds=new java.util.concurrent.atomic.LongAdder(),
            uniformColumnReuses=new java.util.concurrent.atomic.LongAdder(),
            columnHits=new java.util.concurrent.atomic.LongAdder(), columnPageBuilds=new java.util.concurrent.atomic.LongAdder(), faceBuilds=new java.util.concurrent.atomic.LongAdder(),
            directWrites=new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder columnBuildNanos=new java.util.concurrent.atomic.LongAdder(),
            columnWaitNanos=new java.util.concurrent.atomic.LongAdder(), sectionBuildNanos=new java.util.concurrent.atomic.LongAdder(),
            sectionWaitNanos=new java.util.concurrent.atomic.LongAdder(), faceBuildNanos=new java.util.concurrent.atomic.LongAdder();
    private long invalidatedBuilds, mapperRetirements, columnEvictions, columnSecondChances;
    private long unchangedPublications, retainedColumnPublications;
    private final java.util.concurrent.atomic.LongAdder featureQueries=new java.util.concurrent.atomic.LongAdder(),
            skippedFeatureTiles=new java.util.concurrent.atomic.LongAdder();
    private static final dev.xantha.vss.compat.VoxySectionData DARK_EMPTY = dev.xantha.vss.compat.VoxySectionData.compact(new long[32768]);
    private static final dev.xantha.vss.compat.VoxySectionData EMPTY;
    static { long[] data = new long[32768]; Arrays.fill(data, 15L << 56);
        EMPTY = dev.xantha.vss.compat.VoxySectionData.compact(data); }
    private static final class SectionBuild {
        final java.util.concurrent.CompletableFuture<dev.xantha.vss.compat.VoxySectionData> result = new java.util.concurrent.CompletableFuture<>();
        final PredictionSectionInputs inputs;
        boolean promote;
        SectionBuild(PredictionSectionInputs inputs) { this.inputs = inputs; }
    }
    private static final class MappedSection {
        private final dev.xantha.vss.compat.VoxySectionData data;
        private final VoxyPredictionBridge.Retention retention;
        // Legacy readers may hold an immutable projected snapshot. Reuse it while alive,
        // without retaining a second dense array. Direct writes do not need this path.
        private PredictionVoxyHorizon projectionMask;
        private java.lang.ref.WeakReference<dev.xantha.vss.compat.VoxySectionData> projection;
        private final PredictionSectionInputs inputs;
        MappedSection(dev.xantha.vss.compat.VoxySectionData data,VoxyPredictionBridge.Retention retention,
                      PredictionSectionInputs inputs) {
            this.inputs = inputs;
            this.data=data; this.retention=retention;
        }
        dev.xantha.vss.compat.VoxySectionData data() { return data; }
        VoxyPredictionBridge.Retention retention() { return retention; }
        long bytes() { return cost(data, inputs); }
        static long cost(dev.xantha.vss.compat.VoxySectionData data, PredictionSectionInputs inputs) {
            return data.bytes() + (inputs == null ? 0 : inputs.bytes());
        }
    }
    private final Map<Long, SectionBuild> buildingSections = new HashMap<>();
    private int activeSectionBuilds;
    private final Map<Long, MappedSection> mapped = new HashMap<>();
    // Invalidated sections are never readable hits (including face reads). They retain their
    // original lease until eviction or handoff to a bounded, single-flight build.
    private final LinkedHashMap<Long, MappedSection> patchBases = new LinkedHashMap<>();
    private long patchBytes;
    private final java.util.concurrent.atomic.LongAdder patchBuilds = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder patchColumns = new java.util.concurrent.atomic.LongAdder();
    private final PredictionSectionIndex cachedPositions=new PredictionSectionIndex();
    // One-shot traversal/notification reads cannot evict the repeatedly consumed
    // center and border sections. Both segments share the existing byte limit.
    private final LinkedHashMap<Long, MappedSection> probation = new LinkedHashMap<>();
    private final LinkedHashMap<Long, MappedSection> protectedMapped = new LinkedHashMap<>(64,.75f,true);
    private long protectedBytes;
    private final int mappedLimit;
    private final long sectionLimit,columnLimit,faceLimit;
    private final PredictionFeatureProjection projections = new PredictionFeatureProjection();
    private final java.util.concurrent.atomic.LongAdder projectionBuilds = new java.util.concurrent.atomic.LongAdder();
    // Read-only access to the concurrent resident index, never a callback into the manager lock.
    private final Map<PredictionTileKey, PredictionTileManager.PredictionTile> visualResidents;
    PredictionVoxySource(Map<PredictionTileKey, PredictionTileManager.PredictionTile> residents) {
        this(MAX_MAPPED,MAX_MAPPED_BYTES,residents);
    }
    PredictionVoxySource() {this(MAX_MAPPED);}
    PredictionVoxySource(int mappedLimit) {this(mappedLimit,MAX_MAPPED_BYTES);}
    PredictionVoxySource(int mappedLimit,long cacheBytes) {this(mappedLimit,cacheBytes,Map.of());}
    private PredictionVoxySource(int mappedLimit,long cacheBytes,Map<PredictionTileKey, PredictionTileManager.PredictionTile> residents) {
        visualResidents = residents;
        if(mappedLimit<2 || mappedLimit>MAX_MAPPED)throw new IllegalArgumentException("mappedLimit");
        if(cacheBytes<256L*1024 || cacheBytes>MAX_MAPPED_BYTES)throw new IllegalArgumentException("cacheBytes");
        this.mappedLimit=mappedLimit;
        columnLimit=cacheBytes/8;faceLimit=cacheBytes/16;sectionLimit=cacheBytes-columnLimit-faceLimit;
    }
    private void touchMapped(long pos,MappedSection section) {
        if(protectedMapped.get(pos)!=null)return;
        probation.remove(pos);protectedMapped.put(pos,section);
        protectedBytes+=section.bytes();trimProtected();
    }
    private void trimProtected() {
        while(protectedMapped.size()>mappedLimit/2 || protectedBytes>sectionLimit*3/4) {
            var iterator=protectedMapped.entrySet().iterator();var oldest=iterator.next();iterator.remove();
            protectedBytes-=oldest.getValue().bytes();
            probation.put(oldest.getKey(),oldest.getValue());
        }
    }
    private MappedSection takeBase(long pos) {
        var base = patchBases.remove(pos);
        if (base != null) {
            patchBytes -= base.bytes();
            releaseMapped(base);
        }
        return base;
    }
    private void stageBase(long pos, MappedSection section) {
        long limit = Math.min(8L << 20, sectionLimit / 8);
        if (section.inputs == null || section.bytes() > limit) {
            releaseMapped(section);
            return;
        }
        while (patchBytes + section.bytes() > limit) takeBase(patchBases.keySet().iterator().next());
        patchBases.put(pos, section);
        patchBytes += section.bytes();
    }
    private void evictMapped() {
        if (!patchBases.isEmpty()) {
            takeBase(patchBases.keySet().iterator().next());
            mappedEvictions++;
            return;
        }
        var segment = probation.isEmpty() ? protectedMapped : probation;
        var iterator = segment.entrySet().iterator();
        var oldest = iterator.next();
        iterator.remove();
        if (segment == protectedMapped) protectedBytes -= oldest.getValue().bytes();
        mapped.remove(oldest.getKey());
        cachedPositions.remove(oldest.getKey());
        mappedEvictions++;
        releaseMapped(oldest.getValue());
    }
    private void cacheMapped(long pos, SectionBuild build, dev.xantha.vss.compat.VoxySectionData data) {
        long bytes = MappedSection.cost(data, build.inputs);
        if (bytes > sectionLimit) return;
        projections.trim(sectionLimit - bytes);
        while (mapped.size() + patchBases.size() >= mappedLimit || mappedBytes + bytes + projections.bytes() > sectionLimit) evictMapped();
        var retention = retainSection(bytes);
        if (retention == null) { cacheDenied++; return; }
        cacheInserted++;
        var section = new MappedSection(data, retention, build.inputs);
        mapped.put(pos, section);
        cachedPositions.add(pos);
        probation.put(pos, section);
        mappedBytes += bytes;
        if (build.promote) touchMapped(pos, section);
    }
    private void removeMapped(long pos) {
        if (buildingSections.remove(pos) != null) cachedPositions.remove(pos);
        probation.remove(pos);
        var protectedSection = protectedMapped.remove(pos);
        if (protectedSection != null) protectedBytes -= protectedSection.bytes();
        var section = mapped.remove(pos);
        if (section != null) {
            cachedPositions.remove(pos);
            stageBase(pos, section);
        }
    }
    private record Extent(int terrainMin, int terrainMax, int featureMin, int featureMax, int lightMin, int lightMax) {
        int min() { return Math.min(terrainMin, featureMin); }
        int max() { return Math.max(terrainMax, featureMax); }
    }
    private final Map<PredictionTileKey, Extent> extents = new HashMap<>();
    private final java.util.concurrent.atomic.LongAdder cacheHits = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder sectionBuilds = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder lightingBuilds = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder coalesced = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder emptyReads = new java.util.concurrent.atomic.LongAdder();
    private long mappedEvictions, mappedInvalidations;
    private final PredictionVoxyHorizon.Shadow horizonShadow = new PredictionVoxyHorizon.Shadow();
    private long horizonMoves, horizonRemoved, horizonAborted, cacheDenied, cacheInserted;
    private final java.util.concurrent.atomic.LongAdder horizonSectionCopies = new java.util.concurrent.atomic.LongAdder(),
            horizonFaceCopies = new java.util.concurrent.atomic.LongAdder(), horizonNotifications = new java.util.concurrent.atomic.LongAdder();
    private long meshDetailChecks, meshDetailMisses;
    // Mesh-only demand cannot rely on another subdivision/readback (especially native LOD 0).
    // Keep its horizontal identity through pending-queue pressure, until publication or horizon retirement.
    private final LinkedHashSet<Detail> meshDetails = new LinkedHashSet<>();
    private VoxyPredictionBridge.Mapper lastMapper;
    private boolean closed;
    private DetailInput observedView;
    private long viewSettledAt;
    private boolean settledViewDemand;
    private static final int VIEW_PREFETCH_LIMIT = 128;
    private List<PredictionTileKey> viewPrefetch = List.of();
    private int nextViewPrefetch;
    private int ordinaryPrefetchEnd;
    private static final int EXTRA_PREFETCH_LIMIT = 24;
    private final Map<PredictionTileKey, Long> arrivalWait = new LinkedHashMap<>();
    private long arrivalDeferred, arrivalSkipped, arrivalResumed;
    private final Set<Detail> pendingViewPrefetch = new HashSet<>();
    private final Map<Detail, Long> rendererDemand = new HashMap<>();
    private Map<Detail, Long> rendererDemandSnapshot = Map.of();
    private boolean rendererDemandChanged;
    private long viewDemandBuilds,viewDemandTargets,visualExtraSkipped;
    private volatile boolean detailLoading = true;
    void detailLoading(boolean allowed) { detailLoading = allowed; }
    private PredictionMemoryBudget budget;
    synchronized void budget(PredictionMemoryBudget value) { budget = value; }

    // Invalidate without taking the mesh worker's source monitor on the client thread.
    private volatile long navigation;
    private volatile VoxyPredictionBridge.FlightLead lead = VoxyPredictionBridge.FlightLead.NONE;
    @Override public VoxyPredictionBridge.FlightLead flightLead() { return lead; }
    void flightLead(VoxyPredictionBridge.FlightLead next) { lead = next; }
    void navigate(long generation) { navigation = generation; lead = VoxyPredictionBridge.FlightLead.NONE; }

    record DetailInput(double x,double z,VssLodLayout layout,PredictionWorkView view,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            VssLodFocus focus,double minY,double maxY,long navigation) {
        DetailInput(double x,double z,VssLodLayout layout,PredictionWorkView view,
                    net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
                    VssLodFocus focus,double minY,double maxY) {
            this(x,z,layout,view,dimension,focus,minY,maxY,0L);
        }
    }
    record DemandUpdate(Set<Detail> details, Map<Detail, Long> rendererDemand) { }

    DemandUpdate refreshDemand(DetailInput input) {
        refreshDetails(input);
        synchronized (this) {
            if (closed || input.navigation() != navigation) return null;
            if (rendererDemandChanged) {
                rendererDemandSnapshot = Map.copyOf(rendererDemand);
                rendererDemandChanged = false;
            }
            return new DemandUpdate(detailRequests(), rendererDemandSnapshot);
        }
    }

    /** Runs on the preparation worker. No caller holds the manager monitor while acquiring this source. */
    PredictionVoxyDetailQueue.Changes refreshDetails(DetailInput input) {
        return refreshDetails(input, System.nanoTime());
    }

    PredictionVoxyDetailQueue.Changes refreshDetails(DetailInput input, long now) {
        boolean changed, settled;
        List<PredictionTileKey> ordinary;
        synchronized(this) {
            if(closed || input.navigation()!=navigation)return new PredictionVoxyDetailQueue.Changes(List.of(),List.of());
            changed=detailLoading && (observedView==null || input.navigation()!=observedView.navigation()
                    || !input.layout().equals(observedView.layout())
                    || Math.floor(input.x()/64)!=Math.floor(observedView.x()/64)
                    || Math.floor(input.z()/64)!=Math.floor(observedView.z()/64)
                    || !Objects.equals(input.focus(),observedView.focus())
                    || input.minY()!=observedView.minY() || input.maxY()!=observedView.maxY()
                    || (input.view()==null ? observedView.view()!=null : input.view().changedFrom(observedView.view())));
            settled = detailLoading && input.layout().refineWhenIdle() && !changed && !settledViewDemand && input.view() != null
                    && input.view().hasProjection() && now - viewSettledAt >= PredictionIdleRefinement.SETTLE_NANOS;
            ordinary = viewPrefetch;
        }
        // Submit the normal view immediately, then a finer visible ring after
        // settling. Both use the same bounded Voxy demand queue.
        var visible = changed || settled ? PredictionVoxyViewDemand.build(input, settled) : List.<PredictionTileKey>of();
        // Do not restart the ordinary sweep or replace its unsampled parents with children.
        // The immutable lists can be merged outside the mesh worker monitor.
        if (settled) visible = PredictionVoxyViewDemand.appendExtra(ordinary, visible);
        window(input.x(),input.z(),input.layout().maxDistanceBlocks(),input.navigation());
        synchronized(this) {
            if(closed || input.navigation()!=navigation)return new PredictionVoxyDetailQueue.Changes(List.of(),List.of());
            if (!detailLoading) {
                observedView = null;
                arrivalWait.clear();
                viewPrefetch = List.of();
                nextViewPrefetch = 0;
            }
            if (changed || !detailLoading) {
                viewSettledAt = now;
                settledViewDemand = false;
            }
            detailPriority(input.view(),input.layout(),input.dimension(),input.focus(),input.minY(),input.maxY());
            if ((changed || settled) && detailLoading) {
                var oldFocus = observedView == null ? null : observedView.focus();
                boolean reduced = observedView != null
                        && (input.layout().pixelThreshold() > observedView.layout().pixelThreshold()
                            || !input.layout().refineWhenIdle() && observedView.layout().refineWhenIdle());
                observedView=input;viewDemandBuilds++;viewDemandTargets=visible.size();
                settledViewDemand = settled;
                if (changed) {
                    arrivalWait.clear();
                    pendingViewPrefetch.removeIf(key -> {
                        var tile = new PredictionTileKey(input.dimension(), key.x(), key.z(), key.lod());
                        // A released/retargeted zoom can leave the old patch inside the
                        // wider frustum. Withdraw only speculative work, never native requests.
                        if (rendererDemand.containsKey(key) || meshDetails.contains(key)) return false;
                        if (!reduced && key.lod() < input.layout().levelCount()
                                && (!PredictionWorkOrder.scoped(tile,input.layout(),oldFocus)
                                    || PredictionWorkOrder.scoped(tile,input.layout(),input.focus()))
                                && input.view() != null && input.view().band(tile, input.layout(), input.focus(),
                                    input.minY(), input.maxY()) <= PredictionWorkView.BUFFER) return false;
                        details.removePending(key);
                        return true;
                    });
                }
                viewPrefetch = visible;
                if (changed) {
                    ordinaryPrefetchEnd = visible.size();
                    nextViewPrefetch = 0;
                }
            }
            if (detailLoading) refillViewPrefetch(input, now);
            return detailChanges();
        }
    }

    // View guesses have a bounded admission window. Native renderer requests
    // can promote an existing guess and enter the shared queue independently.
    private boolean hasCoarseFallback(PredictionTileKey tile) {
        for (int lod = 0; lod <= 4; lod++) {
            var parent = tiles.get(lod == 0 ? tile : new PredictionTileKey(tile.dimension(),
                    tile.tileX() >> lod, tile.tileZ() >> lod, lod));
            if (parent != null) return parent.step() > 1;
        }
        return false;
    }

    private void refillViewPrefetch(DetailInput input, long now) {
        pendingViewPrefetch.removeIf(key -> {
            if (!details.waitingFor(key)) return true;
            // Free only a speculative window slot. A native request still checks actual spacing and
            // removes the prefetch marker, even if it races a previous screen-quality decision.
            if (rendererDemand.containsKey(key) || meshDetails.contains(key) || visualResidents.isEmpty()) return false;
            var tileKey = new PredictionTileKey(input.dimension(),key.x(),key.z(),key.lod());
            if (PredictionWorkOrder.scoped(tileKey, input.layout(), input.focus())) return false;
            var resident = visualResidents.get(tileKey);
            if (resident == null || resident.data() == null || !resident.data().visualHeld || !tiles.containsKey(tileKey)) return false;
            details.observe(key,true);
            return true;
        });
        // Never park native requests or first coverage. Retry independently of the
        // ordinary cursor, including after it reaches the end of a stationary view.
        var retry = arrivalWait.entrySet().iterator();
        while (retry.hasNext() && pendingViewPrefetch.size() < VIEW_PREFETCH_LIMIT) {
            var e = retry.next();
            var tile = e.getKey();
            int x = tile.tileX() * 4, z = tile.tileZ() * 4;
            var key = new Detail(tile.tileX(), tile.tileZ(), 0);
            if (details.waitingFor(key)) { retry.remove(); continue; }
            if (ClientPredictionState.hasSettledExactCoverageBox(input.dimension(), x, z, x+3, z+3)) {
                retry.remove(); arrivalSkipped++; continue;
            }
            if (now - e.getValue() < ExactCoverageGate.SETTLE_NANOS + 500_000_000L
                    && hasCoarseFallback(tile) && ClientPredictionState.arrivingFootprint(input.dimension(), x, z, now)) continue;
            retry.remove(); arrivalResumed++;
            admitPrefetch(input, tile, key);
        }
        for (int checked = 0; checked < VIEW_PREFETCH_LIMIT && nextViewPrefetch < viewPrefetch.size()
                && (pendingViewPrefetch.size() < VIEW_PREFETCH_LIMIT
                    || pendingViewPrefetch.size() < VIEW_PREFETCH_LIMIT + 9
                        && PredictionVoxyViewDemand.zoomRank(viewPrefetch.get(nextViewPrefetch),
                                input.layout(),input.focus()) < 0); checked++) {
            if (nextViewPrefetch >= ordinaryPrefetchEnd && pendingViewPrefetch.size() >= EXTRA_PREFETCH_LIMIT) break;
            var tile = viewPrefetch.get(nextViewPrefetch++);
            if (nextViewPrefetch > ordinaryPrefetchEnd && parentMeetsView(input,tile)) {
                visualExtraSkipped++;
                continue;
            }
            var key = new Detail(tile.tileX(), tile.tileZ(), tile.lod());
            if (details.waitingFor(key)) continue;
            int chunks = input.layout().tileBlocks(key.lod()) / 16;
            int x = key.x() * chunks, z = key.z() * chunks;
            if (ClientPredictionState.hasSettledExactCoverageBox(input.dimension(), x, z, x + chunks - 1, z + chunks - 1))
                continue;
            if (key.lod() == 0 && arrivalWait.size() < 32 && hasCoarseFallback(tile)
                    && ClientPredictionState.arrivingFootprint(input.dimension(), x, z, now)) {
                arrivalWait.put(tile, now); arrivalDeferred++; continue;
            }
            admitPrefetch(input, tile, key);
        }
    }

    // Only the optional, settled sweep may stop at its parent. A GPU request doesn't use
    // this path. Keep the ordinary sweep intact even if no terrain has been published yet.
    private boolean parentMeetsView(DetailInput input, PredictionTileKey child) {
        if (visualResidents.isEmpty() || child.lod()+1 >= input.layout().levelCount()) return false;
        var key = new PredictionTileKey(child.dimension(),child.tileX() >> 1,child.tileZ() >> 1,child.lod()+1);
        var parent = visualResidents.get(key);
        if (parent == null || parent.data() == null || !tiles.containsKey(key) || parent.scopeOnly()
                || PredictionWorkOrder.scoped(key,input.layout(),input.focus()) || PredictionVisualQuality.control(key)
                || PredictionVisualQuality.near(key,input.layout(),input.x(),input.z(),PredictionNearPreload.OFF)) return false;
        var data = parent.data();
        if (data.visualEvidence == null || !data.visualEvidence.visualSafe() || data.transientTerrain()
                || data.voxyTile.cityFeatures()!=0 || data.visualEvidence.coast() || data.visualEvidence.needsRefinement()) return false;
        double scale = PredictionVisualQuality.scale(input.view(),key,input.layout(),input.minY(),input.maxY()+64,0);
        return scale > 0 && scale * parent.spacingBlocks() <= input.layout().pixelThreshold()/VssLodLayout.TILE_QUADS;
    }

    private void admitPrefetch(DetailInput input, PredictionTileKey tile, Detail key) {
        boolean ready = requestDetail(key.lod() + 1, key.x(), key.z(),
                (cx, cz) -> ClientPredictionState.hasSettledExactCoverage(input.dimension(), cx, cz), false, true);
        if (ready && !tiles.containsKey(tile)) return;
        details.observe(key, ready);
        if (!ready) pendingViewPrefetch.add(key);
    }

    void window(double x, double z, int distance) {
        window(x,z,distance,navigation);
    }
    private void window(double x,double z,int distance,long generation) {
        synchronized(windowUpdates) {updateWindow(x,z,distance,generation);}
    }
    private void updateWindow(double x,double z,int distance,long generation) {
        var next=PredictionVoxyHorizon.of(x,z,distance);
        PredictionVoxyHorizon before;List<PredictionVoxyHorizon.Box> boxes;
        boolean sky;
        synchronized(this) {
            if(closed || generation!=navigation || horizon!=null && x==cameraX && z==cameraZ && distance==radius)return;
            before=horizon;
        }
        // Pure boundary traversal runs outside the source monitor, like view traversal.
        boxes=before==null ? List.of() : before.changes(next);
        synchronized(this) {
        // A teleport can race the pure traversal. Once committed, always deliver
        // its invalidations; the next window computes its delta from this one.
        if(closed || generation!=navigation)return;
        if (next.equals(before)) sky = false;
        else {
            sky = lastMapper != null && lastMapper.hasSkyLight();
            horizon=next;
            horizonMoves++;
            // Sky worlds store unmasked geometry. Only dark-world light propagation
            // depends on the clipped volume; its halo must still be rebuilt.
            if (lastMapper != null && !sky) {
                var changed=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                if(before!=null) {
                    for(var box:boxes) {
                        // Include the largest native voxel border for face readers.
                        int minX=box.x()-16,minZ=box.z()-16,maxX=box.x()+box.span()+16,maxZ=box.z()+box.span()+16;
                        for(long pos:cachedPositions.intersect(minX,Integer.MIN_VALUE,minZ,maxX,Integer.MAX_VALUE,maxZ))
                            if(before.affected(pos,next))changed.add(pos);
                    }
                } else {
                    // Initial attachment may already have cached startup sections.
                    for(long pos:cachedPositions.intersect(Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MIN_VALUE,
                            Integer.MAX_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE))if(next.clips(pos))changed.add(pos);
                }
                for(long pos:changed) {
                    for(int face=0;face<6;face++)removeFace(new FaceKey(pos,face));
                    if (mapped.containsKey(pos)) horizonRemoved++;
                    if (buildingSections.containsKey(pos)) horizonAborted++;
                    removeMapped(pos);
                }
            }
        }
        boolean boundaryChanged = distance != radius
                || Math.floor((x-distance)/64) != Math.floor((cameraX-radius)/64)
                || Math.floor((x+distance)/64) != Math.floor((cameraX+radius)/64)
                || Math.floor((z-distance)/64) != Math.floor((cameraZ-radius)/64)
                || Math.floor((z+distance)/64) != Math.floor((cameraZ+radius)/64);
        cameraX = x; cameraZ = z; radius = distance;
        if (boundaryChanged) {
            java.util.function.Predicate<Detail> expired=d -> outside((long)d.x()*(64L<<d.lod()),
                    (long)d.z()*(64L<<d.lod()),64L<<d.lod());
            details.removeIf(expired);
            meshDetails.removeIf(expired);
            rendererDemandChanged |= rendererDemand.keySet().removeIf(expired);
        }
        }
        // Bridge snapshot retention can acquire the source monitor. Never call
        // bridge invalidation while owning it, or mesh readers can deadlock.
        if(!next.equals(before)) {
            if(before==null)VoxyPredictionBridge.horizonChanged(this,Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MIN_VALUE,
                    Integer.MAX_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE,next::clips);
            else {
                var notified=new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
                for(var box:boxes)VoxyPredictionBridge.horizonChanged(this,box.x()-16,Integer.MIN_VALUE,box.z()-16,
                        box.x()+box.span()+16,Integer.MAX_VALUE,box.z()+box.span()+16,
                        pos->{
                            if (!before.affected(pos,next) || !notified.add(pos)) return false;
                            horizonNotifications.increment();
                            horizonShadow.observe(pos, before, next, sky);
                            return true; // Shadow only: even equal masks still notify.
                        });
            }
        }
    }

    synchronized void detailPriority(PredictionWorkView view,VssLodLayout layout,
            net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension,
            VssLodFocus focus,double minY,double maxY) {
        details.pollPriority();
        details.maintainResidency(key -> {
            var tile=tiles.get(new PredictionTileKey(dimension,key.x(),key.z(),key.lod()));
            return tile!=null && tile.step()<=(1<<key.lod());
        });
        double x=Math.floor(cameraX/64)*64,z=Math.floor(cameraZ/64)*64;
        if(x==detailPriorityX && z==detailPriorityZ
                && layout.equals(detailLayout) && Objects.equals(focus,detailFocus)
                && minY==detailMinY && maxY==detailMaxY
                && (view==null ? detailView==null : !view.changedFrom(detailView)))return;
        detailView=view;detailPriorityX=x;detailPriorityZ=z;
        detailLayout=layout;detailFocus=focus;detailMinY=minY;detailMaxY=maxY;
        details.priorityAsync(cameraX,cameraZ,key -> {
            var tile = new PredictionTileKey(dimension,key.x(),key.z(),key.lod());
            int rank = PredictionVoxyViewDemand.zoomRank(tile,layout,focus);
            return rank < 0 ? rank : view == null ? PredictionWorkView.VISIBLE
                    : view.band(tile,layout,focus,minY,maxY);
        });
    }

    synchronized Set<Detail> detailRequests() {
        return details.keys();
    }

    synchronized PredictionVoxyDetailQueue.Changes detailChanges() {
        // Retry a bounded round-robin slice even while stationary, without remeshing to get a retry.
        var batch=new ArrayList<Detail>(Math.min(32,meshDetails.size()));
        var iterator=meshDetails.iterator();
        while(iterator.hasNext() && batch.size()<32) {batch.add(iterator.next());iterator.remove();}
        for(var key:batch) {if(detailLoading) details.request(key,false);meshDetails.add(key);}
        return details.drainChanges();
    }

    private boolean outside(long bx, long bz, long span) {
        double dx=Math.max(0,Math.max(bx-cameraX,cameraX-(bx+span)));
        double dz=Math.max(0,Math.max(bz-cameraZ,cameraZ-(bz+span)));
        return dx*dx+dz*dz>(double)radius*radius;
    }

    @Override public synchronized boolean requestDetail(long position, VoxyPredictionBridge.RealColumn real) {
        int lod = VoxyPredictionBridge.level(position);
        if (lod < 1 || lod > 4) return true;
        return requestDetail(lod,VoxyPredictionBridge.x(position),VoxyPredictionBridge.z(position),real,false);
    }

    @Override public synchronized void requestMeshDetail(long position, VoxyPredictionBridge.RealColumn real) {
        int lod=VoxyPredictionBridge.level(position);
        if (closed || lod<0 || lod>4) return;
        meshDetailChecks++;
        // Two native sections per axis share a 64-cell prediction tile. Native leaves can
        // already exist before this overlay arrives, so subdivision is not the only demand source.
        if (!requestDetail(lod+1,VoxyPredictionBridge.x(position)>>1,VoxyPredictionBridge.z(position)>>1,real,true))
            meshDetailMisses++;
    }

    private boolean requestDetail(int lod,int sectionX,int sectionZ,VoxyPredictionBridge.RealColumn real,boolean meshRequest) {
        return requestDetail(lod,sectionX,sectionZ,real,meshRequest,false);
    }

    private boolean requestDetail(int lod,int sectionX,int sectionZ,VoxyPredictionBridge.RealColumn real,
                                  boolean meshRequest, boolean prefetch) {
        if (closed) return true;
        int span = 32 << lod, spacing = 1 << (lod - 1);
        long bx = (long)sectionX * span, bz = (long)sectionZ * span;
        if (outside(bx, bz, span)) return true;
        var key = new Detail(sectionX, sectionZ, lod - 1);
        if (!prefetch) pendingViewPrefetch.remove(key);
        var cells=spatial.get(span);
        Tile exact=cells==null ? null : cells.get(pack(sectionX,sectionZ));
        if (exact!=null && exact.step()<=spacing) {
            if (prefetch) return true;
            meshDetails.remove(key);
            rendererDemandChanged |= rendererDemand.remove(key) != null;
            details.request(key,true);
            return true;
        }
        var candidates = intersect(bx, bz, span);
        if (candidates.isEmpty() && observedView==null) return true;
        // Tile boundaries align to chunks. A complete precise tile is the common fast path.
        boolean ready = false;
        for (Tile t : candidates) if (t.step() <= spacing && t.baseX() <= bx && t.baseZ() <= bz
                && t.baseX() + (long)t.span() >= bx + span && t.baseZ() + (long)t.span() >= bz + span) {
            ready = true; break;
        }
        if (!ready) {
            ready = true;
            for (long z = bz; ready && z < bz + span; z += 16) for (long x = bx; x < bx + span; x += 16) {
                boolean covered = false;
                for (Tile t : candidates) if (t.step() <= spacing && x >= t.baseX() && z >= t.baseZ()
                        && x < t.baseX() + (long)t.span() && z < t.baseZ() + (long)t.span()) {
                    covered = true; break;
                }
                if (!covered && !real.contains((int)Math.floorDiv(x, 16), (int)Math.floorDiv(z, 16))) { ready = false; break; }
            }
        }
        if (prefetch) return ready;
        if (!ready && !detailLoading) {
            if (meshRequest) meshDetails.add(key);
            return false;
        }
        if (ready) {
            meshDetails.remove(key);
            rendererDemandChanged |= rendererDemand.remove(key) != null;
        } else {
            if (meshRequest) meshDetails.add(key);
            if (!rendererDemand.containsKey(key)) {
                rendererDemand.put(key, System.nanoTime());
                rendererDemandChanged = true;
            }
        }
        details.request(key,ready);
        return ready;
    }

    static Tile build(PredictionTileKey key, ClientColumnSample[] samples, int grid, int step,
                      ClientTerrainSampler sampler, PredictionVegetation.Tile plants,
                      dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities) {
        return build(key, samples, grid, step, sampler, plants, cities, false);
    }

    static Tile build(PredictionTileKey key, ClientColumnSample[] samples, int grid, int step,
                      ClientTerrainSampler sampler, PredictionVegetation.Tile plants,
                      dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, boolean surfaceComplete) {
        return build(key,samples,grid,step,sampler,plants,cities,surfaceComplete,null,null);
    }
    static Tile build(PredictionTileKey key,ClientColumnSample[] samples,int grid,int step,
                      ClientTerrainSampler sampler,PredictionVegetation.Tile plants,
                      dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities,boolean surfaceComplete,
                      Tile previous,ClientColumnSample[] previousSamples) {
        int axis = grid - 2, span = axis * step, bx = key.tileX() * span, bz = key.tileZ() * span;
        Column[] columns = new Column[axis * axis];
        var features = new PredictionVoxyBoxes.Builder();
        var names = sampler.cacheBiomes();
        var resolvedBiomes = new HashMap<Holder<Biome>, String>();
        var palette = new PredictionVoxyColumns();
        // Cache before constructing runs. A hash only selects a candidate, and legacy
        // samples without a biome index still resolve their tint at each coordinate.
        var recentSamples = new ClientColumnSample[128];
        var recentColumns = new Column[128];
        var runs = new ArrayList<Run>(4);
        ClientColumnSample[] display = new ClientColumnSample[(axis+1)*(axis+1)];
        for (int z=0;z<=axis;z++) for(int x=0;x<=axis;x++) display[z*(axis+1)+x]=samples[(z+1)*grid+x+1];
        display = PredictionCityGeometry.ground(display,cities,bx,bz,step,axis+1,null).samples();
        PredictionCityGeometry city = cities == null ? null : new PredictionCityGeometry(cities, bx, bz, axis, step, display);
        boolean reuse=city==null && previous!=null && key.equals(previous.key()) && axis==previous.axis()
                && step==previous.step() && previousSamples!=null && previousSamples.length==display.length;
        for (int z = 0; z < axis; z++) for (int x = 0; x < axis; x++) {
            if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
            int cell = z * axis + x;
            var sample = display[z*(axis+1)+x];
            if(reuse && sample.equals(previousSamples[z*(axis+1)+x])) {
                columns[cell]=palette.retain(previous.columns()[cell]);continue;
            }
            if (city != null && !sample.captured()) {
                for (var face : city.faces(cell)) cityBox(features,face);
                for (var face : city.overlays(cell)) cityBox(features,face);
            }
            String biome = biome(sample, names, sampler, bx + x * step, bz + z * step, resolvedBiomes);
            int slot = (sample.surfaceY() + 31 * sample.topBlockIndex() + 17 * sample.biomeIndex()) & 127;
            if (sample.equals(recentSamples[slot]) && biome.equals(recentColumns[slot].biome())) {
                columns[cell] = recentColumns[slot];
                continue;
            }
            runs.clear();
            terrain(runs, sample, step, sampler.profile().minY());
            recentSamples[slot] = sample;
            columns[cell] = recentColumns[slot] = palette.column(runs, biome, (sample.flags() & ClientColumnSample.FLAG_CITY_GROUND) != 0);
        }
        int cityFeatures = features.size();
        vegetation(features, plants, cities, bx, bz);
        return new Tile(key, bx, bz, span, axis, step, columns, features.build(), palette.bytes(columns.length), surfaceComplete, cityFeatures);
    }

    private static String biome(ClientColumnSample sample, List<String> names, ClientTerrainSampler sampler,
                                int x, int z, Map<Holder<Biome>, String> resolved) {
        int index = sample.biomeIndex();
        if (index >= 0 && index < names.size() && !names.get(index).isEmpty()) return names.get(index);
        // Legacy or external records may lack a biome index. Resolve identity once on
        // the publication worker; Voxy's mapper/model applies the actual biome tint.
        int y = (sample.hasFluid() ? sample.fluidY() : sample.surfaceY()) - 1;
        var holder = sampler.decorationContext().noiseBiome(
                QuartPos.fromBlock(x), QuartPos.fromBlock(y), QuartPos.fromBlock(z));
        if (holder == null) return "minecraft:plains";
        return resolved.computeIfAbsent(holder, biome -> biome.unwrapKey()
                .map(key -> key.location().toString()).orElse("minecraft:plains"));
    }

    private static void vegetation(PredictionVoxyBoxes.Builder features, PredictionVegetation.Tile plants,
            dev.xantha.vss.common.worldgen.LostCityPreview.Tile cities, int bx, int bz) {
        plants.forEachVoxel((x,y,z,size,height,state)->{
            if(cities==null || !PredictionCityGeometry.vegetationOwner(cities.atBlock(bx+x,bz+z)))
                features.add(x,y,z,x+size,y+height,z+size,state);
        });
    }

    static void terrain(List<Run> runs, ClientColumnSample s, int step, int minY) {
        if (s == null) return;
        // Local exterior air is valid only for the footprint that was actually probed.
        // Parent reductions can retain a finer column: stretching its cave across a
        // larger tile cell opens false seams. Full interior/floating volumes stay exact.
        if (s.volume() != null && (!PredictionExteriorColumns.profiled(s)
                || PredictionWallEvidence.hasInterior(s, step))) {
            for (int i = 0; i < s.volume().size(); i++) {
                int block = s.volume().block(i);
                runs.add(new Run(s.volume().bottom(i), s.volume().top(i), state(block)));
            }
            // Exterior occupancy columns contain generic rock. Keep the actual sampled cap material.
            if (PredictionExteriorColumns.profiled(s) && s.hasSurface())
                runs.add(new Run(s.surfaceY() - 1, s.surfaceY(), state(s.topBlockIndex())));
        } else if (s.hasSurface()) {
            int top = s.surfaceY();
            // SURFACE_ONLY describes sampling provenance, not air below the surface.
            // The exterior heightfield is closed, as in PredictionWallEvidence.intervals.
            // Only explicit spans/volumes prove an underside or an underground air gap.
            // This approximation belongs to the render overlay, never the real world store.
            int bottom = !PredictionExteriorColumns.profiled(s) && s.floating() ? s.surfaceBottom() : minY;
            add(runs, bottom, Math.max(bottom, top - 4), state(s.deepBlockIndex()));
            add(runs, Math.max(bottom, top - 4), top - 1, state(s.underBlockIndex()));
            add(runs, Math.max(bottom, top - 1), top, state(s.topBlockIndex()));
            if (!PredictionExteriorColumns.profiled(s) && s.hasLowerSpan())
                add(runs, s.lowerBottom(), s.lowerTop(), state(s.deepBlockIndex()));
        }
        if (s.hasFluid()) {
            add(runs, Math.max(minY, s.surfaceY()), s.fluidY(),
                    (s.fluid() == 2 ? Blocks.LAVA : Blocks.WATER).defaultBlockState());
            if (s.ice()) add(runs, s.fluidY() - 1, s.fluidY(), Blocks.ICE.defaultBlockState());
        }
        if (s.snow() && s.hasSurface()) add(runs, s.surfaceY(), s.surfaceY() + 1, Blocks.SNOW.defaultBlockState());
    }
    private static void add(List<Run> target, int bottom, int top, BlockState state) {
        if (top > bottom && state != null && !state.isAir()) target.add(new Run(bottom, top, state));
    }
    private static BlockState state(int id) {
        return id == ClientColumnSample.NO_BLOCK || id < 0 ? Blocks.STONE.defaultBlockState()
                : BuiltInRegistries.BLOCK.byId(id).defaultBlockState();
    }
    private static void cityBox(PredictionVoxyBoxes.Builder features, PredictionCityGeometry.Face face) {
        int bottom = face.y() - (face.direction() == 0 ? 1 : 0);
        int x = face.x() - (face.direction() == 4 ? 1 : 0), z = face.z() - (face.direction() == 2 ? 1 : 0);
        features.add(x,bottom,z,x+Math.max(1,face.dx()),bottom+Math.max(1,face.dy()),
                z+Math.max(1,face.dz()),Block.stateById(face.state()));
    }

    private static Extent extent(Tile tile, Tile old, Extent previous) {
        int terrainMin = Integer.MAX_VALUE, terrainMax = Integer.MIN_VALUE;
        if (old != null && previous != null && old.columns() == tile.columns()) {
            terrainMin = previous.terrainMin(); terrainMax = previous.terrainMax();
        } else for (Column column : tile.columns()) for (Run run : column.runs()) {
            terrainMin = Math.min(terrainMin, run.bottom()); terrainMax = Math.max(terrainMax, run.top());
        }
        int featureMin = Integer.MAX_VALUE, featureMax = Integer.MIN_VALUE;
        var boxes=tile.boxes();
        for (int i=0;i<boxes.size();i++) {featureMin=Math.min(featureMin,boxes.coordinate(i,1));featureMax=Math.max(featureMax,boxes.coordinate(i,4));}
        int lightMin = Integer.MAX_VALUE, lightMax = Integer.MIN_VALUE;
        // Summarize emitters once per publication, rather than scan all materials for every section.
        var seen = Collections.newSetFromMap(new IdentityHashMap<Column,Boolean>());
        for (Column column : tile.columns()) if (seen.add(column)) for (Run run : column.runs())
            if (run.state().getLightEmission() > 1) {
                lightMin = Math.min(lightMin,run.bottom()); lightMax = Math.max(lightMax,run.top());
            }
        for (int i=0;i<boxes.size();i++) if (boxes.state(i).getLightEmission()>1) {
            lightMin=Math.min(lightMin,boxes.coordinate(i,1));lightMax=Math.max(lightMax,boxes.coordinate(i,4));
        }
        return new Extent(terrainMin, terrainMax, featureMin, featureMax, lightMin, lightMax);
    }
    // Ownership changes can reveal a coarser source, including its known air and taller plants.
    private int[] changeHeight(Tile tile, Extent before, Extent after, boolean featuresOnly) {
        int min = Integer.MAX_VALUE, max = Integer.MIN_VALUE;
        for (Tile candidate : intersect(tile.baseX(), tile.baseZ(), tile.span())) {
            Extent e = extents.get(candidate.key());
            min = Math.min(min, featuresOnly ? e.featureMin() : e.min());
            max = Math.max(max, featuresOnly ? e.featureMax() : e.max());
        }
        for (Extent e : new Extent[]{before, after}) if (e != null) {
            min = Math.min(min, featuresOnly ? e.featureMin() : e.min());
            max = Math.max(max, featuresOnly ? e.featureMax() : e.max());
        }
        return new int[]{min, max};
    }
    Tile put(Tile tile) { return put(tile, () -> true); }
    private record Footprint(int minX,int minZ,int maxX,int maxZ) {
        static Footprint of(Tile tile) {return new Footprint(tile.baseX(),tile.baseZ(),tile.baseX()+tile.span(),tile.baseZ()+tile.span());}
    }
    private static Footprint changedTerrain(Tile old,Tile tile) {
        int minX=tile.axis(),minZ=tile.axis(),maxX=-1,maxZ=-1;
        for(int i=0;i<tile.columns().length;i++)if(!old.columns()[i].equals(tile.columns()[i])) {
            // A changed anchor biome can recolor a feature beyond the terrain column's footprint.
            if(!old.columns()[i].biome().equals(tile.columns()[i].biome()) && !tile.features().isEmpty())return Footprint.of(tile);
            int x=i%tile.axis(),z=i/tile.axis();
            minX=Math.min(minX,x);minZ=Math.min(minZ,z);maxX=Math.max(maxX,x);maxZ=Math.max(maxZ,z);
        }
        return new Footprint(tile.baseX()+minX*tile.step(),tile.baseZ()+minZ*tile.step(),
                tile.baseX()+(maxX+1)*tile.step(),tile.baseZ()+(maxZ+1)*tile.step());
    }
    private static boolean sameFeatureBiomes(Tile old,Tile tile) {
        if(tile.features().isEmpty())return true;
        for(int i=0;i<tile.columns().length;i++)
            if(!old.columns()[i].biome().equals(tile.columns()[i].biome()))return false;
        return true;
    }
    Tile put(Tile tile, java.util.function.BooleanSupplier current) {
        // Compare immutable input outside the lock. Equal republished samples must not cancel valid builds.
        for(;;) {
        Tile observed;Extent before;
        synchronized(this) {
            if(closed || !current.getAsBoolean())return null;
            observed=tiles.get(tile.key());if(observed==tile) {unchangedPublications++;return observed;}
            before=extents.get(tile.key());
        }
        boolean sameShape=observed!=null && observed.baseX()==tile.baseX() && observed.baseZ()==tile.baseZ()
                && observed.span()==tile.span() && observed.axis()==tile.axis() && observed.step()==tile.step();
        boolean sameColumns=sameShape && Arrays.equals(observed.columns(),tile.columns());
        boolean sameFeatures=sameShape && observed.decorationStep()==tile.decorationStep() && observed.templateFeatures()==tile.templateFeatures()
                && observed.approximateDecorations()==tile.approximateDecorations()
                && observed.surfaceComplete()==tile.surfaceComplete()
                && observed.cityFeatures()==tile.cityFeatures() && observed.features().equals(tile.features());
        boolean sameContent=sameColumns && sameFeatures;
        Footprint affected=!sameColumns && sameFeatures ? changedTerrain(observed,tile) : Footprint.of(tile);
        PredictionTerrainChange terrainChange=null;
        // Stable grids do not change ownership. Compare run intervals before
        // composing any native sections, rather than invalidating solid ground
        // from the dimension floor for a one-block surface edit.
        if(!sameColumns && sameFeatures && sameFeatureBiomes(observed,tile)) {
            terrainChange=new PredictionTerrainChange();
            for(int i=0;i<tile.columns().length;i++)terrainChange.compare(observed.columns()[i],tile.columns()[i]);
        }
        int[] featureChanges=null;
        // Stable vegetation ownership permits a local update. Completion, first
        // coverage and city/vegetation ownership transitions still cover the tile.
        if(sameColumns && !sameFeatures && observed.surfaceComplete()==tile.surfaceComplete()
                && observed.approximateDecorations()==tile.approximateDecorations() && observed.decorationStep()==tile.decorationStep()
                && observed.templateFeatures()==tile.templateFeatures()
                && observed.cityFeatures()==tile.cityFeatures() && observed.hasVegetation()==tile.hasVegetation()) {
            featureChanges=tile.boxes().changedBounds(observed.boxes());
            if(featureChanges[0]<featureChanges[3])affected=new Footprint(tile.baseX()+featureChanges[0],tile.baseZ()+featureChanges[2],
                    tile.baseX()+featureChanges[3],tile.baseZ()+featureChanges[5]);
        }
        // Preserve reduced-column identities when only decoration/completion changed.
        if(sameColumns && observed.columns()!=tile.columns())tile=new Tile(tile.key(),tile.baseX(),tile.baseZ(),tile.span(),
                tile.axis(),tile.step(),observed.columns(),tile.features(),tile.terrainBytes,tile.surfaceComplete(),tile.cityFeatures(),tile.featureIndex(),tile.approximateDecorations(),tile.decorationStep(),tile.templateFeatures());
        if(sameFeatures && observed.features()!=tile.features())tile=new Tile(tile.key(),tile.baseX(),tile.baseZ(),tile.span(),
                tile.axis(),tile.step(),tile.columns(),observed.features(),tile.terrainBytes,tile.surfaceComplete(),tile.cityFeatures(),observed.featureIndex(),tile.approximateDecorations(),tile.decorationStep(),tile.templateFeatures());
        Extent prepared = sameContent ? before : extent(tile, observed, before);
        int[] height;ChangeInput input;boolean rangeReduced;
        synchronized(this) {
            if(closed || !current.getAsBoolean())return null;
            if(tiles.get(tile.key())!=observed)continue;
            if(sameContent) {unchangedPublications++;return observed;}
            height=changeHeight(tile,before,prepared,sameColumns);
            rangeReduced=terrainChange!=null && lastMapper!=null && lastMapper.hasSkyLight()
                    && (terrainChange.bottom()>height[0] || terrainChange.top()<height[1]);
            if(terrainChange!=null && lastMapper!=null && lastMapper.hasSkyLight())
                height=new int[]{terrainChange.bottom(),terrainChange.top()};
            if(featureChanges!=null && featureChanges[0]<featureChanges[3])height=new int[]{featureChanges[1],featureChanges[4]};
            input=changeInput(tile,affected,height);
        }
        var change=publicationChange(observed,tile,!sameColumns,input);
        var invalidation=prepareInvalidation(input,change);
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return null;
            Tile old = tiles.get(tile.key()); if(old!=observed || !changeCurrent(input,tile))continue;
            if(sameColumns)retainedColumnPublications++;
            if(rangeReduced)terrainRangeReductions++;
            if(old!=null && old.columns()!=tile.columns())retireColumns(old);
            if (old != null && !sameFeatures) projections.retire(old.key());
            Extent after = prepared;
            tiles.put(tile.key(), tile); extents.put(tile.key(), after);
            // Publication is the completion event. Waiting for a later native retry keeps
            // finished work in the bounded pending queue and evicts useful new demand.
            int lod=tile.key().lod();
            if (tile.span()==(64L<<lod) && tile.step()<=(1<<lod)) {
                var detail = new Detail(tile.key().tileX(), tile.key().tileZ(), lod);
                meshDetails.remove(detail);
                rendererDemandChanged |= rendererDemand.remove(detail) != null;
                details.request(detail, true);
            }
            tileBytes += tile.bytes() - (old == null ? 0 : old.bytes());
            featureBytes+=tile.boxes().bytes()-(old==null?0:old.boxes().bytes());
            featureIndexBytes+=tile.featureIndex().bytes()-(old==null?0:old.featureIndex().bytes());
            featureCount+=tile.features().size()-(old==null?0:old.features().size());
            mapVersions.put(tile.key(), ++mapRevision);
            spatial.computeIfAbsent(tile.span(), ignored -> new HashMap<>()).put(pack(tile.key().tileX(),tile.key().tileZ()),tile);
            boolean localChange = terrainChange != null || featureChanges != null && featureChanges[0] < featureChanges[3];
            invalidate(affected, height[0], height[1], invalidation, localChange);
        }
        notifyChange(affected, height,change);
        return tile;
        }
    }
    void remove(PredictionTileKey key) {
        remove(key, () -> true);
    }
    void removeLater(PredictionTileKey key, java.util.function.BooleanSupplier current) {
        retirements.submit(key, () -> remove(key, current));
    }
    boolean retiring() { return retirements.active(); }
    void removeLater(PredictionTileKey key, java.util.function.BooleanSupplier current, Runnable released) {
        retirements.submit(key, () -> remove(key, current), released);
    }
    private void remove(PredictionTileKey key, java.util.function.BooleanSupplier current) {
        for(;;) {
        Tile old;int[] height;ChangeInput input;
        synchronized (this) {
            if (closed || !current.getAsBoolean()) return;
            old = tiles.get(key); if (old == null) return;
            height = changeHeight(old, extents.get(key), null, false);
            input=changeInput(old,Footprint.of(old),height);
        }
        var change=publicationChange(old,null,true,input);
        var invalidation=prepareInvalidation(input,change);
        synchronized(this) {
            if (closed || !current.getAsBoolean()) return;
            if(tiles.get(key)!=old || !changeCurrent(input,old))continue;
            retireColumns(old);
            projections.retire(key);
            tiles.remove(key); tileBytes -= old.bytes();
            featureBytes-=old.boxes().bytes();featureIndexBytes-=old.featureIndex().bytes();featureCount-=old.features().size();
            extents.remove(key);
            invalidate(Footprint.of(old), height[0], height[1], invalidation, false);
            details.releaseResident(new Detail(key.tileX(),key.tileZ(),key.lod()));
            mapVersions.remove(key); ++mapRevision;
            var cells=spatial.get(old.span()); cells.remove(pack(key.tileX(),key.tileZ()));
            if(cells.isEmpty()) spatial.remove(old.span());
        }
        notifyChange(Footprint.of(old), height,change);
        return;
        }
    }
    private record ChangeInput(long revision,VoxyPredictionBridge.Mapper mapper,boolean precise,List<Tile> peers,
            it.unimi.dsi.fastutil.longs.LongArrayList positions) { }
    private ChangeInput changeInput(Tile tile,Footprint area,int[] height) {
        int reach=lastMapper!=null && !lastMapper.hasSkyLight()?PredictionVoxyLighting.REACH:0;
        return new ChangeInput(mapRevision,lastMapper,lastMapper!=null && lastMapper.hasSkyLight(),
                intersect(tile.baseX(),tile.baseZ(),tile.span()),cachedPositions.intersect((long)area.minX()-reach,
                (long)height[0]-reach,(long)area.minZ()-reach,(long)area.maxX()+reach,(long)height[1]+reach,(long)area.maxZ()+reach));
    }
    private boolean changeCurrent(ChangeInput input,Tile tile) {
        if(lastMapper!=input.mapper())return false;
        if(mapRevision==input.revision())return true;
        // Unrelated publications do not revoke local evidence or force it to rebuild.
        var peers=intersect(tile.baseX(),tile.baseZ(),tile.span());
        if(peers.size()!=input.peers().size())return false;
        // Hash bucket order can change when distant tiles arrive; membership
        // and immutable tile identity are the evidence, not iteration order.
        for(Tile peer:input.peers())if(tiles.get(peer.key())!=peer)return false;
        return true;
    }
    private java.util.function.LongPredicate publicationChange(Tile before,Tile after,boolean terrain,ChangeInput input) {
        // Darkness uses a propagated block-light halo; retain its complete
        // invalidation until the lighting owner can prove a narrower change.
        if(!input.precise())return pos->true;
        return new PredictionVoxyChange(before,after,input.peers(),terrain);
    }
    private static it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap prepareInvalidation(ChangeInput input,java.util.function.LongPredicate change) {
        var decisions=new it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap();
        decisions.defaultReturnValue(true);
        for(long pos:input.positions())decisions.put(pos,change.test(pos));
        return decisions;
    }
    private void notifyChange(Footprint area, int[] height,java.util.function.LongPredicate change) {
        if (height[0] < height[1]) VoxyPredictionBridge.surfaceChanged(this,
                area.minX() - 16, height[0] - 16, area.minZ() - 16,
                area.maxX() + 16, height[1] + 16, area.maxZ() + 16,change);
    }
    synchronized long bytes() { return tileBytes + mappedBytes + columnBytes + faceBytes + projections.bytes(); }
    synchronized Map<String, Object> diagnostics() {
        return Map.ofEntries(Map.entry("voxelTiles",tiles.size()),Map.entry("terrainBytes",tileBytes-featureBytes-featureIndexBytes),
                Map.entry("pendingRetirements",retirements.size()),
                Map.entry("featureBytes",featureBytes),Map.entry("featureIndexBytes",featureIndexBytes),Map.entry("featureCount",featureCount),
                Map.entry("terrainRangeReductions",terrainRangeReductions),
                Map.entry("horizonMoves",horizonMoves), Map.entry("horizonRemoved",horizonRemoved),
                Map.entry("horizonAborted",horizonAborted), Map.entry("cacheDenied",cacheDenied), Map.entry("cacheInserted",cacheInserted),
                Map.entry("horizonSectionCopies",horizonSectionCopies.sum()), Map.entry("horizonFaceCopies",horizonFaceCopies.sum()),
                Map.entry("horizonMaskShadow", horizonShadow.snapshot()),
                Map.entry("horizonNotifications",horizonNotifications.sum()), Map.entry("cachedSections", mapped.size()), Map.entry("cacheHits", cacheHits.sum()), Map.entry("sectionBuilds", sectionBuilds.sum()), Map.entry("lightingBuilds", lightingBuilds.sum()),
                Map.entry("coalescedReads", coalesced.sum()), Map.entry("emptyReads", emptyReads.sum()),
                Map.entry("inFlightSections", activeSectionBuilds),
                Map.entry("patchBuilds",patchBuilds.sum()), Map.entry("patchColumns",patchColumns.sum()),
                Map.entry("projectionBytes", projections.bytes()), Map.entry("projectionHits", projections.hits()),
                Map.entry("projectionBuilds", projectionBuilds.sum()),
                Map.entry("patchBytes",patchBytes), Map.entry("patchBases",patchBases.size()),
                Map.entry("mappedBytes", mappedBytes),Map.entry("sectionCacheLimit",sectionLimit),
                Map.entry("cachedColumns",columnCachedCount),Map.entry("columnCacheLimit",columnLimit),Map.entry("faceCacheLimit",faceLimit), Map.entry("cacheEvictions", mappedEvictions), Map.entry("cacheInvalidations", mappedInvalidations),
                Map.entry("uniformColumnReuses",uniformColumnReuses.sum()),
                Map.entry("columnSecondChances",columnSecondChances),Map.entry("columnCacheBytes",columnBytes),Map.entry("columnBuilds",columnBuilds.sum()),
                Map.entry("invalidationCandidates",cachedPositions.candidates()),Map.entry("indexedCachedPositions",cachedPositions.size()),
                Map.entry("columnCacheHits",columnHits.sum()),Map.entry("faceBuilds",faceBuilds.sum()),
                Map.entry("directSectionWrites",directWrites.sum()),
                Map.entry("columnBuildNanos",columnBuildNanos.sum()),Map.entry("columnWaitNanos",columnWaitNanos.sum()),
                Map.entry("sectionBuildNanos",sectionBuildNanos.sum()),Map.entry("sectionWaitNanos",sectionWaitNanos.sum()),
                Map.entry("faceBuildNanos",faceBuildNanos.sum()),Map.entry("invalidatedBuilds",invalidatedBuilds),
                Map.entry("mapperRetirements",mapperRetirements),Map.entry("columnEvictions",columnEvictions),
                Map.entry("featureQueries",featureQueries.sum()),Map.entry("skippedFeatureTiles",skippedFeatureTiles.sum()),
                Map.entry("columnCachePages",reducedColumns.size()),Map.entry("columnPageBuilds",columnPageBuilds.sum()),Map.entry("unchangedPublications",unchangedPublications),Map.entry("retainedColumnPublications",retainedColumnPublications),
                Map.entry("cachedFaces",mappedFaces.size()),Map.entry("faceCacheBytes",faceBytes),
                Map.entry("faceCacheHits",faceCacheHits),Map.entry("faceCacheEvictions",faceCacheEvictions),
                Map.entry("detailRequests", details.pending()+details.residents()), Map.entry("detailEvictions", details.evicted()),
                Map.entry("detailDeferred", details.deferred()), Map.entry("detailPending",details.pending()),
                Map.entry("viewDemandBuilds",viewDemandBuilds),Map.entry("viewDemandTargets",viewDemandTargets),
                Map.entry("detailWaiting",details.waiting()),
                Map.entry("viewPrefetchPending",pendingViewPrefetch.size()),
                Map.entry("arrivalDeferred",arrivalDeferred),Map.entry("arrivalSkipped",arrivalSkipped),
                Map.entry("arrivalResumed",arrivalResumed),Map.entry("arrivalWaiting",arrivalWait.size()),
                Map.entry("visualExtraSkipped",visualExtraSkipped),
                Map.entry("viewPrefetchRemaining",viewPrefetch.size()-nextViewPrefetch),
                Map.entry("detailResidents",details.residents()),Map.entry("detailDormant",details.dormant()),Map.entry("protectedSections",protectedMapped.size()),Map.entry("protectedBytes",protectedBytes),
                Map.entry("meshDetailChecks",meshDetailChecks),Map.entry("meshDetailMisses",meshDetailMisses),
                Map.entry("meshDetailPending",meshDetails.size()));
    }
    @Override public synchronized VoxyPredictionBridge.Retention retainSection(long bytes) {
        if (closed) return null;
        if (budget == null) return () -> { };
        var lease = budget.tryReserve(bytes);
        if (lease == null) return null;
        lease.retain(bytes); return lease::close;
    }
    private void invalidate(Footprint area, int minY, int maxY,
                            it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap decisions, boolean localChange) {
        int reach = lastMapper != null && !lastMapper.hasSkyLight() ? PredictionVoxyLighting.REACH : 0;
        // New builds can arrive during preparation. Retire uncaptured candidates
        // conservatively too; they must never cache pre-publication geometry.
        for(long pos:cachedPositions.intersect((long)area.minX()-reach,(long)minY-reach,(long)area.minZ()-reach,
                (long)area.maxX()+reach,(long)maxY+reach,(long)area.maxZ()+reach))if(decisions.get(pos)) {
            // Exact local edits can keep planes outside the changed voxel footprint.
            // Whole-tile transitions may change the section from present to absent.
            for (int face = 0; face < 6; face++) {
                if (!localChange || reach != 0 || faceIntersects(pos, face, area, minY, maxY)) {
                    removeFace(new FaceKey(pos, face));
                }
            }
            boolean building = buildingSections.containsKey(pos);
            if (building || mapped.containsKey(pos)) {
                if (building) invalidatedBuilds++;
                mappedInvalidations++;
                removeMapped(pos);
            }
        }
    }
    private static boolean faceIntersects(long pos, int face, Footprint area, int minY, int maxY) {
        int step = 1 << VoxyPredictionBridge.level(pos);
        int offset = (face & 1) * 31 * step;
        int span = 32 * step;
        return switch (face >> 1) {
            case 0 -> overlapsPlane((long) VoxyPredictionBridge.x(pos) * span + offset, step, area.minX(), area.maxX());
            case 1 -> overlapsPlane((long) VoxyPredictionBridge.y(pos) * span + offset, step, minY, maxY);
            default -> overlapsPlane((long) VoxyPredictionBridge.z(pos) * span + offset, step, area.minZ(), area.maxZ());
        };
    }

    private static boolean overlapsPlane(long plane, int step, int min, int max) {
        return plane < max && plane + step > min;
    }

    private static long pack(int x,int z) { return (long)x<<32 | z&0xffffffffL; }
    private void releaseMapped(MappedSection section) {
        mappedBytes -= section.bytes();
        section.retention().close();
    }
    private void clearMapped() { mapped.values().forEach(this::releaseMapped); mapped.clear(); probation.clear(); protectedMapped.clear();
        patchBases.values().forEach(this::releaseMapped);
        patchBases.clear();
        patchBytes = 0;
        projections.trim(0);
        buildingSections.clear();
        notifyAll();
        protectedBytes=0;
        mappedFaces.values().forEach(this::releaseFace);mappedFaces.clear();cachedPositions.clear();
        while(columnClock!=null)removeColumn(columnClock.key); }
    private void releaseFace(FaceBuild face) {
        if(face.retention!=null) {face.retention.close();face.retention=null;faceBytes-=face.bytes;}
    }
    private void evictFace() {
        var iterator=mappedFaces.entrySet().iterator();var entry=iterator.next();iterator.remove();
        cachedPositions.remove(entry.getKey().position());releaseFace(entry.getValue());faceCacheEvictions++;
    }
    private void removeFace(FaceKey key) {
        var face=mappedFaces.remove(key);if(face!=null) {cachedPositions.remove(key.position());releaseFace(face);}
    }
    private void removeColumn(ColumnKey key) {
        var entry=reducedColumns.remove(key);
        if(entry!=null) {
            if(entry.next==entry)columnClock=null;
            else {entry.previous.next=entry.next;entry.next.previous=entry.previous;
                if(columnClock==entry)columnClock=entry.next;}
            entry.previous=null;entry.next=null;
            columnBytes-=entry.bytes();columnCachedCount-=entry.runs.columns;entry.lease.close();
        }
        var keys=tileColumns.get(key.columns);
        if(keys!=null) {keys.remove(key);if(keys.isEmpty())tileColumns.remove(key.columns);}
    }
    private void retireColumns(Tile tile) {
        var keys=tileColumns.get(tile.columns());
        if(keys!=null)for(var key:List.copyOf(keys))removeColumn(key);
    }
    private PredictionVoxyColumnRuns.Page reducedColumn(Tile tile,int step,int minX,int minZ,int maxX,int maxZ,
            VoxyPredictionBridge.Mapper mapper,PredictionVoxyMaterials materials,boolean paged,
            Map<ColumnKey,PredictionVoxyColumnRuns.Page> local) {
        var probe=COLUMN_PROBE.get();probe.columns=tile.columns();probe.axis=tile.axis();probe.mapper=mapper;
        probe.step=step;probe.minX=minX;probe.minZ=minZ;probe.maxX=maxX;probe.maxZ=maxZ;probe.paged=paged;
        CachedColumn hit;
        try {var page=local.get(probe);if(page!=null) {columnHits.increment();return page;}hit=reducedColumns.get(probe);}
        finally {probe.columns=null;probe.mapper=null;}
        if(hit!=null) {hit.referenced=true;columnHits.increment();return hit.runs;}
        var key=new ColumnKey(tile.columns(),tile.axis(),mapper,step,minX,minZ,maxX,maxZ,paged);
        var future=new java.util.concurrent.CompletableFuture<PredictionVoxyColumnRuns.Page>();
        var pending=reducingColumns.putIfAbsent(key,future);
        if(pending!=null) {columnHits.increment();long started=System.nanoTime();
            try {var result=pending.join();local.put(key,result);return result;}finally {columnWaitNanos.add(System.nanoTime()-started);} }
        long started=System.nanoTime();
        try {
            var result=reduceColumn(tile,key,mapper,materials);local.put(key,result);future.complete(result);return result;
        } catch(Throwable failure) {future.completeExceptionally(failure);throw failure;}
        finally {columnBuildNanos.add(System.nanoTime()-started);reducingColumns.remove(key,future);}
    }
    // Sample the vertical centre for exposed End terrain. Rounding both ends
    // outward makes a thin ledge occupy a full voxel even when its centre is air.
    private static int terrainSampleOffset(Tile tile, int step) {
        return tile.key().dimension().equals(net.minecraft.world.level.Level.END) ? step / 2 : 0;
    }

    private static final long SKY_MASK = 15L << 56;

    // Contiguous water can be split by kelp or a change in block state. Its cap is
    // world Y, even when the requested section or neighbor plane ends below it.
    private static int waterCap(List<Run> runs, int index) {
        int cap = runs.get(index).top();
        for (int i = index + 1; i < runs.size(); i++) {
            Run next = runs.get(i);
            if (next.bottom() != cap || !water(next)) break;
            cap = next.top();
        }
        return cap;
    }
    static boolean water(Run run) {
        var fluid = run.state().getFluidState().getType();
        return fluid == net.minecraft.world.level.material.Fluids.WATER
                || fluid == net.minecraft.world.level.material.Fluids.FLOWING_WATER;
    }
    // Voxy selects the highest occupied sample among equally opaque water cells.
    // run.top() and the voxel ceiling are exclusive, even on a clipped neighbor face.
    private static int waterDepth(Run run, int cap, int ceiling) {
        return cap - Math.min(run.top(), ceiling) + 1;
    }

    // Let the solid bed win mixed cells, except when that would erase the last water layer.
    private static int waterBottom(List<Run> runs, int index, int step, int bottom) {
        if (step == 1 || index == 0) return bottom;
        Run run = runs.get(index), bed = runs.get(index - 1);
        if (bed.top() != run.bottom() || !bed.state().canOcclude() || water(bed)) return bottom;
        return Math.min(Math.floorDiv(waterCap(runs, index) - 1, step), -Math.floorDiv(-run.bottom(), step));
    }

    // Voxy's own reduction keeps a sheet of ice for one level only. From this cell size on a real frozen sea is drawn
    // as the water under it, where a predicted sheet would grow into ice as thick as the cell.
    private static final int OPEN_ICE_STEP_BLOCKS = 4;
    /** Whether a cell of this size shows the water under this run instead of the run, a sheet of ice on that water. */
    static boolean iceShowsWater(List<Run> runs, int index, int step) {
        if (step < OPEN_ICE_STEP_BLOCKS || index == 0 || !runs.get(index).state().is(Blocks.ICE)) return false;
        Run under = runs.get(index - 1);
        return water(under) && under.top() >= runs.get(index).bottom();
    }
    /** Whether that sheet is the lowest block of its cell. It lies on a cell full of water, so water in its place would stand one cell too high. */
    private static boolean iceIsLost(List<Run> runs, int index, int step) {
        return iceShowsWater(runs, index, step) && Math.floorMod(runs.get(index).bottom(), OPEN_ICE_STEP_BLOCKS) == 0
                && runs.get(index - 1).bottom() < runs.get(index).bottom();
    }
    /** The runs of a column for this cell size, with their indices. A water run reaches up through its ice; under a lost sheet it ends below it. */
    private static List<Run> runsAt(List<Run> runs, int step) {
        if (step < OPEN_ICE_STEP_BLOCKS) return runs;
        List<Run> cut = runs;
        for (int i = 1; i < runs.size(); i++) {
            if (!iceIsLost(runs, i, step)) continue;
            int bottom = runs.get(i).bottom();
            // A full volume and the surface fluid can both cover the same water.
            for (int j = i - 1; j >= 0 && water(runs.get(j)); j--) {
                Run under = runs.get(j);
                if (under.top() <= bottom) continue;
                if (cut == runs) cut = new ArrayList<>(runs);
                cut.set(j, new Run(under.bottom(), bottom, under.state()));
            }
        }
        return cut;
    }

    private static long underwaterSky(long value, int depth) {
        int sky = Math.min((int)(value >>> 56) & 15, Math.max(0, 15 - depth));
        return (value & ~SKY_MASK) | ((long) sky << 56);
    }

    private PredictionVoxyColumnRuns.Page reduceColumn(Tile tile,ColumnKey key,VoxyPredictionBridge.Mapper mapper,PredictionVoxyMaterials materials) {
        var already=reducedColumns.get(key);if(already!=null)return already.runs;
        int step=key.step;
        int sampleOffset = terrainSampleOffset(tile, step);
        int bottomBias = sampleOffset == 0 ? 0 : step - 1 - sampleOffset;
        var scratch=COLUMN_SCRATCH.get();if(scratch.busy)scratch=new ColumnScratch();scratch.busy=true;
        var builder=scratch.builder;
        try {
        int ratio=step/tile.step();
        // Exact grid-aligned pages use up to 8 x 8 output columns. A partial or
        // unaligned footprint is still reduced exactly as a one-column page.
        boolean paged=key.paged;
        int stride=paged ? ratio : Math.max(key.maxX-key.minX+1,key.maxZ-key.minZ+1);
        int across=paged ? (key.maxX-key.minX)/stride+1 : 1;
        int down=paged ? (key.maxZ-key.minZ)/stride+1 : 1;
        var page=new PredictionVoxyColumnRuns.PageBuilder(across*down);
        Column uniform = null;
        int reuses = 0;
        var coverage = scratch.coverage;
        Column[] columns = tile.columns();
        int axis = tile.axis();
        for(int z=0;z<down;z++)for(int x=0;x<across;x++) {
            int minX=key.minX+x*stride,minZ=key.minZ+z*stride;
            int maxX=paged ? Math.min(key.maxX,minX+stride-1) : key.maxX;
            int maxZ=paged ? Math.min(key.maxZ,minZ+stride-1) : key.maxZ;
            // The previous uniform footprint left exactly one source column in the
            // builder AND the coverage mask (including explicit air). It is a valid
            // starting point only when the highest-priority input is identical.
            Column first = columns[maxZ * axis + maxX];
            boolean reuse = first == uniform;
            if (!reuse) {
                builder.reset();
                coverage.reset();
            }
            Column previous = reuse ? first : null;
            uniform = first;
            // Preserve reverse raster order without a divide and remainder per cell.
            for (int row=maxZ*axis; row>=minZ*axis; row-=axis) for (int at=row+maxX; at>=row+minX; at--) {
                Column column = columns[at];
                if (column == previous) continue;
                if (column != first) uniform = null;
                previous = column;
                var runs=runsAt(column.runs(), step);
                for(int i=runs.size()-1;i>=0;i--) {
                    var run=runs.get(i);
                    if (iceIsLost(runs, i, step)) continue;
                    if (iceShowsWater(runs, i, step)) run = new Run(run.bottom(), run.top(), runs.get(i - 1).state());
                    int bottom = Math.floorDiv(run.bottom() + bottomBias, step);
                    int top = -Math.floorDiv(sampleOffset - run.top(), step);
                    if (sampleOffset == 0 && step > 1 && water(run)) bottom = waterBottom(runs, i, step, bottom);
                    if (coverage.covers(bottom,top)) continue;
                    long value=dev.xantha.vss.compat.VoxyFluidSurface.body(materials.map(run.state(),column.biome()),run.state(),step);
                    long surface=dev.xantha.vss.compat.VoxyFluidSurface.top(value,run.state(),run.top(),step);
                    int cap=waterCap(runs,i);
                    if (water(run) && (value & SKY_MASK)!=0) {
                        // Only the first 14 blocks need distinct light levels. Keep
                        // the rest of a deep water column as one cached interval.
                        while (top>bottom && waterDepth(run, cap, top * step) < 15) {
                            int y=--top;
                            coverage.put(builder,y,y+1,underwaterSky(surface,waterDepth(run, cap, (y + 1) * step)));
                            surface=value;
                        }
                        value &= ~SKY_MASK;
                        surface &= ~SKY_MASK;
                    } else if (cap>run.top()) surface=underwaterSky(surface,cap-run.top());
                    if(surface==value)coverage.put(builder,bottom,top,value);
                    else if (bottom<top) {coverage.put(builder,top-1,top,surface);coverage.put(builder,bottom,top-1,value);}
                }
            }
            if (reuse && uniform != null) reuses++;
            page.append(builder);
        }
        if (reuses != 0) uniformColumnReuses.add(reuses);
        var result=page.build();columnBuilds.add(result.columns);columnPageBuilds.increment();

        synchronized(this) {
            var hit=reducedColumns.get(key);if(hit!=null)return hit.runs;
            Tile resident=tiles.get(tile.key());
            if(closed || lastMapper!=mapper || resident==null || resident.columns()!=key.columns)return result;
            long bytes=result.bytes()+384L;
            if(bytes<=columnLimit) {
                while(columnClock!=null && columnBytes+bytes>columnLimit)evictColumn();
                var lease=retainSection(bytes);
                if(lease!=null) {
                    var entry=new CachedColumn(key,result,lease);
                    if(columnClock==null) {entry.previous=entry;entry.next=entry;columnClock=entry;}
                    else {entry.next=columnClock;entry.previous=columnClock.previous;
                        columnClock.previous.next=entry;columnClock.previous=entry;}
                    reducedColumns.put(key,entry);columnBytes+=bytes;columnCachedCount+=result.columns;
                    tileColumns.computeIfAbsent(tile.columns(),ignored->new HashSet<>()).add(key);
                }
            }
        }
        return result;
        } finally {scratch.busy=false;}
    }
    @Override public synchronized void releaseMapper(VoxyPredictionBridge.Mapper mapper) {
        if (lastMapper != mapper) return;
        clearMapped(); lastMapper = null; mapperRetirements++;
    }
    private void evictColumn() {
        // Bound the scan even when concurrent readers keep refreshing every entry.
        int remaining=reducedColumns.size();
        while(remaining-->0) {
            var entry=columnClock;
            if(!entry.referenced) {columnEvictions++;removeColumn(entry.key);return;}
            entry.referenced=false;columnClock=entry.next;columnSecondChances++;
        }
        columnEvictions++;removeColumn(columnClock.key);
    }
    private dev.xantha.vss.compat.VoxySectionData awaitSection(SectionBuild build) {
        if(build.result.isDone())return build.result.join();
        long started=System.nanoTime();
        try {return build.result.join();}finally {sectionWaitNanos.add(System.nanoTime()-started);}
    }
    private void finishSectionBuild(long pos, SectionBuild build) {
        if (buildingSections.remove(pos, build)) cachedPositions.remove(pos);
        activeSectionBuilds--;
        notifyAll();
    }
    private List<Tile> intersect(long bx,long bz,int span) {
        var result = new ArrayList<Tile>();
        spatial.forEach((size,cells) -> {
            int minX=(int)Math.floorDiv(bx,size), minZ=(int)Math.floorDiv(bz,size);
            int maxX=(int)Math.floorDiv(bx+span-1,size), maxZ=(int)Math.floorDiv(bz+span-1,size);
            if((long)(maxX-minX+1)*(maxZ-minZ+1)>cells.size()) {
                for(Tile t:cells.values()) if(t.baseX()<bx+span && t.baseZ()<bz+span && t.baseX()+(long)size>bx && t.baseZ()+(long)size>bz) result.add(t);
            } else for(int z=minZ;z<=maxZ;z++) for(int x=minX;x<=maxX;x++) {
                Tile t=cells.get(pack(x,z)); if(t!=null)result.add(t);
            }
        });
        result.sort(Comparator.comparingInt(Tile::step).thenComparingInt(t -> t.key().lod()));
        return result;
    }

    @Override public synchronized boolean hasPublishedSections() { return !tiles.isEmpty(); }

    @Override public synchronized boolean mayHavePrediction(long pos, VoxyPredictionBridge.Mapper mapper) {
        if (closed) return false;
        int span = 32 << VoxyPredictionBridge.level(pos);
        long bx = (long)VoxyPredictionBridge.x(pos)*span, by = (long)VoxyPredictionBridge.y(pos)*span,
                bz = (long)VoxyPredictionBridge.z(pos)*span;
        int reach = mapper.hasSkyLight() ? 0 : PredictionVoxyLighting.REACH;
        if(horizon!=null && !horizon.intersects(bx-reach,bz-reach,span+2*reach))return false;
        for (Tile tile : intersect(bx-reach,bz-reach,span+2*reach)) {
            Extent e = extents.get(tile.key());
            if (by < (long)e.max()+reach && by+span > (long)e.min()-reach) return true;
            if (reach != 0 && by < (long)e.lightMax()+reach && by+span > (long)e.lightMin()-reach) return true;
        }
        return false;
    }

    public long[] section(long pos, VoxyPredictionBridge.Mapper mapper) {
        var data = mappedSection(pos, mapper); return data == null ? null : data.array();
    }

    @Override public dev.xantha.vss.compat.VoxySectionData mappedSection(long pos, VoxyPredictionBridge.Mapper mapper) {
        return mappedSection(pos,mapper,true);
    }
    @Override public dev.xantha.vss.compat.VoxySectionData mappedSection(long pos, VoxyPredictionBridge.Mapper mapper, boolean promote) {
        return mappedSection(pos,mapper,promote,null);
    }
    @Override public boolean copySection(long pos,VoxyPredictionBridge.Mapper mapper,boolean promote,
            java.util.function.Supplier<long[]> target) {
        return mappedSection(pos,mapper,promote,target)!=null;
    }
    private dev.xantha.vss.compat.VoxySectionData mappedSection(long pos,VoxyPredictionBridge.Mapper mapper,boolean promote,
            java.util.function.Supplier<long[]> target) {
        List<Tile> snapshot = null;
        dev.xantha.vss.compat.VoxySectionData available = null;
        SectionBuild build = null;
        MappedSection base = null;
        boolean illuminate = false;
        synchronized (this) {
            while (true) {
                if (closed || !mapper.isOpen()) return null;
                if (lastMapper != mapper) { if(lastMapper!=null)mapperRetirements++;clearMapped(); lastMapper = mapper; }
                var cached = mapped.get(pos);
                if (cached != null) {
                    if (promote) touchMapped(pos, cached);
                    cacheHits.increment();
                    available = cached.data();
                    break;
                }
                build = buildingSections.get(pos);
                if (build != null) {
                    build.promote |= promote;
                    cacheHits.increment();
                    coalesced.increment();
                    break;
                }
                int span = 32 << VoxyPredictionBridge.level(pos);
                long bx=(long)VoxyPredictionBridge.x(pos)*span, by=(long)VoxyPredictionBridge.y(pos)*span,
                        bz=(long)VoxyPredictionBridge.z(pos)*span;
                int reach = mapper.hasSkyLight() ? 0 : PredictionVoxyLighting.REACH;
                // Capture neighboring light sources with the geometry; the build never reads live world data.
                var candidates = intersect(bx-reach,bz-reach,span+2*reach);
                if (candidates.isEmpty() || reach != 0 && intersect(bx,bz,span).isEmpty()) return null;
                boolean occupied = false;
                illuminate = false;
                for (Tile tile : candidates) {
                    Extent e = extents.get(tile.key());
                    if (by < (long)e.max()+reach && by + span > (long)e.min()-reach) occupied = true;
                    if (reach != 0 && by < (long)e.lightMax()+reach && by+span > (long)e.lightMin()-reach)
                        illuminate = true;
                }
                if (!occupied) {
                    emptyReads.increment();
                    available = mapper.hasSkyLight() ? EMPTY : DARK_EMPTY;
                    break;
                }
                // Retired owners still hold scratch space until they finish. Waiting releases the
                // source monitor so those owners and cached or coalesced reads can make progress.
                if (activeSectionBuilds >= MAX_SECTION_BUILDS) {
                    try { wait(); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    continue;
                }
                snapshot = candidates;
                var inputs = reach == 0 ? PredictionSectionInputs.capture(candidates, mapVersions,
                        mapRevision, bx, bz, span / 32) : null;
                base = takeBase(pos);
                build = new SectionBuild(inputs);
                buildingSections.put(pos, build);
                cachedPositions.add(pos);
                activeSectionBuilds++;
                break;
            }
        }
        if (snapshot == null) {
            var result = available != null ? available : awaitSection(build);
            long[] destination = target == null ? null : target.get();
            if (destination != null) result.copyTo(destination);
            return projectSection(pos,mapper,result,destination);
        }
        long started=System.nanoTime();
        try {
            sectionBuilds.increment();
            long[] scratch = target==null ? SECTION_BUFFERS.poll() : target.get();
            if (scratch == null) scratch = new long[32768];
            dev.xantha.vss.compat.VoxySectionData result;
            try {
                result = dev.xantha.vss.compat.VoxySectionData.compactCopy(buildSection(pos,mapper,snapshot,scratch,illuminate,base,build.inputs));
                if(target!=null)directWrites.increment();
            } finally { if(target==null)SECTION_BUFFERS.offer(scratch); }
            synchronized (this) {
                if (buildingSections.get(pos) == build) cacheMapped(pos, build, result);
                build.result.complete(result);
                finishSectionBuild(pos, build);
            }
            return projectSection(pos,mapper,result,target == null ? null : scratch);
        } catch (Throwable failure) {
            synchronized (this) {
                if (build.result.completeExceptionally(failure)) finishSectionBuild(pos, build);
            }
            throw failure;
        } finally {sectionBuildNanos.add(System.nanoTime()-started);}
    }
    private long[] buildSection(long pos, VoxyPredictionBridge.Mapper mapper, List<Tile> snapshot, long[] result,
                                boolean illuminate, MappedSection base, PredictionSectionInputs inputs) {
        int lod = VoxyPredictionBridge.level(pos), step = 1 << lod, span = 32 << lod;
        int bx = VoxyPredictionBridge.x(pos) * span, by = VoxyPredictionBridge.y(pos) * span, bz = VoxyPredictionBridge.z(pos) * span;
        if (!illuminate) {
            var dirty = base == null ? null : base.inputs.changes(inputs);
            if (dirty == null) {
                buildVolume(bx,by,bz,step,32,mapper,snapshot,result,null);
            } else {
                base.data().copyTo(result);
                buildVolume(bx,by,bz,step,32,mapper,snapshot,result,null,-1,dirty);
                patchBuilds.increment();
                patchColumns.add(dirty.columns());
            }
            return result;
        }
        // One bounded halo avoids dark seams when a lamp is just across a section/tile border.
        int halo = (PredictionVoxyLighting.REACH + step - 1) / step, width = 32 + 2*halo;
        long[] volume = new long[width*width*width];
        var lighting = new PredictionVoxyLighting(width,step);
        buildVolume(bx-halo*step,by-halo*step,bz-halo*step,step,width,mapper,snapshot,volume,lighting);
        lighting.propagate(volume); lightingBuilds.increment();
        for(int y=0;y<32;y++) for(int z=0;z<32;z++)
            System.arraycopy(volume,((y+halo)*width+z+halo)*width+halo,result,(y*32+z)*32,32);
        return result;
    }
    @Override public long[] face(long pos,VoxyPredictionBridge.Mapper mapper,int face) {
        long[] target=new long[1024];return copyFace(pos,mapper,face,target)?target:null;
    }
    @Override public boolean copyFace(long pos,VoxyPredictionBridge.Mapper mapper,int face,long[] target) {
        var view=readFace(pos,mapper,face);if(view==null)return false;
        view.copyTo(target);
        var mask = horizon;
        if (mask != null && mapper.hasSkyLight() && mask.clips(pos)) {
            int step=1<<VoxyPredictionBridge.level(pos), span=32*step, plane=(face&1)*31;
            int x=(face>>1)==0 ? plane : 0, z=(face>>1)==2 ? plane : 0;
            clipHorizon(mask,VoxyPredictionBridge.x(pos)*span,VoxyPredictionBridge.z(pos)*span,step,
                    x,(face>>1)==0 ? x+1 : 32,z,(face>>1)==2 ? z+1 : 32,(face>>1)==1 ? 1 : 32,target,null,SKY_MASK);
            horizonFaceCopies.increment();
        }
        return true;
    }
    // The copySection path consumes the destination, not the returned (raw) presence marker.
    private dev.xantha.vss.compat.VoxySectionData projectSection(long pos,VoxyPredictionBridge.Mapper mapper,
            dev.xantha.vss.compat.VoxySectionData raw,long[] destination) {
        var mask=horizon;
        if (mask==null || !mapper.hasSkyLight() || !mask.clips(pos)) return raw;
        int step=1<<VoxyPredictionBridge.level(pos), span=32*step;
        int bx=VoxyPredictionBridge.x(pos)*span,bz=VoxyPredictionBridge.z(pos)*span;
        if (raw==EMPTY || !mask.intersects(bx,bz,span)) {
            if (destination!=null) Arrays.fill(destination,SKY_MASK);
            return EMPTY;
        }
        long[] output=destination;
        if (output==null) {
            synchronized(this) {
                var slot=mapped.get(pos);
                if (slot!=null && slot.data()==raw && mask.equals(slot.projectionMask)) {
                    var previous=slot.projection.get();
                    if (previous!=null) return previous;
                }
            }
            output=new long[32768]; raw.copyTo(output);
        }
        clipHorizon(mask,VoxyPredictionBridge.x(pos)*span,VoxyPredictionBridge.z(pos)*span,step,
                0,32,0,32,32,output,null,SKY_MASK);
        horizonSectionCopies.increment();
        if (destination!=null) return raw;
        var projected=dev.xantha.vss.compat.VoxySectionData.compact(output);
        synchronized(this) {
            var slot=mapped.get(pos);
            if (slot!=null && slot.data()==raw && mask.equals(horizon)) {
                slot.projection=new java.lang.ref.WeakReference<>(projected);
                slot.projectionMask=mask;
            }
        }
        return projected;
    }
    private record FaceView(dev.xantha.vss.compat.VoxySectionData data,int face) {
        void copyTo(long[] target) {if(face<0)data.copyTo(target);else data.copyFace(face,target);}
        Object identity() {return face<0?data.contentIdentity():data.faceIdentity(face);}
    }
    private record NotificationIdentity(Object center,Object x0,Object x1,Object y0,Object y1,Object z0,Object z1) { }
    private static final FaceView NOT_CACHED=new FaceView(null,-1);
    @Override public Object notificationIdentity(long pos,VoxyPredictionBridge.Mapper mapper) {
        FaceView[] inputs=new FaceView[7];
        synchronized(this) {
            if(closed || lastMapper!=mapper || !mapper.isOpen())return null;
            inputs[0]=cachedNotificationView(pos,mapper,-1);
            if(inputs[0]==NOT_CACHED)return null;
            int lod=VoxyPredictionBridge.level(pos),sx=VoxyPredictionBridge.x(pos),sy=VoxyPredictionBridge.y(pos),sz=VoxyPredictionBridge.z(pos);
            for(int direction=0;direction<6;direction++) {
                long neighbor=VoxyPredictionBridge.position(lod,sx+(direction==0?-1:direction==1?1:0),
                        sy+(direction==2?-1:direction==3?1:0),sz+(direction==4?-1:direction==5?1:0));
                inputs[direction+1]=cachedNotificationView(neighbor,mapper,direction^1);
                if(inputs[direction+1]==NOT_CACHED)return null;
            }
        }
        // Hash only immutable, already prepared inputs, outside the source monitor.
        // The bridge validates this section's change token; distant publications
        // must not discard evidence or make this read construct another volume.
        Object[] identities=new Object[7];
        for(int i=0;i<inputs.length;i++)identities[i]=inputs[i]==null?null:inputs[i].identity();
        return new NotificationIdentity(identities[0],identities[1],identities[2],identities[3],identities[4],identities[5],identities[6]);
    }
    /** Cache-only probe. Never waits for a build, maps materials or promotes a section. */
    private FaceView cachedNotificationView(long pos,VoxyPredictionBridge.Mapper mapper,int face) {
        // Never use raw content as proof that a projected center or neighbor is unchanged.
        if (horizon!=null && mapper.hasSkyLight() && horizon.clips(pos)) return NOT_CACHED;
        var section=mapped.get(pos);
        if (section != null) return new FaceView(section.data(), face);
        if (buildingSections.containsKey(pos)) return NOT_CACHED;
        if(face>=0 && mapper.hasSkyLight()) {
            var plane=mappedFaces.get(new FaceKey(pos,face));
            if(plane!=null) {
                if(!plane.result.isDone() || plane.result.isCompletedExceptionally())return NOT_CACHED;
                return new FaceView(plane.result.getNow(null),-1);
            }
        }
        // Empty reads intentionally have no volume-cache entry. Their extents
        // can prove absence cheaply, including the block-light halo in dark worlds.
        int span=32<<VoxyPredictionBridge.level(pos),reach=mapper.hasSkyLight()?0:PredictionVoxyLighting.REACH;
        long bx=(long)VoxyPredictionBridge.x(pos)*span,by=(long)VoxyPredictionBridge.y(pos)*span,
                bz=(long)VoxyPredictionBridge.z(pos)*span;
        var peers=intersect(bx-reach,bz-reach,span+2*reach);
        if(peers.isEmpty() || reach!=0 && intersect(bx,bz,span).isEmpty())return null;
        long minY=by-reach,maxY=by+span+reach;
        if(reach==0 && face>=0 && face>>1==1) {minY=by+(long)(face&1)*31*(span/32);maxY=minY+span/32;}
        for(var tile:peers) {
            var extent=extents.get(tile.key());
            if(minY<extent.max() && maxY>extent.min())return NOT_CACHED;
        }
        return new FaceView(mapper.hasSkyLight()?EMPTY:DARK_EMPTY,face);
    }
    private FaceView readFace(long pos,VoxyPredictionBridge.Mapper mapper,int face) {
        if(face<0 || face>=6)throw new IllegalArgumentException("face");
        // Block-light propagation needs its complete halo; retain the proven volume path there.
        if(!mapper.hasSkyLight()) {
            var data=mappedSection(pos,mapper,false);return data==null?null:new FaceView(data,face);
        }
        List<Tile> snapshot=null;MappedSection cached;FaceBuild faceBuild=null;boolean owner=false;
        SectionBuild pendingSection = null;
        var key=new FaceKey(pos,face);
        synchronized(this) {
            if(closed || !mapper.isOpen())return null;
            if(lastMapper!=mapper) {if(lastMapper!=null)mapperRetirements++;clearMapped();lastMapper=mapper;}
            cached=mapped.get(pos);
            if(cached!=null)touchMapped(pos,cached);
            else if ((pendingSection = buildingSections.get(pos)) != null) pendingSection.promote = true;
            else {
                faceBuild=mappedFaces.get(key);
                if(faceBuild!=null)faceCacheHits++;
                else {
                int span=32<<VoxyPredictionBridge.level(pos);
                snapshot=intersect((long)VoxyPredictionBridge.x(pos)*span,(long)VoxyPredictionBridge.z(pos)*span,span);
                if(snapshot.isEmpty())return null;
                long minY=(long)VoxyPredictionBridge.y(pos)*span,maxY=minY+span;
                if(face>>1==1) {minY+=(long)(face&1)*31*(span/32);maxY=minY+span/32;}
                boolean occupied=false;
                for(Tile tile:snapshot) {var extent=extents.get(tile.key());
                    if(minY<extent.max() && maxY>extent.min()) {occupied=true;break;} }
                if(!occupied) {emptyReads.increment();return new FaceView(EMPTY,face);}
                while(mappedFaces.size()>=MAX_FACES)evictFace();
                faceBuild=new FaceBuild();mappedFaces.put(key,faceBuild);cachedPositions.add(pos);owner=true;
                }
            }
        }
        if (cached != null || pendingSection != null) {
            var data = cached != null ? cached.data() : awaitSection(pendingSection);
            cacheHits.increment();
            return new FaceView(data, face);
        }
        if(!owner) return new FaceView(faceBuild.result.join(),-1);
        long[] result=FACE_BUFFERS.poll();if(result==null)result=new long[1024];
        int lod=VoxyPredictionBridge.level(pos),span=32<<lod;
        long started=System.nanoTime();
        try {
        buildVolume(VoxyPredictionBridge.x(pos)*span,VoxyPredictionBridge.y(pos)*span,VoxyPredictionBridge.z(pos)*span,
                1<<lod,32,mapper,snapshot,result,null,face);
        faceBuilds.increment();
        var compact=dev.xantha.vss.compat.VoxySectionData.compactFaceCopy(result);
        long bytes=compact.bytes()+256;
        synchronized(this) {
            if(mappedFaces.get(key)==faceBuild) {
                while(!mappedFaces.isEmpty() && faceBytes+bytes>faceLimit)evictFace();
                if(mappedFaces.get(key)==faceBuild && bytes<=faceLimit)
                    faceBuild.retention=retainSection(bytes);
                if(faceBuild.retention==null)removeFace(key);
                else {faceBuild.bytes=bytes;faceBytes+=bytes;}
            }
        }
        faceBuild.result.complete(compact);return new FaceView(compact,-1);
        } catch(Throwable failure) {
            synchronized(this) {if(mappedFaces.get(key)==faceBuild)removeFace(key);}
            faceBuild.result.completeExceptionally(failure);throw failure;
        } finally {FACE_BUFFERS.offer(result);faceBuildNanos.add(System.nanoTime()-started);}
    }
    private static void selectOwners(List<Tile> tiles,int bx,int bz,int step,int width,int x0,int x1,int z0,int z1,Tile[] result) {
        int stride=x1-x0;
        // Scratch is cleared in buildVolume's finally, including on mapper failure.
        int remaining=stride*(z1-z0);
        for(Tile tile:tiles) {
            // Match the original center-point ownership, including negative coordinates and odd steps.
            int minX=Math.max(x0,-Math.floorDiv(bx+step/2-tile.baseX(),step));
            int minZ=Math.max(z0,-Math.floorDiv(bz+step/2-tile.baseZ(),step));
            int maxX=Math.min(x1,-Math.floorDiv(bx+step/2-tile.baseX()-tile.span(),step));
            int maxZ=Math.min(z1,-Math.floorDiv(bz+step/2-tile.baseZ()-tile.span(),step));
            for(int z=minZ;z<maxZ;z++)for(int x=minX;x<maxX;x++)
                if(result[(z-z0)*stride+x-x0]==null) {
                    result[(z-z0)*stride+x-x0]=tile;
                    if(--remaining==0)return;
                }
        }
    }
    private static void clipHorizon(PredictionVoxyHorizon window, int bx, int bz, int step,
                                    int x0, int x1, int z0, int z1, int layers,
                                    long[] result, PredictionVoxyLighting lighting, long air) {
        // All layouts pack the selected X/Z cells in scan order within each Y layer.
        // X and Z faces have a singleton horizontal axis; Y faces have just one layer.
        int stride = (x1 - x0) * (z1 - z0);
        int start = 0, cell = 0;
        for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++, cell++) {
            if (!window.intersects((double)bx + x * step, (double)bz + z * step, step)) continue;
            if (start < cell) clearSpan(result, lighting, air, start, cell, stride, layers);
            start = cell + 1;
        }
        if (start < stride) clearSpan(result, lighting, air, start, stride, stride, layers);
    }

    private static void clearSpan(long[] result, PredictionVoxyLighting lighting, long air,
                                  int from, int to, int stride, int layers) {
        for (int y = 0; y < layers; y++, from += stride, to += stride) {
            Arrays.fill(result, from, to, air);
            if (lighting != null) Arrays.fill(lighting.opacity, from, to, (byte)0);
        }
    }

    private void buildVolume(int bx, int by, int bz, int step, int width, VoxyPredictionBridge.Mapper mapper,
                             List<Tile> snapshot, long[] result, PredictionVoxyLighting lighting) {
        buildVolume(bx,by,bz,step,width,mapper,snapshot,result,lighting,-1);
    }
    private synchronized long[] projected(Tile tile, PredictionFeatureProjection.Key key,
                                          VoxyPredictionBridge.Mapper mapper) {
        // A worker can finish an old snapshot after its replacement has already been published.
        if (closed || lastMapper != mapper || tiles.get(tile.key()) != tile) return null;
        return projections.get(key);
    }

    private synchronized void cacheProjection(Tile tile, PredictionFeatureProjection.Key key,
                                              VoxyPredictionBridge.Mapper mapper, long[] cells) {
        if (closed || lastMapper != mapper || tiles.get(tile.key()) != tile) return;
        long limit = Math.min(PredictionFeatureProjection.MAX_BYTES, sectionLimit / 8);
        projections.put(key, cells, Math.min(limit, sectionLimit - mappedBytes), this);
    }

    private static void paintProjection(long[] cells, Tile tile, int contribution, int bx, int by, int bz,
                                        int step, int x0, int x1, int z0, int z1, Tile[] owners,
                                        Tile[] featureOwners, Tile[] templateOwners,
                                        PredictionVoxyMaterials materials, long[] result) {
        var boxes = tile.boxes();
        for (long entry : cells) {
            int index = (int) entry, x = index & 31, z = (index >> 5) & 31;
            if (x < x0 || x >= x1 || z < z0 || z >= z1) continue;
            int f = (int) (entry >>> 32);
            boolean city = f < tile.cityFeatures();
            if ((contribution & (city ? 1 : 2)) == 0) continue;
            int column = (z - z0) * (x1 - x0) + x - x0;
            if (city ? owners[column] != tile : tile.template(f) ? templateOwners[column] != tile
                    : !vegetationVisible(tile, featureOwners[column], bx + x * step + step / 2,
                            bz + z * step + step / 2)) continue;
            // Biome comes from the original box anchor, not the projected cell centre.
            int tx = Math.max(0, Math.min(tile.axis() - 1, Math.floorDiv(boxes.coordinate(f, 0), tile.step())));
            int tz = Math.max(0, Math.min(tile.axis() - 1, Math.floorDiv(boxes.coordinate(f, 2), tile.step())));
            BlockState state = boxes.state(f);
            if (!city && PredictionPlantSupport.needsCheck(state,tile.template(f))
                    && PredictionPlantSupport.rejects(owners[column],tile,bx+x*step+step/2,bz+z*step+step/2,
                            state,boxes.coordinate(f,1),tile.template(f),step)) continue;
            long value = materials.map(state, tile.columns()[tz * tile.axis() + tx].biome());
            long cell = dev.xantha.vss.compat.VoxyFluidSurface.body(value, state, step);
            int top = boxes.coordinate(f, 4);
            if ((index >> 10) == Math.floorDiv(top - 1 - by, step))
                cell = dev.xantha.vss.compat.VoxyFluidSurface.top(cell, state, top, step);
            // Every discarded write had full sky. Preserve only the previous terrain/water shadow.
            result[index] = (cell & ~SKY_MASK) | (result[index] & SKY_MASK);
        }
    }


    // Keep feature-specific branches and their warm-up out of the hot terrain loop.
    private void overlayFeatures(int bx, int by, int bz, int step, int width, int face,
                                 int x0, int x1, int y0, int y1, int z0, int z1, boolean complete,
                                 VoxyPredictionBridge.Mapper mapper, List<Tile> snapshot, long[] result,
                                 PredictionVoxyLighting lighting, VolumeScratch scratch, Tile[] featureOwners) {
        int area = (x1 - x0) * (z1 - z0);
        Tile[] owners = scratch.owners, templateOwners = scratch.templateOwners;
        var cachedMapper = scratch.materials;
        // Establish contribution before querying/decompressing a forest inherited by
        // a parent that no longer owns any of this section's sample columns.
        var contributors=scratch.featureContributors;
        for(int i=0;i<area;i++) {
            var terrain=owners[i];var plants=featureOwners[i];
            if(terrain!=null && terrain.cityFeatures()>0)contributors.merge(terrain,1,(a,b)->a|b);
            if(plants!=null && plants.features().size()>plants.cityFeatures()+plants.templateFeatures())contributors.merge(plants,2,(a,b)->a|b);
            // A refined road owns the ground even while its own decorations
            // are pending. Block inherited templates in both projection paths.
            if (terrain != null && terrain.cityFeatures() > 0 && templateOwners[i] != null
                    && terrain.cityGroundAt(bx + (x0 + i % (x1-x0))*step + step/2,
                                            bz + (z0 + i / (x1-x0))*step + step/2))
                templateOwners[i] = null;
            Tile templates=templateOwners[i];
            if(templates!=null && templates.hasVegetation())contributors.merge(templates,2,(a,b)->a|b);
        }
        for(Tile tile:snapshot)if(!tile.surfaceComplete() && tile.features().size()>tile.cityFeatures()+tile.templateFeatures()) {
            int minX=Math.max(x0,-Math.floorDiv(bx+step/2-tile.baseX(),step));
            int minZ=Math.max(z0,-Math.floorDiv(bz+step/2-tile.baseZ(),step));
            int maxX=Math.min(x1,-Math.floorDiv(bx+step/2-tile.baseX()-tile.span(),step));
            int maxZ=Math.min(z1,-Math.floorDiv(bz+step/2-tile.baseZ()-tile.span(),step));
            boolean contributes=false;
            for(int z=minZ;z<maxZ && !contributes;z++)for(int x=minX;x<maxX;x++)
                if(vegetationVisible(tile,featureOwners[(z-z0)*(x1-x0)+x-x0],bx+x*step+step/2,bz+z*step+step/2)) {contributes=true;break;}
            if(contributes)contributors.merge(tile,2,(a,b)->a|b);
        }
        boolean project = face < 0 && width == 32 && lighting == null && mapper.hasSkyLight()
                && (step == 4 || step == 8 || step == 16) && mapper.fullSkyFeatures();
        // Features retain their horizontal footprint; a one-block trunk must not fill a whole coarse sampling cell.
        // Finer partial blocks override overlapping coarse blocks, never their unknown air.
        for (int tileIndex=snapshot.size()-1;tileIndex>=0;tileIndex--) {
            Tile tile=snapshot.get(tileIndex);
            int contribution=contributors.getOrDefault(tile,0);
            if(contribution==0) {if(!tile.features().isEmpty())skippedFeatureTiles.increment();continue;}
            PredictionFeatureProjection.Key key = project && tile.features().size() >= PredictionFeatureProjection.MIN_BOXES
                    ? new PredictionFeatureProjection.Key(tile.key(), bx, by, bz, step) : null;
            long[] cells = key == null ? null : projected(tile, key, mapper);
            if (cells == null) {
                featureQueries.increment();
                tile.featureIndex().intersect(
                    bx+x0*step-tile.baseX(),by+y0*step,bz+z0*step-tile.baseZ(),
                    bx+x1*step-tile.baseX(),by+y1*step,bz+z1*step-tile.baseZ(),scratch.hits);
                if (key != null && scratch.hits.size() >= PredictionFeatureProjection.MIN_BOXES) {
                    if (scratch.projector == null) scratch.projector = new PredictionFeatureProjection.Builder();
                    cells = scratch.projector.project(tile, scratch.hits, bx, by, bz, step, x0, x1, z0, z1);
                    if (cells != null) {
                        projectionBuilds.increment();
                        // A patch may consume a full projection, never publish its clipped subset.
                        if (complete) cacheProjection(tile, key, mapper, cells);
                    }
                }
            }
            if (cells != null) {
                paintProjection(cells, tile, contribution, bx, by, bz, step, x0, x1, z0, z1,
                        owners, featureOwners, templateOwners, cachedMapper, result);
                continue;
            }
            for(int selected=0;selected<scratch.hits.size();selected++) {
            int featureIndex=scratch.hits.getInt(selected);
            if((contribution & (featureIndex<tile.cityFeatures()?1:2))==0)continue;
            var features=tile.boxes();
            int fx=features.coordinate(featureIndex,0),fy=features.coordinate(featureIndex,1),fz=features.coordinate(featureIndex,2);
            int ex=features.coordinate(featureIndex,3),ey=features.coordinate(featureIndex,4),ez=features.coordinate(featureIndex,5);
            BlockState state=features.state(featureIndex);
            boolean city=featureIndex<tile.cityFeatures();
            boolean template=tile.template(featureIndex);
            if (step > 1 && (template ? PredictionVegetationTraits.groundCover(state)
                    : PredictionVegetationTraits.omitGroundCover(state,fy,step))) continue;
            boolean checkSoil = !city && PredictionPlantSupport.needsCheck(state,template);
            Tile[] selectedOwners = city ? owners : template ? templateOwners : featureOwners;
            int minX=Math.max(x0,Math.floorDiv(tile.baseX()+fx-bx,step));
            int minZ=Math.max(z0,Math.floorDiv(tile.baseZ()+fz-bz,step));
            int maxX=Math.min(x1,-Math.floorDiv(bx-tile.baseX()-ex,step));
            int maxZ=Math.min(z1,-Math.floorDiv(bz-tile.baseZ()-ez,step));
            int minY=Math.max(y0,Math.floorDiv(fy-by,step)), maxY=Math.min(y1,-Math.floorDiv(by-ey,step));
            if(minX>=maxX || minZ>=maxZ || minY>=maxY) continue;
            int tx=Math.max(0,Math.min(tile.axis()-1,Math.floorDiv(fx,tile.step())));
            int tz=Math.max(0,Math.min(tile.axis()-1,Math.floorDiv(fz,tile.step())));
            long value=dev.xantha.vss.compat.VoxyFluidSurface.body(cachedMapper.map(state,tile.columns()[tz*tile.axis()+tx].biome()),state,step);
            int surfaceY=Math.floorDiv(ey-1-by,step);
            long surface=dev.xantha.vss.compat.VoxyFluidSurface.top(value,state,ey,step);
            byte opacity = lighting == null ? 0 : lighting.opacity(state);
            for(int z=minZ;z<maxZ;z++) for(int x=minX;x<maxX;x++) {
                int columnIndex=(z-z0)*(x1-x0)+x-x0;
                Tile selectedOwner=selectedOwners[columnIndex];
                if(city || template ? selectedOwner!=tile : !vegetationVisible(tile,selectedOwner,
                        bx+x*step+step/2,bz+z*step+step/2))continue;
                if (checkSoil && PredictionPlantSupport.rejects(owners[columnIndex],tile,
                        bx+x*step+step/2,bz+z*step+step/2,state,fy,template,step)) continue;
                for(int y=minY;y<maxY;y++) {
                    int index=outputIndex(width,face,x,y,z);
                    long cell=y==surfaceY ? surface : value;
                    // Placement replaces the material, not the water column's light.
                    if(lighting==null && (result[index]&SKY_MASK)<(cell&SKY_MASK))
                        cell=(cell&~SKY_MASK)|(result[index]&SKY_MASK);
                    result[index]=cell;
                    if(lighting!=null) lighting.opacity[index]=opacity;
                }
            }
        }
        }
    }

    private static int outputIndex(int width,int face,int x,int y,int z) {
        if(face<0)return (y*width+z)*width+x;
        return switch(face>>1) {case 0 -> y*32+z;case 1 -> z*32+x;default -> y*32+x;};
    }
    private void buildVolume(int bx, int by, int bz, int step, int width, VoxyPredictionBridge.Mapper mapper,
                             List<Tile> snapshot, long[] result, PredictionVoxyLighting lighting,int face) {
        buildVolume(bx,by,bz,step,width,mapper,snapshot,result,lighting,face,null);
    }
    private void buildVolume(int bx, int by, int bz, int step, int width, VoxyPredictionBridge.Mapper mapper,
                             List<Tile> snapshot, long[] result, PredictionVoxyLighting lighting, int face,
                             PredictionSectionInputs.Rect dirty) {
        boolean sky = mapper.hasSkyLight();
        long air = sky ? SKY_MASK : 0;
        if (dirty == null) Arrays.fill(result, air);
        // Sky data is cached before clipping. Never mutate a cached array or a
        // coalesced future: each reader projects its own destination below.
        var window=sky ? null : horizon;
        var scratch=VOLUME_SCRATCH.get();if(scratch.busy)scratch=new VolumeScratch();scratch.busy=true;
        try {
        var cachedMapper = scratch.materials;cachedMapper.reset(mapper);
        boolean hasFeatures=false, hasVegetation=false;
        for (Tile tile : snapshot) {
            hasFeatures |= !tile.features().isEmpty();
            if (tile.hasVegetation()) { hasVegetation=true; break; }
        }
        int plane=(face&1)*31;
        int x0=face>=0 && face>>1==0 ? plane : 0,x1=face>=0 && face>>1==0 ? plane+1 : width;
        int z0=face>=0 && face>>1==2 ? plane : 0,z1=face>=0 && face>>1==2 ? plane+1 : width;
        int y0=face>=0 && face>>1==1 ? plane : 0,y1=face>=0 && face>>1==1 ? plane+1 : width;
        if (dirty != null) {
            // Rebuild entire vertical columns, including newly exposed air and inherited features.
            x0 = dirty.minX(); x1 = dirty.maxX(); z0 = dirty.minZ(); z1 = dirty.maxZ();
            for (int y=0; y<32; y++) for (int z=z0; z<z1; z++) {
                int row = (y*32 + z)*32;
                Arrays.fill(result, row+x0, row+x1, air);
            }
        }
        int area=(x1-x0)*(z1-z0);
        int baseY=Math.floorDiv(by,step);
        int layerStride=face<0 ? width*width : 32; // Y faces have only one layer.
        if(scratch.owners.length<area) {scratch.owners=new Tile[area];scratch.featureOwners=new Tile[area];scratch.templateOwners=new Tile[area];}
        Tile[] owners=scratch.owners,featureOwners=scratch.featureOwners,templateOwners=scratch.templateOwners;
        scratch.ownerArea=area;
        selectOwners(snapshot,bx,bz,step,width,x0,x1,z0,z1,owners);
        if (hasVegetation) {
            // A complete tile with no boxes still owns known air over inherited vegetation.
            for (Tile tile : snapshot) {
                if(tile.surfaceComplete())scratch.featureTiles.add(tile);
                if((tile.surfaceComplete() || tile.approximateDecorations()) && tile.templateFits(step))scratch.templateTiles.add(tile);
            }
            scratch.vegetationArea=area;
            if (scratch.featureTiles.size()==snapshot.size()) featureOwners=owners;
            else selectOwners(scratch.featureTiles,bx,bz,step,width,x0,x1,z0,z1,featureOwners);
            // Templates have their own priority, even when every tile qualifies.
            if(scratch.templateTiles.size()>1) scratch.templateTiles.sort(TEMPLATE_ORDER);
            selectOwners(scratch.templateTiles,bx,bz,step,width,x0,x1,z0,z1,templateOwners);
        }
        for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
            Tile tile=owners[(z-z0)*(x1-x0)+x-x0];
            if(tile!=null) {
                // Reduce the complete voxel footprint so narrow peaks survive native coarse LODs.
                int firstX=Math.max(0,Math.floorDiv(bx+x*step-tile.baseX(),tile.step()));
                int firstZ=Math.max(0,Math.floorDiv(bz+z*step-tile.baseZ(),tile.step()));
                int lastX=Math.min(tile.axis()-1,Math.floorDiv(bx+(x+1)*step-1-tile.baseX(),tile.step()));
                int lastZ=Math.min(tile.axis()-1,Math.floorDiv(bz+(z+1)*step-1-tile.baseZ(),tile.step()));
                if(lighting==null && sky && (firstX!=lastX || firstZ!=lastZ)) {
                    int minX=firstX,minZ=firstZ,maxX=lastX,maxZ=lastZ,index=0;
                    int ratio=step/tile.step();
                    boolean aligned=ratio>0 && step%tile.step()==0
                            && Math.floorMod(bx-tile.baseX(),step)==0 && Math.floorMod(bz-tile.baseZ(),step)==0;
                    if(aligned) {
                        int pageStep=ratio*8;
                        minX=firstX/pageStep*pageStep;minZ=firstZ/pageStep*pageStep;
                        maxX=Math.min(tile.axis()-1,minX+pageStep-1);maxZ=Math.min(tile.axis()-1,minZ+pageStep-1);
                        index=(firstZ-minZ)/ratio*((maxX-minX)/ratio+1)+(firstX-minX)/ratio;
                    }
                    var runs=reducedColumn(tile,step,minX,minZ,maxX,maxZ,mapper,cachedMapper,aligned,scratch.columnPages);
                    runs.write(index,result,x,z,baseY,width,face);
                    // Consume consecutive output cells from this page. Stop at an owner
                    // change (a finer tile) or a partial final cell, which needs its own footprint.
                    if(aligned) {
                        int next=Math.min(x1,x+1+(maxX-lastX)/ratio);
                        int start=x;
                        while(x+1<next && owners[(z-z0)*(x1-x0)+x+1-x0]==tile) {
                            x++;
                            runs.write(++index,result,x,z,baseY,width,face);
                        }
                        if(x!=start)columnHits.add(x-start);
                    }
                } else {
                int sampleOffset = terrainSampleOffset(tile, step);
                int bottomBias = sampleOffset == 0 ? 0 : step - 1 - sampleOffset;
                // X is contiguous in volumes and Y/Z faces (X faces have only one X).
                // Only batch single-column footprints; owner changes and partial cells stop the span.
                int endX=x+1;
                if(firstX==lastX && firstZ==lastZ && endX<x1) {
                    int ownerRow=(z-z0)*(x1-x0)-x0;
                    int row=firstZ*tile.axis();
                    Column column=tile.columns()[row+firstX];
                    while(endX<x1 && owners[ownerRow+endX]==tile) {
                        int left=bx+endX*step-tile.baseX();
                        int next=Math.floorDiv(left,tile.step());
                        if(next<0 || next>=tile.axis() || tile.columns()[row+next]!=column
                                || left+step-1 >= (next+1)*tile.step()) break;
                        endX++;
                    }
                }
                for(int cz=firstZ;cz<=lastZ;cz++) for(int cx=firstX;cx<=lastX;cx++) {
                Column column = tile.columns()[cz * tile.axis() + cx];
                int materialOffset=-1;
                List<Run> spans = runsAt(column.runs(), step);
                for (int r = 0; r < spans.size(); r++) {
                    Run run = spans.get(r);
                    int material = r;
                    if (iceIsLost(spans, r, step)) continue;
                    if (iceShowsWater(spans, r, step)) run = new Run(run.bottom(), run.top(), spans.get(material = r - 1).state());
                    int first = Math.floorDiv(run.bottom() + bottomBias, step);
                    if (sampleOffset == 0 && step > 1 && water(run)) first = waterBottom(spans, r, step, first);
                    int bottom = Math.max(y0, first - baseY);
                    int endY = -Math.floorDiv(by + sampleOffset - run.top(), step);
                    int top = Math.min(y1, endY);
                    if (bottom >= top) continue;
                    // Columns outside this section or face need no material mapping.
                    if (materialOffset < 0) materialOffset=scratch.mapColumn(column);
                    long value = dev.xantha.vss.compat.VoxyFluidSurface.body(scratch.mappedRuns[materialOffset+material],run.state(),step);
                    int surfaceY=endY-1;
                    long surface=dev.xantha.vss.compat.VoxyFluidSurface.top(value,run.state(),run.top(),step);
                    int cap=lighting==null ? waterCap(spans,r) : run.top();
                    boolean wet=lighting==null && water(run) && (value & SKY_MASK)!=0;
                    if(!wet && cap>run.top()) surface=underwaterSky(surface,cap-run.top());
                    byte opacity = lighting == null ? 0 : lighting.opacity(run.state());
                    int index = outputIndex(width,face,x,bottom,z);
                    for (int y = bottom; y < top; y++, index += layerStride) {
                        long cell = y==surfaceY ? surface : value;
                        if (wet) cell = underwaterSky(cell,waterDepth(run, cap, by + (y + 1) * step));
                        if (endX == x+1) {
                            result[index] = cell;
                            if (lighting != null) lighting.opacity[index] = opacity;
                        } else {
                            int limit=index+(endX-x);
                            Arrays.fill(result,index,limit,cell);
                            if (lighting != null) Arrays.fill(lighting.opacity,index,limit,opacity);
                        }
                    }
                }
                }
                x=endX-1;
                }
            }
        }
        if (hasFeatures) overlayFeatures(bx, by, bz, step, width, face, x0, x1, y0, y1, z0, z1,
                dirty == null, mapper, snapshot, result, lighting, scratch, featureOwners);
        // Ancestors cover much larger squares than the requested circle. Clip
        // their terrain and features together, including border-only reads.
        if(window!=null && !window.contains(bx,bz,(double)width*step))
            clipHorizon(window,bx,bz,step,x0,x1,z0,z1,y1-y0,result,lighting,air);
        } finally {scratch.clear();}
    }
    public void close() {
        synchronized (this) { closed = true; tiles.clear(); tileBytes = 0;featureBytes=0;featureIndexBytes=0;featureCount=0; spatial.clear(); extents.clear(); details.clear(); meshDetails.clear(); viewPrefetch=List.of(); nextViewPrefetch=0; pendingViewPrefetch.clear(); arrivalWait.clear();
            rendererDemand.clear(); rendererDemandSnapshot = Map.of(); rendererDemandChanged = false;
            clearMapped(); lastMapper = null;
            mapVersions.clear(); ++mapRevision; }
        retirements.close();
        VoxyPredictionBridge.detach(this);
        XaeroPredictionBridge.detach(this);
    }
}
