package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

class VoxyPendingSectionsTest {
    @Test void lastRootRemovalRestoresFineBoundsEvenWhenAnotherRootIsDrawable() {
        var queue = new VoxyPendingSections();
        long first = VoxyPredictionBridge.position(4, -1, 0, -1);
        long second = VoxyPredictionBridge.position(4, -1, 1, -1);
        for (int y = 0; y < 64; y++) queue.add(VoxyPredictionBridge.position(0, -16, y, -16));
        queue.add(first); queue.add(second);
        queue.rootUploaded(first, true);
        assertTrue(queue.intersects(-1, -1, -1, -1));
        queue.remove(first);
        assertTrue(queue.intersects(-1, -1, 0, 0));
        queue.remove(second);
        assertFalse(queue.intersects(-1, -1, -1, -1));
        assertTrue(queue.intersects(-32, -32, -32, -32));
    }

    @Test void uploadChangesUseTheHeapViewUntilTheNextPoll() {
        var queue = new VoxyPendingSections();
        long root = VoxyPredictionBridge.position(4, 1, 0, 0);
        long fine = VoxyPredictionBridge.position(0, 0, 0, 0);
        queue.add(root); queue.add(fine); queue.promote(fine);
        assertEquals(fine, queue.poll());
        queue.view(512000, 0, 1, 0);
        queue.rootUploaded(root, true);
        assertEquals(0, queue.coverageDiagnostics().get("pendingPriorityRegions"));
        queue.rootUploaded(root, false);
        assertEquals(1, queue.coverageDiagnostics().get("pendingPriorityRegions"));
        queue.resetUploads();
        queue.add(fine); queue.promote(fine);
        assertEquals(fine, queue.poll());
        assertEquals(root, queue.poll());
        assertNull(queue.poll());
    }

    @Test void restoreAdvancesBothTheVanillaBoundaryAndDistantRoots() {
        int[] original = replay(false), restored = replay(true);
        System.out.println("Ring and root completion polls: " + Arrays.toString(original) + " -> " + Arrays.toString(restored));
        assertTrue(restored[0] < original[0]);
        assertTrue(restored[1] <= original[1]);
    }
    private int[] replay(boolean restore) {
        var queue = new VoxyPendingSections();
        queue.view(-256,-256,1,0,32768);
        var near = new HashSet<Long>(); var far = new HashSet<Long>();
        for(int i=0;i<256;i++) queue.add(VoxyPredictionBridge.position(0,-8,i%16,-8-i/16));
        for(int i=1;i<=24;i++) far.add(VoxyPredictionBridge.position(4,i,0,-1));
        for(int z=-12;z<-4;z++) near.add(VoxyPredictionBridge.position(0,-2,2,z));
        queue.addAll(far); queue.addAll(near);
        if(restore) queue.restoreRing(-256,-256,192);
        int n=0, lastNear=0, lastFar=0;
        while (!queue.isEmpty()) {
            long pos=queue.poll(p->{},0L); n++;
            if(near.remove(pos)) lastNear=n;
            if(far.remove(pos)) lastFar=n;
        }
        assertTrue(near.isEmpty() && far.isEmpty());
        return new int[]{lastNear,lastFar};
    }

    @Test void emptyFlightRootsProgressWhileLookingBackAndYieldAfterStopping() {
        var queue = new VoxyPendingSections();
        queue.view(256, 256, -1, 0, 16384, new VoxyPredictionBridge.FlightLead(13, 0));
        long ahead = VoxyPredictionBridge.position(4, 5, 0, 0);
        long bank = VoxyPredictionBridge.position(4, 5, 0, 1);
        long back = VoxyPredictionBridge.position(4, -4, 0, 0);
        long urgent = VoxyPredictionBridge.position(0, 0, 0, 0);
        queue.add(back); queue.add(bank); queue.add(ahead); queue.add(urgent); queue.promote(urgent);
        assertEquals(urgent, queue.poll());
        assertEquals(ahead, queue.poll());
        queue.add(urgent); queue.promote(urgent);
        assertEquals(bank, queue.poll());
        queue.view(256, 256, -1, 0, 16384);
        queue.add(ahead);
        assertEquals(urgent, queue.poll());
        assertEquals(1, queue.coverageDiagnostics().get("pendingPriorityRegions"));
    }

