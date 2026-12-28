package dev.xantha.vss.client.prediction;

import dev.xantha.vss.config.VSSClientConfig;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL;

/** One render-thread compute session across all world managers. */
final class GpuPreviewDispatch {
    private static GpuPreviewDispatch active;
    private final GpuPreviewQueue queue;
    private final ClientTerrainSampler context;
    private final CompletableFuture<GpuDensityPlan> preparation;
    private GpuTerrainKernel kernel, displayKernel, plantKernel;
    private GpuPlantQueue.Job sites;
    private long plantSeed;
    private boolean lastPlants;
    private List<GpuDisplayQueue.Request> regions;
    private boolean preferDisplay;
    private List<GpuPreviewQueue.Ticket> batch;
    private long nextFrame, submittedFrame;
    private float yaw, pitch;
    private int capacity = 6;

    private GpuPreviewDispatch(GpuPreviewQueue queue, ClientTerrainSampler context) {
        this.queue = queue;
        this.context = context;
        queue.status = "preparing";
        preparation = CompletableFuture.supplyAsync(() -> {
            try { return context.gpuPlan(); }
            catch (ReflectiveOperationException failure) { throw new CompletionException(failure); }
        });
    }

    static void frame() {
        String mode = VSSClientConfig.CONFIG.predictionGpuMode;
        if (active == null && "cpu".equals(mode)) return;
        var mc = Minecraft.getInstance();
        var manager = mc.level == null ? null : ClientPredictionState.gpuManager(mc.level.dimension());
        var queue = manager == null ? null : manager.gpuPreviews;
        boolean enabled = queue != null && queue.enabled();
        try {
            if (active != null && (!enabled || active.queue != queue
                    || active.context != manager.sampler().decorationContext())) retire();
            if (!enabled || mc.isPaused() || active == null && !queue.pending()) return;
            if (active == null) {
                var sampler = manager.sampler();
                var context = sampler.decorationContext();
                if (context == null || context.getClass() != ClientTerrainSampler.class
                        || sampler.supportsLodGrid() || sampler.floatingTerrain() || sampler.basicInteriorTerrain()
                        || !(sampler == context || sampler instanceof RustTerrainSampler
                        || sampler instanceof PredictionSurfaceTerrainSampler)
                        || !GL.getCapabilities().OpenGL43 || PredictionGridSampler.strictDisplaySampling()) {
                    queue.fail("unsupported sampler, strict display or missing OpenGL 4.3");
                    return;
                }
                active = new GpuPreviewDispatch(queue, context);
            }
            var camera = mc.gameRenderer.getMainCamera();
            active.tick(mode, camera.getYRot(), camera.getXRot(), PredictionIrisBridge.shadersActive());
        } catch (Exception | LinkageError failure) {
            if (queue != null) queue.fail(failure.toString());
            retire();
        }
    }

    private static void retire() {
        var old = active;
        active = null;
        if (old == null) return;
        old.preparation.cancel(false);
        old.queue.clear();
        if (!old.queue.failed) old.queue.status = "idle";
        if (old.kernel != null) old.kernel.close();
        if (old.displayKernel != null) old.displayKernel.close();
        if (old.plantKernel != null) old.plantKernel.close();
    }

    static boolean permitted(String mode, boolean shaders, double fps, long gap, float turn) {
        if (shaders || fps <= 0 || turn > 6 || gap > 1_350_000_000.0 / fps) return false;
        return switch (mode) {
            case "auto" -> fps >= 60 && gap <= 19_000_000L;
            case "gpu" -> fps >= 45 && gap <= 25_000_000L;
            case "max" -> fps >= 30 && gap <= 36_000_000L;
            default -> false;
        };
    }

