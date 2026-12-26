package dev.xantha.vss.client.prediction;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.common.worldgen.FreeTerraForgedRuntime;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.common.worldgen.BlueprintSnapshotEncoding;
import dev.xantha.vss.common.worldgen.WorldgenFeatureSteps;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseSettings;
import net.minecraft.world.level.levelgen.RandomState;

/** Reconstructs Minecraft noise generators from the VSS Codec snapshot. */
final class ClientWorldgenProfileDecoder {
    private static final Gson GSON = new Gson();

    private ClientWorldgenProfileDecoder() {
    }

    static Map<ResourceKey<Level>, ClientTerrainSampler> decode(
            WorldgenProfileS2CPayload payload,
            RegistryAccess clientRegistries) throws IOException {
        Map<ResourceKey<Level>, ClientTerrainSampler> samplers = new LinkedHashMap<>();
        try {
            decode(payload, clientRegistries, null, () -> true, samplers::put);
            return samplers;
        } catch (IOException | RuntimeException | Error failure) {
            samplers.values().forEach(PredictionResources::releaseSampler);
            throw failure;
        }
    }

    /** Each successful callback takes ownership immediately; later dimensions cannot delay it. */
    static void decode(WorldgenProfileS2CPayload payload, RegistryAccess clientRegistries,
            ResourceKey<Level> preferred, java.util.function.BooleanSupplier active,
            java.util.function.BiConsumer<ResourceKey<Level>, ClientTerrainSampler> ready) throws IOException {
        try (Session session = prepare(payload, clientRegistries, active)) {
            for (DimensionProfile profile : orderedDimensions(payload.dimensions(), preferred))
                session.decode(profile.levelKey(), active, ready);
        }
    }

    static Session prepare(WorldgenProfileS2CPayload payload, RegistryAccess clientRegistries,
            java.util.function.BooleanSupplier active) throws IOException {
        return prepare(payload, clientRegistries, active, null);
    }
    static Session prepare(WorldgenProfileS2CPayload payload, RegistryAccess clientRegistries,
            java.util.function.BooleanSupplier active, RustWorldgenDocument.SharedInputs inputs) throws IOException {
        checkActive(active);
        var timing = new PredictionInitializationTiming("registries");
        byte[] registryJson = LodByteCompression.decompress(
                payload.registries(),
                payload.registriesCompression(),
                payload.registriesRawSize(),
                WorldgenProfileS2CPayload.MAX_REGISTRIES_RAW_BYTES);
        JsonObject registryRoot = parse(registryJson);
        timing.mark("decompressAndParse");
        ClientWorldgenRegistries registries;
        try {
            registries = ClientWorldgenRegistries.decode(registryRoot, clientRegistries);
            // Lithostitched binds shared configs to the server world seed, not
            // individual dimension seeds. RandomState does not perform this step.
            registries.bindWorldSeed(payload.seed());
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException exception) {
            VSSLogger.warn("VSS worldgen registry snapshot could not be reconstructed; "
                    + "prediction disabled; real Voxy LOD remains available", exception);
            throw new IOException("Worldgen registries unavailable", exception);
        }
        timing.mark("decodeAndBind");
        timing.finish();
        checkActive(active);
        if (registries.templates().has("_vss_catalog")) {
            synchronized (PredictionTemplateRepository.class) {
                checkActive(active);
                PredictionTemplateRepository.open(registries.templates());
            }
        }
        // Templates belong to the Java surface stage. Avoid parsing/copying
        // several MiB of Base64 building data into every native terrain graph.
        registryRoot.remove("structure_templates");
        return new Session(payload, clientRegistries, registryRoot, registries, inputs,
                () -> {
                    try {
                        byte[] legacyJson = LodByteCompression.decompress(payload.registries(), payload.registriesCompression(),
                                payload.registriesRawSize(), WorldgenProfileS2CPayload.MAX_REGISTRIES_RAW_BYTES);
                        return dev.xantha.vss.common.worldgen.WorldgenJson.sha256(parse(legacyJson));
                    } catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
                });
    }

