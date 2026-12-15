package redero.wathebots.speech;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.Vec3d;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotPhase;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.config.BotConfig;
import redero.wathebots.net.SpeechPayloads;
import redero.wathebots.net.SpeechPayloads.BotUtterancePayload;
import redero.wathebots.net.SpeechPayloads.LlmJobPayload;
import redero.wathebots.net.SpeechPayloads.SpeechResultPayload;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * P5a chatter scheduler (spec E.1–E.4): priority queue + global utterance budget
 * + per-bot cooldowns + round-start stagger, replacing the old drop-on-full logic.
 *
 * <ul>
 *   <li><b>P0</b> interrupt (scream, body, urgent accusation) — bypasses cooldown &
 *       window budget, globally capped at 1 per 2 s.</li>
 *   <li><b>P1</b> conversational (Lane-C replies, admin say) — bypasses per-bot
 *       cooldown, delayed (not dropped) when the window is full.</li>
 *   <li><b>P2</b> reactive (heard sounds, doors, hallways) — TTL 20 s.</li>
 *   <li><b>P3</b> topic (D.4 starters — wired in P5c) — TTL 45 s.</li>
 *   <li><b>P4</b> ambient (smalltalk, round-start murmur, endgame) — TTL 90 s,
 *       budget halved during the 90 s settling phase, gated per bot by
 *       {@code firstWordsDelay} (20–160 s, personality-scaled, uuid-hashed).</li>
 * </ul>
 *
 * <p>Lane split: {@link Lane#SIMULATED} jobs are played straight from the
 * {@link PhraseBank} (no LLM needed — the train always talks); {@link Lane#CONVERSATIONAL}
 * jobs are dispatched to a client LLM worker and fall back to a Lane-S shrug when
 * none is online or the job times out.
 */
public final class SpeechScheduler {
    public enum Priority { P0_INTERRUPT, P1_CONVERSATIONAL, P2_REACTIVE, P3_TOPIC, P4_AMBIENT }
    public enum Lane { SIMULATED, CONVERSATIONAL }

    /**
     * One queued speech request. Immutable; built by {@link SpeechCoordinator#requestSpeech}.
     *
     * @param phraseKey optional {@link PhraseBank} key override (e.g. SMALL_TALK variant)
     * @param greeting  player greeted us → offline fallback uses a greeting reply, not a shrug
     */
    public record SpeechJob(
            long seq,
            Priority priority,
            Lane lane,
            long createdTick,
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
            String phraseKey,
            UUID promptedById,
            float maxRange,
            boolean greeting,
            boolean opening,
            Vec3d originPos,
            String originArea,
            byte mode,
            String intent,
            int allowedActionsMask,
            int sessionId
    ) {}

    private record PendingLlm(SpeechJob job, long dispatchedTick, UUID workerId, int retries, String digest) {}

    private static final Object LOCK = new Object();
    private static final Deque<SpeechJob> QUEUE = new ArrayDeque<>();
    private static final Deque<Long> WINDOW = new ArrayDeque<>();
    private static final Map<String, PendingLlm> PENDING = new ConcurrentHashMap<>();

    private static final Map<UUID, Long> LAST_SPOKE = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> FIRST_WORDS = new ConcurrentHashMap<>();
    private static final Map<String, Long> TOPIC_LAST = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> SPOKEN_THIS_ROUND = new ConcurrentHashMap<>();
    private static final Set<UUID> OPENING_QUEUED = ConcurrentHashMap.newKeySet();

    private static final int MAX_QUEUE = 24;
    private static final long TOPIC_DEDUPE_TICKS = 600;     // 30 s
    private static final long MIN_OPENING_GAP_TICKS = 300;  // 15 s between two round openings
    private static final long P0_GLOBAL_GAP_TICKS = 40;     // 2 s
    private static final long ENDGAME_ROLL_INTERVAL = 1200; // 60 s
    private static final long LOBBY_BUDGET_TICKS = 400;     // lobby: 1 utterance per 20 s
    /** Keys whose line only makes sense where the moment happened (dequeue-time proximity check). */
    private static final Set<String> SPATIAL_KEYS = Set.of("HALLWAY_EXCUSE", "DOOR_JAMMED_OPEN", "SIT_TOGETHER");

    private static final AtomicLong SEQ = new AtomicLong();
    private static final AtomicLong LANE_S_PLAYED = new AtomicLong();
    private static final AtomicLong LANE_C_DISPATCHED = new AtomicLong();
    private static final AtomicLong LANE_C_COMPLETED = new AtomicLong();
    private static final AtomicLong SHRUGS = new AtomicLong();
    private static final AtomicLong EVICTED = new AtomicLong();
    private static final AtomicLong STALE_DROPPED = new AtomicLong();
    private static final AtomicLong VALIDITY_DROPPED = new AtomicLong();

    private static long roundStartTick = Long.MIN_VALUE / 4;
    private static long lastOpeningTick = Long.MIN_VALUE / 4;
    private static long lastP0Tick = Long.MIN_VALUE / 4;
    private static long lastEndgameRollTick = Long.MIN_VALUE / 4;
    private static volatile long lastNow;

    private SpeechScheduler() {}

    // ------------------------------------------------------------------ lifecycle

    /** Called from WatheGameBridge on ON_FINISH_INITIALIZE: fresh staggered round. */
    public static void onRoundStart(MinecraftServer server) {
        long now = server.getOverworld().getTime();
        synchronized (LOCK) {
            QUEUE.clear();
            WINDOW.clear();
        }
        TOPIC_LAST.clear();
        SPOKEN_THIS_ROUND.clear();
        LAST_SPOKE.clear();
        OPENING_QUEUED.clear();
        SpeechNlu.clear(); // P5b: per-round addressing/testimony telemetry & cooldowns
        DialogueSession.clear(); // P5c: per-round multi-turn dialogue sessions
        lastOpeningTick = Long.MIN_VALUE / 4;
        lastP0Tick = Long.MIN_VALUE / 4;
        roundStartTick = now;
        lastEndgameRollTick = now;

        // P5b F.4: refresh every client's roster cache (Whisper initial_prompt biasing).
        SpeechPayloads.broadcastRoster(server);

        // Per-bot first-words delay (E.4): early birds (social) 20–60 s, late bloomers 90–160 s,
        // position inside the band seeded from the bot's uuid hash so timers never align.
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        for (BotController bot : registry.all()) {
            float social = Math.min(1.0f, Math.max(0.0f, bot.personality.socialness));
            float h = stableUnit(bot.bot.getUuid());
            long lo = Math.round((90.0 - 70.0 * social) * 20L);
            long hi = Math.round((160.0 - 100.0 * social) * 20L);
            FIRST_WORDS.put(bot.bot.getUuid(), now + lo + (long) (h * (hi - lo)));
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            QUEUE.clear();
            WINDOW.clear();
        }
        PENDING.clear();
        TOPIC_LAST.clear();
        SPOKEN_THIS_ROUND.clear();
        LAST_SPOKE.clear();
        FIRST_WORDS.clear();
        OPENING_QUEUED.clear();
        PhraseBank.clear();
        DialogueSession.clear();
        roundStartTick = Long.MIN_VALUE / 4;
        lastOpeningTick = Long.MIN_VALUE / 4;
        lastP0Tick = Long.MIN_VALUE / 4;
        lastEndgameRollTick = Long.MIN_VALUE / 4;
    }

    /** World tick the current round started at (sentinel when never started / lobby). */
    public static long roundStartTick() {
        return roundStartTick;
    }

    // ------------------------------------------------------------------ submission

    /** Enqueue a job (called from the server thread or a packet thread). */
    public static void submit(SpeechJob job) {
        // Topic dedupe (E.1): no two bots on the same (clueType, subject) within 30 s
        // unless the job is a response (player-prompted / conversational lane).
        if (job.promptedById() == null && job.lane() == Lane.SIMULATED
                && job.priority().ordinal() >= Priority.P2_REACTIVE.ordinal()) {
            String topicKey = topicKey(job);
            Long prev = TOPIC_LAST.get(topicKey);
            long now = job.createdTick();
            if (prev != null && now - prev < TOPIC_DEDUPE_TICKS) return;
        }

        synchronized (LOCK) {
            QUEUE.addLast(job);
            // Evict the oldest job of the lowest priority class present (never P0/P1 over P2+).
            while (QUEUE.size() > MAX_QUEUE) {
                SpeechJob victim = oldestOfLowestPriority();
                if (victim == null) break;
                QUEUE.remove(victim);
                EVICTED.incrementAndGet();
            }
        }
    }

    /** Convenience factory used by {@link SpeechCoordinator}. */
    public static SpeechJob newJob(
            Priority priority, Lane lane, long createdTick, BotController speaker,
            String tone, String clueType, String subject, String detail, String heardPrompt,
            String phraseKey, UUID promptedById, float maxRange, boolean greeting) {
        return newJob(priority, lane, createdTick, speaker, tone, clueType, subject, detail,
                heardPrompt, phraseKey, promptedById, maxRange, greeting, null);
    }

    /**
     * Full factory with an optional {@code areaHint}: testimony lines name the area where the
     * subject was <em>sighted</em>, not where the witness currently stands.
     */
    public static SpeechJob newJob(
            Priority priority, Lane lane, long createdTick, BotController speaker,
            String tone, String clueType, String subject, String detail, String heardPrompt,
            String phraseKey, UUID promptedById, float maxRange, boolean greeting, String areaHint) {
        byte defaultMode = promptedById != null ? LlmJobPayload.MODE_CONVERSATION
                : (priority == Priority.P0_INTERRUPT || priority == Priority.P2_REACTIVE
                ? LlmJobPayload.MODE_REACTION : LlmJobPayload.MODE_REPORT);
        return newJob(priority, lane, createdTick, speaker, tone, clueType, subject, detail,
                heardPrompt, phraseKey, promptedById, maxRange, greeting, areaHint,
                defaultMode, "", 0, 0);
    }

    /** P5c full factory with explicit mode, intent, pre-gated action mask, and DialogueSession id. */
    public static SpeechJob newJob(
            Priority priority, Lane lane, long createdTick, BotController speaker,
            String tone, String clueType, String subject, String detail, String heardPrompt,
            String phraseKey, UUID promptedById, float maxRange, boolean greeting, String areaHint,
            byte mode, String intent, int allowedActionsMask, int sessionId) {
        boolean opening = !SPOKEN_THIS_ROUND.containsKey(speaker.bot.getUuid());
        // Dequeue-time spatial validity (P5a.2): proximity keys remember where the moment happened.
        Vec3d origin = null;
        String area = null;
        if (clueType != null && SPATIAL_KEYS.contains(clueType) && speaker.bot != null) {
            origin = speaker.bot.getPos();
            area = speaker.currentAreaName();
        }
        if (areaHint != null && !areaHint.isBlank()) area = areaHint;
        return new SpeechJob(SEQ.incrementAndGet(), priority, lane, createdTick, speaker,
                tone, clueType, subject, detail, heardPrompt, phraseKey, promptedById,
                maxRange, greeting, opening, origin, area, mode,
                intent == null ? "" : intent, allowedActionsMask, sessionId);
    }

    // ------------------------------------------------------------------ ticking

    /** Periodic sweep + drain, called from {@link SpeechCoordinator#tick(long)}. */
    public static void tick(long now) {
        lastNow = now;
        BotConfig cfg = BotConfig.get();

        // 1. Stale-drop queue entries past their class TTL (E.2: never play late out of context)
        //    and dequeue-time spatial/context validity checks (P5a.2).
        synchronized (LOCK) {
            QUEUE.removeIf(j -> {
                if (now - j.createdTick() > ttlTicks(j.priority())) {
                    STALE_DROPPED.incrementAndGet();
                    return true;
                }
                if (!contextValid(j)) {
                    VALIDITY_DROPPED.incrementAndGet();
                    return true;
                }
                return false;
            });
        }

        // 2. P5c: expire idle DialogueSessions & retry/shrug timed-out in-flight LLM jobs.
        DialogueSession.tick(now);
        int timeout = Math.max(20, cfg.speechLlmTimeoutTicks);
        for (Map.Entry<String, PendingLlm> e : PENDING.entrySet()) {
            PendingLlm p = e.getValue();
            if (now - p.dispatchedTick() > timeout) {
                if (PENDING.remove(e.getKey(), p)) {
                    MinecraftServer srv = p.job().speaker() != null && p.job().speaker().bot != null
                            ? p.job().speaker().bot.getServer() : null;
                    // One failover retry on a different online worker before shrugging
                    ServerPlayerEntity failover = (p.retries() < 1 && srv != null)
                            ? pickWorker(srv, p.workerId()) : null;
                    if (failover != null && !failover.getUuid().equals(p.workerId())) {
                        LlmJobPayload retryPayload = buildLlmJob(p.job(), now);
                        if (retryPayload != null && SpeechPayloads.sendLlmJob(failover, retryPayload)) {
                            PENDING.put(retryPayload.requestId(),
                                    new PendingLlm(p.job(), now, failover.getUuid(), p.retries() + 1, retryPayload.digest()));
                            continue;
                        }
                    }
                    playShrug(p.job(), now);
                    DialogueSession.onTimeoutOrAbort(p.job().speaker(), p.job().promptedById(), p.job().sessionId(), now);
                }
            }
        }

        // 3. Endgame tension roll (B.2 ENDGAME): few players left, late in the round.
        maybeEndgameRoll(now);

        // 3b. E.4 opening murmur: each bot gets exactly one staggered ROUND_START line
        // once its hash-seeded first-words delay has elapsed.
        maybeOpeningMurmur(now);

        // 4. Drain: admit the best job while budget & rules allow.
        for (int guard = 0; guard < 4; guard++) {
            SpeechJob best;
            synchronized (LOCK) {
                best = pickAdmissible(now, cfg);
                if (best != null) QUEUE.remove(best);
            }
            if (best == null) break;
            dispatch(best, now);
        }
    }

    private static void dispatch(SpeechJob job, long now) {
        if (job.lane() == Lane.SIMULATED) {
            String key = job.phraseKey() != null ? job.phraseKey() : defaultBankKey(job);
            String line = PhraseBank.pick(job.speaker(), key, job.tone(), job.subject(),
                    job.originArea() != null && !job.originArea().isBlank()
                            ? job.originArea() : job.speaker().currentAreaName());
            if (line == null || line.isBlank()) {
                line = PhraseBank.pick(job.speaker(), "CONVERSATION_SHRUG", null);
            }
            if (line != null && !line.isBlank()) {
                SpeechCoordinator.emitUtterance(job.speaker(), job.tone(), job.maxRange(),
                        job.priority().ordinal(), line, 'S', key);
                LANE_S_PLAYED.incrementAndGet();
            }
            recordSpoke(job, now);
            noteWindow(job, now);
            return;
        }

        // Conversational lane: dispatch to an idle-preferred client LLM worker, or shrug when none is online.
        MinecraftServer server = job.speaker().bot.getServer();
        ServerPlayerEntity worker = server != null ? pickWorker(server, null) : null;
        if (worker == null) {
            playShrug(job, now);
            DialogueSession.onTimeoutOrAbort(job.speaker(), job.promptedById(), job.sessionId(), now);
            return;
        }

        LlmJobPayload payload = buildLlmJob(job, now);
        if (payload != null && SpeechPayloads.sendLlmJob(worker, payload)) {
            PENDING.put(payload.requestId(), new PendingLlm(job, now, worker.getUuid(), 0, payload.digest()));
            LANE_C_DISPATCHED.incrementAndGet();
            recordSpoke(job, now);
            noteWindow(job, now);
        } else {
            playShrug(job, now);
            DialogueSession.onTimeoutOrAbort(job.speaker(), job.promptedById(), job.sessionId(), now);
        }
    }

    /** Default bank key for a job without an explicit phraseKey override. */
    private static String defaultBankKey(SpeechJob job) {
        String clue = job.clueType() == null ? "" : job.clueType();
        return switch (clue) {
            case "HEARD_SOUND" -> PhraseBank.heardSoundKey(job.subject());
            default -> clue;
        };
    }

    /** LLM result arrived for an in-flight conversational job. */
    public static void onLlmResult(MinecraftServer server, ServerPlayerEntity fromClient, SpeechResultPayload result) {
        PendingLlm pending = PENDING.remove(result.requestId());
        if (pending == null || result.text() == null) return;
        long now = server != null && server.getOverworld() != null ? server.getOverworld().getTime() : lastNow;
        String clean = SpeechCoordinator.processLlmResult(
                server, fromClient, pending.job(), result.text(), pending.digest(), pending.retries());
        if (clean != null) {
            LANE_C_COMPLETED.incrementAndGet();
            DialogueSession.recordBotReply(pending.job().speaker(), pending.job().promptedById(),
                    pending.job().sessionId(), clean, now);
        } else {
            DialogueSession.onTimeoutOrAbort(pending.job().speaker(), pending.job().promptedById(),
                    pending.job().sessionId(), now);
        }
    }

    /** P5c: resubmit a leak-guard rewrite attempt once before falling back to a safe shrug. */
    static boolean retryRewrite(MinecraftServer server, SpeechJob job, String hint, int prevRetries, long now) {
        if (server == null || job == null || prevRetries >= 1) return false;
        ServerPlayerEntity worker = pickWorker(server, null);
        if (worker == null) return false;
        String mergedDetail = (job.detail() == null || job.detail().isBlank() ? "" : job.detail() + " | ") + hint;
        SpeechJob rewritten = new SpeechJob(
                job.seq(), job.priority(), job.lane(), job.createdTick(), job.speaker(),
                job.tone(), job.clueType(), job.subject(), mergedDetail, job.heardPrompt(),
                job.phraseKey(), job.promptedById(), job.maxRange(), job.greeting(),
                job.opening(), job.originPos(), job.originArea(), job.mode(),
                job.intent(), 0, job.sessionId());
        LlmJobPayload payload = buildLlmJob(rewritten, now);
        if (payload != null && SpeechPayloads.sendLlmJob(worker, payload)) {
            PENDING.put(payload.requestId(), new PendingLlm(rewritten, now, worker.getUuid(), prevRetries + 1, payload.digest()));
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ admission rules

    private static SpeechJob pickAdmissible(long now, BotConfig cfg) {
        SpeechJob best = null;
        boolean lobby = roundStartTick <= Long.MIN_VALUE / 8;
        // Prune with the wider lobby horizon first so both counts stay exact.
        int lobbyRecent = lobby ? countWindowOver(now, LOBBY_BUDGET_TICKS) : 0;
        int windowCount = countWindow(now);
        boolean settling = isSettling(now);
        for (SpeechJob j : QUEUE) {
            if (best != null && j.priority().ordinal() > best.priority().ordinal()) continue;

            // P0: global 1-per-2s interrupt cap, bypasses window & cooldown.
            if (j.priority() == Priority.P0_INTERRUPT) {
                if (now - lastP0Tick < P0_GLOBAL_GAP_TICKS) continue;
            } else {
                // P5c: suppress Lane-S ambient chatter while this bot is focused in an active player conversation
                if (j.priority() == Priority.P4_AMBIENT && j.speaker() != null
                        && j.speaker().isInConversationFocus(now)) {
                    continue;
                }
                // Lobby phase (P5a.2): at most one utterance per 20 s, and only P1+ counts as
                // addressed — ambient/reactive chatter waits for the round.
                if (lobby && j.priority().ordinal() >= Priority.P2_REACTIVE.ordinal() && lobbyRecent >= 1) continue;
                if (windowCount >= windowLimit(cfg, j, settling)) continue;
                // Per-bot cooldown (E.1): 20*(4 + 8/socialness) ticks; P1 & loud P2 exempt.
                if (j.priority().ordinal() > Priority.P1_CONVERSATIONAL.ordinal()
                        && !"alert".equals(j.tone())) {
                    Long last = LAST_SPOKE.get(j.speaker().bot.getUuid());
                    if (last != null && now - last < cooldownTicks(j.speaker())) continue;
                }
            }

            // Round openings: no two within 15 s (E.4).
            if (j.opening() && now - lastOpeningTick < MIN_OPENING_GAP_TICKS) continue;

            // Ambient first-words delay (E.4): social chatter waits for the bot's stagger
            // slot (20–160 s after round start). P0/P1 and alert-toned reactions speak now.
            boolean social = j.priority() != Priority.P0_INTERRUPT
                    && j.priority() != Priority.P1_CONVERSATIONAL
                    && !"alert".equals(j.tone());
            if (social && !firstWordsAllowed(j.speaker().bot.getUuid(), now)) {
                continue;
            }

            if (best == null || j.priority().ordinal() < best.priority().ordinal()) {
                best = j;
            } else if (j.priority() == best.priority()) {
                // E.1 speaker rotation: among equals, the bot that spoke least recently wins.
                long lj = LAST_SPOKE.getOrDefault(j.speaker().bot.getUuid(), Long.MIN_VALUE / 4);
                long lb = LAST_SPOKE.getOrDefault(best.speaker().bot.getUuid(), Long.MIN_VALUE / 4);
                if (lj < lb || (lj == lb && j.createdTick() < best.createdTick())) best = j;
            }
        }
        return best;
    }

    /**
     * Dequeue-time spatial/context validity (P5a.2): a queued line must still make sense
     * where the speaker stands now.
     * <ul>
     *   <li>Proximity keys (hallway excuse, door jammed, sit together): speaker must still be
     *       within 6 blocks of where the moment happened.</li>
     *   <li>Social keys (smalltalk, hearsay, P3 topics): at least one other living
     *       player/bot within 10 blocks.</li>
     * </ul>
     */
    private static boolean contextValid(SpeechJob job) {
        BotController sp = job.speaker();
        if (sp == null || sp.bot == null) return true;
        String key = job.clueType();

        if (job.originPos() != null && key != null && SPATIAL_KEYS.contains(key)) {
            if (sp.bot.squaredDistanceTo(job.originPos()) > 6.0 * 6.0) return false;
        }

        if (job.priority() == Priority.P3_TOPIC
                || (key != null && (key.startsWith("SMALL_TALK") || key.startsWith("HEARSAY")))) {
            double sq = 10.0 * 10.0;
            Vec3d pos = sp.bot.getPos();
            UUID self = sp.bot.getUuid();
            BotRegistry registry = BotRegistry.get();
            if (registry != null) {
                for (BotController b : registry.all()) {
                    if (b == sp || b.bot == null || !b.isAlive() || b.bot.isSpectator()) continue;
                    if (b.bot.squaredDistanceTo(pos) <= sq) return true;
                }
            }
            MinecraftServer server = sp.bot.getServer();
            if (server != null) {
                for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
                    if (p.getUuid().equals(self) || !p.isAlive() || p.isSpectator()) continue;
                    if (p.squaredDistanceTo(pos) <= sq) return true;
                }
            }
            return false;
        }
        return true;
    }

    /** E.1 window budget; ambient jobs get half the budget during the settling phase (E.4). */
    private static int windowLimit(BotConfig cfg, SpeechJob job, boolean settling) {
        int per = Math.max(1, cfg.speechMaxUtterancesPerWindow);
        if (job.priority() == Priority.P4_AMBIENT && settling) {
            return Math.max(1, per / 2);
        }
        return per;
    }

    private static boolean isSettling(long now) {
        return roundStartTick > Long.MIN_VALUE / 8
                && now - roundStartTick < Math.max(0, BotConfig.get().speechRoundStartSilenceTicks);
    }

    private static int countWindow(long now) {
        return countWindowOver(now, Math.max(20, BotConfig.get().speechWindowTicks));
    }

    private static int countWindowOver(long now, long horizon) {
        synchronized (LOCK) {
            while (!WINDOW.isEmpty() && now - WINDOW.peekFirst() > horizon) {
                WINDOW.pollFirst();
            }
            return WINDOW.size();
        }
    }

    private static void noteWindow(SpeechJob job, long now) {
        // Openings track their own 15 s gap even when they ride a P0 interrupt
        // (a scream IS a first utterance) — checked before the P0 early return.
        if (job.opening() && now - lastOpeningTick >= MIN_OPENING_GAP_TICKS) {
            lastOpeningTick = now;
        }
        if (job.priority() == Priority.P0_INTERRUPT) {
            lastP0Tick = now; // interrupts bypass the budget but keep their own 2 s cap
            return;
        }
        synchronized (LOCK) {
            WINDOW.addLast(now);
        }
    }

    private static void recordSpoke(SpeechJob job, long now) {
        LAST_SPOKE.put(job.speaker().bot.getUuid(), now);
        SPOKEN_THIS_ROUND.put(job.speaker().bot.getUuid(), Boolean.TRUE);
        if (job.promptedById() == null) {
            TOPIC_LAST.put(topicKey(job), now);
        }
    }

    private static String topicKey(SpeechJob job) {
        return (job.clueType() == null ? "?" : job.clueType()) + "|"
                + (job.subject() == null ? "" : job.subject().toLowerCase(Locale.ROOT));
    }

    private static SpeechJob oldestOfLowestPriority() {
        SpeechJob victim = null;
        for (SpeechJob j : QUEUE) {
            if (victim == null || j.priority().ordinal() > victim.priority().ordinal()
                    || (j.priority() == victim.priority() && j.createdTick() < victim.createdTick())) {
                victim = j;
            }
        }
        return victim;
    }

    // ------------------------------------------------------------------ fallbacks & helpers

    /** Lane-S fallback so a conversational job uses its contextual phraseKey when available, else a shrug. */
    private static void playShrug(SpeechJob job, long now) {
        String line = null;
        if (job.phraseKey() != null && !job.phraseKey().isBlank()
                && !"CONVERSATION_SHRUG".equals(job.phraseKey())) {
            String area = job.originArea() != null && !job.originArea().isBlank()
                    ? job.originArea() : job.speaker().currentAreaName();
            line = PhraseBank.pick(job.speaker(), job.phraseKey(), job.tone(), job.subject(), area);
        }
        if (line == null || line.isBlank()) {
            line = PhraseBank.shrug(job.speaker(), job.greeting());
        }
        if (line != null && !line.isBlank()) {
            SpeechCoordinator.emitUtterance(job.speaker(), job.tone(), job.maxRange(),
                    job.priority().ordinal(), line, 'C', "SHRUG");
        }
        SHRUGS.incrementAndGet();
        recordSpoke(job, now);
        noteWindow(job, now);
    }

    /** Per-bot speech cooldown from socialness (E.1); P0/P1 and alert tones bypass it. */
    public static long cooldownTicks(BotController speaker) {
        float social = Math.max(0.15f, speaker.personality.socialness);
        return Math.round(20.0 * (4.0 + 8.0 / social));
    }

    /** E.4 stagger: has this bot's first-words delay elapsed yet? */
    public static boolean firstWordsAllowed(UUID botId, long now) {
        Long t = FIRST_WORDS.get(botId);
        return t == null || now >= t;
    }

    private static void maybeEndgameRoll(long now) {
        if (now - lastEndgameRollTick < ENDGAME_ROLL_INTERVAL) return;
        lastEndgameRollTick = now;
        if (roundStartTick <= Long.MIN_VALUE / 8 || now - roundStartTick < 20L * 300L) return;
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;

        List<BotController> candidates = new ArrayList<>();
        int alivePlayers = 0;
        MinecraftServer server = null;
        for (BotController b : registry.all()) {
            if (b.bot == null || !b.isAlive() || b.bot.isSpectator()) continue;
            if (b.phase != BotPhase.IN_GAME) continue;
            candidates.add(b);
            server = b.bot.getServer();
        }
        if (server == null || candidates.isEmpty()) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (p.isAlive() && !p.isSpectator()) alivePlayers++;
        }
        if (alivePlayers > 3) return;

        BotController speaker = leastRecentSpeaker(candidates);
        if (speaker == null) return;
        submit(newJob(Priority.P4_AMBIENT, Lane.SIMULATED, now, speaker,
                "nervous", "ENDGAME", null, "endgame tension", null, "ENDGAME", null, 20.0f, false));
    }

    /**
     * E.4 opening murmur: once per round, each bot gets one staggered ROUND_START line
     * when its hash-seeded first-words delay elapses. The scheduler's opening-gap rule
     * (≥15 s between two openings) and the settling-phase budget keep the first 90 s calm.
     */
    private static void maybeOpeningMurmur(long now) {
        if (roundStartTick <= Long.MIN_VALUE / 8) return; // lobby mode: no openings
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        for (BotController b : registry.all()) {
            UUID id = b.bot.getUuid();
            if (SPOKEN_THIS_ROUND.containsKey(id) || OPENING_QUEUED.contains(id)) continue;
            if (!b.isAlive() || b.bot.isSpectator() || b.phase != BotPhase.IN_GAME) continue;
            Long t = FIRST_WORDS.get(id);
            if (t != null && now < t) continue;
            OPENING_QUEUED.add(id);
            submit(newJob(Priority.P4_AMBIENT, Lane.SIMULATED, now, b,
                    "casual", "ROUND_START", null, "round opening murmur", null,
                    "ROUND_START", null, 16.0f, false));
        }
    }

    /** Speaker rotation (E.1): the bot that has spoken least recently wins the slot. */
    public static BotController leastRecentSpeaker(List<BotController> candidates) {
        BotController best = null;
        long bestTick = Long.MAX_VALUE;
        for (BotController b : candidates) {
            long t = LAST_SPOKE.getOrDefault(b.bot.getUuid(), 0L);
            if (t < bestTick) {
                bestTick = t;
                best = b;
            }
        }
        return best;
    }

    /** P5c: prefer idle workers first; optionally avoid {@code excludeWorkerId} during timeout failover. */
    private static ServerPlayerEntity pickWorker(MinecraftServer server, UUID excludeWorkerId) {
        List<UUID> workers = SpeechPayloads.llmClients();
        if (workers.isEmpty()) return null;
        int start = Math.floorMod((int) SEQ.get(), workers.size());
        ServerPlayerEntity busyFallback = null;
        ServerPlayerEntity excludedFallback = null;
        for (int i = 0; i < workers.size(); i++) {
            UUID wid = workers.get((start + i) % workers.size());
            ServerPlayerEntity candidate = server.getPlayerManager().getPlayer(wid);
            if (candidate == null || candidate.networkHandler == null) continue;
            if (excludeWorkerId != null && wid.equals(excludeWorkerId)) {
                if (excludedFallback == null) excludedFallback = candidate;
                continue;
            }
            if (!SpeechPayloads.isWorkerBusy(wid)) return candidate;
            if (busyFallback == null) busyFallback = candidate;
        }
        return busyFallback != null ? busyFallback : excludedFallback;
    }

    private static LlmJobPayload buildLlmJob(SpeechJob job, long now) {
        BotController speaker = job.speaker();
        BotConfig cfg = BotConfig.get();
        String personaTag = speaker.personality.naturalTraits();
        String fullDetail = "Location=" + speaker.describeSpatialContext()
                + (job.detail() == null || job.detail().isBlank() ? "" : " | " + job.detail());
        if (fullDetail.length() > 256) fullDetail = fullDetail.substring(0, 256);

        ServerPlayerEntity partner = (job.promptedById() != null && speaker.bot.getServer() != null)
                ? speaker.bot.getServer().getPlayerManager().getPlayer(job.promptedById()) : null;
        String digest = MemoryDigest.build(speaker, partner, job.intent(), now);
        List<String> history = job.promptedById() != null
                ? DialogueSession.recentHistory(speaker.bot.getUuid(), job.promptedById())
                : List.of();

        String requestId = UUID.randomUUID().toString();
        return new LlmJobPayload(
                requestId,
                speaker.bot.getUuidAsString(),
                speaker.name,
                personaTag.length() > 96 ? personaTag.substring(0, 96) : personaTag,
                job.tone() == null ? "casual" : job.tone(),
                job.clueType() == null ? "CHAT" : job.clueType(),
                job.subject() == null ? "" : job.subject(),
                fullDetail,
                SpeechCoordinator.summarizeClues(speaker.memory),
                job.heardPrompt() == null ? "" : (job.heardPrompt().length() > 256 ? job.heardPrompt().substring(0, 256) : job.heardPrompt()),
                cfg.speechLanguage == null ? "en" : cfg.speechLanguage,
                job.mode(),
                job.intent() == null ? "" : job.intent(),
                job.allowedActionsMask(),
                job.sessionId(),
                digest,
                history);
    }

    private static long ttlTicks(Priority p) {
        return switch (p) {
            case P0_INTERRUPT -> 300;   // 15 s
            case P1_CONVERSATIONAL -> 500; // 25 s
            case P2_REACTIVE -> 400;    // 20 s (E.2)
            case P3_TOPIC -> 900;       // 45 s (E.2)
            case P4_AMBIENT -> 1800;    // 90 s (E.2)
        };
    }

    /** Deterministic 0..1 hash from a uuid — stable per bot across restarts. */
    private static float stableUnit(UUID id) {
        int h = id.hashCode();
        return ((h >>> 8) % 10000) / 10000.0f;
    }

    // ------------------------------------------------------------------ status

    public static String status() {
        BotConfig cfg = BotConfig.get();
        long now = lastNow;
        return String.format(Locale.ROOT,
                "queued=%d pending=%d | laneS=%d laneC disp=%d done=%d shrug=%d | window=%d/%d evicted=%d stale=%d valid=%d settling=%b",
                QUEUE.size(),
                PENDING.size(),
                LANE_S_PLAYED.get(),
                LANE_C_DISPATCHED.get(),
                LANE_C_COMPLETED.get(),
                SHRUGS.get(),
                countWindow(now),
                Math.max(1, cfg.speechMaxUtterancesPerWindow),
                EVICTED.get(),
                STALE_DROPPED.get(),
                VALIDITY_DROPPED.get(),
                isSettling(now));
    }
}