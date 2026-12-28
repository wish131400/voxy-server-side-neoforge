package dev.xantha.vss.config;

import com.google.gson.annotations.SerializedName;
import dev.xantha.vss.common.ServerStorageIdentity;
import dev.xantha.vss.common.VSSConstants;
import dev.xantha.vss.common.VSSLogger;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

public class VSSServerConfig extends JsonConfig {
    private static final String FILE_NAME = "vss-server-config.json";
    public static final String CURRENT_CONFIG_VERSION = "v0.2.14";
    public static final int SERVER_IDENTITY_LENGTH = ServerStorageIdentity.SERVER_IDENTITY_LENGTH;
    public static final int MAX_NODE_IDENTITY_LENGTH = ServerStorageIdentity.MAX_NODE_IDENTITY_LENGTH;
    public static final int MIN_LOD_DISTANCE_CHUNKS = 1;
    public static final int MAX_LOD_DISTANCE_CHUNKS = VSSConstants.MAX_CLIENT_LOD_DISTANCE_CHUNKS;
    public static final int BYTES_PER_MIB = 1024 * 1024;
    public static final int MIN_TOTAL_BANDWIDTH_BYTES_PER_SECOND = 62_500;
    public static final int MAX_TOTAL_BANDWIDTH_BYTES_PER_SECOND = 100_000 * 125;
    public static final int MIN_TOTAL_BANDWIDTH_KBPS = bytesToKbpsCeil(MIN_TOTAL_BANDWIDTH_BYTES_PER_SECOND);
    public static final int MAX_TOTAL_BANDWIDTH_KBPS = 100_000;
    public static final int KBPS_PER_MBPS = 1000;
    public static final int MIN_SEND_QUEUE_LIMIT_PER_PLAYER = 1;
    public static final int MAX_SEND_QUEUE_LIMIT_PER_PLAYER = 8192;
    public static final int MIN_SEND_QUEUE_BYTES_PER_PLAYER = 4 * BYTES_PER_MIB;
    public static final int MAX_SEND_QUEUE_BYTES_PER_PLAYER = 128 * BYTES_PER_MIB;
    public static final int DEFAULT_DISK_READER_THREADS = 4;
    public static final int MIN_DISK_READER_THREADS = 1;
    public static final int MAX_DISK_READER_THREADS = 16;
    public static final int MIN_DIRTY_BROADCAST_INTERVAL_TICKS = 1;
    public static final int MAX_DIRTY_BROADCAST_INTERVAL_TICKS = 600;
    private static final int MID = 1, FAR = 2, DISTANT = 4;
    private static final String DISABLED_BANDS_HELP = "旧版限速为 0 的已有 LOD 同步档仍关闭，位值相加：中距 (mid)=1、远距 (far)=2、超远 (distant)=4。"
            + "停服后删除 legacyDisabledSyncBands 或将其设为 0，重启即可恢复所有档。";
    public static final int MIN_GENERATION_LIMIT = 1;
    public static final int MAX_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER = 128;
    public static final int MAX_GENERATION_CONCURRENCY_LIMIT_GLOBAL = 1024;
    private static final int OLD_DEFAULT_BYTES_PER_SECOND_LIMIT_PER_PLAYER = 0x1400000;
    private static final int OLD_DEFAULT_SEND_QUEUE_LIMIT_PER_PLAYER = 4000;
    private static final int OLD_DEFAULT_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER = 16;
    private static final int OLD_DEFAULT_GENERATION_CONCURRENCY_LIMIT_GLOBAL = 32;
    private static final int CONSERVATIVE_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER = 4;
    private static final int CONSERVATIVE_GENERATION_CONCURRENCY_LIMIT_GLOBAL = 8;
    private static final int PREVIOUS_DEFAULT_BYTES_PER_SECOND_LIMIT_PER_PLAYER = 4 * BYTES_PER_MIB;
    private static final int PREVIOUS_DEFAULT_GENERATION_CONCURRENCY_LIMIT_GLOBAL = 24;
    private static final int DEFAULT_TOTAL_BANDWIDTH_KBPS = 8 * KBPS_PER_MBPS;
    private static final int DEFAULT_TOTAL_BANDWIDTH_BYTES_PER_SECOND = kbpsToBytesPerSecond(DEFAULT_TOTAL_BANDWIDTH_KBPS);
    private static final int DEFAULT_SEND_QUEUE_LIMIT_PER_PLAYER = 1024;
    private static final int DEFAULT_SEND_QUEUE_BYTES_PER_PLAYER = 32 * BYTES_PER_MIB;
    private static final int LOW_BANDWIDTH_DEFAULT_KBPS_PER_PLAYER = 500;
    private static final int LOW_BANDWIDTH_DEFAULT_BYTES_PER_SECOND_PER_PLAYER = kbpsToBytesPerSecond(LOW_BANDWIDTH_DEFAULT_KBPS_PER_PLAYER);
    private static final int LOW_BANDWIDTH_DEFAULT_SEND_QUEUE_LIMIT_PER_PLAYER = 512;
    private static final int LOW_BANDWIDTH_DEFAULT_SEND_QUEUE_BYTES_PER_PLAYER = 8 * BYTES_PER_MIB;
    private static final Map<String, String> CONFIG_HELP = createConfigHelp();
    public static final VSSServerConfig CONFIG = load(VSSServerConfig.class, FILE_NAME);

