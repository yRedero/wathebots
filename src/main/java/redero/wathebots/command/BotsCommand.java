package redero.wathebots.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.text.Text;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.config.BotConfig;

import java.util.Locale;

import static net.minecraft.server.command.CommandManager.literal;

/**
 * /wathebots — spawn, fill, remove, list, reload.
 */
public final class BotsCommand {
    private BotsCommand() {}

    public static void register() {
        CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
                dispatcher.register(build()));
    }

    private static LiteralArgumentBuilder<ServerCommandSource> build() {
        return literal("wathebots")
                .requires(source -> source.hasPermissionLevel(2))
                .then(literal("spawn")
                        .then(CommandManager.argument("name", StringArgumentType.word())
                                .executes(BotsCommand::spawn)))
                .then(literal("fill")
                        .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 64))
                                .executes(BotsCommand::fill)))
                .then(literal("remove")
                        .then(CommandManager.argument("target", StringArgumentType.word())
                                .executes(BotsCommand::remove)))
                .then(literal("list").executes(BotsCommand::list))
                .then(literal("personality")
                        .then(CommandManager.argument("name", StringArgumentType.word())
                                .executes(BotsCommand::personality)))
                .then(literal("memory")
                        .then(CommandManager.argument("name", StringArgumentType.word())
                                .executes(BotsCommand::memory)))
                .then(literal("reload").executes(BotsCommand::reload));
    }

    private static int spawn(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        if (registry.spawn(name, registry.randomSpawnPoint())) {
            context.getSource().sendFeedback(() -> Text.literal("Spawning bot '" + name + "'..."), false);
            return 1;
        }
        context.getSource().sendError(Text.literal("Could not spawn '" + name + "' (name taken?)"));
        return 0;
    }

    private static int fill(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        int count = IntegerArgumentType.getInteger(context, "count");
        int spawned = registry.fill(count);
        context.getSource().sendFeedback(() -> Text.literal("Spawning " + spawned + "/" + count + " bots..."), false);
        return spawned;
    }

    private static int remove(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String target = StringArgumentType.getString(context, "target");
        if (target.equalsIgnoreCase("all")) {
            int n = registry.removeAll();
            context.getSource().sendFeedback(() -> Text.literal("Removed " + n + " bots."), false);
            return n;
        }
        if (registry.remove(target.toLowerCase(Locale.ROOT))) {
            context.getSource().sendFeedback(() -> Text.literal("Removed bot '" + target + "'."), false);
            return 1;
        }
        context.getSource().sendError(Text.literal("No bot named '" + target + "'."));
        return 0;
    }

    private static int list(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        var bots = registry.all();
        if (bots.isEmpty()) {
            context.getSource().sendFeedback(() -> Text.literal("No bots. Use /wathebots fill <n>."), false);
            return 0;
        }
        context.getSource().sendFeedback(() -> {
            StringBuilder sb = new StringBuilder("Wathe Bots (" + bots.size() + "):");
            for (BotController controller : bots) {
                sb.append("\n");
                sb.append("  ").append(controller.name)
                        .append(" [").append(controller.phase).append("]");
                if (controller.role != null) {
                    sb.append(" role=").append(controller.role.identifier().getPath());
                }
                sb.append(controller.isAlive() ? "" : " (dead)");
                sb.append(String.format(Locale.ROOT, " @ %.0f %.0f %.0f",
                        controller.bot.getX(), controller.bot.getY(), controller.bot.getZ()));
            }
            return Text.literal(sb.toString());
        }, false);
        return bots.size();
    }

    private static int personality(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        BotController controller = registry.byName(name);
        if (controller == null) {
            context.getSource().sendError(Text.literal("No bot named '" + name + "'."));
            return 0;
        }
        context.getSource().sendFeedback(() -> Text.literal(
                controller.name + ": " + controller.personality.summary()), false);
        return 1;
    }

    private static int memory(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        BotController controller = registry.byName(name);
        if (controller == null) {
            context.getSource().sendError(Text.literal("No bot named '" + name + "'."));
            return 0;
        }
        long now = controller.bot.getServerWorld().getTime();
        context.getSource().sendFeedback(() -> Text.literal(
                controller.name + " memory: " + controller.memory.summary(now)), false);
        return 1;
    }

    private static int reload(CommandContext<ServerCommandSource> context) {
        BotConfig.load();
        context.getSource().sendFeedback(() -> Text.literal("Wathe Bots config reloaded."), false);
        return 1;
    }

    private static int noRegistry(CommandContext<ServerCommandSource> context) {
        context.getSource().sendError(Text.literal("Bot registry not ready (server still starting?)."));
        return 0;
    }
}