package dev.xantha.vss.networking.client;

import static dev.xantha.vss.networking.dynamic.SableDetail.*;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.xantha.vss.networking.dynamic.DynamicFrame.Section;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.*;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ItemBlockRenderTypes;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.texture.OverlayTexture;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/** Cached block states only. Model handles are resolved against the active resource pack at draw time. */
final class SableModel {
    final int[] coarse;
    final long bytes;
    private final Mesh mesh;
    private final BlockState[] states;
    private final int blocks;
    private boolean unsupported;

    SableModel(Section patch, long available) {
        coarse = patch.cells();
        Mesh detail = patch.mesh();
        long base = 96L + coarse.length * 4L;
        long extra = detail == null ? 0 : 160L + detail.blocks() * 48L + detail.groups().size() * 144L
                + detail.palette().size() * 224L + detail.cost();
        if (base + extra > available) detail = null;
        mesh = detail;
        blocks = mesh == null ? 0 : mesh.blocks();
        bytes = base + (mesh == null ? 0 : extra);
        states = mesh == null ? null : new BlockState[mesh.palette().size()];
        if (states != null) for (int i = 0; i < states.length; i++) {
            states[i] = mesh.palette().get(i).resolve();
            if (states[i] == null || states[i].isAir()) unsupported = true;
        }
    }

    int draw(PoseStack stack, MultiBufferSource buffers, Vec3 base, Vec3 pivot, Motion motion,
             long elapsed, int budget) {
        if (unsupported || mesh == null || blocks > budget) return 0;
        var renderer = Minecraft.getInstance().getBlockRenderer();
        try {
            for (Group group : mesh.groups()) {
                stack.pushPose();
                try {
                    if (group.kind() == Kind.BODY) stack.translate(base.x, base.y, base.z);
                    else {
                        Spin spin = null;
                        for (Spin candidate : motion.spins()) {
                            if (candidate.controller().equals(group.controller())) { spin = candidate; break; }
                        }
                        transform(stack, group, pivot, spin, elapsed);
                    }
                    for (Piece p : group.pieces()) {
                        BlockState state = states[p.material()];
                        BakedModel model = group.kind() == Kind.PROPELLER
                                ? blade(mesh.palette().get(p.material()), state) : renderer.getBlockModel(state);
                        if (model == null) continue;
                        stack.pushPose();
                        try {
                            stack.translate(p.x(), p.y(), p.z());
                            var output = buffers.getBuffer(ItemBlockRenderTypes.getRenderType(state, false));
                            renderer.getModelRenderer().renderModel(stack.last(), output, state, model, 1, 1, 1,
                                    LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY);
                        } finally { stack.popPose(); }
                    }
                } finally { stack.popPose(); }
            }
            return blocks;
        } catch (RuntimeException | LinkageError incompatible) {
            unsupported = true;
            // Do not draw a second mesh on top of any quads already submitted this frame.
            return blocks;
        }
    }

    static void transform(PoseStack stack, Group group, Vec3 pivot, Spin spin, long elapsed) {
        Direction dir = group.facing();
        BlockPos origin = group.controller();
        if (group.kind() == Kind.BEARING) origin = origin.relative(dir);
        stack.translate(origin.getX() + .5 - pivot.x, origin.getY() + .5 - pivot.y, origin.getZ() + .5 - pivot.z);
        if (spin != null) {
            if (group.kind() == Kind.BEARING) {
                // Gyroscopic bearings tilt about a point behind the first attached block.
                stack.translate(-.75 * dir.getStepX(), -.75 * dir.getStepY(), -.75 * dir.getStepZ());
                stack.mulPose(spin.tilt());
                stack.translate(.75 * dir.getStepX(), .75 * dir.getStepY(), .75 * dir.getStepZ());
            }
            float radians = (float)Math.toRadians(spin.at(elapsed));
            stack.mulPose(switch (dir.getAxis()) {
                case X -> new Quaternionf().rotationX(radians);
                case Y -> new Quaternionf().rotationY(radians);
                case Z -> new Quaternionf().rotationZ(radians);
            });
        }
        if (group.kind() == Kind.PROPELLER) {
            stack.mulPose(dir.getRotation());
            stack.translate(0, .1875, 0);
        }
        stack.translate(-.5, -.5, -.5);
    }

    private static final Map<String, Optional<MethodHandle>> BLADES = new HashMap<>();
    private static BakedModel blade(Material material, BlockState state) {
        String path = material.block().getPath();
        if (!material.block().getNamespace().equals("aeronautics") || !switch (path) {
            case "andesite_propeller", "wooden_propeller", "smart_propeller" -> true;
            default -> false;
        }) return null;
        var reversed = state.getBlock().getStateDefinition().getProperty("reversed");
        String name = path.toUpperCase(Locale.ROOT)
                + (reversed != null && Boolean.TRUE.equals(state.getValue(reversed)) ? "_REVERSED" : "");
        MethodHandle handle = BLADES.computeIfAbsent(name, SableModel::partialModel).orElse(null);
        if (handle == null) return null;
        try { return (BakedModel)handle.invokeExact(); }
        catch (Throwable t) {
            if (t instanceof Error e && !(e instanceof LinkageError)) throw e;
            return null;
        }
    }

    private static Optional<MethodHandle> partialModel(String field) {
        try {
            Object partial = Class.forName("dev.eriksonn.aeronautics.index.AeroPartialModels").getField(field).get(null);
            return Optional.of(MethodHandles.publicLookup().findVirtual(partial.getClass(), "get",
                    MethodType.methodType(BakedModel.class)).bindTo(partial));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError absent) { return Optional.empty(); }
    }
}
