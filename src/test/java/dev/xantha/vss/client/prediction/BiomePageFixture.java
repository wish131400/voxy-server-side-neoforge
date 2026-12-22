package dev.xantha.vss.client.prediction;

import dev.xantha.vss.networking.payloads.WorldgenProfileS2CPayload.DimensionProfile;
import java.io.*;
import java.util.*;
import java.util.zip.*;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.ProtoChunk;

/** Test-only S23 fixture. No packet codec or live world. Palette order is local to this frame. */
final class BiomePageFixture {
    static final int COUNT = 96 * 16; // overworld quart Y [-16,79], X fastest, then Z, then Y
    private static final int FORMAT = 0x53323301, LIMIT = 65536;
    record Frame(byte[] compressed, int rawBytes) {}

    static Frame encode(ProtoChunk chunk, DimensionProfile profile) throws IOException {
        var palette = new LinkedHashMap<ResourceKey<Biome>, Integer>();
        var pos = chunk.getPos();
        int cx = pos.getMinBlockX() >> 4, cz = pos.getMinBlockZ() >> 4;
        var ids = new byte[COUNT];
        for (int i = 0; i < COUNT; i++) {
            var key = chunk.getNoiseBiome(cx*4 + (i&3), (i>>4)-16, cz*4 + ((i>>2)&3)).unwrapKey().orElseThrow();
            int id = palette.computeIfAbsent(key, ignored -> palette.size());
            if (id >= 255) throw new IOException("palette overflow");
            ids[i] = (byte) id;
        }
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(bytes)) {
            out.writeInt(FORMAT);
            out.writeUTF(profile.dimension().toString());
            out.writeLong(profile.seed());
            out.writeLong(profile.fingerprint());
            out.writeInt(cx); out.writeInt(cz);
            out.writeInt(profile.minY()); out.writeInt(profile.height());
            out.writeByte(palette.size());
            for (var key : palette.keySet()) out.writeUTF(key.location().toString());
            out.write(ids);
        }
        var zipped = new ByteArrayOutputStream();
        try (var out = new DeflaterOutputStream(zipped)) { bytes.writeTo(out); }
        return new Frame(zipped.toByteArray(), bytes.size());
    }

    // Resolve against the receiver's registry. No source holder, local raw ID or page is shared.
    static boolean replay(byte[] bytes, DimensionProfile profile, int cx, int cz, PredictionBiomePages pages) {
        return replay(bytes, profile, cx, cz, pages, PredictionNetherDecorationTest.biomes::getHolderOrThrow);
    }

    static boolean replay(byte[] bytes, DimensionProfile profile, int cx, int cz, PredictionBiomePages pages,
                          java.util.function.Function<ResourceKey<Biome>, Holder<Biome>> registry) {
        if (bytes.length == 0 || bytes.length > LIMIT || profile.minY() != -64 || profile.height() != 384) return false;
        var palette = new ArrayList<Holder<Biome>>();
        byte[] ids;
        var inflater = new Inflater();
        try {
            inflater.setInput(bytes);
            byte[] raw = new byte[LIMIT];
            int size = inflater.inflate(raw);
            if (!inflater.finished() || inflater.getRemaining() != 0) return false;
            var in = new DataInputStream(new ByteArrayInputStream(raw, 0, size));
            if (in.readInt() != FORMAT || !in.readUTF().equals(profile.dimension().toString())
                    || in.readLong() != profile.seed() || in.readLong() != profile.fingerprint()
                    || in.readInt() != cx || in.readInt() != cz || in.readInt() != profile.minY()
                    || in.readInt() != profile.height()) return false;
            int count = in.readUnsignedByte();
            var keys = new HashSet<ResourceKey<Biome>>();
            for (int i = 0; i < count; i++) {
                var name = in.readUTF();
                var id = ResourceLocation.tryParse(name);
                if (id == null || !id.toString().equals(name)) return false;
                var key = ResourceKey.create(Registries.BIOME, id);
                var holder = registry.apply(key);
                if (holder == null || !key.equals(holder.unwrapKey().orElse(null)) || !keys.add(key)) return false;
                palette.add(holder);
            }
            if (in.available() != COUNT) return false;
            ids = in.readNBytes(COUNT);
            for (byte id : ids) if ((id & 255) >= count) return false;
        } catch (IOException | DataFormatException | RuntimeException mismatch) {
            return false;
        } finally { inflater.end(); }

        // Validate the whole frame before touching the receiver. Use the normal page compaction path.
        try (var source = new ClientTerrainSampler(profile.seed(), profile) {
            @Override Holder<Biome> noiseBiome(int x, int y, int z) {
                return palette.get(ids[(y+16)*16 + (z&3)*4 + (x&3)] & 255);
            }
        }) {
            var page = pages.begin(cx, cz);
            for (int i = 0; i < COUNT; i++) page.resolve(source, cx*4+(i&3), (i>>4)-16, cz*4+((i>>2)&3));
            pages.publish(page);
            return true;
        }
    }
}
