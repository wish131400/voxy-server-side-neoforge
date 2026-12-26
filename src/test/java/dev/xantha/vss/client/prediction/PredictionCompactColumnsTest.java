package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionVoxySource.Run;
import java.io.*;
import java.util.*;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PredictionCompactColumnsTest {
    @BeforeAll static void bootstrap() { ClientTerrainSamplerTest.bootstrapMinecraft(); }

    @Test void denseAndWideVolumesKeepTheirValuesHashAndOwnership() {
        for (int[] words : List.of(
                new int[]{-96,-1,4095,2, 1,100,0,1, 101,415,387,0},
                new int[]{-96,-1,4096,2, 0,414,Integer.MAX_VALUE,1},
                new int[]{Integer.MIN_VALUE,-96,3,1, 10,Integer.MAX_VALUE,511,0})) {
            int[] copy = words.clone();
            var volume = PredictionColumnVolume.ofRuns(copy);
            Arrays.fill(copy, 0);
            assertEquals(Arrays.hashCode(words),volume.hashCode());
            assertEquals(words.length/4,volume.size());
            for(int i=0;i<volume.size();i++) {
                assertEquals(words[4*i],volume.bottom(i));
                assertEquals(words[4*i+1],volume.top(i));
                assertEquals(words[4*i+2],volume.block(i));
                assertEquals(words[4*i+3],volume.fluid(i));
                assertEquals(words[4*i+2],volume.blockAt(words[4*i]));
            }
            assertEquals(PredictionColumnVolume.ofRuns(words),volume);
            if(words.length==12) assertEquals(56,volume.bytes());
        }
    }

    @Test void aColumnRetainsOrderAndSharingAcrossDictionaryAndPageGrowth() throws Exception {
        var stone = Blocks.STONE.defaultBlockState();
        var dirt = Blocks.DIRT.defaultBlockState();
        var live = new PredictionVoxyColumns();
        var decoder = new PredictionColumnDecoder(64,new BlockState[]{stone,dirt});
        var runs = new ArrayList<Run>();
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        for (int n=0; n<18; n++) {
            for (int j=0;j<4096;j++) {
                int i=n*4096+j;
                out.writeInt(i);out.writeInt(i+1);out.writeInt(i&1);
            }
        }
        var in = new PredictionRecordInput(new ByteArrayInputStream(bytes.toByteArray()), null);
        var retained = new ArrayList<PredictionVoxySource.Column>();
        for (int n=0; n<18; n++) {
            runs.clear();
            for (int j=0;j<4096;j++) {
                int i=n*4096+j;
                runs.add(new Run(i,i+1,(i&1)==0 ? stone : dirt));
            }
            var disk = decoder.read(in,"test:a",runs.size());
            assertEquals(runs,disk.runs());
            assertEquals(live.column(runs,"test:a"),disk);
            retained.add(disk);
        }
        for (int n=0;n<retained.size();n++) {
            var list = retained.get(n).runs();
            assertEquals(4096*n,list.getFirst().bottom());
            assertEquals(4096*(n+1),list.getLast().top());
            assertThrows(UnsupportedOperationException.class,() -> list.remove(0));
        }
        assertTrue(decoder.bytes()<4096L*18*40);
        var first=live.column(runs,"test:b");
        Collections.reverse(runs);
        var next=live.column(runs,"test:b");
        assertSame(first.runs().getFirst(),next.runs().getLast());
        assertNotEquals(first,next);
        assertEquals(18*4096,next.runs().getFirst().top());
        runs.clear();
        assertEquals(4096,next.runs().size());
    }

    private static Object dictionary(PredictionVoxySource.Column column) throws Exception {
        var page = column.runs().getClass().getDeclaredField("page");
        page.setAccessible(true);
        var dictionary = page.getType().getDeclaredField("dictionary");
        dictionary.setAccessible(true);
        return dictionary.get(page.get(column.runs()));
    }

    @Test void retainedColumnsMoveTheirRunsIntoTheNewDictionary() throws Exception {
        var stone = Blocks.STONE.defaultBlockState();
        var dirt = Blocks.DIRT.defaultBlockState();
        var ground = List.of(new Run(-64,60,stone),new Run(60,63,dirt),new Run(63,64,stone));
        var old = new PredictionVoxyColumns().column(ground,"test:a");

        var refreshed = new PredictionVoxyColumns();
        var retained = refreshed.retain(old);
        assertEquals(old,retained);
        assertNotSame(dictionary(old),dictionary(retained));
        assertSame(dictionary(refreshed.column(ground,"test:b")),dictionary(retained));
        assertSame(retained,refreshed.retain(old));
    }
}
