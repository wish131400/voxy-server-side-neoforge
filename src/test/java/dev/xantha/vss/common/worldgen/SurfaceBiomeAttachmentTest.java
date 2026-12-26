package dev.xantha.vss.common.worldgen;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import static org.junit.jupiter.api.Assertions.*;

class SurfaceBiomeAttachmentTest {
    private static final String MIXIN = "com.teamtea.eclipticseasons.mixin.common.worldgen.MixinSurfaceSystem";
    private static final String NAME = "eclipticseasons$buildSurface_cacheBiome";
    private static final String WOVEN = "handler$abc123$" + NAME;

    @Test void unavailableOrChangedClassesAreNotTrusted() {
        var missing = new ClassLoader(null) {};
        var changed = new ClassLoader(null) {
            @Override public InputStream getResourceAsStream(String name) {
                return new ByteArrayInputStream(new byte[] {1,2,3});
            }
        };
        assertNull(SurfaceBiomeAttachment.audited(missing, MIXIN));
        assertNull(SurfaceBiomeAttachment.audited(changed, MIXIN));
        assertNull(SurfaceBiomeAttachment.audited(changed, MIXIN + "Updated"));
        assertNull(SurfaceBiomeAttachment.audited(changed, MIXIN.replace("worldgen", "wg")));
    }

    @Test void checkedHandlersCannotBeReusedOrReplacedByUnknownHooks() {
        var node = new ClassNode();
        node.methods.add(new MethodNode(1, NAME, "(I)V", null, null));
        node.methods.add(new MethodNode(1, "setBlock", "()V", null, null));
        assertFalse(SurfaceBiomeAttachment.consume(node, "handler$abc123$setBlock", "()V"));
        assertFalse(SurfaceBiomeAttachment.consume(node, WOVEN, "()V"));
        assertFalse(SurfaceBiomeAttachment.consume(node, "redirect$abc123$" + NAME, "(I)V"));
        assertTrue(SurfaceBiomeAttachment.consume(node, WOVEN, "(I)V"));
        assertFalse(SurfaceBiomeAttachment.consume(node, WOVEN, "(I)V"));
    }

    @Test void absentOrAdditionalHooksAreNotWhitelisted() throws Exception {
        var method = Object.class.getDeclaredMethod("toString");
        assertFalse(SurfaceBiomeAttachment.onlyObservers(Object.class, List.of()));
        assertFalse(SurfaceBiomeAttachment.onlyObservers(Object.class, List.of(method, method, method)));
        assertFalse(SurfaceBiomeAttachment.onlyObservers(Object.class, List.of(method, method, method, method)));
    }
}
