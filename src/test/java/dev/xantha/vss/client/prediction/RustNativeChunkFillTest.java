package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class RustNativeChunkFillTest {
    @BeforeAll static void bootstrap() throws Exception {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
        assertTrue(RustTerrainSampler.available());
    }

    @Test void rawChunkMatchesVanillaWrites() throws Exception { compare(false); }
    @Test void legacyColumnsMatchVanillaWrites() throws Exception { compare(true); }

    private static void compare(boolean legacy) throws Exception {
        var fill=RustTerrainSampler.class.getDeclaredMethod("fillNativeChunk",ChunkPos.class,ProtoChunk.class);
        fill.setAccessible(true);
        var flag=RustTerrainSampler.class.getDeclaredField("legacyRawChunk");
        flag.setAccessible(true);
        var pos=new ChunkPos(-7,3);
        var biomes=TerrainPredictionFixtures.access().registryOrThrow(Registries.BIOME);
        try(var sampler=PredictionFarDecorationNativeTest.sampler()) {
            flag.setBoolean(sampler,legacy);
            for(var bounds:new LevelHeightAccessor[]{LevelHeightAccessor.create(-64,384),
                    // Cross two negative section boundaries, then test a single section reused across columns.
                    LevelHeightAccessor.create(-33,18),LevelHeightAccessor.create(-48,16),
                    LevelHeightAccessor.create(-29,51),LevelHeightAccessor.create(320,16)}) {
                // Subclasses must retain virtual ProtoChunk writes, including world coordinates.
                var reference=new ProtoChunk(pos,UpgradeData.EMPTY,bounds,biomes,null) {
                    int writes;
                    @Override public BlockState setBlockState(BlockPos block,BlockState state,boolean moving) {
                        assertEquals(pos.getMinBlockX()>>4,block.getX()>>4);
                        assertEquals(pos.getMinBlockZ()>>4,block.getZ()>>4);
                        writes++;
                        return super.setBlockState(block,state,moving);
                    }
                };
                var actual=new ProtoChunk(pos,UpgradeData.EMPTY,bounds,biomes,null);
                fill.invoke(sampler,pos,reference);
                fill.invoke(sampler,pos,actual);
                assertEquals(legacy,flag.getBoolean(sampler));
                assertTrue(reference.writes>1);
                assertSame(ChunkStatus.EMPTY,actual.getPersistedStatus());
                // Compare before getHeight can lazily repair a missing map.
                assertEquals(bounds.getMinBuildHeight()==320 ? 0 : 2,reference.getHeightmaps().size());
                assertEquals(reference.getHeightmaps().size(),actual.getHeightmaps().size());
                for(var entry:reference.getHeightmaps()) {
                    assertTrue(actual.hasPrimedHeightmap(entry.getKey()));
                    assertArrayEquals(entry.getValue().getRawData(),
                            actual.getOrCreateHeightmapUnprimed(entry.getKey()).getRawData());
                }
                for(int i=0;i<reference.getSectionsCount();i++) {
                    var a=reference.getSection(i);
                    var b=actual.getSection(i);
                    assertEquals(a.hasOnlyAir(),b.hasOnlyAir());
                    assertEquals(a.isRandomlyTickingBlocks(),b.isRandomlyTickingBlocks());
                    assertEquals(a.isRandomlyTickingFluids(),b.isRandomlyTickingFluids());
                    for(int x=0;x<16;x++)for(int z=0;z<16;z++)for(int y=0;y<16;y++)
                        assertSame(a.getBlockState(x,y,z),b.getBlockState(x,y,z));
                }
            }
        }
    }
}