    public String configVersion;
    public String serverIdentity = "";
    public boolean sharedWorld = true;
    public String nodeIdentity = "";
    @Deprecated
    @SerializedName("memorySafeDefaultsApplied")
    private Boolean legacyMemorySafeDefaultsApplied;
    @Deprecated
    @SerializedName("generationThroughputDefaultsApplied")
    private Boolean legacyGenerationThroughputDefaultsApplied;
    @Deprecated
    @SerializedName("bandwidthAndGlobalGenerationDefaultsApplied")
    private Boolean legacyBandwidthAndGlobalGenerationDefaultsApplied;
    @Deprecated
    @SerializedName("memoryOptimizedDefaultsApplied")
    private Boolean legacyMemoryOptimizedDefaultsApplied;
    @Deprecated
    @SerializedName("lowBandwidthDefaultsApplied")
    private Boolean legacyLowBandwidthDefaultsApplied;
    @Deprecated
    @SerializedName("storageThroughputDefaultsApplied")
    private Boolean legacyStorageThroughputDefaultsApplied;
    @Deprecated
    @SerializedName("bandwidthDecoupledDefaultsApplied")
    private Boolean legacyBandwidthDecoupledDefaultsApplied;
    public boolean enabled = true;
    public boolean debugLogging = false;
    public int lodDistanceChunks = 128;
    public int totalBandwidthBytesPerSecond = DEFAULT_TOTAL_BANDWIDTH_BYTES_PER_SECOND;
    public int sendPacketsPerTick = 64;
    @Deprecated
    @SerializedName("bytesPerSecondLimitPerPlayer")
    private Integer legacyBytesPerSecondLimitPerPlayer;
    @Deprecated
    private Integer bandwidthLimitKbpsPerPlayer;
    public int sendQueueLimitPerPlayer = DEFAULT_SEND_QUEUE_LIMIT_PER_PLAYER;
    public int sendQueueBytesLimitPerPlayer = DEFAULT_SEND_QUEUE_BYTES_PER_PLAYER;
    public int diskReaderThreads = DEFAULT_DISK_READER_THREADS;
    public int diskReadQueueLimit = 4096;
    public int diskReadTimeoutMillis = 1000;
    public int maxConcurrentNbtReads = 2;
    public int nbtReadQueueLimit = 256;
    public boolean enableChunkNbtColumnSync = true;
    public boolean sableFlightCruise = false;
    public boolean sableFlightSkip = false;
    // Missing real chunks only; existing-column sync and dirty refresh stay enabled.
    public boolean enableChunkGeneration = true;
    // Read once: missing and explicit zero have different meanings in older files.
    private Integer nearSyncRateLimitPerTick;
    private Integer midSyncRateLimitPerTick;
    private Integer farSyncRateLimitPerTick;
    private Integer distantSyncRateLimitPerTick;
    private Integer legacyDisabledSyncBands;
    /** Integrated-server real chunk generation; prediction keeps its own budget. */
    public int singleplayerGenerationConcurrencyLimit = 2;
    public int singleplayerGenerationRadiusChunks = VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS;
    public int multiplayerGenerationRadiusChunks = VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS;
    public int generationConcurrencyLimitPerPlayer = 4;
    public int generationConcurrencyLimitGlobal = 32;
    /** Optional automatic-work admission limits; explicit chunky jobs are exempt. */
    public int generationSnapshotsPerTickLimit = 0;
    public int generationSnapshotBudgetMillis = 0;
    public int generationPauseAboveMspt = 0;
    /** Outstanding chunky columns across the whole pipeline; zero means unlimited. */
    public volatile int chunkyQueueLimit = 0;
    public int generationPackingThreads = 0;
    public int generationPackingQueueMaxMiB = 64;
    public int generationCompletionBudgetMillis = 4;
    @Deprecated
    public transient int dirtyBroadcastIntervalSeconds = 2;
    public int dirtyBroadcastIntervalTicks = 10;
    public boolean dirtyVersionCacheEnabled = true;
    public int dirtyVersionCacheMaxEntries = 100000;
    public int dirtyVersionCacheRetentionSeconds = 43200;
    public boolean farDynamicSyncEnabled = true;
    public int farDynamicDistanceChunks = 128;
    public double farDynamicBandwidthMbps = 1.0;
    public boolean farVehicleSyncEnabled = true;
    public boolean farUnoccupiedVehicleSync = true;
    public int farVehicleMaxVisible = 64;
    public boolean farVehicleInterpolation = true;
    public boolean farSuperbWarfareSyncEnabled = true;
    public boolean farProjectileSyncEnabled = true;
    public boolean farBulletSyncEnabled = false;
    public boolean farMissileSyncEnabled = true;
    public int farProjectileMaxVisible = 128;
    public boolean farSableSyncEnabled = true;
    public int farSableMaxVisible = 16;
    public boolean farExplosionSyncEnabled = true;
    public double farExplosionMinRadius = 2.0;
    public int farExplosionMaxVisible = 32;
    public boolean farExplosionSmokeEnabled = true;
    public boolean farTerrainDamagePriority = true;
    public int farTerrainDamageMergeTicks = 6;
    public boolean farPlayerSyncEnabled = true;
    public int farPlayerSyncIntervalTicks = 10;
    public boolean enableColumnCache = true;
    public int columnCacheMaxEntries = 4096;
    public int columnCacheMaxBytes = 32 * BYTES_PER_MIB;
    public int preloadCacheMaxPercent = 25;
    public boolean enablePersistentColumnCache = true;
    public boolean enableNetworkColumnCompression = true;
    /** Send the VSS worldgen profile used by the client-side prediction sampler. */
    @SerializedName("enablePredictionSync")
    public boolean enablePredictionSync = true;
    public volatile boolean enableTerrainHints = true;
    public boolean playerFlightSkip = true;
    public boolean enableMissingTerrainHints = true;
    public int persistentColumnCacheMaxMiB = 10240;
    public int persistentColumnCacheRetentionDays = 7;
    // Read only during migration. The schema version now records completion.
    private Boolean pregenCacheDefaultsApplied;
    private transient boolean generationNotice;

