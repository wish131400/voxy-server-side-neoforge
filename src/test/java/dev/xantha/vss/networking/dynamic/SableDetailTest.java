package dev.xantha.vss.networking.dynamic;

import static dev.xantha.vss.networking.dynamic.DynamicFrame.*;
import static dev.xantha.vss.networking.dynamic.SableDetail.*;
import static org.junit.jupiter.api.Assertions.*;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.networking.server.state.PlayerRequestState;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class SableDetailTest {
    @BeforeAll static void boot() {
        dev.xantha.vss.testutil.MinecraftTestBootstrap.initialize();
    }

    @Test void notImpliedByWarfareSupport() {
        var state = new PlayerRequestState();
        state.setClientCapabilities(VSSConstants.CAPABILITY_WARFARE_REUSE | VSSConstants.CAPABILITY_DYNAMIC);
        assertFalse(state.supportsSableDetail());
        state.setClientCapabilities(VSSConstants.CAPABILITY_SABLE_DETAIL | VSSConstants.CAPABILITY_DYNAMIC);
        assertTrue(state.supportsSableDetail());
        assertFalse(state.supportsWarfareReuse());
    }

    @Test void statePalettePreservesAxisAndFallsBackForUnknownStates() {
        var builder = new AeronauticsSnapshot.Builder();
        var x = Blocks.OAK_LOG.defaultBlockState().setValue(BlockStateProperties.AXIS, Direction.Axis.X);
        var y = Blocks.OAK_LOG.defaultBlockState().setValue(BlockStateProperties.AXIS, Direction.Axis.Y);
        builder.add(1, 2, 3, x, null);
        builder.add(2, 2, 3, x, null);
        builder.add(2, 2, 4, y, null);
        Mesh mesh = builder.finish(3400);
        assertEquals(3, mesh.blocks());
        assertEquals(2, mesh.palette().size());
        assertSame(x, mesh.palette().get(0).resolve());
        assertSame(y, mesh.palette().get(1).resolve());
        assertNull(new Material(ResourceLocation.parse("vss:no_such_block"), 0).resolve());
        assertNull(new Material(ResourceLocation.parse("minecraft:oak_log"), 65535).resolve());
    }

    @Test void denseSectionsAndSmallBudgetsKeepLegacyCells() {
        var builder = new AeronauticsSnapshot.Builder();
        for (int i = 0; i <= MAX_BLOCKS; i++) {
            builder.add(i & 15, i >> 4 & 15, i >> 8, Blocks.STONE.defaultBlockState(), null);
        }
        assertNull(builder.finish(3400));
        var small = new AeronauticsSnapshot.Builder();
        small.add(1, 1, 1, Blocks.IRON_BLOCK.defaultBlockState(), null);
        assertNull(small.finish(4));
    }

    private static Ship roundTrip(int flags, Section section, Motion motion) {
        var ship = new Ship(new Vec3(1, 3, 5), new Vec3(1, 1, 1), 0, 0, 0, 1, section, motion);
        var item = new Item(SHIP, UUID.randomUUID(), 0, null, Vec3.ZERO, 0, 0, 0, 0, 0, ship);
        var buffer = new FriendlyByteBuf(Unpooled.buffer());
        try {
            encode(new DynamicFrame(Level.OVERWORLD.location(), flags, List.of(item)), buffer);
            assertTrue(buffer.readableBytes() <= item.cost() + 64);
            var decoded = decode(buffer);
            assertEquals(0, buffer.readableBytes());
            assertEquals(flags, decoded.flags());
            return decoded.items().getFirst().ship();
        } finally { buffer.release(); }
    }

    @Test void negotiatedBearingAndCrewDoNotAlterLegacyLayout() {
        var key = new BlockPos(-38400200, 300, 39100000);
        var mesh = new Mesh(List.of(Material.of(Blocks.IRON_BLOCK.defaultBlockState())),
                List.of(new Group(Kind.BEARING, key, Direction.NORTH,
                        List.of(new Piece(-8, 3, 1, 0), new Piece(8, -3, -1, 0)))));
        var patch = new Section(key.getX(), 288, key.getZ(), new int[]{42}, mesh);
        var motion = new Motion(List.of(new Spin(key, 333, -20, 0, 0, 0, 1)),
                List.of(new Rider(UUID.randomUUID(), new Vec3(-1.25, 2, 3))));
        var legacy = roundTrip(REUSE | 259, patch, motion);
        assertNull(legacy.patch().mesh());
        assertEquals(Motion.EMPTY, legacy.parts());
        assertArrayEquals(patch.cells(), legacy.patch().cells());
        var detail = roundTrip(SABLE_DETAIL | REUSE | 259, patch, motion);
        assertEquals(mesh, detail.patch().mesh());
        assertEquals(motion, detail.parts());
        assertEquals(motion, roundTrip(SABLE_DETAIL, null, motion).parts());
        var removed = roundTrip(SABLE_DETAIL, new Section(1, 0, 0, new int[0]), Motion.EMPTY);
        assertEquals(0, removed.patch().cells().length);
    }

    @Test void invalidMotionAndPaletteIndexAreRejected() {
        var spin = new Spin(BlockPos.ZERO, Float.NaN, 0, 0, 0, 0, 1);
        assertThrows(IllegalArgumentException.class, () ->
                roundTrip(SABLE_DETAIL, null, new Motion(List.of(spin), List.of())));
        var bad = new Mesh(List.of(), List.of(new Group(Kind.BODY, BlockPos.ZERO, Direction.UP,
                List.of(new Piece(0, 0, 0, 0)))));
        assertThrows(IllegalArgumentException.class, () ->
                roundTrip(SABLE_DETAIL, new Section(0, 0, 0, new int[]{1}, bad), Motion.EMPTY));
        assertThrows(IllegalArgumentException.class, () -> roundTrip(SABLE_DETAIL, null,
                new Motion(java.util.Collections.nCopies(MAX_PARTS + 1, spin), List.of())));
    }

    @Test void crossingDetailBoundaryDoesNotResendMeshesOnSmallOscillations() {
        assertTrue(withinRange(767 * 767, false));
        assertTrue(withinRange(770 * 770, true));
        assertFalse(withinRange(770 * 770, false));
        assertFalse(withinRange(833 * 833, true));
    }

    @Test void seatedRiderFollowsBankWithoutApplyingScaleTwice() {
        UUID player = UUID.randomUUID();
        var pose = new org.joml.Quaterniond().rotationZ(Math.PI / 2);
        var cache = new SableBridge.Cache();
        Vec3 origin = new Vec3(1200, 345, -1200);
        var crew = cache.motion(5, List.of(new Rider(player, origin.add(0, 2, 0))), origin, pose);
        assertEquals(player, crew.riders().getFirst().id());
        assertTrue(crew.riders().getFirst().offset().distanceTo(new Vec3(2, 0, 0)) < 1.e-6);
        assertEquals(Motion.EMPTY, cache.motion(7, List.of(), origin, pose));
    }

    @Test void reverseRotationAndStallAreBounded() {
        var spin = new Spin(BlockPos.ZERO, 45, -15, 0, 0, 0, 1);
        assertEquals(30, spin.at(50_000_000));
        assertEquals(45, spin.at(-1));
        assertEquals(-135, spin.at(5_000_000_000L));
        assertEquals(45, new Spin(BlockPos.ZERO, 45, 0, 0, 0, 0, 1).at(1_000_000_000));
    }
}
