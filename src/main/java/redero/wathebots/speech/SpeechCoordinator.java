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
import redero.wathebots.speech.SpeechScheduler.Lane;
import redero.wathebots.speech.SpeechScheduler.Priority;
import redero.wathebots.speech.SpeechScheduler.SpeechJob;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Server-side facade for bot speech (P5a): builds {@link SpeechJob}s from event
 * call sites and hands them to the {@link SpeechScheduler}, plus the LLM-result
 * pipeline (sanitize, {@code [ACTION:...]} execution, utterance broadcast).
 *
 * <p>Lane split (spec B.1): player-prompted jobs and (optionally promoted)
 * ambient events go <b>conversational</b> (client LLM); everything else is
 * <b>simulated</b> straight from the {@link PhraseBank} — the train always talks,
 * even with zero LLM clients online.
 */
public final class SpeechCoordinator {
    /** Clue types that always mean "a player is waiting" → conversational lane. */
    private static final Set<String> CONVERSATIONAL_CLUE_TYPES = Set.of(
            "PLAYER_CONVERSATION", "GASLIGHT_DEFENSE", "MANUAL_SAY",
            "PERSUASION_AGREE_SHOOT", "PERSUASION_HESITATE_NEED_PROOF",
            "PERSUASION_REFUSE_TRUST_TARGET", "PERSUASION_REFUSE_SUSPECT_SPEAKER",
            "PERSUASION_NO_GUN");

    private static final Pattern ACTION_TAG = Pattern.compile("\\[ACTION:([^\\]]+)\\]", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEAKED_HEADER = Pattern.compile("^(?:Tone|Event|Context|Recent clues|Memory|Info)\\s*:.*$", Pattern.CASE_INSENSITIVE);
    /** P5c: always-blocked meta / secret-role self-outing phrases. */
    private static final Pattern ROLE_LEAK_META = Pattern.compile(
            "(?i)\\b(?:i\\s*(?:am|'m|m)\\s+(?:the|a)\\s+(?:killer|murderer|vigilante|assassin)"
                    + "|as\\s+(?:the|a)\\s+(?:killer|vigilante)"
                    + "|my\\s+(?:secret\\s+)?role\\b"
                    + "|my\\s+job\\s+is\\s+to\\s+kill"
                    + "|killer\\s+team|fellow\\s+killer|my\\s+teammate"
                    + "|system\\s+prompt|language\\s+model)\\b");
    /** P5c: contraband/weapon words that must be backed by MemoryDigest, detail, or player speech. */
    private static final List<String> CONTRABAND_WORDS = List.of(
            "knife", "crowbar", "poison", "scorpion", "body bag", "lockpick", "grenade", "psycho", "revolver");
    private static final AtomicLong LEAK_GUARD_HITS = new AtomicLong();

    /** Ring buffer of recent utterances for {@code /wathebots speech transcript}: {tick, speaker, lane, tone, text}. */
    private static final java.util.Deque<String[]> TRANSCRIPT = new java.util.concurrent.ConcurrentLinkedDeque<>();
    private static final int TRANSCRIPT_MAX = 64;

    private SpeechCoordinator() {}

    public static void clear() {
        SpeechScheduler.clear();
    }

    /** Periodic sweep called from {@link redero.wathebots.bot.BotRegistry#tick()}. */
    public static void tick(long nowTick) {
        SpeechScheduler.tick(nowTick);
        SpeechNlu.tick(nowTick); // P5b: deferred bystander murmurs / delayed reactions
    }

    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            float maxRange,
            Priority priority) {
        requestSpeech(speaker, tone, clueType, subject, detail, heardPrompt, null, maxRange, priority, false);
    }

