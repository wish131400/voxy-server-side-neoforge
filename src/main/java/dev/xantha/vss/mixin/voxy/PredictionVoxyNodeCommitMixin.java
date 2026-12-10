package dev.xantha.vss.mixin.voxy;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.rendering.hierachical.NodeManager", remap = false)
public abstract class PredictionVoxyNodeCommitMixin implements VoxyPredictionBridge.NodeCommit {
    @Shadow public abstract void processChildChange(long position, byte children);

    @WrapMethod(method = "processGeometryResult(Lme/cortex/voxy/client/core/rendering/building/BuiltSection;)V")
    private void vss$commitPredictionMesh(@Coerce Object mesh, Operation<Void> original) {
        VoxyPredictionBridge.commitMesh(this, mesh, () -> original.call(mesh));
    }
}
