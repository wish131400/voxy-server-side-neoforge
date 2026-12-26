package dev.xantha.vss.mixin.client;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import dev.xantha.vss.client.prediction.feature.PredictionLevelNoise;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.RandomState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Lithostitched's condition placement builds its context's random state from level.getLevel().getChunkSource(). On a
 * prediction level that chain answers with the predicted generator's random state; the other context fields already
 * come from the level and the placement's generator. Only the PlacementContext overload reads a server level.
 */
@Pseudo
@Mixin(targets = "dev.worldgen.lithostitched.api.worldgen.placementcondition.PlacementCondition$Context", remap = false)
abstract class LithostitchedPlacementConditionPredictionMixin {
    private static final String CREATE = "create(Lnet/minecraft/world/level/levelgen/placement/PlacementContext;)"
            + "Ldev/worldgen/lithostitched/api/worldgen/placementcondition/PlacementCondition$Context;";
    private static final String GET_LEVEL =
            "Lnet/minecraft/world/level/WorldGenLevel;getLevel()Lnet/minecraft/server/level/ServerLevel;";
    private static final String GET_CHUNK_SOURCE =
            "Lnet/minecraft/server/level/ServerLevel;getChunkSource()Lnet/minecraft/server/level/ServerChunkCache;";
    private static final String RANDOM_STATE =
            "Lnet/minecraft/server/level/ServerChunkCache;randomState()Lnet/minecraft/world/level/levelgen/RandomState;";

    @WrapOperation(method = CREATE, at = @At(value = "INVOKE", target = GET_LEVEL), require = 0, remap = false)
    private static ServerLevel vss$predictionServerLevel(WorldGenLevel level, Operation<ServerLevel> original,
                                                         @Share("predictionState") LocalRef<RandomState> state) {
        RandomState prediction = PredictionLevelNoise.randomState(level);
        state.set(prediction);
        return prediction != null ? null : original.call(level);
    }

    @WrapOperation(method = CREATE, at = @At(value = "INVOKE", target = GET_CHUNK_SOURCE), require = 0, remap = false)
    private static ServerChunkCache vss$predictionChunkSource(ServerLevel level, Operation<ServerChunkCache> original,
                                                              @Share("predictionState") LocalRef<RandomState> state) {
        return level == null && state.get() != null ? null : original.call(level);
    }

    @WrapOperation(method = CREATE, at = @At(value = "INVOKE", target = RANDOM_STATE), require = 0, remap = false)
    private static RandomState vss$predictionRandomState(ServerChunkCache chunks, Operation<RandomState> original,
                                                         @Share("predictionState") LocalRef<RandomState> state) {
        RandomState prediction = state.get();
        return chunks == null && prediction != null ? prediction : original.call(chunks);
    }
}