    /**
     * Request an utterance for a bot. Player-prompted jobs ({@code promptedById != null})
     * take the conversational lane; {@code greeting} picks the offline fallback line.
     */
    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            UUID promptedById,
            float maxRange,
            Priority priority,
            boolean greeting) {
        requestSpeech(speaker, tone, clueType, subject, detail, heardPrompt,
                null, promptedById, maxRange, priority, greeting);
    }

    /** Full form with an explicit {@link PhraseBank} key override (e.g. SMALL_TALK variants). */
    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            String phraseKey,
            UUID promptedById,
            float maxRange,
            Priority priority,
            boolean greeting) {
        requestSpeech(speaker, tone, clueType, subject, detail, heardPrompt, phraseKey,
                promptedById, maxRange, priority, greeting, null);
    }

    /** Full form plus an optional area hint (P5b testimony: where the subject was sighted). */
    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            String phraseKey,
            UUID promptedById,
            float maxRange,
            Priority priority,
            boolean greeting,
            String areaHint) {
        byte mode = promptedById != null ? LlmJobPayload.MODE_CONVERSATION
                : (priority == Priority.P0_INTERRUPT || priority == Priority.P2_REACTIVE
                ? LlmJobPayload.MODE_REACTION : LlmJobPayload.MODE_REPORT);
        ServerPlayerEntity partner = (promptedById != null && speaker.bot.getServer() != null)
                ? speaker.bot.getServer().getPlayerManager().getPlayer(promptedById) : null;
        long now = speaker.bot.getServerWorld() != null ? speaker.bot.getServerWorld().getTime() : 0L;
        boolean isPersuasion = clueType != null && clueType.startsWith("PERSUASION_");
        int mask = (promptedById != null && !isPersuasion)
                ? computeAllowedActionsMask(speaker, partner, "", now) : 0;
        requestSpeech(speaker, tone, clueType, subject, detail, heardPrompt, phraseKey,
                promptedById, maxRange, priority, greeting, areaHint, mode, "", mask, 0);
    }

    /** P5c full form with explicit LLM mode, intent, server-pre-gated action mask, and DialogueSession id. */
    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            String phraseKey,
            UUID promptedById,
            float maxRange,
            Priority priority,
            boolean greeting,
            String areaHint,
            byte mode,
            String intent,
            int allowedActionsMask,
            int sessionId) {
        MinecraftServer server = speaker.bot.getServer();
        if (server == null) return;
        long now = speaker.bot.getServerWorld().getTime();

        boolean llmOnline = !SpeechPayloads.llmClients().isEmpty();
        boolean conversational = llmOnline && (promptedById != null
                || CONVERSATIONAL_CLUE_TYPES.contains(clueType == null ? "" : clueType));
        if (!conversational && priority.ordinal() >= Priority.P2_REACTIVE.ordinal()
                && BotConfig.get().speechLlmForAmbient
                && !SpeechPayloads.llmClients().isEmpty()
                && ThreadLocalRandom.current().nextDouble() < 0.25) {
            // B.4 promotion: a fraction of Lane-S events rides the LLM for richness when one is online.
            conversational = true;
        }

        SpeechScheduler.submit(SpeechScheduler.newJob(
                priority,
                conversational ? Lane.CONVERSATIONAL : Lane.SIMULATED,
                now,
                speaker,
                tone, clueType, subject, detail, heardPrompt,
                phraseKey, promptedById, maxRange, greeting, areaHint,
                mode, intent, allowedActionsMask, sessionId));
    }

    /**
     * P5c: compute the exact bitmask of actions legal for {@code bot} right now.
     * Both the client prompt and server execution honor this mask so speech never
     * contradicts actual bot behavior.
     */
    public static int computeAllowedActionsMask(BotController bot, ServerPlayerEntity partner, String intent, long now) {
        if (bot == null) return 0;
        int mask = LlmJobPayload.ACT_GOTO_CAR | LlmJobPayload.ACT_SUSPECT
                | LlmJobPayload.ACT_VOUCH | LlmJobPayload.ACT_BACK_AWAY;
        if (partner != null) {
            if (bot.isFollowing(partner.getUuid())) {
                mask |= LlmJobPayload.ACT_STOP_FOLLOW;
            } else {
                boolean suspected = bot.memory.isSuspectedKiller(partner.getUuid(), now);
                boolean isKiller = bot.role != null && bot.role.canUseKiller();
                if (isKiller || (!suspected && bot.memory.getTrust(partner.getUuid()) >= 0.35f)) {
                    mask |= LlmJobPayload.ACT_FOLLOW;
                }
            }
        }
        if (bot.lastBodyOrCluePos() != null) {
            mask |= LlmJobPayload.ACT_LEAD_TO_CLUE;
        }
        return mask;
    }

    /** Called when an assigned client returns a generated line via {@link SpeechResultPayload}. */
    public static void onLlmResult(MinecraftServer server, ServerPlayerEntity fromClient, SpeechResultPayload result) {
        SpeechScheduler.onLlmResult(server, fromClient, result);
    }

    // ------------------------------------------------------------------ LLM result pipeline (called by the scheduler)

    /**
     * Sanitize a raw LLM line, execute any {@code [ACTION:...]} directive and broadcast
     * the final utterance. Returns the clean text, or {@code null} when nothing survived.
     */
    static String processLlmResult(MinecraftServer server, ServerPlayerEntity fromClient,
                                   SpeechJob job, String raw, String digest, int retries) {
        // Extract optional [ACTION:...] directive before stripping it out of the spoken text
        String actionSpec = null;
        String body = raw;
        Matcher m = ACTION_TAG.matcher(body);
        if (m.find()) {
            actionSpec = m.group(1).trim();
            body = m.replaceAll("").trim();
        }

        String clean = sanitize(body, job.speaker().name);
        if (clean.isEmpty()) return null;

        // P5c: Unbacked-Role Leak Guard — block secret-role self-outing or ungrounded contraband slips
        String leakReason = checkLeakGuard(job, clean, digest);
        if (leakReason != null) {
            LEAK_GUARD_HITS.incrementAndGet();
            LOGGER.warn("[wathebots] leak guard blocked line from {} ({}): \"{}\"",
                    job.speaker().name, leakReason, clean);
            long now = server != null && server.getOverworld() != null ? server.getOverworld().getTime() : 0L;
            if (SpeechScheduler.retryRewrite(server, job,
                    "REWRITE: speak like an ordinary passenger; NEVER mention roles, teams, or weapons you haven't seen",
                    retries, now)) {
                return null;
            }
            String safe = PhraseBank.shrug(job.speaker(), job.greeting());
            if (safe != null && !safe.isBlank()) {
                emitUtterance(job.speaker(), job.tone(), job.maxRange(), job.priority().ordinal(),
                        safe, 'C', "LEAK_FALLBACK");
            }
            return safe;
        }

        if (actionSpec != null && !actionSpec.isEmpty()) {
            final String finalAction = actionSpec;
            server.execute(() -> executeBotAction(server, job, finalAction));
        }

        emitUtterance(job.speaker(), job.tone(), job.maxRange(), job.priority().ordinal(), clean, 'C',
                job.phraseKey() != null ? job.phraseKey() : "LLM");
        LOGGER.debug("[wathebots] utterance from {} (via {}): {}",
                job.speaker().name, fromClient.getName().getString(), clean);
        return clean;
    }

    /** Returns a short violation reason if {@code text} leaks role/unbacked contraband, else {@code null}. */
    private static String checkLeakGuard(SpeechJob job, String text, String digest) {
        BotConfig cfg = BotConfig.get();
        if (!cfg.speechLeakGuard || text == null || text.isBlank()) return null;
        if (ROLE_LEAK_META.matcher(text).find()) {
            return "role_meta";
        }
        boolean isKiller = job.speaker() != null && job.speaker().role != null
                && job.speaker().role.canUseKiller();
        if (!cfg.speechLeakGuardHardcore && !isKiller) return null;

        String lowerOut = text.toLowerCase(Locale.ROOT);
        String grounding = ((digest == null ? "" : digest) + " "
                + (job.detail() == null ? "" : job.detail()) + " "
                + (job.heardPrompt() == null ? "" : job.heardPrompt())).toLowerCase(Locale.ROOT);
        for (String word : CONTRABAND_WORDS) {
            if (containsWord(lowerOut, word) && !grounding.contains(word)) {
                return "unbacked_" + word.replace(' ', '_');
            }
        }
        return null;
    }

    private static boolean containsWord(String haystack, String needle) {
        int idx = haystack.indexOf(needle);
        while (idx >= 0) {
            boolean leftOk = idx == 0 || !Character.isLetterOrDigit(haystack.charAt(idx - 1));
            int end = idx + needle.length();
            boolean rightOk = end >= haystack.length() || !Character.isLetterOrDigit(haystack.charAt(end));
            if (leftOk && rightOk) return true;
            idx = haystack.indexOf(needle, idx + 1);
        }
        return false;
    }

    /**
     * Broadcast one finalized utterance (Lane S phrase, Lane C shrug or LLM line)
     * to all clients within earshot. {@code priorityOrdinal} is the scheduler priority
     * (0 = P0 interrupt → client plays it immediately and ducks other voices);
     * {@code lane} is 'S' or 'C' for telemetry.
     */
    static void emitUtterance(BotController speaker, String tone, float maxRange, int priorityOrdinal,
                              String text, char lane, String phraseKey) {
        MinecraftServer server = speaker.bot.getServer();
        if (server == null) return;

        double x = speaker.bot.getX(), y = speaker.bot.getY(), z = speaker.bot.getZ();
        ServerPlayerEntity live = server.getPlayerManager().getPlayer(speaker.bot.getUuid());
        if (live != null) {
            x = live.getX();
            y = live.getY();
            z = live.getZ();
        }

        BotUtterancePayload out = new BotUtterancePayload(
                speaker.bot.getUuidAsString(),
                speaker.name,
                speaker.bot.getUuid().hashCode(),
                tone == null ? "casual" : tone,
                priorityOrdinal,
                text,
                x, y, z,
                maxRange);
        SpeechPayloads.broadcastUtterance(server, out, maxRange * maxRange);

        long tick = speaker.bot.getServerWorld() != null ? speaker.bot.getServerWorld().getTime() : 0L;
        TRANSCRIPT.addLast(new String[]{String.valueOf(tick), speaker.name, String.valueOf(lane),
                tone == null ? "casual" : tone,
                phraseKey == null ? "-" : phraseKey, text});
        while (TRANSCRIPT.size() > TRANSCRIPT_MAX) TRANSCRIPT.pollFirst();

        // A.6/A.7: names spoken aloud become HEARSAY/MENTIONED clues for listeners
        // (and accusations about a bot land in that bot's own memory).
        try {
            SpeechNlu.onBotUtterance(speaker, text, tick);
        } catch (Throwable t) {
            LOGGER.warn("[wathebots] hearsay scan failed", t);
        }

        if (BotConfig.get().debugClues) {
            Text dbg = Text.literal("[speech] " + speaker.name + " lane=" + lane
                    + " tone=" + (tone == null ? "casual" : tone) + ": " + text);
            for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(dbg, false);
            }
        }
        LOGGER.debug("[wathebots] speech lane={} {} ({}): {}", lane, speaker.name,
                tone == null ? "casual" : tone, text);
    }

    // ------------------------------------------------------------------ [ACTION:...] execution

    private static void executeBotAction(MinecraftServer server, SpeechJob job, String actionSpec) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        BotController bot = registry.byUuid(job.speaker().bot.getUuid());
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

        int mask = job.allowedActionsMask();
        switch (key) {
            case "GOTO_CAR", "GOTO", "CHECK_CAR", "INVESTIGATE" -> {
                if ((mask & LlmJobPayload.ACT_GOTO_CAR) != 0 && !arg.isEmpty()) {
                    applied = bot.applyLlmGotoLandmark(arg);
                }
            }
            case "FOLLOW", "FOLLOW_PLAYER", "FOLLOW_SPEAKER" -> {
                if ((mask & LlmJobPayload.ACT_FOLLOW) != 0 && prompter != null) {
                    applied = bot.applyLlmFollow(prompter, 20 * 25);
                }
            }
            case "STOP_FOLLOW", "STAY", "SPLIT_UP" -> {
                if ((mask & LlmJobPayload.ACT_STOP_FOLLOW) != 0) {
                    applied = bot.applyLlmStopFollow();
                }
            }
            case "LEAD_TO_CLUE", "SHOW_BODY", "LEAD" -> {
                if ((mask & LlmJobPayload.ACT_LEAD_TO_CLUE) != 0) {
                    applied = bot.applyLlmLeadToClue(prompter);
                }
            }
            case "BACK_AWAY", "FLEE", "STAY_AWAY" -> {
                if ((mask & LlmJobPayload.ACT_BACK_AWAY) != 0 && prompter != null) {
                    bot.applyLlmBackAway(prompter.getPos());
                    applied = true;
                }
            }
            case "SUSPECT" -> {
                if ((mask & LlmJobPayload.ACT_SUSPECT) != 0) {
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
            }
            case "VOUCH", "TRUST" -> {
                if ((mask & LlmJobPayload.ACT_VOUCH) != 0) {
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

    /** Last-4-clues digest for the LLM job payload (replaced by MemoryDigest in P5c). */
    static String summarizeClues(BotMemory memory) {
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

    public static long leakGuardHits() {
        return LEAK_GUARD_HITS.get();
    }

    public static String status() {
        return String.format(Locale.ROOT, "llmWorkers=%d(idle=%d) sessions=%d leakGuard=%d | %s | %s",
                SpeechPayloads.llmClients().size(),
                SpeechPayloads.idleLlmWorkerCount(),
                DialogueSession.activeCount(),
                LEAK_GUARD_HITS.get(),
                SpeechScheduler.status(),
                SpeechNlu.telemetry());
    }

    /** Snapshot of the recent-utterance ring buffer (tick, speaker, lane, tone, text). */
    public static java.util.List<String[]> transcript() {
        return java.util.List.copyOf(TRANSCRIPT);
    }
}