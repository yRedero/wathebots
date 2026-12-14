package redero.wathebots.speech;

import dev.doctor4t.wathe.index.tag.WatheItemTags;
import net.minecraft.server.network.ServerPlayerEntity;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotMemory;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.game.WatheActions;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Deterministic server-side persuasion evaluator (Item 7: "shoot Boris!").
 *
 * <p>The server always makes the gameplay decision from {@link BotMemory} + {@link BotPersonality}
 * (zero GPS omniscience, deterministic core). The LLM only receives the resulting
 * {@link ShootVerdict} + {@code reasonHint} to phrase the reply naturally in character.</p>
 */
public final class PersuasionEngine {
    public enum ShootVerdict {
        NO_GUN,
        AGREE_SHOOT,
        HESITATE_NEED_PROOF,
        REFUSE_TRUST_TARGET,
        REFUSE_SUSPECT_SPEAKER
    }

    public record ShootEvaluation(ShootVerdict verdict, float score, String reasonHint) {}

    private static final Pattern SHOOT_VERB = Pattern.compile(
            "\\b(shoot|kill|take\\s+out|gun\\s+down|blast|off\\s+with)\\b",
            Pattern.CASE_INSENSITIVE);

    private static final long PRESSURE_WINDOW_TICKS = 20L * 60L; // 60 s follow-up window
    private static final long RECENT_SIGHTING_TICKS = 20L * 45L;
    private static final float AGREE_THRESHOLD = 0.48f;

    /** Tracks last shoot-request tick per (responderUuid, targetUuid) for multi-turn pressure contagion. */
    private static final Map<String, Long> LAST_PRESSURE = new ConcurrentHashMap<>();

    private PersuasionEngine() {}

    /** True if the transcript contains a shoot/kill request verb. */
    public static boolean isShootRequest(String transcript) {
        if (transcript == null || transcript.isBlank()) return false;
        return SHOOT_VERB.matcher(transcript).find();
    }

    /**
     * Resolve the single shoot target from {@link NameResolver.Resolved}:
     * <ul>
     *   <li>{@code "Boris, shoot Clara!"} → {@code primary=Boris, mentioned=[Boris, Clara]} → target is {@code Clara}.</li>
     *   <li>{@code "shoot Boris!"} → {@code mentioned=[Boris]} → target is {@code Boris}.</li>
     * </ul>
     * Returns {@code null} when zero or ambiguous (>1) candidate targets remain.
     */
    public static ServerPlayerEntity pickShootTarget(NameResolver.Resolved resolved, ServerPlayerEntity speaker) {
        if (resolved == null || speaker == null) return null;
        List<ServerPlayerEntity> candidates = new ArrayList<>();
        for (ServerPlayerEntity m : resolved.mentioned()) {
            if (!m.getUuid().equals(speaker.getUuid())) {
                candidates.add(m);
            }
        }
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        if (resolved.primary() != null) {
            List<ServerPlayerEntity> nonPrimary = new ArrayList<>();
            for (ServerPlayerEntity c : candidates) {
                if (!c.getUuid().equals(resolved.primary().getUuid())) {
                    nonPrimary.add(c);
                }
            }
            if (nonPrimary.size() == 1) {
                return nonPrimary.get(0);
            }
        }
        return null;
    }

