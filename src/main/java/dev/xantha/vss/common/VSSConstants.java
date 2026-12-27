package dev.xantha.vss.common;

import java.util.concurrent.atomic.AtomicLong;

public final class VSSConstants {
    public static final String MOD_ID = "vss";
    public static final int PROTOCOL_VERSION = 62;

    public static final int CAPABILITY_SABLE_DETAIL = 1 << 14;
    public static final int CAPABILITY_LOCAL_TURRET = 1 << 13;
    public static final int CAPABILITY_WARFARE_REUSE = 1 << 12;
    public static final int CAPABILITY_DYNAMIC = 1 << 11;
    public static final int CAPABILITY_VOXEL_COLUMNS = 1;
    public static final int CAPABILITY_ZSTD_COLUMNS = 1 << 1;
    /** Client can receive VSS worldgen metadata and generate deterministic far predictions. */
    public static final int CAPABILITY_PREDICTIVE_WORLDGEN = 1 << 2;
    public static final int CAPABILITY_STRICT_LOD_ORDER = 1 << 3;
    public static final int CAPABILITY_QUEUED_ACKNOWLEDGEMENTS = 1 << 4;
    // Older clients use the original 16 rings and ignore the server's custom radius.
    public static final int CAPABILITY_NEAR_GENERATION_ONLY = 1 << 5;
    private static final int RADIUS_SHIFT = 16;
    public static final int GENERATION_RADIUS_MASK = 0xfff << RADIUS_SHIFT;

    public static int generationCapabilities(int radius) {
        // Keep the original anchor and the exact default capability mask on every server.
        return CAPABILITY_NEAR_GENERATION_ONLY | (radius == NEAR_PRELOAD_RADIUS_CHUNKS ? 0 : radius << RADIUS_SHIFT);
    }

    public static int generationRadiusChunks(int capabilities) {
        int radius = (capabilities & GENERATION_RADIUS_MASK) >>> RADIUS_SHIFT;
        if ((capabilities & CAPABILITY_NEAR_GENERATION_ONLY) == 0) return MAX_CLIENT_LOD_DISTANCE_CHUNKS;
        return radius == 0 ? NEAR_PRELOAD_RADIUS_CHUNKS : radius;
    }

    public static final int CAPABILITY_TERRAIN_HINTS = 1 << 7;
    public static final int CAPABILITY_TERRAIN_BATCHES = 1 << 8;
    public static final int CAPABILITY_TERRAIN_REGIONS = 1 << 9;
    public static final int CAPABILITY_TERRAIN_WIDE = 1 << 10;
    public static final int CAPABILITY_SHARED_SYNC_WINDOW = 1 << 6;
    public static final long COLUMN_QUEUE_IDLE_TIMEOUT_NANOS = 120_000_000_000L;
    /** All distinct signed-byte section heights supported by the column format. */
    public static final int MAX_COLUMN_SECTIONS = Byte.MAX_VALUE - Byte.MIN_VALUE + 1;
    /** Whole columns may be taller than one bounded network fragment. */
    public static final int MAX_COLUMN_BYTES = 8 * 1024 * 1024;
    public static final int MAX_COLUMN_PART_BYTES = 2 * 1024 * 1024;
    public static final int MAX_BATCH_CHUNK_REQUESTS = 1024;
    public static final int MAX_BATCH_RESPONSES = 4096;
    public static final int MAX_DIRTY_COLUMN_POSITIONS = 10240;
    public static final int MAX_REGION_PRESENCE_REGIONS = 4096;
    public static final int MAX_REGION_PRESENCE_COLUMNS = 65536;
    public static final int MAX_REGION_PRESENCE_RAW_BYTES = 4 * 1024 * 1024;
    public static final int MAX_REGION_PRESENCE_ENCODED_BYTES = MAX_REGION_PRESENCE_RAW_BYTES + 65536;
    public static final int MAX_FAR_PLAYER_ENTRIES = 256;
    public static final int MAX_FAR_PLAYERS_PACKET_BYTES = 900 * 1024;
    public static final int MAX_FAR_VEHICLE_DATA_BYTES = 512 * 1024;
    public static final int MAX_FAR_VEHICLE_PARENT_DEPTH = 4;
    public static final int FAR_PLAYER_SYNC_START_BLOCKS = 32;
    public static final int FAR_PLAYER_VERTICAL_HANDOFF_BLOCKS = 16;
    public static final int ESTIMATED_COLUMN_OVERHEAD_BYTES = 25;
    public static final int LOD_DISTANCE_BUFFER = 32;
    public static final int MAX_CLIENT_LOD_DISTANCE_CHUNKS = 2048;
    public static final int NEAR_PRELOAD_RADIUS_CHUNKS = 16;
    public static final int SYNC_NEAR_DISTANCE_CHUNKS = 32;
    public static final int SYNC_MID_DISTANCE_CHUNKS = 64;
    public static final int SYNC_FAR_DISTANCE_CHUNKS = 128;

    public static final byte RESPONSE_RATE_LIMITED = 0;
    public static final byte RESPONSE_UP_TO_DATE = 1;
    public static final byte RESPONSE_NOT_GENERATED = 2;
    public static final byte RESPONSE_BACKPRESSURE = 3;
    public static final byte RESPONSE_GENERATION_QUEUED = 4;
    public static final byte RESPONSE_COLUMN_QUEUED = 5;

    private VSSConstants() {
    }

    private static final AtomicLong LAST_COLUMN_VERSION = new AtomicLong();

    public static long epochMillis() {
        return System.currentTimeMillis();
    }

    public static long columnVersion() {
        long now = epochMillis();
        while (true) {
            long previous = LAST_COLUMN_VERSION.get();
            long next = Math.max(now, previous + 1L);
            if (LAST_COLUMN_VERSION.compareAndSet(previous, next)) {
                return next;
            }
        }
    }

    public static long epochSeconds() {
        return epochMillis() / 1000L;
    }
}
