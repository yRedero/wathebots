package redero.wathebots.speech;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotMemory;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.config.BotConfig;
import redero.wathebots.net.SpeechPayloads;
import redero.wathebots.net.SpeechPayloads.BotUtterancePayload;
import redero.wathebots.net.SpeechPayloads.LlmJobPayload;
import redero.wathebots.net.SpeechPayloads.SpeechResultPayload;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Server-side coordinator for distributed client-side LLM phrase generation
 * AND validated {@code [ACTION:...]} gameplay execution.
 */
public final class SpeechCoordinator {
    private static final long BOT_SPEECH_COOLDOWN_TICKS = 20L * 7L;
    private static final Pattern ACTION_TAG = Pattern.compile("\\[ACTION:([^\\]]+)\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEAKED_HEADER = Pattern.compile("^(?:Tone|Event|Context|Recent clues)\\s*:.*$", Pattern.CASE_INSENSITIVE);

    private record PendingJob(
            String requestId,
            UUID speakerId,
            String speakerName,
            UUID promptedById,
            String tone,
            double x,
            double y,
            double z,
            float maxRange,
            long createdTick
    ) {}

    private static final Map<String, PendingJob> PENDING = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_SPOKE_TICK = new ConcurrentHashMap<>();
    private static final AtomicInteger ROUND_ROBIN = new AtomicInteger();
    private static final AtomicLong TOTAL_DISPATCHED = new AtomicLong();
    private static final AtomicLong TOTAL_COMPLETED = new AtomicLong();
    private static final AtomicLong TOTAL_TIMED_OUT = new AtomicLong();
    private static final AtomicLong TOTAL_DROPPED_NO_LLM = new AtomicLong();

    private SpeechCoordinator() {}

    public static void clear() {
        PENDING.clear();
        LAST_SPOKE_TICK.clear();
    }

    /** Periodic sweep called from {@link redero.wathebots.bot.BotRegistry#tick()}. */
    public static void tick(long nowTick) {
        int timeout = Math.max(20, BotConfig.get().speechLlmTimeoutTicks);
        PENDING.entrySet().removeIf(e -> {
            if (nowTick - e.getValue().createdTick() > timeout) {
                TOTAL_TIMED_OUT.incrementAndGet();
                return true;
            }
            return false;
        });
    }

    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            float maxRange,
            boolean urgent) {
        requestSpeech(speaker, tone, clueType, subject, detail, heardPrompt, null, maxRange, urgent);
    }

