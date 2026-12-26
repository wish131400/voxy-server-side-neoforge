package dev.xantha.vss.networking.server.storage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.testutil.ColumnFilterFixtures;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.core.IdMapper;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ColumnRegistryIdentityTest {
    @BeforeAll static void bootstrap() { ColumnFilterFixtures.biomes(); }

    @Test void theSameBlocksInTheSameOrderAreTheSame() {
        assertEquals(identity(Blocks.STONE, Blocks.OAK_LOG), identity(Blocks.STONE, Blocks.OAK_LOG));
        assertEquals(ColumnRegistryIdentity.of(ColumnFilterFixtures.registries()),
                ColumnRegistryIdentity.of(ColumnFilterFixtures.registries()));
    }

    @Test void anAddedRemovedOrMovedBlockChangesIt() {
        long original = identity(Blocks.STONE, Blocks.OAK_LOG);
        assertNotEquals(original, identity(Blocks.OAK_LOG, Blocks.STONE));
        assertNotEquals(original, identity(Blocks.STONE));
        assertNotEquals(original, identity(Blocks.STONE, Blocks.OAK_LOG, Blocks.DIRT));
        assertNotEquals(original, identity(Blocks.STONE, Blocks.BIRCH_LOG));
    }

    @Test void anotherPropertyOrValueChangesItWithTheSameNumberOfStates() {
        long original = identity(block(BlockStateProperties.LIT));
        assertEquals(original, identity(block(BlockStateProperties.LIT)));
        assertNotEquals(original, identity(block(BlockStateProperties.POWERED)));
        assertNotEquals(identity(block(IntegerProperty.create("age", 0, 1))),
                identity(block(IntegerProperty.create("age", 1, 2))));
    }

    /** A few states fit a palette; beyond 256 the section stores ids directly. */
    @ParameterizedTest @ValueSource(ints = {1, 3, 200, 300})
    void aBodyChangesOnlyWithTheIdsItUses(int used) {
        var states = new ArrayList<BlockState>();
        Block.BLOCK_STATE_REGISTRY.forEach(states::add);
        var section = new LevelChunkSection(ColumnFilterFixtures.biomes());
        for (int i = 0; i < 4096; i++)
            section.setBlockState(i & 15, i >> 8, i >> 4 & 15, states.get(1000 + i % used));
        byte[] body = body(section);

        long original = body(body, states);
        assertEquals(original, body(body, states));
        Collections.swap(states, 5000, 5001);
        assertEquals(original, body(body, states));
        Collections.swap(states, 1000 + used - 1, 5000);
        assertNotEquals(original, body(body, states));
        assertThrows(RuntimeException.class, () -> body(body, states.subList(0, 900)));
    }

    @Test void aColumnCarriesItsBodyIdentityFromEncodingToTheWrite() throws Exception {
        var column = ColumnFilterFixtures.source(3);
        var encoded = ColumnRegistryIdentity.encode(column, 5L, ColumnFilterFixtures.biomes());
        long expected = ColumnRegistryIdentity.ofBody(column.sectionBytes(), ColumnFilterFixtures.registries());
        assertEquals(expected, encoded.bodyIdentity());
        assertEquals(expected, encoded.withColumnStamp(6L).bodyIdentity());
        assertNotEquals(EncodedColumnData.NO_BODY_IDENTITY, expected);
    }

    private static long body(byte[] body, List<BlockState> states) {
        var ids = new IdMapper<BlockState>();
        states.forEach(ids::add);
        return ColumnRegistryIdentity.ofBody(body, ids, ColumnFilterFixtures.biomes());
    }

    private static byte[] body(LevelChunkSection section) {
        var out = new FriendlyByteBuf(Unpooled.buffer());
        try {
            out.writeVarInt(1).writeByte(0);
            section.write(out);
            out.writeBoolean(true).writeBytes(ColumnFilterFixtures.light(0x12)).writeBoolean(false);
            byte[] bytes = new byte[out.readableBytes()];
            out.readBytes(bytes);
            return bytes;
        } finally {
            out.release();
        }
    }

    private static long identity(Block... blocks) {
        var ids = new IdMapper<BlockState>();
        for (Block block : blocks) block.getStateDefinition().getPossibleStates().forEach(ids::add);
        return ColumnRegistryIdentity.of(List.of(blocks), ids, ColumnFilterFixtures.biomes());
    }

    private static Block block(Property<?> property) {
        Block block = mock(Block.class);
        var definition = new StateDefinition.Builder<Block, BlockState>(Blocks.STONE).add(property)
                .create(Block::defaultBlockState, BlockState::new);
        when(block.getStateDefinition()).thenReturn(definition);
        return block;
    }
}
