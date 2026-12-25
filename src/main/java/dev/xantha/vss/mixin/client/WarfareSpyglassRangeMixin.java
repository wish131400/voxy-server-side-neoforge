package dev.xantha.vss.mixin.client;

import dev.xantha.vss.client.prediction.SpyglassPredictionRange;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/** Only the range label consumes this result. Gameplay and targeting retain vanilla clipping. */
@Pseudo
@Mixin(targets = "com.atsuishio.superbwarfare.client.overlay.SpyglassRangeOverlay", remap = false)
abstract class WarfareSpyglassRangeMixin {
    @Redirect(method = "render", require = 0, remap = false,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/Level;clip"
                    + "(Lnet/minecraft/world/level/ClipContext;)Lnet/minecraft/world/phys/BlockHitResult;"))
    private BlockHitResult vss$range(Level level, ClipContext context) {
        return SpyglassPredictionRange.onMiss(level, context, level.clip(context));
    }
}
