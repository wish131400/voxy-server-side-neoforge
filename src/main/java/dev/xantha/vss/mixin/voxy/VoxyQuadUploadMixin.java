package dev.xantha.vss.mixin.voxy;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** The plugin checks the uploader's instruction contract before editing it. */
@Pseudo
@Mixin(targets = {
        "me.cortex.voxy.client.core.rendering.hierachical.AsyncNodeManager",
        "me.cortex.voxy.client.core.rendering.section.backend.mdic.MDICSectionRenderer",
        "me.cortex.voxy.client.core.rendering.section.geometry.BasicAsyncGeometryManager"
}, remap = false)
public abstract class VoxyQuadUploadMixin { }