    public int persistentColumnCacheMaxEntries = 2500000;
    public int persistentColumnCacheWriteQueueLimit = 128;
    public int persistentColumnInvalidationBatchSize = 2048;

    @Override
    protected String getFileName() {
        return FILE_NAME;
    }

    @Override
    protected Map<String, String> getConfigHelp() {
        if (disabledSyncBands() == 0) return CONFIG_HELP;
        var help = new LinkedHashMap<>(CONFIG_HELP);
        help.put("legacyDisabledSyncBands", DISABLED_BANDS_HELP);
        return help;
    }

    private static Map<String, String> createConfigHelp() {
        Map<String, String> help = new LinkedHashMap<>();
        help.put("configVersion", "配置结构版本，升级时自动迁移；当前版本 " + CURRENT_CONFIG_VERSION + "，请勿手动修改。");
        help.put("enabled", "是否启用服务端 VSS LOD 同步；默认 true。");
        help.put("debugLogging", "是否输出 VSS 调试日志；默认 false。");
        help.put("lodDistanceChunks", "服务端 LOD 半径，单位区块；默认 128；范围 1-" + MAX_LOD_DISTANCE_CHUNKS + "。");
        help.put("totalBandwidthBytesPerSecond", "全服共享的 LOD 总发送带宽，单位 B/s；默认 1000000（8 Mbps）；范围 "
                + MIN_TOTAL_BANDWIDTH_BYTES_PER_SECOND + "-" + MAX_TOTAL_BANDWIDTH_BYTES_PER_SECOND + "（约 0.5-100 Mbps）。");
        help.put("sendQueueLimitPerPlayer", "每名玩家待发送 LOD 列数量上限；默认 1024；范围 "
                + MIN_SEND_QUEUE_LIMIT_PER_PLAYER + "-" + MAX_SEND_QUEUE_LIMIT_PER_PLAYER + "。");
        help.put("sendPacketsPerTick", "全服每 tick 的 LOD 列数据出站包数上限；默认 64；范围 1-4096。不限制入服预测档案初始化。各距离的请求数设置不等于出站包数。");
        help.put("sendQueueBytesLimitPerPlayer", "每名玩家待发送 LOD 数据内存上限，单位字节；默认 16 MiB；范围 4-128 MiB。");
        help.put("diskReaderThreads", "持久化缓存和 NBT 读取线程数；默认 4；范围 "
                + MIN_DISK_READER_THREADS + "-" + MAX_DISK_READER_THREADS + "。");
        help.put("diskReadQueueLimit", "磁盘读取任务队列上限；默认 4096；范围 1-100000。");
        help.put("diskReadTimeoutMillis", "单次磁盘读取超时，单位毫秒；默认 1000；范围 100-60000。");
        help.put("maxConcurrentNbtReads", "昂贵区块 NBT 读取/转码的最大并发；默认 2；范围 1-16。");
        help.put("nbtReadQueueLimit", "昂贵区块 NBT 读取的有界等待队列；默认 256；范围 0-4096。");
        help.put("enableChunkNbtColumnSync", "是否允许从区块 NBT 读取 LOD；默认 true。");
        help.put("sableFlightSkip", "实验性高空跨区块飞行，默认关闭。可独立启用，优先于 sableFlightCruise。仅支持具备乘员防卸载保护的 Sable 和 VSS 预测。稳定直飞时跳过沿途真实地形，减速、转向或下降时恢复。未加载的建筑、山峰和其他障碍物可能被穿过，抵达新区域时可能停顿。");
        help.put("sableFlightCruise", "实验性高速巡航，默认关闭。仅 1.21.1 的 Sable 乘员在高空直飞且预测可用时缩小真实区块范围，保留机身附近物理区。转向、下降或预测失效时恢复。");
        help.put("enableChunkGeneration", "默认开启。允许生成缺失的真实区块并制作 LOD。关闭后，近场只同步已有区块及其变更，无法生成缺失区块或手动预生成。预测 LOD 仍可用。");
        help.put("singleplayerGenerationConcurrencyLimit", "单人游戏（含开放局域网）每名玩家在途真实区块生成任务数，不是预测线程数；默认 2；范围 1-" + MAX_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER + "。不影响独立服务器或 /vss chunky。");
        String radiusHelp = "默认 " + VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS + " 区块，最大值 " + MAX_LOD_DISTANCE_CHUNKS + " 表示同步距离内不限。";
        help.put("singleplayerGenerationRadiusChunks", "单人玩家和局域网房主的自动生成半径。" + radiusHelp);
        help.put("multiplayerGenerationRadiusChunks", "独立服务器玩家和局域网访客的自动生成半径。" + radiusHelp);
        help.put("generationConcurrencyLimitPerPlayer", "独立服务器每名玩家在途真实区块生成任务数，不是线程数；默认 4；范围 1-" + MAX_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER + "。");
        help.put("generationConcurrencyLimitGlobal", "全服在途生成任务数，不是线程数，也是自动后台调度的上界；默认 32；范围 1-" + MAX_GENERATION_CONCURRENCY_LIMIT_GLOBAL + "。");
        help.put("generationSnapshotsPerTickLimit", "每 tick 自动快照数量上限；默认 0 不额外限制。已加载区块与自动新生成区块共享预算并公平交接；/vss chunky 豁免。");
        help.put("generationSnapshotBudgetMillis", "每 tick 自动快照软时间预算，单位毫秒；默认 0 关闭，不能中断单个快照。为可交接生成结果保留部分余量；/vss chunky 豁免。");
        help.put("generationPauseAboveMspt", "平均 tick 耗时达到此毫秒数时暂停自动新增生成任务；默认 0 关闭。已生成结果继续交接；/vss chunky 豁免。");
        help.put("chunkyQueueLimit", "/vss chunky 尚未完成的区块列队列上限；默认 0 全速，按内存和下游积压自动补位，正数额外限制扫描、生成、打包、保存或导入中的列数。队列满后暂缓领取新位置，完成或最终失败后自动补位；不是线程数或每秒速度，不影响普通自动生成。可用 /vss chunky limit <数量> 或 /vss 预生成 限速 <数量> 在线修改并保存，0 或不限恢复自动补位，无需重启。");
        help.put("generationPackingThreads", "LOD 打包线程数；0 表示自动且最多 4；范围 0-16。");
        help.put("generationPackingQueueMaxMiB", "等待打包的生成快照内存上限；默认 64 MiB；范围 8-512。");
        help.put("generationCompletionBudgetMillis", "每 tick 主线程处理生成完成回调的时间预算；默认 4ms；范围 1-20。");
        help.put("dirtyBroadcastIntervalTicks", "脏列版本广播间隔，单位 tick；默认 10；范围 "
                + MIN_DIRTY_BROADCAST_INTERVAL_TICKS + "-" + MAX_DIRTY_BROADCAST_INTERVAL_TICKS + "。");
        help.put("dirtyVersionCacheEnabled", "是否启用脏列版本缓存；默认 true。");
        help.put("dirtyVersionCacheMaxEntries", "脏列版本缓存最大条目数；默认 100000；范围 1-5000000。");
        help.put("dirtyVersionCacheRetentionSeconds", "脏列版本保留时间，单位秒；默认 43200；范围 60-604800。");
        help.put("farPlayerSyncEnabled", "是否同步超出原版跟踪范围的玩家和载具；默认 true。");
        help.put("farPlayerSyncIntervalTicks", "远处玩家同步间隔，单位 tick；默认 10；范围 1-100。");
        help.put("enableColumnCache", "是否启用内存列缓存；默认 true。");
        help.put("columnCacheMaxEntries", "内存列缓存最大条目数；默认 4096；范围 1-100000。");
        help.put("columnCacheMaxBytes", "内存列缓存最大字节数；默认 32 MiB；范围 1-512 MiB。");
        help.put("preloadCacheMaxPercent", "未被实时请求使用的预加载项最多占缓存比例；默认 25%；范围 0-50。");
        help.put("enablePersistentColumnCache", "是否启用世界持久化 .vcl 缓存；默认 true。");
        help.put("enableNetworkColumnCompression", "是否压缩网络 LOD 数据；默认 true。");
        help.put("enableTerrainHints", "独立服务器地形协同开关，默认 true。用 /vss coop enable 或 disable 切换。关闭后客户端自行计算预览，真实区块同步和生成设置保持不变。启用列过滤时不可用。");
        help.put("playerFlightSkip", "高速飞行跳过沿途区块，默认开启。服务端装有马赫计划时自动让路，其他模组通过原版玩家区块判定暂停加载时也会让路。仅限主世界未骑乘的玩家，需启用地形预测和生成。鞘翅或飞行能力水平速度至少 1.5 格/刻，其他装备需持续平飞至少 2.4 格/刻。预测净空至少 112 格时跳过沿途区块，减速、急转或下降时恢复。可能穿过未加载的建筑，降落前请提前减速。");
        help.put("enableMissingTerrainHints", "空闲时为缺少真实数据的远处主世界预览网格估算高度、水面和生物群系；不读取未知存档、不生成区块。");
        help.put("enablePredictionSync", "是否同步种子和维度生成元数据，让客户端生成远处预测地形；默认 true。");
        help.put("persistentColumnCacheMaxMiB", "持久化列缓存大小，单位 MiB；默认 10240（10 GiB）；范围 64-65536。");
        help.put("persistentColumnCacheRetentionDays", "持久化列缓存自写入起最长保留天数，读取不续期；默认 7；范围 1-7。到期不再读取，后台定期删除。");
        help.put("persistentColumnCacheMaxEntries", "持久化列缓存最大条目数；默认 2500000；范围 1024-10000000。");
        help.put("persistentColumnCacheWriteQueueLimit", "持久化缓存写入队列上限；默认 128；范围 1-10000。");
        help.put("persistentColumnInvalidationBatchSize", "持久化缓存失效处理批量大小；默认 2048；范围 1-" + VSSConstants.MAX_DIRTY_COLUMN_POSITIONS + "。");
        help.put("serverIdentity", "Stable 8-character server code. Copy the same value to every node that shares one world.");
        help.put("sharedWorld", "When true, nodes with the same serverIdentity share one client Voxy cache. Default: true.");
        help.put("nodeIdentity", "Node code used only when sharedWorld is false. Leave empty to generate one automatically.");
        return help;
    }

