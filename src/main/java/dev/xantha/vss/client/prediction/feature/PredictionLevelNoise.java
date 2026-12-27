package dev.xantha.vss.client.prediction.feature;

import net.minecraft.world.level.levelgen.RandomState;

/**
 * Third-party placement code that reads noise through {@code level.getLevel().getChunkSource().randomState()} cannot
 * run on a prediction level, whose getLevel() has no server to return. Lithostitched's noise_slope placement and
 * placement conditions do exactly that, so Regions Unexplored's redwood, tundra, birch, prairie and bamboo tree groups
 * were skipped in every predicted chunk.
 *
 * A keyed noise depends only on the world seed, the random source and the noise parameters, so a prediction level
 * answers with the random state of the generator it predicts. Real generation and third-party level accessors keep
 * the server's random state, read through getLevel() as before.
 */
public final class PredictionLevelNoise {
    private PredictionLevelNoise() { }

    /** The predicted generator's random state for a VSS prediction level; null for any other level and on failure. */
    public static RandomState randomState(Object level) {
        if (!(level instanceof FeatureStampLevel prediction)) return null;
        try {
            return prediction.predictionRandomState();
        } catch (RuntimeException | LinkageError unavailable) {
            // A capture level without a generator context keeps the placement's own (failing) path.
            return null;
        }
    }
}
