package dev.xantha.vss.common.worldgen;

import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/** Runtime behavior can change on a vanilla class without introducing a subclass. */
public final class WorldgenRuntimeHooks {
    private WorldgenRuntimeHooks() { }

    private static final ClassValue<Boolean> CHANGED = new ClassValue<>() {
        @Override protected Boolean computeValue(Class<?> type) {
            for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
                Map<String, ClassNode> sources = new HashMap<>();
                var hooks = new ArrayList<Method>();
                for (Method method : current.getDeclaredMethods()) {
                    var merged = method.getDeclaredAnnotation(MixinMerged.class);
                    if (merged != null && !merged.mixin().startsWith("dev.xantha.vss.")
                            && method.getDeclaredAnnotation(org.spongepowered.asm.mixin.gen.Accessor.class) == null
                            && method.getDeclaredAnnotation(org.spongepowered.asm.mixin.gen.Invoker.class) == null
                            && !addedReader(method, merged.mixin(), sources)) hooks.add(method);
                }
                if (!hooks.isEmpty() && !SurfaceBiomeAttachment.onlyObservers(current, hooks)) return true;
            }
            return false;
        }
    };

    public static boolean changed(Class<?> type) { return CHANGED.get(type); }

    // Some accessor interfaces are implemented by hand. Only ignore a new method
    // when both original class files prove it is a direct read of a shadow field.
    static boolean addedReader(Method method, String mixin, Map<String, ClassNode> sources) {
        if (method.getParameterCount() != 0 || method.getReturnType() == void.class) return false;
        Class<?> owner = method.getDeclaringClass();
        try {
            ClassNode original = read(owner, owner.getName(), sources);
            ClassNode source = read(owner, mixin, sources);
            if (original == null || source == null || source.interfaces.isEmpty()) return false;
            String name = method.getName(), desc = Type.getMethodDescriptor(method);
            if (original.methods.stream().anyMatch(m -> m.name.equals(name) && m.desc.equals(desc))) return false;
            for (Class<?> parent = owner.getSuperclass(); parent != null; parent = parent.getSuperclass())
                for (Method inherited : parent.getDeclaredMethods())
                    if (inherited.getName().equals(name) && inherited.getParameterCount() == 0) return false;
            boolean addedInterface = false;
            for (Class<?> iface : owner.getInterfaces()) {
                String id = Type.getInternalName(iface);
                for (Method member : iface.getMethods()) {
                    if (!member.getName().equals(name) || !Type.getMethodDescriptor(member).equals(desc)) continue;
                    if (original.interfaces.contains(id)) return false;
                    if (source.interfaces.contains(id)) addedInterface = true;
                }
            }
            if (!addedInterface) return false;
            for (MethodNode m : source.methods)
                if (m.name.equals(name) && m.desc.equals(desc)) return directRead(source, m);
        } catch (IOException | RuntimeException | LinkageError unavailable) {
            // Unmapped or inaccessible bytecode must retain the original surface stage.
        }
        return false;
    }

    private static ClassNode read(Class<?> owner, String name, Map<String, ClassNode> sources) throws IOException {
        ClassNode node = sources.get(name);
        if (node != null) return node;
        String internal = name.replace('.', '/');
        try (var input = owner.getClassLoader().getResourceAsStream(internal + ".class")) {
            if (input == null) return null;
            node = new ClassNode();
            new ClassReader(input).accept(node, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            if (!internal.equals(node.name)) return null;
            sources.put(name, node);
            return node;
        }
    }

    private static boolean directRead(ClassNode source, MethodNode method) {
        if (method.access != Opcodes.ACC_PUBLIC || method.visibleAnnotations != null
                || method.invisibleAnnotations != null || !method.tryCatchBlocks.isEmpty()
                || method.instructions.size() != 3) return false;
        var code = method.instructions;
        if (!(code.get(0) instanceof VarInsnNode load) || load.getOpcode() != Opcodes.ALOAD || load.var != 0
                || !(code.get(1) instanceof FieldInsnNode field) || field.getOpcode() != Opcodes.GETFIELD
                || !source.name.equals(field.owner) || !method.desc.equals("()" + field.desc)
                || code.get(2).getOpcode() != Type.getType(field.desc).getOpcode(Opcodes.IRETURN)) return false;
        return source.fields.stream().anyMatch(f -> f.name.equals(field.name) && f.desc.equals(field.desc)
                && f.visibleAnnotations != null
                && f.visibleAnnotations.stream().anyMatch(a -> a.desc.equals(Type.getDescriptor(Shadow.class))));
    }
}
