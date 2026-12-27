package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.VoxyPredictionBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Redirect;

@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.rendering.building.RenderDataFactory", remap = false)
public abstract class PredictionVoxyDirectNeighborMixin {
    @Coerce
    @Group(name = "vss$neighbors", min = 6, max = 6)
    @Redirect(method = "acquireNeighborData", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/common/world/WorldEngine;acquire(IIII)Lme/cortex/voxy/common/world/WorldSection;"), require = 0)
    private Object vss$predictionNeighbor(@Coerce Object world, int lod, int x, int y, int z) {
        return VoxyPredictionBridge.neighborSection(world, lod, x, y, z);
    }

    @Coerce
    @Group(name = "vss$neighbors", min = 6, max = 6)
    @Redirect(method = "acquireNeighborData", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/common/world/WorldEngine;acquireIfExists(IIII)Lme/cortex/voxy/common/world/WorldSection;"), require = 0)
    private Object vss$predictionNeighborIfExists(@Coerce Object world, int lod, int x, int y, int z) {
        return VoxyPredictionBridge.neighborSectionIfExists(world, lod, x, y, z);
    }
}
