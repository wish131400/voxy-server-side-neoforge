package dev.xantha.vss.mixin.client;

import dev.xantha.vss.networking.client.WarfareAnimation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Redirect;

@Pseudo
@Mixin(targets = "com.atsuishio.superbwarfare.client.renderer.entity.Ah6Renderer", remap = false)
abstract class WarfareRotorMixin {
    // Keep the renderer's original interpolation, axes, tail ratio and wreck handling.
    @Coerce
    @Redirect(method = "transformCustomModelPart", require = 0, remap = false,
            at = @At(value = "INVOKE", target = "Lcom/atsuishio/superbwarfare/client/model/entity/VehicleModelInstance;"
                    + "getBone(Ljava/lang/String;)Lcom/github/mcmodderanchor/simplebedrockmodel/v2/common/model/runtime/BoneState;"))
    private Object vss$rotorBone(@Coerce Object model, String name) {
        return WarfareAnimation.rotorBone(model, name);
    }
}
