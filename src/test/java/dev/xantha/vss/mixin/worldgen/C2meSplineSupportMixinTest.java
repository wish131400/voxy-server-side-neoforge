package dev.xantha.vss.mixin.worldgen;

import dev.xantha.vss.client.prediction.PredictionCoreAffinity;
import dev.xantha.vss.compat.ClientSplineLookup;
import dev.xantha.vss.compat.transform.C2meSplineTransformer;
import java.io.IOException;
import java.util.concurrent.FutureTask;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;
import java.util.Arrays;
import java.util.Random;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class C2meSplineSupportMixinTest {
    // Original C2ME DFC count-based search, including the comparison direction.
    public static int reference(float[] knots, float value) {
        int first = 0, count = knots.length;
        while (count > 0) {
            int step = count / 2, pivot = first + step;
            if (value < knots[pivot]) count = step;
            else {
                first = pivot + 1;
                count -= step + 1;
            }
        }
        return first - 1;
    }

    private static void check(float[] knots, float value) {
        assertEquals(reference(knots, value), ClientSplineLookup.findRange(knots, value),
                () -> "value=" + value + " knots=" + Arrays.toString(knots));
    }

    @Test void shortSplinesPreserveMiddleFirstProbe() {
        float[] values = {Float.NEGATIVE_INFINITY, -1f, -0f, 0f, 1f, Float.POSITIVE_INFINITY, Float.NaN};
        for (float a : values) for (float b : values) for (float value : values) {
            check(new float[]{a, b}, value);
            for (float c : values) check(new float[]{a, b, c}, value);
        }
    }

    @Test void endpointsDuplicatesAndSpecialValues() {
        float[] knots = {Float.NEGATIVE_INFINITY, -2f, -0f, 0f, 0f, 1f, 1f, Float.POSITIVE_INFINITY, Float.NaN};
        for (int length = 0; length <= knots.length; length++) {
            float[] prefix = Arrays.copyOf(knots, length);
            for (float value : knots) {
                check(prefix, Math.nextDown(value));
                check(prefix, value);
                check(prefix, Math.nextUp(value));
            }
        }
        assertThrows(NullPointerException.class, () -> ClientSplineLookup.findRange(null, 1f));
    }

    @Test void allInsertionPointsAndArbitraryFloatBits() {
        Random random = new Random(0xC2DE);
        for (int n = 0; n <= 256; n++) {
            float[] knots = new float[n];
            for (int i = 0; i < n; i++) knots[i] = 2 * i;
            for (int i = -1; i <= 2 * n; i++) check(knots, i);
            for (int i = 0; i < n; i++) knots[i] = Float.intBitsToFloat(random.nextInt());
            for (int i = 0; i < 64; i++) check(knots, Float.intBitsToFloat(random.nextInt()));
        }
    }

    private static ClassNode fixture() throws IOException {
        var node = new ClassNode();
        try (var in = C2meSplineSupportMixinTest.class.getResourceAsStream("C2meSplineSupportMixinTest.class")) {
            new ClassReader(in).accept(node, 0);
        }
        node.name = "com/ishland/c2me/opts/dfc/common/gen/jvm/SplineSupport";
        node.access = ACC_PUBLIC;
        node.methods.removeIf(m -> !m.name.equals("reference"));
        node.methods.getFirst().name = "findRangeForLocation";
        return node;
    }

    @Test void verifiesLookupBeforeAndDuringTransformation() throws IOException {
        assertFalse(C2meSplineTransformer.supports(null));
        var node = fixture();
        assertTrue(C2meSplineTransformer.supports(node));
        var code = node.methods.getFirst().instructions;
        int size = code.size();
        for (var insn : code) {
            if (insn.getOpcode() == FCMPG) code.set(insn, new InsnNode(FCMPL));
        }
        assertFalse(C2meSplineTransformer.supports(node));
        C2meSplineTransformer.instrument(node);
        assertEquals(size, code.size());
        node = fixture();
        for (var insn : node.methods.getFirst().instructions) {
            if (insn instanceof JumpInsnNode jump) jump.label = new LabelNode();
        }
        assertFalse(C2meSplineTransformer.supports(node));
        node = fixture();
        node.name = "other/SplineSupport";
        assertFalse(C2meSplineTransformer.supports(node));
        node = fixture();
        node.methods.getFirst().access |= ACC_SYNCHRONIZED;
        assertFalse(C2meSplineTransformer.supports(node));
        node = fixture();
        code = node.methods.getFirst().instructions;
        var original = code.getFirst();
        C2meSplineTransformer.instrument(node);
        assertFalse(C2meSplineTransformer.supports(node)); // no double patch
        assertEquals("onPredictionWorker", ((MethodInsnNode) code.getFirst()).name);
        var fallback = (JumpInsnNode) code.getFirst().getNext();
        assertEquals(IFEQ, fallback.getOpcode());
        assertSame(original, fallback.label.getNext().getNext()); // frame then untouched original body
    }

    @Test void onlyVssWorkersTakeFastPath() throws Exception {
        var server = new FutureTask<>(ClientSplineLookup::onPredictionWorker);
        new Thread(server, "vss-prediction-overworld").start();
        assertFalse(server.get());
        var worker = new FutureTask<>(ClientSplineLookup::onPredictionWorker);
        PredictionCoreAffinity.newWorker(worker, "test").start();
        assertTrue(worker.get());
    }
}
