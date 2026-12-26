package dev.xantha.vss.networking.dynamic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.networking.dynamic.AeronauticsSnapshot.VehicleLookup;
import dev.xantha.vss.networking.dynamic.DynamicFrame.Section;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

public class SableTrackingTest {
    @BeforeAll static void boot() {
        dev.xantha.vss.testutil.MinecraftTestBootstrap.initialize();
    }

    public static class Legacy {
        public Entity getContaining(Entity seat) { return seat; }
    }

    public static final class Current extends Legacy {
        public Entity getVehicleSubLevel(Entity rider) { return rider; }
    }

    @Test void legacyUsesSeatInPlotSpaceAndSkipsDismounts() throws Throwable {
        var lookup = VehicleLookup.bind(new Legacy(), Entity.class);
        var rider = mock(Entity.class);
        var seat = mock(Entity.class);
        when(rider.getVehicle()).thenReturn(seat).thenReturn(null);
        assertSame(seat, lookup.ship(rider));
        assertNull(lookup.ship(rider));
    }

    @Test void nativeVehicleLookupTakesPriority() throws Throwable {
        var rider = mock(Entity.class);
        assertSame(rider, VehicleLookup.bind(new Current(), Entity.class).ship(rider));
        verify(rider, never()).getVehicle();
        assertThrows(NoSuchMethodException.class, () -> VehicleLookup.bind(new Object(), Entity.class));
    }

    @Test void nativeTrackingIsPerObserverAndIndependentOfDefaultDistance() {
        UUID near = UUID.randomUUID(), far = UUID.randomUUID();
        var tracking = Set.of(near);
        assertFalse(SableBridge.needsProxy(tracking, near, 500 * 500, 1024 * 1024));
        assertTrue(SableBridge.needsProxy(tracking, far, 500 * 500, 1024 * 1024));
        assertTrue(SableBridge.needsProxy(Set.of(), near, 200 * 200, 1024 * 1024));
        assertFalse(SableBridge.needsProxy(Set.of(), far, 1025 * 1025, 1024 * 1024));
    }

    @Test void returningBeforeRemovalDeletesStaleSectionsFirst() {
        var old = new Section(16, 32, -48, new int[]{17});
        var replacement = new Section(0, 0, 0, new int[]{24});
        var known = Map.of(new BlockPos(16, 32, -48), old);
        var live = Map.of(BlockPos.ZERO, replacement);
        var delete = DynamicSync.nextPatch(known, live);
        assertEquals(new BlockPos(16, 32, -48), new BlockPos(delete.x(), delete.y(), delete.z()));
        assertEquals(0, delete.cells().length);
        assertSame(replacement, DynamicSync.nextPatch(Map.of(), live));
        assertNull(DynamicSync.nextPatch(live, live));
    }
}
