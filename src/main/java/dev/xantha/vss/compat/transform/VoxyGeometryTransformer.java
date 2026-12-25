package dev.xantha.vss.compat.transform;

import java.util.ArrayList;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Adapt only the native eight-byte, power-of-two aligned, split metadata uploader. */
public final class VoxyGeometryTransformer {
    private static final String BASE = "me/cortex/voxy/client/core/rendering/";
    private static final String BUILT = BASE + "building/BuiltSection";
    private static final String MEMORY = "me/cortex/voxy/common/util/MemoryBuffer";
    private static final String BRIDGE = "dev/xantha/vss/compat/VoxyQuadCompression";
    private static final String OBJECT = "Ljava/lang/Object;";
    private VoxyGeometryTransformer() { }

    public static boolean instrument(ClassNode node) {
        if (node.name.equals(BASE + "hierachical/AsyncNodeManager"))
            return observe(node, "attach", 0, "IL" + BASE + "section/geometry/IGeometryData;");
        if (node.name.equals(BASE + "section/backend/mdic/MDICSectionRenderer"))
            return observe(node, "renderer", 3, "Lme/cortex/voxy/client/core/AbstractRenderPipeline;"
                    + "Lme/cortex/voxy/client/core/model/ModelStore;L" + BASE + "section/geometry/BasicSectionGeometryData;");
        if (!node.name.equals(BASE + "section/geometry/BasicAsyncGeometryManager")) return false;
        if (node.fields.stream().noneMatch(f -> f.name.equals("GEOMETRY_ELEMENT_SIZE") && Long.valueOf(8).equals(f.value)))
            return false;
        for (var method : node.methods) {
            if (!method.name.equals("createMeta") || !method.desc.equals("(L" + BUILT + ";)L" + node.name + "$SectionMeta;")) continue;
            var code = new ArrayList<AbstractInsnNode>();
            boolean meta = false, upload = false, allocator = false;
            for (var ins : method.instructions) {
                if (ins.getOpcode() >= 0) code.add(ins);
                if (ins instanceof MethodInsnNode call) {
                    if (call.owner.equals(BRIDGE)) return false;
                    meta |= call.owner.equals(node.name + "$SectionMeta") && call.desc.equals("(JIII[IB)V");
                    upload |= call.name.equals("put") && call.desc.equals("(ILjava/lang/Object;)Ljava/lang/Object;");
                    allocator |= call.name.equals("alloc") && call.desc.equals("(I)J");
                }
            }
            if (!meta || !upload || !allocator) return false;
            for (int i = 6; i + 5 < code.size(); i++) {
                if (!(code.get(i - 6) instanceof FieldInsnNode buffer && buffer.name.equals("geometryBuffer")
                        && buffer.owner.equals(BUILT) && buffer.desc.equals("L" + MEMORY + ";")
                        && code.get(i - 5) instanceof FieldInsnNode bytes && bytes.owner.equals(MEMORY) && bytes.name.equals("size")
                        && code.get(i - 4) instanceof LdcInsnNode scale && Long.valueOf(8).equals(scale.cst)
                        && code.get(i - 3).getOpcode() == LDIV && code.get(i - 2).getOpcode() == L2I
                        && code.get(i - 1) instanceof VarInsnNode size && size.getOpcode() == ISTORE
                        && code.get(i) instanceof VarInsnNode read && read.getOpcode() == ILOAD && read.var == size.var
                        && code.get(i + 1) instanceof IntInsnNode add && (add.operand == 127 || add.operand == 1023)
                        && code.get(i + 2).getOpcode() == IADD
                        && code.get(i + 3) instanceof IntInsnNode mask && mask.operand == ~add.operand
                        && code.get(i + 4).getOpcode() == IAND)) continue;
                // Keep the native allocator and upload queue in physical units. Only the logical
                // count is biased by one, along with every offset, to tag the GPU draw pointer.
                InsnList out = new InsnList();
                out.add(new VarInsnNode(ALOAD, 0));
                out.add(new VarInsnNode(ALOAD, 1));
                out.add(new VarInsnNode(ILOAD, size.var));
                out.add(new LdcInsnNode(add.operand + 1));
                out.add(new MethodInsnNode(INVOKESTATIC, BRIDGE, "prepare", "(" + OBJECT + OBJECT + "II)" + OBJECT, false));
                out.add(new TypeInsnNode(CHECKCAST, BUILT));
                out.add(new InsnNode(DUP));
                out.add(new VarInsnNode(ALOAD, 1));
                out.add(new VarInsnNode(ILOAD, size.var));
                out.add(new MethodInsnNode(INVOKESTATIC, BRIDGE, "logicalSize", "(" + OBJECT + OBJECT + "I)I", false));
                out.add(new VarInsnNode(ISTORE, size.var));
                out.add(new InsnNode(DUP));
                out.add(new VarInsnNode(ASTORE, 1));
                out.add(new FieldInsnNode(GETFIELD, BUILT, buffer.name, buffer.desc));
                out.add(new FieldInsnNode(GETFIELD, MEMORY, bytes.name, "J"));
                out.add(new LdcInsnNode(8L));
                out.add(new InsnNode(LDIV));
                out.add(new InsnNode(L2I));
                method.instructions.insertBefore(read, out);
                method.instructions.remove(read);
                method.maxStack = Math.max(4, method.maxStack);
                return true;
            }
        }
        return false;
    }

    private static boolean observe(ClassNode node, String hook, int slot, String parameters) {
        for (var m : node.methods) {
            if (!m.name.equals("<init>") || !m.desc.startsWith("(" + parameters)) continue;
            for (var ins : m.instructions) if (ins.getOpcode() == RETURN) {
                InsnList out = new InsnList();
                out.add(new VarInsnNode(ALOAD, slot));
                out.add(new MethodInsnNode(INVOKESTATIC, BRIDGE, hook, "(" + OBJECT + ")V", false));
                m.instructions.insertBefore(ins, out);
            }
            return true;
        }
        return false;
    }
}
