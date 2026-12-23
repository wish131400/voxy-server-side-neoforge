package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSClientConfig;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.GenerationStep;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;

/** Replays actual surface structure starts and pieces in an isolated, bounded level. */
final class PredictionSurfaceStructures {
    private volatile String lastFailure = "none";
    private final ClientTerrainSampler context;
    private final RegistryAccess access;
    private final PredictionStructureTemplates templates;
    private final ChunkGeneratorStructureState state;
    private final List<Holder<StructureSet>> sets;
    private final List<List<Holder<StructureSet>>> setsByStep;
    private final Map<Structure, Integer> indices = new HashMap<>();
    private final PredictionSharedCache<Key, StructureStart> starts = new PredictionSharedCache<>(512);
    private final PredictionStructureTerrain terrain;
    private final java.util.Set<Structure> loggedFailures = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.Set<Structure> missingRegistryFailures = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.LongAdder placedStarts = new java.util.concurrent.atomic.LongAdder();
    private final java.util.concurrent.atomic.LongAdder failedStarts = new java.util.concurrent.atomic.LongAdder();

    PredictionSurfaceStructures(ClientTerrainSampler context) {
        this.context = context;
        String policyRejection = context.structurePredictionRejection();
        if (policyRejection != null) lastFailure = policyRejection;
        this.terrain = new PredictionStructureTerrain(context.generatorContext(), context.randomStateContext());
        this.access = context.decorationAccess();
        PredictionStructureTemplates found = null;
        ChunkGeneratorStructureState generation = null;
        List<Holder<StructureSet>> possible = List.of();
        if (policyRejection == null && access != null && context.generatorContext() != null
                && access.registry(Registries.STRUCTURE_SET).isPresent()) {
            try {
                found = PredictionStructureTemplates.open(context.structureTemplates());
                generation = ChunkGeneratorStructureState.createForFlat(context.randomStateContext(),
                        context.profile().seed(), context.biomeSourceContext(),
                        access.registryOrThrow(Registries.STRUCTURE_SET).holders()
                                .filter(holder -> holder.value().placement() instanceof RandomSpreadStructurePlacement)
                                .map(holder -> (Holder<StructureSet>) holder));
                // Freeze vanilla's lazy placement maps before publishing this shared context.
                // Random-spread generation then reads them without a global start lock.
                generation.ensureStructuresGenerated();
                possible = generation.possibleStructureSets().stream().filter(holder -> holder.value().structures()
                        .stream().anyMatch(entry -> supported(entry.structure().value()))).toList();
                Map<GenerationStep.Decoration,Integer> stepIndices = new java.util.EnumMap<>(GenerationStep.Decoration.class);
                for (Structure structure : access.registryOrThrow(Registries.STRUCTURE)) {
                    indices.put(structure, stepIndices.merge(structure.step(),1,Integer::sum)-1);
                }
            } catch (Exception failure) {
                if (VSSClientConfig.CONFIG.debugLogging) VSSLogger.debug("VSS structure context unavailable: " + failure);
            }
        }
        this.templates = found;
        this.state = generation;
        this.sets = possible;
        var byStep = new ArrayList<List<Holder<StructureSet>>>(GenerationStep.Decoration.values().length);
        for (int step = 0; step < GenerationStep.Decoration.values().length; step++) {
            int currentStep = step;
            byStep.add(possible.stream().filter(holder -> holder.value().structures().stream()
                    .anyMatch(entry -> supported(entry.structure().value())
                            && entry.structure().value().step().ordinal() == currentStep)).toList());
        }
        this.setsByStep = List.copyOf(byStep);
    }

    static boolean surface(Structure structure) {
        return structure.step() == GenerationStep.Decoration.SURFACE_STRUCTURES;
    }

    private boolean supported(Structure structure) {
        return supported(structure,context.profile().dimension().equals(net.minecraft.world.level.Level.NETHER.location()));
    }

    static boolean supported(Structure structure, boolean nether) {
        return surface(structure) || nether
                && structure.step() == GenerationStep.Decoration.UNDERGROUND_DECORATION;
    }

    boolean available() { return templates != null && !sets.isEmpty(); }

    String diagnostics() {
        return "structureSets=" + sets.size() + ",structureChunks=" + placedStarts.sum()
                + ",skippedStructures=" + failedStarts.sum() + ",disabledRegistryStructures="
                + missingRegistryFailures.size() + ",structureFailure=" + lastFailure;
    }

    void place(PredictionDecorationLevel level, int chunkX, int chunkZ, long decorationSeed) {
        place(level,chunkX,chunkZ,decorationSeed,GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal());
    }

    void place(PredictionDecorationLevel level, int chunkX, int chunkZ, long decorationSeed, int step) {
        place(level, chunkX, chunkZ, decorationSeed, step, touching(chunkX, chunkZ, chunkX, chunkZ, step, PredictionSurfaceStructures::checkCancelled));
    }

    List<StructureStart> touchingSurface(int x, int z, int endX, int endZ, Runnable check) {
        return touching(x, z, endX, endZ, GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal(), check);
    }

    void placeSurface(PredictionDecorationLevel level, int x, int z, long seed, List<StructureStart> starts) {
        place(level, x, z, seed, GenerationStep.Decoration.SURFACE_STRUCTURES.ordinal(), starts);
    }

