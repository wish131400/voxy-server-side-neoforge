package dev.xantha.vss.client.prediction;

import java.util.HashMap;
import java.util.Map;

/** Per-sampler evidence. A match authorizes pending paint only, never an exact column. */
final class PredictionColumnAdmission {
    enum State { COLLECTING, MATCHED, REJECTED, UNAVAILABLE }
    private static final int MAX_GROUPS = 2048;
    private final Map<Long, Group> groups = new HashMap<>();

    private static long pair(int a, int b) {
        return ((long) a << 32) | (b & 0xffffffffL);
    }

    private static final class Group {
        long[] points = new long[64], chunks = new long[16];
        int pointCount, chunkCount, audits;
        State state = State.COLLECTING;

        void finish(State end) {
            state = end;
            points = chunks = null;
        }

        static int add(long[] entries, int size, long key) {
            if (size == entries.length) return size;
            for (int i = 0; i < size; i++) if (entries[i] == key) return size;
            entries[size] = key;
            return size + 1;
        }
    }

    synchronized State state(int biome, int step) {
        if (biome < 0 || step < 4) return State.UNAVAILABLE;
        Group g = groups.get(pair(biome, step));
        return g != null ? g.state : groups.size() >= MAX_GROUPS ? State.UNAVAILABLE : State.COLLECTING;
    }

    synchronized boolean check(int biome, int step) {
        return switch (state(biome, step)) {
            case COLLECTING -> true;
            case MATCHED -> (++groups.get(pair(biome, step)).audits & 31) == 0;
            default -> false;
        };
    }

    synchronized State observe(int x, int z, int step, ClientColumnSample reference,
                               ClientColumnSample candidate, boolean previousMatch) {
        if (!usable(reference)) return State.UNAVAILABLE;
        int biome = reference.biomeIndex();
        State before = state(biome, step);
        if (before == State.UNAVAILABLE || before == State.REJECTED) return before;
        Group group = groups.computeIfAbsent(pair(biome, step), ignored -> new Group());
        // Record equality covers every run in the volume, fluid, block types and biome.
        if (!reference.equals(candidate)) {
            group.finish(State.REJECTED);
        } else if (before == State.COLLECTING) {
            group.pointCount = Group.add(group.points, group.pointCount, pair(x, z));
            group.chunkCount = Group.add(group.chunks, group.chunkCount, pair(x >> 4, z >> 4));
            if (group.pointCount >= (previousMatch ? 32 : 64) && group.chunkCount >= (previousMatch ? 8 : 16))
                group.finish(State.MATCHED);
        }
        return group.state;
    }

    static boolean usable(ClientColumnSample sample) {
        return sample != null && sample.biomeIndex() >= 0 && sample.hasSurface() && sample.reusableFor(false)
                && !sample.captured() && !sample.terrainHint() && !sample.surfaceOnly() && sample.volume() != null
                && sample.volume().highestSolid() >= 0 && sample.topBlockIndex() != ClientColumnSample.NO_BLOCK;
    }

    static boolean inland(int height, int seaLevel) {
        return Math.abs((long) height - seaLevel) > 10;
    }

    static boolean eligible(ClientColumnSample prior, int seaLevel) {
        return prior != null && prior.surfacePending() && prior.hasSurface() && prior.biomeIndex() >= 0
                && !prior.terrainHint() && !prior.cityGround() && !prior.sparsePreview() && prior.volume() == null
                && (prior.flags() & (ClientColumnSample.FLAG_CAPTURE_MIP | ClientColumnSample.FLAG_PARENT_LOD)) == 0
                && inland(prior.surfaceY(), seaLevel);
    }

    // Keep the original grid geometry, provenance and pending bit. In particular, a
    // display row must still be resampled before decoration or promotion to exact.
    synchronized ClientColumnSample paint(ClientColumnSample prior, ClientColumnSample candidate, int step, int sea) {
        if (!eligible(prior, sea) || !usable(candidate) || state(prior.biomeIndex(), step) != State.MATCHED
                || candidate.biomeIndex() != prior.biomeIndex() || candidate.surfaceY() != prior.surfaceY()
                || candidate.fluidY() != prior.fluidY() || candidate.fluid() != prior.fluid()
                || candidate.topBlockIndex() == prior.topBlockIndex() && candidate.underBlockIndex() == prior.underBlockIndex()
                && candidate.deepBlockIndex() == prior.deepBlockIndex()) return prior;
        return new ClientColumnSample(prior.surfaceY(), prior.fluidY(), prior.biomeIndex(), candidate.topBlockIndex(),
                prior.structureIndex(), prior.treeKind(), prior.treeDensity(), prior.treeHeight(), prior.fluid(),
                prior.flags(), prior.groundFeatureKind(), candidate.underBlockIndex(), candidate.deepBlockIndex(),
                prior.surfaceBottom(), prior.lowerTop(), prior.lowerBottom(), prior.spanFloor());
    }
}
