package dev.xantha.vss.compat.transform;

import java.util.ArrayList;
import org.objectweb.asm.tree.*;
import static org.objectweb.asm.Opcodes.*;

/** Hook only paired native ownership transitions. No change to region files or active section reads. */
public final class VoxyResidencyTransformer {
    private VoxyResidencyTransformer() {}
    private static final String WORLD = "me/cortex/voxy/common/world/";
    private static final String SECTION = WORLD + "WorldSection";
    private static final String NODES = "me/cortex/voxy/client/core/rendering/hierachical/AsyncNodeManager";
    private static final String RESULTS = NODES + "$SyncResults";
    private static final String CACHE = "dev/xantha/vss/compat/VoxyNativeCache";
    private static final String GPU = "dev/xantha/vss/compat/VoxyBufferResidency";
    private static final String OBJ = "Ljava/lang/Object;";
    private static final String MAP = "it/unimi/dsi/fastutil/longs/Long2ObjectLinkedOpenHashMap";

    public static boolean supportsSection(ClassNode node) {
        return node.name.equals(SECTION) && method(node, "primeForReuse", "()V") != null
                && method(node, "_releaseArray", "()V") != null && method(node, "trySetFreed", "()Z") != null
                && field(node, "data", "[J") && field(node, "atomicState", "I")
                && field(node, "isDirty", "Z") && field(node, "inSaveQueue", "Z")
                && field(node, "ARRAY_REUSE_CACHE", "Ljava/util/concurrent/ConcurrentLinkedDeque;")
                && field(node, "ARRAY_REUSE_CACHE_COUNT", "Ljava/util/concurrent/atomic/AtomicInteger;");
    }

    public static boolean instrument(ClassNode node) {
        for (var m : node.methods) for (var i : m.instructions)
            if (i instanceof MethodInsnNode c && (c.owner.equals(CACHE) || c.owner.equals(GPU))) return false;
        if (node.name.equals(WORLD + "ActiveSectionTracker")) return cold(node);
        if (node.name.equals(NODES)) return geometry(node);
        if (node.name.equals("me/cortex/voxy/client/core/RenderResourceReuse")) return leases(node);
        if (!node.name.equals(NODES + "$ComputeMemoryCopy")) return false;
        var reset = method(node, "reset", "()V");
        if (reset == null || !field(node, "scratchDataBuffer","Lme/cortex/voxy/common/util/MemoryBuffer;")
                || !calls(reset, "me/cortex/voxy/common/util/AllocationArena", "reset", "()V")) return false;
        reset.instructions.insert(hook(GPU, "reset", 0));
        return true;
    }

    // Pooled geometry is exclusive only between the cache removal and its matching return.
    private static boolean leases(ClassNode node) {
        String gl = "Lme/cortex/voxy/client/core/gl/GlBuffer;";
        var borrow = method(node, "getOrCreateGeometryBuffer", "()" + gl);
        var giveBack = method(node, "giveBackGeometryBuffer", "(" + gl + ")V");
        if (borrow == null || giveBack == null || (borrow.access & giveBack.access & ACC_STATIC) == 0
                || !field(node,"GEOMETRY_BUFFER_CACHE","Ljava/util/ArrayList;")
                || !(calls(borrow,"java/util/ArrayList","removeFirst","()"+OBJ)
                    || calls(borrow,"java/util/ArrayList","remove","(I)"+OBJ))
                || !calls(giveBack,"java/util/ArrayList","add","("+OBJ+")Z")) return false;
        for (var ins : borrow.instructions) if (ins.getOpcode() == ARETURN) {
            var out = new InsnList();
            out.add(new InsnNode(DUP));
            out.add(new MethodInsnNode(INVOKESTATIC,GPU,"borrowed","("+OBJ+")V",false));
            borrow.instructions.insertBefore(ins,out);
        }
        borrow.maxStack = Math.max(borrow.maxStack,2);
        giveBack.instructions.insert(hook(GPU,"returned",0));
        return true;
    }

    // A cache-only lookup may also remove a section. Its first non-null use must
    // restore the same object before exposing it to the active cache.
    private static boolean primesCachedSection(MethodNode method) {
        if (!method.name.equals("acquireIfCached") || !method.desc.equals("(J)L" + SECTION + ";")) return false;
        var code = new ArrayList<AbstractInsnNode>();
        for (var ins : method.instructions) if (ins.getOpcode() >= 0) code.add(ins);
        int slot = -1;
        boolean primed = false;
        for (int i = 0; i < code.size(); i++) {
            var ins = code.get(i);
            if (ins instanceof MethodInsnNode call && call.owner.equals(MAP) && call.name.equals("remove")) {
                if (slot >= 0 || i + 2 >= code.size() || !(code.get(i+1) instanceof TypeInsnNode cast)
                        || cast.getOpcode() != CHECKCAST || !cast.desc.equals(SECTION)
                        || !(code.get(i+2) instanceof VarInsnNode store) || store.getOpcode() != ASTORE) return false;
                slot = store.var;
                i += 2;
            } else if (!primed && ins instanceof VarInsnNode var && var.var == slot) {
                if (var.getOpcode() != ALOAD || i + 1 >= code.size()) return false;
                var next = code.get(i+1);
                if (next.getOpcode() == IFNONNULL) continue;
                if (!(next instanceof MethodInsnNode call) || !call.owner.equals(SECTION)
                        || !call.name.equals("primeForReuse") || !call.desc.equals("()V")) return false;
                primed = true;
            }
        }
        return primed;
    }

