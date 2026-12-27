package dev.xantha.vss.mixin.voxy;

import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.compat.transform.VoxyStorageTransformer;
import java.util.List;
import java.util.Set;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.*;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** Adapts verified direct-task and pending-map queues without changing native scheduling/refcounts. */
public final class StrictVoxyIngestPlugin implements IMixinConfigPlugin {
    private static final String TARGET = "me.cortex.voxy.common.world.service.VoxelIngestService";
    private static final String TRACKER = "dev/xantha/vss/compat/VoxyIngestTracker";
    private static final String DEQUE = "java/util/concurrent/ConcurrentLinkedDeque";
    private static final String ORDERED = "it/unimi/dsi/fastutil/objects/Object2ObjectLinkedOpenHashMap";
    private static final String MAP = "java/util/concurrent/ConcurrentHashMap";
    private static final String OBJECT = "Ljava/lang/Object;";
    private static final String REMOVE = "(" + OBJECT + ")" + OBJECT;
    private static final String PUT = "(" + OBJECT + OBJECT + ")" + OBJECT;
    private static final String UPDATER = "me/cortex/voxy/common/world/WorldUpdater";
    private static final String UPDATE = "(Lme/cortex/voxy/common/world/WorldEngine;Lme/cortex/voxy/common/voxelization/VoxelizedSection;)V";

