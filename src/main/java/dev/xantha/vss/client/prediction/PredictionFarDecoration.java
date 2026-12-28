package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.feature.FeatureStampLevel;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.*;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.configurations.*;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import net.minecraft.world.level.levelgen.placement.*;

/** Distant appearance. Immutable captured rules are shared; every build owns its scope and scratch. */
final class PredictionFarDecoration {
    private static final ThreadLocal<PredictionFarDecoration> ACTIVE = new ThreadLocal<>();
    static PredictionFarDecoration current() { return ACTIVE.get(); }
    static boolean approximating() { return current() != null && !current().structures; }
    boolean structures;
    private java.util.function.BooleanSupplier currentBuild = () -> true;
    private PredictionVoxySource.Tile displayGround;
    private java.util.function.LongPredicate captured = ignored -> false;
    private boolean isCaptured(int x,int z) { return captured.test((long)Math.floorDiv(x,16)<<32 | Math.floorDiv(z,16)&0xffffffffL); }
    int[] gpuCandidates;
    private PredictionPreviewGround previewGround;
    private PredictionAnchorGrid anchorGrid;
    void useAnchorGrid(RustTerrainSampler rust, ClientColumnSample[] samples) {
        int stride = displayGround.axis() + 1;
        if (samples.length == stride * stride)
            anchorGrid = new PredictionAnchorGrid(rust, displayGround, samples, this::checkCurrent);
    }
    private int previewChecks;
    void usePreviewGround() {
        if (nether == null) previewGround = new PredictionPreviewGround(displayGround,sampler.cacheBiomes());
    }
    private void checkCurrent() {
        if (Thread.currentThread().isInterrupted() || (previewGround==null || (previewChecks++ & 63)==0) && !currentBuild.getAsBoolean())
            throw new java.util.concurrent.CancellationException("far decoration changed");
    }
    Scope enter(java.util.function.BooleanSupplier current, java.util.function.LongPredicate captured,
                PredictionVoxySource.Tile ground) {
        this.currentBuild=current; this.captured=captured; this.displayGround=ground;
        var previous=ACTIVE.get(); ACTIVE.set(this); return new Scope(previous);
    }
    final class Scope implements AutoCloseable {
        private final PredictionFarDecoration previous;
        Scope(PredictionFarDecoration previous) { this.previous=previous; }
        @Override public void close() { if(previous==null) ACTIVE.remove(); else ACTIVE.set(previous); }
    }
    final ClientTerrainSampler sampler;
    final PredictionFarGround anchorGround;
    final ClientTerrainSampler context;
    final boolean proxyEnvironment;
    final int environmentStep;
    final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<int[]> proxyColumns = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<ClientColumnSample> javaColumns = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();
    final java.nio.ByteBuffer proxyInput=java.nio.ByteBuffer.allocateDirect(8).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    final java.nio.ByteBuffer proxyOutput=java.nio.ByteBuffer.allocateDirect(40).order(java.nio.ByteOrder.LITTLE_ENDIAN);
    final Set<PlacedFeature> replaced;
    final Map<Integer,List<Rule>> biomeRules;
    private final List<Rule> cornerRules;
    private PredictionNetherCanopy nether;
    private static final GroundCondition END_STONE = new GroundCondition(s -> s.is(Blocks.END_STONE), true);
    final Map<PlacedFeature,List<Choice>> parsed;
    // A child can also be listed as a biome feature. Only the latter owns a
    // top-level rule for spatial noise, so keep their density calculations separate.
    private final Map<PlacedFeature,List<Choice>> nested = new IdentityHashMap<>();
    final Map<PlacementModifier,Double> densities;
    private PlacementContext slopeContext;
    private Map<PlacementModifier, Long2IntOpenHashMap> slopeCounts;
    // A cropped edge page must never satisfy a larger footprint, even at another LOD.
    private record SelectionKey(long page, long mask) {}
    final PredictionSharedCache<SelectionKey,SelectionPage> selections;
    final PredictionSharedCache<RotationKey,List<Span>> rotations;
    final PredictionFarProjection projections;
    final Map<ConfiguredFeature<?,?>,List<Template>> templates;
    final List<Map<String,Object>> audit;
    private static final int MAX_PENDING_TEMPLATES_PER_PASS = 32;
    long woodyCount;
    long anchors, selected, accepted, anchorSamples, emitted, tinyOmitted, templateAttempts, templateFailures;
    final Map<String,Long> acceptedByBiome = new TreeMap<>();
    final Map<String,Long> groundByBiome = new TreeMap<>();
    record Cell(int x,int y,int z,BlockState state) {}
    record Span(int x,int z,int bottom,int top,BlockState state) {}
    record GroundCondition(java.util.function.Predicate<BlockState> predicate,boolean expected) {
        private static final StackWalker CALLERS = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);
        /**
         * True while a tree chooses the block under its trunk. Templates leave that block out, so what the tree asks there
         * says nothing about where it can stand. Mods ask from inside the same method. For template capture only.
         */
        static boolean replacingSoil() {
            return CALLERS.walk(frames -> frames.anyMatch(frame -> frame.getDeclaringClass() == TrunkPlacer.class
                    && frame.getMethodName().equals("setDirtAt")));
        }
        boolean matches(BlockState state) { return predicate.test(state)==expected; }
    }
    // Only rigid geometry goes through canopy voting. A patch records potential roots,
    // never the height of the flat world in which the feature was captured.
    record Template(List<Span> spans,int height,boolean woody,Set<GroundCondition> soils,boolean terrestrial,
                    List<Span> roots) {
        Template(List<Span> spans,int height,boolean woody,Set<GroundCondition> soils) {
            this(spans.stream().filter(s -> !PredictionVegetationTraits.groundCover(s.state)).toList(),
                    height,woody,soils,spans.stream().anyMatch(s -> s.bottom == 0 && PredictionPlantSupport.trunk(s.state)),
                    spans.stream().filter(s -> s.bottom == 0 && PredictionVegetationTraits.groundCover(s.state)
                            && PredictionVegetationTraits.rootY(s.state,0) == 0).toList());
        }
    }
    record Choice(ConfiguredFeature<?,?> feature,double weight,List<Template> models,boolean corner) {
        Choice(ConfiguredFeature<?,?> feature,double weight,List<Template> models) { this(feature,weight,models,false); }
    }
    /** corner: nothing moves the feature sideways, so the game tries it at the corner of its chunk and nowhere else. */
    record Rule(long salt,double count,List<Choice> choices,boolean woody,boolean tinyOnly,boolean coverOnly,boolean corner,PlacementModifier slope, List<PlacementModifier> noise) {
        Rule(long salt,double count,List<Choice> choices,boolean woody) {
            this(salt,count,choices,woody,null,List.of());
        }
        Rule(long salt,double count,List<Choice> choices,boolean woody,PlacementModifier slope,List<PlacementModifier> noise) {
            this(salt,count,choices,woody,choices.stream().allMatch(c -> c.models.stream()
                    .allMatch(model -> model.height <= 2 && !model.woody)),
                    choices.stream().allMatch(c -> c.models.stream().allMatch(m -> m.spans.isEmpty())),
                    choices.stream().allMatch(Choice::corner),slope,noise);
        }
        boolean omitted(int step) {
            return step > 1 && coverOnly || step >= 4 && tinyOnly;
        }
    }
    record Anchor(int x,int y,int z,long id,Template model,int biome) {}
    private record SelectionCell(int biome,int selected,List<Anchor> sites) {}
    private record SelectionPage(SelectionCell[] cells,long bytes) {}
    private record RotationKey(Template template,int rotation) {
        @Override public boolean equals(Object other){return other instanceof RotationKey k && template==k.template && rotation==k.rotation;}
        @Override public int hashCode(){return System.identityHashCode(template)*31+rotation;}
    }
    record Result(List<PredictionVoxySource.Box> boxes,List<Anchor> anchors) {}
    static class MaterialVotes {
        final int step;
        int occupied;
        boolean containsNonLeaves;
        private int firstState, firstWeight;
        private it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap otherWeights;
        MaterialVotes(int step) { this.step = step; }

        void addWeight(BlockState state, int weight) {
            if (weight > 0) addStateWeight(net.minecraft.world.level.block.Block.getId(state), weight);
        }
        void addStateWeight(int state, int weight) {
            if (weight == 0) return;
            if (occupied == 0) firstState = state;
            occupied += weight;
            if (state == firstState) firstWeight += weight;
            else {
                if (otherWeights == null) otherWeights = new it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap(2);
                otherWeights.addTo(state, weight);
            }
        }
        int weightOf(int state) {
            return state == firstState ? firstWeight : otherWeights == null ? 0 : otherWeights.get(state);
        }
        boolean visible() {
            return containsNonLeaves || occupied * 8 >= step * step * step;
        }
        BlockState winner() {
            if (!visible()) return Blocks.AIR.defaultBlockState();
            int chosen = firstState, max = firstWeight;
            if (otherWeights != null) for (var e : otherWeights.int2IntEntrySet()) {
                if (e.getIntValue() > max || e.getIntValue() == max && e.getIntKey() < chosen) {
                    chosen = e.getIntKey();
                    max = e.getIntValue();
                }
            }
            return net.minecraft.world.level.block.Block.stateById(chosen);
        }
    }

    static final class Votes extends MaterialVotes {
        private final long[] coverage;
        private long firstCoverage;

        Votes(int step) {
            super(step);
            // Most distant leaf cells at spacing 4 fit in one word, with no extra allocation.
            coverage = step <= 4 ? null : new long[(step * step * step + 63) / 64];
        }
        void add(BlockState state, int x, int z, int bottom, int top) {
            containsNonLeaves |= !state.is(BlockTags.LEAVES);
            int weight = 0, bit = (z * step + x) * step + bottom, end = (z * step + x) * step + top;
            while (bit < end) {
                int count = Math.min(end - bit, 64 - (bit & 63));
                long mask = (-1L >>> (64 - count)) << (bit & 63);
                if (coverage == null) {
                    weight += Long.bitCount(mask & ~firstCoverage);
                    firstCoverage |= mask;
                } else {
                    int word = bit >>> 6;
                    weight += Long.bitCount(mask & ~coverage[word]);
                    coverage[word] |= mask;
                }
                bit += count;
            }
            // Overlapping crowns cannot vote multiple times for the same fine voxel.
            addWeight(state, weight);
        }
    }

    static boolean replace(PlacedFeature feature) {
        // The terrain writer already emits snow/ice from the sampled column flags.
        var active=current();
        return active!=null && (active.replaced.contains(feature)
                || active.proxyEnvironment && feature.feature().value().feature()==Feature.FREEZE_TOP_LAYER);
    }

    PredictionFarDecoration(ClientTerrainSampler sampler, boolean proxyEnvironment, int environmentStep) {
        this.sampler=sampler;
        anchorGround=new PredictionFarGround(sampler);
        selections=new PredictionSharedCache<>(4096,8L<<20,SelectionPage::bytes);
        rotations=new PredictionSharedCache<>(512,8L<<20,spans->64L+spans.size()*48L);
        projections=new PredictionFarProjection();
        this.proxyEnvironment=proxyEnvironment;
        this.environmentStep=environmentStep;
        context=sampler.decorationContext();
        replaced=Collections.newSetFromMap(new IdentityHashMap<>());
        cornerRules=List.of();
        biomeRules=new HashMap<>(); parsed=new IdentityHashMap<>(); densities=new IdentityHashMap<>(); templates=new IdentityHashMap<>(); audit=new ArrayList<>();
    }

    void initialize(java.util.function.BooleanSupplier current) {
        currentBuild = current;
        try {
            initializeBiomes();
        } finally {
            currentBuild = () -> true;
        }
    }

    private void initializeBiomes() {
        // Missing when this client cannot read one of the server's features. Then its biomes list no plants either.
        var registry=context.decorationAccess().registry(Registries.PLACED_FEATURE).orElse(null);
        if (registry == null) return;
        if (context.profile().dimension().equals(net.minecraft.world.level.Level.NETHER.location())) {
            nether = new PredictionNetherCanopy(context, this::checkCurrent);
            return;
        }
        var names=context.cacheBiomes();
        // Let independent features request their templates in parallel. Completed rules
        // and captured templates stay in the catalog while resources are pending.
        Set<PlacedFeature> awaiting = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int index = 0; index < names.size(); index++) {
            if (biomeRules.containsKey(index)) continue;
            checkCurrent();
            var holder=context.cacheBiomeHolder(index);
            if(holder==null)continue;
            var features=context.generatorContext().getBiomeGenerationSettings(holder).features();
            var rules = new ArrayList<Rule>();
            boolean biomePending = false;
            // Keep terrain-changing features, local modifications, ores and structures on the existing path.
            // Only the biome's visible VEGETAL_DECORATION stage is eligible for distant templates.
            int ordinal = 0;
            if(features.size()>9) for(var entry:features.get(9)) {
                int featureIndex = ordinal++;
                PlacedFeature feature=entry.value();
                List<Choice> choices=parsed.get(feature);
                if (choices == null) {
                    if (awaiting.contains(feature)) {
                        biomePending = true;
                        continue;
                    }
                    try { choices = parsePlaced(feature, 0); }
                    catch (PredictionWorkDeferred pending) {
                        awaiting.add(feature);
                        if (awaiting.size() >= MAX_PENDING_TEMPLATES_PER_PASS) throw pending;
                        biomePending = true;
                        continue;
                    }
                    // A biome source can be unready for a moment. That says nothing about the feature: try again later.
                    catch (java.util.concurrent.CancellationException | PredictionBiomeCache.LookupFailure passed) { throw passed; }
                    catch (RuntimeException unsupported) { choices = List.of(); }
                    parsed.put(feature,choices);
                    var name=registry.getKey(feature);
                    audit.add(Map.of("feature",String.valueOf(name),"replaced",!choices.isEmpty(),
                            "choices",choices.size(),"featureType",String.valueOf(BuiltInRegistries.FEATURE.getKey(feature.feature().value().feature()))));
                }
                var key = registry.getKey(feature);
                String name = key != null ? key.toString() : "inline/" + names.get(index) + "/9/" + featureIndex;
                for(var part:choices.stream().collect(java.util.stream.Collectors.partitioningBy(Choice::corner)).values()) {
                    double count=part.stream().mapToDouble(Choice::weight).sum();
                    if(count<=0)continue;
                    boolean woody=part.stream().anyMatch(c->c.models.stream().anyMatch(Template::woody));
                    rules.add(new Rule(stringHash(name),count,part,woody,chunkSlope(feature),localNoise(feature)));
                    replaced.add(feature);
                }
            }
            if (!biomePending) biomeRules.put(index, List.copyOf(rules));
        }
        if (!awaiting.isEmpty()) throw new PredictionWorkDeferred();
    }

    private PredictionFarDecoration(PredictionFarDecoration model) {
        anchorGround=model.anchorGround;
        nether=model.nether;
        sampler=model.sampler; context=model.context; proxyEnvironment=model.proxyEnvironment; environmentStep=model.environmentStep;
        replaced=model.replaced; biomeRules=model.biomeRules; parsed=model.parsed;
        // The biomes that share a feature have equal rules for it.
        var corners=new LinkedHashSet<Rule>();
        for(var rules:biomeRules.values())for(var rule:rules)if(rule.corner)corners.add(rule);
        cornerRules=List.copyOf(corners);
        densities=model.densities;
        selections=model.selections;rotations=model.rotations;projections=model.projections;
        templates=model.templates; audit=model.audit;
    }
    PredictionFarDecoration session() { return new PredictionFarDecoration(this); }

    int[] proxyRecord(int x,int z) {
        checkCurrent();
        int ax=Math.floorDiv(x,environmentStep)*environmentStep,az=Math.floorDiv(z,environmentStep)*environmentStep;
        long key=(long)ax<<32|az&0xffffffffL;
        int[] record=proxyColumns.get(key);
        if(record==null) {
            proxyInput.clear();proxyInput.putInt(ax).putInt(az);
            if (!(sampler instanceof RustTerrainSampler rust)) throw new IllegalStateException("Native environment requested for a Java sampler");
            if(RustWorldgenBackend.decorationPoints(rust.handle(),proxyInput,proxyOutput,1)!=1)throw new AssertionError("Incomplete coarse environment");
            record=new int[10];for(int i=0;i<10;i++)record[i]=proxyOutput.getInt(i*4);
            proxyColumns.put(key,record);
        }
        return record;
    }

    ClientColumnSample proxySample(int x, int z) {
        checkCurrent();
        int ax = Math.floorDiv(x, environmentStep) * environmentStep, az = Math.floorDiv(z, environmentStep) * environmentStep;
        long key = (long) ax << 32 | az & 0xffffffffL;
        var sample = javaColumns.get(key);
        if (sample == null) { sample = anchorGround.sample(ax, az, this::checkCurrent); javaColumns.put(key, sample); }
        return sample;
    }

    // A leading noise_slope reads the decoration origin before in_square moves the sites.
    // Nested selectors can have different origins and must keep their full placement.
    private static PlacementModifier chunkSlope(PlacedFeature feature) {
        var modifiers = feature.placement();
        if (modifiers.isEmpty()) return null;
        var first = modifiers.getFirst();
        return first.getClass().getName().equals("dev.worldgen.lithostitched.worldgen.placementmodifier.NoiseSlopePlacement")
                ? first : null;
    }

    private int slopeCount(PlacementModifier slope, int x, int z) {
        if (slopeContext == null) {
            var level = new PredictionTemplateStampLevel(context.profile().seed(), context, Blocks.GRASS_BLOCK.defaultBlockState(), false);
            slopeContext = new PlacementContext(level, context.generatorContext(), Optional.empty());
            slopeCounts = new IdentityHashMap<>();
        }
        // Only this build owns the placement context and the per-modifier chunk counts.
        var counts = slopeCounts.computeIfAbsent(slope, ignored -> new Long2IntOpenHashMap());
        long key = BlockPos.asLong(x & ~15, 0, z & ~15);
        int count = counts.getOrDefault(key, -1);
        if (count < 0) {
            var origin = new BlockPos(x & ~15, sampler.profile().minY(), z & ~15);
            // The prediction mixin supplies the generator's RandomState to Lithostitched itself.
            try (var positions = slope.getPositions(slopeContext, slopeContext.getLevel().getRandom(), origin)) {
                count = Math.toIntExact(positions.count());
            }
            counts.put(key, count);
        }
        return count;
    }

    // Two noise counts at the same scattered position form a spatial mask. Multiplying
    // independent averages would plant both sides of the mask across the whole biome.
    private static List<PlacementModifier> localNoise(PlacedFeature feature) {
        var modifiers = feature.placement();
        boolean scattered = false;
        for (int i = 0; i < modifiers.size(); i++) {
            var type = modifiers.get(i).getClass();
            if (type == InSquarePlacement.class) scattered = true;
            if (!scattered || type != NoiseBasedCountPlacement.class) continue;
            int end = i+1;
            while (end < modifiers.size() && modifiers.get(end).getClass() == NoiseBasedCountPlacement.class) end++;
            if (end-i >= 2) return List.copyOf(modifiers.subList(i,end));
        }
        return List.of();
    }

    private double localCount(Rule rule,int x,int z) {
        double count = rule.slope == null ? rule.count : rule.count * slopeCount(rule.slope,x,z);
        if (count > 0 && !rule.noise.isEmpty()) {
            if (noiseRandom == null) noiseRandom = RandomSource.create(0L);
            var position = new BlockPos(x,64,z);
            for (var gate : rule.noise) {
                count *= PredictionFarPlacementCount.sample(gate, noiseRandom, position);
                if (count == 0) break;
            }
        }
        return count;
    }
    private RandomSource noiseRandom;

    private List<Choice> parsePlaced(PlacedFeature feature,int depth) {
        checkCurrent();
        if(depth>12 || depth>0 && chunkSlope(feature)!=null)return List.of();
        if (depth == 0) return parsePlacedNew(feature,depth);
        var cached=nested.get(feature);
        if(cached!=null)return cached;
        var result=parsePlacedNew(feature,depth);
        nested.put(feature,result);
        return result;
    }
    private List<Choice> parsePlacedNew(PlacedFeature feature,int depth) {
        double count=1;
        boolean moved=false;
        boolean surface = false;
        PlacementModifier offset = null;
        var slope = chunkSlope(feature);
        var noise = depth == 0 ? localNoise(feature) : List.<PlacementModifier>of();
        for(var modifier:feature.placement()) {
            if (noise.contains(modifier)) {
                if (noiseRandom == null) noiseRandom = RandomSource.create(0L);
                PredictionFarPlacementCount.sample(modifier,noiseRandom,BlockPos.ZERO);
                continue;
            }
            if (modifier == slope) {
                if (context.randomStateContext() == null) return List.of();
                // Resolve the noise and hook before replacing the feature. A zero here is local.
                slopeCount(slope, 0, 0);
                continue;
            }
            if (modifier.getClass() == HeightmapPlacement.class) {
                if (offset != null) return List.of();
                surface = true;
            }
            if (modifier.getClass() == RandomOffsetPlacement.class) {
                if (!surface || offset != null || depth != 0) return List.of();
                offset = modifier;
                moved=true;
                continue;
            }
            Boolean dimensionAllowed = PredictionDimensionFilter.allows(modifier, context.profile().dimension());
            if (dimensionAllowed != null) {
                if (!dimensionAllowed) return List.of();
                continue;
            }
            String type=BuiltInRegistries.PLACEMENT_MODIFIER_TYPE.getKey(modifier.type()).getPath();
            if(type.equals("fast_poission") || type.equals("fast_poisson")) {
                moved=true;
                Double density=densities.get(modifier);
                if(density==null) {
                    var sampled=PredictionFarPlacementCount.distantDensity(modifier,context.profile().seed(),this::checkCurrent);
                    if(sampled.isEmpty())return List.of();
                    density=sampled.getAsDouble();densities.put(modifier,density);
                }
                count*=density;
            } else if(type.equals("count") || type.equals("rarity_filter") || type.equals("noise_based_count") || type.equals("noise_threshold_count")) {
                Double density=densities.get(modifier);
                if(density==null) {
                    var exact = PredictionFarPlacementCount.weightedDensity(modifier);
                    if (exact.isPresent()) density = exact.getAsDouble();
                    else {
                        int n=type.startsWith("noise_")?2048:256;
                        double sum=0;
                        var random=RandomSource.create(0x46524152554c4553L);
                        for(int i=0;i<n;i++) {
                            if((i&63)==0)checkCurrent();
                            var pos=new BlockPos((int)mix(i*0x9e3779b97f4a7c15L),64,(int)mix(i*0xc2b2ae3d27d4eb4fL));
                            sum+=PredictionFarPlacementCount.sample(modifier,random,pos);
                        }
                        density = sum / n;
                    }
                    densities.put(modifier, density);
                }
                count*=density;
            } else if(!Set.of("in_square","biome","heightmap","surface_water_depth_filter","block_predicate_filter").contains(type)) {
                return List.of();
            }
            moved|=type.equals("in_square");
        }
        // A nested selector may make many attempts on the very same block. Capture
        // the sequence on one stamp so roots and branches can see the preceding trunk.
        // Only a rooted tree qualifies. Independent scattered children keep their rules.
        if (depth > 0 && count > 1 && !moved && feature.feature().value().config() instanceof SimpleRandomFeatureConfiguration
                && repeatedAtOrigin(feature)) {
            var models = capture(feature.feature().value(),feature);
            return models.isEmpty() ? List.of() : List.of(new Choice(feature.feature().value(),1,models,true));
        }
        var result=parseConfigured(feature.feature().value(),depth+1);
        if (offset != null) {
            // Only approximate a patch of ground cover. Offset trees, submerged
            // plants and complex features must keep their original placement.
            if (result.isEmpty() || result.stream().flatMap(c -> c.models.stream())
                    .anyMatch(model -> model.woody || model.height > 2 || !model.spans.isEmpty() || model.roots.isEmpty())) return List.of();
            double fraction = PredictionFarPlacementCount.groundFraction(feature, offset, this::checkCurrent);
            if (fraction == 0) return List.of();
            count *= fraction;
        }
        double rate=count;
        boolean stays=!moved;
        return result.stream().map(c->new Choice(c.feature,c.weight*rate,c.models,c.corner && stays)).toList();
    }

    private List<Choice> parseConfigured(ConfiguredFeature<?,?> feature,int depth) {
        if(depth>12)return List.of();
        var out=new ArrayList<Choice>();
        if(feature.config() instanceof RandomFeatureConfiguration c) {
            double remaining=1;
            for(var child:c.features) {
                var choices=parsePlaced(child.feature.value(),depth+1);
                if(choices.isEmpty())return List.of();
                double weight=remaining*child.chance;
                for(var choice:choices)out.add(new Choice(choice.feature,choice.weight*weight,choice.models,choice.corner));
                remaining*=1-child.chance;
            }
            var choices=parsePlaced(c.defaultFeature.value(),depth+1);
            if(choices.isEmpty())return List.of();
            for(var choice:choices)out.add(new Choice(choice.feature,choice.weight*remaining,choice.models,choice.corner));
            return out;
        }
        if(feature.config() instanceof SimpleRandomFeatureConfiguration c) {
            for(var child:c.features) {
                var choices=parsePlaced(child.value(),depth+1);
                if(choices.isEmpty())return List.of();
                for(var choice:choices)out.add(new Choice(choice.feature,choice.weight/c.features.size(),choice.models,choice.corner));
            }
            return out;
        }
        if(feature.config() instanceof RandomBooleanFeatureConfiguration c) {
            for(var child:List.of(c.featureTrue,c.featureFalse)) {
                var choices=parsePlaced(child.value(),depth+1);
                if(choices.isEmpty())return List.of();
                for(var choice:choices)out.add(new Choice(choice.feature,choice.weight*.5,choice.models,choice.corner));
            }
            return out;
        }
        var weighted=LithostitchedWeightedSelector.branches(feature.config());
        if(weighted!=null) {
            for(var branch:weighted) {
                var choices=parsePlaced(branch.feature(),depth+1);
                // Without templates of every tree the group keeps its three samples below, which can lack some of them.
                if(choices.isEmpty()){out.clear();break;}
                for(var choice:choices)out.add(new Choice(choice.feature,choice.weight*branch.share(),choice.models,choice.corner));
            }
            if(!out.isEmpty())return out;
        }
        List<Template> models=templates.computeIfAbsent(feature,this::capture);
        return models.isEmpty()?List.of():List.of(new Choice(feature,1,models,true));
    }

    private static boolean repeatedAtOrigin(PlacedFeature feature) {
        int counts = 0;
        for (var modifier : feature.placement()) {
            if (modifier.getClass() == CountPlacement.class) counts++;
            else if (modifier.getClass() != BlockPredicateFilter.class) return false;
        }
        return counts == 1 && hasRootTree(feature,0);
    }

    // Leave ordinary patch selectors and independently scattered trees on their
    // original paths. Only branches that can put a trunk at this position count.
    private static boolean hasRootTree(PlacedFeature feature,int depth) {
        if (depth > 6) return false;
        for (var modifier : feature.placement()) {
            var type = modifier.getClass();
            if (type != CountPlacement.class && type != BlockPredicateFilter.class && type != RarityFilter.class)
                return false;
        }
        var configured = feature.feature().value();
        if (configured.feature() == Feature.TREE) return true;
        if (configured.config() instanceof SimpleRandomFeatureConfiguration selector)
            for (var child : selector.features) if (hasRootTree(child.value(),depth+1)) return true;
        return false;
    }

    private List<Template> capture(ConfiguredFeature<?,?> feature) {
        return capture(feature,null);
    }

    private List<Template> capture(ConfiguredFeature<?,?> feature, PlacedFeature repeated) {
        var featureId = BuiltInRegistries.FEATURE.getKey(feature.feature());
        boolean nbtTree = featureId != null && featureId.getNamespace().equals("ohthetreesyoullgrow");
        var results=new ArrayList<Template>();
        // Branch counts vary widely. Sample more of this inexpensive feature once per world.
        boolean chorus = feature.feature() == Feature.CHORUS_PLANT;
        for(int variant=0;variant<(chorus ? 16 : 3);variant++) {
            checkCurrent();
            templateAttempts++;
            long seed=mix(0x4652415254454d50L+variant);
            var soils=new LinkedHashSet<GroundCondition>();
            // ChorusPlantFeature reads the block directly, bypassing isStateAtPosition.
            if (chorus) soils.add(END_STONE);
            var level=new PredictionTemplateStampLevel(seed,context,(chorus ? Blocks.END_STONE : Blocks.GRASS_BLOCK).defaultBlockState(),nbtTree) {
                @Override public net.minecraft.resources.ResourceLocation predictionDimension() { return context.profile().dimension(); }
                @Override public boolean isStateAtPosition(BlockPos p,java.util.function.Predicate<BlockState> predicate) {
                    boolean result=super.isStateAtPosition(p,predicate);
                    if(p.getY()==GROUND_Y-1 && !placed().containsKey(p) && !GroundCondition.replacingSoil())soils.add(new GroundCondition(predicate,result));
                    return result;
                }
                int writes;
                @Override public boolean setBlock(BlockPos p,BlockState state,int flags,int recursion) {
                    if((writes&255)==0)checkCurrent();
                    if(++writes>32768 || Math.abs(p.getX())>24 || Math.abs(p.getZ())>24 || p.getY()<GROUND_Y-8 || p.getY()>GROUND_Y+96)
                        throw new UnsupportedOperationException("template capture bounds");
                    return super.setBlock(p,state,flags,recursion);
                }
            };
            try {
                boolean success = repeated != null
                        ? repeated.place(level,context.generatorContext(),RandomSource.create(seed),new BlockPos(0,64,0))
                        : PredictionConfiguredFeaturePlacement.place(feature,level,
                        context.generatorContext(),RandomSource.create(seed),new BlockPos(0,64,0));
                var cells=level.placed().entrySet().stream()
                        .filter(e->!e.getValue().isAir() && e.getKey().getY()>=64 && PredictionVegetation.renderable(e.getValue()))
                        .map(e->new Cell(e.getKey().getX(),e.getKey().getY()-64,e.getKey().getZ(),e.getValue()))
                        .sorted(Comparator.comparingInt(Cell::z).thenComparingInt(Cell::x).thenComparingInt(Cell::y)).toList();
                if(!success || cells.isEmpty() || repeated != null && cells.stream().noneMatch(c ->
                        c.x == 0 && c.y == 0 && c.z == 0 && PredictionPlantSupport.trunk(c.state))) {
                    templateFailures++;
                    continue;
                }
                var spans=new ArrayList<Span>();
                for(Cell cell:cells) {
                    if(!spans.isEmpty()) {
                        var old=spans.getLast();
                        if(old.x==cell.x && old.z==cell.z && old.top==cell.y && old.state==cell.state) {
                            spans.set(spans.size()-1,new Span(old.x,old.z,old.bottom,cell.y+1,old.state));continue;
                        }
                    }
                    spans.add(new Span(cell.x,cell.z,cell.y,cell.y+1,cell.state));
                }
                // Fruit trees can use custom LeavesBlock variants without an explicit leaves tag.
                boolean woody=cells.stream().anyMatch(c -> c.state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock
                        || c.state.is(BlockTags.LOGS) || c.state.is(BlockTags.LEAVES));
                results.add(new Template(List.copyOf(spans),cells.stream().mapToInt(Cell::y).max().orElse(0)+1,woody,Set.copyOf(soils)));
            } catch(java.util.concurrent.CancellationException | PredictionWorkDeferred | PredictionBiomeCache.LookupFailure passed) {
                throw passed;
            } catch(RuntimeException unsupported) { templateFailures++; }
        }
        // A failed flat-world capture must not permanently cache an empty highland.
        if (results.isEmpty() && feature.feature() == Feature.CHORUS_PLANT) {
            results.add(new Template(List.of(new Span(0,0,0,4,Blocks.CHORUS_PLANT.defaultBlockState()),
                    new Span(0,0,4,5,Blocks.CHORUS_FLOWER.defaultBlockState())),5,false,Set.of(END_STONE)));
        }
        return List.copyOf(results);
    }

    void reset() {
        woodyCount=anchors=selected=accepted=anchorSamples=emitted=tinyOmitted=0;
        acceptedByBiome.clear();groundByBiome.clear();
    }

    private SelectionPage sharedSelection(long key,int gx,int gz,long mask) {
        // Keep the full page for dense requests and order-sensitive compatibility samplers.
        boolean sparse = Long.bitCount(mask) <= 40 && sampler instanceof RustTerrainSampler rust
                && rust.independentDisplayPoints();
        if (sparse) {
            var full = selections.peek(new SelectionKey(key,-1L));
            if (full != null) return full;
        }
        long requested = sparse ? mask : -1L;
        return selections.get(new SelectionKey(key,requested),()->selectPage(gx,gz,requested),this::checkCurrent);
    }

    private SelectionPage selectPage(int gx,int gz,long mask) {
        var cells=new SelectionCell[64];long bytes=64+64*40;
        var buffer=new SelectionBuffer();
        var edge = previewGround == null && anchorGrid == null && mask != -1L ? anchorGround.edge(gx,gz,mask,this::checkCurrent) : null;
        if (anchorGrid != null) {
            anchorGrid.clear();
            for (long bits = mask; bits != 0; bits &= bits - 1) {
                int i = Long.numberOfTrailingZeros(bits), x = gx + i%8, z = gz + i/8;
                long root = anchorGround.root(x,z);
                anchorGrid.request(anchorGround.x(x,root), anchorGround.z(z,root));
            }
            anchorGrid.flush();
        }
        for(long bits=mask;bits!=0;bits&=bits-1) {
            int i=Long.numberOfTrailingZeros(bits);
            checkCurrent();int cx=gx+i%8,cz=gz+i/8;
            long root=anchorGround.root(cx,cz);
            int anchorX=anchorGround.x(cx,root),anchorZ=anchorGround.z(cz,root);
            int biome=select(cx,cz,root,anchorX,anchorZ,buffer,1,edge == null ? null : edge[i]);
            cells[i]=new SelectionCell(biome,buffer.selected,List.copyOf(buffer.sites));
            bytes+=buffer.sites.size()*64L;
        }
        return new SelectionPage(cells,bytes);
    }

    private static boolean supportsSoil(Template model,BlockState soil) {
        for(var predicate:model.soils)if(!predicate.matches(soil))return false;
        return true;
    }

    // Session-local scratch. Only tile-independent choices may enter the cross-LOD selection cache.
    private static final class SelectionBuffer {
        final ArrayList<Anchor> sites=new ArrayList<>();
        int selected;
    }

    private int select(int cx,int cz,long root,int anchorX,int anchorZ,SelectionBuffer buffer,int outputStep,ClientColumnSample supplied) {
        buffer.sites.clear();
        var ground = supplied != null ? supplied : anchorGrid != null ? anchorGrid.get(anchorX,anchorZ)
                : previewGround==null ? anchorGround.at(cx,cz,this::checkCurrent) : previewGround.sample(anchorX,anchorZ);
        if (previewGround==null) anchorSamples++;
        int biome=ground.biomeIndex();
        int chosen=0;
        if(ground.hasSurface() && !ground.hasFluid())for(var rule:biomeRules.getOrDefault(biome,List.of())) {
            // Each rule owns its random stream. A discarded rule cannot shift another tree.
            if(rule.corner || rule.omitted(outputStep))continue;
            long cellHash=mix(root^rule.salt);
            // The slope multiplies the whole selector; relative choice weights stay unchanged.
            double count = localCount(rule,anchorX,anchorZ);
            int candidates=densityPlacements(count*25.0/256.0,cellHash);
            for(int candidate=0;candidate<candidates;candidate++) {
                checkCurrent();long hash=candidate==0?cellHash:mix(cellHash^candidate*0x632be59bd9b4e019L);
                int x=candidate==0?anchorX:cx*5+(int)Long.remainderUnsigned(mix(hash^11),5)-2;
                int z=candidate==0?anchorZ:cz*5+(int)Long.remainderUnsigned(mix(hash^17),5)-2;
                if (candidate != 0 && !rule.noise.isEmpty() && localCount(rule,x,z) == 0) continue;
                var support=candidate==0?ground:previewGround==null ? anchorGround.sample(x,z,this::checkCurrent) : previewGround.sample(x,z);
                if(candidate!=0 && previewGround==null)anchorSamples++;
                if(!support.hasSurface() || support.hasFluid()
                        || support.biomeIndex()!=biome && !biomeRules.getOrDefault(support.biomeIndex(),List.of()).contains(rule))continue;
                chosen++;
                plant(rule,x,z,support,hash,buffer,outputStep);
            }
        }
        if(holdsChunkCorner(cx,cz))chosen+=selectCorner(chunkCorner(cx),chunkCorner(cz),root,buffer,outputStep);
        buffer.selected=chosen;
        return biome;
    }

    /** The only block coordinate in this 5-block cell that can be the first one of a chunk. */
    private static int chunkCorner(int cell) { return Math.floorDiv(cell*5+2,16)*16; }

    private boolean holdsChunkCorner(int cx,int cz) {
        return !cornerRules.isEmpty() && chunkCorner(cx)>=cx*5-2 && chunkCorner(cz)>=cz*5-2;
    }

    private int selectCorner(int x,int z,long root,SelectionBuffer buffer,int outputStep) {
        ClientColumnSample support=null;
        int chosen=0;
        for(var rule:cornerRules) {
            if(rule.omitted(outputStep))continue;
            checkCurrent();
            long hash=mix(root^rule.salt);
            // Repeated attempts meet at the same block, where one plant stands at most.
            double count = rule.slope == null ? rule.count : rule.count * slopeCount(rule.slope, x, z);
            if(densityPlacements(Math.min(1,count),hash)==0)continue;
            if(support==null) {
                support=previewGround==null ? anchorGround.sample(x,z,this::checkCurrent) : previewGround.sample(x,z);
                if(previewGround==null)anchorSamples++;
                if(!support.hasSurface() || support.hasFluid())return chosen;
            }
            if(!biomeRules.getOrDefault(support.biomeIndex(),List.of()).contains(rule))continue;
            chosen++;
            plant(rule,x,z,support,hash,buffer,outputStep);
        }
        return chosen;
    }

    private static void plant(Rule rule,int x,int z,ClientColumnSample support,long hash,SelectionBuffer buffer,int outputStep) {
        double value=unit(mix(hash^23))*rule.count;
        Choice choice=rule.choices.getLast();
        for(var c:rule.choices){value-=c.weight;if(value<0){choice=c;break;}}
        var model=choice.models.get((int)Long.remainderUnsigned(mix(hash^31),choice.models.size()));
        if ((outputStep >= 4 && model.height <= 2 && !model.woody)
                || (outputStep > 1 && model.spans.isEmpty())) return;
        if (model.terrestrial || (!model.spans.isEmpty() && !model.soils.isEmpty())) {
            var soil = BuiltInRegistries.BLOCK.byId(support.topBlockIndex()).defaultBlockState();
            if (model.terrestrial && (support.ice() || !PredictionPlantSupport.treeSoil(soil))) return;
            if (!supportsSoil(model,soil)) return;
        }
        buffer.sites.add(new Anchor(x,support.surfaceY(),z,hash,model,support.biomeIndex()));
    }
    private List<Span> rotated(Template model,int rotation) {
        if(rotation==0)return model.spans;
        return rotations.get(new RotationKey(model,rotation),()->{
            var result=new ArrayList<Span>(model.spans.size());
            for(var s:model.spans) {
                int x=s.x,z=s.z;
                if(rotation==1){x=-s.z;z=s.x;}else if(rotation==2){x=-s.x;z=-s.z;}else{x=s.z;z=-s.x;}
                result.add(new Span(x,z,s.bottom,s.top,s.state.rotate(net.minecraft.world.level.block.Rotation.values()[rotation])));
            }
            return List.copyOf(result);
        },this::checkCurrent);
    }

    Result generate(int bx,int bz,int span,int step,boolean coarse) {
        return generate(bx, bz, span, step, coarse, true);
    }

    Result generate(int bx,int bz,int span,int step,boolean coarse,boolean reuseProjection) {
        return generate(bx,bz,span,step,coarse,reuseProjection,true);
    }

    Result generateForDisplay(int bx,int bz,int span,int step) {
        if (nether != null) return new Result(nether.generate(displayGround, captured, this::checkCurrent), List.of());
        return generate(bx,bz,span,step,true,true,false);
    }

    private Result generate(int bx,int bz,int span,int step,boolean coarse,boolean reuseProjection,boolean auditSites) {
        reset();
        var previewSites=previewGround!=null && !auditSites ? new SelectionBuffer() : null;
        var projection = coarse && reuseProjection && PredictionFarProjection.aligned(bx, bz, span, step)
                ? projections.new Build(bx, bz, span, step, displayGround, captured, this::checkCurrent) : null;
        var boxes=new PredictionVoxyBoxes.Builder();
        var coarseVoxels=coarse && projection == null?new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<Votes>():null;
        var sites=new ArrayList<Anchor>();
        var cover = step == 1 && displayGround != null && displayGround.step() == 1
                ? new PredictionGroundCover(displayGround, captured) : null;
        // Fixed 5-block world grid, including template radius on all sides. Coordinates never depend on target LOD.
        int minX=Math.floorDiv(bx-26,5),maxX=Math.floorDiv(bx+span+25,5);
        int minZ=Math.floorDiv(bz-26,5),maxZ=Math.floorDiv(bz+span+25,5);
        int firstPageX = Math.floorDiv(minX,8);
        var strip = new SelectionPage[Math.floorDiv(maxX,8)-firstPageX+1];
        int stripZ = Integer.MIN_VALUE;
        for(int gz=minZ;gz<=maxZ;gz++)for(int gx=minX;gx<=maxX;gx++) {
            checkCurrent(); anchors++;
            int anchorX,anchorZ;
            long root;
            if (gpuCandidates != null && span == GpuPlantQueue.SPAN) {
                int bits=gpuCandidates[(gz-minZ)*GpuPlantQueue.SIDE+gx-minX];
                boolean corner=(bits&GpuPlantQueue.CORNER)!=0 && !cornerRules.isEmpty();
                if (!corner && (bits&GpuPlantQueue.OUTSIDE)!=0) continue;
                int offset=bits&31;
                anchorX=gx*5+offset%5-2;
                anchorZ=gz*5+offset/5-2;
                if (!corner && isCaptured(anchorX,anchorZ)) continue;
                root=anchorGround.root(gx,gz);
            } else {
                root=anchorGround.root(gx,gz);
                anchorX=anchorGround.x(gx,root);
                anchorZ=anchorGround.z(gz,root);
                // A chunk corner can lie in another chunk than the anchor of its cell.
                if ((!PredictionDecorationRange.placementPoint(anchorX,anchorZ) || isCaptured(anchorX,anchorZ))
                        && !holdsChunkCorner(gx,gz)) continue;
            }
            List<Anchor> candidates;
            int biomeIndex;
            if(previewSites!=null) {
                // Tile-local preview pages cannot be reused. Visit only live cells and reuse one buffer.
                biomeIndex=select(gx,gz,root,anchorX,anchorZ,previewSites,step,null);
                candidates=previewSites.sites;
            } else {
                int px=Math.floorDiv(gx,8),pz=Math.floorDiv(gz,8);
                if (pz != stripZ) {
                    Arrays.fill(strip,null);
                    stripZ = pz;
                }
                int index = px-firstPageX;
                var page = strip[index];
                if (page == null) {
                    long mask = PredictionAnchorGrid.mask(px*8,pz*8,minX,minZ,maxX,maxZ);
                    // Display heights can be interpolated. Keep tile-dependent choices local.
                    long key = ((long) px << 32) | (pz & 0xffffffffL);
                    page = previewGround!=null || anchorGrid!=null ? selectPage(px*8,pz*8,mask)
                            : sharedSelection(key,px*8,pz*8,mask);
                    strip[index] = page;
                }
                var selection=page.cells[Math.floorMod(gz,8)*8+Math.floorMod(gx,8)];
                biomeIndex=selection.biome;
                selected+=selection.selected;
                candidates=selection.sites;
            }
            if (biomeIndex<0) continue;
            String biome=auditSites ? sampler.cacheBiomes().get(biomeIndex) : null;
            if(auditSites)groundByBiome.merge(biome,1L,Long::sum);
            for(int i=0;i<candidates.size();i++) {
                var site=candidates.get(i);
                int x=site.x,z=site.z;
                if(!PredictionDecorationRange.placementPoint(x,z) || isCaptured(x,z))continue;
                var model=site.model;
                // Shared sites are independent of the current display tile. Recheck here
                // before either projection path emits any part of the tree, including its crown.
                if (model.terrestrial && PredictionPlantSupport.blocked(displayGround,x,z)) continue;
                if(coarse && step>=4 && model.height<=2 && !model.woody){tinyOmitted++;continue;}
                accepted++;
                if(model.woody) {
                    woodyCount++;
                    if(auditSites)acceptedByBiome.merge(biome,1L,Long::sum);
                }
                int rotation=(int)mix(site.id^41)&3;
                if(auditSites)sites.add(site);
                if (cover != null && !model.roots.isEmpty())
                    cover.scatter(site, rotation, sampler.cacheBiomes().get(site.biome));
                if (model.spans.isEmpty()) continue;
                if (displayGround != null && model.soils.contains(END_STONE)) {
                    chorus(boxes, site, rotation, step);
                    continue;
                }
                if (projection != null) {
                    projection.add(site, rotation, () -> rotated(model, rotation));
                    continue;
                }
                for(var s:rotated(model,rotation)) {
                    int wx=x+s.x,wz=z+s.z;
                    int localX=wx-bx,localZ=wz-bz;
                    if(localX<0||localZ<0||localX>=span||localZ>=span || isCaptured(wx,wz))continue;
                    // Accumulate real coverage; a thin leaf edge must not automatically fill a coarse cell.
                    int sx=coarse?Math.floorDiv(localX,step)*step:localX;
                    int sz=coarse?Math.floorDiv(localZ,step)*step:localZ;
                    int width=coarse?step:1;
                    BlockState rotated=s.state;
                    int bottom=site.y+s.bottom,top=site.y+s.top;
                    if(displayGround!=null && s.bottom==0 && s.state.is(BlockTags.LOGS)) {
                        int cellX=Math.min(displayGround.axis()-1,localX/displayGround.step());
                        int cellZ=Math.min(displayGround.axis()-1,localZ/displayGround.step());
                        int support=solidTop(displayGround.columns()[cellZ*displayGround.axis()+cellX]);
                        // Only bridge to the visible surface, never an underground material boundary.
                        if(support!=Integer.MIN_VALUE && bottom-support<=step)
                            bottom=Math.min(bottom,support);
                    }
                    if(coarse) {
                        for(int y=Math.floorDiv(bottom,step)*step;y<top;y+=step) {
                            long key=BlockPos.asLong(sx,y,sz);
                            var votes=coarseVoxels.get(key);
                            if(votes==null){votes=new Votes(step);coarseVoxels.put(key,votes);}
                            votes.add(rotated,localX-sx,localZ-sz,Math.max(y,bottom)-y,Math.min(y+step,top)-y);
                        }
                    } else boxes.add(sx,bottom,sz,Math.min(span,sx+width),top,Math.min(span,sz+width),rotated);
                    emitted++;
                }
            }
        }
        var projected = projection != null ? projection.finish()
                : coarse ? packVotes(coarseVoxels, span, step) : boxes.build();
        if (projection != null) emitted = projection.emitted;
        if (coarse && boxes.size() != 0) {
            boxes.addAll(projected);
            projected = boxes.build();
        }
        if (cover != null) projected = cover.finish(projected);
        return new Result(projected,List.copyOf(sites));
    }

    // Thin branches must not expand into whole 16-block cubes or inherit a clamped halo root.
    private void chorus(PredictionVoxyBoxes.Builder boxes, Anchor site, int rotation, int step) {
        var tile = displayGround;
        int x = site.x - tile.baseX(), z = site.z - tile.baseZ();
        if (x < 0 || z < 0 || x >= tile.span() || z >= tile.span()) return;
        var root = tile.columns()[z / tile.step() * tile.axis() + x / tile.step()];
        if (root.cityGround() || !root.biome().equals(sampler.cacheBiomes().get(site.biome))) return;
        int y = site.y;
        boolean supported = false;
        for (var run : root.runs()) {
            if (run.top() > y && !run.state().isAir()) return;
            if (run.top() == y && run.state().is(Blocks.END_STONE)) supported = true;
        }
        if (!supported || y + site.model.height > context.profile().minY() + context.profile().height()) return;
        boolean compact = step >= 8;
        var spans = compact ? site.model.spans : rotated(site.model, rotation);
        if (!compact) for (var s : spans) {
            int dx=x+s.x, dz=z+s.z;
            if (dx<0 || dz<0 || dx>=tile.span() || dz>=tile.span() || isCaptured(site.x+s.x,site.z+s.z)) {
                compact = true;
                break;
            }
            var column = tile.columns()[dz / tile.step() * tile.axis() + dx / tile.step()];
            if (column.cityGround()) { compact=true; break; }
            for (var run : column.runs())
                if (!run.state().isAir() && run.bottom()<y+s.top && run.top()>y+s.bottom) { compact=true; break; }
            if (compact) break;
        }
        if (compact) {
            int top = y + site.model.height;
            if (top>y+1) boxes.add(x,y,z,x+1,top-1,z+1,Blocks.CHORUS_PLANT.defaultBlockState()
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.UP, true)
                    .setValue(net.minecraft.world.level.block.state.properties.BlockStateProperties.DOWN, true));
            boxes.add(x,top-1,z,x+1,top,z+1,Blocks.CHORUS_FLOWER.defaultBlockState());
        } else for (var s : spans)
            boxes.add(x+s.x,y+s.bottom,z+s.z,x+s.x+1,y+s.top,z+s.z+1,s.state);
    }

    static int solidTop(PredictionVoxySource.Column column) {
        int support = Integer.MIN_VALUE;
        for (var run : column.runs())
            if (!run.state().isAir() && run.state().getFluidState().isEmpty())
                support = Math.max(support, run.top());
        return support;
    }

    static PredictionVoxyBoxes packVotes(
            it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<? extends MaterialVotes> votes,
            int span, int step) {
        return packStates(votes.keySet().toLongArray(), p -> votes.get(p).winner(), span, step);
    }

    static PredictionVoxyBoxes packStates(long[] keys, java.util.function.LongFunction<BlockState> stateAt,
                                          int span, int step) {
        var boxes = new PredictionVoxyBoxes.Builder();
        Arrays.sort(keys);
        for (int i = 0; i < keys.length;) {
            long p = keys[i++];
            int x = BlockPos.getX(p), z = BlockPos.getZ(p), bottom = BlockPos.getY(p), top = bottom + step;
            BlockState state = stateAt.apply(p);
            if (state.isAir()) continue;
            while (i < keys.length && BlockPos.getX(keys[i]) == x && BlockPos.getZ(keys[i]) == z
                    && BlockPos.getY(keys[i]) == top && stateAt.apply(keys[i]) == state) {
                top += step;
                i++;
            }
            boxes.add(x, bottom, z, Math.min(span, x + step), top, Math.min(span, z + step), state);
        }
        return boxes.build();
    }

    Map<String,Object> stats() {
        return Map.ofEntries(Map.entry("anchors",anchors),Map.entry("selected",selected),Map.entry("accepted",accepted),
                Map.entry("anchorSamples",anchorSamples),Map.entry("rawSpans",emitted),Map.entry("tinyOmitted",tinyOmitted),
                Map.entry("woodyByBiome",Map.copyOf(acceptedByBiome)),Map.entry("groundByBiome",Map.copyOf(groundByBiome)),
                Map.entry("selectionCache",selections.statistics()),Map.entry("rotationCache",rotations.statistics()),
                Map.entry("projectionCache",projections.statistics()));
    }
    Map<String,Object> initialization() {
        return Map.of("biomes",nether == null ? biomeRules.size() : nether.biomeCount(),"replacedFeatures",replaced.size(),"parsedFeatures",parsed.size(),
                "templateAttempts",templateAttempts,"templateFailures",templateFailures,
                "templates",templates.values().stream().mapToInt(List::size).sum(),"features",audit);
    }
    /** Stable stochastic rounding preserves expected biome density above one placement per grid cell. */
    static int densityPlacements(double expected,long hash) {
        int whole=(int)Math.floor(expected);
        return whole+(unit(hash)<expected-whole?1:0);
    }
    static long mix(long h) { h=(h^(h>>>30))*0xbf58476d1ce4e5b9L;h=(h^(h>>>27))*0x94d049bb133111ebL;return h^(h>>>31); }
    static double unit(long h) { return (h>>>11)*0x1.0p-53; }
    static long stringHash(String s) { long h=0xcbf29ce484222325L;for(int i=0;i<s.length();i++)h=(h^s.charAt(i))*0x100000001b3L;return mix(h); }
}