    private static boolean cold(ClassNode node) {
        var get = method(node,"acquire","(JZ)L" + SECTION + ";");
        if (get == null || !calls(get, MAP,"remove","(J)" + OBJ)
                || !calls(get, SECTION, "primeForReuse", "()V") || !field(node, "lruSecondaryCache", "L"+MAP+";"))
            return false;
        // Reject a second consumer that can remove an entry without priming it.
        for (var m : node.methods) {
            if (m != get && calls(m, MAP,"remove","(J)"+OBJ) && !primesCachedSection(m)) return false;
            if (calls(m, MAP,"removeFirst","()"+OBJ) && !calls(m, SECTION,"_releaseArray","()V")) return false;
        }
        for (var m : node.methods) {
            if (!m.name.equals("tryUnload") || !(m.desc.equals("(L"+SECTION+";I)V") || m.desc.equals("(L"+SECTION+";)V"))) continue;
            if (!calls(m, MAP, "put", "(J"+OBJ+")"+OBJ) || !calls(m, SECTION, "trySetFreed", "()Z")) continue;
            boolean freed = false, cache = false;
            FieldInsnNode lock = null;
            for (var ins : m.instructions) {
                if (ins instanceof MethodInsnNode c && c.owner.equals(SECTION) && c.name.equals("trySetFreed")) freed = true;
                if (ins instanceof FieldInsnNode f && f.getOpcode()==GETFIELD && f.owner.equals(node.name)) {
                    if (freed && f.name.equals("lruLock") && f.desc.equals("Ljava/util/concurrent/locks/StampedLock;")
                            && f.getNext() instanceof MethodInsnNode call && call.name.equals("writeLock")) lock = f;
                    if (f.name.equals("lruSecondaryCache") && lock != null) cache = true;
                }
                if (cache && ins instanceof MethodInsnNode c && c.owner.equals(MAP) && c.name.equals("put")
                        && ins.getPrevious() instanceof VarInsnNode load && load.getOpcode()==ALOAD && load.var==1) {
                    m.instructions.insertBefore(lock, hook(CACHE, "cool", 1));
                    m.maxStack = Math.max(2, m.maxStack);
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean geometry(ClassNode node) {
        MethodNode producer = null, consumer = null;
        FieldInsnNode sent = null, received = null;
        int write = -1, read = -1;
        for (var m : node.methods) {
            var code = new ArrayList<AbstractInsnNode>();
            for (var ins : m.instructions) if (ins.getOpcode() >= 0) code.add(ins);
            for (int i = 4; i + 1 < code.size(); i++) {
                if (!(code.get(i) instanceof FieldInsnNode f && f.owner.equals(RESULTS)
                        && f.name.equals("usedGeometry") && f.desc.equals("J"))) continue;
                if (f.getOpcode() == PUTFIELD && code.get(i-4) instanceof VarInsnNode slot && slot.getOpcode()==ALOAD
                        && code.get(i-2) instanceof FieldInsnNode manager && manager.name.equals("geometryManager")
                        && code.get(i-1) instanceof MethodInsnNode size && size.name.equals("getGeometryUsedBytes")
                        && size.desc.equals("()J")) {
                    if (producer != null) return false;
                    producer = m; sent = f; write = slot.var;
                }
                if (m.name.equals("tick") && f.getOpcode()==GETFIELD && code.get(i-1) instanceof VarInsnNode slot
                        && slot.getOpcode()==ALOAD && code.get(i+1) instanceof FieldInsnNode dest
                        && dest.getOpcode()==PUTFIELD && dest.name.equals("usedGeometryAmount")
                        && calls(m,"me/cortex/voxy/client/core/rendering/section/geometry/BasicSectionGeometryData",
                                "ensureAccessable","(I)V")) {
                    if (consumer != null) return false;
                    consumer = m; received = dest; read = slot.var;
                }
            }
        }
        if (producer == null || consumer == null) return false;
        producer.instructions.insert(sent, hook(GPU, "publish", 0, write));
        consumer.instructions.insert(received, hook(GPU, "applied", 0, read));
        return true;
    }

    private static InsnList hook(String owner, String method, int... args) {
        var out = new InsnList();
        for (int a : args) out.add(new VarInsnNode(ALOAD,a));
        out.add(new MethodInsnNode(INVOKESTATIC,owner,method,"("+OBJ.repeat(args.length)+")V",false));
        return out;
    }
    private static boolean field(ClassNode node,String name,String desc) {
        return node.fields.stream().anyMatch(f -> f.name.equals(name) && f.desc.equals(desc));
    }
    private static MethodNode method(ClassNode node,String name,String desc) {
        for (var m : node.methods) if (m.name.equals(name) && m.desc.equals(desc)) return m;
        return null;
    }
    private static boolean calls(MethodNode m,String owner,String name,String desc) {
        for (var ins : m.instructions) if (ins instanceof MethodInsnNode c && c.owner.equals(owner)
                && c.name.equals(name) && c.desc.equals(desc)) return true;
        return false;
    }
}
