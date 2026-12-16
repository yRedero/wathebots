package redero.wathebots.command;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.shape.VoxelShape;
import dev.doctor4t.wathe.block_entity.DoorBlockEntity;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.config.BotConfig;
import redero.wathebots.nav.AsyncPathfinder;
import redero.wathebots.nav.NavGridManager;
import redero.wathebots.nav.TrainNavGrid;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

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
                .then(literal("fillreal")
                        .then(CommandManager.argument("count", IntegerArgumentType.integer(1, 32))
                                .executes(BotsCommand::fillReal)))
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
                .then(literal("goto")
                        .then(CommandManager.argument("name", StringArgumentType.word())
                                .then(CommandManager.argument("x", IntegerArgumentType.integer())
                                        .then(CommandManager.argument("y", IntegerArgumentType.integer())
                                                .then(CommandManager.argument("z", IntegerArgumentType.integer())
                                                        .executes(ctx -> gotoCmd(ctx, false))
                                                        .then(literal("roof")
                                                                .executes(ctx -> gotoCmd(ctx, true))))))))
                .then(literal("roof")
                        .then(CommandManager.argument("name", StringArgumentType.word())
                                .executes(ctx -> roofCmd(ctx, false))
                                .then(literal("ambush")
                                        .executes(ctx -> roofCmd(ctx, true)))))
                .then(literal("debugclues")
                        .executes(ctx -> debugCluesCmd(ctx, null))
                        .then(literal("on").executes(ctx -> debugCluesCmd(ctx, true)))
                        .then(literal("off").executes(ctx -> debugCluesCmd(ctx, false))))
                .then(literal("speech")
                        .then(literal("status").executes(BotsCommand::speechStatusCmd))
                        .then(literal("transcript")
                                .executes(ctx -> speechTranscriptCmd(ctx, null))
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .executes(ctx -> speechTranscriptCmd(
                                                ctx, StringArgumentType.getString(ctx, "name")))))
                        .then(literal("test")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .then(CommandManager.argument("text", StringArgumentType.greedyString())
                                                .executes(BotsCommand::speechTestCmd))))
                        .then(literal("resolve")
                                .then(CommandManager.argument("name", StringArgumentType.word())
                                        .then(CommandManager.argument("text", StringArgumentType.greedyString())
                                                .executes(BotsCommand::speechResolveCmd)))))
                .then(literal("say")
                        .then(CommandManager.argument("name", StringArgumentType.word())
                                .then(CommandManager.argument("prompt", StringArgumentType.greedyString())
                                        .executes(BotsCommand::sayCmd))))
                .then(literal("hear")
                        .then(CommandManager.argument("name", StringArgumentType.word())
                                .then(CommandManager.argument("text", StringArgumentType.greedyString())
                                        .executes(BotsCommand::hearCmd))))
                .then(literal("nav")
                        .executes(BotsCommand::navStats)
                        .then(literal("rebuild").executes(BotsCommand::navRebuild))
                        .then(literal("probe")
                                .then(CommandManager.argument("x", IntegerArgumentType.integer())
                                        .then(CommandManager.argument("z0", IntegerArgumentType.integer())
                                                .then(CommandManager.argument("z1", IntegerArgumentType.integer())
                                                        .executes(BotsCommand::navProbe)))))
                        .then(CommandManager.argument("y", IntegerArgumentType.integer(-64, 320))
                                .executes(BotsCommand::navDump)))
                .then(literal("autostart")
                        .executes(BotsCommand::autoStartStatusCmd)
                        .then(literal("on").executes(ctx -> autoStartToggleCmd(ctx, true)))
                        .then(literal("off").executes(ctx -> autoStartToggleCmd(ctx, false)))
                        .then(literal("delay")
                                .then(CommandManager.argument("seconds", IntegerArgumentType.integer(1, 30))
                                        .executes(BotsCommand::autoStartDelayCmd))))
                .then(literal("hudtest").executes(BotsCommand::hudTestCmd))
                .then(literal("config").executes(BotsCommand::configCmd))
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

    private static int fillReal(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        int count = IntegerArgumentType.getInteger(context, "count");
        int spawned = registry.fillReal(count);
        context.getSource().sendFeedback(() -> Text.literal("Spawning " + spawned + "/" + count + " real-account bots..."), false);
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
        StringBuilder sb = new StringBuilder(controller.name).append(" memory: ").append(controller.memory.summary(now));
        var clues = controller.memory.recentClues();
        int start = Math.max(0, clues.size() - 6);
        for (int i = start; i < clues.size(); i++) {
            var c = clues.get(i);
            sb.append("\n  [").append(c.type()).append("] ").append(c.subject())
                    .append(" — ").append(c.detail())
                    .append(String.format(Locale.ROOT, " (%.2f)", c.confidence()));
        }
        String out = sb.toString();
        context.getSource().sendFeedback(() -> Text.literal(out), false);
        return 1;
    }

    private static int gotoCmd(CommandContext<ServerCommandSource> context, boolean allowRoof) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        BotController controller = registry.byName(name);
        if (controller == null) {
            context.getSource().sendError(Text.literal("No bot named '" + name + "'."));
            return 0;
        }
        int x = IntegerArgumentType.getInteger(context, "x");
        int y = IntegerArgumentType.getInteger(context, "y");
        int z = IntegerArgumentType.getInteger(context, "z");
        controller.forceGoto(new net.minecraft.util.math.Vec3d(x + 0.5, y, z + 0.5), allowRoof);
        context.getSource().sendFeedback(() -> Text.literal(
                controller.name + " heading to (" + x + ", " + y + ", " + z + ")" + (allowRoof ? " [roof]" : "")), false);
        return 1;
    }

    private static int roofCmd(CommandContext<ServerCommandSource> context, boolean ambush) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        BotController controller = registry.byName(name);
        if (controller == null) {
            context.getSource().sendError(Text.literal("No bot named '" + name + "'."));
            return 0;
        }
        if (controller.role == null || !controller.role.canUseKiller()) {
            context.getSource().sendError(Text.literal(
                    controller.name + " is not a killer (only killers can buy a crowbar and use the roof route)."));
            return 0;
        }
        var bot = controller.bot;
        boolean hasCrowbar = redero.wathebots.game.WatheActions.hasItem(
                bot, s -> s.isOf(dev.doctor4t.wathe.index.WatheItems.CROWBAR));
        int balance = dev.doctor4t.wathe.cca.PlayerShopComponent.KEY.get(bot).balance;
        if (!hasCrowbar) {
            if (balance < 25) {
                context.getSource().sendError(Text.literal(
                        controller.name + " needs a crowbar to use the roof route (cost 25, balance " + balance + ")."));
                return 0;
            }
            if (!redero.wathebots.game.WatheActions.tryBuy(bot, dev.doctor4t.wathe.index.WatheItems.CROWBAR)) {
                context.getSource().sendError(Text.literal(
                        controller.name + " failed to buy a crowbar (balance " + balance + ")."));
                return 0;
            }
        }
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null || !grid.isComplete()) {
            context.getSource().sendError(Text.literal("Nav grid not ready yet (start a round first)."));
            return 0;
        }
        if (!controller.commandClimbRoof(false, ambush)) {
            context.getSource().sendError(Text.literal(
                    "No reachable door+ladder roof route found (ladders=" + grid.ladderBases().size() + ")."));
            return 0;
        }
        TrainNavGrid.RoofRoute r = controller.activeRoofRoute();
        context.getSource().sendFeedback(() -> Text.literal(
                controller.name + (ambush ? " ambushing outside door " : " climbing roof via door ")
                        + r.doorPos().toShortString() + " -> ladder " + r.ladderBase().toShortString()
                        + " -> center " + r.roofCenter().toShortString()), false);
        return 1;
    }

    private static int debugCluesCmd(CommandContext<ServerCommandSource> context, Boolean value) {
        BotConfig cfg = BotConfig.get();
        cfg.debugClues = value != null ? value : !cfg.debugClues;
        BotConfig.save();
        redero.wathebots.net.SpeechPayloads.broadcastServerConfig(context.getSource().getServer());
        context.getSource().sendFeedback(() -> Text.literal("debugClues = " + cfg.debugClues), false);
        return 1;
    }

    private static int speechStatusCmd(CommandContext<ServerCommandSource> context) {
        context.getSource().sendFeedback(() -> Text.literal(
                "Speech: " + redero.wathebots.speech.SpeechCoordinator.status()), false);
        return 1;
    }

    private static int speechTranscriptCmd(CommandContext<ServerCommandSource> context, String filterName) {
        java.util.List<String[]> rows = redero.wathebots.speech.SpeechCoordinator.transcript();
        long roundStart = redero.wathebots.speech.SpeechScheduler.roundStartTick();
        long now = context.getSource().getServer().getOverworld().getTime();
        StringBuilder sb = new StringBuilder("Transcript (last " + rows.size() + ", now=" + now
                + (roundStart > 0 ? ", roundStart=" + roundStart : ", roundStart=-") + "):\n");
        int shown = 0;
        for (String[] r : rows) {
            if (filterName != null && !r[1].equalsIgnoreCase(filterName)) continue;
            long t = Long.parseLong(r[0]);
            sb.append("  t=").append(t).append(" (+" + (roundStart > 0 ? (t - roundStart) : (t - now)) + ")")
              .append(" [").append(r[2]).append("/").append(r[3]).append("] ")
              .append(r[1]).append(" ").append(r.length > 5 ? r[4] : "-").append(": ").append(r[r.length - 1]).append('\n');
            shown++;
        }
        if (filterName != null) sb.insert(0, "filter=" + filterName + ", ");
        BotRegistry reg = BotRegistry.get();
        BotController targetBot = (filterName != null && reg != null) ? reg.byName(filterName) : null;
        java.util.List<String> sessionLines = redero.wathebots.speech.DialogueSession.formatSessionsForBot(
                targetBot != null ? targetBot.bot.getUuid() : null);
        if (!sessionLines.isEmpty()) {
            sb.append("--- Active DialogueSessions ---\n");
            for (String line : sessionLines) sb.append(line).append('\n');
        }
        if (targetBot != null) {
            String liveDigest = redero.wathebots.speech.MemoryDigest.build(targetBot, null, "", now);
            sb.append("--- Live MemoryDigest (").append(targetBot.name).append(") ---\n")
              .append(liveDigest.isEmpty() ? "(empty)" : liveDigest).append('\n');
        }
        context.getSource().sendFeedback(() -> Text.literal(sb.toString()), false);
        return shown;
    }

    private static int sayCmd(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        BotController controller = registry.byName(name);
        if (controller == null) {
            context.getSource().sendError(Text.literal("No bot named '" + name + "'."));
            return 0;
        }
        String prompt = StringArgumentType.getString(context, "prompt");
        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                controller, "casual", "MANUAL_SAY", name, prompt, prompt, 28.0f,
                redero.wathebots.speech.SpeechScheduler.Priority.P1_CONVERSATIONAL);
        context.getSource().sendFeedback(() -> Text.literal(
                "Queued LLM speech job for " + controller.name + " (" + redero.wathebots.speech.SpeechCoordinator.status() + ")"), false);
        return 1;
    }

    private static int hearCmd(CommandContext<ServerCommandSource> context) {
        return simulatePlayerSpeech(context, "Simulated STT");
    }

    /** {@code /wathebots speech test <player> <text>} — same NLU path as typed chat (guide P5a.5). */
    private static int speechTestCmd(CommandContext<ServerCommandSource> context) {
        return simulatePlayerSpeech(context, "Speech test");
    }

    /** {@code /wathebots speech resolve <player> <text>} — dry-run NameResolver, no speech (P5b). */
    private static int speechResolveCmd(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        BotController controller = registry.byName(name);
        net.minecraft.server.network.ServerPlayerEntity speaker = controller != null
                ? controller.bot
                : context.getSource().getServer().getPlayerManager().getPlayer(name);
        if (speaker == null) {
            context.getSource().sendError(Text.literal("No player/bot named '" + name + "'."));
            return 0;
        }
        String text = StringArgumentType.getString(context, "text");
        String result = redero.wathebots.speech.SpeechNlu.describeResolution(speaker, text);
        context.getSource().sendFeedback(() -> Text.literal(
                "resolve[" + speaker.getName().getString() + "] \"" + text + "\" → " + result), false);
        return 1;
    }

    private static int simulatePlayerSpeech(CommandContext<ServerCommandSource> context, String label) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        String name = StringArgumentType.getString(context, "name");
        BotController controller = registry.byName(name);
        net.minecraft.server.network.ServerPlayerEntity speaker = controller != null
                ? controller.bot
                : context.getSource().getServer().getPlayerManager().getPlayer(name);
        if (speaker == null) {
            context.getSource().sendError(Text.literal("No player/bot named '" + name + "'."));
            return 0;
        }
        String text = StringArgumentType.getString(context, "text");
        redero.wathebots.speech.SpeechNlu.onPlayerSpeech(
                speaker, text, false, redero.wathebots.speech.SpeechNlu.Source.CHAT);
        context.getSource().sendFeedback(() -> Text.literal(
                label + " from " + speaker.getName().getString() + ": \"" + text + "\""), false);
        return 1;
    }

    private static int hudTestCmd(CommandContext<ServerCommandSource> context) {
        ServerPlayerEntity caller = context.getSource().getPlayer();
        if (caller != null) {
            boolean ok = redero.wathebots.net.SpeechPayloads.sendHudTest(caller);
            context.getSource().sendFeedback(
                    () -> Text.literal(ok ? "Triggered phrase HUD test." : "Client does not support phrase HUD test packet."),
                    false);
            return ok ? 1 : 0;
        }
        int sent = redero.wathebots.net.SpeechPayloads.broadcastHudTest(context.getSource().getServer());
        context.getSource().sendFeedback(
                () -> Text.literal("Triggered phrase HUD test on " + sent + " connected client(s)."),
                false);
        return sent;
    }

    private static int autoStartStatusCmd(CommandContext<ServerCommandSource> context) {
        var st = redero.wathebots.game.AutoStartManager.status(context.getSource().getServer().getOverworld());
        String extra = st.countingDown()
                ? " — starting in " + st.secondsLeft() + "s!"
                : (st.pendingSpawns() > 0 ? " — waiting for " + st.pendingSpawns() + " spawning bot(s)" : "");
        context.getSource().sendFeedback(() -> Text.literal(
                "Auto-start (all aboard incl. bots): " + (st.enabled() ? "ON" : "OFF")
                        + " | delay=" + st.countdownSeconds() + "s"
                        + " | aboard=" + st.readyCount() + "/" + st.totalEligible()
                        + " (min " + st.minPlayers() + ")" + extra), false);
        return 1;
    }

    private static int autoStartToggleCmd(CommandContext<ServerCommandSource> context, boolean enable) {
        BotConfig cfg = BotConfig.get();
        cfg.autoStartWhenAllReady = enable;
        BotConfig.save();
        if (!enable) {
            redero.wathebots.game.AutoStartManager.reset();
        }
        BotConfig.applyRuntimeEffects(context.getSource().getServer());
        context.getSource().sendFeedback(() -> Text.literal(
                "Auto-start when everyone (including bots) is on the train: "
                        + (enable ? "ENABLED (delay " + cfg.autoStartCountdownSeconds + "s)" : "DISABLED") + "."), false);
        return 1;
    }

    private static int autoStartDelayCmd(CommandContext<ServerCommandSource> context) {
        int secs = IntegerArgumentType.getInteger(context, "seconds");
        BotConfig cfg = BotConfig.get();
        cfg.autoStartCountdownSeconds = Math.max(1, Math.min(30, secs));
        BotConfig.save();
        BotConfig.applyRuntimeEffects(context.getSource().getServer());
        context.getSource().sendFeedback(() -> Text.literal(
                "Auto-start countdown set to " + cfg.autoStartCountdownSeconds + "s"
                        + (cfg.autoStartWhenAllReady ? " (auto-start ON)." : " (enable with /wathebots autostart on).")), false);
        return 1;
    }

    private static int configCmd(CommandContext<ServerCommandSource> context) {
        ServerPlayerEntity caller = context.getSource().getPlayer();
        if (caller == null) {
            context.getSource().sendError(Text.literal("Only a player can open the in-game config screen."));
            return 0;
        }
        boolean ok = redero.wathebots.net.SpeechPayloads.sendOpenConfig(caller);
        if (!ok) {
            context.getSource().sendError(Text.literal("Client does not support the in-game config packet."));
            return 0;
        }
        return 1;
    }

    private static int reload(CommandContext<ServerCommandSource> context) {
        BotConfig.load();
        BotConfig.applyRuntimeEffects(context.getSource().getServer());
        context.getSource().sendFeedback(() -> Text.literal("Wathe Bots config reloaded and synced."), false);
        return 1;
    }

    private static int navStats(CommandContext<ServerCommandSource> context) {
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null) {
            context.getSource().sendFeedback(() -> Text.literal("No nav grid yet (created on the first tick / round start)."), false);
            return 0;
        }
        TrainNavGrid.Stats s = grid.stats();
        AsyncPathfinder.Stats p = AsyncPathfinder.stats();
        context.getSource().sendFeedback(() -> {
            String sb = String.format(Locale.ROOT,
                    "Nav grid: %dx%dx%d over x %d..%d, z %d..%d — sampled %d/%d columns (%.0f%%)%s\n"
                            + "  walkable=%d doors=%d corridors=%d buildMs=%d\n"
                            + "Pathfinder: requests=%d runs=%d skippedStale=%d avg=%dms max=%dms",
                    s.sx(), s.sy(), s.sz(),
                    s.minX(), s.minX() + s.sx() - 1, s.minZ(), s.minZ() + s.sz() - 1,
                    s.columnsSampled(), s.columnsTotal(), grid.progress() * 100.0,
                    s.complete() ? " COMPLETE" : "",
                    s.walkable(), s.doors(), s.corridors(), s.buildMs(),
                    p.requests(), p.runs(), p.skippedStale(), p.avgMs(), p.maxMs());
            return Text.literal(sb);
        }, false);
        return 1;
    }

    private static int navRebuild(CommandContext<ServerCommandSource> context) {
        NavGridManager.invalidate();
        context.getSource().sendFeedback(() -> Text.literal("Nav grid invalidated — rebuilding from playArea on the next tick."), false);
        return 1;
    }

    private static int navProbe(CommandContext<ServerCommandSource> context) {
        int x = IntegerArgumentType.getInteger(context, "x");
        int z0 = IntegerArgumentType.getInteger(context, "z0");
        int z1 = IntegerArgumentType.getInteger(context, "z1");
        if (z1 < z0) {
            int tmp = z0;
            z0 = z1;
            z1 = tmp;
        }
        ServerWorld world = context.getSource().getWorld();
        TrainNavGrid grid = NavGridManager.get();
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "Probe x=%d z=%d..%d y=121..130\n", x, z0, z1));
        for (int z = z0; z <= z1; z++) {
            sb.append(String.format(Locale.ROOT, "-- z=%d --\n", z));
            for (int y = 121; y <= 130; y++) {
                BlockPos pos = new BlockPos(x, y, z);
                BlockState st = world.getBlockState(pos);
                String id = Registries.BLOCK.getId(st.getBlock()).toString();
                String flags = "";
                if (grid != null) {
                    byte f = grid.flagsAt(x, y, z);
                    if (f != 0) {
                        flags = " [" + ((f & TrainNavGrid.F_WALKABLE) != 0 ? "W" : "")
                                + ((f & TrainNavGrid.F_DOOR) != 0 ? "D" : "")
                                + ((f & TrainNavGrid.F_CORRIDOR) != 0 ? "C" : "")
                                + ((f & TrainNavGrid.F_FURNITURE) != 0 ? "F" : "")
                                + ((f & TrainNavGrid.F_STEP) != 0 ? "S" : "")
                                + " c=" + grid.componentAt(pos) + "]";
                    }
                }
                if (id.equals("minecraft:air") && flags.isEmpty()) continue;
                VoxelShape shape = st.getCollisionShape(world, pos);
                String col = shape.isEmpty()
                        ? "empty"
                        : String.format(Locale.ROOT, "%.2f..%.2f",
                        shape.getBoundingBox().minY, shape.getBoundingBox().maxY);
                String extra = "";
                BlockEntity be = world.getBlockEntity(pos);
                if (be instanceof DoorBlockEntity dbe) {
                    extra = " key='" + dbe.getKeyName() + "' open=" + dbe.isOpen();
                }
                sb.append(String.format(Locale.ROOT, "  y=%d %s col=%s%s%s\n", y, id, col, extra, flags));
            }
        }
        context.getSource().sendFeedback(() -> Text.literal(sb.toString()), false);
        return 1;
    }

    private static int navDump(CommandContext<ServerCommandSource> context) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return noRegistry(context);
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null) {
            context.getSource().sendError(Text.literal("No nav grid yet (created on the first tick / round start)."));
            return 0;
        }
        int y = IntegerArgumentType.getInteger(context, "y");
        Map<BlockPos, Character> overlays = new LinkedHashMap<>();
        char[] marks = "ABCDEFGHIJKLMNOPQRSTUVWXYZ".toCharArray();
        int i = 0;
        for (BotController controller : registry.all()) {
            if (!controller.isAlive()) continue;
            overlays.put(BlockPos.ofFloored(controller.bot.getPos()), marks[i % marks.length]);
            i++;
        }
        String dump = grid.ascii(y, overlays);
        context.getSource().sendFeedback(() -> Text.literal(dump), false);
        return 1;
    }

    private static int noRegistry(CommandContext<ServerCommandSource> context) {
        context.getSource().sendError(Text.literal("Bot registry not ready (server still starting?)."));
        return 0;
    }
}