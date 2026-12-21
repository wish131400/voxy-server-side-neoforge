package dev.xantha.vss.mixin.voxy;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import org.spongepowered.asm.mixin.injection.At;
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

    // Optional on forks with different method names or loggers. Never cancel the node operation.
    @WrapWithCondition(method = {"updateChildSectionsInner(JIB)V",
            "finishRequest(ILme/cortex/voxy/client/core/rendering/hierachical/NodeChildRequest;)V"},
            at = @At(value = "INVOKE", target = "Lme/cortex/voxy/common/Logger;warn([Ljava/lang/Object;)V"), require = 0)
    private boolean vss$allowNodeWarning(Object[] args) {
        return VoxyPredictionBridge.allowNodeWarning(this, args);
    }
}
