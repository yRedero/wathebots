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

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Server-side NLU & conversational router for incoming player STT transcripts
 * ({@link redero.wathebots.net.SpeechPayloads.PlayerSpeechPayload}).
 * Updates nearby bots' memory and ALWAYS dispatches an urgent grounded LLM reply
 * (with {@code [ACTION:...]} capability) from the nearest 1–2 bots in earshot.
 */
public final class SpeechNlu {
    private static final double NORMAL_HEAR_RANGE = 22.0;
    private static final double WHISPER_HEAR_RANGE = 8.0;
    private static final long SUSPECT_TTL_TICKS = 20L * 45L;

    private SpeechNlu() {}

    public static void onPlayerSpeech(ServerPlayerEntity speaker, String rawTranscript, boolean isWhisper) {
        if (speaker == null || !speaker.isAlive() || speaker.isSpectator()) return;
        if (rawTranscript == null) return;
        String transcript = rawTranscript.replace('\n', ' ').trim();
        if (transcript.isEmpty()) return;
        // Ignore Whisper silence hallucinations like "[BLANK_AUDIO]" or "(silence)"
        if (transcript.startsWith("[") && transcript.endsWith("]")
                || transcript.startsWith("(") && transcript.endsWith(")")) {
            return;
        }
        if (transcript.length() > 256) transcript = transcript.substring(0, 256);

        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;

        String lower = transcript.toLowerCase(Locale.ROOT);
        double range = isWhisper ? WHISPER_HEAR_RANGE : NORMAL_HEAR_RANGE;
        double rangeSq = range * range;
        long now = speaker.getServerWorld().getTime();

        List<BotController> listeners = new ArrayList<>();
        for (BotController bot : registry.all()) {
            if (!bot.isAlive() || bot.bot.isSpectator()) continue;
            if (bot.bot.getWorld() != speaker.getWorld()) continue;
            if (bot.bot.squaredDistanceTo(speaker) <= rangeSq) {
                listeners.add(bot);
            }
        }
        if (listeners.isEmpty()) return;

        List<ServerPlayerEntity> mentioned = new ArrayList<>();
        List<String> rosterNames = new ArrayList<>();
        for (ServerPlayerEntity p : speaker.getServerWorld().getPlayers()) {
            if (p.isAlive() && !p.isSpectator()) rosterNames.add(p.getName().getString());
            if (p == speaker) continue;
            String pName = p.getName().getString().toLowerCase(Locale.ROOT);
            if (!pName.isEmpty() && lower.contains(pName)) {
                mentioned.add(p);
            }
        }

        boolean isAccusation = lower.contains("knife") || lower.contains("killed") || lower.contains("killer")
                || lower.contains("murder") || lower.contains("stabbed") || lower.contains("gun")
                || lower.contains("poison") || lower.contains("crowbar") || lower.contains("blood");
        boolean isGreeting = lower.equals("hi") || lower.startsWith("hi ") || lower.startsWith("hey")
                || lower.startsWith("hello") || lower.startsWith("yo ");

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

        BotController gaslightKiller = null;
        for (BotController listener : listeners) {
            listener.memory.addClue("PLAYER_SAID", speaker.getName().getString(),
                    transcript.length() > 80 ? transcript.substring(0, 80) : transcript, now, 0.75f);
            if (isAccusation && !mentioned.isEmpty()) {
                for (ServerPlayerEntity suspect : mentioned) {
                    if (suspect.getUuid().equals(listener.bot.getUuid())) {
                        if (listener.role != null && listener.role.canUseKiller()) {
                            gaslightKiller = listener;
                            if (speakerLowMood) listener.memory.penalizeCredibility(speaker.getUuid(), 0.4f);
                        }
                        continue;
                    }
                    float trust = listener.memory.getTrust(speaker.getUuid());
                    float conf = 0.60f * trust * listener.memory.getCredibility(speaker.getUuid());
                    if (listener.personality.quirk == BotPersonality.Quirk.PARANOID) conf += 0.18f;
                    if (conf > 0.22f) {
                        listener.memory.reportSuspicion(suspect.getUuid(), "player_said", conf, now + SUSPECT_TTL_TICKS);
                    }
                }
            }
        }

        // Prioritize any bot explicitly addressed by name, or an accused killer defending themselves, else nearest 1–2 bots!
        listeners.sort(Comparator.comparingDouble((BotController b) -> {
            boolean named = lower.contains(b.name.toLowerCase(Locale.ROOT));
            return (named ? -1000.0 : 0.0) + b.bot.squaredDistanceTo(speaker);
        }));

        String rosterSnippet = String.join(",", rosterNames.subList(0, Math.min(8, rosterNames.size())));
        if (gaslightKiller != null) {
            gaslightKiller.steering.face(speaker.getEyePos());
            SpeechCoordinator.requestSpeech(
                    gaslightKiller, "gaslight", "GASLIGHT_DEFENSE",
                    speaker.getName().getString(),
                    "Deny accusation; act shocked" + (speakerLowMood ? " and point out they look sleep-deprived/hallucinating" : ""),
                    transcript, speaker.getUuid(), 24.0f, true);
        }

        int maxResponders = listeners.get(0).bot.squaredDistanceTo(speaker) <= 10.0 * 10.0
                ? Math.min(2, listeners.size()) : 1;
        int sent = 0;
        for (BotController responder : listeners) {
            if (responder == gaslightKiller) continue;
            if (sent >= maxResponders) break;
            responder.steering.face(speaker.getEyePos());
            if (isGreeting && !responder.memory.isSuspectedKiller(speaker.getUuid(), now)) {
                responder.steering.triggerHeadNod();
            }
            String tone = isAccusation ? "alert" : isGreeting ? "casual" : "curious";
            float trustInSpeaker = responder.memory.getTrust(speaker.getUuid());
            String detail = String.format(Locale.ROOT, "Speaker=%s(trust=%.2f) Players=%s",
                    speaker.getName().getString(), trustInSpeaker, rosterSnippet);
            SpeechCoordinator.requestSpeech(
                    responder, tone, "PLAYER_CONVERSATION",
                    speaker.getName().getString(),
                    detail,
                    transcript,
                    speaker.getUuid(),
                    24.0f,
                    true); // ALWAYS urgent so player speech is never ignored!
            sent++;
        }
    }
}
