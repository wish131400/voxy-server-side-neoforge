package dev.xantha.vss.compat;

import java.lang.reflect.Method;
import java.util.Optional;

/** Cache the native ABI once per backend. Ownership-only changes are saved by the native section tracker. */
final class VoxyRealIngestAccess {
    private record Access(java.lang.reflect.Field storage,Method acquire,Method release,Method mark) { }
    private static final ClassValue<Optional<Access>> ACCESS=new ClassValue<>() {
        @Override protected Optional<Access> computeValue(Class<?> engine) {
            try {
                Method acquire=engine.getMethod("acquire",long.class);
                Class<?> section=acquire.getReturnType();
                // Backends with this method save a dirty section when its last reference is released.
                engine.getMethod("saveSection",section,boolean.class,boolean.class);
                return Optional.of(new Access(engine.getField("storage"),acquire,section.getMethod("release"),
                        section.getMethod("markDirty")));
            } catch(ReflectiveOperationException missing) { return Optional.empty(); }
        }
    };
    private VoxyRealIngestAccess() { }

    static boolean bind(Object engine) {
        Optional<Access> access=ACCESS.get(engine.getClass());
        if(access.isEmpty())return false;
        try { return VoxyRealCoveragePersistence.bind(engine,access.get().storage.get(engine)); }
        catch(IllegalAccessException failure) { return false; }
    }

    static int committed(Object engine,int x,int y,int z) {
        return bind(engine)?VoxyRealCoveragePersistence.committed(engine,x,y,z):0;
    }

    /**
     * Never enqueue the save here: a saver batch may hold an older image of the section that is not committed yet. A second
     * queue entry can commit first on another thread, and the older image then replaces it. The batch keeps a reference
     * until its commit, so releasing a dirty section saves it only afterwards.
     */
    static void save(Object engine,int x,int y,int z,int changed) {
        if(changed==0)return;
        Access access=ACCESS.get(engine.getClass()).orElseThrow();
        try {
            for(int lod=0;lod<=4;lod++)if((changed&1<<lod)!=0) {
                Object section=access.acquire.invoke(engine,VoxySectionPosition.key(lod,x>>(lod+1),y>>(lod+1),z>>(lod+1)));
                try {
                    access.mark.invoke(section);
                } finally { access.release.invoke(section); }
            }
        } catch(ReflectiveOperationException failure) {
            dev.xantha.vss.common.VSSLogger.warn("Could not mark Voxy real coverage for saving",failure);
        }
    }
}
