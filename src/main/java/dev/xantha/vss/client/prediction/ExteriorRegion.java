package dev.xantha.vss.client.prediction;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.EnumSet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;

/** Task-local native exterior. The sentinel survives until the surface hooks have finished. */
final class ExteriorRegion {
    private static final int UNKNOWN = 255, HEADER = 48, CELL = 128;
    private final byte[] data;
    private final BlockState[] palette = new BlockState[10];
    private final int width, height, minY;
    final int skipped, air;

    ExteriorRegion(byte[] data, int chunks, int height, int minY, BlockState[] states) {
        this.data = data;
        this.height = height;
        this.minY = minY;
        width = chunks * 4;
        if (data.length != HEADER + width * width * 16 * height || (height & 15) != 0 || (minY & 15) != 0)
            throw new IllegalArgumentException("Invalid native region bounds");
        var header = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < palette.length; i++) palette[i] = states[header.getInt()];
        if (!palette[0].isAir() || !palette[1].is(Blocks.STONE) || !palette[2].is(Blocks.WATER)
                || !palette[3].is(Blocks.LAVA)) throw new IllegalArgumentException("Unsupported exterior palette");
        skipped = header.getInt();
        air = header.getInt();
    }

    private int at(int x, int y, int z) { return HEADER + ((y * width + x) * width + z) * CELL; }

    void fill(ProtoChunk chunk, int cx, int cz) {
        if (chunk.getMinBuildHeight() != minY || chunk.getHeight() != height)
            throw new IllegalArgumentException("Exterior chunk height mismatch");
        var sections = chunk.getSections();
        for (int sy = 0; sy < sections.length; sy++) {
            // In a section with unknown cells, start with a uniform stone
            // palette. Only known exceptions need writes, even in mixed sections.
            boolean solid = false;
            for (int dy = 0; dy < 2 && !solid; dy++)
                for (int x = 0; x < 4 && !solid; x++) for (int z = 0; z < 4; z++)
                    if ((data[at(cx * 4 + x, sy * 2 + dy, cz * 4 + z)] & 255) == UNKNOWN) {
                        solid = true;
                        break;
                    }
            var section = sections[sy];
            if (solid) {
                var states = new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, palette[1],
                        PalettedContainer.Strategy.SECTION_STATES);
                sections[sy] = section = new LevelChunkSection(states, section.getBiomes().recreate());
            }
            int initial = solid ? 1 : 0;
            for (int dy = 0; dy < 2; dy++) for (int x = 0; x < 4; x++) for (int z = 0; z < 4; z++) {
                int first = at(cx * 4 + x, sy * 2 + dy, cz * 4 + z);
                if ((data[first] & 255) == UNKNOWN) continue;
                for (int i = 0; i < CELL; i++) {
                    int code = data[first + i] & 255;
                    if (code != initial) section.setBlockState(x * 4 + (i >> 2 & 3),
                            dy * 8 + (i >> 4), z * 4 + (i & 3), palette[code]);
                }
            }
        }
        Heightmap.primeHeightmaps(chunk, EnumSet.of(Heightmap.Types.WORLD_SURFACE_WG,
                Heightmap.Types.OCEAN_FLOOR_WG));
    }

    // If a hook removes a separating wall, abandon the entire private patch.
    // Check across chunk boundaries as well as inside a single ProtoChunk.
    boolean sealed(ClientColumnSample[] patch) {
        if (skipped == 0) return true;
        int stride = width * 4, plane = width * width * CELL;
        for (int y = 0; y + 1 < height / 8; y++) for (int x = 1; x + 1 < width; x++)
            for (int z = 1; z + 1 < width; z++) {
                int cell = at(x, y, z);
                if ((data[cell] & 255) != UNKNOWN) continue;
                int top = minY + y * 8 + 8;
                int base = (z * 4) * stride + x * 4;
                if (data[cell - width * CELL] == -1 && data[cell + width * CELL] == -1
                        && data[cell - CELL] == -1 && data[cell + CELL] == -1
                        && data[cell + plane] == -1 && (y == 0 || data[cell - plane] == -1)) continue;
                for (int k = 0; k < 4; k++) {
                    if (data[cell - width * CELL] != -1 && !wall(patch[base + k * stride - 1], top)
                            || data[cell + width * CELL] != -1 && !wall(patch[base + k * stride + 4], top)
                            || data[cell - CELL] != -1 && !wall(patch[base - stride + k], top)
                            || data[cell + CELL] != -1 && !wall(patch[base + stride * 4 + k], top)) return false;
                    for (int i = 0; i < 4; i++) {
                        var volume = patch[base + k * stride + i].volume();
                        if (data[cell + plane] != -1 && !volume.occupied(top, true)
                                || y > 0 && data[cell - plane] != -1 && !volume.occupied(top - 9, true)) return false;
                    }
                }
            }
        return true;
    }

    private static boolean wall(ClientColumnSample sample, int top) {
        var v = sample.volume();
        for (int y = top - 8; y < top; y++) if (!v.occupied(y, true)) return false;
        return true;
    }
}
