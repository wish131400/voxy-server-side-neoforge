package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.VoxyPredictionBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;

@Pseudo
@Mixin(targets = "me.cortex.voxy.common.world.WorldSection", remap = false)
public abstract class PredictionVoxySnapshotMixin implements VoxyPredictionBridge.RenderSnapshot {
    @Unique private boolean vss$renderOnly;
    @Override public void vss$markRenderOnly() { vss$renderOnly = true; }
    @Override public boolean vss$renderOnly() { return vss$renderOnly; }
}
