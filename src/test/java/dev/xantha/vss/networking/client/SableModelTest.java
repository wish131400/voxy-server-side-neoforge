package dev.xantha.vss.networking.client;

import static dev.xantha.vss.networking.dynamic.SableDetail.*;
import static org.junit.jupiter.api.Assertions.*;
import com.mojang.blaze3d.vertex.PoseStack;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3f;
import org.junit.jupiter.api.Test;

class SableModelTest {
    @Test void bearingRotatesBladeAroundAdjacentBlockInPlotSpace() {
        var p = new BlockPos(28123456, 90, -27912345);
        var group = new Group(Kind.BEARING, p, Direction.NORTH, List.of());
        var spin = new Spin(p, 0, 90, 0, 0, 0, 1);
        var stack = new PoseStack();
        SableModel.transform(stack, group, Vec3.atCenterOf(p), spin, 50_000_000);
        var center = stack.last().pose().transformPosition(new Vector3f(.5f, .5f, .5f));
        var tip = stack.last().pose().transformPosition(new Vector3f(3.5f, .5f, .5f));
        assertTrue(center.equals(new Vector3f(0, 0, -1), .0001f));
        assertTrue(tip.equals(new Vector3f(0, 3, -1), .0001f));
    }

    @Test void smallPropellerIsAlignedToAllSixFacings() {
        for (Direction dir : Direction.values()) {
            var stack = new PoseStack();
            var group = new Group(Kind.PROPELLER, BlockPos.ZERO, dir, List.of());
            SableModel.transform(stack, group, new Vec3(.5, .5, .5), new Spin(BlockPos.ZERO, 85, 0, 0, 0, 0, 1), 0);
            var center = stack.last().pose().transformPosition(new Vector3f(.5f, .5f, .5f));
            assertTrue(center.equals(new Vector3f(dir.getStepX(), dir.getStepY(), dir.getStepZ()).mul(.1875f), .0001f));
        }
    }
}
