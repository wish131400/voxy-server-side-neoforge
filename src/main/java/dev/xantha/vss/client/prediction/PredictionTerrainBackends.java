package dev.xantha.vss.client.prediction;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.core.RegistryAccess;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;

/** Registry used by VSS-compatible terrain mods to provide predictive samplers. */
public final class PredictionTerrainBackends {
    private static final List<PredictionTerrainBackend> BACKENDS = new CopyOnWriteArrayList<>();

    static {
        // Client registration precedes world loading, including the integrated server.
        ClientSurfaceResolver.installDensityWarnings();
    }

    private PredictionTerrainBackends() {
    }

    public static void register(PredictionTerrainBackend backend) {
        if (backend == null) throw new IllegalArgumentException("backend is null");
        BACKENDS.removeIf(existing -> existing.id().equals(backend.id()));
        BACKENDS.add(backend);
        BACKENDS.sort(Comparator.comparingInt(PredictionTerrainBackend::priority).reversed());
    }
    public static void unregister(String id) { BACKENDS.removeIf(backend -> backend.id().equals(id)); }

    public static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
                                                      RegistryAccess registries) {
        return open(profile, seed, registries, null);
    }

    public static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
                                                      RegistryAccess registries,
                                                      ClientWorldgenRegistries worldgen) {
        return open(profile, seed, registries, worldgen, null);
    }
    static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed,
            RegistryAccess registries, ClientWorldgenRegistries worldgen, RustWorldgenDocument.SharedInputs inputs) {
        // Direct callers have no session token: cancellation must propagate.
        return open(profile, seed, registries, worldgen, inputs, null);
    }

    static Optional<ClientTerrainSampler> open(DimensionProfile profile, long seed, RegistryAccess registries,
            ClientWorldgenRegistries worldgen, RustWorldgenDocument.SharedInputs inputs,
            java.util.function.BooleanSupplier active) {
        for (PredictionTerrainBackend backend : BACKENDS) {
            if (active != null) ClientWorldgenProfileDecoder.checkActive(active);
            String id = backend.id();
            ClientTerrainSampler sampler;
            try {
                sampler = backend.open(profile, seed, registries, worldgen, inputs).orElse(null);
            } catch (java.util.concurrent.CancellationException cancelled) {
                if (active == null || Thread.currentThread().isInterrupted() || !active.getAsBoolean()) throw cancelled;
                dev.xantha.vss.common.VSSLogger.warn("VSS optional terrain backend cancelled: " + id, cancelled);
                continue;
            } catch (RuntimeException | LinkageError failure) {
                dev.xantha.vss.common.VSSLogger.warn("VSS optional terrain backend " + id + " unavailable", failure);
                continue;
            }
            if (sampler == null) continue;
            try {
                if (active != null) ClientWorldgenProfileDecoder.checkActive(active);
                sampler.terrainBackendOverride(id);
                return Optional.of(sampler);
            } catch (RuntimeException | Error failure) {
                PredictionResources.releaseSampler(sampler);
                throw failure;
            }
        }
        if (active != null) ClientWorldgenProfileDecoder.checkActive(active);
        return Optional.empty();
    }

    public static List<PredictionTerrainBackend> snapshot() {
        return List.copyOf(new ArrayList<>(BACKENDS));
    }
}
