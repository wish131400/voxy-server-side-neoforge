package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.VoxyNativeCache;
import dev.xantha.vss.compat.VoxySectionData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "me.cortex.voxy.common.world.WorldSection", remap = false)
public abstract class VoxyColdSectionMixin implements VoxyNativeCache.Entry {
    @Unique private volatile VoxySectionData vss$packed;
    @Unique private volatile VoxyNativeCache.Job vss$cooling;
    @Override public VoxyNativeCache.Job vss$job() { return vss$cooling; }
    @Override public void vss$job(VoxyNativeCache.Job job) { vss$cooling = job; }
    @Override public VoxySectionData vss$coldData() { return vss$packed; }
    @Override public void vss$coldData(VoxySectionData value) { vss$packed = value; }

    @Inject(method = "primeForReuse()V", at = @At("HEAD"), require = 1)
    private void vss$restore(CallbackInfo callback) { VoxyNativeCache.restore(this); }

    @Inject(method = "_releaseArray()V", at = @At("HEAD"), cancellable = true, require = 1)
    private void vss$discard(CallbackInfo callback) {
        if (VoxyNativeCache.discard(this)) callback.cancel();
    }
}
