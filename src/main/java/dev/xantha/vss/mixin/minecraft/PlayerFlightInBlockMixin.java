package dev.xantha.vss.mixin.minecraft;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.xantha.vss.networking.server.hints.PlayerFlight;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Keep the optional in-block read separate from movement, fluid and ray checks.
@Mixin(Entity.class)
abstract class PlayerFlightInBlockMixin {
    @WrapOperation(method = "getInBlockState",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState vss$flightInBlock(Level level, BlockPos pos, Operation<BlockState> original) {
        if ((Object)this instanceof ServerPlayer player && PlayerFlight.skipping(player)
                && !level.hasChunkAt(pos)) return Blocks.AIR.defaultBlockState();
        return original.call(level, pos);
    }
}
