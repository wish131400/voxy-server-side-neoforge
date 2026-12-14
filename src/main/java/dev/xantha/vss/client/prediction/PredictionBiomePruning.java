package dev.xantha.vss.client.prediction;

import java.util.BitSet;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/** Excludes only features whose complete candidate envelope cannot reach an
 * allowed biome. A missing proof executes the unchanged placement path. */
final class PredictionBiomePruning {
    private final ClientTerrainSampler terrain;
    private final ClientTerrainSampler context;
    private volatile Map<PlacedFeature, Candidate> candidates = new IdentityHashMap<>();
    private final LongAdder checks = new LongAdder(), skipped = new LongAdder(), queries = new LongAdder();
    private record Candidate(Rectangle relative, BitSet allowed) { }
    private static final Candidate UNKNOWN = new Candidate(null,null);

    PredictionBiomePruning(ClientTerrainSampler terrain, ClientTerrainSampler context) {
        this.terrain=terrain; this.context=context;
    }

    Job job() { return new Job(); }

    final class Job {
        private final Map<Rectangle, BitSet> proofs = new HashMap<>();
        private BlockPos anchor;
        boolean excludes(PlacedFeature feature, PredictionDecorationLevel level, BlockPos origin) {
            if (!(terrain instanceof RustTerrainSampler rust)) return false;
            // One proof set belongs to one chunk. Only quart-aligned anchors translate exactly.
            if (((origin.getX() | origin.getZ()) & 3) != 0 || origin.getY() != terrain.profile().minY()) return false;
            if (anchor == null) anchor = origin.immutable();
            else if (!anchor.equals(origin)) return false;
            Candidate candidate = candidates.get(feature);
            if (candidate == null) candidate = install(feature, level);
            if (candidate==UNKNOWN) return false;
            checks.increment();
            var key=candidate.relative;
            BitSet possible;
            if (proofs.containsKey(key)) possible=proofs.get(key);
            else {
                queries.increment();
                int x = origin.getX() >> 2, z = origin.getZ() >> 2;
                possible=rust.possibleBiomes(x + key.minX, z + key.minZ, x + key.maxX, z + key.maxZ);
                proofs.put(key,possible);
            }
            if (possible==null || possible.intersects(candidate.allowed)) return false;
            skipped.increment(); return true;
        }
    }

    // Publish immutable identity snapshots. Only the first encounter takes a lock.
    private synchronized Candidate install(PlacedFeature feature, PredictionDecorationLevel level) {
        Candidate existing = candidates.get(feature);
        if (existing != null) return existing;
        Candidate compiled = compile(feature, level);
        var next = new IdentityHashMap<>(candidates);
        next.put(feature, compiled);
        candidates = next;
        return compiled;
    }

    private Candidate compile(PlacedFeature feature, PredictionDecorationLevel level) {
        var plan=PredictionFeatureBiomeBounds.compile(feature);
        if (!plan.known() || context.generatorContext()==null) return UNKNOWN;
        // The generator and build heights are fixed for this sampler. Retain no level reference.
        var origin = new BlockPos(0, terrain.profile().minY(), 0);
        var bounds = plan.bounds(origin, new WorldGenerationContext(context.generatorContext(), level),
                terrain.profile().minY(),Math.addExact(terrain.profile().minY(),terrain.profile().height()-1));
        if (bounds == null) return UNKNOWN;
        var q = PredictionFeatureBiomeBounds.quartEnvelope(bounds);
        if (q.minY() < -500_000 || q.maxY() > 500_000) return UNKNOWN;
        var allowed=new BitSet();
        for (int i=0;i<context.cacheBiomes().size();i++) {
            var biome=context.cacheBiomeHolder(i);
            if (biome==null) return UNKNOWN;
            if (context.generatorContext().getBiomeGenerationSettings(biome).hasFeature(feature)) allowed.set(i);
        }
        return new Candidate(new Rectangle(q.minX(), q.minZ(), q.maxX(), q.maxZ()), allowed);
    }

    Map<String,Object> snapshot() {
        return Map.of("checks",checks.sum(),"skipped",skipped.sum(),"queries",queries.sum());
    }
    private record Rectangle(int minX,int minZ,int maxX,int maxZ) { }
}