    /** Registry/compact-palette inputs belong to one accepted profile, never to a global cache. */
    static final class Session implements AutoCloseable {
        private final WorldgenProfileS2CPayload payload;
        private final RegistryAccess clientRegistries;
        private final JsonObject registryRoot;
        private java.util.function.Supplier<String> legacyRegistryHash;
        private final ClientWorldgenRegistries registries;
        private final RustWorldgenDocument.SharedInputs shared;
        private final boolean ownsInputs;
        private boolean closed;
        Session(WorldgenProfileS2CPayload payload, RegistryAccess clientRegistries,
                JsonObject registryRoot, ClientWorldgenRegistries registries, RustWorldgenDocument.SharedInputs inputs,
                java.util.function.Supplier<String> legacyRegistryHash) {
            this.payload = payload; this.clientRegistries = clientRegistries;
            this.registryRoot = registryRoot; this.registries = registries;
            this.legacyRegistryHash = legacyRegistryHash;
            ownsInputs = inputs == null;
            shared = ownsInputs ? new RustWorldgenDocument.SharedInputs() : inputs;
        }
        void decode(ResourceKey<Level> dimension, java.util.function.BooleanSupplier active,
                java.util.function.BiConsumer<ResourceKey<Level>, ClientTerrainSampler> ready) throws IOException {
            decode(dimension, active, ready, null);
        }
        void decode(ResourceKey<Level> dimension, java.util.function.BooleanSupplier active,
                java.util.function.BiConsumer<ResourceKey<Level>, ClientTerrainSampler> ready,
                java.util.function.BiConsumer<ResourceKey<Level>, ClientTerrainSampler> cacheReady) throws IOException {
            if (closed) throw new java.util.concurrent.CancellationException("Closed profile session");
            for (DimensionProfile profile : payload.dimensions().stream().filter(p -> p.levelKey().equals(dimension)).toList()) {
                checkActive(active);
                var dimensionTiming = new PredictionInitializationTiming(profile.dimension().toString());
                try {
                    JsonObject generatorRoot = profile.generatorData().length == 0 ? null : parse(LodByteCompression.decompress(
                            profile.generatorData(), profile.generatorCompression(), profile.generatorRawSize(),
                            WorldgenProfileS2CPayload.MAX_GENERATOR_RAW_BYTES));
                    if (generatorRoot != null && generatorRoot.has("vss_blueprint")) {
                        var section = generatorRoot.getAsJsonObject("vss_blueprint");
                        if (BlueprintSnapshotEncoding.packed(section))
                            generatorRoot.add("vss_blueprint", BlueprintSnapshotEncoding.unpack(section));
                    }
                    // The two publication phases share one frozen, normalized cache view.
                    var cacheSnapshot = new PredictionBackendSelection.Snapshot(generatorRoot,
                            generatorRoot == null || generatorRoot.has("vss_biome_chain") ? registryRoot
                                    : dev.xantha.vss.common.worldgen.WorldgenRegistryTags.cacheView(registryRoot));
                    java.util.function.Supplier<String> legacyIdentity = () -> PredictionCacheMigration.contentHash(
                            payload.formatVersion(), payload.seed(), profile, legacyRegistryHash.get(), generatorRoot);
                    if (generatorRoot != null) {
                        var plan = dev.xantha.vss.common.worldgen.TerrainPredictionPlan.read(generatorRoot);
                        if (plan.kind() == dev.xantha.vss.common.worldgen.TerrainPredictionPlan.Kind.LOD_SOURCE) {
                            ClientTerrainSampler lod = PredictionLodBackends.open(new PredictionLodContext(
                                    profile, plan, generatorRoot, registries, clientRegistries));
                            publish(profile, lod, generatorRoot, registryRoot, cacheSnapshot, legacyIdentity, active, ready);
                            dimensionTiming.finish();
                            continue;
                        }
                        if (plan.kind() == dev.xantha.vss.common.worldgen.TerrainPredictionPlan.Kind.FLAT_LAYERS) {
                            if (!plan.backend().equals("vss:flat_layers") || plan.revision() != 1)
                                throw new IllegalArgumentException("Unsupported flat terrain contract");
                            var flat = new PredictionFlatTerrainSampler(profile, generatorRoot, registries);
                            publish(profile, flat, generatorRoot, registryRoot, cacheSnapshot, legacyIdentity, active, ready);
                            dimensionTiming.finish();
                            continue;
                        }
                    }
                    java.util.Optional<ClientTerrainSampler> custom = PredictionTerrainBackends.open(
                            profile, profile.seed(), clientRegistries, registries, shared, active);
                    if (custom.isPresent()) {
                        publish(profile, custom.get(), generatorRoot, registryRoot, cacheSnapshot, legacyIdentity, active, ready);
                        dimensionTiming.finish();
                        continue;
                    }
                    if (generatorRoot == null) {
                        VSSLogger.warn("VSS prediction unavailable for " + profile.dimension()
                                + ": generator supplied no reproducible snapshot (" + profile.generatorType() + ")");
                        continue;
                    }
                    String unsupported = PredictionWorldgenCapabilities.rejection(generatorRoot, registryRoot,
                            profile.levelKey().equals(Level.OVERWORLD));
                    if (unsupported != null) {
                        VSSLogger.warn("VSS prediction unavailable for " + profile.dimension() + ": " + unsupported);
                        continue;
                    }
                    ClientTerrainSampler javaSampler = null;
                    try {
                        boolean earlyCache = cacheReady != null && !generatorRoot.has(dev.xantha.vss.common.worldgen.LithostitchedBiomeSnapshot.FIELD);
                        boolean paletteOnly = earlyCache && BiolithBiomeSource.standalone(generatorRoot);
                        BiomeSource biomeSource = paletteOnly
                                ? new BiolithBiomeSource(generatorRoot.getAsJsonObject("vss_biolith"), registries)
                                : decodeBiomeSource(profile, generatorRoot, registries);
                        if (earlyCache) {
                            var cacheSampler = new PredictionCacheSampler(profile, biomeSource, registries.templates());
                            cacheSampler.bindFeatureNumbering(WorldgenFeatureSteps.identity(generatorRoot, biomeSource, registries.access()));
                            try {
                                publish(profile, cacheSampler, generatorRoot, registryRoot, cacheSnapshot, legacyIdentity, active, cacheReady);
                            } catch (RuntimeException failure) {
                                // A cancelled cache probe is optional; a cancelled session is not.
                                checkActive(active);
                                VSSLogger.warn("VSS early cache display unavailable for " + profile.dimension()
                                        + "; continuing generation initialization", failure);
                            }
                            dimensionTiming.mark("cacheContext");
                        }
                        checkActive(active);
                        if (paletteOnly) biomeSource = decodeBiomeSource(profile, generatorRoot, registries);
                        javaSampler = decodeJavaSampler(profile, generatorRoot, registries, clientRegistries, biomeSource);
                    } catch (java.util.concurrent.CancellationException cancelled) {
                        throw cancelled;
                    } catch (RuntimeException exception) {
                        VSSLogger.warn("VSS Java biome/feature context unavailable for "
                                + profile.dimension(), exception);
                    }
                    if (javaSampler == null) {
                        checkActive(active);
                        VSSLogger.warn("VSS prediction unavailable for " + profile.dimension()
                                + ": Java biome/feature context initialization failed; see preceding exception");
                        continue;
                    }
                    ClientTerrainSampler selected;
                    String nativeRejection = null;
                    boolean javaFallback = false;
                    try {
                        dimensionTiming.mark("javaContext");
                        checkActive(active);
                        // BetterEnd replaces the vanilla density pass despite retaining its codec.
                        selected = BetterEndCompat.wrap(profile, javaSampler);
                        if (selected == null) {
                            nativeRejection = PredictionWorldgenCapabilities.nativeTerrainRejection(generatorRoot, registryRoot);
                            checkActive(active);
                            if (nativeRejection == null)
                                selected = RustTerrainSampler.open(profile, generatorRoot, registryRoot, javaSampler, shared);
                            else if (javaSampler.nativeCells() != null)
                                selected = RustTerrainSampler.openCellTerrain(profile, generatorRoot, registryRoot, javaSampler, shared);
                        }
                        if (selected == null) {
                            checkActive(active);
                            javaFallback = true;
                            selected = PredictionExecutionPlan.resolve(generatorRoot, registryRoot)
                                    .javaSampler(javaSampler, generatorRoot);
                        }
                    } catch (RuntimeException | Error failure) {
                        // Until a wrapper returns, the decoder still owns the Java context.
                        PredictionResources.releaseSampler(javaSampler);
                        throw failure;
                    }
                    // publish owns the selected sampler, including on cancellation or callback failure.
                    publish(profile, selected, generatorRoot, registryRoot, cacheSnapshot, legacyIdentity, active, ready);
                    if (selected instanceof RustTerrainSampler) dimensionTiming.mark("nativeAndPublish");
                    dimensionTiming.finish();
                    if (javaFallback && dev.xantha.vss.config.VSSClientConfig.CONFIG.debugLogging) {
                        VSSLogger.debug("VSS prediction backend: dimension=" + profile.dimension()
                                + ", terrain=java, decoration=java, reason="
                                + (nativeRejection != null ? nativeRejection : "native library/graph unavailable"));
                    }
                } catch (java.util.concurrent.CancellationException cancelled) {
                    throw cancelled;
                } catch (RuntimeException | LinkageError exception) {
                    VSSLogger.warn("VSS could not reconstruct worldgen for "
                            + profile.dimension() + "; prediction disabled for this dimension", exception);
                }
            }
        }
        @Override public void close() {
            if (closed) return;
            closed = true;
            legacyRegistryHash = null;
            if (ownsInputs) shared.close();
        }
    }

