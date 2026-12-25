package dev.xantha.vss.mixin.client;

import dev.xantha.vss.networking.client.WarfareAnimation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "com.atsuishio.superbwarfare.client.renderer.entity.GeoVehicleRenderer", remap = false)
abstract class WarfareWheelPoseMixin {
    @Inject(method = "tickVariables(Lcom/atsuishio/superbwarfare/entity/vehicle/base/VehicleEntity;FF)V",
            at = @At("RETURN"), require = 0, remap = false)
    private void vss$emptyAnimation(@Coerce Object vehicle, float yaw, float partial, CallbackInfo ci) {
        WarfareAnimation.render(this, vehicle, partial);
    }
}
