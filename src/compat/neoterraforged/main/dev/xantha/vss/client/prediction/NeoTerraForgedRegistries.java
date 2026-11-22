package dev.xantha.vss.client.prediction;

import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;

/** Binds the decoded settings instance used by NeoTerraForged's overworld identity check. */
final class NeoTerraForgedRegistries {
    private NeoTerraForgedRegistries() { }

    static RegistryAccess withOverworldSettings(RegistryAccess registries, NoiseGeneratorSettings settings) {
        var noiseSettings = new MappedRegistry<NoiseGeneratorSettings>(Registries.NOISE_SETTINGS,
                com.mojang.serialization.Lifecycle.stable());
        noiseSettings.register(NoiseGeneratorSettings.OVERWORLD, settings, RegistrationInfo.BUILT_IN);
        var entries = new java.util.ArrayList<net.minecraft.core.Registry<?>>();
        registries.registries().filter(entry -> !entry.key().equals(Registries.NOISE_SETTINGS))
                .forEach(entry -> entries.add(entry.value()));
        entries.add(noiseSettings.freeze());
        return new RegistryAccess.ImmutableRegistryAccess(entries);
    }
}