    static java.util.List<DimensionProfile> orderedDimensions(java.util.List<DimensionProfile> dimensions,
            ResourceKey<Level> preferred) {
        var ordered = new java.util.ArrayList<>(dimensions);
        ordered.sort(java.util.Comparator.comparingInt(p -> p.levelKey().equals(preferred) ? 0 : 1));
        return ordered;
    }

    static void checkActive(java.util.function.BooleanSupplier active) {
        if (!active.getAsBoolean() || Thread.currentThread().isInterrupted())
            throw new java.util.concurrent.CancellationException("Prediction profile superseded");
    }

    private static void publish(DimensionProfile profile, ClientTerrainSampler sampler,
            JsonObject generatorRoot, JsonObject registryRoot,
            PredictionBackendSelection.Snapshot cacheSnapshot, java.util.function.Supplier<String> legacyIdentity,
            java.util.function.BooleanSupplier active,
            java.util.function.BiConsumer<ResourceKey<Level>, ClientTerrainSampler> ready) {
        try {
            checkActive(active);
            sampler.bindDimensionType(generatorRoot);
            // Only the persistent identity sees unordered tag membership. Decoding, native
            // inputs and biome-chain digest substitution require the original snapshot.
            if (sampler.terrainBackendOverride() != null || sampler instanceof PredictionLodSampler)
                PredictionBackendSelection.bind(sampler, generatorRoot, registryRoot);
            else {
                PredictionBackendSelection.bind(sampler, cacheSnapshot);
                if (sampler.profile() == profile) cacheSnapshot.rememberGenerator(sampler);
            }
            VSSLogger.info("VSS terrain plan: dimension=" + profile.dimension() + ',' + sampler.predictionBackendDiagnostics());
            sampler.legacyCacheIdentity(legacyIdentity);
            checkActive(active);
            ready.accept(profile.levelKey(), sampler);
        } catch (RuntimeException | Error failure) {
            PredictionResources.releaseSampler(sampler);
            throw failure;
        } finally { sampler.legacyCacheIdentity(null); }
    }