    /** Request a natural, LLM-generated utterance (and optional {@code [ACTION:...]}) for a bot. */
    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            UUID promptedById,
            float maxRange,
            boolean urgent) {
        MinecraftServer server = speaker.bot.getServer();
        if (server == null) return;
        long now = speaker.bot.getServerWorld().getTime();

        if (!urgent) {
            Long prev = LAST_SPOKE_TICK.get(speaker.bot.getUuid());
            if (prev != null && now - prev < BOT_SPEECH_COOLDOWN_TICKS) return;
        }
        BotConfig cfg = BotConfig.get();
        // Reserve extra capacity for urgent jobs (player replies, screams, bodies) so idle chatter never blocks them
        int limit = Math.max(1, cfg.speechMaxConcurrentJobs) + (urgent ? 4 : 0);
        if (PENDING.size() >= limit) return;

        List<UUID> workers = SpeechPayloads.llmClients();
        if (workers.isEmpty()) {
            TOTAL_DROPPED_NO_LLM.incrementAndGet();
            return;
        }

        ServerPlayerEntity chosen = null;
        int startIdx = Math.floorMod(ROUND_ROBIN.getAndIncrement(), workers.size());
        for (int i = 0; i < workers.size(); i++) {
            UUID wid = workers.get((startIdx + i) % workers.size());
            ServerPlayerEntity candidate = server.getPlayerManager().getPlayer(wid);
            if (candidate != null && candidate.networkHandler != null) {
                chosen = candidate;
                break;
            }
        }
        if (chosen == null) {
            TOTAL_DROPPED_NO_LLM.incrementAndGet();
            return;
        }

        String requestId = UUID.randomUUID().toString();
        String personaTag = speaker.personality.summary();
        String recentClues = summarizeClues(speaker.memory);
        String fullDetail = "Area=" + speaker.currentAreaName()
                + (detail == null || detail.isBlank() ? "" : " | " + detail);
        if (fullDetail.length() > 128) fullDetail = fullDetail.substring(0, 128);

        LlmJobPayload job = new LlmJobPayload(
                requestId,
                speaker.bot.getUuidAsString(),
                speaker.name,
                personaTag.length() > 96 ? personaTag.substring(0, 96) : personaTag,
                tone == null ? "casual" : tone,
                clueType == null ? "CHAT" : clueType,
                subject == null ? "" : subject,
                fullDetail,
                recentClues,
                heardPrompt == null ? "" : (heardPrompt.length() > 256 ? heardPrompt.substring(0, 256) : heardPrompt),
                cfg.speechLanguage == null ? "en" : cfg.speechLanguage);

        if (SpeechPayloads.sendLlmJob(chosen, job)) {
            PENDING.put(requestId, new PendingJob(
                    requestId,
                    speaker.bot.getUuid(),
                    speaker.name,
                    promptedById,
                    job.tone(),
                    speaker.bot.getX(),
                    speaker.bot.getY(),
                    speaker.bot.getZ(),
                    maxRange,
                    now));
            if (!urgent) {
                LAST_SPOKE_TICK.put(speaker.bot.getUuid(), now);
            }
            TOTAL_DISPATCHED.incrementAndGet();
        }
    }

    /** Called when an assigned client returns a generated line via {@link SpeechResultPayload}. */
    public static void onLlmResult(MinecraftServer server, ServerPlayerEntity fromClient, SpeechResultPayload result) {
        PendingJob job = PENDING.remove(result.requestId());
        if (job == null || result.text() == null) return;

        // Extract optional [ACTION:...] directive before stripping it out of the spoken text
        String raw = result.text();
        String actionSpec = null;
        Matcher m = ACTION_TAG.matcher(raw);
        if (m.find()) {
            actionSpec = m.group(1).trim();
            raw = m.replaceAll("").trim();
        }

        String clean = sanitize(raw, job.speakerName());
        if (actionSpec != null && !actionSpec.isEmpty()) {
            final String finalAction = actionSpec;
            server.execute(() -> executeBotAction(server, job, finalAction));
        }
        if (clean.isEmpty()) return;

        TOTAL_COMPLETED.incrementAndGet();
        // Use latest live position of the bot if still alive
        double x = job.x(), y = job.y(), z = job.z();
        ServerPlayerEntity liveSpeaker = server.getPlayerManager().getPlayer(job.speakerId());
        if (liveSpeaker != null) {
            x = liveSpeaker.getX();
            y = liveSpeaker.getY();
            z = liveSpeaker.getZ();
        }

        BotUtterancePayload out = new BotUtterancePayload(
                job.speakerId().toString(),
                job.speakerName(),
                job.speakerId().hashCode(),
                job.tone(),
                clean,
                x, y, z,
                job.maxRange());

        double rangeSq = job.maxRange() * job.maxRange();
        SpeechPayloads.broadcastUtterance(server, out, rangeSq);

        if (BotConfig.get().debugClues) {
            Text dbg = Text.literal("[llm] " + job.speakerName() + " (" + job.tone() + "): " + clean);
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(dbg, false);
            }
        }
        LOGGER.debug("[wathebots] utterance from {} (via {}): {}",
                job.speakerName(), fromClient.getName().getString(), clean);
    }

    private static void executeBotAction(MinecraftServer server, PendingJob job, String actionSpec) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        BotController bot = registry.byUuid(job.speakerId());
        if (bot == null || !bot.isAlive()) return;

        String upper = actionSpec.toUpperCase(Locale.ROOT);
        int eq = actionSpec.indexOf('=');
        String key = (eq >= 0 ? upper.substring(0, eq) : upper).trim();
        String arg = (eq >= 0 ? actionSpec.substring(eq + 1) : "").trim();
        if (key.equals("NONE") || key.isEmpty()) return;

        ServerPlayerEntity prompter = job.promptedById() != null
                ? server.getPlayerManager().getPlayer(job.promptedById()) : null;
        long now = bot.bot.getServerWorld().getTime();
        boolean applied = false;

        switch (key) {
            case "GOTO_CAR", "GOTO", "CHECK_CAR", "INVESTIGATE" -> {
                if (!arg.isEmpty()) {
                    applied = bot.applyLlmGotoLandmark(arg);
                }
            }
            case "FOLLOW", "FOLLOW_PLAYER", "FOLLOW_SPEAKER" -> {
                if (prompter != null) {
                    applied = bot.applyLlmFollow(prompter, 20 * 25);
                }
            }
            case "BACK_AWAY", "FLEE", "STAY_AWAY" -> {
                if (prompter != null) {
                    bot.applyLlmBackAway(prompter.getPos());
                    applied = true;
                }
            }
            case "SUSPECT" -> {
                ServerPlayerEntity target = findPlayerLoose(server, arg);
                if (target != null && !target.getUuid().equals(bot.bot.getUuid())) {
                    float trust = prompter != null ? bot.memory.getTrust(prompter.getUuid()) : 0.55f;
                    float cred = prompter != null ? bot.memory.getCredibility(prompter.getUuid()) : 0.8f;
                    float conf = Math.min(0.85f, 0.55f * trust * cred
                            + (bot.personality.quirk == BotPersonality.Quirk.PARANOID ? 0.18f : 0.0f));
                    if (conf > 0.22f) {
                        bot.memory.reportSuspicion(target.getUuid(), "llm_dialogue", conf, now + 20L * 45L);
                        bot.memory.addClue("SUSPECTED", target.getName().getString(), "from conversation", now, conf);
                        applied = true;
                    }
                }
            }
            case "VOUCH", "TRUST" -> {
                ServerPlayerEntity target = findPlayerLoose(server, arg);
                if (target != null && !target.getUuid().equals(bot.bot.getUuid())) {
                    float trust = prompter != null ? bot.memory.getTrust(prompter.getUuid()) : 0.5f;
                    if (trust >= 0.40f) {
                        bot.memory.recordVouch(target.getUuid());
                        applied = true;
                    }
                }
            }
        }

        if (applied) {
            LOGGER.info("[wathebots] {} executed LLM action [{}]", bot.name, actionSpec);
            if (BotConfig.get().debugClues) {
                Text dbg = Text.literal("[action] " + bot.name + " -> " + actionSpec);
                for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                    if (p.hasPermissionLevel(2)) p.sendMessage(dbg, false);
                }
            }
        }
    }

    private static ServerPlayerEntity findPlayerLoose(MinecraftServer server, String rawName) {
        if (rawName == null || rawName.isBlank()) return null;
        String needle = rawName.trim().toLowerCase(Locale.ROOT);
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            String n = p.getName().getString().toLowerCase(Locale.ROOT);
            if (n.equals(needle) || n.startsWith(needle) || needle.contains(n)) {
                return p;
            }
        }
        return null;
    }

    private static String sanitize(String raw, String speakerName) {
        if (raw == null) return "";
        String s = raw.replace('\n', ' ').replace('\r', ' ').replace("*", "").trim();
        if (LEAKED_HEADER.matcher(s).matches() || s.contains("Event:") || s.contains("Recent clues:")) {
            return "";
        }
        // Strip leading "BotName: " if the LLM prefixed its own name
        if (speakerName != null && s.toLowerCase(Locale.ROOT).startsWith(speakerName.toLowerCase(Locale.ROOT) + ":")) {
            s = s.substring(speakerName.length() + 1).trim();
        }
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.contains("wathe:") || lower.contains("killerbehavior") || lower.contains("system prompt")) {
            return "";
        }
        if (s.length() > 190) s = s.substring(0, 190).trim();
        return s;
    }

    private static String summarizeClues(BotMemory memory) {
        var clues = memory.recentClues();
        if (clues.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int start = Math.max(0, clues.size() - 4);
        for (int i = start; i < clues.size(); i++) {
            var c = clues.get(i);
            if (!sb.isEmpty()) sb.append("; ");
            sb.append(c.type()).append(':').append(c.subject()).append('(').append(c.detail()).append(')');
        }
        return sb.length() > 256 ? sb.substring(0, 256) : sb.toString();
    }

    public static String status() {
        return String.format(Locale.ROOT,
                "llmWorkers=%d pending=%d dispatched=%d completed=%d timedOut=%d droppedNoLlm=%d lang=%s",
                SpeechPayloads.llmClients().size(),
                PENDING.size(),
                TOTAL_DISPATCHED.get(),
                TOTAL_COMPLETED.get(),
                TOTAL_TIMED_OUT.get(),
                TOTAL_DROPPED_NO_LLM.get(),
                BotConfig.get().speechLanguage);
    }
}
