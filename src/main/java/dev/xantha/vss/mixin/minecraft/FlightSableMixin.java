package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xantha.vss.networking.server.hints.FlightCruise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

@Pseudo
@Mixin(targets = "dev.ryanhcode.sable.sublevel.system.ticket.PhysicsChunkTicketManager", remap = false)
abstract class FlightSableMixin {
    // Only exclude this ship from the terrain ticket loop. Do not change its lifecycle or physics step.
    @WrapOperation(method = "update", require = 0, at = @At(value = "INVOKE",
            target = "Ldev/ryanhcode/sable/sublevel/ServerSubLevel;isRemoved()Z"))
    private boolean vss$skipTerrainTickets(@Coerce Object ship, Operation<Boolean> original) {
        return original.call(ship) || FlightCruise.skipTerrainTickets(ship);
    }
}