    static ClientTerrainSampler decodeJavaSampler(DimensionProfile profile,
            byte[] generatorJson, ClientWorldgenRegistries registries, RegistryAccess clientRegistries) {
        return decodeJavaSampler(profile, parse(generatorJson), registries, clientRegistries);
    }

    static ClientTerrainSampler decodeJavaSampler(DimensionProfile profile,
            JsonObject generatorRoot, ClientWorldgenRegistries registries, RegistryAccess clientRegistries) {
        return decodeJavaSampler(profile, generatorRoot, registries, clientRegistries,
                decodeBiomeSource(profile, generatorRoot, registries));
    }

    private static BiomeSource decodeBiomeSource(DimensionProfile profile,
            JsonObject generatorRoot, ClientWorldgenRegistries registries) {
        // Standalone Biolith supplies the complete routing; the vanilla tree would be discarded.
        if (BiolithBiomeSource.standalone(generatorRoot))
            return new BiolithBiomeSource(generatorRoot.getAsJsonObject("vss_biolith"), profile.seed(), registries);
        BiomeSource biomeSource = generatorRoot.has("vss_blueprint")
                ? BlueprintBiomeCompat.decode(generatorRoot.getAsJsonObject("vss_blueprint"), profile.seed(), registries,
                        (routing, original) -> TerraBlenderBackend.buildRoutingSource(routing, original, profile.seed(), registries))
                : BiomeSource.CODEC
                .parse(registries.ops(), generatorRoot.get("biome_source"))
                .getOrThrow();
        // Required server routing also applies to the early finished-cache context.
        if (generatorRoot.has("vss_terrablender")) {
            biomeSource = TerraBlenderBackend.buildRoutingSource(generatorRoot.getAsJsonObject("vss_terrablender"),
                    biomeSource, profile.seed(), registries);
            if (biomeSource == null) throw new IllegalArgumentException("Required TerraBlender region routing unavailable");
        }
        if (generatorRoot.has("vss_terrablender_end")) {
            if (!generatorRoot.getAsJsonObject("biome_source").get("type").getAsString().equals("minecraft:the_end"))
                throw new IllegalArgumentException("TerraBlender End routing requires the End biome source");
            biomeSource = new TerraBlenderEndBiomeSource(generatorRoot.getAsJsonObject("vss_terrablender_end"),
                    profile.seed(), registries);
        }
        if(generatorRoot.has("vss_biolith"))
            biomeSource=new BiolithBiomeSource(generatorRoot.getAsJsonObject("vss_biolith"),profile.seed(),registries);
        return biomeSource;
    }

