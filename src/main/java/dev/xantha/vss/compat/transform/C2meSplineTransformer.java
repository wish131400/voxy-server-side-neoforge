package dev.xantha.vss.compat.transform;

import java.util.ArrayList;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Fail closed on any change to the count-based search, including NaN handling and branch targets. */
public final class C2meSplineTransformer {
    private static final String OWNER = "com/ishland/c2me/opts/dfc/common/gen/jvm/SplineSupport";
    private static final String LOOKUP = "dev/xantha/vss/compat/ClientSplineLookup";
    private static final String DESC = "([FF)I";
    // Operands follow local loads/stores and jumps. Jump targets index executable instructions only.
    private static final int[] SEARCH = {
        ICONST_0, ISTORE,2, ALOAD,0, ARRAYLENGTH, ISTORE,3,
        ILOAD,3, IFLE,35, ILOAD,3, ICONST_2, IDIV, ISTORE,4,
        ILOAD,2, ILOAD,4, IADD, ISTORE,5,
        FLOAD,1, ALOAD,0, ILOAD,5, FALOAD, FCMPG, IFGE,24,
        ILOAD,4, ISTORE,3, GOTO,34,
        ILOAD,5, ICONST_1, IADD, ISTORE,2,
        ILOAD,3, ILOAD,4, ICONST_1, IADD, ISUB, ISTORE,3, GOTO,5,
        ILOAD,2, ICONST_1, ISUB, IRETURN
    };

    private C2meSplineTransformer() {}

    public static boolean supports(ClassNode node) { return lookup(node) != null; }

    private static MethodNode lookup(ClassNode node) {
        if (node == null || !OWNER.equals(node.name) || (node.access & (ACC_PUBLIC | ACC_INTERFACE)) != ACC_PUBLIC)
            return null;
        for (MethodNode method : node.methods) {
            if (!"findRangeForLocation".equals(method.name) || !DESC.equals(method.desc)) continue;
            if (method.access != (ACC_PUBLIC | ACC_STATIC) || !method.tryCatchBlocks.isEmpty()) return null;
            var code = new ArrayList<AbstractInsnNode>();
            for (var insn : method.instructions) if (insn.getOpcode() >= 0) code.add(insn);
            int i = 0;
            for (var insn : code) {
                if (i >= SEARCH.length || insn.getOpcode() != SEARCH[i++]) return null;
                if (insn instanceof VarInsnNode local) {
                    if (local.var != SEARCH[i++]) return null;
                } else if (insn instanceof JumpInsnNode jump) {
                    AbstractInsnNode dest = jump.label;
                    while (dest != null && dest.getOpcode() < 0) dest = dest.getNext();
                    if (code.indexOf(dest) != SEARCH[i++]) return null;
                } else if (!(insn instanceof InsnNode)) return null;
            }
            return i == SEARCH.length ? method : null;
        }
        return null;
    }

    public static void instrument(ClassNode node) {
        MethodNode method = lookup(node); // Recheck the live class after earlier transformers.
        if (method == null) return;
        // Keep the original body intact for integrated server and all non-VSS callers.
        var prefix = new InsnList();
        var original = new LabelNode();
        prefix.add(new MethodInsnNode(INVOKESTATIC, LOOKUP, "onPredictionWorker", "()Z", false));
        prefix.add(new JumpInsnNode(IFEQ, original));
        prefix.add(new VarInsnNode(ALOAD, 0));
        prefix.add(new VarInsnNode(FLOAD, 1));
        prefix.add(new MethodInsnNode(INVOKESTATIC, LOOKUP, "findRange", DESC, false));
        prefix.add(new InsnNode(IRETURN));
        prefix.add(original);
        // Preserve the frame format supplied by the class reader.
        for (var insn : method.instructions) {
            if (insn instanceof FrameNode frame) {
                prefix.add(frame.type == F_NEW
                        ? new FrameNode(F_NEW, 2, new Object[]{"[F", FLOAT}, 0, null)
                        : new FrameNode(F_SAME, 0, null, 0, null));
                break;
            }
        }
        method.instructions.insert(prefix);
    }
}
