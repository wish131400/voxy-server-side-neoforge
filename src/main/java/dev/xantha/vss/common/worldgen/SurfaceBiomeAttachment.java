package dev.xantha.vss.common.worldgen;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;

/** Prediction discards the temporary chunk, including its seasonal biome attachment.
 * Only accept the complete audited handler set and its byte-identical helper classes.
 * This does not disable the mixin during actual world generation. */
final class SurfaceBiomeAttachment {
    private static final String BASE = "com.teamtea.eclipticseasons.";
    private static final String NEO = BASE + "mixin.common.worldgen.MixinSurfaceSystem";
    private static final String FORGE = BASE + "mixin.common.wg.MixinSurfaceSystem";

    static boolean onlyObservers(Class<?> owner, List<Method> hooks) {
        if (hooks.size() != 3 || !owner.getName().equals("net.minecraft.world.level.levelgen.SurfaceSystem"))
            return false;
        var merged = hooks.get(0).getDeclaredAnnotation(MixinMerged.class);
        if (merged == null) return false;
        String mixin = merged.mixin();
        var source = audited(owner.getClassLoader(), mixin);
        if (source == null) return false;
        for (Method hook : hooks) {
            var annotation = hook.getDeclaredAnnotation(MixinMerged.class);
            if (annotation == null || !mixin.equals(annotation.mixin()) || hook.getDeclaringClass() != owner
                    || !consume(source, hook.getName(), Type.getMethodDescriptor(hook))) return false;
        }
        return true;
    }

    static boolean consume(ClassNode source, String name, String descriptor) {
        return name.startsWith("handler$") && source.methods.removeIf(method ->
                method.name.startsWith("eclipticseasons$buildSurface_cacheBiome")
                        && name.endsWith("$" + method.name) && descriptor.equals(method.desc));
    }

    static ClassNode audited(ClassLoader loader, String mixin) {
        if (loader == null || (!NEO.equals(mixin) && !FORGE.equals(mixin))) return null;
        var names = new ArrayList<>(List.of(mixin.substring(BASE.length()), "common.core.map.MapChecker",
                "common.core.map.BiomeHolder", "api.misc.IBiomeTagHolder", "mixin.common.biome.MixinBiome",
                "api.misc.IChunkBiomeHolder", "mixin.common.chunk.MixinChunkAccess"));
        if (NEO.equals(mixin)) names.addAll(List.of("common.core.map.river.RiverBiomeResolver",
                "common.registry.AttachmentRegistry", "common.core.map.BiomeHolder$Serializer"));
        else names.add("common.core.map.BiomeHolder$1");
        // Digest the complete ordered set, prefixing each class with its big-endian
        // length. A change in any helper requires reviewing the attachment writes again.
        String expected = NEO.equals(mixin)
                ? "454a7f1044dfa4ee9528c803526f767733da9ea83d01988d52ba070476a4d3a5"
                : "3927ca39febee986c544122bf84798810addf37f3bed1934d6c9103989f6a515";
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            byte[] handler = null;
            for (String name : names) {
                try (var input = loader.getResourceAsStream((BASE + name).replace('.', '/') + ".class")) {
                    if (input == null) return null;
                    byte[] data = input.readNBytes(65537);
                    if (data.length > 65536) return null;
                    digest.update(ByteBuffer.allocate(4).putInt(data.length).array());
                    digest.update(data);
                    if (handler == null) handler = data;
                }
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(expected)) return null;
            var source = new ClassNode();
            new ClassReader(handler).accept(source, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return source;
        } catch (IOException | NoSuchAlgorithmException | RuntimeException | LinkageError unavailable) {
            return null;
        }
    }

    private SurfaceBiomeAttachment() {}
}