    /** Assembles the sampler around a caller-supplied biome source (backend adapters). */
    static ClientTerrainSampler decodeJavaSampler(DimensionProfile profile,
            JsonObject generatorRoot, ClientWorldgenRegistries registries, RegistryAccess clientRegistries,
            BiomeSource biomeSource) {
        biomeSource = dev.xantha.vss.common.worldgen.LithostitchedBiomeSnapshot.wrap(generatorRoot, biomeSource);
        NoiseGeneratorSettings settings = NoiseGeneratorSettings.DIRECT_CODEC
                .parse(registries.ops(), generatorRoot.get("settings"))
                .getOrThrow();
        boolean freeTerraForged = generatorRoot.has("vss_freeterraforged")
                && generatorRoot.get("vss_freeterraforged").getAsBoolean();
        boolean epochBased = generatorRoot.has(FreeTerraForgedRuntime.FIELD);
        NoiseBasedChunkGenerator generator;
        try {
            generator = generatorRoot.has("vss_original_stages") ? originalGenerator(generatorRoot, registries)
                    : epochBased ? FreeTerraForgedRuntime.generator(
                    ClientWorldgenProfileDecoder.class.getClassLoader(), biomeSource, Holder.direct(settings))
                    : new NoiseBasedChunkGenerator(biomeSource, Holder.direct(settings));
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("FreeTerraForged runtime generator unavailable", failure);
        }
        AutoCloseable owner = (Object) generator instanceof AutoCloseable closeable ? closeable : null;
        try {
            RandomState randomState = FreeTerraForgedCompat.create(freeTerraForged && !epochBased,
                    profile.levelKey().equals(Level.OVERWORLD), registries.access(),
                    generatorRoot.has("vss_freeterraforged_variant")
                            ? generatorRoot.get("vss_freeterraforged_variant").getAsString() : null,
                    settings, generatorRoot.has("vss_rtf_overworld_settings")
                            ? generatorRoot.get("vss_rtf_overworld_settings").getAsBoolean()
                            : profile.levelKey().equals(Level.OVERWORLD),
                    () -> RandomState.create(settings, registries.noiseLookup(), profile.seed()));
            dev.xantha.vss.common.worldgen.LithostitchedBiomeSnapshot.restore(generatorRoot, generator.getBiomeSource(),
                    registries.ops(), registries.access(), settings, randomState, profile.seed());
            String featureNumbering = WorldgenFeatureSteps.restore(generatorRoot, generator, registries.access());
            if (epochBased) {
                var type = net.minecraft.world.level.dimension.DimensionType.DIRECT_CODEC
                        .parse(registries.ops(), generatorRoot.get("vss_dimension_type")).getOrThrow();
                Object epoch = FreeTerraForgedRuntime.epoch(generator,
                        generatorRoot.getAsJsonObject(FreeTerraForgedRuntime.FIELD),
                        profile.dimension(), profile.seed(), registries.access(), type);
                FreeTerraForgedRuntime.initialize(generator, epoch, randomState);
            }
            LevelHeightAccessor profileHeights = LevelHeightAccessor.create(profile.minY(), profile.height());
            NoiseSettings noiseSettings = settings.noiseSettings().clampToHeightAccessor(profileHeights);
            LevelHeightAccessor heights = LevelHeightAccessor.create(
                    noiseSettings.minY(), noiseSettings.height());
            ClientTerrainSampler sampler = freeTerraForged || epochBased ? new FreeTerraForgedTerrainSampler(
                    profile, generator, randomState, heights, registries, clientRegistries, owner) : new ClientTerrainSampler(
                    profile.seed(), profile, generator, randomState, heights, settings.seaLevel(),
                    registries, clientRegistries);
            sampler.bindFeatureNumbering(featureNumbering);
            sampler.bindDimensionType(generatorRoot);
            // Epic Terrain uses height-dependent cache_2d nodes. Its surface needs
            // NoiseChunk's evaluation order, including when no native library loads.
            ClientTerrainSampler result = generatorRoot.has("vss_original_stages") ? originalStages(sampler)
                    : registries.hasDensityNamespace("etn") ? new MinecraftColumnTerrainSampler(sampler) : sampler;
            if (ClientSurfaceResolver.seededZoomSurface(generatorRoot)) result.bindSurfaceBiomeZoom(profile.seed());
            return result;
        } catch (ReflectiveOperationException | RuntimeException | Error failure) {
            if (owner != null) try { owner.close(); }
            catch (Exception cleanup) { failure.addSuppressed(cleanup); }
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            throw new IllegalStateException("Prediction generator initialization failed", failure);
        }
    }

