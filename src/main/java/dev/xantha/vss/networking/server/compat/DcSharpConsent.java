package dev.xantha.vss.networking.server.compat;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.StringArgumentType;
import dev.xantha.vss.common.VSSLogger;
import dev.xantha.vss.config.VSSServerConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.ToIntFunction;

/** One-shot, player-bound consent. No client packet, path or ticket name is trusted. */
public final class DcSharpConsent {
    private static final String COMMAND = "vss_dcsharp";
    private static final String DISMISSED = "vss_dcsharp_dismissed";
    private static final String PERSISTED = "PlayerPersisted";
    private static final Map<UUID, String> offers = new HashMap<>();

    private DcSharpConsent() {}

    private static boolean loaded() {
        var mods = ModList.get();
        return mods != null && mods.isLoaded("dcsharp");
    }

    private static boolean authorized(ServerPlayer player) {
        MinecraftServer server = player.getServer();
        return server != null && (server.isDedicatedServer()
                ? player.hasPermissions(2) : server.isSingleplayerOwner(player.getGameProfile()));
    }

    private static boolean canUse(CommandSourceStack source) {
        return loaded() && source.getEntity() instanceof ServerPlayer player && authorized(player)
                && (!source.getServer().isDedicatedServer() || source.hasPermission(2));
    }

    // Keep separate from the level-2 /vss tree: a survival world owner may have cheats off.
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ToIntFunction<ServerPlayer> retry) {
        var root = Commands.literal(COMMAND).requires(DcSharpConsent::canUse)
                .executes(ctx -> offer(ctx.getSource().getPlayerOrException(), true));
        for (String action : new String[]{"allow", "later", "ignore"}) {
            root.then(Commands.literal(action).then(Commands.argument("offer", StringArgumentType.word())
                    .executes(ctx -> answer(ctx.getSource(), action, StringArgumentType.getString(ctx, "offer"), retry))));
        }
        dispatcher.register(root);
    }

    private static MutableComponent msg(String key, String fallback, Object... args) {
        return Component.translatableWithFallback("vss.dcsharp." + key, fallback, args);
    }

    private static Component button(String action, String label, ChatFormatting color, String id) {
        String command = "/" + COMMAND + " " + action + " " + id;
        return msg(action, label).withStyle(style -> style.withColor(color)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command)));
    }

    public static void login(ServerPlayer player) {
        if (loaded() && VSSServerConfig.CONFIG.enabled && VSSServerConfig.CONFIG.enableChunkGeneration
                && authorized(player)
                && !player.getPersistentData().getCompound(PERSISTED).getBoolean(DISMISSED)) {
            offer(player, false);
        }
    }

    public static void logout(ServerPlayer player) {
        offers.remove(player.getUUID());
    }

    public static void stop() {
        offers.clear();
    }

    private static int offer(ServerPlayer player, boolean manual) {
        offers.remove(player.getUUID());
        try {
            if (!loaded() || DcSharpTickets.current().allowed()) {
                if (manual) player.sendSystemMessage(msg("clear", "[VSS] No DCSharp ticket change required."));
                return 0;
            }
            String id = UUID.randomUUID().toString();
            offers.put(player.getUUID(), id);
            player.sendSystemMessage(msg("prompt", "[VSS] DCSharp may block real LOD generation. Back up and edit "
                    + "config/dcsharp.json5 to allow vss_generation now? This affects all worlds on this installation.")
                    .withStyle(ChatFormatting.YELLOW).append("\n")
                    .append(button("allow", "[Allow and fix]", ChatFormatting.GREEN, id)).append(" ")
                    .append(button("later", "[Not now]", ChatFormatting.YELLOW, id)).append(" ")
                    .append(button("ignore", "[Don't ask again]", ChatFormatting.GRAY, id)));
            return 1;
        } catch (Exception | LinkageError ex) {
            return failed(player, ex);
        }
    }

    private static int answer(CommandSourceStack source, String action, String id, ToIntFunction<ServerPlayer> retry) {
        if (!canUse(source) || !(source.getEntity() instanceof ServerPlayer player)
                || !source.getServer().isSameThread()) return 0;
        if (!offers.remove(player.getUUID(), id)) {
            player.sendSystemMessage(msg("expired", "[VSS] Request expired. Run /vss_dcsharp to check again."));
            return 0;
        }
        if (!action.equals("allow")) {
            if (action.equals("ignore")) {
                CompoundTag data = player.getPersistentData().getCompound(PERSISTED);
                data.putBoolean(DISMISSED, true);
                player.getPersistentData().put(PERSISTED, data);
            }
            player.sendSystemMessage(msg("skipped", "[VSS] No config changed. Run /vss_dcsharp to check again."));
            return 1;
        }
        Path backup;
        try {
            backup = DcSharpTickets.current().install(FMLPaths.CONFIGDIR.get().resolve("dcsharp.json5"));
        } catch (Exception | LinkageError ex) {
            return failed(player, ex);
        }
        offers.clear();
        if (backup == null) {
            player.sendSystemMessage(msg("clear", "[VSS] No DCSharp ticket change required."));
            return 0;
        }
        VSSLogger.info("DCSharp: vss_generation allowed by " + player.getUUID() + "; backup: " + backup);
        player.sendSystemMessage(msg("saved", "[VSS] DCSharp updated without a restart. Backup: %s", backup.getFileName().toString())
                .withStyle(ChatFormatting.GREEN));
        int count = retry.applyAsInt(player);
        if (count > 0) player.sendSystemMessage(msg("retry", "[VSS] Reissued %s pending generation tickets.", count));
        return 1;
    }

    public static void resumed(ServerPlayer player) {
        player.sendSystemMessage(msg("resumed", "[VSS] A retried chunk reached FULL. Real chunk generation is responding.")
                .withStyle(ChatFormatting.GREEN));
    }

    private static int failed(ServerPlayer player, Throwable error) {
        VSSLogger.warn("DCSharp compatibility unavailable: " + error);
        player.sendSystemMessage(msg("manual", "[VSS] Cannot safely update DCSharp. Check performance.allowed_ticket_types "
                + "in config/dcsharp.json5, add \"vss_generation\" manually and restart."));
        return 0;
    }
}
