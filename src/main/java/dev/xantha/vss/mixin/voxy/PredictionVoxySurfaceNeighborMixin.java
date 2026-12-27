package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.VoxyPredictionBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Only mesher-owned views see predictions. Leave caching, missing faces and close() to Voxy. */
@Pseudo
@Mixin(targets = "me.cortex.voxy.common.world.SurfaceWorldView", remap = false)
public abstract class PredictionVoxySurfaceNeighborMixin implements VoxyPredictionBridge.RenderView {
    @Unique private boolean vss$renderView;

    @Override public void vss$markRenderView() { vss$renderView = true; }

    @Coerce
    @Redirect(method = "sectionAt(III)Lme/cortex/voxy/common/world/WorldSection;", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/common/world/WorldEngine;acquireIfExists(IIII)Lme/cortex/voxy/common/world/WorldSection;"),
            require = 1, allow = 1)
    private Object vss$predictionNeighbor(@Coerce Object world, int lod, int x, int y, int z) {
        return VoxyPredictionBridge.surfaceNeighbor(world, lod, x, y, z, vss$renderView);
    }
}
