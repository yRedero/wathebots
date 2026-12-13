package redero.wathebots.speech;

import dev.doctor4t.wathe.cca.PlayerMoodComponent;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.config.BotConfig;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Lightweight server-side NLU processing incoming player STT transcripts
 * ({@link redero.wathebots.net.SpeechPayloads.PlayerSpeechPayload}).
 * Updates nearby bots' memory/trust/suspicion and triggers grounded LLM replies.
 */
public final class SpeechNlu {
    private static final double NORMAL_HEAR_RANGE = 22.0;
    private static final double WHISPER_HEAR_RANGE = 8.0;
    private static final long SUSPECT_TTL_TICKS = 20L * 40L;

    private SpeechNlu() {}

    public static void onPlayerSpeech(ServerPlayerEntity speaker, String rawTranscript, boolean isWhisper) {
        if (speaker == null || !speaker.isAlive() || speaker.isSpectator()) return;
        if (rawTranscript == null) return;
        String transcript = rawTranscript.replace('\n', ' ').trim();
        if (transcript.isEmpty()) return;
        if (transcript.length() > 256) transcript = transcript.substring(0, 256);

        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;

        String lower = transcript.toLowerCase(Locale.ROOT);
        double range = isWhisper ? WHISPER_HEAR_RANGE : NORMAL_HEAR_RANGE;
        double rangeSq = range * range;
        long now = speaker.getServerWorld().getTime();

        // Collect alive bots in earshot
        List<BotController> listeners = new ArrayList<>();
        for (BotController bot : registry.all()) {
            if (!bot.isAlive() || bot.bot.isSpectator()) continue;
            if (bot.bot.getWorld() != speaker.getWorld()) continue;
            if (bot.bot.squaredDistanceTo(speaker) <= rangeSq) {
                listeners.add(bot);
            }
        }
        if (listeners.isEmpty()) return;

        // Identify any players mentioned by name in the transcript
        List<ServerPlayerEntity> mentioned = new ArrayList<>();
        for (ServerPlayerEntity p : speaker.getServerWorld().getPlayers()) {
            if (p == speaker) continue;
            String pName = p.getName().getString().toLowerCase(Locale.ROOT);
            if (!pName.isEmpty() && lower.contains(pName)) {
                mentioned.add(p);
            }
        }

        boolean isAccusation = lower.contains("knife") || lower.contains("killed") || lower.contains("killer")
                || lower.contains("murder") || lower.contains("stabbed") || lower.contains("gun")
                || lower.contains("poison") || lower.contains("crowbar");
        boolean isQuestion = lower.contains("?") || lower.contains("where") || lower.contains("who")
                || lower.contains("did you") || lower.contains("anyone") || lower.contains("anybody")
                || lower.contains("saw ") || lower.contains("seen ");
        boolean isGreeting = lower.equals("hi") || lower.startsWith("hi ") || lower.startsWith("hey")
                || lower.startsWith("hello") || lower.startsWith("yo ");
        boolean isBodyAlert = lower.contains("body") || lower.contains("dead") || lower.contains("corpse")
                || lower.contains("skeleton");

        if (BotConfig.get().debugClues) {
            Text dbg = Text.literal("[stt] " + speaker.getName().getString() + ": \"" + transcript + "\"");
            for (ServerPlayerEntity op : speaker.getServer().getPlayerManager().getPlayerList()) {
                if (op.hasPermissionLevel(2)) op.sendMessage(dbg, false);
            }
        }
        LOGGER.info("[wathebots] heard {}: \"{}\" (listeners={})",
                speaker.getName().getString(), transcript, listeners.size());

        boolean speakerLowMood = false;
        try {
            speakerLowMood = PlayerMoodComponent.KEY.get(speaker).isLowerThanMid();
        } catch (Exception ignored) {}

        // Update memory of all listening bots
        for (BotController listener : listeners) {
            listener.memory.addClue("PLAYER_SAID", speaker.getName().getString(),
                    transcript.length() > 80 ? transcript.substring(0, 80) : transcript, now, 0.70f);
            if (isAccusation && !mentioned.isEmpty()) {
                for (ServerPlayerEntity suspect : mentioned) {
                    if (suspect.getUuid().equals(listener.bot.getUuid())) {
                        // Gaslight defense when a killer is accused by a low-mood player!
                        if (listener.role != null && listener.role.canUseKiller() && speakerLowMood) {
                            listener.memory.penalizeCredibility(speaker.getUuid(), 0.4f);
                            SpeechCoordinator.requestSpeech(listener, "gaslight", "GASLIGHT_DEFENSE",
                                    speaker.getName().getString(),
                                    "Deny accusation; suggest " + speaker.getName().getString() + " has low sanity / hallucinating",
                                    transcript, 24.0f, true);
                        }
                        continue;
                    }
                    float trust = listener.memory.getTrust(speaker.getUuid());
                    float conf = 0.55f * trust * listener.memory.getCredibility(speaker.getUuid());
                    if (listener.personality.quirk == BotPersonality.Quirk.PARANOID) conf += 0.18f;
                    if (conf > 0.25f) {
                        listener.memory.reportSuspicion(suspect.getUuid(), "player_said", conf, now + SUSPECT_TTL_TICKS);
                    }
                }
            }
            if (isBodyAlert && !listener.bot.hasVehicle()) {
                listener.moveTo(speaker.getPos(), false);
            }
        }

        // Pick 1–2 nearest bots who can respond via the distributed LLM
        listeners.sort(Comparator.comparingDouble(b -> b.bot.squaredDistanceTo(speaker)));
        int maxResponders = (isQuestion || isGreeting || isAccusation) ? Math.min(2, listeners.size()) : 0;
        for (int i = 0; i < maxResponders; i++) {
            BotController responder = listeners.get(i);
            responder.steering.face(speaker.getEyePos());
            if (isGreeting && !responder.memory.isSuspectedKiller(speaker.getUuid(), now)) {
                responder.steering.triggerHeadNod();
            }
            String tone = isAccusation ? "alert" : isGreeting ? "casual" : "curious";
            String clueType = isAccusation ? "REPLY_ACCUSATION" : isGreeting ? "REPLY_GREETING" : "REPLY_QUESTION";
            SpeechCoordinator.requestSpeech(
                    responder, tone, clueType,
                    speaker.getName().getString(),
                    "Respond directly to what " + speaker.getName().getString() + " just said",
                    transcript, 24.0f, isAccusation);
        }
    }
}
