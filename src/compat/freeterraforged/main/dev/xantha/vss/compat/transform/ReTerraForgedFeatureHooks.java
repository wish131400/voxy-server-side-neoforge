package dev.xantha.vss.compat.transform;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.objectweb.asm.tree.MethodNode;
import org.spongepowered.asm.service.MixinService;

/**
 * ReTerraForged 0.0.9 asks level.getLevel() for its rivers in ConfiguredFeature.place, SeagrassFeature.place and
 * KelpFeature.place. A prediction level has no server world, so every tree, boulder and water plant failed there.
 */
public final class ReTerraForgedFeatureHooks {
    private static final String MIXINS = "raccoonman.reterraforged.mixin.";

    private ReTerraForgedFeatureHooks() { }

    /** RTF's mixin for a class of the game, which earlier releases do not have. */
    public static String mixin(String target) {
        return MIXINS + (target.endsWith("ConfiguredFeature") ? "MixinConfiguredFeature" : "MixinWaterPlantFeature");
    }

    public static boolean released(String target) {
        try (InputStream mixin = MixinService.getService().getResourceAsStream(mixin(target).replace('.', '/') + ".class")) {
            return mixin != null;
        } catch (IOException unreadable) {
            return true; // adapt() names what it finds, or misses, in the class.
        }
    }

    /** One log line per class; a hook of another shape is left as it is. */
    public static void adapt(String target, List<MethodNode> merged) {
        int changed = FreeTerraForgedDecorationTransformer.instrumentHooks(merged);
        var log = MixinService.getService().getLogger("VSS");
        if (changed > 0) log.info("[vss] ReTerraForged's river test in " + target + " now answers prediction levels too");
        else if (!merged.isEmpty() && !FreeTerraForgedDecorationTransformer.askServerWorld(merged))
            log.info("[vss] ReTerraForged's river test in " + target + " does not ask for the server world itself; left as it is");
        else log.error("[vss] hook unavailable: reterraforged-features -> " + target + ".place (" + (merged.isEmpty()
                ? "nothing was merged from " + mixin(target) : "its random state lookup changed")
                + "); predicted features of this kind may be missing");
    }
}
