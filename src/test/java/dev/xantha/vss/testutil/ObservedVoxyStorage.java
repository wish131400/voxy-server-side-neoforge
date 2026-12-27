package dev.xantha.vss.testutil;

import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

/** A storage of a Voxy whose engine carries VSS's close hook. */
public final class ObservedVoxyStorage {
    private ObservedVoxyStorage() { }

    public static Object create() throws Exception {
        String engine = "me.cortex.voxy.common.world.WorldEngine", storage = "test.voxy.Storage";
        ClassLoader voxy = new ClassLoader(ObservedVoxyStorage.class.getClassLoader()) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) return loaded;
                if (!name.equals(engine) && !name.equals(storage)) return super.loadClass(name, resolve);
                byte[] bytes = type(name, name.equals(engine));
                return defineClass(name, bytes, 0, bytes.length);
            }
        };
        return voxy.loadClass(storage).getConstructor().newInstance();
    }
    private static byte[] type(String name, boolean hooked) {
        ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        writer.visit(Opcodes.V17, Opcodes.ACC_PUBLIC, name.replace('.', '/'), null, "java/lang/Object", null);
        var constructor = writer.visitMethod(Opcodes.ACC_PUBLIC, "<init>", "()V", null, null);
        constructor.visitCode();
        constructor.visitVarInsn(Opcodes.ALOAD, 0);
        constructor.visitMethodInsn(Opcodes.INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
        constructor.visitInsn(Opcodes.RETURN); constructor.visitMaxs(0, 0); constructor.visitEnd();
        if (hooked) {
            var marker = writer.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "vss$storageCloseReady", "()Z", null, null);
            marker.visitCode(); marker.visitInsn(Opcodes.ICONST_1); marker.visitInsn(Opcodes.IRETURN);
            marker.visitMaxs(0, 0); marker.visitEnd();
        }
        writer.visitEnd();
        return writer.toByteArray();
    }
}
