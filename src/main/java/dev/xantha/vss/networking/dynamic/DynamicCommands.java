package dev.xantha.vss.networking.dynamic;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import dev.xantha.vss.config.VSSServerConfig;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

public final class DynamicCommands {
    private DynamicCommands() {}

    public static LiteralArgumentBuilder<CommandSourceStack> build(String name, int index) {
        var cmd = Commands.literal(name).requires(s -> s.hasPermission(2))
                .executes(ctx -> status(ctx.getSource(), false));
        for (String key : new String[]{"status", "get", "stats", "状态", "统计"})
            cmd.then(Commands.literal(key).executes(ctx -> status(ctx.getSource(), false)));
        for (String key : new String[]{"on", "enable", "开启", "off", "disable", "关闭"}) {
            boolean value = key.equals("on") || key.equals("enable") || key.equals("开启");
            cmd.then(Commands.literal(key).executes(ctx -> {
                var c = VSSServerConfig.CONFIG;
                switch (index) {
                    case 0 -> c.farDynamicSyncEnabled = value;
                    case 1 -> c.farVehicleSyncEnabled = value;
                    case 2 -> c.farExplosionSyncEnabled = value;
                    case 3 -> c.farProjectileSyncEnabled = value;
                    case 4 -> c.farSableSyncEnabled = value;
                    default -> throw new IllegalArgumentException(name);
                }
                c.normalizeAndSave();
                return status(ctx.getSource(), true);
            }));
        }
        return cmd;
    }

    private static int status(CommandSourceStack source, boolean changed) {
        var c = VSSServerConfig.CONFIG;
        source.sendSuccess(() -> Component.literal("VSS dynamic=" + c.farDynamicSyncEnabled
                + " vehicle=" + c.farVehicleSyncEnabled + " explosion=" + c.farExplosionSyncEnabled
                + " projectile=" + c.farProjectileSyncEnabled + " sable=" + c.farSableSyncEnabled
                + " " + DynamicSync.stats()), changed);
        return 1;
    }
}
