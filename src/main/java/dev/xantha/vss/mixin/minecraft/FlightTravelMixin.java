package dev.xantha.vss.mixin.minecraft;

import dev.xantha.vss.networking.server.hints.FlightCruise;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerPlayer.class)
abstract class FlightTravelMixin {
    // The seat supplies passenger motion; walking physics would force-load terrain.
    @Inject(method = "travel", at = @At("HEAD"), cancellable = true)
    private void vss$rideAcrossGap(Vec3 movement, CallbackInfo ci) {
        if (FlightCruise.overGap((ServerPlayer)(Object)this)) ci.cancel();
    }
}
