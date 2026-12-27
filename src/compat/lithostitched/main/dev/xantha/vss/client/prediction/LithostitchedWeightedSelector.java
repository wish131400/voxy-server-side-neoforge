package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.VSSLogger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.core.Holder;
import net.minecraft.world.level.levelgen.feature.configurations.FeatureConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;

/** Client: the features a lithostitched:weighted_selector chooses from. */
final class LithostitchedWeightedSelector {
    /** share: how often the selector takes this feature. The shares of one selector add up to 1. */
    record Branch(PlacedFeature feature, double share) { }

    private static final String CONFIG = "dev.worldgen.lithostitched.worldgen.feature.config.WeightedSelectorConfig";
    private static final AtomicBoolean REPORTED = new AtomicBoolean();

    private LithostitchedWeightedSelector() { }

    /** Null for every other feature, and for a Lithostitched whose selector cannot be read, which is reported once. */
    static List<Branch> branches(FeatureConfiguration config) {
        if (!config.getClass().getName().equals(CONFIG)) return null;
        try {
            Object weighted = config.getClass().getMethod("features").invoke(config);
            var entries = (List<?>) weighted.getClass().getMethod("unwrap").invoke(weighted);
            var features = new ArrayList<PlacedFeature>();
            var weights = new ArrayList<Integer>();
            long total = 0;
            for (Object entry : entries) {
                int weight = (int) entry.getClass().getMethod("weight").invoke(entry);
                if (weight <= 0) continue;
                features.add((PlacedFeature) ((Holder<?>) entry.getClass().getMethod("value").invoke(entry)).value());
                weights.add(weight);
                total += weight;
            }
            if (total == 0) return null;
            var result = new ArrayList<Branch>();
            for (int i = 0; i < features.size(); i++) result.add(new Branch(features.get(i), (double) weights.get(i) / total));
            return List.copyOf(result);
        } catch (ReflectiveOperationException | ClassCastException changed) {
            if (REPORTED.compareAndSet(false, true))
                VSSLogger.warn("VSS cannot read the weighted_selector of this Lithostitched; distant groups may lack some of their trees", changed);
            return null;
        }
    }
}
