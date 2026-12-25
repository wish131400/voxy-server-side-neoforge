package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import java.util.HashMap;
import java.util.List;
import java.util.stream.Collectors;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.Test;

class PredictionTagReloadTest {
    @Test void onlyChangedContentsRetirePredictedTiles() {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        var registry = BuiltInRegistries.BLOCK;
        var before = registry.getTags().collect(Collectors.toMap(
                pair -> pair.getFirst(), pair -> pair.getSecond().stream().toList()));
        var tags = new HashMap<>(before);
        Holder<Block> oak = registry.getHolder(registry.getId(Blocks.OAK_LOG)).orElseThrow();
        Holder<Block> birch = registry.getHolder(registry.getId(Blocks.BIRCH_LOG)).orElseThrow();
        try {
            tags.put(BlockTags.LOGS, List.of(oak, birch));
            registry.bindTags(tags);
            ClientPredictionState.tagsChanged();
            long generation = PredictionVegetationTraits.generation();
            tags.put(BlockTags.LOGS, List.of(birch, oak));
            registry.bindTags(tags);
            ClientPredictionState.tagsChanged();
            assertEquals(generation, PredictionVegetationTraits.generation());
            tags.put(BlockTags.LOGS, List.of(oak));
            registry.bindTags(tags);
            ClientPredictionState.tagsChanged();
            ClientPredictionState.tagsChanged();
            assertEquals(generation + 1, PredictionVegetationTraits.generation());
        } finally {
            registry.bindTags(before);
            ClientPredictionState.tagsChanged();
        }
    }
}
