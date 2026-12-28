package dev.xantha.vss.mixin.minecraft;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LivingEntity.class)
abstract class PlayerFlightTravelMixin {
    // Keep vanilla movement, collision resolution and validation. Only missing cells read as air.
    @WrapOperation(method = {"travel"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState vss$flightBlock(Level level, BlockPos pos, Operation<BlockState> original) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player)
                && !level.hasChunkAt(pos)) return Blocks.AIR.defaultBlockState();
        return original.call(level, pos);
    }

    @WrapOperation(method = {"travel"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState vss$flightFluid(Level level, BlockPos pos, Operation<FluidState> original) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player)
                && !level.hasChunkAt(pos)) return Fluids.EMPTY.defaultFluidState();
        return original.call(level, pos);
    }
}
