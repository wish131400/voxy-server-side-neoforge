package dev.xantha.vss.client;

import static dev.xantha.vss.client.SingleplayerGenerationRadiusSlider.MULTIPLAYER;
import static dev.xantha.vss.client.SingleplayerGenerationRadiusSlider.SINGLEPLAYER;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mockStatic;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.client.VSSClientNetworking;
import org.junit.jupiter.api.Test;

class SingleplayerGenerationRadiusSliderTest {
    @Test
    void defaultAndEverySliderStepRoundTripInChunks() {
        var config = new VSSServerConfig();
        assertEquals(16, config.singleplayerGenerationRadiusChunks);
        assertEquals(0, SINGLEPLAYER.configuredIndex(config, true));
        assertEquals(16, config.multiplayerGenerationRadiusChunks);
        assertEquals(0, MULTIPLAYER.configuredIndex(config, true));

        int expected = 16;
        for (int index = 0; index <= SingleplayerGenerationRadiusSlider.MAX_INDEX; index++) {
            assertEquals(expected, SingleplayerGenerationRadiusSlider.chunks(index));
            SINGLEPLAYER.apply(config, index, true);
            assertEquals(expected, config.singleplayerGenerationRadiusChunks);
            assertEquals(index, SINGLEPLAYER.configuredIndex(config, true));
            MULTIPLAYER.apply(config, index, true);
            assertEquals(expected, config.multiplayerGenerationRadiusChunks);
            assertEquals(index, MULTIPLAYER.configuredIndex(config, true));
            expected += Math.max(8, Integer.highestOneBit(expected) / 4);
        }
        assertEquals(2048, config.singleplayerGenerationRadiusChunks);
        assertEquals(2048, config.multiplayerGenerationRadiusChunks);
    }

    @Test
    void nearestTickOnlyReplacesAnExactValueWhenTheSliderMoves() {
        var config = new VSSServerConfig();
        config.singleplayerGenerationRadiusChunks = 47;
        int index = SINGLEPLAYER.configuredIndex(config, true);
        assertEquals(48, SingleplayerGenerationRadiusSlider.chunks(index));
        SINGLEPLAYER.apply(config, index, true);
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        SINGLEPLAYER.apply(config, index + 1, true);
        assertEquals(56, config.singleplayerGenerationRadiusChunks);
        assertEquals(16, config.multiplayerGenerationRadiusChunks);

        config.singleplayerGenerationRadiusChunks = 1920;
        int midpoint = SINGLEPLAYER.configuredIndex(config, true);
        assertEquals(1792, SingleplayerGenerationRadiusSlider.chunks(midpoint));
        SINGLEPLAYER.apply(config, midpoint, true);
        assertEquals(1920, config.singleplayerGenerationRadiusChunks);
        config.singleplayerGenerationRadiusChunks = 1921;
        assertEquals(SingleplayerGenerationRadiusSlider.MAX_INDEX, SINGLEPLAYER.configuredIndex(config, true));
        assertEquals(1921, SINGLEPLAYER.displayChunks(config, SingleplayerGenerationRadiusSlider.MAX_INDEX, true));
        SINGLEPLAYER.apply(config, SingleplayerGenerationRadiusSlider.MAX_INDEX, true);
        assertEquals(1921, config.singleplayerGenerationRadiusChunks);
    }

    @Test
    void guestSeesTheAdvertisedRangeAndCannotChangeEitherSetting() {
        var config = new VSSServerConfig();
        config.singleplayerGenerationRadiusChunks = 47;
        config.multiplayerGenerationRadiusChunks = 96;
        try (var client = mockStatic(VSSClientNetworking.class)) {
            client.when(VSSClientNetworking::isServerEnabled).thenReturn(true);
            client.when(VSSClientNetworking::getServerCapabilities).thenReturn(
                    VSSConstants.generationCapabilities(65));
            int index = MULTIPLAYER.configuredIndex(config, false);
            assertEquals(64, SingleplayerGenerationRadiusSlider.chunks(index));
            assertEquals(65, MULTIPLAYER.displayChunks(config, index, false));
            assertEquals(96, MULTIPLAYER.configuredChunks(config, true));
            SINGLEPLAYER.apply(config, 0, false);
            MULTIPLAYER.apply(config, 0, false);
            assertEquals(47, config.singleplayerGenerationRadiusChunks);
            assertEquals(96, config.multiplayerGenerationRadiusChunks);

            client.when(VSSClientNetworking::getServerCapabilities).thenReturn(VSSConstants.CAPABILITY_NEAR_GENERATION_ONLY);
            assertEquals(16, MULTIPLAYER.configuredChunks(config, false));
            client.when(VSSClientNetworking::getServerCapabilities).thenReturn(0);
            assertEquals(2048, MULTIPLAYER.configuredChunks(config, false));
        }
    }

    @Test
    void eachSliderPreservesTheOtherExactRadiusWhenMoved() {
        var config = new VSSServerConfig();
        config.singleplayerGenerationRadiusChunks = 47;
        config.multiplayerGenerationRadiusChunks = 65;
        int owner = SINGLEPLAYER.configuredIndex(config, true);
        int guest = MULTIPLAYER.configuredIndex(config, true);
        assertEquals(64, SingleplayerGenerationRadiusSlider.chunks(guest));

        SINGLEPLAYER.apply(config, owner, true);
        MULTIPLAYER.apply(config, guest, true);
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        assertEquals(65, config.multiplayerGenerationRadiusChunks);

        SINGLEPLAYER.apply(config, owner + 1, true);
        MULTIPLAYER.apply(config, guest, true);
        assertEquals(56, config.singleplayerGenerationRadiusChunks);
        assertEquals(65, config.multiplayerGenerationRadiusChunks);

        config.singleplayerGenerationRadiusChunks = 47;
        MULTIPLAYER.apply(config, guest + 1, true);
        SINGLEPLAYER.apply(config, owner, true);
        assertEquals(47, config.singleplayerGenerationRadiusChunks);
        assertEquals(80, config.multiplayerGenerationRadiusChunks);
    }
}