    public int effectiveColumnSyncDistanceChunks() {
        return Math.min(lodDistanceChunks, VSSConstants.MAX_CLIENT_LOD_DISTANCE_CHUNKS);
    }

    public int automaticGenerationPackingThreads() {
        if (generationPackingThreads > 0) {
            return Math.min(generationPackingThreads, generationConcurrencyLimitGlobal);
        }
        return AutomaticGenerationSettings.packingThreads(availableProcessors(), generationConcurrencyLimitGlobal);
    }

    public int effectiveGenerationConcurrencyLimitPerPlayer(boolean integrated) {
        return integrated ? singleplayerGenerationConcurrencyLimit : generationConcurrencyLimitPerPlayer;
    }

    public static boolean usesMultiplayerRadius(net.minecraft.server.MinecraftServer server,
                                                net.minecraft.server.level.ServerPlayer player) {
        return server.isDedicatedServer() || !server.isSingleplayerOwner(player.getGameProfile());
    }

    public int generationRadiusChunks(boolean multiplayer) {
        return multiplayer ? multiplayerGenerationRadiusChunks : singleplayerGenerationRadiusChunks;
    }

    public int generationRadiusChunks(net.minecraft.server.MinecraftServer server, net.minecraft.server.level.ServerPlayer player) {
        return generationRadiusChunks(usesMultiplayerRadius(server, player));
    }

