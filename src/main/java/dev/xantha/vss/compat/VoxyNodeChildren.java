package dev.xantha.vss.compat;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Set;

/** Optional native occupancy query. Unknown layouts keep native subdivision behavior. */
final class VoxyNodeChildren {
    private record Access(Method children, Field roots) { }
    private static final ClassValue<Method> CHILD_MASK = new ClassValue<>() {
        protected Method computeValue(Class<?> store) {
            try { return store.getMethod("getNodeChildExistence", int.class); }
            catch (NoSuchMethodException e) { throw new IllegalStateException(e); }
        }
    };
    private static final ClassValue<Access> ACCESS = new ClassValue<>() {
        protected Access computeValue(Class<?> type) {
            try {
                Class<?> store = type.getDeclaredField("nodeData").getType();
                Method children = store.getMethod("getNodeChildExistence", int.class);
                Field roots = type.getDeclaredField("topLevelNodes"); roots.setAccessible(true);
                if (!Set.class.isAssignableFrom(roots.getType())) return new Access(null, null);
                return new Access(children, roots);
            } catch (NoSuchFieldException | NoSuchMethodException e) { return new Access(null, null); }
        }
    };
    // The node thread is the sole owner of these request slots. Never retain a slot or its
    // mask across native calls: finishRequest may release and reuse the ID immediately.
    private record Requests(Field list, Method get, Method index, Method child, int typeMask,
                            int childType, int idMask) { }
    private record Mask(Method position, Method satisfied, Method has, Method get) { }

    private static int constant(Class<?> type, String name) throws ReflectiveOperationException {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return field.getInt(null);
    }
    private static final ClassValue<Requests> REQUESTS = new ClassValue<>() {
        @Override protected Requests computeValue(Class<?> type) {
            try {
                Field list = type.getDeclaredField("childRequests");
                Method index = type.getDeclaredMethod("getChildIdx", long.class);
                Method child = type.getDeclaredMethod("makeChildPos", long.class, int.class);
                Method get = list.getType().getMethod("get", int.class);
                for (var member : new java.lang.reflect.AccessibleObject[]{list, index, child, get}) member.setAccessible(true);
                return new Requests(list, get, index, child,
                        constant(type, "NODE_TYPE_MSK") | constant(type, "REQUEST_TYPE_MSK"),
                        constant(type, "NODE_TYPE_REQUEST") | constant(type, "REQUEST_TYPE_CHILD"),
                        constant(type, "NODE_ID_MSK"));
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
        }
    };
    private static final ClassValue<Mask> MASKS = new ClassValue<>() {
        @Override protected Mask computeValue(Class<?> type) {
            try {
                var position = type.getMethod("getPosition");
                var satisfied = type.getMethod("isSatisfied");
                var has = type.getMethod("hasChildChildExistence", int.class);
                var get = type.getMethod("getChildChildExistence", int.class);
                for (Method method : new Method[]{position, satisfied, has, get}) method.setAccessible(true);
                return new Mask(position, satisfied, has, get);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
        }
    };

    /** Null means unknown or not yet populated, never an inferred zero. */
    static Byte pendingMask(Object nodes, int encoded, long pos) {
        try {
            Requests access = REQUESTS.get(nodes.getClass());
            if (access == null || (encoded & access.typeMask) != access.childType) return null;
            Object request = access.get.invoke(access.list.get(nodes), encoded & access.idMask);
            if (request == null) return null;
            Mask mask = MASKS.get(request.getClass());
            if (mask == null || (boolean) mask.satisfied.invoke(request)) return null;
            int index = (int) access.index.invoke(null, pos);
            if (index < 0 || index >= 8 || (long) access.child.invoke(null, mask.position.invoke(request), index) != pos
                    || !(boolean) mask.has.invoke(request, index)) return null;
            return (Byte) mask.get.invoke(request, index);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            if (failure.getCause() instanceof Error fatal && !(fatal instanceof LinkageError)) throw fatal;
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) { return null; }
    }

    static boolean emptyNonRoot(Object nodes, Object store, int nodeId, long position) throws ReflectiveOperationException {
        Access access = ACCESS.get(nodes.getClass());
        return access.children != null && ((Number) access.children.invoke(store, nodeId)).intValue() == 0
                && !((Set<?>) access.roots.get(nodes)).contains(position);
    }
    static byte children(Object store, int nodeId) throws ReflectiveOperationException {
        return ((Number) CHILD_MASK.get(store.getClass()).invoke(store, nodeId)).byteValue();
    }
}
