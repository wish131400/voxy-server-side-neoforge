package dev.xantha.vss.client.prediction;

import dev.xantha.vss.config.VSSClientConfig;
import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import net.minecraft.core.RegistryAccess;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionTerrainBackendsCancellationTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    private static final String FIRST = "test:cancelled_provider";
    private static final String SECOND = "test:replacement_provider";
    private final DimensionProfile profile = new DimensionProfile(null, 42L, -64, 384, FIRST, "test", 7L);

    private void register(String name, Supplier<ClientTerrainSampler> open) {
        PredictionTerrainBackends.register(new PredictionTerrainBackend() {
            public String id() { return name; }
            public int priority() { return Integer.MAX_VALUE; }
            public Optional<ClientTerrainSampler> open(DimensionProfile input, long seed, RegistryAccess access) {
                return input == profile ? Optional.of(open.get()) : Optional.empty();
            }
        });
    }

    @Test void onlyAnActiveSessionMayContinueAfterAnOptionalProviderCancels() {
        boolean enabled = VSSClientConfig.CONFIG.enablePrediction;
        var attempts = new AtomicInteger();
        try {
            register(FIRST, () -> { throw new CancellationException(); });
            register(SECOND, () -> {
                attempts.incrementAndGet();
                return new ClientTerrainSampler(42, profile);
            });
            assertThrows(CancellationException.class, () -> PredictionTerrainBackends.open(profile, 42, null));
            assertThrows(CancellationException.class, () -> PredictionTerrainBackends.open(
                    profile, 42, null, null, null, () -> false));
            assertEquals(0, attempts.get());
            try (var sampler = PredictionTerrainBackends.open(profile, 42, null, null, null, () -> true).orElseThrow()) {
                assertEquals(SECOND, sampler.terrainBackendOverride());
            }
            assertEquals(1, attempts.get());
            assertEquals(enabled, VSSClientConfig.CONFIG.enablePrediction);
        } finally {
            PredictionTerrainBackends.unregister(FIRST);
            PredictionTerrainBackends.unregister(SECOND);
        }
    }

    @Test void supersededDuringOpenClosesUnpublishedSamplerExactlyOnce() {
        var current = new AtomicBoolean(true);
        var closes = new AtomicInteger();
        try {
            register(FIRST, () -> {
                current.set(false);
                return new ClientTerrainSampler(42, profile) {
                    @Override public void close() { closes.incrementAndGet(); super.close(); }
                };
            });
            assertThrows(CancellationException.class, () -> PredictionTerrainBackends.open(
                    profile, 42, null, null, null, current::get));
            assertEquals(1, closes.get());
        } finally {
            PredictionTerrainBackends.unregister(FIRST);
        }
    }
}
