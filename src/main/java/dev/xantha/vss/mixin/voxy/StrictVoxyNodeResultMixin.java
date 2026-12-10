package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.StrictVoxyPipeline;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.rendering.hierachical.NodeManager", remap = false)
public abstract class StrictVoxyNodeResultMixin {
    // Native drops for inactive or unwatched nodes never reach either acceptance method.
    @Inject(method = {
            "uploadReplaceSection(ILme/cortex/voxy/client/core/rendering/building/BuiltSection;)I",
            "updateNodeGeometry(ILme/cortex/voxy/client/core/rendering/building/BuiltSection;)I"
    }, at = @At("HEAD"), require = 0)
    private void vss$accepted(int id, @Coerce Object result, CallbackInfoReturnable<Integer> cir) {
        if (result instanceof StrictVoxyPipeline.Mesh mesh && mesh.vss$work() != null)
            mesh.vss$work().accepted(mesh.isEmpty());
    }
}
