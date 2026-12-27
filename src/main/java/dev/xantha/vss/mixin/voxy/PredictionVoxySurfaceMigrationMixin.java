package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.VoxyPredictionBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Never let surface migration write back to an untracked meshing snapshot. */
@Pseudo
@Mixin(targets = "me.cortex.voxy.common.world.WorldEngine", remap = false)
public abstract class PredictionVoxySurfaceMigrationMixin {
    @Inject(method = "requestSurfaceMigration(Lme/cortex/voxy/common/world/WorldSection;)V",
            at = @At("HEAD"), cancellable = true, require = 1)
    private void vss$skipSnapshot(@Coerce Object section, CallbackInfo ci) {
        if (section instanceof VoxyPredictionBridge.RenderSnapshot snapshot && snapshot.vss$renderOnly()) ci.cancel();
    }
}
