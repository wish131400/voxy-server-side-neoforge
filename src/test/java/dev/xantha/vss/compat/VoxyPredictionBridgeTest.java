package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.*;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class VoxyPredictionBridgeTest {
    @Test void pruningPublishedRequestsPreservesTheirFinalNativeInvalidation() throws Exception {
        var type=Class.forName("dev.xantha.vss.compat.VoxyPredictionBridge$Context");
        Object context=org.mockito.Mockito.mock(type,org.mockito.Mockito.CALLS_REAL_METHODS);
        var requested=new VoxySectionVersions();var dirty=new VoxyPendingSections();
        var predictionOnly=new java.util.HashSet<Long>();var delivered=new java.util.HashMap<Long,Object>();
        var waiters=new VoxySubdivisionWaiters();
        long pos=VoxyPredictionBridge.position(0,10000,0,0);
        requested.put(pos,new java.util.concurrent.atomic.AtomicLong(1));
        predictionOnly.add(pos);dirty.add(pos);waiters.add(pos);
        var fields=java.util.Map.of("requested",requested,"dirty",dirty,"predictionOnly",predictionOnly,
                "delivered",delivered,"cachedSections",new java.util.LinkedHashMap<>(),
                "pruner",new VoxySectionPruner(),"subdivisionWaiters",waiters,"feedback",new VoxyPublicationFeedback());
        for(var entry:fields.entrySet()) {
            var field=type.getDeclaredField(entry.getKey());field.setAccessible(true);field.set(context,entry.getValue());
        }
        var prune=type.getDeclaredMethod("prune",double.class,double.class,int.class);prune.setAccessible(true);
        prune.invoke(context,0d,0d,1024);
        assertFalse(requested.containsKey(pos));assertFalse(predictionOnly.contains(pos));
        assertFalse(waiters.contains(pos));
        assertTrue(dirty.contains(pos),"CPU retirement must not erase the final update of already published native geometry");
    }

    @Test void verticalFacesBatchNativeAirCoverageByColumn() {
        var maskReads = new java.util.concurrent.atomic.AtomicInteger();
        var authority = new VoxyPredictionBridge.RealColumn() {
            @Override public boolean contains(int x, int z) { return false; }
            @Override public boolean containsSectionAtLod(int x, int y, int z, int lod) {
                return (y & 1) == 0;
            }
            @Override public int coverageMask(int x, int firstY, int z, int count, int lod) {
                maskReads.incrementAndGet();
                return VoxyPredictionBridge.RealColumn.super.coverageMask(x, firstY, z, count, lod);
            }
        };
        long predicted = 1L << 27, nativeAir = 13L << 56;
        for (int face : new int[]{0, 1, 4, 5}) {
            long[] target = new long[1024];
            Arrays.fill(target, predicted);
            maskReads.set(0);
            VoxyPredictionBridge.mergeRealFace(target, null, face, 4, -1, -2, -3, authority, nativeAir);
            assertEquals(32, maskReads.get());
            for (int i = 0; i < target.length; i++) {
                assertEquals((i >> 5 & 1) == 0 ? nativeAir : predicted, target[i]);
            }
        }
    }

    @Test void sparseInteriorBlocksClaimOnlyTheirOwnFacesAndKeepNativeAirLighting() {
        long predicted = 1L << 27, nativeAir = 13L << 56;
        var unknown = (VoxyPredictionBridge.RealColumn) (x, z) -> false;
        for (int octant = 0; octant < 8; octant++) {
            int x = (octant & 1) * 16 + 8, z = (octant >> 1 & 1) * 16 + 8, y = (octant >> 2) * 16 + 8;
            long[] real = new long[32768];
            Arrays.fill(real, nativeAir);
            real[y << 10 | z << 5 | x] = 2L << 27;
            var voxels = new VoxyRenderAccess.Voxels(real, 0);
            for (int face = 0; face < 6; face++) {
                long[] actual = new long[1024];
                Arrays.fill(actual, predicted);
                VoxyPredictionBridge.mergeRealFace(actual, voxels, face, 0, -1, -2, -3, unknown, 15L << 56);
                for (int i = 0; i < actual.length; i++) {
                    int index = VoxyFaceData.index(face, i);
                    int faceOctant = (index >> 4 & 1) | (index >> 9 & 1) << 1 | (index >> 14 & 1) << 2;
                    assertEquals(faceOctant == octant ? nativeAir : predicted, actual[i]);
                }
            }
        }
    }

    @Test void faceMergeMatchesFullMergeForEveryDirectionLodAndRealAirMode() {
        var random=new java.util.Random(451);
        for(int lod=0;lod<=4;lod++)for(int mode=0;mode<5;mode++) {
            long[] predicted=random.longs(32768).toArray();long[] data=mode==0?null:new long[32768];
            if(data!=null)for(int i=0;i<data.length;i++)data[i]=random.nextInt(80)==0?3L<<27:15L<<56;
            VoxyRenderAccess.Voxels real=mode==0?null:mode<3?new VoxyRenderAccess.Voxels(data,0):new VoxyRenderAccess.Voxels(null,mode==3?15L<<56:7L<<27);
            VoxyPredictionBridge.RealColumn authority=(x,z)->Math.floorMod(x*17+z,5)==0;
            long[] expected=predicted.clone();VoxyPredictionBridge.mergeRealVoxels(expected,real,lod,-1,0,-1,authority);
            for(int face=0;face<6;face++) {
                long[] actual=new long[1024];for(int i=0;i<1024;i++)actual[i]=predicted[VoxyFaceData.index(face,i)];
                VoxyPredictionBridge.mergeRealFace(actual,real,face,lod,-1,-1,authority,15L<<56);
                for(int i=0;i<1024;i++)assertEquals(expected[VoxyFaceData.index(face,i)],actual[i]);
            }
        }
    }
    @Test void confirmedRealAirWinsWithoutErasingAdjacentPrediction() {
        long[] predicted = new long[32768], real = new long[32768]; Arrays.fill(predicted,1L<<27);
        VoxyPredictionBridge.mergeReal(predicted,real,0,-1,0,-1,(x,z)->x==-2 && z==-2);
        assertEquals(0,predicted[0]);
        assertEquals(1L<<27,predicted[31]);
        assertEquals(1L<<27,predicted[31<<5]);
    }
    @Test void storedRealCellsKeepTheirAirAndDoNotClaimTheOtherThreeColumns() {
        long[] predicted = new long[32768], real = new long[32768]; Arrays.fill(predicted,1L<<27);
        Arrays.fill(real,15L<<56); // Voxy initializes unknown cells to sky-lit air, not zero.
        real[0]=2L<<27;
        VoxyPredictionBridge.mergeReal(predicted,real,0,0,0,0,(x,z)->false);
        assertEquals(2L<<27,predicted[0]);
        assertEquals(15L<<56,predicted[1]);
        assertEquals(1L<<27,predicted[16]);
        assertEquals(1L<<27,predicted[16<<10]);
    }
    @Test void unknownSkyAirDoesNotClaimPredictionButConfirmedAbsentSectionsDo() {
        long[] predicted = new long[32768], real = new long[32768]; Arrays.fill(predicted,1L<<27);
        Arrays.fill(real,15L<<56);
        VoxyPredictionBridge.mergeReal(predicted,real,0,0,0,0,(x,z)->false);
        assertTrue(Arrays.stream(predicted).allMatch(v->v==(1L<<27)));
        VoxyPredictionBridge.mergeReal(predicted,null,0,0,0,0,(x,z)->x==0 && z==0);
        assertEquals(15L<<56,predicted[0]); assertEquals(1L<<27,predicted[16]);
        assertEquals(1L<<27,predicted[16<<5]);
    }
    @Test void childMasksRespectVoxyOctantOrderAndEmptySections() {
        long[] data = new long[32768];
        assertEquals(0,VoxyPredictionBridge.children(data,4));
        data[16<<10 | 16<<5 | 16]=1L<<27;
        assertEquals((byte)128,VoxyPredictionBridge.children(data,4));
        assertEquals((byte)255,VoxyPredictionBridge.children(data,0));
    }
    @Test void airScanIgnoresMetadataButFindsEveryLaneOnBothSidesOfOctantBoundaries() {
        long[] data = new long[32768];
        long metadata = ~(0xfffffL << 27);
        Arrays.fill(data, metadata);
        assertEquals(0, VoxyPredictionBridge.children(data, 0));
        assertEquals(0, VoxyPredictionBridge.children(data, 4));
        for (int y : new int[]{0, 15, 16, 31}) for (int z : new int[]{0, 15, 16, 31}) {
            for (int x = 0; x < 32; x++) {
                int index = y * 1024 + z * 32 + x;
                int octant = x / 16 + 2 * (z / 16) + 4 * (y / 16);
                data[index] = metadata | (1L << (27 + x % 20));
                assertEquals((byte) (1 << octant), VoxyPredictionBridge.children(data, 4));
                assertEquals((byte) 255, VoxyPredictionBridge.children(data, 0));
                data[index] = metadata;
            }
        }
    }

    @Test void lastNativeBlockClaimsOnlyItsOwnLeafOctantIncludingAir() {
        long[] target = new long[32768], real = new long[32768];
        Arrays.fill(target, 1L << 27);
        real[32767] = 1L << 46;
        VoxyPredictionBridge.mergeReal(target, real, 0, 0, 0, 0, (x,z) -> false);
        assertEquals(1L << 46, target[32767]);
        assertEquals(0, target[16 << 10 | 16 << 5 | 16]);
        assertEquals(1L << 27, target[16 << 10 | 16 << 5 | 15]);
        assertEquals(1L << 27, target[0]);
    }

    @Test void sparseOldCoarseDataDoesNotClaimAirAcrossAHugeOctant() {
        long[] predicted=new long[32768],real=new long[32768];Arrays.fill(predicted,1L<<27);
        real[0]=2L<<27;
        VoxyPredictionBridge.mergeReal(predicted,real,4,0,0,0,(x,z)->false);
        assertEquals(2L<<27,predicted[0]);assertEquals(1L<<27,predicted[1]);
    }
    @Test void signedCoordinatesRoundTripAtEveryNativeLevel() {
        for(int lod=0;lod<=4;lod++) {
            long p=VoxyPredictionBridge.position(lod,-123,-2,-789);
            assertEquals(lod,VoxyPredictionBridge.level(p)); assertEquals(-123,VoxyPredictionBridge.x(p));
            assertEquals(-2,VoxyPredictionBridge.y(p)); assertEquals(-789,VoxyPredictionBridge.z(p));
        }
    }
    @Test void groupedRealMergePreservesOriginalResultsForSparseDataAndAuthoritativeAirAtEveryLevel() {
        var random=new java.util.Random(371);
        for(int lod=0;lod<=4;lod++)for(int mode=0;mode<3;mode++) {
            long[] expected=new long[32768], actual=new long[32768], real=mode==0?null:new long[32768];
            Arrays.fill(expected,7L<<27);Arrays.fill(actual,7L<<27);
            if(real!=null)for(int i=0;i<real.length;i++)real[i]=random.nextInt(64)==0?2L<<27:15L<<56;
            VoxyPredictionBridge.RealColumn columns=(x,z)->Math.floorMod(x*17+z,5)==0;
            boolean[] populated=new boolean[8];
            if(real!=null)for(int i=0;i<real.length;i++)if(!VoxyPredictionBridge.air(real[i]))
                populated[(i&31)>>4|(i>>5&31)>>4<<1|(i>>10)>>4<<2]=true;
            for(int z=0;z<32;z++)for(int x=0;x<32;x++)for(int y=0;y<32;y++) {
                int i=y<<10|z<<5|x;long v=real==null?15L<<56:real[i];
                boolean exact=columns.contains(Math.floorDiv(-(32<<lod)+x*(1<<lod),16),Math.floorDiv(-(32<<lod)+z*(1<<lod),16));
                if(exact||lod==0&&populated[(x>>4)|(z>>4)<<1|(y>>4)<<2]||!VoxyPredictionBridge.air(v))expected[i]=v;
            }
            VoxyPredictionBridge.mergeReal(actual,real,lod,-1,0,-1,columns);
            assertArrayEquals(expected,actual,"level="+lod+", mode="+mode);
        }
    }


    @Test void nativeFaceCopiesOnlyTheRequestedPlaneIncludingMissingAndUniformNeighbors() {
        long[] data = new java.util.Random(19).longs(32768).toArray();
        for (var raw : new VoxyRenderAccess.Voxels[]{null, new VoxyRenderAccess.Voxels(null, -1L),
                new VoxyRenderAccess.Voxels(data, 0)}) {
            for (int direction = 0; direction < 6; direction++) {
                int face = direction ^ 1, offset = direction * 1024;
                long[] actual = new long[6144];
                Arrays.fill(actual, 42L);
                long[] expected = actual.clone();
                for (int i = 0; i < 1024; i++)
                    expected[offset + i] = raw == null ? 0L : raw.get(VoxyFaceData.index(face, i));
                VoxyPredictionBridge.copyNativeFace(raw, face, actual, offset);
                assertArrayEquals(expected, actual);
            }
        }
    }

    @Test void sparseMergeReusesNativeOccupancyAndPreservesEveryPlane() {
        var unknown = new VoxyPredictionBridge.RealColumn() {
            public boolean contains(int x, int z) { return false; }
            public boolean mayHaveCoverage(int x, int y, int z, int lod) { return false; }
        };
        long air = (15L << 56) | (77L << 47) | 31L;
        long prediction = 4L << 27;
        for (int lod = 0; lod <= 4; lod++) for (int stride : new int[]{0, 32768, 37, 1}) {
            long[] data = new long[32768], merged = new long[32768];
            Arrays.fill(data, air);
            Arrays.fill(merged, prediction);
            if (stride > 0) for (int i = 32767; i >= 0; i -= stride) data[i] |= 1L << 46;
            var raw = new VoxyRenderAccess.Voxels(data, 0);
            var evidence = VoxyPredictionBridge.mergeAndInspect(merged, raw, lod, -2, 0, 1, unknown, air);
            assertEquals(stride == 0 ? VoxyPredictionBridge.NativeBlocks.EMPTY : VoxyPredictionBridge.NativeBlocks.PRESENT, evidence);
            if (lod > 0) for (int i = 0; i < data.length; i++)
                assertEquals(data[i] == air ? prediction : data[i], merged[i]);
            for (int face = 0; face < 6; face++) {
                long[] plane = new long[1024];
                Arrays.fill(plane, prediction);
                VoxyPredictionBridge.mergeRealFace(plane, raw, face, lod, -2, 0, 1, unknown, air);
                for (int i = 0; i < plane.length; i++) assertEquals(merged[VoxyFaceData.index(face, i)], plane[i]);
            }
        }
        for (long value : new long[]{air, air | 1L << 27}) {
            long[] data = new long[32768];
            data[32767] = value;
            var raw = new VoxyRenderAccess.Voxels(data, 0);
            var evidence = VoxyPredictionBridge.mergeAndInspect(new long[32768], raw, 2, 0, 0, 0, (x,z) -> true, air);
            assertEquals(value == air, evidence.empty(raw));
        }
    }
}
