package dev.xantha.vss.mixin.minecraft;

import dev.xantha.vss.networking.server.hints.FlightCruise;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkMap.class)
abstract class FlightChunkMapMixin implements FlightCruise.Hook, PlayerFlight.Hook {
    @Shadow private boolean skipPlayer(ServerPlayer player) { throw new AssertionError(); }
    @Unique private ServerPlayer vss$probing;
    @Unique private boolean vss$observed;

    // On the server thread, query the final vanilla/modded answer without counting our own vote.
    // A missing or short-circuited return hook must never authorize flight.
    @Override public boolean vss$allowsFlight(ServerPlayer player) {
        if (vss$probing != null) return false;
        vss$probing = player;
        try {
            return !skipPlayer(player) && vss$observed;
        } finally {
            vss$probing = null;
            vss$observed = false;
        }
    }

    // Keep normal tracking and chunk sending for terrain already held by other players or mods.
    @Inject(method = "skipPlayer", at = @At("RETURN"), cancellable = true, require = 0)
    private void vss$flightTickets(ServerPlayer player, CallbackInfoReturnable<Boolean> result) {
        if (player == vss$probing) {
            vss$observed = true;
            return;
        }
        if (!result.getReturnValueZ() && (PlayerFlight.skipping(player) || FlightCruise.cruising(player))) result.setReturnValue(true);
    }
}
