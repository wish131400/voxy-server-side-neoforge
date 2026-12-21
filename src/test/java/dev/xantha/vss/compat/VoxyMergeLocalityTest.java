package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Random;
import org.junit.jupiter.api.Test;

class VoxyMergeLocalityTest {
    @Test void contiguousMergingMatchesVoxelRulesForDenseUniformAndMissingRealSectionsAtEveryLod() {
        var random=new Random(42);
        for(int lod=0;lod<=4;lod++)for(int kind=0;kind<4;kind++) {
            long[] predicted=random.longs(32768).toArray();
            long[] actual=random.longs(32768).toArray();
            for(int i=0;i<actual.length;i++)if(i%7!=0)actual[i]&=~(0xfffffL<<27);
            VoxyRenderAccess.Voxels real=switch(kind){case 0->null;case 1->new VoxyRenderAccess.Voxels(null,15L<<56);
                case 2->new VoxyRenderAccess.Voxels(null,15L<<56|123L<<47|7L<<27);default->new VoxyRenderAccess.Voxels(actual,0);};
            VoxyPredictionBridge.RealColumn authoritative=(x,z)->((x+z)&3)==0;
            long[] expected=predicted.clone();
            int populated=0;
            if(real!=null && real.data()!=null && lod==0)for(int i=0;i<32768;i++)
                if(!VoxyPredictionBridge.air(actual[i]))populated|=1<<((i&31)>>4|(i>>5&31)>>4<<1|(i>>10)>>4<<2);
            if(real!=null && real.data()==null && !VoxyPredictionBridge.air(real.uniform()))populated=255;
            for(int y=0;y<32;y++)for(int z=0;z<32;z++)for(int x=0;x<32;x++) {
                int i=y<<10|z<<5|x,octant=x>>4|(z>>4)<<1|(y>>4)<<2;
                long value=real==null ? 15L<<56 : real.get(i);
                boolean exact=authoritative.contains(Math.floorDiv((-2*32+x)*(1<<lod),16),Math.floorDiv((-3*32+z)*(1<<lod),16));
                if(exact || lod==0 && (populated&1<<octant)!=0 || !VoxyPredictionBridge.air(value))expected[i]=value;
            }
            VoxyPredictionBridge.mergeRealVoxels(predicted,real,lod,-2,0,-3,authoritative);
            assertArrayEquals(expected,predicted,"LOD "+lod+", real storage "+kind);
        }
    }

    @Test void sparseDenseDataPreservesUnknownAirAndLightAtEveryLod() {
        var random = new Random(789);
        for (int lod=0; lod<=5; lod++) for (int density : new int[]{0,1,17,99,100}) {
            long[] target = random.longs(32768).toArray(), expected = target.clone();
            long[] data = random.longs(32768).toArray();
            int populated = 0;
            for (int i=0; i<data.length; i++) {
                if (random.nextInt(100)>=density) data[i] &= ~(0xfffffL<<27);
                if (!VoxyPredictionBridge.air(data[i])) populated |= 1<<octant(i);
            }
            for (int i=0; i<data.length; i++) {
                if (!VoxyPredictionBridge.air(data[i]) || lod==0 && (populated & 1<<octant(i))!=0) expected[i]=data[i];
            }
            VoxyPredictionBridge.mergeReal(target,data,lod,-5,2,-1,(x,z)->false);
            assertArrayEquals(expected,target,"LOD "+lod+" density "+density);
        }
    }
    private static int octant(int i) { return (i>>4&1) | (i>>8&2) | (i>>12&4); }

    @Test void emptyRegionStillOverlaysNativeBlocksButNeverUnknownAir() {
        var live = VoxyRealCoverage.of(new Object());
        live.mark(-33,0,-1);
        var random = new Random(97);
        for (int lod=0; lod<=4; lod++) {
            int shift = lod+1;
            assertTrue(live.mayHaveCoverage(-33>>shift,0,-1,lod));
            assertFalse(live.mayHaveCoverage(-32>>shift,0,-1,lod));
            for (int stride : new int[]{1,7,211,65536}) {
                long[] target=random.longs(32768).toArray(), expected=target.clone();
                long[] data=random.longs(32768).toArray();
                for(int i=0;i<data.length;i++) if(i%stride!=0)data[i]&=~(0xfffffL<<27);
                VoxyPredictionBridge.mergeReal(expected,data,lod,-32>>shift,0,-1,(x,z)->false);
                VoxyPredictionBridge.mergeReal(target,data,lod,-32>>shift,0,-1,live);
                assertArrayEquals(expected,target);
                for (int face=0; face<6; face++) {
                    long[] plane=new long[1024];
                    java.util.Arrays.fill(plane, 7L<<27);
                    long[] reference=plane.clone();
                    var raw=new VoxyRenderAccess.Voxels(data,0);
                    VoxyPredictionBridge.mergeRealFace(reference,raw,face,lod,-32>>shift,0,-1,(x,z)->false,0);
                    VoxyPredictionBridge.mergeRealFace(plane,raw,face,lod,-32>>shift,0,-1,live,0);
                    assertArrayEquals(reference,plane);
                    VoxyPredictionBridge.mergeRealFace(plane,null,face,lod,-32>>shift,0,-1,live,0);
                    assertArrayEquals(reference,plane);
                }
            }
        }
    }

    @Test void coverageNeedsEveryVerticalBitIncludingTheSignBit() {
        for(int lod=0; lod<=4; lod++) {
            int width=2<<lod;
            var live=VoxyRealCoverage.of(new Object());
            for(int x=-width;x<0;x++)for(int z=0;z<width;z++)for(int y=-width;y<0;y++)
                if(x!=-1 || y!=-1 || z!=width-1)live.mark(x,y,z);
            assertFalse(VoxyPredictionBridge.fullyCovered(live,lod,-1,-1,0));
            live.mark(-1,-1,width-1);
            assertTrue(VoxyPredictionBridge.fullyCovered(live,lod,-1,-1,0));
        }
    }

    @Test void optionalMergeTimings() {
        if (System.getenv("VSS_BENCH_MERGE")==null) return;
        var live = VoxyRealCoverage.of(new Object());
        live.mark(-1,0,0);
        for (int density : new int[]{0,1,50,100}) {
            var random = new Random(123);
            long[] data = new long[32768], target = new long[32768];
            for (int i=0; i<data.length; i++) data[i]=(random.nextInt(100)<density ? 1L<<27 : 0) | (15L<<56);
            var raw = new VoxyRenderAccess.Voxels(data,0);
            for (int run=0;run<5;run++) {
                long start=System.nanoTime();
                for(int i=0;i<350;i++) VoxyPredictionBridge.mergeRealVoxels(target,raw,4,5,0,7,live);
                System.out.println("merge density="+density+" ns="+(System.nanoTime()-start)/350+" check="+java.util.Arrays.hashCode(target));
            }
        }
    }
}
