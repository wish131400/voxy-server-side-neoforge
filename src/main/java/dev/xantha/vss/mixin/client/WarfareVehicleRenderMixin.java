package dev.xantha.vss.mixin.client;

import dev.xantha.vss.networking.client.DynamicRenderer;
import dev.xantha.vss.networking.client.FarPlayerClientRenderer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArgs;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.injection.invoke.arg.Args;

/** Adjust only this draw call. The native cache and its velocity prediction remain untouched. */
@Pseudo
@Mixin(targets = "com.atsuishio.superbwarfare.client.renderer.SyncedEntityWorldRenderer", remap = false)
abstract class WarfareVehicleRenderMixin {
    @Inject(method = "createExtendedProjection(Lorg/joml/Matrix4f;)Lorg/joml/Matrix4f;",
            at = @At("HEAD"), cancellable = true, require = 0, remap = false)
    private void vss$useWorldDepth(Matrix4f original, CallbackInfoReturnable<Matrix4f> result) {
        if (DynamicRenderer.usesWorldDepth(original)) result.setReturnValue(new Matrix4f(original));
    }

    @ModifyArgs(method = "onRenderLevelStage", require = 0, remap = false,
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;render"
                    + "(Lnet/minecraft/world/entity/Entity;DDDFFLcom/mojang/blaze3d/vertex/PoseStack;"
                    + "Lnet/minecraft/client/renderer/MultiBufferSource;I)V"))
    private void vss$vehiclePosition(Args args, RenderLevelStageEvent event) {
        Vec3 position = DynamicRenderer.nativePosition(args.get(0));
        Vec3 camera = event.getCamera().getPosition();
        if (position != null) {
            args.set(1, position.x - camera.x);
            args.set(2, position.y - camera.y);
            args.set(3, position.z - camera.z);
        } else {
            position = camera.add(args.<Double>get(1), args.<Double>get(2), args.<Double>get(3));
        }
        FarPlayerClientRenderer.recordNativeDraw(args.get(0), position, args.get(4));
    }
}
