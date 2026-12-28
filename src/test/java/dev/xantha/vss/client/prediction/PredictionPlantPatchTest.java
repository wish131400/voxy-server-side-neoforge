package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import dev.xantha.vss.testutil.TerrainPredictionFixtures;
import java.util.*;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class PredictionPlantPatchTest {
    @BeforeAll static void bootstrap() {
        TerrainPredictionFixtures.bootstrap();
        FarVanillaTags.bootstrap();
    }

    private static PredictionVoxySource.Column ground(int type) {
        var soil = new PredictionVoxySource.Run(0,64,Blocks.GRASS_BLOCK.defaultBlockState());
        return new PredictionVoxySource.Column(switch (type) {
            case 0 -> List.of();
            case 1 -> List.of(new PredictionVoxySource.Run(0,64,Blocks.STONE.defaultBlockState()));
            case 2 -> List.of(soil,new PredictionVoxySource.Run(64,65,Blocks.WATER.defaultBlockState()));
            case 3 -> List.of(new PredictionVoxySource.Run(0,31,Blocks.DIRT.defaultBlockState()));
            default -> List.of(soil);
        }, "minecraft:forest");
    }

    @Test void forestPatchesUseTheDestinationColumnBeforeProjection() throws Exception {
        try (var terrain = PredictionFarDecorationNativeTest.javaSampler(Biomes.FOREST,42)) {
            var service = new PredictionFarDecorations(terrain);
            var base = PredictionJavaTemplatesTest.forest(1);
            for (int i=0; i<base.columns().length; i++) base.columns()[i]=ground(i%8);
            var tile = service.preview(base,null,true,k->false,()->true);
            int plants=0, invalid=0;
            for (var b:tile.features()) {
                if (!PredictionVegetationTraits.groundCover(b.state())) continue;
                plants++;
                var state=b.state();
                boolean upper=state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)
                        && state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF)==DoubleBlockHalf.UPPER;
                int x=b.minX()%8;
                if (x<3 || b.minY()-(upper?1:0)!=(x==3?31:64)) invalid++;
            }
            System.out.println("forest patch blocks=" + plants + " unsupported=" + invalid);
            assertTrue(plants>0);
            assertEquals(0,invalid,"unsupported plants out of "+plants);
            assertEquals(tile.features(), service.preview(base,null,true,k->false,()->true).features());
            var coarse = service.preview(PredictionJavaTemplatesTest.forest(2),null,true,k->false,()->true);
            assertFalse(coarse.features().stream().anyMatch(b->PredictionVegetationTraits.groundCover(b.state())));
        }
    }

    @Test void oneDryCornerCannotPaintAnEntireWaterCell() {
        var base = PredictionJavaTemplatesTest.forest(1);
        base.columns()[0] = ground(2);
        var fern = Blocks.FERN.defaultBlockState();
        var boxes = List.of(new PredictionVoxySource.Box(1,64,1,2,65,2,fern),
                            new PredictionVoxySource.Box(3,64,1,4,65,2,fern));
        var exact = new PredictionVoxySource.Tile(base.key(),base.baseX(),base.baseZ(),64,64,1,
                base.columns(),boxes,1024,true,0);
        try (var source = new PredictionVoxySource()) {
            source.put(exact);
            VoxyPredictionBridge.Mapper mapper=(state,biome)->state.is(Blocks.FERN)?1L<<27:0L;
            long pos=VoxyPredictionBridge.position(1,-3,1,4);
            var cells=source.section(pos,mapper);
            assertEquals(0L,cells[0] & (1L<<27));
            assertEquals(1L<<27,cells[1] & (1L<<27));
        }
    }

    @Test void stalePairsFollowOneRootAcrossSectionsAndOnTheMap() {
        var base=PredictionJavaTemplatesTest.forest(1);
        var boxes=new ArrayList<PredictionVoxySource.Box>();
        var lower=Blocks.LILAC.defaultBlockState();
        var upper=lower.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF,DoubleBlockHalf.UPPER);
        for (int x=0;x<6;x++) {
            base.columns()[x]=ground(x);
            int y=x==5?31:64;
            boxes.add(new PredictionVoxySource.Box(x,y,0,x+1,y+1,1,lower));
            boxes.add(new PredictionVoxySource.Box(x,y+1,0,x+1,y+2,1,upper));
        }
        base.columns()[5]=ground(3);
        var old=new PredictionVoxySource.Tile(base.key(),base.baseX(),base.baseZ(),64,64,1,
                PredictionJavaTemplatesTest.forest(1).columns(),boxes,1024,true,0,null,true);
        try(var source=new PredictionVoxySource()) {
            source.put(base.retainFeatures(old));
            VoxyPredictionBridge.Mapper mapper=(state,biome)->state.is(Blocks.LILAC)?1L<<27:0L;
            var map=source.mapChunk(-12,16);
            for (int x=0;x<6;x++) {
                assertEquals(x>=4?2:0,map.pixels()[x*16].runs().stream().filter(r->r.state().is(Blocks.LILAC)).count());
                for(int y:new int[]{31,32,64,65}) {
                    long pos=VoxyPredictionBridge.position(0,-6,y>>5,8);
                    boolean expected=x==4 && y>=64 || x==5 && y<=32;
                    assertEquals(expected,(source.section(pos,mapper)[((y&31)<<10)|x] & (1L<<27))!=0);
                }
            }
        }
    }
}
