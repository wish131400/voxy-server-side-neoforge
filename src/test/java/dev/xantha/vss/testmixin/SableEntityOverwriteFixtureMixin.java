package dev.xantha.vss.testmixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/** Mirrors Sable's priority-1100 Entity#getInBlockState @Overwrite and fluid WrapOperation. */
@Mixin(value = Entity.class, priority = 1100)
public abstract class SableEntityOverwriteFixtureMixin {
    @Shadow private BlockState inBlockState;
    @Shadow private BlockPos blockPosition;
    @Shadow public abstract Level level();

    @Unique private BlockPos sableFixture$inBlockStatePos = BlockPos.ZERO;

    @Overwrite
    public BlockState getInBlockState() {
        if (this.inBlockState == null) {
            this.inBlockState = this.level().getBlockState(this.blockPosition);
            this.sableFixture$inBlockStatePos = this.blockPosition;
        }
        return this.inBlockState;
    }

    @WrapOperation(method = "updateFluidOnEyes",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState sableFixture$occludeFluidOnEyes(Level level, BlockPos pos, Operation<FluidState> original) {
        return original.call(level, pos);
    }
}
