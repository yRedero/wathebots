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

    /**
     * Public panic scream (e.g. fleeing from a visible knife holder). Unlike a quiet
     * report, a scream alerts everyone within earshot regardless of trust.
     */
    public static void emitScream(BotController victim, UUID attackerId, String attackerName, String screamText) {
        MinecraftServer server = victim.bot.getServer();
        if (server == null) return;
        long now = victim.bot.getServerWorld().getTime();
        Long prev = lastReportTick.get(victim.bot.getUuid());
        if (prev != null && now - prev < REPORT_COOLDOWN_TICKS) return;
        lastReportTick.put(victim.bot.getUuid(), now);

        victim.memory.addClue("SCREAM", attackerName, screamText, now, 0.90f);
        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                victim, "scream", "SCREAM", attackerName, screamText, null, 36.0f,
                redero.wathebots.speech.SpeechScheduler.Priority.P0_INTERRUPT);
        BotRegistry.broadcastNoise(victim.bot.getServerWorld(), victim.bot.getPos(), 34.0,
                victim.bot.getUuid(), "scream", 1.0f);
        if (BotConfig.get().debugClues) {
            Text dbg = Text.literal("[scream] " + victim.name + ": " + screamText);
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(dbg, false);
            }
        }
    }

    /**
     * Announce discovering a corpse even when nobody is standing right next to it,
     * so nearby passengers and vigilantes can gather and inspect the scene.
     */
    public static void announceBodyFound(BotController finder, net.minecraft.util.math.Vec3d pos, boolean skeleton) {
        MinecraftServer server = finder.bot.getServer();
        if (server == null) return;
        long now = finder.bot.getServerWorld().getTime();
        String area = finder.describePosArea(pos);
        String msg = skeleton
                ? "I found an old skeleton in " + area + "..."
                : "There's a dead body in " + area + "!";
        finder.memory.addClue("BODY_FOUND", skeleton ? "skeleton" : "body", msg, now, skeleton ? 0.55f : 0.90f);
        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                finder, skeleton ? "curious" : "alert", "BODY_FOUND",
                skeleton ? "skeleton" : "body", msg, null,
                skeleton ? "BODY_SKELETON" : "BODY_FOUND_FRESH",
                null, 28.0f,
                skeleton ? redero.wathebots.speech.SpeechScheduler.Priority.P2_REACTIVE
                        : redero.wathebots.speech.SpeechScheduler.Priority.P0_INTERRUPT,
                false, area);
        if (!skeleton) {
            BotRegistry.broadcastNoise(finder.bot.getServerWorld(), pos, 26.0,
                    finder.bot.getUuid(), "body_found", 0.85f);
        }
        if (BotConfig.get().debugClues) {
            Text dbg = Text.literal("[body] " + finder.name + ": " + msg);
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(dbg, false);
            }
        }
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

        // Only confide a quiet witness report if at least one trusted non-suspect listener is nearby
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        double hearSq = HEAR_RANGE * HEAR_RANGE;
        boolean anyTrustedListener = false;
        for (BotController listener : registry.all()) {
            if (listener == reporter) continue;
            if (!listener.bot.isAlive() || listener.bot.isSpectator()) continue;
            if (listener.bot.getWorld() != reporter.bot.getWorld()) continue;
            if (listener.bot.squaredDistanceTo(reporter.bot) > hearSq) continue;
            // Never report someone TO that exact same suspect!
            if (listener.bot.getUuid().equals(suspectId)) continue;
            if (!reporter.memory.canConfideIn(listener.bot.getUuid(), now)) continue;
            anyTrustedListener = true;
            break;
        }
        // Only suppress non-fabricated quiet reports when nobody trusted is around (avoid telling the killer alone!)
        if (!fabricated && !anyTrustedListener) {
            LOGGER.debug("[wathebots] {} held back report about {} (no trusted listener nearby)", reporter.name, suspectName);
            return;
        }

        // Always record as a structured Clue for future SpeechIntent/LLM/TTS
        String clueType = fabricated ? "FRAME" : "REPORT";
        reporter.memory.addClue(clueType, suspectName, chatMessage, now, baseConfidence);
        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                reporter, fabricated ? "gaslight" : "accusation", clueType,
                suspectName, chatMessage, null, 28.0f,
                redero.wathebots.speech.SpeechScheduler.Priority.P0_INTERRUPT);

        if (BotConfig.get().debugClues) {
            Text dbg = Text.literal("[clue] " + reporter.name + " -> " + suspectName
                    + (fabricated ? " (FRAME): " : ": ") + chatMessage);
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(dbg, false);
            }
        }

        if (BotConfig.get().enableChatReports) {
            Text line = Text.literal("<" + reporter.name + "> " + chatMessage);
            for (ServerPlayerEntity listener : server.getPlayerManager().getPlayerList()) {
                // Don't directly whisper the suspect that we spotted them
                if (listener.getUuid().equals(suspectId)) continue;
                listener.sendMessage(line, false);
            }
        }

        // Propagate suspicion into other alive trusted bots within earshot (with a sway/trust roll)
        for (BotController listener : registry.all()) {
            if (listener == reporter) continue;
            if (!listener.bot.isAlive() || listener.bot.isSpectator()) continue;
            if (listener.bot.getWorld() != reporter.bot.getWorld()) continue;
            if (listener.bot.squaredDistanceTo(reporter.bot) > hearSq) continue;
            // Never make a bot suspect itself or confide directly to the suspect
            if (listener.bot.getUuid().equals(suspectId)) continue;
            if (!reporter.memory.canConfideIn(listener.bot.getUuid(), now)) continue;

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
                listener.memory.addClue(fabricated ? "RUMOR" : "HEARD_REPORT", suspectName, reporter.name, now, trust);
                // Killer instinct gaslighting: if accused while the accuser has low mood, claim they're hallucinating!
            }
        }

        // If the accused is a killer bot and the accuser has low mood (hallucinating), killer deflects!
        BotController accusedBot = registry.byName(suspectName);
        if (accusedBot != null && accusedBot.role != null && accusedBot.role.canUseKiller() && accusedBot != reporter) {
            try {
                if (dev.doctor4t.wathe.cca.PlayerMoodComponent.KEY.get(reporter.bot).isLowerThanMid()) {
                    accusedBot.memory.addClue("GASLIGHT_DEFENSE", reporter.name,
                            "low_mood_accuser", now, 0.7f);
                    if (BotConfig.get().debugClues) {
                        Text dbg = Text.literal("[clue] " + accusedBot.name + " (instinct): "
                                + reporter.name + " has low mood -> argue they're hallucinating!");
                        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                            if (p.hasPermissionLevel(2)) p.sendMessage(dbg, false);
                        }
                    }
                    // Lower reporter's credibility in nearby gullible listeners
                    for (BotController listener : registry.all()) {
                        if (listener == accusedBot || listener == reporter) continue;
                        if (listener.bot.squaredDistanceTo(accusedBot.bot) <= HEAR_RANGE * HEAR_RANGE
                                && listener.random.nextFloat() < (0.45f * (1.0f - listener.personality.steadiness * 0.4f))) {
                            listener.memory.penalizeCredibility(reporter.bot.getUuid(), 0.25f);
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    /**
     * Broadcast a fair, observation-only poison warning when a bot feels poisoned.
     * Nearby bots avoid the suspected tray/bed/area and mildly suspect anyone they
     * personally saw lingering near that spot shortly before (never reads poisoner UUID).
     */
    public static void reportPoisonWarning(
            BotController victim,
            net.minecraft.util.math.BlockPos suspectBlock,
            String sourceType,
            String area) {
        if (victim == null || victim.bot == null) return;
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        long now = victim.bot.getServerWorld().getTime();
        double hearSq = HEAR_RANGE * HEAR_RANGE;
        net.minecraft.util.math.Vec3d focusPos = suspectBlock != null
                ? suspectBlock.toCenterPos() : victim.bot.getPos();
        String safeArea = (area == null || area.isBlank()) ? victim.currentAreaName() : area;
        String src = (sourceType == null || sourceType.isBlank()) ? "something" : sourceType;

        for (BotController listener : registry.all()) {
            if (listener == victim || !listener.isAlive() || listener.bot.isSpectator()) continue;
            if (listener.bot.getWorld() != victim.bot.getWorld()) continue;
            if (listener.bot.squaredDistanceTo(victim.bot) > hearSq) continue;
            listener.markPoisonedRisk(suspectBlock, safeArea, now);
            listener.memory.addClue("POISON_WARNING", victim.name,
                    "poisoned from " + src + " in " + safeArea, now, 0.85f);
            if (listener.role == null || !listener.role.canUseKiller()) {
                for (BotMemory.Sighting s : listener.memory.recentSightingsNear(focusPos, 8.0, now, 20L * 40L)) {
                    if (s.uuid().equals(victim.bot.getUuid()) || s.uuid().equals(listener.bot.getUuid())) continue;
                    listener.memory.reportSuspicion(s.uuid(), "near_poison_source", 0.42f, now + GOSSIP_SUSPECT_TTL_TICKS);
                }
            }
        }
    }
}
