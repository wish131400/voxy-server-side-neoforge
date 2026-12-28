package dev.xantha.vss.client;

import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.config.VSSServerConfig;
import dev.xantha.vss.networking.client.VSSClientNetworking;

enum SingleplayerGenerationRadiusSlider {
    SINGLEPLAYER("singleplayer_generation_radius"),
    MULTIPLAYER("multiplayer_generation_radius");

    private static final int[] CHUNKS = {
            VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS, 24, 32, 40, 48, 56, 64,
            80, 96, 112, 128,
            160, 192, 224, 256,
            320, 384, 448, 512,
            640, 768, 896, 1024,
            1280, 1536, 1792, VSSServerConfig.MAX_LOD_DISTANCE_CHUNKS
    };
    static final int MAX_INDEX = CHUNKS.length - 1;

    final String path;
    final String nameKey;

    SingleplayerGenerationRadiusSlider(String path) {
        this.path = path;
        this.nameKey = "vss.voxy_options." + path;
    }

    static int chunks(int index) {
        return CHUNKS[index];
    }

    int configuredChunks(VSSServerConfig config, boolean editable) {
        if (this == SINGLEPLAYER) return config.singleplayerGenerationRadiusChunks;
        if (!editable && VSSClientNetworking.isServerEnabled()) {
            return VSSConstants.generationRadiusChunks(VSSClientNetworking.getServerCapabilities());
        }
        return config.multiplayerGenerationRadiusChunks;
    }

    int configuredIndex(VSSServerConfig config, boolean editable) {
        return nearestIndex(configuredChunks(config, editable));
    }

    int displayChunks(VSSServerConfig config, int index, boolean editable) {
        int configured = configuredChunks(config, editable);
        return index == nearestIndex(configured) ? configured : chunks(index);
    }

    private static int nearestIndex(int radiusChunks) {
        for (int i = 0; i < MAX_INDEX; i++) {
            if (radiusChunks <= (CHUNKS[i] + CHUNKS[i + 1]) / 2) {
                return i;
            }
        }
        return MAX_INDEX;
    }

    void apply(VSSServerConfig config, int index, boolean editable) {
        // An unchanged slider must preserve exact values entered outside Sodium.
        if (!editable || index == configuredIndex(config, editable)) {
            return;
        }
        if (this == MULTIPLAYER) {
            config.multiplayerGenerationRadiusChunks = chunks(index);
        } else {
            config.singleplayerGenerationRadiusChunks = chunks(index);
        }
    }
}