    public int automaticGenerationStartsPerTick() {
        return AutomaticGenerationSettings.startsPerTick(availableProcessors(), generationConcurrencyLimitGlobal);
    }

    public int automaticGenerationCompletionsPerTick() {
        return AutomaticGenerationSettings.completionsPerTick(availableProcessors(), generationConcurrencyLimitGlobal);
    }

    public int automaticGenerationPackingQueueLimit() {
        return AutomaticGenerationSettings.packingQueueLimit(availableProcessors(), generationConcurrencyLimitGlobal);
    }

    public int automaticGenerationTimeoutSeconds() {
        return AutomaticGenerationSettings.TIMEOUT_SECONDS;
    }

    private static int availableProcessors() {
        return Math.max(1, Runtime.getRuntime().availableProcessors());
    }

    @Override
    protected void validate() {
        migrateLegacyBandwidthIfNeeded();
        migrateConfigVersion();
        normalizeStorageIdentity();
        lodDistanceChunks = clamp(lodDistanceChunks, MIN_LOD_DISTANCE_CHUNKS, MAX_LOD_DISTANCE_CHUNKS);
        totalBandwidthBytesPerSecond = clamp(totalBandwidthBytesPerSecond, MIN_TOTAL_BANDWIDTH_BYTES_PER_SECOND, MAX_TOTAL_BANDWIDTH_BYTES_PER_SECOND);
        sendQueueLimitPerPlayer = clamp(sendQueueLimitPerPlayer, MIN_SEND_QUEUE_LIMIT_PER_PLAYER, MAX_SEND_QUEUE_LIMIT_PER_PLAYER);
        sendPacketsPerTick = clamp(sendPacketsPerTick, 1, 4096);
        sendQueueBytesLimitPerPlayer = clamp(sendQueueBytesLimitPerPlayer, MIN_SEND_QUEUE_BYTES_PER_PLAYER, MAX_SEND_QUEUE_BYTES_PER_PLAYER);
        diskReaderThreads = clamp(diskReaderThreads, MIN_DISK_READER_THREADS, MAX_DISK_READER_THREADS);
        diskReadQueueLimit = clamp(diskReadQueueLimit, 1, 100000);
        diskReadTimeoutMillis = clamp(diskReadTimeoutMillis, 100, 60000);
        maxConcurrentNbtReads = clamp(maxConcurrentNbtReads, 1, MAX_DISK_READER_THREADS);
        nbtReadQueueLimit = clamp(nbtReadQueueLimit, 0, 4096);
        migrateSyncRateLimits();
        singleplayerGenerationConcurrencyLimit = clamp(singleplayerGenerationConcurrencyLimit, MIN_GENERATION_LIMIT, MAX_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER);
        singleplayerGenerationRadiusChunks = clamp(singleplayerGenerationRadiusChunks, VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS, MAX_LOD_DISTANCE_CHUNKS);
        multiplayerGenerationRadiusChunks = clamp(multiplayerGenerationRadiusChunks, VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS, MAX_LOD_DISTANCE_CHUNKS);
        generationConcurrencyLimitPerPlayer = clamp(generationConcurrencyLimitPerPlayer, MIN_GENERATION_LIMIT, MAX_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER);
        generationConcurrencyLimitGlobal = clamp(generationConcurrencyLimitGlobal, MIN_GENERATION_LIMIT, MAX_GENERATION_CONCURRENCY_LIMIT_GLOBAL);
        generationSnapshotsPerTickLimit = clamp(generationSnapshotsPerTickLimit, 0, 128);
        generationSnapshotBudgetMillis = clamp(generationSnapshotBudgetMillis, 0, 50);
        generationPauseAboveMspt = clamp(generationPauseAboveMspt, 0, 1000);
        chunkyQueueLimit = Math.max(0, chunkyQueueLimit);
        generationPackingThreads = clamp(generationPackingThreads, 0, 16);
        generationPackingQueueMaxMiB = clamp(generationPackingQueueMaxMiB, 8, 512);
        generationCompletionBudgetMillis = clamp(generationCompletionBudgetMillis, 1, 20);
        dirtyBroadcastIntervalTicks = clamp(dirtyBroadcastIntervalTicks, MIN_DIRTY_BROADCAST_INTERVAL_TICKS, MAX_DIRTY_BROADCAST_INTERVAL_TICKS);
        dirtyVersionCacheMaxEntries = clamp(dirtyVersionCacheMaxEntries, 1, 5000000);
        dirtyVersionCacheRetentionSeconds = clamp(dirtyVersionCacheRetentionSeconds, 60, 604800);
        farDynamicDistanceChunks = clamp(farDynamicDistanceChunks, 1, 512);
        farDynamicBandwidthMbps = Double.isFinite(farDynamicBandwidthMbps) ? Math.max(0.01, Math.min(16, farDynamicBandwidthMbps)) : 1;
        farExplosionMinRadius = Double.isFinite(farExplosionMinRadius) ? Math.max(0, Math.min(128, farExplosionMinRadius)) : 2;
        farVehicleMaxVisible = clamp(farVehicleMaxVisible, 1, 128);
        farProjectileMaxVisible = clamp(farProjectileMaxVisible, 1, 256);
        farExplosionMaxVisible = clamp(farExplosionMaxVisible, 1, 64);
        farSableMaxVisible = clamp(farSableMaxVisible, 1, 32);
        farTerrainDamageMergeTicks = clamp(farTerrainDamageMergeTicks, 1, 40);
        farPlayerSyncIntervalTicks = clamp(farPlayerSyncIntervalTicks, 1, 100);
        columnCacheMaxEntries = clamp(columnCacheMaxEntries, 1, 100000);
        columnCacheMaxBytes = clamp(columnCacheMaxBytes, 1 * BYTES_PER_MIB, 512 * BYTES_PER_MIB);
        preloadCacheMaxPercent = clamp(preloadCacheMaxPercent, 0, 50);
        persistentColumnCacheRetentionDays = clamp(persistentColumnCacheRetentionDays, 1, 7);
        persistentColumnCacheMaxMiB = clamp(persistentColumnCacheMaxMiB, 64, 65536);
        persistentColumnCacheMaxEntries = clamp(persistentColumnCacheMaxEntries, 1024, 10000000);
        persistentColumnCacheWriteQueueLimit = clamp(persistentColumnCacheWriteQueueLimit, 1, 10000);
        persistentColumnInvalidationBatchSize = clamp(persistentColumnInvalidationBatchSize, 1, VSSConstants.MAX_DIRTY_COLUMN_POSITIONS);
    }

