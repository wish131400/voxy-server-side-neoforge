package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.VoxyRootOrder;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.spongepowered.asm.mixin.*;
import org.spongepowered.asm.mixin.injection.*;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Voxy walks its pending roots in hash order, which leaves the ground around the player for last. */
@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.util.RingTracker", remap = false)
public abstract class VoxyRootOrderMixin {
    @Shadow @Final private Long2ByteOpenHashMap operations;
    @Shadow private int centerX;
    @Shadow private int centerZ;
    @Unique private VoxyRootOrder vss$order;

    @Inject(method = {"fillRing", "moveX", "moveZ"}, at = @At("HEAD"), require = 3)
    private void vss$operationsChange(CallbackInfo ci) { vss$order = null; }

    @Redirect(method = "process", at = @At(value = "INVOKE",
            target = "Lit/unimi/dsi/fastutil/longs/Long2ByteMap$FastEntrySet;fastIterator()Lit/unimi/dsi/fastutil/objects/ObjectIterator;"),
            require = 1)
    private ObjectIterator<Long2ByteMap.Entry> vss$nearestFirst(Long2ByteMap.FastEntrySet entries) {
        if (vss$order == null) vss$order = new VoxyRootOrder(operations, centerX, centerZ);
        return vss$order;
    }
}
