package dev.xantha.vss.compat;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/** Outstanding mesh work, scoped to one Voxy render service. No section or mesh data is retained. */
public final class StrictVoxyPipeline {
    private static final LongAdder queuedWhilePending = new LongAdder(), effectiveUploads = new LongAdder(),
            emptyResults = new LongAdder(), supersededResults = new LongAdder(),
            rejectedResults = new LongAdder(), unclassifiedResults = new LongAdder();

    private final Long2LongOpenHashMap pending = new Long2LongOpenHashMap();
    private long sequence;
    // Per render service, bounded and allocation-free. An upload is NOT proof of a draw.
    private final long[] trackedPositions = new long[4096], trackedTimes = new long[4096];
    private static final LongAdder sampled = new LongAdder(), replaced = new LongAdder(),
            replaced1s = new LongAdder(), collisions = new LongAdder();

    private void track(long position, boolean empty, int causes) {
        long hash = it.unimi.dsi.fastutil.HashCommon.mix(position);
        if ((hash & 31) != 0) return;
        int slot = (int)(hash >>> 5) & (trackedTimes.length-1);
        long now = System.nanoTime(), last = trackedTimes[slot];
        if (last != 0 && trackedPositions[slot] == position) {
            replaced.increment();
            if (now-last < 1_000_000_000L) {
                replaced1s.increment();
                VoxyMeshAudit.replaced(position, empty, causes);
            }
            trackedTimes[slot]=0;
        }
        if (!empty) {
            if (trackedTimes[slot]!=0) collisions.increment();
            sampled.increment();
            trackedPositions[slot]=position;
            trackedTimes[slot]=now;
        }
    }

    public synchronized void queued(long position) {
        if (pending.put(position, ++sequence) != 0) queuedWhilePending.increment();
        StrictLodVisibility.workChanged();
    }

    public synchronized Work started(long position) {
        return new Work(this, position, pending.get(position));
    }

    private synchronized void completed(Work work, boolean rejected) {
        if (work.completed) return;
        work.completed = true;
        boolean current = work.sequence != 0 && pending.get(work.position) == work.sequence;
        if (current) {
            pending.remove(work.position);
            StrictLodVisibility.workChanged();
        }
        if (rejected) rejectedResults.increment();
        else if (work.result == Result.UNCLASSIFIED) unclassifiedResults.increment();
        else if (!current) supersededResults.increment();
        else {
            boolean empty = work.result == Result.EMPTY;
            if (empty) emptyResults.increment(); else effectiveUploads.increment();
            track(work.position, empty, work.causes);
        }
    }

    public static Map<String, Long> diagnostics() {
        return Map.of("meshTasksQueuedWhilePending", queuedWhilePending.sum(),
                "meshEffectiveUploads", effectiveUploads.sum(), "meshEmptyResults", emptyResults.sum(),
                "meshSupersededResults", supersededResults.sum(), "meshRejectedResults", rejectedResults.sum(),
                "meshUnclassifiedResults", unclassifiedResults.sum());
    }

    public static Map<String,Long> lifetimeDiagnostics() {
        return Map.of("meshSampleUploads", sampled.sum(), "meshSampleReplaced", replaced.sum(),
                "meshSampleReplaced1s", replaced1s.sum(), "meshSampleCollisions", collisions.sum());
    }

    public synchronized boolean idle(int cx, int sy, int cz) {
        if (pending.isEmpty()) return true;
        for (int lod = 0; lod <= 4; lod++) {
            int shift = lod + 1;
            if (pending.containsKey(StrictVoxyNodeIndex.key(lod, cx >> shift, sy >> shift, cz >> shift))) return false;
        }
        return true;
    }

    /** Holds the pipeline lock once and visits each vertical ancestor only once. */
    public synchronized boolean idleRange(int cx, int minSectionY, int maxSectionY, int cz) {
        if (pending.isEmpty()) return true;
        int first = Math.min(minSectionY, maxSectionY), last = Math.max(minSectionY, maxSectionY);
        if (VoxySectionPosition.extended()) return idleBox(cx, first, cz, cx, last, cz);
        for (int lod = 0; lod <= 4; lod++) {
            int shift = lod + 1;
            int minY = first >> shift, maxY = last >> shift;
            // Node keys retain eight Y bits, so longer spans repeat these keys.
            int count = (int) Math.min(256L, (long) maxY - minY + 1);
            for (int offset = 0; offset < count; offset++) {
                int y = minY + offset;
                if (pending.containsKey(StrictVoxyNodeIndex.key(lod, cx >> shift, y, cz >> shift))) return false;
            }
        }
        return true;
    }