    public String storageIdentity() {
        ServerStorageIdentity identity = ServerStorageIdentity.create(serverIdentity, sharedWorld, nodeIdentity);
        return identity == null ? serverIdentity : identity.cacheKey();
    }

    private void normalizeStorageIdentity() {
        String normalizedServerIdentity = ServerStorageIdentity.normalizeServerIdentity(serverIdentity);
        serverIdentity = normalizedServerIdentity == null
                ? ServerStorageIdentity.generateIdentity()
                : normalizedServerIdentity;

        nodeIdentity = ServerStorageIdentity.normalizeNodeIdentity(nodeIdentity);
        if (!sharedWorld && nodeIdentity.isEmpty()) {
            nodeIdentity = ServerStorageIdentity.generateIdentity().toLowerCase(Locale.ROOT);
        }
    }

    public boolean takeGenerationNotice() {
        boolean show = generationNotice && !enableChunkGeneration;
        generationNotice = false;
        return show;
    }

    /** Disabled existing-LOD bands: mid=1, far=2, distant=4. Near zero meant unlimited. */
    public int disabledSyncBands() {
        if (legacyDisabledSyncBands == null || legacyDisabledSyncBands < 0) return 0;
        return legacyDisabledSyncBands & (MID | FAR | DISTANT);
    }

    // Detect by field presence, independently of the versioned bandwidth and cache migrations.
    private void migrateSyncRateLimits() {
        int migrated = 0;
        if (midSyncRateLimitPerTick != null && midSyncRateLimitPerTick == 0) migrated |= MID;
        if (farSyncRateLimitPerTick != null && farSyncRateLimitPerTick == 0) migrated |= FAR;
        if (distantSyncRateLimitPerTick != null && distantSyncRateLimitPerTick == 0) migrated |= DISTANT;
        int disabled = disabledSyncBands() | migrated;
        legacyDisabledSyncBands = disabled == 0 ? null : disabled;
        if (migrated != 0) {
            VSSLogger.warn(FILE_NAME + ": legacyDisabledSyncBands=" + disabled + "。" + DISABLED_BANDS_HELP);
        }
        if (positive(nearSyncRateLimitPerTick) || positive(midSyncRateLimitPerTick)
                || positive(farSyncRateLimitPerTick) || positive(distantSyncRateLimitPerTick)) {
            VSSLogger.info(FILE_NAME + ": 已移除分档请求限速，旧的正数 SyncRateLimitPerTick 不再生效，改由系统自动调度。"
                    + "如需限制全服发送带宽，请设置 totalBandwidthBytesPerSecond。");
        }
        nearSyncRateLimitPerTick = midSyncRateLimitPerTick = farSyncRateLimitPerTick = distantSyncRateLimitPerTick = null;
    }

    private static boolean positive(Integer value) {
        return value != null && value > 0;
    }

