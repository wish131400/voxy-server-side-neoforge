package dev.xantha.vss.mixin.voxy;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** Optional, client-only adaptations. Each target must pass its own instruction checks. */
@Pseudo
@Mixin(targets = {
        "me.cortex.voxy.common.world.ActiveSectionTracker",
        "me.cortex.voxy.client.core.RenderResourceReuse",
        "me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager",
        "me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager$ComputeMemoryCopy"
}, remap = false)
public abstract class VoxyResidencyMixin { }
