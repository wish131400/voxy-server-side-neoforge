package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.common.processing.LodByteCompression;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;

/** Worker inputs contain no live chunk or world. Heights are exclusive like ClientColumnSample. */
final class TerrainHintSampler {
    static List<Point> generated(EncodedColumnData data, Registry<Biome> biomes) throws IOException {
        if (!data.completeColumn() || data.coverage().isFiltered() || !data.hasValidEncodedCrc32c()) return List.of();
        var buf = new FriendlyByteBuf(Unpooled.wrappedBuffer(LodByteCompression.decompress(
                data.encodedBytes(), data.compression(), data.rawSize(), 512 * 1024)));
        try {
            int count = buf.readVarInt();
            if (count <= 0 || count > 64) return List.of();
            var sections = new java.util.TreeMap<Integer, LevelChunkSection>(java.util.Comparator.reverseOrder());
            for (int i = 0; i < count; i++) {
                int y = buf.readByte();
                var section = new LevelChunkSection(biomes);
                section.read(buf);
                if (sections.put(y, section) != null) return List.of();
                if (buf.readBoolean()) buf.skipBytes(2048);
                if (buf.readBoolean()) buf.skipBytes(2048);
            }
            if (buf.isReadable()) return List.of();
            var result = new ArrayList<Point>(16);
            slots: for (int slot = 0; slot < 16; slot++) {
                int x = (slot & 3) * 4, z = (slot >> 2) * 4, fluid = 0, top = 0;
                Holder<Biome> surface = null;
                for (var entry : sections.entrySet()) {
                    var section = entry.getValue();
                    for (int y = 15; y >= 0; y--) {
                        var state = section.getBlockState(x, y, z);
                        if (state.isAir()) continue;
                        // A snow layer can hide the ice, including at a section boundary.
                        // Keep ordinary snow on land and on packed ice as the visible surface.
                        if (fluid == 0 && state.is(Blocks.SNOW)
                                && frozenSurface(sections, entry.getKey(), x, y - 1, z)) continue;
                        int floor = entry.getKey() * 16 + y + 1;
                        // The frozen top of open water is no ground. The packet has no word for it and the client ices its own water.
                        boolean frozen = fluid == 0 && state.is(Blocks.ICE) && frozenSurface(sections, entry.getKey(), x, y, z);
                        if (frozen || !state.getFluidState().isEmpty()) {
                            int kind = frozen || state.is(Blocks.WATER) ? 1 : state.is(Blocks.LAVA) ? 2 : 0;
                            if (kind == 0 || fluid != 0 && fluid != kind) continue slots;
                            if (fluid == 0) {
                                top = floor;
                                // Water takes its colour from its surface: a deep bed can already lie in a cave biome.
                                surface = section.getNoiseBiome(x >> 2, y >> 2, z >> 2);
                            }
                            fluid = kind;
                            continue;
                        }
                        var biome = (surface != null ? surface : section.getNoiseBiome(x >> 2, y >> 2, z >> 2)).unwrapKey().orElse(null);
                        if (biome != null) result.add(new Point(slot, floor, fluid == 0 ? floor : top, fluid,
                                BuiltInRegistries.BLOCK.getKey(state.getBlock()), biome.location()));
                        continue slots;
                    }
                }
            }
            return result;
        } finally { buf.release(); }
    }

    private static boolean frozenSurface(Map<Integer, LevelChunkSection> sections, int sectionY, int x, int y, int z) {
        var ice = sections.get(sectionY + (y >> 4));
        if (ice == null || !ice.getBlockState(x, y & 15, z).is(Blocks.ICE)) return false;
        var below = sections.get(sectionY + ((y - 1) >> 4));
        return below != null && below.getBlockState(x, (y - 1) & 15, z).is(Blocks.WATER);
    }

    // Approximate overworld preview only. No chunk read, creation or claim of NBT absence.
    static List<Point> estimate(int x, int z, NoiseBasedChunkGenerator generator, RandomState random,
                                LevelHeightAccessor heights) {
        Point value = estimatePoint(x, z, generator, random, heights);
        return value == null ? List.of() : List.of(value);
    }

    static Point estimatePoint(int x, int z, NoiseBasedChunkGenerator generator, RandomState random,
                               LevelHeightAccessor heights) {
        int floor = generator.getBaseHeight(x, z, Heightmap.Types.OCEAN_FLOOR_WG, heights, random);
        if (floor <= heights.getMinBuildHeight()) return null;
        var biome = generator.getBiomeSource().getNoiseBiome(x >> 2, (floor - 1) >> 2, z >> 2, random.sampler());
        int top = Math.max(floor, generator.getSeaLevel());
        return new Point(0, floor, top, top == floor ? 0 : 1, null, biome.unwrapKey().orElseThrow().location());
    }
}
