package dev.xantha.vss.client.prediction;

import com.google.gson.JsonObject;
import dev.xantha.vss.common.worldgen.TerrainPredictionPlan;
import dev.xantha.vss.common.worldgen.WorldgenJson;

/** Publication-time diagnostics and algorithm isolation; no work on frame or sample paths. */
final class PredictionBackendSelection {
    /** Marks records of ReTerraForged worlds whose chance forests grow. */
    static final String RTF_FEATURES = "rtf-features-r1:";
    /** Before the digests of the generator and the registries. Older records of both kinds have no ice on cold seas. */
    static final String COMPAT_WORLDGEN = "worldgen-compat-r3", STAGED_WORLDGEN = "staged-worldgen-r5";
    private PredictionBackendSelection() { }
    /** Owned by one dimension decode, never retained across connections or registry reloads. */
    static final class Snapshot {
        final JsonObject generator;
        final JsonObject registries;
        private String generatorHash;
        private String digests;

        Snapshot(JsonObject generator, JsonObject registries) {
            this.generator = generator;
            this.registries = registries;
        }

        // Only the decoder may attest that the parsed input came from this exact profile.
        // Packed Blueprint documents and biome chains require their original wire representation.
        void rememberGenerator(ClientTerrainSampler sampler) {
            if (generator != null && !generator.has("vss_blueprint") && !generator.has("vss_biome_chain"))
                sampler.decodedGeneratorHash = generatorHash;
        }

        String digests(boolean legacyCompat) {
            if (digests == null) {
                var g = legacyCompat && generator == null ? new JsonObject() : generator;
                var r = legacyCompat && registries == null ? new JsonObject() : registries;
                generatorHash = WorldgenJson.cacheSha256(g);
                digests = generatorHash + ':' + WorldgenJson.sha256(r);
            }
            return digests;
        }
    }

    static void bind(ClientTerrainSampler sampler, JsonObject generator, JsonObject registries) {
        bind(sampler, new Snapshot(generator, registries));
    }

    static void bind(ClientTerrainSampler sampler, Snapshot snapshot) {
        var generator = snapshot.generator;
        var registries = snapshot.registries;
        if (sampler instanceof PredictionLodSampler) {
            sampler.bindPredictionBackend(sampler.predictionBackendDiagnostics(), cacheIdentity(sampler.predictionCacheNamespace()));
            return;
        }
        TerrainPredictionPlan plan = generator == null ? TerrainPredictionPlan.noise("vss:legacy", 1, false)
                : TerrainPredictionPlan.read(generator);
        boolean cellTerrain = sampler instanceof PredictionSurfaceTerrainSampler surface && surface.usesNativeCells();
        String executor = cellTerrain ? "rust-cell" : sampler instanceof PredictionCacheSampler ? "cache" : sampler instanceof RustTerrainSampler ? "rust"
                : sampler instanceof PredictionFlatTerrainSampler ? "constant-layers" : "java";
        String identity = null;
        String override = sampler.terrainBackendOverride();
        // Select the effective namespace before hashing. A staged sampler often also
        // carries registry tags and a custom plan; the outer stage supersedes both.
        boolean explicitOverride = override != null && plan.kind() == TerrainPredictionPlan.Kind.UNAVAILABLE;
        var execution = generator == null ? null : PredictionExecutionPlan.resolve(generator, registries);
        boolean staged = execution != null && (execution.javaSurface() || generator.has("vss_original_stages"));
        boolean compat = (registries != null && registries.has("registry_tags"))
                || (generator != null && generator.has("vss_terrablender_end"));
        String prefix = null;
        if (staged) prefix = STAGED_WORLDGEN;
        else if (compat) prefix = COMPAT_WORLDGEN;
        else if (explicitOverride) prefix = override;
        else if (generator != null && (plan.kind() == TerrainPredictionPlan.Kind.FLAT_LAYERS
                || plan.kind() == TerrainPredictionPlan.Kind.NOISE_GRAPH && !plan.backend().equals("vss:noise_graph")))
            prefix = plan.backend() + ':' + plan.revision();
        if (prefix != null) identity = prefix + ':' + snapshot.digests(!staged && compat);
        if (!staged && generator != null && generator.has("vss_freeterraforged")
                && generator.get("vss_freeterraforged").getAsBoolean())
            identity = "terrain-surface-context-r2:" + (identity == null ? "legacy" : identity);
        if (generator != null && generator.has("vss_freeterraforged_variant")
                && generator.get("vss_freeterraforged_variant").getAsString()
                        .equals(dev.xantha.vss.common.worldgen.FreeTerraForgedVariant.LEGACY.namespace))
            identity = RTF_FEATURES + (identity == null ? "legacy" : identity);
        // Both early cache display and the initialized sampler must reject
        // previous epoch surfaces that were generated without the column pass.
        if (generator != null && generator.has(dev.xantha.vss.common.worldgen.FreeTerraForgedRuntime.FIELD))
            identity = "ftf-runtime-surface-r1:" + identity;
        if (!dev.xantha.vss.api.worldgen.DensityFunctionReplacements.empty())
            identity = "density-replacements-r1:" + dev.xantha.vss.api.worldgen.DensityFunctionReplacements.identity() + ':' + identity;
        // The old 16-block preview scan could permanently cache a lower terrain layer.
        // Early cache display and initialized samplers must select the same corrected records.
        if (generator != null && plan.kind() == TerrainPredictionPlan.Kind.NOISE_GRAPH)
            identity = "density-preview-height-r1:" + (identity == null ? "legacy" : identity);
        // Both early and live readers must skip old flooded and grass-only previews.
        if (generator != null && plan.kind() == TerrainPredictionPlan.Kind.NOISE_GRAPH)
            identity = "aquifer-material-r1:" + (identity == null ? "legacy" : identity);
        sampler.bindPredictionBackend("kind=" + (explicitOverride ? "BACKEND_OVERRIDE,snapshotKind=" + plan.kind() : plan.kind())
                + ",backend=" + plan.backend() + (override == null ? "" : ",selectedBackend=" + override)
                + ",revision=" + plan.revision() + ",executor=" + executor
                + (cellTerrain ? ",terrain=rust-cell,surface=original-java,decoration=per-feature"
                        : execution == null ? "" : "," + execution.diagnostics())
                + (plan.reason().isEmpty() ? "" : ",reason=" + plan.reason()), cacheIdentity(identity));
    }

    private static String cacheIdentity(String backend) {
        // Old encoders could persist a valid but incorrect name after a registry remap.
        // Preserve those files, but never promote them into this corrected cache.
        return backend != null && backend.startsWith("session-block-mappings-r1:") ? backend
                : "session-block-mappings-r1:" + (backend == null ? "legacy" : backend);
    }
}
