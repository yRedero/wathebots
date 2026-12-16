package redero.wathebots.game;

import dev.doctor4t.wathe.api.GameMode;
import dev.doctor4t.wathe.api.MapEffect;
import dev.doctor4t.wathe.api.WatheGameModes;
import dev.doctor4t.wathe.api.WatheMapEffects;
import dev.doctor4t.wathe.cca.GameWorldComponent;
import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import dev.doctor4t.wathe.game.GameConstants;
import dev.doctor4t.wathe.game.GameFunctions;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.Box;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.config.BotConfig;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Server-side auto-start controller that starts a WATHE round automatically once
 * EVERY eligible online player — including Carpet fake-player bots — is inside
 * the lobby train's {@code readyArea} (and all pending bot spawns have finished).
 */
public final class AutoStartManager {

    private static int countdownTicks = 0;
    private static int lastAnnouncedSec = -1;
    private static int startCooldownTicks = 0;

    public record Status(
            boolean enabled,
            int countdownSeconds,
            int readyCount,
            int totalEligible,
            int pendingSpawns,
            int minPlayers,
            boolean countingDown,
            int secondsLeft
    ) {}

    private AutoStartManager() {}

    public static void reset() {
        countdownTicks = 0;
        lastAnnouncedSec = -1;
    }

    /** Compute live boarding counts for {@code /wathebots autostart}. */
    public static Status status(ServerWorld world) {
        BotConfig cfg = BotConfig.get();
        int ready = 0;
        int total = 0;
        int minPlayers = WatheGameModes.MURDER.minPlayerCount;
        BotRegistry reg = BotRegistry.get();
        int pending = reg != null ? reg.pendingSpawnCount() : 0;

        if (world != null) {
            try {
                GameWorldComponent game = GameWorldComponent.KEY.get(world);
                GameMode mode = game.getGameMode() != null ? game.getGameMode() : WatheGameModes.MURDER;
                minPlayers = Math.max(1, mode.minPlayerCount);
                Box readyArea = MapVariablesWorldComponent.KEY.get(world).getReadyArea();
                for (ServerPlayerEntity p : world.getPlayers()) {
                    if (p.isSpectator() || !p.isAlive()) continue;
                    total++;
                    if (readyArea != null && readyArea.contains(p.getPos())) {
                        ready++;
                    }
                }
            } catch (Exception ignored) {}
        }

        boolean counting = countdownTicks > 0;
        int secsLeft = counting ? (countdownTicks + 19) / 20 : 0;
        return new Status(
                cfg.autoStartWhenAllReady,
                cfg.autoStartCountdownSeconds,
                ready,
                total,
                pending,
                minPlayers,
                counting,
                secsLeft
        );
    }

    /** Called every server tick from {@link redero.wathebots.WatheBots}. */
    public static void tick(MinecraftServer server) {
        if (server == null) return;
        if (startCooldownTicks > 0) startCooldownTicks--;

        BotConfig cfg = BotConfig.get();
        if (!cfg.autoStartWhenAllReady) {
            reset();
            return;
        }

        ServerWorld world = server.getOverworld();
        if (world == null) return;

        GameWorldComponent game;
        Box readyArea;
        try {
            game = GameWorldComponent.KEY.get(world);
            if (game.getGameStatus() != GameWorldComponent.GameStatus.INACTIVE) {
                reset();
                return;
            }
            readyArea = MapVariablesWorldComponent.KEY.get(world).getReadyArea();
        } catch (Exception e) {
            return;
        }
        if (readyArea == null || (readyArea.maxX - readyArea.minX) <= 2.0) {
            reset();
            return;
        }
        if (startCooldownTicks > 0) {
            return;
        }

        BotRegistry reg = BotRegistry.get();
        int pendingSpawns = reg != null ? reg.pendingSpawnCount() : 0;

        int totalEligible = 0;
        int readyCount = 0;
        for (ServerPlayerEntity p : world.getPlayers()) {
            if (p.isSpectator() || !p.isAlive()) continue;
            totalEligible++;
            if (readyArea.contains(p.getPos())) {
                readyCount++;
            }
        }

        GameMode mode = game.getGameMode() != null ? game.getGameMode() : WatheGameModes.MURDER;
        int minPlayers = Math.max(1, mode.minPlayerCount);
        boolean allAboard = pendingSpawns == 0
                && totalEligible >= minPlayers
                && readyCount == totalEligible;

        if (!allAboard) {
            if (countdownTicks > 0) {
                reset();
                broadcastActionBar(world, Text.literal(
                        "Auto-start paused — waiting for everyone to board ("
                                + readyCount + "/" + totalEligible + ")")
                        .formatted(Formatting.YELLOW));
            }
            return;
        }

        if (countdownTicks <= 0) {
            countdownTicks = Math.max(1, cfg.autoStartCountdownSeconds) * 20;
            lastAnnouncedSec = -1;
        }

        int secLeft = (countdownTicks + 19) / 20;
        if (secLeft != lastAnnouncedSec && secLeft > 0) {
            lastAnnouncedSec = secLeft;
            broadcastActionBar(world, Text.literal(
                    "All " + readyCount + " aboard! Starting round in " + secLeft + "s...")
                    .formatted(Formatting.GOLD));
        }

        countdownTicks--;
        if (countdownTicks <= 0) {
            lastAnnouncedSec = -1;
            startCooldownTicks = 100; // 5s guard while WATHE transitions INACTIVE -> STARTING
            MapEffect effect = game.getMapEffect();
            if (effect == null || effect == WatheMapEffects.HARPY_EXPRESS_LOBBY) {
                effect = WatheMapEffects.HARPY_EXPRESS_NIGHT;
            }
            int startTimeTicks = GameConstants.getInTicks(mode.defaultStartTime, 0);
            LOGGER.info("[wathebots] auto-starting game: {}/{} aboard (mode={}, effect={})",
                    readyCount, totalEligible, mode.identifier, effect.identifier);
            GameFunctions.startGame(world, mode, effect, startTimeTicks);
        }
    }

    private static void broadcastActionBar(ServerWorld world, Text msg) {
        for (ServerPlayerEntity p : world.getPlayers()) {
            if (BotRegistry.isBot(p)) continue;
            p.sendMessage(msg, true);
        }
    }
}
