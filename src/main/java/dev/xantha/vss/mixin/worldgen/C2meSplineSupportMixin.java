package dev.xantha.vss.mixin.worldgen;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;

/** Client-only marker. The plugin validates the live method before adding a worker-only branch. */
@Pseudo
@Mixin(targets = "com.ishland.c2me.opts.dfc.common.gen.jvm.SplineSupport", remap = false)
public abstract class C2meSplineSupportMixin {}
