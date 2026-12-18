package dev.xantha.vss.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.xantha.vss.testutil.VoxyMixinHarness;
import java.nio.file.Path;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.jar.JarOutputStream;
import java.util.stream.StreamSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.SimpleRemapper;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicVerifier;

class StrictVoxyMeshWorkMixinTest {
    private static final String TARGET = "me.cortex.voxy.client.core.rendering.building.RenderGenerationService";

    @Test
    void beta3TracksInitialScheduleButNotModelReadyOrRetry(@TempDir Path tempDir) throws Exception {
        Path emptyJar = tempDir.resolve("fixture.jar");
        try (var ignored = new JarOutputStream(java.nio.file.Files.newOutputStream(emptyJar))) { }
        var harness = new VoxyMixinHarness(emptyJar.toString(), """
                {"required":true,"minVersion":"0.8","package":"dev.xantha.vss.mixin.voxy",
                 "compatibilityLevel":"JAVA_17","client":["StrictVoxyMeshWorkMixin"],
                 "injectors":{"defaultRequire":1}}
                """);
        String fixture = ScheduleLayout.class.getName().replace('.', '/');
        String target = TARGET.replace('.', '/');
        var writer = new ClassWriter(0);
        try (var input = getClass().getResourceAsStream("/" + fixture + ".class")) {
            new ClassReader(input).accept(new ClassRemapper(writer, new SimpleRemapper(java.util.Map.of(
                    fixture, target, fixture + "$BuildTask", target + "$BuildTask"))), 0);
        }
        harness.replaceClass(TARGET, writer.toByteArray());
        var patched = new ClassNode();
        new ClassReader(harness.apply(TARGET)).accept(patched, 0);

        MethodNode enqueue = patched.methods.stream().filter(method -> method.name.equals("enqueueTask"))
                .findFirst().orElseThrow();
        var calls = StreamSupport.stream(enqueue.instructions.spliterator(), false)
                .filter(MethodInsnNode.class::isInstance).map(MethodInsnNode.class::cast)
                .map(call -> call.name.contains("vss$queuedBeforeSchedule") ? "queued" : call.name).toList();
        assertEquals(java.util.List.of("<init>", "queued", "schedule"), calls);
        for (MethodNode method : patched.methods) {
            if (method != enqueue) {
                assertEquals(0, StreamSupport.stream(method.instructions.spliterator(), false)
                        .filter(insn -> insn instanceof MethodInsnNode call && call.name.contains("vss$queued")).count(),
                        method.name);
            }
            new Analyzer<>(new BasicVerifier()).analyze(patched.name, method);
        }
    }

    // Mirrors the beta.3 call sites without bootstrapping the game or the rendering worker pool.
    private static class ScheduleLayout {
        private record BuildTask(long position) { }

        private final PriorityBlockingQueue<BuildTask> queue = new PriorityBlockingQueue<>();

        public void enqueueTask(long position) {
            schedule(new BuildTask(position));
        }

        private void schedule(BuildTask task) {
            queue.add(task);
        }

        private void processJob() {
            BuildTask task = queue.poll();
            if (task != null) schedule(task);
        }

        private void modelReady(BuildTask task) {
            schedule(task);
        }
    }
}
