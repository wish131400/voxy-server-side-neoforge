package dev.xantha.vss.mixin.minecraft;

import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerGamePacketListenerImpl.class)
abstract class PlayerFlightPacketMixin {
    @Shadow public ServerPlayer player;

    // Read the authoritative position only after vanilla movement and collision checks.
    @Inject(method = "handleMovePlayer", at = @At("RETURN"))
    private void vss$afterPosition(ServerboundMovePlayerPacket packet, CallbackInfo ci) {
        PlayerFlight.moved(player);
    }
}
