package dev.xantha.vss.client.prediction;

import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL43C.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.lwjgl.opengl.GL;

class GpuTerrainPreviewTest {
    @Test
    void frameBudget() {
        assertTrue(GpuPreviewQueue.useGpu("auto"));
        assertTrue(GpuPreviewQueue.useGpu("gpu"));
        assertTrue(GpuPreviewQueue.useGpu("max"));
        assertFalse(GpuPreviewQueue.useGpu("cpu"));
        assertFalse(GpuPreviewDispatch.permitted("cpu", false, 120, 8_000_000, 0));
        assertFalse(GpuPreviewDispatch.permitted("auto", false, 45, 20_000_000, 0));
        assertFalse(GpuPreviewDispatch.permitted("max", true, 120, 8_000_000, 0));
        assertFalse(GpuPreviewDispatch.permitted("gpu", false, 90, 24_000_000, 0));
        assertFalse(GpuPreviewDispatch.permitted("auto", false, 120, 8_000_000, 10));
        assertTrue(GpuPreviewDispatch.permitted("auto", false, 120, 8_000_000, 0));
    }

    @Test
    void vanillaPreviewCanReuseMaterialsAcrossAlignedColumns() throws Exception {
        DensityMemoBenchTest.bootstrap();
        var sampler = DensityMemoBenchTest.sampler(LithostitchedNativeTest.document(), 42L);
        var batch = sampler.previewBatch();
        assertNotNull(batch);
        for (int x = -2048; x < 2048; x += 32)
            assertEquals(sampler.samplePreview(x, -x), sampler.batchedPreview(x, -x, batch));
    }