    private List<StructureStart> touching(int chunkX, int chunkZ, int endX, int endZ, int step, Runnable check) {
        if (templates == null || step < 0 || step >= setsByStep.size()) return List.of();
        List<StructureStart> touching = new ArrayList<>();
        for (var holder : setsByStep.get(step)) {
            var placement = (RandomSpreadStructurePlacement) holder.value().placement();
            int spacing = placement.spacing();
            for (int rz = Math.floorDiv(chunkZ - 8, spacing); rz <= Math.floorDiv(endZ + 8, spacing); rz++) {
                for (int rx = Math.floorDiv(chunkX - 8, spacing); rx <= Math.floorDiv(endX + 8, spacing); rx++) {
                    check.run();
                    ChunkPos candidate = placement.getPotentialStructureChunk(context.profile().seed(), rx * spacing, rz * spacing);
                    if (candidate.x < chunkX - 8 || candidate.x > endX + 8
                            || candidate.z < chunkZ - 8 || candidate.z > endZ + 8) continue;
                    StructureStart start = start(holder.value(), candidate);
                    if (start.isValid() && supported(start.getStructure()) && start.getStructure().step().ordinal() == step
                            && start.getBoundingBox().intersects(chunkX * 16, chunkZ * 16,
                            endX * 16 + 15, endZ * 16 + 15)) touching.add(start);
                }
            }
        }
        touching.sort(java.util.Comparator.comparingInt((StructureStart start) -> indices.getOrDefault(start.getStructure(), 0))
                .thenComparingLong(start -> start.getChunkPos().toLong()));
        return touching;
    }

    private void place(PredictionDecorationLevel level, int chunkX, int chunkZ, long decorationSeed,
                       int step, List<StructureStart> touching) {
        if (touching.isEmpty()) return;
        WorldgenRandom random = new WorldgenRandom(new net.minecraft.world.level.levelgen.XoroshiroRandomSource(0));
        Structure previous = null;
        for (StructureStart start : touching) {
            checkCancelled();
            if (missingRegistryFailures.contains(start.getStructure())) continue;
            if (start.getStructure() != previous) random.setFeatureSeed(decorationSeed,
                    indices.getOrDefault(start.getStructure(), 0), step);
            previous = start.getStructure();
            level.beginStructure();
            boolean success = false;
            try {
                // Some vanilla scattered pieces memoize height during postProcess.
                // Serialize access to a cached start, without locking other starts.
                synchronized (start) {
                    try (var terrainScope = terrain.enter()) {
                        start.placeInChunk(level, null, context.generatorContext(), random,
                                new BoundingBox(chunkX * 16, level.getMinBuildHeight(), chunkZ * 16,
                                        chunkX * 16 + 15, level.getMaxBuildHeight() - 1, chunkZ * 16 + 15),
                                new ChunkPos(chunkX, chunkZ));
                    }
                }
                placedStarts.increment();
                success = true;
            } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | java.util.concurrent.CancellationException deferred) {
                throw deferred;
            } catch (RuntimeException failure) {
                if (PredictionMissingRegistry.permanent(failure, access)) missingRegistryFailures.add(start.getStructure());
                failedStarts.increment();
                lastFailure = failure.toString();
                if (VSSClientConfig.CONFIG.debugLogging && loggedFailures.add(start.getStructure()))
                    VSSLogger.debug("VSS surface structure skipped: " + start.getStructure() + ": " + failure);
            } finally {
                level.endFeature(success);
            }
        }
    }

    private StructureStart start(StructureSet set, ChunkPos pos) {
        return starts.get(new Key(set, pos.toLong()), () -> {
            try (var terrainScope = terrain.enter()) { return generateStart(set, pos); }
        }, PredictionSurfaceStructures::checkCancelled);
    }

    private StructureStart generateStart(StructureSet set, ChunkPos pos) {
        checkCancelled();
        StructureStart result = StructureStart.INVALID_START;
        if (set.placement().isStructureChunk(state, pos.x, pos.z)) {
            List<StructureSet.StructureSelectionEntry> remaining = new ArrayList<>(set.structures());
            WorldgenRandom random = new WorldgenRandom(new LegacyRandomSource(0));
            random.setLargeFeatureSeed(context.profile().seed(), pos.x, pos.z);
            int total = remaining.stream().mapToInt(StructureSet.StructureSelectionEntry::weight).sum();
            while (!remaining.isEmpty()) {
                int target = remaining.size() == 1 ? 0 : random.nextInt(total);
                int i = 0;
                while ((target -= remaining.get(i).weight()) >= 0) i++;
                var entry = remaining.remove(i);
                total -= entry.weight();
                // Do not choose an alternate structure: it would change the
                // seeded selection when the chosen structure is unavailable.
                if (missingRegistryFailures.contains(entry.structure().value())) break;
                try {
                    Structure structure = entry.structure().value();
                    result = structure.generate(access, context.generatorContext(), context.biomeSourceContext(),
                            context.randomStateContext(), templates, context.profile().seed(), pos, 0,
                            LevelHeightAccessor.create(context.profile().minY(), context.profile().height()), structure.biomes()::contains);
                    if (result.isValid()) break;
                } catch (PredictionWorkDeferred | PredictionBiomeCache.LookupFailure | java.util.concurrent.CancellationException deferred) {
                    throw deferred;
                } catch (RuntimeException failure) {
                    if (PredictionMissingRegistry.permanent(failure, access))
                        missingRegistryFailures.add(entry.structure().value());
                    // Missing templates cannot produce half a village; abandon this start.
                    failedStarts.increment();
                    lastFailure = failure.toString();
                    result = StructureStart.INVALID_START;
                    break;
                }
            }
        }
        return result;
    }

    private static void checkCancelled() {
        if (Thread.currentThread().isInterrupted()) throw new java.util.concurrent.CancellationException();
    }
    private record Key(StructureSet set, long chunk) { }
}
