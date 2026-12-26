package dev.xantha.vss.mixin.client;

import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.KelpFeature;
import net.minecraft.world.level.levelgen.feature.SeagrassFeature;
import org.spongepowered.asm.mixin.Mixin;

/** The compat plugin adapts the hooks ReTerraForged 0.0.9 merged into these classes. Without them it is not applied. */
@Mixin({ConfiguredFeature.class, SeagrassFeature.class, KelpFeature.class})
public abstract class ReTerraForgedPredictionFeatureMixin { }