    private void migrateConfigVersion() {
        if (!CURRENT_CONFIG_VERSION.equals(configVersion) && !enableChunkGeneration) {
            generationNotice = true;
            VSSLogger.info("VSS retained enableChunkGeneration=false. To generate missing chunks, use /vss generation enable.");
        }
        // v0.2.13 already applied the bandwidth and worker migrations.
        if (!CURRENT_CONFIG_VERSION.equals(configVersion) && !"v0.2.13".equals(configVersion)) {
            applyMemorySafeDefaultMigration();
            applyGenerationThroughputDefaultMigration();
            applyBandwidthAndGlobalGenerationDefaultMigration();
            applyMemoryOptimizedDefaults();
            applyLowBandwidthDefaults();
            applyStorageThroughputDefaults();
            applyBandwidthDecoupledDefaults();
        }
        if (!CURRENT_CONFIG_VERSION.equals(configVersion) && !Boolean.TRUE.equals(pregenCacheDefaultsApplied)) {
            if (persistentColumnCacheMaxMiB == 1024) persistentColumnCacheMaxMiB = 10240;
            if (persistentColumnCacheMaxEntries == 250000) persistentColumnCacheMaxEntries = 2500000;
        }
        configVersion = CURRENT_CONFIG_VERSION;
        pregenCacheDefaultsApplied = null;
        clearLegacyMigrationState();
    }

    private void clearLegacyMigrationState() {
        legacyMemorySafeDefaultsApplied = null;
        legacyGenerationThroughputDefaultsApplied = null;
        legacyBandwidthAndGlobalGenerationDefaultsApplied = null;
        legacyMemoryOptimizedDefaultsApplied = null;
        legacyLowBandwidthDefaultsApplied = null;
        legacyStorageThroughputDefaultsApplied = null;
        legacyBandwidthDecoupledDefaultsApplied = null;
    }

    private void applyMemorySafeDefaultMigration() {
        if (Boolean.TRUE.equals(legacyMemorySafeDefaultsApplied)) {
            return;
        }
        if (bandwidthEqualsBytes(OLD_DEFAULT_BYTES_PER_SECOND_LIMIT_PER_PLAYER)) {
            setTotalBandwidthBytesUnchecked(PREVIOUS_DEFAULT_BYTES_PER_SECOND_LIMIT_PER_PLAYER);
        }
        if (sendQueueLimitPerPlayer == OLD_DEFAULT_SEND_QUEUE_LIMIT_PER_PLAYER) {
            sendQueueLimitPerPlayer = 1000;
        }
        if (generationConcurrencyLimitPerPlayer == OLD_DEFAULT_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER) {
            generationConcurrencyLimitPerPlayer = 4;
        }
        if (generationConcurrencyLimitGlobal == OLD_DEFAULT_GENERATION_CONCURRENCY_LIMIT_GLOBAL) {
            generationConcurrencyLimitGlobal = 8;
        }
    }

    private void applyGenerationThroughputDefaultMigration() {
        if (Boolean.TRUE.equals(legacyGenerationThroughputDefaultsApplied)) {
            return;
        }
        if (generationConcurrencyLimitPerPlayer == CONSERVATIVE_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER) {
            generationConcurrencyLimitPerPlayer = 8;
        }
        if (generationConcurrencyLimitGlobal == CONSERVATIVE_GENERATION_CONCURRENCY_LIMIT_GLOBAL) {
            generationConcurrencyLimitGlobal = PREVIOUS_DEFAULT_GENERATION_CONCURRENCY_LIMIT_GLOBAL;
        }
    }

    private void applyBandwidthAndGlobalGenerationDefaultMigration() {
        if (Boolean.TRUE.equals(legacyBandwidthAndGlobalGenerationDefaultsApplied)) {
            return;
        }
        if (bandwidthEqualsBytes(PREVIOUS_DEFAULT_BYTES_PER_SECOND_LIMIT_PER_PLAYER)) {
            setTotalBandwidthBytesUnchecked(3 * BYTES_PER_MIB);
        }
        if (generationConcurrencyLimitGlobal == PREVIOUS_DEFAULT_GENERATION_CONCURRENCY_LIMIT_GLOBAL) {
            generationConcurrencyLimitGlobal = 128;
        }
    }

    private void applyMemoryOptimizedDefaults() {
        if (Boolean.TRUE.equals(legacyMemoryOptimizedDefaultsApplied)) {
            return;
        }
        // Lower the default LOD distance for memory-optimized installs.
        if (lodDistanceChunks == 256) {
            lodDistanceChunks = 128;
        }
        // Lower bandwidth pressure for memory-optimized installs.
        if (bandwidthEqualsBytes(3 * BYTES_PER_MIB)) {
            setTotalBandwidthBytesUnchecked(2 * BYTES_PER_MIB);
        }
        // Reduce the send queue size.
        if (sendQueueLimitPerPlayer == 1000) {
            sendQueueLimitPerPlayer = 500;
        }
        if (sendQueueBytesLimitPerPlayer == 32 * BYTES_PER_MIB) {
            sendQueueBytesLimitPerPlayer = 16 * BYTES_PER_MIB;
        }
        // 闄嶄綆鍚屾骞跺彂
        // 澶у箙闄嶄綆鐢熸垚骞跺彂锛岃繖鏄渶澶х殑鍐呭瓨娑堣€楁簮
        if (generationConcurrencyLimitPerPlayer == 8) {
            generationConcurrencyLimitPerPlayer = 4;
        }
        if (generationConcurrencyLimitGlobal == 128) {
            generationConcurrencyLimitGlobal = 32;
        }
        // 闄嶄綆缂撳瓨澶у皬
        if (columnCacheMaxEntries == 8192) {
            columnCacheMaxEntries = 4096;
        }
        if (columnCacheMaxBytes == 64 * BYTES_PER_MIB) {
            columnCacheMaxBytes = 32 * BYTES_PER_MIB;
        }
        if (persistentColumnCacheMaxMiB == 2048) {
            persistentColumnCacheMaxMiB = 1024;
        }
        if (persistentColumnCacheMaxEntries == 500000) {
            persistentColumnCacheMaxEntries = 250000;
        }
        if (persistentColumnCacheWriteQueueLimit == 256) {
            persistentColumnCacheWriteQueueLimit = 128;
        }
        if (dirtyVersionCacheMaxEntries == 200000) {
            dirtyVersionCacheMaxEntries = 100000;
        }
        // 鍚敤缃戠粶鍘嬬缉鍑忓皯甯﹀鍗犵敤
        if (!enableNetworkColumnCompression) {
            enableNetworkColumnCompression = true;
        }
        // Increase broadcast intervals to reduce frequent updates.
        if (dirtyBroadcastIntervalTicks == 5) {
            dirtyBroadcastIntervalTicks = 10;
        }
        if (farPlayerSyncIntervalTicks == 5) {
            farPlayerSyncIntervalTicks = 10;
        }
    }

