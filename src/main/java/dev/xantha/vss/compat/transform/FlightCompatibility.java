package dev.xantha.vss.compat.transform;

import org.spongepowered.asm.service.MixinService;

/** Decide before transforming Entity or ChunkMap. Do not initialize any game or optional mod classes here. */
public final class FlightCompatibility {
    private FlightCompatibility() {}

    public static boolean allowHooks() {
        var service = MixinService.getService();
        String reason = null;
        if (Boolean.getBoolean("vss.disableFlightHooks")) reason = "vss.disableFlightHooks";
        else {
            try (var descriptor = service.getResourceAsStream("projectmach.mixins.json")) {
                if (descriptor != null || net.neoforged.fml.loading.LoadingModList.get().getModFileById("projectmach") != null)
                    reason = "ProjecT MACH";
            } catch (Exception | LinkageError unavailable) {
                reason = "mod lookup failed (" + unavailable + ")";
            }
        }
        if (reason != null) service.getLogger("vss").info("VSS flight hooks disabled: {}", reason);
        return reason == null;
    }
}
