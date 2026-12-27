package dev.xantha.vss.networking.server.command;

import dev.xantha.vss.networking.server.compat.DcSharpConsent;
import com.mojang.brigadier.CommandDispatcher;
import dev.xantha.vss.networking.server.VSSServerNetworking;
import dev.xantha.vss.networking.server.hints.TerrainHintService;
import dev.xantha.vss.networking.server.broadcast.FarPlayerBroadcaster;
import dev.xantha.vss.networking.server.dirty.DirtyColumnBroadcaster;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.xantha.vss.networking.command.VSSCommandHelp;
import dev.xantha.vss.config.VSSServerConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

public final class VSSServerCommands {
    private static LiteralArgumentBuilder<CommandSourceStack> diskCacheCommand(String name) {
        return Commands.literal(name)
                .executes(context -> showDiskCache(context.getSource()))
                .then(Commands.argument("GiB", IntegerArgumentType.integer(1, 64))
                        .executes(context -> setDiskCache(context.getSource(), IntegerArgumentType.getInteger(context, "GiB"))));
    }

    private static int showDiskCache(CommandSourceStack source) {
        var config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.disk_cache.show",
                String.format(java.util.Locale.ROOT, "%.2f", config.persistentColumnCacheMaxMiB / 1024.0),
                config.persistentColumnCacheMaxEntries, config.persistentColumnCacheRetentionDays), false);
        return 1;
    }

    private static int setDiskCache(CommandSourceStack source, int gib) {
        VSSServerConfig.CONFIG.setPersistentCacheGiB(gib);
        source.sendSuccess(() -> Component.translatable("vss.command.disk_cache.saved", gib), true);
        return showDiskCache(source);
    }

    private VSSServerCommands() {
    }

    @SubscribeEvent
    public static void onRegisterCommands(RegisterCommandsEvent event) {
        register(event.getDispatcher());
    }

    static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        DcSharpConsent.register(dispatcher, VSSServerNetworking::retryBlockedGeneration);
        var root = dispatcher.register(Commands.literal("vss")
                .requires(source -> source.hasPermission(2))
                .executes(context -> showHelp(context.getSource()))
                .then(VSSChunkyCommands.build())
                .then(diskCacheCommand("磁盘缓存"))
                .then(diskCacheCommand("disk_cache"))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("dynamic", 0))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("vehicle", 1))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("explosion", 2))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("projectile", 3))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("sable", 4))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("动态", 0))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("载具", 1))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("爆炸", 2))
                .then(dev.xantha.vss.networking.dynamic.DynamicCommands.build("弹道", 3))
                .then(Commands.literal("coop")
                        .executes(context -> showCooperation(context.getSource(), false))
                        .then(Commands.literal("get")
                                .executes(context -> showCooperation(context.getSource(), false)))
                        .then(Commands.literal("enable")
                                .executes(context -> setCooperation(context.getSource(), true)))
                        .then(Commands.literal("disable")
                                .executes(context -> setCooperation(context.getSource(), false))))
                .then(Commands.literal("stats")
                        .executes(context -> showStats(context.getSource())))
                .then(Commands.literal("状态")
                        .executes(context -> showStats(context.getSource())))
                .then(helpCommand("help"))
                .then(helpCommand("帮助"))
                .then(Commands.literal("bandwidth")
                        .executes(context -> showBandwidth(context.getSource()))
                        .then(Commands.literal("get")
                                .executes(context -> showBandwidth(context.getSource())))
                        .then(Commands.literal("set")
                                .then(Commands.argument(
                                                "bytes_per_second",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_TOTAL_BANDWIDTH_BYTES_PER_SECOND,
                                                        VSSServerConfig.MAX_TOTAL_BANDWIDTH_BYTES_PER_SECOND))
                                        .executes(context -> setBandwidthBytes(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "bytes_per_second")))))
                        .then(Commands.literal("set_bytes")
                                .then(Commands.argument(
                                                "bytes_per_second",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_TOTAL_BANDWIDTH_BYTES_PER_SECOND,
                                                        VSSServerConfig.MAX_TOTAL_BANDWIDTH_BYTES_PER_SECOND))
                                        .executes(context -> setBandwidthBytes(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "bytes_per_second")))))
                        .then(Commands.literal("set_kbps")
                                .then(Commands.argument(
                                                "kbps",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_TOTAL_BANDWIDTH_KBPS,
                                                        VSSServerConfig.MAX_TOTAL_BANDWIDTH_KBPS))
                                        .executes(context -> setBandwidthKbps(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "kbps")))))
                        .then(Commands.literal("set_mbps")
                                .then(Commands.argument(
                                                "mbps",
                                                IntegerArgumentType.integer(
                                                        1,
                                                        VSSServerConfig.MAX_TOTAL_BANDWIDTH_KBPS / VSSServerConfig.KBPS_PER_MBPS))
                                        .executes(context -> setBandwidthKbps(
                                                context.getSource(),
                                                Math.multiplyExact(
                                                        IntegerArgumentType.getInteger(context, "mbps"),
                                                        VSSServerConfig.KBPS_PER_MBPS)))))
                        .then(Commands.literal("set_mib")
                                .then(Commands.argument(
                                                "mib_per_second",
                                                IntegerArgumentType.integer(
                                                        1,
                                                        VSSServerConfig.MAX_TOTAL_BANDWIDTH_BYTES_PER_SECOND / VSSServerConfig.BYTES_PER_MIB))
                                        .executes(context -> setBandwidthMiB(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "mib_per_second"))))))
                .then(Commands.literal("带宽")
                        .executes(context -> showBandwidth(context.getSource()))
                        .then(Commands.literal("查看")
                                .executes(context -> showBandwidth(context.getSource())))
                        .then(Commands.literal("设置")
                                .then(Commands.argument(
                                                "kbps",
                                                IntegerArgumentType.integer(
                                                VSSServerConfig.MIN_TOTAL_BANDWIDTH_KBPS,
                                                VSSServerConfig.MAX_TOTAL_BANDWIDTH_KBPS))
                                        .executes(context -> setBandwidthKbps(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "kbps"))))))
                .then(Commands.literal("queue")
                        .executes(context -> showQueue(context.getSource()))
                        .then(Commands.literal("get")
                                .executes(context -> showQueue(context.getSource())))
                        .then(Commands.literal("set_count")
                                .then(Commands.argument("columns", IntegerArgumentType.integer(
                                        VSSServerConfig.MIN_SEND_QUEUE_LIMIT_PER_PLAYER,
                                        VSSServerConfig.MAX_SEND_QUEUE_LIMIT_PER_PLAYER))
                                        .executes(context -> setQueueColumns(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "columns")))))
                        .then(Commands.literal("set_mib")
                                .then(Commands.argument(
                                                "mib",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_SEND_QUEUE_BYTES_PER_PLAYER / VSSServerConfig.BYTES_PER_MIB,
                                                        VSSServerConfig.MAX_SEND_QUEUE_BYTES_PER_PLAYER / VSSServerConfig.BYTES_PER_MIB))
                                        .executes(context -> setQueueMiB(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "mib"))))))
                .then(Commands.literal("队列")
                        .executes(context -> showQueue(context.getSource()))
                        .then(Commands.literal("查看")
                                .executes(context -> showQueue(context.getSource())))
                        .then(Commands.literal("设置数量")
                                .then(Commands.argument("列数", IntegerArgumentType.integer(
                                        VSSServerConfig.MIN_SEND_QUEUE_LIMIT_PER_PLAYER,
                                        VSSServerConfig.MAX_SEND_QUEUE_LIMIT_PER_PLAYER))
                                        .executes(context -> setQueueColumns(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "列数")))))
                        .then(Commands.literal("设置MiB")
                                .then(Commands.argument(
                                                "MiB",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_SEND_QUEUE_BYTES_PER_PLAYER / VSSServerConfig.BYTES_PER_MIB,
                                                        VSSServerConfig.MAX_SEND_QUEUE_BYTES_PER_PLAYER / VSSServerConfig.BYTES_PER_MIB))
                                        .executes(context -> setQueueMiB(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "MiB"))))))
                .then(Commands.literal("distance")
                        .executes(context -> showDistance(context.getSource()))
                        .then(Commands.literal("get")
                                .executes(context -> showDistance(context.getSource())))
                        .then(Commands.literal("set")
                                .then(Commands.argument(
                                                "chunks",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_LOD_DISTANCE_CHUNKS,
                                                        VSSServerConfig.MAX_LOD_DISTANCE_CHUNKS))
                                        .executes(context -> setDistance(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "chunks"))))))
                .then(Commands.literal("距离")
                        .executes(context -> showDistance(context.getSource()))
                        .then(Commands.literal("查看")
                                .executes(context -> showDistance(context.getSource())))
                        .then(Commands.literal("设置")
                                .then(Commands.argument(
                                                "区块",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_LOD_DISTANCE_CHUNKS,
                                                        VSSServerConfig.MAX_LOD_DISTANCE_CHUNKS))
                                        .executes(context -> setDistance(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "区块"))))))
                .then(Commands.literal("farplayers")
                        .executes(context -> showFarPlayers(context.getSource()))
                        .then(Commands.literal("get")
                                .executes(context -> showFarPlayers(context.getSource())))
                        .then(Commands.literal("enable")
                                .executes(context -> setFarPlayersEnabled(context.getSource(), true)))
                        .then(Commands.literal("disable")
                                .executes(context -> setFarPlayersEnabled(context.getSource(), false)))
                        .then(Commands.literal("set_interval")
                                .then(Commands.argument("ticks", IntegerArgumentType.integer(1, 100))
                                        .executes(context -> setFarPlayersInterval(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "ticks"))))))
                .then(Commands.literal("远处玩家")
                        .executes(context -> showFarPlayers(context.getSource()))
                        .then(Commands.literal("查看")
                                .executes(context -> showFarPlayers(context.getSource())))
                        .then(Commands.literal("开启")
                                .executes(context -> setFarPlayersEnabled(context.getSource(), true)))
                        .then(Commands.literal("关闭")
                                .executes(context -> setFarPlayersEnabled(context.getSource(), false)))
                        .then(Commands.literal("设置间隔")
                                .then(Commands.argument("tick", IntegerArgumentType.integer(1, 100))
                                        .executes(context -> setFarPlayersInterval(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "tick"))))))
                .then(Commands.literal("dirty")
                        .executes(context -> showDirtyRefresh(context.getSource()))
                        .then(Commands.literal("get")
                                .executes(context -> showDirtyRefresh(context.getSource())))
                        .then(Commands.literal("set_interval")
                                .then(Commands.argument(
                                                "ticks",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_DIRTY_BROADCAST_INTERVAL_TICKS,
                                                        VSSServerConfig.MAX_DIRTY_BROADCAST_INTERVAL_TICKS))
                                        .executes(context -> setDirtyRefreshInterval(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "ticks"))))))
                .then(Commands.literal("刷新")
                        .executes(context -> showDirtyRefresh(context.getSource()))
                        .then(Commands.literal("查看")
                                .executes(context -> showDirtyRefresh(context.getSource())))
                        .then(Commands.literal("设置间隔")
                                .then(Commands.argument(
                                                "tick",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_DIRTY_BROADCAST_INTERVAL_TICKS,
                                                        VSSServerConfig.MAX_DIRTY_BROADCAST_INTERVAL_TICKS))
                                        .executes(context -> setDirtyRefreshInterval(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "tick"))))))
                .then(Commands.literal("storage")
                        .executes(context -> showStorage(context.getSource()))
                        .then(Commands.literal("get")
                                .executes(context -> showStorage(context.getSource())))
                        .then(Commands.literal("set_disk_readers")
                                .then(Commands.argument(
                                                "threads",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_DISK_READER_THREADS,
                                                        VSSServerConfig.MAX_DISK_READER_THREADS))
                                        .executes(context -> setDiskReaders(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "threads"))))))
                .then(Commands.literal("存储")
                        .executes(context -> showStorage(context.getSource()))
                        .then(Commands.literal("查看")
                                .executes(context -> showStorage(context.getSource())))
                        .then(Commands.literal("设置读盘线程")
                                .then(Commands.argument(
                                                "线程数",
                                                IntegerArgumentType.integer(
                                                        VSSServerConfig.MIN_DISK_READER_THREADS,
                                                        VSSServerConfig.MAX_DISK_READER_THREADS))
                                        .executes(context -> setDiskReaders(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "线程数"))))))
                .then(Commands.literal("generation")
                        .executes(context -> showGeneration(context.getSource()))
                        .then(Commands.literal("get")
                                .executes(context -> showGeneration(context.getSource())))
                        .then(Commands.literal("stats")
                                .executes(context -> showGenerationStats(context.getSource())))
                        .then(Commands.literal("enable")
                                .executes(context -> setGenerationEnabled(context.getSource(), true)))
                        .then(Commands.literal("disable")
                                .executes(context -> setGenerationEnabled(context.getSource(), false)))
                        .then(Commands.literal("set_radius")
                                .requires(source -> !(source.getEntity() instanceof net.minecraft.server.level.ServerPlayer player)
                                        || source.getServer().isDedicatedServer()
                                        || source.getServer().isSingleplayerOwner(player.getGameProfile()))
                                .then(Commands.argument("chunks", IntegerArgumentType.integer(
                                        dev.xantha.vss.common.VSSConstants.NEAR_PRELOAD_RADIUS_CHUNKS,
                                        VSSServerConfig.MAX_LOD_DISTANCE_CHUNKS))
                                        .executes(context -> setGenerationRadius(context.getSource(),
                                                IntegerArgumentType.getInteger(context, "chunks")))))
                        .then(Commands.literal("set_player_concurrency")
                                .then(Commands.argument("limit", IntegerArgumentType.integer(
                                        VSSServerConfig.MIN_GENERATION_LIMIT,
                                        VSSServerConfig.MAX_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER))
                                        .executes(context -> setGenerationPlayerConcurrency(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "limit")))))
                        .then(Commands.literal("set_global_concurrency")
                                .then(Commands.argument("limit", IntegerArgumentType.integer(
                                        VSSServerConfig.MIN_GENERATION_LIMIT,
                                        VSSServerConfig.MAX_GENERATION_CONCURRENCY_LIMIT_GLOBAL))
                                         .executes(context -> setGenerationGlobalConcurrency(
                                                 context.getSource(),
                                                 IntegerArgumentType.getInteger(context, "limit"))))))
                .then(Commands.literal("生成")
                        .executes(context -> showGeneration(context.getSource()))
                        .then(Commands.literal("查看")
                                .executes(context -> showGeneration(context.getSource())))
                        .then(Commands.literal("状态")
                                .executes(context -> showGenerationStats(context.getSource())))
                        .then(Commands.literal("开启")
                                .executes(context -> setGenerationEnabled(context.getSource(), true)))
                        .then(Commands.literal("关闭")
                                .executes(context -> setGenerationEnabled(context.getSource(), false)))
                        .then(Commands.literal("设置每玩家")
                                .then(Commands.argument("数量", IntegerArgumentType.integer(
                                        VSSServerConfig.MIN_GENERATION_LIMIT,
                                        VSSServerConfig.MAX_GENERATION_CONCURRENCY_LIMIT_PER_PLAYER))
                                        .executes(context -> setGenerationPlayerConcurrency(
                                                context.getSource(),
                                                IntegerArgumentType.getInteger(context, "数量")))))
                        .then(Commands.literal("设置全服")
                                .then(Commands.argument("数量", IntegerArgumentType.integer(
                                        VSSServerConfig.MIN_GENERATION_LIMIT,
                                        VSSServerConfig.MAX_GENERATION_CONCURRENCY_LIMIT_GLOBAL))
                                         .executes(context -> setGenerationGlobalConcurrency(
                                                 context.getSource(),
                                                 IntegerArgumentType.getInteger(context, "数量"))))))
                .then(Commands.argument("unknown_command", StringArgumentType.word())
                        .executes(context -> VSSCommandHelp.server(context.getSource(),
                                StringArgumentType.getString(context, "unknown_command")))));
        VSSCommandHelp.serverAliases(root);
    }

    private static LiteralArgumentBuilder<CommandSourceStack> helpCommand(String name) {
        return Commands.literal(name)
                .executes(context -> showHelp(context.getSource()))
                .then(Commands.argument("command", StringArgumentType.greedyString())
                        .suggests((context, builder) -> net.minecraft.commands.SharedSuggestionProvider.suggest(
                                VSSCommandHelp.SERVER_HELP_TOPICS, builder))
                        .executes(context -> VSSCommandHelp.server(context.getSource(),
                                StringArgumentType.getString(context, "command"))));
    }

    private static int showStats(CommandSourceStack source) {
        source.sendSuccess(() -> Component.translatable("vss.command.stats")
                .withStyle(ChatFormatting.GREEN)
                .append(VSSServerNetworking.diagnosticsComponent(source.getServer())), false);
        return 1;
    }

    private static int showHelp(CommandSourceStack source) {
        return VSSCommandHelp.server(source, "");
    }

    private static int showBandwidth(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.bandwidth.show")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.translatable(
                        "vss.command.bandwidth.details",
                        formatBits(config.getTotalBandwidthKbpsRounded()),
                        config.totalBandwidthBytesPerSecond())), false);
        return config.totalBandwidthBytesPerSecond();
    }

    private static int setBandwidthBytes(CommandSourceStack source, int bytesPerSecond) {
        VSSServerConfig.CONFIG.setTotalBandwidthBytes(bytesPerSecond);
        return reportUpdated(source);
    }

    private static int setBandwidthKbps(CommandSourceStack source, int kbps) {
        VSSServerConfig.CONFIG.setTotalBandwidthKbps(kbps);
        return reportUpdated(source);
    }

    private static int setBandwidthMiB(CommandSourceStack source, int mibPerSecond) {
        VSSServerConfig.CONFIG.setTotalBandwidthMiB(mibPerSecond);
        return reportUpdated(source);
    }

    private static int reportUpdated(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        VSSServerNetworking.bumpAndRefreshSessionConfigs(source.getServer());
        source.sendSuccess(() -> Component.translatable("vss.command.bandwidth.saved")
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.translatable("vss.command.bandwidth.saved.details", formatBits(config.getTotalBandwidthKbpsRounded()))), true);
        return config.totalBandwidthBytesPerSecond();
    }

    private static int showQueue(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.queue.show")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.translatable(
                        "vss.command.queue.details",
                        config.sendQueueLimitPerPlayer,
                        formatBytes(config.sendQueueBytesLimitPerPlayer))), false);
        return config.sendQueueLimitPerPlayer;
    }

    private static int setQueueColumns(CommandSourceStack source, int columns) {
        VSSServerConfig.CONFIG.sendQueueLimitPerPlayer = columns;
        VSSServerConfig.CONFIG.normalizeAndSave();
        return reportQueueUpdated(source);
    }

    private static int setQueueMiB(CommandSourceStack source, int mib) {
        VSSServerConfig.CONFIG.sendQueueBytesLimitPerPlayer = Math.multiplyExact(mib, VSSServerConfig.BYTES_PER_MIB);
        VSSServerConfig.CONFIG.normalizeAndSave();
        return reportQueueUpdated(source);
    }

    private static int reportQueueUpdated(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        VSSServerNetworking.bumpAndRefreshSessionConfigs(source.getServer());
        source.sendSuccess(() -> Component.translatable("vss.command.queue.saved")
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.translatable(
                        "vss.command.queue.details",
                        config.sendQueueLimitPerPlayer,
                        formatBytes(config.sendQueueBytesLimitPerPlayer))), true);
        return config.sendQueueLimitPerPlayer;
    }

    private static int showDistance(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.distance.show")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.translatable(
                        "vss.command.distance.details",
                        config.lodDistanceChunks)), false);
        return config.lodDistanceChunks;
    }

    private static int setDistance(CommandSourceStack source, int chunks) {
        VSSServerConfig.CONFIG.lodDistanceChunks = chunks;
        VSSServerConfig.CONFIG.normalizeAndSave();
        VSSServerNetworking.bumpAndRefreshSessionConfigs(source.getServer());
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.distance.saved")
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.translatable(
                        "vss.command.distance.saved.details",
                        config.lodDistanceChunks)), true);
        return config.lodDistanceChunks;
    }

    private static int showFarPlayers(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.far_players.show")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.translatable(
                        "vss.command.far_players.details",
                        config.farPlayerSyncEnabled
                                ? Component.translatable("vss.command.enabled")
                                : Component.translatable("vss.command.disabled"),
                        config.farPlayerSyncIntervalTicks,
                        config.lodDistanceChunks)), false);
        return config.farPlayerSyncEnabled ? 1 : 0;
    }

    private static int setFarPlayersEnabled(CommandSourceStack source, boolean enabled) {
        VSSServerConfig.CONFIG.farPlayerSyncEnabled = enabled;
        VSSServerConfig.CONFIG.normalizeAndSave();
        return reportFarPlayersUpdated(source);
    }

    private static int setFarPlayersInterval(CommandSourceStack source, int ticks) {
        VSSServerConfig.CONFIG.farPlayerSyncIntervalTicks = ticks;
        VSSServerConfig.CONFIG.normalizeAndSave();
        return reportFarPlayersUpdated(source);
    }

    private static int reportFarPlayersUpdated(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.far_players.saved")
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.translatable(
                        "vss.command.far_players.details",
                        config.farPlayerSyncEnabled
                                ? Component.translatable("vss.command.enabled")
                                : Component.translatable("vss.command.disabled"),
                        config.farPlayerSyncIntervalTicks,
                        config.lodDistanceChunks)), true);
        return config.farPlayerSyncEnabled ? 1 : 0;
    }

    private static int showDirtyRefresh(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.dirty.show")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.translatable(
                        "vss.command.dirty.details",
                        config.dirtyBroadcastIntervalTicks,
                        DirtyColumnBroadcaster.diagnosticsComponent())), false);
        return config.dirtyBroadcastIntervalTicks;
    }

    private static int setDirtyRefreshInterval(CommandSourceStack source, int ticks) {
        VSSServerConfig.CONFIG.dirtyBroadcastIntervalTicks = ticks;
        VSSServerConfig.CONFIG.normalizeAndSave();
        return reportDirtyRefreshUpdated(source);
    }

    private static int reportDirtyRefreshUpdated(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.dirty.saved")
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.translatable(
                        "vss.command.dirty.details",
                        config.dirtyBroadcastIntervalTicks,
                        DirtyColumnBroadcaster.diagnosticsComponent())), true);
        return config.dirtyBroadcastIntervalTicks;
    }

    private static int showStorage(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.storage.show")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.translatable(
                        "vss.command.storage.details",
                        config.diskReaderThreads,
                        VSSServerNetworking.storageDiagnostics())), false);
        return config.diskReaderThreads;
    }

    private static int setDiskReaders(CommandSourceStack source, int threads) {
        VSSServerConfig.CONFIG.diskReaderThreads = threads;
        VSSServerConfig.CONFIG.normalizeAndSave();
        VSSServerNetworking.applyRuntimeConfig();
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.storage.saved")
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.translatable(
                        "vss.command.storage.details",
                        config.diskReaderThreads,
                        VSSServerNetworking.storageDiagnostics())), true);
        return config.diskReaderThreads;
    }

    private static int showGeneration(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.translatable("vss.command.generation.show")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.translatable(
                        "vss.command.generation.details",
                        config.enableChunkGeneration
                                ? Component.translatable("vss.command.enabled")
                                : Component.translatable("vss.command.disabled"),
                        config.effectiveGenerationConcurrencyLimitPerPlayer(!source.getServer().isDedicatedServer()),
                        config.generationConcurrencyLimitGlobal,
                        config.automaticGenerationStartsPerTick(),
                        config.automaticGenerationCompletionsPerTick(),
                        config.automaticGenerationPackingThreads(),
                        config.automaticGenerationPackingQueueLimit(),
                        config.automaticGenerationTimeoutSeconds())), false);
        return config.enableChunkGeneration ? 1 : 0;
    }

    private static int showGenerationStats(CommandSourceStack source) {
        source.sendSuccess(() -> Component.translatable("vss.command.generation.stats")
                .withStyle(ChatFormatting.GREEN)
                .append(VSSServerNetworking.generationDiagnosticsComponent()), false);
        return 1;
    }

    private static int setCooperation(CommandSourceStack source, boolean enabled) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        boolean changed = config.enableTerrainHints != enabled;
        if (changed) {
            config.enableTerrainHints = enabled;
            config.normalizeAndSave();
            // Cancel pending hints and renegotiate terrain capabilities for connected clients.
            VSSServerNetworking.bumpAndRefreshSessionConfigs(source.getServer());
        }
        return showCooperation(source, changed);
    }

    private static int showCooperation(CommandSourceStack source, boolean broadcast) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        Component status;
        if (!config.enableTerrainHints) {
            status = Component.translatableWithFallback("vss.command.coop.off", "Terrain cooperation disabled.");
        } else if (!source.getServer().isDedicatedServer() || !TerrainHintService.enabled(config)) {
            status = Component.translatableWithFallback("vss.command.coop.unavailable",
                    "Terrain cooperation enabled but unavailable on this server or with these sync settings.");
        } else if (!config.enableMissingTerrainHints || !config.enableChunkGeneration) {
            status = Component.translatableWithFallback("vss.command.coop.cached",
                    "Terrain cooperation enabled for existing data only.");
        } else {
            status = Component.translatableWithFallback("vss.command.coop.on", "Terrain cooperation enabled.");
        }
        source.sendSuccess(() -> status, broadcast);
        return 1;
    }

    private static int setGenerationEnabled(CommandSourceStack source, boolean enabled) {
        VSSServerConfig.CONFIG.enableChunkGeneration = enabled;
        VSSServerConfig.CONFIG.normalizeAndSave();
        VSSServerNetworking.bumpAndRefreshSessionConfigs(source.getServer());
        source.sendSuccess(() -> Component.translatable("vss.command.generation.toggle")
                .withStyle(ChatFormatting.YELLOW)
                .append(enabled
                        ? Component.translatable("vss.command.enabled")
                        : Component.translatable("vss.command.disabled"))
                .append(Component.translatable("vss.command.generation.synced")), true);
        return enabled ? 1 : 0;
    }

    private static int setGenerationRadius(CommandSourceStack source, int chunks) {
        boolean dedicated = source.getServer().isDedicatedServer();
        if (dedicated) VSSServerConfig.CONFIG.multiplayerGenerationRadiusChunks = chunks;
        else VSSServerConfig.CONFIG.singleplayerGenerationRadiusChunks = chunks;
        VSSServerConfig.CONFIG.normalizeAndSave();
        VSSServerNetworking.bumpAndRefreshSessionConfigs(source.getServer());
        source.sendSuccess(() -> Component.translatable("vss.command.generation.saved")
                .append(Component.translatable(dedicated ? "vss.config.server.multiplayer_generation_radius"
                        : "vss.config.server.singleplayer_generation_radius"))
                .append(" " + chunks).append(Component.translatable("vss.command.generation.synced")), true);
        return 1;
    }

    private static int setGenerationPlayerConcurrency(CommandSourceStack source, int limit) {
        if (source.getServer().isDedicatedServer()) {
            VSSServerConfig.CONFIG.generationConcurrencyLimitPerPlayer = limit;
        } else {
            VSSServerConfig.CONFIG.singleplayerGenerationConcurrencyLimit = limit;
        }
        VSSServerConfig.CONFIG.normalizeAndSave();
        return reportGenerationUpdated(source);
    }

    private static int setGenerationGlobalConcurrency(CommandSourceStack source, int limit) {
        VSSServerConfig.CONFIG.generationConcurrencyLimitGlobal = limit;
        VSSServerConfig.CONFIG.normalizeAndSave();
        return reportGenerationUpdated(source);
    }

    private static int reportGenerationUpdated(CommandSourceStack source) {
        VSSServerConfig config = VSSServerConfig.CONFIG;
        VSSServerNetworking.applyRuntimeConfig();
        VSSServerNetworking.bumpAndRefreshSessionConfigs(source.getServer());
        source.sendSuccess(() -> Component.translatable("vss.command.generation.saved")
                .withStyle(ChatFormatting.YELLOW)
                .append(Component.translatable(
                        "vss.command.generation.saved.details",
                        config.effectiveGenerationConcurrencyLimitPerPlayer(!source.getServer().isDedicatedServer()),
                        config.generationConcurrencyLimitGlobal,
                        config.automaticGenerationStartsPerTick(),
                        config.automaticGenerationCompletionsPerTick(),
                        config.automaticGenerationPackingThreads(),
                        config.automaticGenerationPackingQueueLimit(),
                        config.automaticGenerationTimeoutSeconds())), true);
        return 1;
    }

    static String formatBytes(int bytesPerSecond) {
        if (bytesPerSecond >= VSSServerConfig.BYTES_PER_MIB) {
            return String.format("%.2f MiB", bytesPerSecond / (double) VSSServerConfig.BYTES_PER_MIB);
        }
        if (bytesPerSecond >= 1024) {
            return String.format("%.2f KiB", bytesPerSecond / 1024.0);
        }
        return bytesPerSecond + " B";
    }

    static String formatBits(int kbps) {
        if (kbps >= VSSServerConfig.KBPS_PER_MBPS) {
            return String.format("%.2f Mbps", kbps / (double) VSSServerConfig.KBPS_PER_MBPS);
        }
        return kbps + " Kbps";
    }
}
