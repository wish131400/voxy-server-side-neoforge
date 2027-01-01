package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.mixin.voxy.VoxyPredictionPlugin;
import java.io.ByteArrayInputStream;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.service.IMixinService;
import org.spongepowered.asm.service.MixinService;

class PlayerFlightCompatibilityTest {
    @Test void sublevelCollisionOnlySuppressesTheOwnedRead() throws Exception {
        String owner = "dev/ryanhcode/sable/mixin/entity/entity_sublevel_collision/EntityMixin.class";
        byte[] bytes = new byte[0];
        String jar = System.getProperty("vss.sableFlightJar");
        if (jar != null) try (var zip = new ZipFile(jar)) {
            bytes = zip.getInputStream(zip.getEntry(owner)).readAllBytes();
            var node = new org.objectweb.asm.tree.ClassNode();
            new org.objectweb.asm.ClassReader(bytes).accept(node, org.objectweb.asm.ClassReader.SKIP_CODE);
            assertTrue(node.methods.stream().anyMatch(method -> method.name.equals("getInBlockState")));
        }
        var plugin = new VoxyPredictionPlugin();
        var enabled = VoxyPredictionPlugin.class.getDeclaredField("flightHooks");
        enabled.setAccessible(true);
        enabled.set(plugin, true);
        String target = "net.minecraft.world.entity.Entity";
        String prefix = "dev.xantha.vss.mixin.minecraft.PlayerFlight";
        try (var services = mockStatic(MixinService.class)) {
            var service = mock(IMixinService.class);
            services.when(MixinService::getService).thenReturn(service);
            assertTrue(plugin.shouldApplyMixin(target, prefix + "InBlockMixin"));
            when(service.getResourceAsStream(owner)).thenReturn(new ByteArrayInputStream(bytes));
            assertFalse(plugin.shouldApplyMixin(target, prefix + "InBlockMixin"));
            assertTrue(plugin.shouldApplyMixin(target, prefix + "MovementMixin"));
        }
    }
}