    private static ClientTerrainSampler originalStages(ClientTerrainSampler sampler) {
        try { return new PredictionOriginalStages(sampler); }
        catch (RuntimeException | Error failure) { sampler.close(); throw failure; }
    }

    private static NoiseBasedChunkGenerator originalGenerator(JsonObject root, ClientWorldgenRegistries registries) {
        if (!root.has("vss_generator")) throw new IllegalArgumentException("Original generator codec missing; use authoritative LOD");
        var decoded = net.minecraft.world.level.chunk.ChunkGenerator.CODEC.parse(registries.ops(), root.get("vss_generator")).getOrThrow();
        if (!(decoded instanceof NoiseBasedChunkGenerator noise)) throw new IllegalArgumentException("Original noise generator type changed");
        if (!root.has("vss_original_generator_class") || !decoded.getClass().getName().equals(root.get("vss_original_generator_class").getAsString()))
            throw new IllegalArgumentException("Generator codec did not preserve the original implementation");
        return noise;
    }

    private static JsonObject parse(byte[] bytes) {
        if (bytes.length == 0) {
            throw new IllegalArgumentException("Empty VSS worldgen snapshot");
        }
        return GSON.fromJson(new String(bytes, StandardCharsets.UTF_8), JsonObject.class);
    }
}
