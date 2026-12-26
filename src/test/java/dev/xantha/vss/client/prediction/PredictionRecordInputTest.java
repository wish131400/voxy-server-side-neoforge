package dev.xantha.vss.client.prediction;

import java.io.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.InflaterInputStream;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

final class PredictionRecordInputTest {
    @Test void everyValueMatchesTheDataStreamAcrossWindowsAndIsHashedOnce() throws Exception {
        var random = new Random(7);
        var kinds = new ArrayList<Integer>();
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        String[] names = {"", "minecraft:oak_log", "a".repeat(65_535), "\u6a39\u0000\u00e9".repeat(5_000)};
        while (bytes.size() < 1_000_000) {
            int kind = random.nextInt(200) == 0 ? 4 : random.nextInt(4);
            kinds.add(kind);
            switch (kind) {
                case 0 -> out.writeInt(random.nextInt());
                case 1 -> out.writeLong(random.nextLong());
                case 2 -> out.writeByte(random.nextInt());
                case 3 -> out.writeBoolean(random.nextBoolean());
                default -> out.writeUTF(names[random.nextInt(names.length)]);
            }
        }
        byte[] record = bytes.toByteArray();
        var compressed = new ByteArrayOutputStream();
        try (var deflater = new DeflaterOutputStream(compressed)) { deflater.write(record); }
        var digest = MessageDigest.getInstance("SHA-256");
        var expected = new DataInputStream(new ByteArrayInputStream(record));
        var actual = new PredictionRecordInput(new InflaterInputStream(new ByteArrayInputStream(compressed.toByteArray())), digest);
        for (int kind : kinds) {
            assertFalse(actual.ended());
            switch (kind) {
                case 0 -> assertEquals(expected.readInt(), actual.readInt());
                case 1 -> assertEquals(expected.readLong(), actual.readLong());
                case 2 -> assertEquals(expected.readUnsignedByte(), actual.readUnsignedByte());
                case 3 -> assertEquals(expected.readBoolean(), actual.readBoolean());
                default -> assertEquals(expected.readUTF(), actual.readUTF());
            }
        }
        assertTrue(actual.ended());
        assertThrows(EOFException.class, actual::readUnsignedByte);
        assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(record), digest.digest());
    }

    @Test void aTruncatedValueIsRefused() throws Exception {
        var input = new PredictionRecordInput(new ByteArrayInputStream(new byte[]{0, 0, 0, 1, 0, 0, 0}), null);
        assertEquals(1, input.readInt());
        assertThrows(EOFException.class, input::readInt);
        var name = new PredictionRecordInput(new ByteArrayInputStream(new byte[]{0, 5, 'a', 'b'}), null);
        assertThrows(EOFException.class, name::readUTF);
    }

    @Test void damagedCompressionIsNeverTakenForTheEnd() throws Exception {
        var compressed = new ByteArrayOutputStream();
        try (var deflater = new DeflaterOutputStream(compressed)) { deflater.write(new byte[]{0, 0, 0, 9}); }
        byte[] damaged = compressed.toByteArray();
        damaged[damaged.length - 1] ^= 1;
        var input = new PredictionRecordInput(new InflaterInputStream(new ByteArrayInputStream(damaged)), null);
        assertThrows(IOException.class, () -> { input.readInt(); input.ended(); });
    }
}
