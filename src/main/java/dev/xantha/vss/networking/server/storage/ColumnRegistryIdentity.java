package dev.xantha.vss.networking.server.storage;

import dev.xantha.vss.common.processing.EncodedColumnData;
import dev.xantha.vss.common.processing.LoadedColumnData;
import io.netty.buffer.Unpooled;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.IntConsumer;
import net.minecraft.core.IdMap;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;

/**
 * Identifies the numeric ids inside encoded column bodies: block states and biomes. Both depend on the installed mods and
 * datapacks. With an unchanged {@link #of(RegistryAccess)} every stored body can be decoded. Some mods register their blocks
 * in another order at every launch, so with a changed value {@link #ofBody} tells whether one body still means the same.
 */
public final class ColumnRegistryIdentity {
    /** Longest palette of a section's block states and biomes, in bits per entry; beyond it the entries are ids. */
    private static final int STATE_PALETTE_BITS = 8, BIOME_PALETTE_BITS = 3;
    private static final int BIOMES_PER_SECTION = LevelChunkSection.SECTION_SIZE / 64;

    private ColumnRegistryIdentity() {
    }

    static long of(RegistryAccess registries) {
        return of(BuiltInRegistries.BLOCK, Block.BLOCK_STATE_REGISTRY, registries.registryOrThrow(Registries.BIOME));
    }

    /** Works per block, not per state: a block's states follow from its properties and their values, in order. */
    static long of(Iterable<Block> blocks, IdMap<BlockState> stateIds, Registry<Biome> biomes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            Map<Property<?>, byte[]> properties = new IdentityHashMap<>();
            try (var out = new DataOutputStream(new BufferedOutputStream(
                    new DigestOutputStream(OutputStream.nullOutputStream(), digest), 8192))) {
                out.writeInt(stateIds.size());
                for (Block block : blocks) {
                    var definition = block.getStateDefinition();
                    var states = definition.getPossibleStates();
                    out.writeUTF(BuiltInRegistries.BLOCK.getKey(block).toString());
                    out.writeInt(states.size());
                    out.writeInt(stateIds.getId(states.getFirst()));
                    out.writeInt(stateIds.getId(states.getLast()));
                    out.writeInt(definition.getProperties().size());
                    for (Property<?> property : definition.getProperties()) {
                        byte[] description = properties.computeIfAbsent(property, ColumnRegistryIdentity::describe);
                        out.writeInt(description.length);
                        out.write(description);
                    }
                }
                out.writeInt(biomes.size());
                for (Biome biome : biomes) {
                    out.writeUTF(String.valueOf(biomes.getKey(biome)));
                    out.writeInt(biomes.getId(biome));
                }
            }
            return ByteBuffer.wrap(digest.digest()).getLong();
        } catch (NoSuchAlgorithmException | IOException impossible) {
            throw new IllegalStateException("Cannot identify the block state and biome ids", impossible);
        }
    }

    /** Compresses the column and names its ids while the body is at hand; see {@link EncodedColumnData#bodyIdentity}. */
    public static EncodedColumnData encode(LoadedColumnData column, long columnStamp, Registry<Biome> biomes) throws IOException {
        EncodedColumnData encoded = EncodedColumnData.encode(column, columnStamp);
        try {
            return encoded.withBodyIdentity(ofBody(column.sectionBytes(), Block.BLOCK_STATE_REGISTRY, biomes));
        } catch (RuntimeException unnamed) {
            // The store tries again when it writes the column, and reports the reason.
            return encoded;
        }
    }

    static long ofBody(byte[] body, RegistryAccess registries) {
        return ofBody(body, Block.BLOCK_STATE_REGISTRY, registries.registryOrThrow(Registries.BIOME));
    }

    /**
     * Identifies the names behind the ids of one uncompressed column body, in the body's order. The same bytes with the same
     * value decode to the same blocks and biomes. Runs for every column that is made, so it creates no text and no buffers.
     *
     * @return never {@link EncodedColumnData#NO_BODY_IDENTITY}
     * @throws RuntimeException when an id has no name here or the body does not fit these registries
     */
    static long ofBody(byte[] body, IdMap<BlockState> stateIds, Registry<Biome> biomes) {
        var in = new FriendlyByteBuf(Unpooled.wrappedBuffer(body));
        try {
            var names = new NameHash();
            for (int left = in.readVarInt(); left > 0; left--) {
                in.skipBytes(Byte.BYTES + Short.BYTES);
                addNames(in, STATE_PALETTE_BITS, LevelChunkSection.SECTION_SIZE, stateIds.size(),
                        id -> names.add(stateIds.byId(id)));
                addNames(in, BIOME_PALETTE_BITS, BIOMES_PER_SECTION, biomes.size(),
                        id -> names.add(biomes.getKey(biomes.byId(id))));
                if (in.readBoolean()) in.skipBytes(DataLayer.SIZE);
                if (in.readBoolean()) in.skipBytes(DataLayer.SIZE);
            }
            if (in.isReadable()) throw new IllegalArgumentException("Trailing bytes in a column body");
            return names.value == EncodedColumnData.NO_BODY_IDENTITY ? 1L : names.value;
        } finally {
            in.release();
        }
    }

    private static void addNames(FriendlyByteBuf in, int paletteBits, int values, int ids, IntConsumer names) {
        int bits = in.readUnsignedByte();
        if (bits <= paletteBits) {
            for (int left = bits == 0 ? 1 : in.readVarInt(); left > 0; left--) names.accept(in.readVarInt());
            in.skipBytes(Math.multiplyExact(in.readVarInt(), Long.BYTES));
            return;
        }
        // The reader takes the width from the number of ids, not from the body.
        if (bits != Mth.ceillog2(ids)) throw new IllegalArgumentException("Ids of " + bits + " bits, " + ids + " ids");
        var seen = new IntOpenHashSet();
        new SimpleBitStorage(bits, values, in.readLongArray()).getAll(seen::add);
        int[] used = seen.toIntArray();
        java.util.Arrays.sort(used);
        for (int id : used) names.accept(id);
    }

    /** 64-bit FNV-1a over UTF-16 units; every name ends with a unit that no name contains. */
    private static final class NameHash {
        private long value = 0xCBF29CE484222325L;

        void add(BlockState state) {
            add(BuiltInRegistries.BLOCK.getKey(state.getBlock()));
            for (Property<?> property : state.getBlock().getStateDefinition().getProperties()) {
                add(property.getName());
                addValue(state, property);
            }
        }

        private <T extends Comparable<T>> void addValue(BlockState state, Property<T> property) {
            add(property.getName(state.getValue(property)));
        }

        void add(ResourceLocation name) {
            add(name.getNamespace());
            add(name.getPath());
        }

        private void add(String text) {
            long hash = value;
            for (int i = 0; i < text.length(); i++) hash = (hash ^ text.charAt(i)) * 0x100000001B3L;
            value = (hash ^ 0xFFFF) * 0x100000001B3L;
        }
    }

    private static <T extends Comparable<T>> byte[] describe(Property<T> property) {
        StringBuilder text = new StringBuilder(property.getName());
        for (T value : property.getPossibleValues()) text.append('\n').append(property.getName(value));
        return text.toString().getBytes(StandardCharsets.UTF_8);
    }
}