    @Test void oldPositionsProgressUnderContinuousPromotions() {
        var queue = new VoxyPendingSections();
        var old = new HashSet<Long>();
        for (int i = 0; i < 128; i++) {
            long pos = VoxyPredictionBridge.position(0, 3200 + i, 0, 0);
            old.add(pos); queue.add(pos);
        }
        long now = System.nanoTime() + 600_000_000L;
        for (int i = 0; i < 512; i++) {
            long near = VoxyPredictionBridge.position(0, i % 16, i / 16, 0);
            queue.add(near); queue.promote(near);
            long next = queue.poll(p -> { }, now);
            if (i == 0) assertEquals(near, next);
            old.remove(next);
        }
        assertTrue(old.isEmpty());
        assertTrue((long) queue.coverageDiagnostics().get("oldestTurns") > 0);
    }
    @Test void localRootCoveragePrecedesFineUpdatesAfterExplicitMeshDemand() {
        var queue = new VoxyPendingSections();
        queue.view(128, 128, 1, 0);
        long fine = VoxyPredictionBridge.position(0, 0, 0, 0);
        long requested = VoxyPredictionBridge.position(0, 1, 0, 0);
        long localRoot = VoxyPredictionBridge.position(4, 0, 0, 0);
        long distantRoot = VoxyPredictionBridge.position(4, 2, 0, 0);
        queue.add(fine);
        queue.add(distantRoot);
        queue.add(localRoot);
        queue.add(requested);
        queue.promote(requested);
        assertEquals(requested, queue.poll());
        assertEquals(localRoot, queue.poll());
        assertEquals(fine, queue.poll());
        assertEquals(distantRoot, queue.poll());
    }

    @Test void middleCoverageGetsAPublicationTurnUntilADrawableRootArrives() {
        var queue = new VoxyPendingSections();
        queue.view(128, 128, 1, 0, 4096);
        long first = VoxyPredictionBridge.position(0, 0, 0, 0);
        long second = VoxyPredictionBridge.position(0, 1, 0, 0);
        long middle = VoxyPredictionBridge.position(4, 2, 0, 0);
        queue.add(first);
        queue.add(second);
        queue.promote(first);
        queue.promote(second);
        queue.add(middle);
        assertEquals(first, queue.poll());
        assertEquals(middle, queue.poll(), "Missing middle coverage gets a turn over promoted near details");
        queue.rootUploaded(middle, true);
        queue.add(middle);
        assertEquals(second, queue.poll());
        assertEquals(1L, queue.coverageDiagnostics().get("priorityPublications"));
        assertEquals(0, queue.coverageDiagnostics().get("pendingPriorityRegions"));
        queue.rootUploaded(middle, true);
        queue.rootUploaded(middle, false);
        assertEquals(0, queue.coverageDiagnostics().get("pendingPriorityRegions"), "Moving a root ID keeps coverage");
        queue.rootUploaded(middle, false);
        assertEquals(1, queue.coverageDiagnostics().get("pendingPriorityRegions"));
    }

