package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.compat.RoxyRenderPatchBridge;
import dev.xantha.vss.compat.StrictLodVisibility;
import dev.xantha.vss.compat.StrictVoxyPipeline;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.function.Consumer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Group;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "me.cortex.voxy.client.core.rendering.building.RenderGenerationService", remap = false)
public abstract class StrictVoxyMeshWorkMixin implements StrictVoxyPipeline.Source {
    @Unique private final StrictVoxyPipeline vss$pipeline = new StrictVoxyPipeline();
    @Unique private final ThreadLocal<StrictVoxyPipeline.Work> vss$current = new ThreadLocal<>();
    public StrictVoxyPipeline vss$pipeline() { return vss$pipeline; }

    // Track only new tasks, before a worker can take them. A deduplicated enqueue is not another task.
    @Group(name = "vss$initialMeshEnqueue", min = 1, max = 1)
    @Redirect(method = "enqueueTask(J)V", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/PriorityBlockingQueue;add(Ljava/lang/Object;)Z"), require = 0)
    private boolean vss$queued(PriorityBlockingQueue<Object> queue, Object task) {
        vss$pipeline.queued(StrictLodVisibility.meshPosition(task));
        boolean added = queue.add(task);
        if (added) VoxyPredictionBridge.meshTaskQueued();
        return added;
    }

    // Neo-Voxy beta.3 also calls schedule for retries. Track only the call from enqueueTask.
    @Group(name = "vss$initialMeshEnqueue", min = 1, max = 1)
    @Inject(method = "enqueueTask(J)V", at = @At(value = "INVOKE",
            target = "Lme/cortex/voxy/client/core/rendering/building/RenderGenerationService;schedule(Lme/cortex/voxy/client/core/rendering/building/RenderGenerationService$BuildTask;)V"),
            require = 0)
    private void vss$queuedBeforeSchedule(long position, CallbackInfo ci) {
        vss$pipeline.queued(position);
        VoxyPredictionBridge.meshTaskQueued();
    }

    @Redirect(method = "processJob", at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/PriorityBlockingQueue;poll()Ljava/lang/Object;"), require = 1)
    private Object vss$started(PriorityBlockingQueue<?> queue) {
        Object task = queue.poll();
        if (task != null) vss$current.set(vss$pipeline.started(StrictLodVisibility.meshPosition(task)));
        return task;
    }

    // Voxy as loaded through Roxy on NeoForge has its result publication rewritten to
    // RoxyVoxyRenderPatch.acceptIfCurrent(Consumer, Object), so the plain Consumer.accept
    // redirect below finds no targets there. Both redirects are therefore optional; exactly
    // one of them matches depending on the loader environment.
    @Redirect(method = "processJob", at = @At(value = "INVOKE",
            target = "Ljava/util/function/Consumer;accept(Ljava/lang/Object;)V"), require = 0, remap = false)
    private void vss$result(Consumer<Object> consumer, Object mesh) {
        ((StrictVoxyPipeline.Mesh) mesh).vss$work(vss$current.get());
        consumer.accept(mesh);
    }

    @Redirect(method = "processJob", at = @At(value = "INVOKE",
            target = "Lnet/rasanovum/roxy/patch/RoxyVoxyRenderPatch;acceptIfCurrent(Ljava/util/function/Consumer;Ljava/lang/Object;)V"),
            require = 0, remap = false)
    private void vss$resultRoxy(Consumer<Object> consumer, Object mesh) {
        ((StrictVoxyPipeline.Mesh) mesh).vss$work(vss$current.get());
        RoxyRenderPatchBridge.acceptIfCurrent(consumer, mesh);
    }

    @Inject(method = "processJob", at = @At("RETURN"), require = 1)
    private void vss$finishedAttempt(CallbackInfo ci) { vss$current.remove(); }
}
