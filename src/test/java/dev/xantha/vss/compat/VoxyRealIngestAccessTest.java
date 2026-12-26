package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

class VoxyRealIngestAccessTest {
    @TempDir Path directory;
    /** Voxy's save protocol: the queue and a staged batch keep one reference until the commit; the last release saves dirt. */
    public static final class Engine {
        public final Object storage=new Object();
        final Map<Long,Section> sections=new HashMap<>();
        final Deque<Section> queue=new ArrayDeque<>();
        final Map<Long,BitSet> disk=new HashMap<>();
        final List<Long> saves=new ArrayList<>();
        public Section acquire(long key) {
            Section section=sections.computeIfAbsent(key,k->new Section(this,k));
            section.references++;return section;
        }
        public boolean saveSection(Section section,boolean nonblocking,boolean acquired) {
            if(section.queued)return false;
            section.queued=true;if(!acquired)section.references++;
            queue.add(section);return true;
        }
        /** One native ingest: the cube's voxels, then VSS's ownership of it. */
        void ingest(int x,int y,int z) {
            for(int lod=0;lod<=4;lod++) {
                Section section=acquire(VoxySectionPosition.key(lod,x>>(lod+1),y>>(lod+1),z>>(lod+1)));
                section.cubes.set(cube(x,y,z,lod));section.markDirty();section.release();
            }
            VoxyRealIngestAccess.save(this,x,y,z,VoxyRealIngestAccess.committed(this,x,y,z));
        }
        Batch stage() {
            Batch batch=new Batch(this);
            for(Section section;(section=queue.poll())!=null;) {
                section.queued=false;section.dirty=false;
                batch.images.put(section,(BitSet)section.cubes.clone());
            }
            return batch;
        }
        void drain() { while(!queue.isEmpty())stage().commit(); }
    }
    record Batch(Engine engine,Map<Section,BitSet> images) {
        Batch(Engine engine) { this(engine,new LinkedHashMap<>()); }
        void commit() {
            images.forEach((section,image)-> { engine.disk.put(section.key,image);engine.saves.add(section.key); });
            images.keySet().forEach(Section::release);
        }
    }
    public static final class Section {
        public final long key;
        final Engine engine;final BitSet cubes=new BitSet();
        boolean dirty,queued;int references;
        Section(Engine engine,long key) { this.engine=engine;this.key=key; }
        public void markDirty() { dirty=true; }
        public void release() {
            assertTrue(references>0);
            if(--references==0 && dirty && !queued) { references++;engine.saveSection(this,false,true); }
        }
    }
    private static int cube(int x,int y,int z,int lod) {
        int width=1<<(lod+1),mask=width-1;
        return x&mask|(z&mask)*width|(y&mask)*width*width;
    }
    @BeforeEach void reset() { VoxyIngestTracker.resetWorld(); }

    @Test void unchangedAirStillQueuesProofForAllNativeLevelsOnceWithBalancedOwnership() {
        Engine engine=new Engine();VoxyRealCoveragePersistence.register(engine.storage,directory,"save-real-air");
        int changed=VoxyRealIngestAccess.committed(engine,-3,5,-7);
        assertEquals(31,changed);
        VoxyRealIngestAccess.save(engine,-3,5,-7,changed);
        engine.drain();
        assertEquals(5,engine.saves.size());
        for(int lod=0;lod<=4;lod++) {
            long key=VoxySectionPosition.key(lod,-3>>(lod+1),5>>(lod+1),-7>>(lod+1));
            assertEquals(key,engine.saves.get(lod));assertEquals(0,engine.sections.get(key).references);
        }
        assertEquals(0,VoxyRealIngestAccess.committed(engine,-3,5,-7));
        assertEquals(5,engine.saves.size());
    }

    @Test void cubeIngestedWhileAnOlderImageAwaitsCommitSurvivesOnDiskAtEveryLevel() {
        Engine engine=new Engine();VoxyRealCoveragePersistence.register(engine.storage,directory,"save-order");
        engine.ingest(0,0,0);
        Batch older=engine.stage();
        engine.ingest(1,0,0);
        engine.stage().commit(); // another saver thread takes whatever is queued and finishes first
        older.commit();
        engine.drain();
        for(int lod=0;lod<=4;lod++) {
            long key=VoxySectionPosition.key(lod,0,0,0);
            assertTrue(engine.disk.get(key).get(cube(0,0,0,lod)),"first cube, level "+lod);
            assertTrue(engine.disk.get(key).get(cube(1,0,0,lod)),"later cube, level "+lod);
            assertEquals(0,engine.sections.get(key).references);
        }
    }

    @Test void wholeColumnOptimizationRequiresEveryActualHeightAndSurvivesRendererReset() {
        VoxyRealCoverage coverage=VoxyRealCoverage.of(new Object());coverage.verticalRange(-4,24);
        for(int y=-4;y<19;y++)coverage.mark(-2,y,3);
        assertFalse(coverage.contains(-2,3));coverage.mark(-2,19,3);
        assertTrue(coverage.contains(-2,3));assertFalse(coverage.contains(-1,3));
        VoxyIngestTracker.reset();assertTrue(coverage.contains(-2,3));
        VoxyIngestTracker.resetWorld();assertFalse(coverage.contains(-2,3));
    }
}
