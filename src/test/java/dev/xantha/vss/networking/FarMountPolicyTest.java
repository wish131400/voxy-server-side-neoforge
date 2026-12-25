package dev.xantha.vss.networking;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.xantha.vss.networking.payloads.FarPlayersS2CPayload.VehicleSnapshot;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;

class FarMountPolicyTest {
    private static final ResourceLocation POKEMON = ResourceLocation.fromNamespaceAndPath("cobblemon", "pokemon");
    private static final ResourceLocation HORSE = ResourceLocation.fromNamespaceAndPath("minecraft", "horse");

    @Test
    void trackedPokemonRiderWinsOutsideBothDistanceThresholdsInEitherPacketOrder() {
        // The real player may be mounted before the proxy update, or vice versa.
        assertTrue(FarMountPolicy.preferTrackedRider(false, POKEMON, false));
        assertTrue(FarMountPolicy.preferTrackedRider(false, null, true));
        assertTrue(FarMountPolicy.preferTrackedRider(false, POKEMON, true));
        assertFalse(FarMountPolicy.preferTrackedRider(false, null, false));
        assertTrue(FarMountPolicy.preferTrackedRider(true, HORSE, false));
    }

    @Test
    void oldServersCannotAttachProxiesEvenWithFullOrNestedPokemonData() {
        VehicleSnapshot horse = snapshot(HORSE, true);
        for (boolean full : new boolean[] {false, true}) {
            VehicleSnapshot pokemon = snapshot(POKEMON, full);
            assertTrue(FarMountPolicy.hasNativeSeat(new VehicleSnapshot[] {pokemon}));
            assertTrue(FarMountPolicy.hasNativeSeat(new VehicleSnapshot[] {horse, pokemon}));
            assertTrue(FarMountPolicy.hasNativeSeat(new VehicleSnapshot[] {pokemon, horse}));
        }
    }

    @Test
    void dismountAndOrdinaryVehicleChangesRestoreNormalReplay() {
        assertFalse(FarMountPolicy.hasNativeSeat(null));
        assertFalse(FarMountPolicy.hasNativeSeat(new VehicleSnapshot[0]));
        assertFalse(FarMountPolicy.hasNativeSeat(new VehicleSnapshot[] {null, snapshot(null, false)}));
        for (String id : new String[] {"minecraft:horse", "minecraft:boat", "create:contraption",
                "northstar:rocket_contraption", "superbwarfare:lav_150", "cobblemon:poke_ball", "other:pokemon"}) {
            ResourceLocation type = ResourceLocation.fromNamespaceAndPath(id.split(":")[0], id.split(":")[1]);
            assertFalse(FarMountPolicy.requiresNativeSeat(type), id);
            assertFalse(FarMountPolicy.hasNativeSeat(new VehicleSnapshot[] {snapshot(type, true)}), id);
            assertFalse(FarMountPolicy.preferTrackedRider(false, type, false), id);
        }
    }

    private static VehicleSnapshot snapshot(ResourceLocation type, boolean full) {
        return new VehicleSnapshot(179247, type, -31.09, 126, -888.04, 0, 0, 0, 0,
                false, false, false, false, 0, full, null, full ? new byte[] {1} : null);
    }
}