    @Test void teleportReprioritizesPromotedOldMeshesBeforeSelectingAnUrgentUpdate() {
        var queue=new VoxyPendingSections();
        for(int i=0;i<4096;i++) {
            long pos=VoxyPredictionBridge.position(0,i%16,i/256,i/16%16);
            queue.add(pos);queue.promote(pos);
        }
        long destination=VoxyPredictionBridge.position(0,16000,0,0);
        queue.add(destination);queue.promote(destination);queue.view(512000,0,1,0);
        assertEquals(destination,queue.poll(),"The new view must precede thousands of promoted old-view updates");
        assertEquals(4096,queue.size());
        var seen=new HashSet<Long>();while(!queue.isEmpty())assertTrue(seen.add(queue.poll()));
        assertEquals(4096,seen.size());
    }
    @Test void aContinuouslyDirtyOldestRegionCannotStarveAnotherRegion() {
        var queue=new VoxyPendingSections();
        long one=VoxyPredictionBridge.position(0,0,0,0),two=VoxyPredictionBridge.position(0,1,0,0);
        long distant=VoxyPredictionBridge.position(4,100,0,0);
        queue.add(one);queue.add(two);queue.add(distant);queue.view(0,0,1,0);
        boolean seen=false;
        for(int i=0;i<24;i++) {
            Long next=queue.poll();
            if(next==distant){seen=true;break;}
            queue.add(next);
        }
        assertTrue(seen,"FIFO must rotate regions that never become empty");
    }
    @Test void teleportAndMeshDemandJumpAheadOfTheOldSceneWithoutStarvingIt() {
        var queue=new VoxyPendingSections();
        for(int x=0;x<200;x++)queue.add(VoxyPredictionBridge.position(4,x,0,0));
        long nearby=VoxyPredictionBridge.position(4,1000,0,0);
        long requested=VoxyPredictionBridge.position(4,-1000,0,0);
        queue.add(nearby);queue.add(requested);queue.view(512000,0,1,0);
        assertEquals(nearby,queue.poll());
        queue.promote(requested);assertEquals(requested,queue.poll());
        var delivered=new HashSet<Long>();
        for(int i=0;i<16;i++) {
            long live=VoxyPredictionBridge.position(4,1000+i,0,0);
            queue.add(live);queue.promote(live);delivered.add(queue.poll());
        }
        assertTrue(delivered.contains(VoxyPredictionBridge.position(4,0,0,0)),"FIFO turns retain progress in the old scene");
        while(!queue.isEmpty())assertTrue(delivered.add(queue.poll()));
        assertFalse(queue.intersects(Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE));
    }
    private static boolean intersects(Set<Long> positions,int x,int z,int maxX,int maxZ) {
        for(long p:positions) {
            long span=2L<<VoxyPredictionBridge.level(p);
            long bx=VoxyPredictionBridge.x(p)*span,bz=VoxyPredictionBridge.z(p)*span;
            if(bx<=maxX && bz<=maxZ && bx+span>x && bz+span>z)return true;
        }
        return false;
    }
    @Test void indexedQueriesMatchTheFullScanAcrossAllNativeLodsAndNegativeEdges() {
        var queue=new VoxyPendingSections();var reference=new HashSet<Long>();var random=new Random(42);
        for(int i=0;i<6000;i++) {
            long p=VoxyPredictionBridge.position(i%5,random.nextInt(800)-400,i%16-8,random.nextInt(800)-400);
            assertEquals(reference.add(p),queue.add(p));
        }
        for(int i=0;i<1500;i++) {
            int x=random.nextInt(16000)-8000,z=random.nextInt(16000)-8000;
            int span=i%100==0 ? 20000 : random.nextInt(80);
            assertEquals(intersects(reference,x,z,x+span,z+span),queue.intersects(x,z,x+span,z+span));
        }
        queue.removeIf(p -> VoxyPredictionBridge.level(p)%2==0);
        reference.removeIf(p -> VoxyPredictionBridge.level(p)%2==0);
        assertEquals(reference,queue);assertEquals(intersects(reference,-32,-32,32,32),queue.intersects(-32,-32,32,32));
        queue.clear();assertFalse(queue.intersects(Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MAX_VALUE,Integer.MAX_VALUE));
    }
    @Test void mutationsPublishTheirRegionBeforeACompletedAddCanBeObserved() throws Exception {
        var queue=new VoxyPendingSections();var executor=Executors.newSingleThreadExecutor();
        try {
            for(int i=0;i<100;i++) {
                final int x=i-50;
                long p=VoxyPredictionBridge.position(4,x,0,-1);
                executor.submit(()->queue.add(p)).get(5,TimeUnit.SECONDS);
                assertTrue(queue.intersects(x*32,-32,x*32+31,-1));
                executor.submit(()->queue.remove(p)).get(5,TimeUnit.SECONDS);
                assertFalse(queue.intersects(x*32,-32,x*32+31,-1));
            }
        } finally {executor.shutdownNow();}
    }
}
