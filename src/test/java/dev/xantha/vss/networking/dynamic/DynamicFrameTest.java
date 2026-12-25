package dev.xantha.vss.networking.dynamic;

import static dev.xantha.vss.networking.dynamic.DynamicFrame.*;
import static org.junit.jupiter.api.Assertions.*;
import io.netty.buffer.Unpooled;
import java.util.List;
import java.util.UUID;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class DynamicFrameTest {
    @BeforeAll static void boot() {
        dev.xantha.vss.testutil.MinecraftTestBootstrap.initialize();
    }

    @Test void roundTripEveryKindAndBoundWireCost() {
        var dim = Level.OVERWORLD.location();
        UUID id = UUID.randomUUID();
        var section = new Section(-16, 96, 32, new int[]{ 0x1234, (511 << 16) | 0xabcd });
        var ship = new Ship(new Vec3(2, 4, 6), new Vec3(1, 1, 1), 0, 0, 0, 1, section);
        var items = List.of(new Item(SHIP, id, 0, null, Vec3.ZERO, 0, 0, 0, 0, 0, ship),
                new Item(VEHICLE, id, 999, dim, Vec3.ZERO, 90, 30, 15, 12, 20, null),
                new Item(BLAST, id, 1, null, Vec3.ZERO, 8, 0, 0, 0, 0, null),
                new Item(MISSILE, id, 12, null, Vec3.ZERO, 0, 0, 0, 0, 0, null),
                new Item(SHELL, id, 42, null, Vec3.ZERO, 0, 0, 0, 0, 0, null),
                new Item(REMOVE, id, 0, null, Vec3.ZERO, 0, 0, 0, 0, 0, null));
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            DynamicFrame.encode(new DynamicFrame(dim, 259, items), b);
            assertTrue(b.readableBytes() <= 64 + items.stream().mapToInt(Item::cost).sum());
            var decoded = DynamicFrame.decode(b);
            assertEquals(259, decoded.flags());
            assertEquals(dim, decoded.dimension());
            assertEquals(items.subList(1, 6), decoded.items().subList(1, 6));
            assertArrayEquals(section.cells(), decoded.items().get(0).ship().patch().cells());
            assertEquals(0, b.readableBytes());
        } finally { b.release(); }
    }

    @Test void rejectOversizedPacketsAndNonfinitePositions() {
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer());
        try {
            b.writeZero(MAX_BYTES + 1);
            assertThrows(IllegalArgumentException.class, () -> DynamicFrame.decode(b));
            b.clear();
            b.writeResourceLocation(Level.OVERWORLD.location());
            b.writeVarInt(0);
            b.writeVarInt(MAX_ITEMS + 1);
            assertThrows(IllegalArgumentException.class, () -> DynamicFrame.decode(b));
            b.clear();
            var invalid = new Item(BLAST, UUID.randomUUID(), 0, null, new Vec3(Double.NaN, 0, 0), 1, 0, 0, 0, 0, null);
            DynamicFrame.encode(new DynamicFrame(Level.OVERWORLD.location(), 0, List.of(invalid)), b);
            assertThrows(IllegalArgumentException.class, () -> DynamicFrame.decode(b));
        } finally { b.release(); }
    }

    @Test void distanceAndCredit() {
        assertEquals(2, DynamicRules.interval(512 * 512));
        assertEquals(4, DynamicRules.interval(513 * 513));
        assertEquals(10, DynamicRules.interval(1025 * 1025));
        assertEquals(12500, DynamicRules.allowance(1, 2, 0));
        assertEquals(12500, DynamicRules.allowance(1, 300, 12500));
        assertTrue(DynamicRules.allowance(16, 10, 0) <= MAX_BYTES);
    }

    @Test void distinguishAmmoAndDisabledFeatures() {
        assertEquals(0, DynamicRules.projectile("projectile", false, true, 8));
        assertEquals(0, DynamicRules.projectile("taser_bullet", true, true, 7));
        assertEquals(SHELL, DynamicRules.projectile("cannon_shell", false, true, 3));
        assertEquals(SHELL, DynamicRules.projectile("mk_82", false, true, 3));
        assertEquals(MISSILE, DynamicRules.projectile("agm_65", false, true, 3));
        assertEquals(0, DynamicRules.projectile("javelin_missile", true, false, 8));
        assertEquals(0, DynamicRules.projectile("lav_150", true, true, 8));
    }

    @Test void motionDeltaRequiresNegotiationAndRejectsBadAngles() {
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer());
        var dim = Level.OVERWORLD.location();
        var id = UUID.randomUUID();
        try {
            var delta = Item.motion(id, new VehicleMotion(1.25f, -2.5f, 278));
            DynamicFrame.encode(new DynamicFrame(dim, REUSE | 259, List.of(delta)), b);
            var result = DynamicFrame.decode(b);
            assertEquals(List.of(delta), result.items());
            assertEquals(259, result.flags() & ~REUSE);
            assertEquals(0, b.readableBytes());
            b.clear();
            DynamicFrame.encode(new DynamicFrame(dim, 259, List.of(delta)), b);
            assertThrows(IllegalArgumentException.class, () -> DynamicFrame.decode(b));
            b.clear();
            DynamicFrame.encode(new DynamicFrame(dim, REUSE, List.of(Item.motion(id,
                    new VehicleMotion(Float.NaN, 0, 0)))), b);
            assertThrows(IllegalArgumentException.class, () -> DynamicFrame.decode(b));
        } finally { b.release(); }
    }

    @Test void localTurretsAreBoundedAndOptIn() {
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer());
        var dim = Level.OVERWORLD.location();
        var key = UUID.randomUUID();
        try {
            var pose = Item.localTurret(key, 321, 150, -30);
            DynamicFrame.encode(new DynamicFrame(dim, REUSE, List.of()), b);
            int header = b.readableBytes();
            b.clear();
            DynamicFrame.encode(new DynamicFrame(dim, REUSE, List.of(pose)), b);
            assertEquals(pose.cost(), b.readableBytes() - header);
            assertEquals(List.of(pose), DynamicFrame.decode(b).items());
            assertEquals(0, b.readableBytes());
            b.clear();
            DynamicFrame.encode(new DynamicFrame(dim, 1, List.of(pose)), b);
            assertThrows(IllegalArgumentException.class, () -> DynamicFrame.decode(b));
            b.clear();
            DynamicFrame.encode(new DynamicFrame(dim, REUSE,
                    List.of(Item.localTurret(key, 321, Float.NaN, 0))), b);
            assertThrows(IllegalArgumentException.class, () -> DynamicFrame.decode(b));
        } finally { b.release(); }
        var state = new dev.xantha.vss.networking.server.state.PlayerRequestState();
        state.setClientCapabilities(dev.xantha.vss.common.VSSConstants.CAPABILITY_WARFARE_REUSE);
        assertFalse(state.supportsLocalTurret());
        state.setClientCapabilities(dev.xantha.vss.common.VSSConstants.CAPABILITY_LOCAL_TURRET);
        assertTrue(state.supportsLocalTurret());
    }

    @Test void receiptIsBoundedAndCanWithdrawAllIds() {
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer());
        var dim = Level.OVERWORLD.location();
        try {
            for (int[] ids : new int[][]{{1, 42, 273}, {}, new int[MAX_ITEMS]}) {
                WarfareReceipt.encode(new WarfareReceipt(dim, ids), b);
                var receipt = WarfareReceipt.decode(b);
                assertEquals(dim, receipt.dimension());
                assertArrayEquals(ids, receipt.ids());
                assertEquals(0, b.readableBytes());
            }
            b.writeResourceLocation(dim);
            b.writeVarIntArray(new int[MAX_ITEMS + 1]);
            assertThrows(RuntimeException.class, () -> WarfareReceipt.decode(b));
        } finally { b.release(); }
    }

    @Test void rollingDirectionStopsAndDoesNotSpinOnTeleport() {
        assertEquals(1, VehicleMotion.travel(new Vec3(-1, 0, 0), 90), 0.0001);
        assertEquals(-1, VehicleMotion.travel(new Vec3(1, 0, 0), 90), 0.0001);
        assertEquals(0, VehicleMotion.travel(Vec3.ZERO, 0));
        assertEquals(0, VehicleMotion.travel(new Vec3(0, 0, 200), 0));
        assertEquals(new VehicleMotion(5, -5, 25),
                VehicleMotion.ZERO.interpolate(new VehicleMotion(10, -10, 50), .5f));
    }

    @Test void originalCapabilityDoesNotOptIntoReuse() {
        var state = new dev.xantha.vss.networking.server.state.PlayerRequestState();
        state.setClientCapabilities(dev.xantha.vss.common.VSSConstants.CAPABILITY_DYNAMIC);
        assertTrue(state.supportsDynamic());
        assertFalse(state.supportsWarfareReuse());
        state.setClientCapabilities(dev.xantha.vss.common.VSSConstants.CAPABILITY_DYNAMIC
                | dev.xantha.vss.common.VSSConstants.CAPABILITY_WARFARE_REUSE);
        assertTrue(state.supportsWarfareReuse());
    }
}