    void tick(String mode, float newYaw, float newPitch, boolean shaders) throws java.io.IOException {
        long frame = PredictionFramePace.frameId();
        float turn = Math.max(Math.abs(net.minecraft.util.Mth.wrapDegrees(newYaw-yaw)), Math.abs(newPitch-pitch));
        yaw = newYaw;
        pitch = newPitch;
        double fps = PredictionFramePace.averageFps();
        if (batch != null || regions != null || sites != null) {
            var activeKernel = sites != null ? plantKernel : regions != null ? displayKernel : kernel;
            int[] output = activeKernel.poll();
            if (output == null) {
                if (frame-submittedFrame > 1) queue.paced();
                if (frame-submittedFrame > 120) queue.fail("GPU timeout");
                return;
            }
            long micros = activeKernel.elapsedMicros;
            lastPlants = sites != null;
            if (sites != null) {
                queue.plants.finish(sites,output);
                sites = null;
            } else if (regions != null) {
                queue.display.finish(regions,output,queue.epoch(),micros*1000);
                regions = null;
            } else {
                queue.finish(batch, output);
                batch = null;
            }
            capacity = micros > 2400 ? Math.max(2, capacity/2) : Math.min(16, capacity+1);
            queue.measured(micros,frame-submittedFrame,System.nanoTime(),capacity);
            // Amortize measured GPU time. This is a submission budget, not an FPS guarantee.
            double fraction = mode.equals("max") ? .12 : mode.equals("gpu") ? .06 : .03;
            long spacing = (long)Math.ceil(micros * Math.max(30, fps) / (1e6*fraction));
            nextFrame = submittedFrame + Math.max(1, Math.min(120, spacing));
            queue.status = "ready";
        }
        if (queue.cooling(System.nanoTime())) {
            queue.status = "cooldown";
            return;
        }
        if (!preparation.isDone() || frame < nextFrame) return;
        if (!permitted(mode, shaders, fps, PredictionFramePace.lastGapNanos(), turn)) {
            queue.paced();
            queue.status = shaders ? "shaders" : "paced";
            nextFrame = frame+3;
            return;
        }
        if (kernel != null && kernel.ready()) queue.dispatching(System.nanoTime());
        if (!queue.pending()) return;
        if (queue.plants.pending() && (!lastPlants || !queue.previewsPending() && !queue.display.pending())) {
            try {
                if (submitPlants(frame)) return;
            } catch (IllegalArgumentException | java.io.IOException unsupported) {
                queue.plants.disable(unsupported.toString());
                if (plantKernel != null) plantKernel.close();
                plantKernel = null;
            }
        }
        if (queue.display.pending() && (preferDisplay || !queue.previewsPending())) {
            try {
                if (submitDisplay(mode, frame)) return;
            } catch (IllegalArgumentException | java.io.IOException unsupported) {
                queue.display.disable(unsupported.toString());
                if (displayKernel != null) displayKernel.close();
                displayKernel = null;
            }
        }
        if (!queue.previewsPending()) return;
        if (kernel == null) {
            kernel = new GpuTerrainKernel(preparation.join());
            queue.status = "linking";
            return;
        }
        if (!kernel.ready()) return;
        queue.dispatching(System.nanoTime());
        var jobs = queue.take(Math.min(capacity, mode.equals("auto") ? 8 : mode.equals("gpu") ? 12 : 16));
        if (jobs.isEmpty()) return;
        int[] input = new int[4*jobs.size()];
        int i=0;
        for (var job : jobs) {
            input[i++] = job.grid().x();
            input[i++] = job.grid().z();
            input[i++] = job.grid().step();
            input[i++] = GpuTerrainKernel.SIDE;
        }
        kernel.submit(input);
        preferDisplay = true;
        batch = jobs;
        submittedFrame = frame;
        queue.status = "submitted";
    }

    private boolean submitPlants(long frame) throws java.io.IOException {
        var job = queue.plants.take();
        if (job == null) return false;
        if (plantKernel == null || plantSeed != job.seed()) {
            if (plantKernel != null) plantKernel.close();
            plantKernel = null;
            plantSeed = job.seed();
            plantKernel = new GpuTerrainKernel(plantSeed);
        }
        if (!plantKernel.ready()) {
            queue.plants.retry(job);
            return false;
        }
        plantKernel.submit(job.input(),job.range());
        sites=job;
        submittedFrame=frame;
        queue.status="plants";
        return true;
    }

    private boolean submitDisplay(String mode, long frame) throws java.io.IOException {
        if (displayKernel == null) {
            var settings = context.generatorContext().generatorSettings().value().noiseSettings();
            if (settings.getCellWidth()!=4 || settings.getCellHeight()!=8)
                throw new IllegalArgumentException("unsupported Cell layout");
            displayKernel = new GpuTerrainKernel(preparation.join(),true);
            return true;
        }
        if (!displayKernel.ready()) return false;
        int limit = Math.min(mode.equals("max") ? 4 : mode.equals("gpu") ? 2 : 1, Math.max(1,capacity/4));
        var jobs = queue.display.take(limit,queue.epoch());
        if (jobs.isEmpty()) return false;
        int[] input = new int[4*jobs.size()];
        int i=0;
        for (var job : jobs) {
            input[i++] = job.x;
            input[i++] = job.z;
            input[i++] = job.step;
            input[i++] = GpuTerrainKernel.REGION;
        }
        displayKernel.submit(input);
        regions = jobs;
        preferDisplay = false;
        submittedFrame = frame;
        queue.status = "display";
        return true;
    }
}