    public static boolean instrument(ClassNode node) {
        if (method(node, "vss$ingestTrackingReady", "()Z") != null) return true;
        MethodNode worker = method(node, "processJob", "()V");
        if (worker == null || (worker.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0) return false;
        String task = node.name + "$IngestSection";
        if (hasField(node, "ingestQueue", "L" + ORDERED + ";"))
            return instrumentOrdered(node, worker, task);
        List<MethodInsnNode> pops = calls(worker, DEQUE, "pop", "()" + OBJECT);
        pops.addAll(calls(worker, DEQUE, "poll", "()" + OBJECT));
        if (pops.size() != 1) return false;
        AbstractInsnNode cast = nextCode(pops.get(0));
        if (!(cast instanceof TypeInsnNode type) || type.getOpcode() != Opcodes.CHECKCAST) return false;
        FieldInsnNode section = null;
        for (var insn : worker.instructions) {
            if (insn instanceof FieldInsnNode field && field.getOpcode() == Opcodes.GETFIELD
                    && field.owner.equals(task) && field.name.equals("section")) section = field;
        }
        boolean pending = type.desc.equals(node.name + "$IngestNode");
        MethodNode enqueue;
        if (pending) {
            enqueue = method(node, "enqueueJob", "(Lme/cortex/voxy/common/world/WorldEngine;L" + task + ";)Z");
            if (section == null || enqueue == null || !hasField(node, "pending", "L" + MAP + ";")
                    || calls(worker, MAP, "remove", REMOVE).size() != 1
                    || calls(enqueue, MAP, "put", PUT).size() != 1
                    || calls(enqueue, MAP, "remove", REMOVE).size() != 2
                    || calls(enqueue, DEQUE, "add", "(" + OBJECT + ")Z").size() != 1) return false;
        } else {
            if (!type.desc.equals(task) || !calls(worker, MAP, "remove", REMOVE).isEmpty()) return false;
            String submitDescriptor = "(L" + task + ";)Z";
            // Some ports forward one raw overload to another. Select the actual
            // publication, not the number of entry methods. Direct publication
            // and one verified submit(task) delegation share the worker proof.
            List<MethodNode> raw = node.methods.stream().filter(m -> m.name.equals("rawIngest0")
                    && calls(m, DEQUE, "add", "(" + OBJECT + ")Z").size()
                        + calls(m, node.name, "submit", submitDescriptor).size()
                        + calls(m, node.name, "queueIngest", submitDescriptor).size()
                        + calls(m, node.name, "enqueueSnapshot", submitDescriptor).size() == 1).toList();
            if (raw.size() != 1) return false;
            enqueue = raw.get(0);
            if (calls(enqueue, DEQUE, "add", "(" + OBJECT + ")Z").isEmpty()) {
                // The water-fix fork serializes shutdown against a shared submit(task).
                // Bind at that publication while the caller's raw scope is still active;
                // ordinary native submissions have no raw scope and remain untracked.
                String descriptor = "(L" + task + ";)Z";
                var delegates = calls(enqueue, node.name, "submit", descriptor);
                delegates.addAll(calls(enqueue, node.name, "enqueueSnapshot", descriptor));
                delegates.addAll(calls(enqueue, node.name, "queueIngest", descriptor));
                if (delegates.size() != 1) return false;
                enqueue = method(node, delegates.get(0).name, descriptor);
                if (enqueue == null || (enqueue.access & Opcodes.ACC_STATIC) != 0) return false;
            }
            if (calls(enqueue, DEQUE, "add", "(" + OBJECT + ")Z").size() != 1) return false;
        }

        // The Jiang port keeps native error handling in processJob but performs
        // conversion and both air/non-air writes in one private processTask(task).
        var writers = new java.util.ArrayList<MethodNode>();
        if (!calls(worker, UPDATER, "insertUpdate", UPDATE).isEmpty()) writers.add(worker);
        String processDescriptor = "(L" + task + ";)V";
        var delegates = calls(worker, node.name, "processTask", processDescriptor);
        if (!delegates.isEmpty()) {
            MethodNode delegate = method(node, "processTask", processDescriptor);
            if (delegates.size() != 1 || delegate == null
                    || (delegate.access & (Opcodes.ACC_STATIC | Opcodes.ACC_ABSTRACT)) != 0
                    || (delegate.access & Opcodes.ACC_PRIVATE) == 0
                    || !calls(delegate, node.name, "processTask", processDescriptor).isEmpty()
                    || calls(delegate, UPDATER, "insertUpdate", UPDATE).isEmpty()) return false;
            writers.add(delegate);
        }
        // All shape checks precede mutation. Unknown ports receive no readiness marker.
        MethodInsnNode publish = pending ? calls(enqueue, MAP, "put", PUT).get(0)
                : calls(enqueue, DEQUE, "add", "(" + OBJECT + ")Z").get(0);
        var bind = new InsnList();
        // (..., receiver, [key,] task) -> (..., receiver, [key,] task, task, section).
        // submitted consumes only the last two values, leaving the native call's stack intact.
        bind.add(new InsnNode(Opcodes.DUP));
        if (pending) {
            bind.add(new InsnNode(Opcodes.DUP));
            bind.add(new FieldInsnNode(Opcodes.GETFIELD, task, section.name, section.desc));
            bind.add(call("submitted", "(" + OBJECT + OBJECT + ")V"));
        } else {
            // The single publication belongs to the active VSS raw scope,
            // including ports that snapshot the section or delegate processing.
            bind.add(call("submittedSnapshot", "(" + OBJECT + ")V"));
        }
        enqueue.instructions.insertBefore(publish, bind);
        // At its node limit this queue returns TRUE without publishing anything.
        if (pending) enqueue.instructions.insert(call("offered", "()V"));
        if (!pending) for (MethodNode local : node.methods) if (local.name.equals("enqueueIngest")) {
            for (MethodInsnNode publication : calls(local, DEQUE, "add", "(" + OBJECT + ")Z")) {
                var registration = new InsnList();
                registration.add(new InsnNode(Opcodes.DUP));
                registration.add(call("published", "(" + OBJECT + ")V"));
                local.instructions.insertBefore(publication,registration);
            }
            local.maxStack++;
        }
        // Preserve the actual native call and its exception behavior. Only a successful
        // write certifies real air; normal returns, cap drops and failed jobs do not.
        for (MethodNode writer : writers) {
            trackWrites(writer);
            if (writer != worker) writer.maxStack += 2;
        }
        if (pending) {
            after(enqueue, publish, "replaced");
            for (var remove : calls(enqueue, MAP, "remove", REMOVE)) after(enqueue, remove, "discarded");
            after(worker, calls(worker, MAP, "remove", REMOVE).get(0), "workerTask");
            reportJobsDroppedOnShutdown(node, task);
        } else after(worker, pops.get(0), "workerTask");
        enqueue.maxStack += 2;
        worker.maxStack += 2;
        if (enqueue.name.equals("queueIngest")) {
            MethodNode shutdown = method(node, "shutdown", "()V");
            if (shutdown != null) for (var poll : calls(shutdown, DEQUE, "poll", "()" + OBJECT)) {
                after(shutdown, poll, "discarded");
                shutdown.maxStack++;
            }
        }
        return finish(node, worker);
    }

    private static void trackWrites(MethodNode writer) {
        for (MethodInsnNode update : calls(writer, UPDATER, "insertUpdate", UPDATE)) {
            writer.instructions.insertBefore(update,new InsnNode(Opcodes.DUP2));
            writer.instructions.insert(update,call("committed","(" + OBJECT + OBJECT + ")V"));
        }
    }

    // Both publication and removal run under the service lock. A failed replace is a
    // lookup only: bind after a successful replacement or insertion, never before it.
    private static boolean instrumentOrdered(ClassNode node, MethodNode worker, String task) {
        String descriptor = "(L" + task + ";)Z";
        MethodNode enqueue = method(node, "queueIngest", descriptor);
        MethodNode shutdown = method(node, "shutdown", "()V");
        if (enqueue == null || shutdown == null
                || (enqueue.access & (Opcodes.ACC_STATIC | Opcodes.ACC_SYNCHRONIZED)) != Opcodes.ACC_SYNCHRONIZED
                || node.methods.stream().filter(m -> m.name.equals("rawIngest0"))
                        .mapToInt(m -> calls(m, node.name, enqueue.name, descriptor).size()).sum() != 1
                || calls(worker, UPDATER, "insertUpdate", UPDATE).isEmpty()) return false;
        var replacements = calls(enqueue, ORDERED, "replace", PUT);
        var inserts = calls(enqueue, ORDERED, "put", PUT);
        var pops = calls(worker, ORDERED, "removeFirst", "()" + OBJECT);
        var drops = calls(shutdown, ORDERED, "removeFirst", "()" + OBJECT);
        if (replacements.size() != 1 || inserts.size() != 1 || pops.size() != 1 || drops.size() != 1) return false;
        boolean locked = (worker.access & Opcodes.ACC_SYNCHRONIZED) != 0;
        for (var i : worker.instructions) {
            if (i == pops.get(0)) break;
            if (i.getOpcode() == Opcodes.MONITORENTER) locked = true;
            if (i.getOpcode() == Opcodes.MONITOREXIT) locked = false;
        }
        if (!locked) return false;
        for (var read : List.of(pops.get(0), drops.get(0))) {
            if (!(nextCode(read) instanceof TypeInsnNode cast) || cast.getOpcode() != Opcodes.CHECKCAST
                    || !cast.desc.equals(task)) return false;
        }
        for (var write : List.of(replacements.get(0), inserts.get(0))) {
            var prior = write.getPrevious();
            while (prior != null && prior.getOpcode() < 0) prior = prior.getPrevious();
            if (!(prior instanceof VarInsnNode arg) || arg.getOpcode() != Opcodes.ALOAD || arg.var != 1) return false;
        }
        var replace = new InsnList();
        replace.add(new InsnNode(Opcodes.DUP));
        replace.add(new VarInsnNode(Opcodes.ALOAD, 1));
        replace.add(call("replacedSnapshot", "(" + OBJECT + OBJECT + ")V"));
        enqueue.instructions.insert(replacements.get(0), replace);
        var insert = new InsnList();
        insert.add(new VarInsnNode(Opcodes.ALOAD, 1));
        insert.add(call("submittedSnapshot", "(" + OBJECT + ")V"));
        enqueue.instructions.insert(inserts.get(0), insert);
        after(worker, pops.get(0), "workerTask");
        after(shutdown, drops.get(0), "discarded");
        trackWrites(worker);
        worker.maxStack += 2;
        shutdown.maxStack++;
        enqueue.maxStack += 2;
        return finish(node, worker);
    }

    private static boolean finish(ClassNode node, MethodNode worker) {
        wrapWorker(node, worker);

        MethodNode marker = new MethodNode(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_SYNTHETIC,
                "vss$ingestTrackingReady", "()Z", null, null);
        marker.instructions.add(new InsnNode(Opcodes.ICONST_1));
        marker.instructions.add(new InsnNode(Opcodes.IRETURN));
        marker.maxStack = 1;
        node.methods.add(marker);
        return true;
    }

    /** Voxy stops its workers and then walks the pending map to release the worlds, so every job it reads there is undone. */
    private static void reportJobsDroppedOnShutdown(ClassNode node, String task) {
        MethodNode shutdown = method(node, "shutdown", "()V");
        List<MethodInsnNode> reads = shutdown == null ? List.of() : calls(shutdown, "java/util/Map$Entry", "getValue", "()" + OBJECT);
        if (reads.size() != 1 || !(nextCode(reads.get(0)) instanceof TypeInsnNode type)
                || type.getOpcode() != Opcodes.CHECKCAST || !type.desc.equals(task)) {
            VSSLogger.warn("Unsupported Voxy ingest shutdown layout; columns it drops are not requested again in this session");
            return;
        }
        after(shutdown, reads.get(0), "discarded");
        shutdown.maxStack++;
    }

    private static void wrapWorker(ClassNode node, MethodNode body) {
        // Keep the original body, its handlers and its normal Mixin RETURN callback intact.
        // A wrapper catches only failures that have escaped all native handlers/finally.
        MethodNode wrapper = new MethodNode(body.access, body.name, body.desc, null, null);
        body.name = "vss$processTrackedIngestBody";
        body.access = (body.access | Opcodes.ACC_PRIVATE | Opcodes.ACC_SYNTHETIC)
                & ~(Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED | Opcodes.ACC_SYNCHRONIZED);
        var start = new LabelNode();
        var end = new LabelNode();
        var failed = new LabelNode();
        var code = wrapper.instructions;
        code.add(call("enterWorker", "()" + OBJECT));
        code.add(new VarInsnNode(Opcodes.ASTORE, 1));
        code.add(start);
        code.add(new VarInsnNode(Opcodes.ALOAD, 0));
        code.add(new MethodInsnNode(Opcodes.INVOKESPECIAL, node.name, body.name, body.desc, false));
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(call("finishWorker", "(" + OBJECT + ")V"));
        code.add(end);
        code.add(new InsnNode(Opcodes.RETURN));
        code.add(failed);
        code.add(new FrameNode(Opcodes.F_FULL, 2, new Object[]{node.name, "java/lang/Object"},
                1, new Object[]{"java/lang/Throwable"}));
        code.add(new VarInsnNode(Opcodes.ASTORE, 2));
        code.add(new VarInsnNode(Opcodes.ALOAD, 1));
        code.add(new VarInsnNode(Opcodes.ALOAD, 2));
        code.add(call("workerFailed", "(" + OBJECT + "Ljava/lang/Throwable;)V"));
        code.add(new VarInsnNode(Opcodes.ALOAD, 2));
        code.add(new InsnNode(Opcodes.ATHROW));
        wrapper.tryCatchBlocks.add(new TryCatchBlockNode(start, end, failed, "java/lang/Throwable"));
        wrapper.maxStack = 2;
        wrapper.maxLocals = 3;
        node.methods.add(wrapper);
    }

    private static void after(MethodNode method, MethodInsnNode nativeCall, String helper) {
        var code = new InsnList();
        code.add(new InsnNode(Opcodes.DUP));
        code.add(call(helper, "(" + OBJECT + ")V"));
        method.instructions.insert(nativeCall, code);
    }

    private static MethodInsnNode call(String name, String desc) {
        return new MethodInsnNode(Opcodes.INVOKESTATIC, TRACKER, name, desc, false);
    }

    private static AbstractInsnNode nextCode(AbstractInsnNode node) {
        do { node = node.getNext(); } while (node != null && node.getOpcode() < 0);
        return node;
    }

    private static boolean hasField(ClassNode node, String name, String desc) {
        return node.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(desc));
    }