    /**
     * Deterministically evaluate whether {@code responder} agrees to shoot {@code target}
     * at {@code speaker}'s request. Uses only {@link BotMemory} + {@link BotPersonality}
     * (never reads live world coordinates of {@code target}).
     */
    public static ShootEvaluation evaluateShootRequest(
            BotController responder,
            ServerPlayerEntity speaker,
            ServerPlayerEntity target,
            long now) {
        if (responder == null || speaker == null || target == null) {
            return new ShootEvaluation(ShootVerdict.HESITATE_NEED_PROOF, 0.0f, "unclear request");
        }
        UUID speakerId = speaker.getUuid();
        UUID targetId = target.getUuid();
        String targetName = target.getName().getString();

        // Multi-turn pressure contagion: a second shoot-request within 60 s raises target suspicion before scoring.
        String pressureKey = responder.bot.getUuid() + "->" + targetId;
        Long prevPress = LAST_PRESSURE.put(pressureKey, now);
        boolean pressedAgain = prevPress != null && (now - prevPress) <= PRESSURE_WINDOW_TICKS;
        if (pressedAgain) {
            float speakerWeight = responder.memory.getTrust(speakerId) * responder.memory.getCredibility(speakerId);
            float bump = Math.max(0.28f, Math.min(0.62f, 0.35f + 0.30f * speakerWeight));
            responder.memory.reportSuspicion(targetId, "pressing", bump, now + 20L * 60L);
        }

        boolean hasGun = WatheActions.hasItem(responder.bot, s -> s.isIn(WatheItemTags.GUNS));
        float speakerTrust = responder.memory.getTrust(speakerId);
        float speakerCred = responder.memory.getCredibility(speakerId);
        boolean speakerSuspect = responder.memory.isSuspectedKiller(speakerId, now);

        float targetSus = responder.memory.suspicionConfidence(targetId, now);
        boolean targetSuspect = responder.memory.isSuspectedKiller(targetId, now);
        float targetTrust = responder.memory.getTrust(targetId);
        int targetClean = responder.memory.getCleanSightings(targetId);
        BotMemory.Sighting lastSeen = responder.memory.latestSighting(targetId).orElse(null);
        boolean seenRecently = lastSeen != null && (now - lastSeen.tick()) <= RECENT_SIGHTING_TICKS;

        // 1. Responder has no gun (or is a killer without a gun — deflect without outing role)
        if (!hasGun) {
            if (!seenRecently) {
                return new ShootEvaluation(ShootVerdict.NO_GUN, 0.0f,
                        "you have no gun and haven't even seen " + targetName + " recently");
            }
            return new ShootEvaluation(ShootVerdict.NO_GUN, 0.0f,
                    "you don't carry a gun — tell them you're unarmed");
        }

        // 2. Speaker themselves is suspected (unless overwhelming proof on target)
        if (speakerSuspect && targetSus < 0.80f) {
            responder.memory.adjustTrust(speakerId, -0.08f);
            return new ShootEvaluation(ShootVerdict.REFUSE_SUSPECT_SPEAKER, 0.0f,
                    "you suspect " + speaker.getName().getString() + " yourself and refuse to take orders from them");
        }

        // 3. Target is trusted with clean sightings and no active suspicion
        if (!targetSuspect && targetSus < 0.25f && (targetTrust >= 0.60f || targetClean >= 3)) {
            return new ShootEvaluation(ShootVerdict.REFUSE_TRUST_TARGET, 0.10f,
                    targetName + " has " + targetClean + " clean sightings and you trust them");
        }

        // 4. Deterministic persuasion score from speaker trust/credibility, target evidence, and personality
        BotPersonality p = responder.personality;
        float score = 0.0f;
        score += 0.34f * speakerTrust * speakerCred;
        score += 0.56f * targetSus;
        if (targetSus >= 0.60f) score += 0.08f; // witnessed body/exterior/contraband evidence
        if (pressedAgain) score += 0.12f;
        score -= Math.min(0.28f, targetClean * 0.06f);
        score -= Math.max(0.0f, targetTrust - 0.50f) * 0.35f;
        score += (p.aggression - 0.50f) * 0.22f;
        score -= (p.caution - 0.50f) * 0.20f;
        score += (p.socialness - 0.50f) * 0.06f;
        if (seenRecently) score += 0.05f;

        if (p.quirk == BotPersonality.Quirk.PARANOID) score += 0.14f;
        else if (p.quirk == BotPersonality.Quirk.CALM) score -= 0.12f;
        else if (p.quirk == BotPersonality.Quirk.SHARP) score += (targetSus >= 0.45f ? 0.10f : -0.08f);
        else if (p.quirk == BotPersonality.Quirk.NOSY) score += 0.04f;

        score = Math.max(0.0f, Math.min(1.0f, score));

        if (score >= AGREE_THRESHOLD) {
            String basis = targetSus >= 0.50f
                    ? "you already suspected " + targetName + " and agree to go after them"
                    : String.format(Locale.ROOT, "you trust %s enough to go after %s",
                            speaker.getName().getString(), targetName);
            return new ShootEvaluation(ShootVerdict.AGREE_SHOOT, score, basis);
        }

        // Middle band: hesitate, ask for proof, and keep an eye on target so follow-up pressure can tip them over
        responder.memory.reportSuspicion(targetId, "watch_request", Math.max(targetSus, 0.32f), now + 20L * 45L);
        String hint = targetClean > 0
                ? "not convinced yet — " + targetName + " seemed clean (" + targetClean + " times); ask for real proof"
                : "not enough proof on " + targetName + " yet — hesitate and ask what they saw";
        return new ShootEvaluation(ShootVerdict.HESITATE_NEED_PROOF, score, hint);
    }

    public static void clear() {
        LAST_PRESSURE.clear();
    }
}
