package dev.xantha.vss.mixin.client;

import java.util.LinkedHashSet;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** LOD models drop the move_ prefix. Keep their pivots alive before static bones are merged. */
@Pseudo
@Mixin(targets = "com.atsuishio.superbwarfare.resource.model.VehicleLODModelReloadListener", remap = false)
abstract class WarfareRotorBakeMixin {
    @ModifyArg(method = "apply", index = 0, require = 0, remap = false,
            at = @At(value = "INVOKE", target = "Lcom/github/mcmodderanchor/simplebedrockmodel/v2/common/model/baked/BakerOptions;"
                    + "withPreservedBoneRegexes(Ljava/util/Set;)Lcom/github/mcmodderanchor/simplebedrockmodel/v2/common/model/baked/BakerOptions;"))
    private Set<String> vss$keepRotors(Set<String> patterns) {
        Set<String> copy = new LinkedHashSet<>(patterns);
        copy.add("^(?:propeller|tailPropeller)$");
        return copy;
    }
}