    private static MethodNode method(ClassNode node, String name, String desc) {
        return node.methods.stream().filter(m -> m.name.equals(name) && m.desc.equals(desc)).findFirst().orElse(null);
    }

    private static List<MethodInsnNode> calls(MethodNode method, String owner, String name, String desc) {
        var result = new java.util.ArrayList<MethodInsnNode>();
        for (var insn : method.instructions) if (insn instanceof MethodInsnNode call
                && call.owner.equals(owner) && call.name.equals(name) && call.desc.equals(desc)) result.add(call);
        return result;
    }

    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {
        if (isStorageMixin(mixin)) {
            if(!VoxyStorageTransformer.instrument(node))VSSLogger.warn("Unsupported Voxy storage layout; real coverage persists only for this session");
            return;
        }
        if (TARGET.equals(target) && mixin.endsWith(".StrictVoxyIngestMixin") && !instrument(node))
            VSSLogger.warn("Unsupported Voxy ingest queue layout; task completion tracking disabled, using mesh/GPU readiness");
    }

    private Boolean rendererPresent;
    @Override public boolean shouldApplyMixin(String target, String mixin) {
        // Ingest is independent of the renderer. Incomplete server/data-only ports must
        // not receive half of the mutually dependent mesh/batch/upload tracking group.
        if (mixin.endsWith(".StrictVoxyIngestMixin") || isStorageMixin(mixin)) return true;
        if (rendererPresent == null) {
            try {
                var provider = org.spongepowered.asm.service.MixinService.getService().getBytecodeProvider();
                for (String name : List.of("building.RenderGenerationService", "building.BuiltSection",
                        "hierachical.AsyncNodeManager", "hierachical.AsyncNodeManager$SyncResults"))
                    provider.getClassNode("me.cortex.voxy.client.core.rendering." + name);
                provider.getClassNode("me.cortex.voxy.client.core.VoxyRenderSystem");
                rendererPresent = true;
            } catch (Exception absent) { rendererPresent = false; }
        }
        return rendererPresent;
    }
    private static boolean isStorageMixin(String mixin) {
        return mixin.substring(mixin.lastIndexOf('.') + 1).startsWith("PredictionVoxyStorage");
    }
    @Override public void onLoad(String mixinPackage) { }
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) { }
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) { }
}