    private void applyLowBandwidthDefaults() {
        if (Boolean.TRUE.equals(legacyLowBandwidthDefaultsApplied)) {
            return;
        }
    }

    private void applyStorageThroughputDefaults() {
        if (Boolean.TRUE.equals(legacyStorageThroughputDefaultsApplied)) {
            return;
        }
        if (diskReaderThreads == 1) {
            diskReaderThreads = DEFAULT_DISK_READER_THREADS;
        }
    }

    private void applyBandwidthDecoupledDefaults() {
        if (Boolean.TRUE.equals(legacyBandwidthDecoupledDefaultsApplied)) {
            return;
        }
        if (bandwidthEqualsBytes(LOW_BANDWIDTH_DEFAULT_BYTES_PER_SECOND_PER_PLAYER)) {
            setTotalBandwidthBytesUnchecked(DEFAULT_TOTAL_BANDWIDTH_BYTES_PER_SECOND);
        }
        if (sendQueueLimitPerPlayer == LOW_BANDWIDTH_DEFAULT_SEND_QUEUE_LIMIT_PER_PLAYER) {
            sendQueueLimitPerPlayer = DEFAULT_SEND_QUEUE_LIMIT_PER_PLAYER;
        }
        if (sendQueueBytesLimitPerPlayer == LOW_BANDWIDTH_DEFAULT_SEND_QUEUE_BYTES_PER_PLAYER) {
            sendQueueBytesLimitPerPlayer = DEFAULT_SEND_QUEUE_BYTES_PER_PLAYER;
        }
    }

    public void normalizeAndSave() {
        validate();
        save();
    }

    public void setPersistentCacheGiB(int gib) {
        if (gib < 1 || gib > 64) throw new IllegalArgumentException("Disk cache must be 1-64 GiB");
        persistentColumnCacheMaxMiB = gib * 1024;
        persistentColumnCacheMaxEntries = Math.min(10000000, Math.max(persistentColumnCacheMaxEntries, gib * 250000));
        if (!CURRENT_CONFIG_VERSION.equals(configVersion)) pregenCacheDefaultsApplied = true;
        save();
    }

    public void setTotalBandwidthBytes(int bytesPerSecond) {
        totalBandwidthBytesPerSecond = bytesPerSecond;
        normalizeAndSave();
    }

    public void setTotalBandwidthMiB(int mibPerSecond) {
        setTotalBandwidthBytes(Math.multiplyExact(mibPerSecond, BYTES_PER_MIB));
    }

    public void setTotalBandwidthKbps(int kbps) {
        setTotalBandwidthKbpsUnsaved(kbps);
        normalizeAndSave();
    }

    public void setTotalBandwidthKbpsUnsaved(int kbps) {
        totalBandwidthBytesPerSecond = kbpsToBytesPerSecond(clamp(kbps, MIN_TOTAL_BANDWIDTH_KBPS, MAX_TOTAL_BANDWIDTH_KBPS));
    }

    public int totalBandwidthBytesPerSecond() {
        return totalBandwidthBytesPerSecond;
    }

    public int getTotalBandwidthKbpsRounded() {
        return bytesToKbpsCeil(totalBandwidthBytesPerSecond);
    }

    public int getSendQueueBytesMiBRounded() {
        return Math.max(1, Math.round(sendQueueBytesLimitPerPlayer / (float) BYTES_PER_MIB));
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private void migrateLegacyBandwidthIfNeeded() {
        if (legacyBytesPerSecondLimitPerPlayer != null || bandwidthLimitKbpsPerPlayer != null) {
            // The old fields were per-player limits; they cannot be carried over to the shared total limit.
            totalBandwidthBytesPerSecond = DEFAULT_TOTAL_BANDWIDTH_BYTES_PER_SECOND;
        }
        legacyBytesPerSecondLimitPerPlayer = null;
        bandwidthLimitKbpsPerPlayer = null;
    }

    private static int bytesToKbpsCeil(int bytesPerSecond) {
        return Math.toIntExact(((long) bytesPerSecond * 8L + 999L) / 1000L);
    }

    private boolean bandwidthEqualsBytes(int bytesPerSecond) {
        return totalBandwidthBytesPerSecond == bytesPerSecond;
    }

    private void setTotalBandwidthBytesUnchecked(int bytesPerSecond) {
        totalBandwidthBytesPerSecond = clamp(
                bytesPerSecond,
                MIN_TOTAL_BANDWIDTH_BYTES_PER_SECOND,
                MAX_TOTAL_BANDWIDTH_BYTES_PER_SECOND);
    }

    private static int kbpsToBytesPerSecond(int kbps) {
        return Math.max(1, kbps * 125);
    }
}
