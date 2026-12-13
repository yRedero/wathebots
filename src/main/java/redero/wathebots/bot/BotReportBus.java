package redero.wathebots.bot;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import redero.wathebots.config.BotConfig;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Witness report & gossip bus.
 * Bots share grounded sightings (knife spotted, player near body) — and crazy
 * killers can emit fabricated accusations to frame a witness.
 */
public final class BotReportBus {
    private static final double HEAR_RANGE = 28.0;
    private static final long REPORT_COOLDOWN_TICKS = 20L * 12L;
    private static final long GOSSIP_SUSPECT_TTL_TICKS = 20L * 35L;

    private static final Map<UUID, Long> lastReportTick = new HashMap<>();

    private BotReportBus() {}

    public static void clear() {
        lastReportTick.clear();
    }

    public static void reportSighting(
            BotController reporter,
            UUID suspectId,
            String suspectName,
            String chatMessage,
            float baseConfidence,
            boolean fabricated) {
        MinecraftServer server = reporter.bot.getServer();
        if (server == null) return;
        long now = reporter.bot.getServerWorld().getTime();

        Long prev = lastReportTick.get(reporter.bot.getUuid());
        if (prev != null && now - prev < REPORT_COOLDOWN_TICKS) {
            return;
        }
        lastReportTick.put(reporter.bot.getUuid(), now);

        LOGGER.info("[wathebots] report by {} -> {} ({}): {}",
                reporter.name, suspectName, fabricated ? "FRAME" : "witness", chatMessage);

        if (BotConfig.get().enableChatReports) {
            Text line = Text.literal("<" + reporter.name + "> " + chatMessage);
            for (ServerPlayerEntity listener : server.getPlayerManager().getPlayerList()) {
                listener.sendMessage(line, false);
            }
        }

        // Propagate suspicion into other alive bots within earshot (with a sway/trust roll)
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        double hearSq = HEAR_RANGE * HEAR_RANGE;
        for (BotController listener : registry.all()) {
            if (listener == reporter) continue;
            if (!listener.bot.isAlive() || listener.bot.isSpectator()) continue;
            if (listener.bot.getWorld() != reporter.bot.getWorld()) continue;
            if (listener.bot.squaredDistanceTo(reporter.bot) > hearSq) continue;
            // Never make a bot suspect itself from gossip
            if (listener.bot.getUuid().equals(suspectId)) continue;

            float reporterCred = listener.memory.getCredibility(reporter.bot.getUuid());
            // Having several recent clean sightings of someone makes listeners harder to sway against them
            float vouchResistance = Math.min(0.35f, listener.memory.getCleanSightings(suspectId) * 0.05f);
            float trust = baseConfidence * reporterCred * (1.0f - listener.personality.steadiness * 0.45f) - vouchResistance;
            if (listener.personality.quirk == BotPersonality.Quirk.PARANOID) {
                trust += 0.25f;
            }
            if (trust > 0.0f && listener.random.nextFloat() < Math.min(0.95f, trust)) {
                listener.memory.reportSuspicion(
                        suspectId, fabricated ? "rumor" : "report", trust, now + GOSSIP_SUSPECT_TTL_TICKS);
            }
        }
    }
}
