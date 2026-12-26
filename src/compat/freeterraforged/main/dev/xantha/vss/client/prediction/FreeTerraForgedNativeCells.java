package dev.xantha.vss.client.prediction;

import dev.xantha.vss.common.worldgen.FreeTerraForgedVariant;
import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.function.Supplier;
import net.minecraft.util.StringRepresentable;

/** One world's filtered CellSampler fields. The native graph retains this instance at creation. */
final class FreeTerraForgedNativeCells implements PredictionCellSource {
    private static final ThreadLocal<FreeTerraForgedNativeCells> CURRENT = new ThreadLocal<>();
    // JNI layout is keyed by serialized field names, never the installed mod's enum ordinals.
    private static final List<String> FIELDS = List.of(
            "height", "continent", "continent_edge", "erosion", "terrain_erosion", "weirdness",
            "biome_region", "temperature", "moisture", "gradient", "height_erosion", "sediment");

    private final FreeTerraForgedCells cells;
    private final Object heightmap;
    private final MethodHandle[] fields;
    private final Settings settings;
    private volatile boolean closed;

    private FreeTerraForgedNativeCells(FreeTerraForgedCells cells, Object heightmap, MethodHandle[] fields,
                                       Settings settings) {
        this.cells = cells;
        this.heightmap = heightmap;
        this.fields = fields;
        this.settings = settings;
    }

    static FreeTerraForgedNativeCells create(Object context, FreeTerraForgedCells cells) {
        if (cells == null || cells.tiled()) return null;
        try {
            var variant = FreeTerraForgedVariant.fromClass(context.getClass());
            if (variant != FreeTerraForgedVariant.CURRENT) return null;
            var type = context.getClass().getClassLoader().loadClass(variant.worldgenClass("densityfunction.CellSampler"))
                    .getMethod("field").getReturnType();
            if (!type.isEnum() || !StringRepresentable.class.isAssignableFrom(type)) return null;
            var reader = new FreeTerraForgedFieldReader(context, type, false);
            var fields = new MethodHandle[FIELDS.size()];
            for (Object value : type.getEnumConstants()) {
                int index = FIELDS.indexOf(((StringRepresentable) value).getSerializedName());
                if (index < 0) continue;
                if (fields[index] != null) return null;
                fields[index] = reader.bind(value);
            }
            for (var field : fields) if (field == null) return null;
            Settings settings = Settings.read(context);
            return settings == null ? null : new FreeTerraForgedNativeCells(cells, reader.heightmap, fields, settings);
        } catch (ReflectiveOperationException | LinkageError | SecurityException | IllegalArgumentException unavailable) {
            return null;
        }
    }

    // Scoped only to native graph creation. Worker callbacks use the retained instance directly.
    static FreeTerraForgedNativeCells current() { return CURRENT.get(); }

    // Match the preset's ClimateDepthFunction and MixinNoiseChunk fluid picker.
    int terrainScaleFactor() { return settings.terrainScaleFactor; }
    int lavaLevel() { return settings.lavaLevel; }
    int oceanDepth() { return settings.oceanDepth; }
    float shallowOcean() { return settings.shallowOcean; }
    float coast() { return settings.coast; }

    private record Settings(int terrainScaleFactor, int lavaLevel, int oceanDepth, float shallowOcean, float coast) {
        static Settings read(Object context) throws ReflectiveOperationException {
            Object levels = context.getClass().getField("levels").get(context);
            Object preset = context.getClass().getField("preset").get(context);
            if (levels == null || preset == null) return null;
            Object world = preset.getClass().getMethod("world").invoke(preset);
            if (world == null) return null;
            Object properties = world.getClass().getField("properties").get(world);
            Object points = world.getClass().getField("controlPoints").get(world);
            if (properties == null || points == null) return null;
            int scale = levels.getClass().getField("terrainScaleFactor").getInt(levels);
            int lava = properties.getClass().getField("lavaLevel").getInt(properties);
            int depth = properties.getClass().getField("oceanDepth").getInt(properties);
            float shallow = points.getClass().getField("shallowOcean").getFloat(points);
            float coast = points.getClass().getField("coast").getFloat(points);
            if (scale <= 0 || !Float.isFinite(shallow) || !Float.isFinite(coast)) return null;
            return new Settings(scale, lava, depth, shallow, coast);
        }
    }

    @Override public <T> T bind(Supplier<T> action) {
        if (closed) throw new CancellationException();
        var previous = CURRENT.get();
        CURRENT.set(this);
        try { return action.get(); }
        finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    /** Absolute, aligned block origin. Only exact terrain uses this entry point, never sparse previews. */
    float[] read(int baseX, int baseZ) {
        if (((baseX | baseZ) & 15) != 0) throw new IllegalArgumentException("Unaligned FTF chunk");
        if (closed || Thread.currentThread().isInterrupted()) throw new CancellationException();
        float[] data = new float[256 * fields.length];
        try {
            // Bound readFinite calls use the same release-specific conversion as ExactCell.
            cells.readChunk(baseX, baseZ, fields, heightmap, data);
        } catch (RuntimeException | Error failure) {
            throw failure;
        } catch (Throwable failure) {
            throw new IllegalStateException("FreeTerraForged filtered chunk sampling failed", failure);
        }
        if (closed || Thread.currentThread().isInterrupted()) throw new CancellationException();
        return data;
    }

    void close() { closed = true; }
}