    /** Checks each intersecting packed node once, under one lock for the whole box. */
    public synchronized boolean idleBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (minX > maxX || minZ > maxZ) return false;
        if (pending.isEmpty()) return true;
        int firstY = Math.min(minY, maxY), lastY = Math.max(minY, maxY);
        long nodes = 0;
        for (int lod = 0; lod <= 4; lod++) {
            int shift = lod + 1;
            long countX = Math.min(1L << 24, (long) (maxX >> shift) - (minX >> shift) + 1);
            long countZ = Math.min(1L << 24, (long) (maxZ >> shift) - (minZ >> shift) + 1);
            long countY = Math.min(256L, (long) (lastY >> shift) - (firstY >> shift) + 1);
            nodes += countX * countY * countZ;
        }
        if (VoxySectionPosition.extended() || pending.size() < nodes) {
            var iterator = pending.keySet().iterator();
            while (iterator.hasNext()) {
                long position = iterator.nextLong();
                int lod = StrictVoxyNodeIndex.level(position);
                if (lod > 4) continue;
                int shift = lod + 1;
                if (VoxySectionPosition.extended()) {
                    if (contains(minX >> shift, maxX >> shift, StrictVoxyNodeIndex.x(position))
                            && contains(firstY >> shift, lastY >> shift, StrictVoxyNodeIndex.y(position))
                            && contains(minZ >> shift, maxZ >> shift, StrictVoxyNodeIndex.z(position))) return false;
                } else if (containsWrapped(minX >> shift, maxX >> shift, StrictVoxyNodeIndex.x(position), 0xFFFFFF)
                        && containsWrapped(firstY >> shift, lastY >> shift, StrictVoxyNodeIndex.y(position), 255)
                        && containsWrapped(minZ >> shift, maxZ >> shift, StrictVoxyNodeIndex.z(position), 0xFFFFFF)) return false;
            }
            return true;
        }
        for (int lod = 0; lod <= 4; lod++) {
            int shift = lod + 1, startX = minX >> shift, startY = firstY >> shift, startZ = minZ >> shift;
            int countX = (int) Math.min(1L << 24, (long) (maxX >> shift) - startX + 1);
            int countZ = (int) Math.min(1L << 24, (long) (maxZ >> shift) - startZ + 1);
            int countY = (int) Math.min(256L, (long) (lastY >> shift) - startY + 1);
            for (int z = 0; z < countZ; z++) for (int x = 0; x < countX; x++) for (int y = 0; y < countY; y++)
                if (pending.containsKey(StrictVoxyNodeIndex.key(lod, startX + x, startY + y, startZ + z))) return false;
        }
        return true;
    }

    private static boolean containsWrapped(int min, int max, int value, int mask) {
        return (long) max - min >= mask || ((long) value - min & mask) <= (long) max - min;
    }
    private static boolean contains(int min, int max, int value) { return min <= value && value <= max; }

    public synchronized int size() { return pending.size(); }

    private enum Result { UNCLASSIFIED, EMPTY, GEOMETRY }

    public static final class Work {
        private final StrictVoxyPipeline pipeline;
        private final long position, sequence;
        // Set by the node worker before its batch is handed to the render thread.
        private Result result = Result.UNCLASSIFIED;
        private boolean completed;
        private int causes;
        void causes(int mask) { causes = mask; }

        private Work(StrictVoxyPipeline pipeline, long position, long sequence) {
            this.pipeline = pipeline;
            this.position = position;
            this.sequence = sequence;
        }

        public void accepted(boolean empty) { result = empty ? Result.EMPTY : Result.GEOMETRY; }
        public void uploaded() { pipeline.completed(this, false); }
        public void rejected() { pipeline.completed(this, true); }
    }

    public interface Source { StrictVoxyPipeline vss$pipeline(); }
    public interface Mesh {
        boolean isEmpty();
        Work vss$work();
        void vss$work(Work work);
    }
    public interface Batch {
        void vss$appendCompletedWork(java.util.Collection<Work> work);
        java.util.List<Work> vss$takeCompletedWork();
        void vss$restoreCompletedWork(java.util.Collection<Work> work);
    }
}
