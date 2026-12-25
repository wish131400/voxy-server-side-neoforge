package dev.xantha.vss.mixin.client;

import dev.xantha.vss.networking.client.DynamicRenderer;
import net.minecraft.client.renderer.GameRenderer;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(GameRenderer.class)
abstract class DynamicWorldProjectionMixin {
    // Both RenderSystem and LevelRenderer receive this same world matrix. The hand and
    // the separately constructed cull frustum must keep their own vanilla projections.
    @ModifyArg(method = "renderLevel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/GameRenderer;resetProjectionMatrix(Lorg/joml/Matrix4f;)V"),
            index = 0, require = 0)
    private Matrix4f vss$worldDepth(Matrix4f projection) {
        return DynamicRenderer.worldProjection(projection);
    }
}
