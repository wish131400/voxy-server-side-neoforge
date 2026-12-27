package dev.xantha.vss.client.prediction;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * Worker: the values of one cache record, in the format of DataInputStream but taken from an array. A record holds up to
 * several million integers in more than 20 MiB, so it passes through one window instead of being inflated as a whole.
 * The input reads ahead: its stream must end with the record.
 */
final class PredictionRecordInput {
    private static final VarHandle INT = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);
    // No single value is longer: a string has at most 65,535 bytes.
    private static final int WINDOW_BYTES = 64 * 1024;

    private final InputStream stream;
    private final MessageDigest digest;
    private final byte[] window = new byte[WINDOW_BYTES];
    private int position, limit;

    /** @param digest receives every byte of the stream once, or null */
    PredictionRecordInput(InputStream stream, MessageDigest digest) {
        this.stream = stream;
        this.digest = digest;
    }

    int readInt() throws IOException {
        int at = take(Integer.BYTES);
        return (int) INT.get(window, at);
    }

    long readLong() throws IOException {
        int at = take(Long.BYTES);
        return (long) LONG.get(window, at);
    }

    int readUnsignedByte() throws IOException {
        int at = take(1);
        return window[at] & 255;
    }

    boolean readBoolean() throws IOException { return readUnsignedByte() != 0; }

    String readUTF() throws IOException {
        int length = readUnsignedByte() << 8 | readUnsignedByte();
        int at = take(length);
        for (int i = at; i < at + length; i++) {
            if (window[i] < 0) return new DataInputStream(new ByteArrayInputStream(encoded(at, length))).readUTF();
        }
        return new String(window, at, length, StandardCharsets.ISO_8859_1);
    }

    private byte[] encoded(int at, int length) {
        byte[] result = new byte[length + 2];
        result[0] = (byte) (length >>> 8);
        result[1] = (byte) length;
        System.arraycopy(window, at, result, 2, length);
        return result;
    }

    /** Whether the record has no more bytes. Reaching the end of the stream also verifies the checksum of its compression. */
    boolean ended() throws IOException { return position == limit && !fill(1); }

    private int take(int bytes) throws IOException {
        if (limit - position < bytes && !fill(bytes)) throw new EOFException("cache record is truncated");
        int at = position;
        position = at + bytes;
        return at;
    }

    private boolean fill(int bytes) throws IOException {
        int kept = limit - position;
        System.arraycopy(window, position, window, 0, kept);
        position = 0;
        limit = kept;
        while (limit < WINDOW_BYTES) {
            int count = stream.read(window, limit, WINDOW_BYTES - limit);
            if (count < 0) break;
            if (digest != null) digest.update(window, limit, count);
            limit += count;
        }
        return limit >= bytes;
    }
}
