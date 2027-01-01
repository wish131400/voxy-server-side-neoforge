package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xantha.vss.networking.server.hints.FlightCruise;
import dev.xantha.vss.networking.server.hints.FlightClip;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Entity.class)
abstract class PlayerFlightMovementMixin {
    @WrapOperation(method = "move", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;clip(Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;"))
    private BlockHitResult vss$flightRay(Level level, ClipContext ray, Operation<BlockHitResult> original) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player))
            return new FlightClip(level).clip(ray);
        return original.call(level, ray);
    }

    // Match FlightRiderMixin: higher-priority @Overwrite mixins (e.g. Sable) reject @At("INVOKE") in getInBlockState.
    @Inject(method = "getInBlockState", at = @At("HEAD"), cancellable = true)
    private void vss$flightFeet(CallbackInfoReturnable<BlockState> result) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player)
                && !player.level().hasChunkAt(player.blockPosition())) result.setReturnValue(Blocks.AIR.defaultBlockState());
    }

    @Inject(method = "isInWall", at = @At("HEAD"), cancellable = true)
    private void vss$flightWall(CallbackInfoReturnable<Boolean> result) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player)
                && !player.level().hasChunkAt(player.blockPosition())) result.setReturnValue(false);
    }

    // Keep vanilla movement, collision resolution and validation. Only missing cells read as air.
    @WrapOperation(method = {"move", "getOnPos", "getBlockSpeedFactor", "getBlockStateOnLegacy", "getBlockStateOn"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState vss$flightBlock(Level level, BlockPos pos, Operation<BlockState> original) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player)
                && !level.hasChunkAt(pos)) return Blocks.AIR.defaultBlockState();
        return original.call(level, pos);
    }

    @WrapOperation(method = {"updateSwimming", "updateFluidOnEyes"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState vss$flightFluid(Level level, BlockPos pos, Operation<FluidState> original) {
        if ((Object)this instanceof ServerPlayer player && (PlayerFlight.skipping(player) || FlightCruise.skipping(player))
                && !level.hasChunkAt(pos)) return Fluids.EMPTY.defaultFluidState();
        return original.call(level, pos);
    }
}