    @Test
    @EnabledIfSystemProperty(named="vss.gpuTests", matches="true")
    void overworldHeightAndState() throws Exception {
        DensityMemoBenchTest.bootstrap();
        assertTrue(glfwInit());
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 4);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
        long window = glfwCreateWindow(16,16,"VSS terrain validation",0,0);
        assertNotEquals(0, window);
        try {
            glfwMakeContextCurrent(window);
            GL.createCapabilities();
            System.out.println("Terrain GPU " + glGetString(GL_RENDERER));
            int sentinel = glGenBuffers();
            glBindBuffer(GL_SHADER_STORAGE_BUFFER, sentinel);
            glBufferData(GL_SHADER_STORAGE_BUFFER, 8192, GL_STATIC_DRAW);
            glBindBufferRange(GL_SHADER_STORAGE_BUFFER, 2, sentinel, 4096, 512);
            for (long seed : new long[]{42L, -871904571L}) {
                var sampler = DensityMemoBenchTest.sampler(LithostitchedNativeTest.document(), seed);
                var plan = sampler.gpuPlan();
                System.out.println("Terrain seed=" + seed + " nodes=" + plan.code()[7] + " layout=" + java.util.Arrays.toString(java.util.Arrays.copyOf(plan.code(),8)) + " table=" + plan.table().length);
                try (var kernel = new GpuTerrainKernel(plan)) {
                    long start = System.nanoTime();
                    while (!kernel.ready()) {
                        if (System.nanoTime()-start > 10_000_000_000L) fail("link timeout");
                        Thread.onSpinWait();
                    }
                    for (int size : new int[]{1, 8, 32}) verify(kernel, sampler, size);
                    nativePipeline(kernel, seed);
                    displayPipeline(plan,seed);
                    plantPipeline(DensityMemoBenchTest.sampler(LithostitchedNativeTest.document(),seed));
                    pipeline(kernel, sampler);
                }
                assertEquals(sentinel, glGetInteger(GL_SHADER_STORAGE_BUFFER_BINDING));
                assertEquals(sentinel, glGetIntegeri(GL_SHADER_STORAGE_BUFFER_BINDING, 2));
                assertEquals(4096, glGetInteger64i(GL_SHADER_STORAGE_BUFFER_START, 2));
                assertEquals(512, glGetInteger64i(GL_SHADER_STORAGE_BUFFER_SIZE, 2));
                assertEquals(0, glGetInteger(GL_CURRENT_PROGRAM));
                assertEquals(GL_NO_ERROR, glGetError());
            }
            glDeleteBuffers(sentinel);
        } finally {
            GL.setCapabilities(null);
            glfwMakeContextCurrent(0);
            glfwDestroyWindow(window);
            glfwTerminate();
        }
    }

    @Test
    void sharedReservationsAndRegionCost() {
        var previews = new GpuPreviewQueue(null);
        previews.measured(9000,1,1L,4);
        assertTrue(previews.cooling(1_999_999_999L));
        assertFalse(previews.cooling(2_000_000_001L));
        previews.measured(500,5,2_000_000_002L,4);
        assertTrue(previews.cooling(6_000_000_000L));
        previews.clear();
        assertFalse(previews.cooling(6_000_000_000L));
        for (int i=0;i<3;i++) previews.measured(2600,1,10+i,2);
        assertTrue(previews.cooling(15L));
        int selected=0;
        for (int i=-1024;i<1024;i++) if (GpuPreviewQueue.selected(i,i>>3,3,2)) selected++;
        assertTrue(selected>440 && selected<585);
        var queue = new GpuDisplayQueue();
        var job = queue.offer(0,0,8,1);
        var batch = queue.take(1,1);
        assertNull(queue.claim(job,1));
        queue.finish(batch,new int[256],1,1);
        assertEquals(1L,queue.snapshot().get("stale"));
        job = queue.offer(0,0,8,1);
        queue.finish(queue.take(1,1),new int[256],2,1);
        assertNull(queue.claim(job,2));
        var policy = new GpuDisplayPolicy();
        assertFalse(policy.begin(8,false).measured());
        for (int i=0;i<6;i++) {
            var trial=policy.begin(8,true);
            assertEquals(i%2==1,trial.gpu());
            policy.finish(trial,trial.gpu()?700:1000,256,trial.gpu(),trial.gpu(),true);
        }
        assertEquals(8,policy.minimumGpuSpacing());
        for (int i=0;i<16;i++) {
            var trial=policy.begin(8,true);
            policy.finish(trial,1000,256,trial.gpu(),false,true);
        }
        assertEquals(Integer.MAX_VALUE,policy.minimumGpuSpacing());
    }

    private static void plantPipeline(ClientTerrainSampler sampler) throws Exception {
        var ground = new PredictionFarGround(sampler);
        try (var kernel = new GpuTerrainKernel(ground.seed)) {
            long start = System.nanoTime();
            while (!kernel.ready()) if (System.nanoTime()-start>10_000_000_000L) fail("plant link timeout");
            for (int base : new int[]{-29_997_056,-1024,0,29_997_056}) {
                var range = new PredictionDecorationRange(true,620,base+84,-base+402);
                var job = new GpuPlantQueue.Job(base,-base,ground.seed,range,1);
                kernel.submit(job.input(),range);
                glFlush();
                start=System.nanoTime();
                int[] sites;
                while ((sites=kernel.poll())==null)
                    if (System.nanoTime()-start>5_000_000_000L) fail("plant fence timeout");
                int side=GpuPlantQueue.SIDE;
                assertEquals(side*side,sites.length);
                assertEquals(Math.floorDiv(base+1024+25,5),job.minX()+side-1);
                int filtered=0;
                try (var ignored=range.enter()) {
                    for(int i=0;i<sites.length;i++) {
                        int gx=job.minX()+i%side,gz=job.minZ()+i/side;
                        long root=ground.root(gx,gz);
                        int x=ground.x(gx,root),z=ground.z(gz,root);
                        assertEquals(GpuPlantQueue.encode(gx,gz,x,z),sites[i]);
                        if ((sites[i]&GpuPlantQueue.OUTSIDE)!=0) filtered++;
                    }
                }
                assertTrue(filtered>0 && filtered<sites.length);
                System.out.println("Plant sites="+sites.length+" filtered="+filtered+" gpuUs="+kernel.elapsedMicros);
            }
        } finally { sampler.close(); }
    }

    private static void displayPipeline(GpuDensityPlan plan,long seed) throws Exception {
        var doc = LithostitchedNativeTest.document();
        var a = DensityMemoBenchTest.sampler(doc,seed);
        var b = DensityMemoBenchTest.sampler(doc,seed);
        doc.add("possible_biomes",new com.google.gson.JsonArray());
        long zoom = net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(seed);
        try (var kernel = new GpuTerrainKernel(plan,true);
             var cpu = new RustTerrainSampler(RustWorldgenBackend.create(seed,zoom,doc.toString()),a.profile(),a);
             var gpu = new RustTerrainSampler(RustWorldgenBackend.create(seed,zoom,doc.toString()),b.profile(),b)) {
            long start=System.nanoTime();
            while (!kernel.ready()) {
                if (System.nanoTime()-start>15_000_000_000L) fail("display shader timeout");
                Thread.onSpinWait();
            }
            for (int step : new int[]{8,32,128}) {
                int x=step==128 ? 29_996_800 : -6144, z=-x;
                kernel.submit(new int[]{x,z,step,16});
                glFlush();
                start=System.nanoTime();
                int[] heights;
                while ((heights=kernel.poll())==null)
                    if (System.nanoTime()-start>5_000_000_000L) fail("display fence timeout");
                var expected = new ClientColumnSample[256];
                var actual = new ClientColumnSample[256];
                int valid=0, matched=0;
                for (int h:heights) if (!GpuPreviewQueue.needsCpu(h)) {
                    assertTrue(h>=-64 && h<=320);
                    valid++;
                }
                assertTrue(valid>192);
                for (int j=0;j<16;j+=8) for (int i=0;i<16;i+=8) {
                    int k=j*16+i;
                    cpu.sampleDisplayGridInPlace(x+i*step,z+j*step,step,8,8,expected,k,16);
                    gpu.sampleDisplayHeights(x+i*step,z+j*step,step,actual,k,16,heights,k);
                }
                assertArrayEquals(expected,actual);
                for (int i=0;i<256;i++) {
                    assertFalse(actual[i].sparsePreview());
                    if (actual[i].surfaceY()==heights[i]) matched++;
                }
                System.out.println("Cell step="+step+" valid="+valid+" matchingSurface="+matched+" gpuUs="+kernel.elapsedMicros);
            }
        }
    }

    private static void nativePipeline(GpuTerrainKernel kernel, long seed) throws Exception {
        assertTrue(RustTerrainSampler.available());
        var doc = LithostitchedNativeTest.document();
        var source = DensityMemoBenchTest.sampler(doc, seed);
        doc.add("possible_biomes", new com.google.gson.JsonArray());
        long world = RustWorldgenBackend.create(seed,
                net.minecraft.world.level.biome.BiomeManager.obfuscateSeed(seed), doc.toString());
        var config = dev.xantha.vss.config.VSSClientConfig.CONFIG;
        String previous = config.predictionGpuMode;
        var dimension = net.minecraft.world.level.Level.OVERWORLD;
        try (var rust = new RustTerrainSampler(world, source.profile(), source);
             var manager = new PredictionTileManager(dimension, rust, PredictionMemoryBudget.SHARED, null)) {
            var input = java.nio.ByteBuffer.allocateDirect(12).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            var output = java.nio.ByteBuffer.allocateDirect(40).order(java.nio.ByteOrder.LITTLE_ENDIAN);
            assertThrows(IllegalArgumentException.class, () ->
                    RustWorldgenBackend.previewHeightPoints(world, input, output, 2));
            input.putInt(8, 321);
            assertThrows(IllegalArgumentException.class, () ->
                    RustWorldgenBackend.previewHeightPoints(world, input, output, 1));
            input.putInt(8, 201);
            assertEquals(1, RustWorldgenBackend.previewHeightPoints(world, input, output, 1));
            assertEquals(201, output.getInt(0));

            config.predictionGpuMode = "gpu";
            var queue = manager.gpuPreviews;
            queue.offer(new PredictionTileManager.PredictionTileKey(dimension, -15, 11, 2));
            var tickets = queue.take(1);
            assertEquals(1, tickets.size());
            var grid = tickets.get(0).grid();
            long now = tickets.get(0).created();
            queue.dispatching(now);
            assertTrue(queue.reserve(grid,manager.meshRevision.get(),now+1,false));
            assertFalse(queue.reserve(grid,manager.meshRevision.get(),now+50_000_000L,false));
            queue.enqueue(grid,manager.meshRevision.get());
            var retry = queue.take(1);
            queue.finish(tickets,new int[100]);
            assertEquals(0,queue.snapshot().get("ready"));
            tickets = retry;
            assertEquals(1,tickets.size());
            kernel.submit(new int[]{grid.x(), grid.z(), grid.step(), 10});
            glFlush();
            long start = System.nanoTime();
            int[] heights;
            while ((heights = kernel.poll()) == null) {
                if (System.nanoTime() - start > 5_000_000_000L) fail("native pipeline timeout");
                Thread.onSpinWait();
            }
            heights[59] = heights[60] = GpuTerrainKernel.DEFER;
            queue.finish(tickets, heights);
            var retained = rust.sample(grid.x(), grid.z());
            var target = new ClientColumnSample[100];
            target[11] = retained;
            var result = manager.gridSampler.sampleGridFast(grid.x(), grid.z(), grid.step(), 10,
                    target, true, false, false, true, () -> true);
            assertEquals(1L, queue.snapshot().get("rustHits"));
            assertSame(retained, result[11]);
            var expected = new ClientColumnSample[100];
            expected[11] = retained;
            java.util.Arrays.fill(heights, GpuTerrainKernel.DEFER);
            rust.sampleHeightGrid(grid, heights, expected, () -> true);
            assertArrayEquals(expected, result);
            assertTrue(result[60].sparsePreview());
            assertFalse(result[60].reusableForDisplay());
            assertEquals(0L, rust.samplingPerformance().get("previewRowHits"));
            assertEquals(retained, rust.sample(grid.x(), grid.z()));

            config.predictionGpuMode = "cpu";
            long calls = (long) rust.samplingPerformance().get("nativePreviewCalls");
            var cpu = new ClientColumnSample[100];
            cpu[11] = retained;
            manager.gridSampler.sampleGridFast(grid.x(), grid.z(), grid.step(), 10,
                    cpu, true, false, false, true, () -> true);
            assertEquals(calls + 2, rust.samplingPerformance().get("nativePreviewCalls"));
            assertSame(retained, cpu[11]);
            for (int i = 0; i < cpu.length; i++) {
                assertEquals(expected[i].withFlags(expected[i].flags() & ~ClientColumnSample.FLAG_SPARSE_PREVIEW), cpu[i]);
            }
            var replay = new ClientColumnSample[100];
            replay[11] = retained;
            manager.gridSampler.sampleGridFast(grid.x(), grid.z(), grid.step(), 10,
                    replay, true, false, false, true, () -> true);
            assertArrayEquals(cpu, replay);
            assertEquals(calls + 2, rust.samplingPerformance().get("nativePreviewCalls"));
        } finally { config.predictionGpuMode = previous; }
    }

    private static void pipeline(GpuTerrainKernel kernel, ClientTerrainSampler sampler) {
        var config = dev.xantha.vss.config.VSSClientConfig.CONFIG;
        String previous = config.predictionGpuMode;
        config.predictionGpuMode = "auto";
        var dimension = net.minecraft.world.level.Level.OVERWORLD;
        try (var manager = new PredictionTileManager(dimension, sampler, PredictionMemoryBudget.SHARED, null)) {
            var q = manager.gpuPreviews;
            for (int k=0; k<3; k++) {
                var key = new PredictionTileManager.PredictionTileKey(dimension, 12+k, -12, 2);
                q.offer(key);
                var jobs = q.take(1);
                assertEquals(1, jobs.size());
                var grid = jobs.get(0).grid();
                kernel.submit(new int[]{grid.x(), grid.z(), grid.step(), 10});
                glFlush();
                int[] output;
                long start = System.nanoTime();
                while ((output=kernel.poll())==null) {
                    if (System.nanoTime()-start > 5_000_000_000L) fail("pipeline timeout");
                    Thread.onSpinWait();
                }
                if (k==2) manager.meshRevision.incrementAndGet();
                q.finish(jobs, output);
                var input = new ClientColumnSample[100];
                var retained = sampler.samplePreview(grid.x(),grid.z());
                input[11] = retained;
                if (k==2) {
                    assertFalse(q.fill(grid.x(),grid.z(),grid.step(),input,false,()->true));
                    assertNull(input[0]);
                    break;
                }
                var result = manager.gridSampler.sampleGridFast(grid.x(),grid.z(),grid.step(),10,
                        input,true,false,false,true,()->true);
                config.predictionGpuMode = "cpu";
                var baseline = manager.gridSampler.sampleGridFast(grid.x(),grid.z(),grid.step(),10,
                        new ClientColumnSample[100],true,false,false,true,()->true);
                config.predictionGpuMode = "auto";
                assertSame(retained,result[11]);
                assertTrue(result[0].sparsePreview());
                for (int i=0;i<100;i++) {
                    if (i==11) continue;
                    assertFalse(result[i].reusableFor(true));
                    assertFalse(result[i].reusableForDisplay());
                    var original = sampler.samplePreview(grid.blockX(i),grid.blockZ(i));
                    assertEquals(original,baseline[i]);
                    assertEquals(original,result[i].withFlags(result[i].flags() & ~ClientColumnSample.FLAG_SPARSE_PREVIEW));
                }
            }
            assertEquals(2L,q.snapshot().get("hits"));
            var g = new GpuPreviewQueue.Grid(8192, 8192, 32);
            q.clear();
            q.enqueue(g, manager.meshRevision.get());
            var tickets = q.take(1);
            var bad = new int[100];
            bad[0] = sampler.densitySurfaceY(g.blockX(0), g.blockZ(0)) + 2;
            q.finish(tickets, bad);
            var target = new ClientColumnSample[100];
            assertFalse(q.fill(g.x(), g.z(), g.step(), target, true, ()->true));
            assertTrue(q.failed);
            assertTrue(java.util.Arrays.stream(target).allMatch(java.util.Objects::isNull));
        } finally { config.predictionGpuMode = previous; }
    }

    private static void verify(GpuTerrainKernel kernel, ClientTerrainSampler sampler, int size) {
        int[] grids = new int[size * 4];
        for (int i=0; i<size; i++) {
            grids[i*4] = i==0 ? 0 : (i%2==0 ? -1 : 1)*(29_998_000 - i*90371);
            grids[i*4+1] = i==0 ? 0 : (i%3==0 ? -1 : 1)*(29_998_000 - i*731);
            grids[i*4+2] = 32 << (i%4);
            grids[i*4+3] = 10;
        }
        grids[0] = size==1 ? 0 : 29_999_600;
        grids[1] = -grids[0];
        int[] heights = null;
        long[] times = new long[7];
        for (int j=0; j<times.length; j++) {
            long start = System.nanoTime();
            kernel.submit(grids);
            glFlush();
            while ((heights = kernel.poll()) == null) {
                if (System.nanoTime()-start > 5_000_000_000L) fail("fence timeout");
                Thread.onSpinWait();
            }
            times[j] = System.nanoTime()-start;
        }
        java.util.Arrays.sort(times);
        int max = 0, errors = 0, deferred = 0;
        long start = System.nanoTime();
        for (int i=0; i<heights.length; i++) {
            int k = (i/100)*4;
            int x = grids[k] + (i%10-1)*grids[k+2], z = grids[k+1]+(i/10%10-1)*grids[k+2];
            int cpu = sampler.densitySurfaceY(x,z);
            if (GpuPreviewQueue.needsCpu(heights[i])) { deferred++; continue; }
            assertTrue(heights[i] >= -64 && heights[i] <= 320);
            int difference = Math.abs(cpu-heights[i]);
            if (difference!=0 && ++errors<=3) System.out.println("Mismatch " + x + "," + z + " GPU=" + heights[i] + " CPU=" + cpu);
            max = Math.max(max,difference);
        }
        System.out.printf(java.util.Locale.ROOT,"Terrain n=%d medianGPU=%.3fms JavaCheck=%.3fms different=%d max=%d deferred=%d%n",
                heights.length,times[3]/1e6,(System.nanoTime()-start)/1e6,errors,max,deferred);
        assertTrue(deferred<heights.length/3);
        assertEquals(0, errors);
    }
}
