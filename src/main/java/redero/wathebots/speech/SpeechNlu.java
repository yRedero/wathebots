package redero.wathebots.speech;

import dev.doctor4t.wathe.cca.PlayerMoodComponent;
import net.fabricmc.fabric.api.message.v1.ServerMessageEvents;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Vec3d;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotMemory;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.config.BotConfig;
import redero.wathebots.nav.NavGridManager;
import redero.wathebots.net.SpeechPayloads;
import redero.wathebots.net.SpeechPayloads.LlmJobPayload;
import redero.wathebots.speech.SpeechScheduler.Priority;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Server-side NLU & conversational router for incoming player speech:
 * STT transcripts ({@link redero.wathebots.net.SpeechPayloads.PlayerSpeechPayload}),
 * typed chat (G.1 parity, {@link #initChatHook()}) and the {@code /wathebots hear}
 * admin alias — one code path, three entry points.
 *
 * <p>P5b: {@link NameResolver} decides <em>who was addressed</em> (DIRECT/GROUP) versus
 * <em>who was merely mentioned</em> (A.8 witness summons), bystanders face the speaker and
 * may murmur, and everything a bot says aloud is re-scanned for names so hearsay and
 * accusations actually land in listeners' memories (A.6/A.7).
 */
public final class SpeechNlu {
    /** Where a transcript came from (G.1). */
    public enum Source { STT, CHAT }

    /** P5c: coarse conversational intent used to focus MemoryDigest scoring & prompt guidance. */
    public enum SpeechIntent {
        QUESTION_ALIBI,
        QUESTION_WITNESS,
        QUESTION_SUSPECT,
        QUESTION_ACCUSER,
        REQUEST_ACTION,
        POISON_ALERT,
        LOCATION_QUERY,
        GREETING,
        QUESTION_OTHER,
        STATEMENT
    }

    private static final double FALLBACK_HEAR_RANGE = 22.0;
    private static final double WHISPER_DIVISOR = 2.75;
    /** A.3: a bot hearing its own name out of earshot still reacts, up to 2× range. */
    private static final double NAME_REACTION_RANGE_MULT = 2.0;
    private static final long NAME_OVERHEARD_COOLDOWN_TICKS = 20L * 30L;
    /** A.8: one testimony per mentioned name per 30 s window. */
    private static final long TESTIMONY_COOLDOWN_TICKS = 20L * 30L;
    private static final long SIGHTING_MAX_AGE_TICKS = 20L * 180L;
    private static final long SUSPECT_TTL_TICKS = 20L * 45L;
    private static final long CHAT_SPAM_COOLDOWN_TICKS = 20L * 7L;

    private static final Map<UUID, Long> LAST_CHAT_HEARD = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_NAME_OVERHEARD = new ConcurrentHashMap<>();
    private static final Map<UUID, Long> LAST_TESTIMONY = new ConcurrentHashMap<>();

    /** Deferred Lane-S orders (bystander murmurs, delayed testimony) drained from {@link #tick}. */
    private record Delayed(long atTick, Runnable action) {}
    private static final Deque<Delayed> DELAYED = new ArrayDeque<>();

    private static final AtomicLong ADDR_DIRECT = new AtomicLong();
    private static final AtomicLong ADDR_GROUP = new AtomicLong();
    private static final AtomicLong ADDR_AMBIENT = new AtomicLong();
    private static final AtomicLong NEAR_MISS = new AtomicLong();
    private static final AtomicLong TESTIMONIES = new AtomicLong();
    private static final AtomicLong MURMURS = new AtomicLong();
    /** A.4 telemetry: tokens that were within fuzzy distance 2 of a roster name but did not resolve. */
    private static final java.util.Set<String> UNRESOLVED_NAMES =
            java.util.Collections.synchronizedSet(new java.util.LinkedHashSet<>());
    private static final int UNRESOLVED_CAP = 12;

    private SpeechNlu() {}

    /**
     * G.1: server-side typed-chat parity — during a round (or in the lobby, since
     * WATHE disables chat mid-round) a player's chat message flows through the same
     * NLU path as an STT transcript. Filters: length ≥ 2, not a command echo,
     * 7 s per-player spam cooldown, bots excluded.
     */
    public static void initChatHook() {
        ServerMessageEvents.CHAT_MESSAGE.register((message, sender, params) -> {
            if (!BotConfig.get().speechEnableChatInput) return;
            if (!(sender instanceof ServerPlayerEntity player)) return;
            if (!player.isAlive() || player.isSpectator()) return;
            BotRegistry registry = BotRegistry.get();
            if (registry != null && registry.isBot(player)) return;

            String text = message.getContent().getString().trim();
            if (text.length() < 2 || text.startsWith("/")) return;

            long now = player.getServerWorld().getTime();
            Long prev = LAST_CHAT_HEARD.get(player.getUuid());
            if (prev != null && now - prev < CHAT_SPAM_COOLDOWN_TICKS) return;
            LAST_CHAT_HEARD.put(player.getUuid(), now);

            LOGGER.debug("[wathebots] chat parity: {} typed \"{}\"", player.getName().getString(), text);
            onPlayerSpeech(player, text, false, Source.CHAT);
        });
    }

    /** P5c: STT transcripts below this Whisper confidence ask for clarification instead of polluting memory. */
    private static final float LOW_CONFIDENCE_THRESHOLD = 0.35f;

    public static void onPlayerSpeech(ServerPlayerEntity speaker, String rawTranscript, boolean isWhisper) {
        onPlayerSpeech(speaker, rawTranscript, isWhisper, Source.STT, 1.0f);
    }

    public static void onPlayerSpeech(ServerPlayerEntity speaker, String rawTranscript, boolean isWhisper, float confidence) {
        onPlayerSpeech(speaker, rawTranscript, isWhisper, Source.STT, confidence);
    }

    public static void onPlayerSpeech(ServerPlayerEntity speaker, String rawTranscript, boolean isWhisper, Source source) {
        onPlayerSpeech(speaker, rawTranscript, isWhisper, source, 1.0f);
    }

    public static void onPlayerSpeech(ServerPlayerEntity speaker, String rawTranscript, boolean isWhisper,
                                      Source source, float confidence) {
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
        final String heardText = transcript;

        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;

        BotConfig cfg = BotConfig.get();
        String lower = transcript.toLowerCase(Locale.ROOT);
        double baseRange = cfg.speechHearRange > 0 ? cfg.speechHearRange : FALLBACK_HEAR_RANGE;
        double range = isWhisper ? baseRange / WHISPER_DIVISOR : baseRange;
        double rangeSq = range * range;
        long now = speaker.getServerWorld().getTime();

        List<BotController> listeners = new ArrayList<>();
        for (BotController bot : registry.all()) {
            if (!bot.isAlive() || bot.bot.isSpectator()) continue;
            if (bot.bot.getWorld() != speaker.getWorld()) continue;
            // A bot speaker must not hear itself (it would murmur about its own words
            // and could even elect itself as group responder).
            if (bot.bot.getUuid().equals(speaker.getUuid())) continue;
            if (bot.bot.squaredDistanceTo(speaker) <= rangeSq) {
                listeners.add(bot);
            }
        }
        // NOTE: no early return on empty listeners — a named bot up to 2× earshot
        // away still gets the NAME_OVERHEARD reaction (P5b acceptance case C), and
        // every downstream block tolerates an empty listener list.

        // ---- name resolution (P5b A.1/A.2): addressed vs merely mentioned
        NameResolver.Resolved resolved = NameResolver.resolve(speaker, transcript);
        if (resolved.hadNearMiss()) {
            NEAR_MISS.incrementAndGet();
            for (String token : resolved.nearMissTokens()) recordUnresolved(token);
        }
        switch (resolved.mode()) {
            case DIRECT -> ADDR_DIRECT.incrementAndGet();
            case GROUP -> ADDR_GROUP.incrementAndGet();
            case AMBIENT -> ADDR_AMBIENT.incrementAndGet();
        }

        boolean isAccusation = lower.contains("knife") || lower.contains("killed") || lower.contains("killer")
                || lower.contains("murder") || lower.contains("stabbed") || lower.contains("gun")
                || lower.contains("poison") || lower.contains("crowbar") || lower.contains("blood");
        boolean isGreeting = lower.equals("hi") || lower.startsWith("hi ") || lower.startsWith("hey")
                || lower.startsWith("hello") || lower.startsWith("yo ");
        boolean isPoisonAlert = isPoisonAlertPhrase(lower);

        // P5c: garbled low-confidence STT asks for clarification on Lane-S without polluting memory
        if (source == Source.STT
                && confidence < LOW_CONFIDENCE_THRESHOLD
                && !isGreeting
                && !isPoisonAlert
                && resolved.mentioned().isEmpty()
                && !listeners.isEmpty()) {
            BotController clarifier = null;
            if (resolved.primary() != null) {
                BotController primaryBot = registry.byUuid(resolved.primary().getUuid());
                if (primaryBot != null && listeners.contains(primaryBot)) clarifier = primaryBot;
            }
            if (clarifier == null) {
                clarifier = listeners.stream()
                        .filter(b -> b.bot.squaredDistanceTo(speaker) <= 10.0 * 10.0)
                        .min(Comparator.comparingDouble(b -> b.bot.squaredDistanceTo(speaker)))
                        .orElse(null);
            }
            if (clarifier != null) {
                clarifier.steering.face(speaker.getEyePos());
                SpeechCoordinator.requestSpeech(
                        clarifier, isWhisper ? "whisper" : "curious", "MUMBLED_CLARIFY", null,
                        "player speech was unclear over the train noise", transcript, "MUMBLED_CLARIFY",
                        null, isWhisper ? 8.0f : 14.0f, Priority.P1_CONVERSATIONAL, false);
            }
            LOGGER.info("[wathebots] low-confidence STT ({}) from {}: \"{}\" -> clarify",
                    String.format(Locale.ROOT, "%.2f", confidence), speaker.getName().getString(), transcript);
            return;
        }

        if (cfg.debugClues) {
            String targetLabel = resolved.primary() != null ? resolved.primary().getName().getString() : "\u2014";
            Text nluDbg = Text.literal(String.format(Locale.ROOT,
                    "[STT\u2192NLU] mode=%s target=%s listeners=%d",
                    resolved.mode(), targetLabel, listeners.size()));
            speaker.sendMessage(nluDbg, false);
            Text dbg = Text.literal("[stt:" + source + "] " + speaker.getName().getString() + ": \"" + transcript + "\"");
            for (ServerPlayerEntity op : speaker.getServer().getPlayerManager().getPlayerList()) {
                if (op.hasPermissionLevel(2)) {
                    op.sendMessage(dbg, false);
                    if (!op.getUuid().equals(speaker.getUuid())) op.sendMessage(nluDbg, false);
                }
            }
        }
        LOGGER.info("[wathebots] heard {} ({}): \"{}\" (listeners={} address={} mentions={}{})",
                source, speaker.getName().getString(), transcript, listeners.size(),
                resolved.mode(), resolved.mentioned().size(),
                resolved.hadNearMiss() ? " nearMiss=" + resolved.nearMissToken() : "");

        boolean speakerLowMood = false;
        try {
            speakerLowMood = PlayerMoodComponent.KEY.get(speaker).isLowerThanMid();
        } catch (Exception ignored) {}

        // ---- memory: everyone in earshot heard the player; ambient speech becomes hearsay (A.6)
        BotController gaslightKiller = null;
        for (BotController listener : listeners) {
            listener.memory.addClue("PLAYER_SAID", speaker.getName().getString(),
                    transcript.length() > 80 ? transcript.substring(0, 80) : transcript, now, 0.75f);
            if (resolved.mode() == NameResolver.Mode.AMBIENT) {
                float cred = 0.70f * listener.memory.getCredibility(speaker.getUuid());
                listener.memory.addClue("HEARSAY", speaker.getName().getString(),
                        transcript.length() > 70 ? transcript.substring(0, 70) : transcript, now, cred);
            }
            if (isAccusation && !resolved.mentioned().isEmpty()) {
                for (ServerPlayerEntity suspect : resolved.mentioned()) {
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

        // ---- responder routing (P5b A.2/A.3)
        Set<UUID> handled = new HashSet<>();
        BotController namedResponder = null;
        UUID primaryAddressedId = null;
        boolean reactionOnly = false;

        if (resolved.primary() != null) {
            BotController primaryBot = registry.byUuid(resolved.primary().getUuid());
            if (primaryBot != null && primaryBot.isAlive()
                    && primaryBot.bot.getWorld() == speaker.getWorld()
                    && !primaryBot.bot.getUuid().equals(speaker.getUuid())) {
                primaryAddressedId = primaryBot.bot.getUuid();
                if (listeners.contains(primaryBot)) {
                    // Defer adding to `handled` until gaslight / Item-7 persuasion / speakToSpeaker consumes them (P5B3 F3)
                    namedResponder = primaryBot;
                } else {
                    handled.add(primaryAddressedId);
                    double dSq = primaryBot.bot.squaredDistanceTo(speaker);
                    double twoR = baseRange * NAME_REACTION_RANGE_MULT;
                    if (dSq <= twoR * twoR && isWhisper == false) {
                        long last = LAST_NAME_OVERHEARD.getOrDefault(primaryBot.bot.getUuid(), Long.MIN_VALUE / 4);
                        if (now - last >= NAME_OVERHEARD_COOLDOWN_TICKS) {
                            LAST_NAME_OVERHEARD.put(primaryBot.bot.getUuid(), now);
                            int dist = (int) Math.sqrt(dSq);
                            primaryBot.steering.face(speaker.getEyePos());
                            SpeechCoordinator.requestSpeech(
                                    primaryBot, "curious", "NAME_OVERHEARD", primaryBot.name,
                                    "someone out of earshot said their name (" + dist + " blk away)",
                                    transcript, null, 18.0f, Priority.P2_REACTIVE, false);
                            LOGGER.info("[wathebots] name-overheard: {} turned ({} blk, reaction only)",
                                    primaryBot.name, dist);
                            reactionOnly = true;
                        }
                    }
                }
            }
        }

        BotController groupResponder = null;
        if (resolved.mode() == NameResolver.Mode.GROUP && namedResponder == null) {
            groupResponder = electGroupResponder(listeners, speaker);
            if (groupResponder != null) namedResponder = groupResponder;
        }

        // ---- A.8: any mentioned player is a witness summons, addressed or not
        int testimonies = 0;
        if (!resolved.mentioned().isEmpty()) {
            for (ServerPlayerEntity subject : resolved.mentioned()) {
                if (subject == speaker) continue;
                if (subject.getUuid().equals(primaryAddressedId) || handled.contains(subject.getUuid())) continue; // self-mention → Lane-C alibi path
                long last = LAST_TESTIMONY.getOrDefault(subject.getUuid(), Long.MIN_VALUE / 4);
                if (now - last < TESTIMONY_COOLDOWN_TICKS) continue;
                WitnessPick pick = findWitness(registry, listeners, subject, speaker, now);
                if (pick == null) continue;
                LAST_TESTIMONY.put(subject.getUuid(), now);
                testimonies++;
                dispatchTestimony(pick, subject, speaker, transcript, now);
            }
        }

        // ---- primary / group / ambient responder
        float maxRange = isWhisper ? 9.0f : 24.0f;
        String tone = isWhisper ? "whisper" : isAccusation ? "alert" : isGreeting ? "casual" : "curious";

        if (gaslightKiller != null) {
            gaslightKiller.steering.face(speaker.getEyePos());
            SpeechCoordinator.requestSpeech(
                    gaslightKiller, "gaslight", "GASLIGHT_DEFENSE",
                    speaker.getName().getString(),
                    "Deny accusation; act shocked" + (speakerLowMood ? " and point out they look sleep-deprived/hallucinating" : ""),
                    transcript, hasLlmClients() ? speaker.getUuid() : null, maxRange, Priority.P1_CONVERSATIONAL, false);
            handled.add(gaslightKiller.bot.getUuid());
        }

        // ---- Item 7: PersuasionEngine ("shoot Boris!" / "Boris, shoot Clara!")
        boolean persuasionHandled = false;
        if (PersuasionEngine.isShootRequest(transcript)) {
            ServerPlayerEntity shootTarget = PersuasionEngine.pickShootTarget(resolved, speaker);
            if (shootTarget != null) {
                BotController evalBot = pickPersuasionResponder(namedResponder, listeners, speaker, shootTarget);
                if (evalBot != null && !handled.contains(evalBot.bot.getUuid())) {
                    PersuasionEngine.ShootEvaluation eval =
                            PersuasionEngine.evaluateShootRequest(evalBot, speaker, shootTarget, now);
                    String targetName = shootTarget.getName().getString();
                    LOGGER.info("[wathebots] persuasion: {} verdict={} score={} target={} ({})",
                            evalBot.name, eval.verdict(),
                            String.format(Locale.ROOT, "%.2f", eval.score()), targetName, eval.reasonHint());
                    if (eval.verdict() == PersuasionEngine.ShootVerdict.AGREE_SHOOT) {
                        evalBot.applyLlmShootOrder(shootTarget, now);
                    }
                    evalBot.steering.face(speaker.getEyePos());
                    String clueKey = "PERSUASION_" + eval.verdict().name();
                    String pTone = eval.verdict() == PersuasionEngine.ShootVerdict.AGREE_SHOOT
                            || eval.verdict() == PersuasionEngine.ShootVerdict.REFUSE_SUSPECT_SPEAKER
                            ? "alert" : "curious";
                    String pDetail = String.format(Locale.ROOT,
                            "Verdict=%s Target=%s Score=%.2f Reason=%s",
                            eval.verdict(), targetName, eval.score(), eval.reasonHint());
                    SpeechCoordinator.requestSpeech(
                            evalBot, pTone, clueKey, targetName, pDetail, transcript, clueKey,
                            hasLlmClients() ? speaker.getUuid() : null,
                            maxRange, Priority.P1_CONVERSATIONAL, false);
                    handled.add(evalBot.bot.getUuid());
                    persuasionHandled = true;
                }
            }
        }

        // P5B4: Spoken poison alerts ("I'm poisoned!", "the food is poisoned!", etc.)
        boolean poisonHandled = false;
        if (!persuasionHandled && isPoisonAlert && !listeners.isEmpty()) {
            String speakerArea = describeArea(speaker.getPos());
            for (BotController listener : listeners) {
                listener.markPoisonedRisk(null, speakerArea, now);
                listener.memory.addClue("PLAYER_POISONED", speaker.getName().getString(),
                        speaker.getName().getString() + " says poisoned in " + speakerArea, now, 0.90f);
                if (listener.role == null || !listener.role.canUseKiller()) {
                    for (BotMemory.Sighting s : listener.memory.recentSightingsNear(speaker.getPos(), 9.0, now, 20L * 40L)) {
                        if (s.uuid().equals(speaker.getUuid()) || s.uuid().equals(listener.bot.getUuid())) continue;
                        listener.memory.reportSuspicion(s.uuid(), "near_poisoned_player", 0.40f, now + 20L * 35L);
                    }
                }
            }
            BotController poisonResponder = namedResponder;
            if (poisonResponder == null) {
                poisonResponder = listeners.stream()
                        .min(Comparator.comparingDouble(b -> b.bot.squaredDistanceTo(speaker)))
                        .orElse(null);
            }
            if (poisonResponder != null && !handled.contains(poisonResponder.bot.getUuid())) {
                boolean isKiller = poisonResponder.role != null && poisonResponder.role.canUseKiller();
                String pKey = isKiller ? "KILLER_POISON_DEFLECT" : "PLAYER_POISONED_REPLY";
                String pTone = isKiller ? "casual" : "alert";
                String pDetail = (isKiller
                        ? "Act surprised/sympathetic without giving yourself away; "
                        : "Alarmed — warn everyone not to eat or drink in " + speakerArea + "; ")
                        + "Speaker=" + speaker.getName().getString() + " SpeakerArea=" + speakerArea;
                poisonResponder.steering.face(speaker.getEyePos());
                if (!isKiller && poisonResponder.bot.squaredDistanceTo(speaker) > 4.0 * 4.0
                        && !poisonResponder.memory.isSuspectedKiller(speaker.getUuid(), now)) {
                    poisonResponder.moveTo(speaker.getPos(), false);
                }
                SpeechCoordinator.requestSpeech(
                        poisonResponder, pTone, "PLAYER_POISONED",
                        speaker.getName().getString(), pDetail, transcript, pKey,
                        hasLlmClients() ? speaker.getUuid() : null,
                        maxRange, Priority.P1_CONVERSATIONAL, false, speakerArea);
                handled.add(poisonResponder.bot.getUuid());
                poisonHandled = true;
            }
        }

        boolean skipAmbientReply = poisonHandled || !resolved.mentioned().isEmpty() || resolved.mode() == NameResolver.Mode.GROUP;
        if (!persuasionHandled && namedResponder != null) {
            speakToSpeaker(namedResponder, speaker, transcript, tone, resolved, maxRange, isGreeting, now);
            handled.add(namedResponder.bot.getUuid());
        } else if (!persuasionHandled && !reactionOnly && !skipAmbientReply && !listeners.isEmpty()) {
            // Item 2.1: facing-aware AMBIENT promotion (<=9 blk in 55° cone, or question-like <=12 blk),
            // keeping the P5a nearest 1–2 bot fallback as last resort.
            List<BotController> sorted = new ArrayList<>(listeners);
            sorted.sort(Comparator.comparingDouble((BotController b) -> b.bot.squaredDistanceTo(speaker)));
            BotController promoted = pickFacingOrQuestionResponder(sorted, speaker, lower);
            if (promoted != null) {
                speakToSpeaker(promoted, speaker, transcript, tone, resolved, maxRange, isGreeting, now);
                handled.add(promoted.bot.getUuid());
            } else {
                // P5c: dispatch primary responder immediately; queue optional 2nd nearby bot sequentially
                // so the two bots react to each other instead of talking over each other simultaneously.
                BotController primary = sorted.get(0);
                speakToSpeaker(primary, speaker, transcript, tone, resolved, maxRange, isGreeting, now);
                handled.add(primary.bot.getUuid());
                if (sorted.size() >= 2 && primary.bot.squaredDistanceTo(speaker) <= 10.0 * 10.0) {
                    BotController secondary = sorted.get(1);
                    if (secondary.bot.squaredDistanceTo(speaker) <= 10.0 * 10.0) {
                        if (hasLlmClients()) {
                            SpeechIntent secIntent = classifyIntent(lower, isGreeting, isPoisonAlert, isAccusation);
                            DialogueSession.queueSecondary(primary, secondary, speaker, transcript,
                                    tone, secIntent.name(), maxRange, isGreeting, now);
                        } else {
                            speakToSpeaker(secondary, speaker, transcript, tone, resolved, maxRange, isGreeting, now);
                        }
                        handled.add(secondary.bot.getUuid());
                    }
                }
            }
        }

        // ---- A.5: bystanders always turn; some murmur shortly after the primary
        boolean bystanderMode = !isWhisper && (resolved.mode() == NameResolver.Mode.DIRECT
                || resolved.mode() == NameResolver.Mode.GROUP);
        for (BotController listener : listeners) {
            if (handled.contains(listener.bot.getUuid())) continue;
            listener.steering.face(speaker.getEyePos());
            if (!bystanderMode) continue;
            float p = 0.15f + 0.35f * listener.personality.curiosity;
            if (listener.personality.quirk == BotPersonality.Quirk.NOSY) p += 0.25f;
            if (ThreadLocalRandom.current().nextFloat() >= Math.min(0.85f, p)) continue;
            final BotController murmurBot = listener;
            long delay = 30 + ThreadLocalRandom.current().nextInt(50); // 1.5–4 s after the primary
            schedule(now + delay, () -> {
                if (!murmurBot.isAlive()) return;
                MURMURS.incrementAndGet();
                SpeechCoordinator.requestSpeech(
                        murmurBot, "casual", "BYSTANDER_MURMUR", null,
                        "someone near just spoke to another passenger", heardText,
                        "BYSTANDER_MURMUR", null, 14.0f, Priority.P4_AMBIENT, false);
            });
        }

        if (testimonies > 0) TESTIMONIES.addAndGet(testimonies);
    }

    // ------------------------------------------------------------------ responder helpers

    private static void speakToSpeaker(BotController responder, ServerPlayerEntity speaker, String transcript,
                                       String tone, NameResolver.Resolved resolved, float maxRange,
                                       boolean greeting, long now) {
        responder.steering.face(speaker.getEyePos());
        if (greeting && !responder.memory.isSuspectedKiller(speaker.getUuid(), now)) {
            responder.steering.triggerHeadNod();
        }
        String address = resolved.mode().name();
        if (resolved.primary() != null) {
            address += "(" + resolved.primary().getName().getString() + ")";
        }
        String lowerT = transcript.toLowerCase(Locale.ROOT);
        boolean locQuestion = isLocationQuestionPhrase(lowerT);
        boolean poisonQ = isPoisonAlertPhrase(lowerT);
        boolean accLike = lowerT.contains("knife") || lowerT.contains("killed") || lowerT.contains("killer")
                || lowerT.contains("murder") || lowerT.contains("gun") || lowerT.contains("sus");
        SpeechIntent intent = classifyIntent(lowerT, greeting, poisonQ, accLike);

        String speakerArea = describeArea(speaker.getPos());
        String detail = String.format(Locale.ROOT,
                "Speaker=%s(area=%s) Address=%s Players=%s",
                speaker.getName().getString(), speakerArea, address, rosterSnippet(speaker));
        if (locQuestion) detail += " | asked where you are: answer with your exact Location";
        if ("whisper".equals(tone)) detail += " | whispered: lean in, answering quietly";

        // Item 2.3 + P5c: open provisional DialogueSession (focus lock + history) & pre-gate allowed actions
        boolean llmOnline = hasLlmClients();
        UUID llmPrompter = llmOnline ? speaker.getUuid() : null;
        int sessionId = 0;
        int allowedMask = 0;
        if (llmOnline) {
            boolean direct = resolved.mode() == NameResolver.Mode.DIRECT;
            DialogueSession.Session session = DialogueSession.beginProvisional(
                    responder, speaker, transcript, direct, now);
            sessionId = session != null ? session.sessionId : 0;
            allowedMask = SpeechCoordinator.computeAllowedActionsMask(responder, speaker, intent.name(), now);
        }
        String fallbackKey = locQuestion ? "LOCATION_SELF" : (greeting ? "GREETING_REPLY" : "CONVERSATION_SHRUG");
        SpeechCoordinator.requestSpeech(
                responder, tone, "PLAYER_CONVERSATION",
                speaker.getName().getString(),
                detail,
                transcript,
                fallbackKey,
                llmPrompter,
                maxRange,
                Priority.P1_CONVERSATIONAL,
                greeting,
                null,
                LlmJobPayload.MODE_CONVERSATION,
                intent.name(),
                allowedMask,
                sessionId);
    }

    /** P5c: fast heuristic intent classifier (English + basic German keywords) to guide MemoryDigest. */
    public static SpeechIntent classifyIntent(String lower, boolean isGreeting,
                                              boolean isPoisonAlert, boolean isAccusation) {
        if (lower == null || lower.isBlank()) return SpeechIntent.STATEMENT;
        if (isPoisonAlert) return SpeechIntent.POISON_ALERT;
        if (isLocationQuestionPhrase(lower)) return SpeechIntent.LOCATION_QUERY;
        if (lower.contains("where were you") || lower.contains("what were you doing")
                || lower.contains("alibi") || lower.contains("wo warst du")) {
            return SpeechIntent.QUESTION_ALIBI;
        }
        if (lower.contains("follow me") || lower.contains("come with") || lower.contains("stop following")
                || lower.contains("stay here") || lower.contains("split up")
                || lower.contains("show me") || lower.contains("lead me")
                || lower.contains("check the ") || lower.contains("go to ")
                || lower.contains("komm mit") || lower.contains("zeig mir")) {
            return SpeechIntent.REQUEST_ACTION;
        }
        if (lower.contains("who do you suspect") || lower.contains("who is it") || lower.contains("who's sus")
                || lower.contains("who is sus") || lower.contains("who did it") || lower.contains("trust ")
                || lower.contains("wer war") || lower.contains("verdächtig")) {
            return SpeechIntent.QUESTION_SUSPECT;
        }
        if (lower.contains("did you see") || lower.contains("have you seen") || lower.contains("see anyone")
                || lower.contains("anyone in") || lower.contains("who was in") || lower.contains("hear anything")
                || lower.contains("saw ") || lower.contains("hast du ") || lower.contains("gesehen")) {
            return SpeechIntent.QUESTION_WITNESS;
        }
        if (isAccusation) return SpeechIntent.QUESTION_ACCUSER;
        if (isGreeting) return SpeechIntent.GREETING;
        if (lower.endsWith("?") || lower.startsWith("who ") || lower.startsWith("what ")
                || lower.startsWith("where ") || lower.startsWith("why ") || lower.startsWith("did ")) {
            return SpeechIntent.QUESTION_OTHER;
        }
        return SpeechIntent.STATEMENT;
    }

    /** Item 2.1: pick nearest bot within 9 blk in speaker's ~55° facing cone, or <=12 blk for question-like lines. */
    private static BotController pickFacingOrQuestionResponder(
            List<BotController> sortedByDist, ServerPlayerEntity speaker, String lower) {
        Vec3d look = speaker.getRotationVec(1.0f);
        Vec3d lookHoriz = new Vec3d(look.x, 0.0, look.z);
        double lookLen = lookHoriz.length();
        if (lookLen > 1e-4) {
            lookHoriz = lookHoriz.multiply(1.0 / lookLen);
            for (BotController b : sortedByDist) {
                double dSq = b.bot.squaredDistanceTo(speaker);
                if (dSq > 9.0 * 9.0) break;
                Vec3d toBot = new Vec3d(b.bot.getX() - speaker.getX(), 0.0, b.bot.getZ() - speaker.getZ());
                double len = toBot.length();
                if (len < 0.25 || (toBot.x * lookHoriz.x + toBot.z * lookHoriz.z) / len >= 0.574) {
                    return b;
                }
            }
        }
        boolean questionLike = lower.contains("?")
                || lower.startsWith("who") || lower.startsWith("what") || lower.startsWith("where")
                || lower.startsWith("when") || lower.startsWith("why") || lower.startsWith("how")
                || lower.startsWith("anyone") || lower.startsWith("hello") || lower.startsWith("hey");
        if (questionLike && !sortedByDist.isEmpty()
                && sortedByDist.get(0).bot.squaredDistanceTo(speaker) <= 12.0 * 12.0) {
            return sortedByDist.get(0);
        }
        return null;
    }

    /** Pick who evaluates a shoot request: addressed bot first, else nearest gun-holder, else nearest listener. */
    private static BotController pickPersuasionResponder(
            BotController namedResponder, List<BotController> listeners,
            ServerPlayerEntity speaker, ServerPlayerEntity target) {
        if (namedResponder != null && !namedResponder.bot.getUuid().equals(target.getUuid())) {
            return namedResponder;
        }
        BotController bestGun = null;
        double bestGunSq = Double.MAX_VALUE;
        BotController bestAny = null;
        double bestAnySq = Double.MAX_VALUE;
        for (BotController b : listeners) {
            if (b.bot.getUuid().equals(target.getUuid())) continue;
            double dSq = b.bot.squaredDistanceTo(speaker);
            if (dSq < bestAnySq) {
                bestAnySq = dSq;
                bestAny = b;
            }
            if (redero.wathebots.game.WatheActions.hasItem(
                    b.bot, s -> s.isIn(dev.doctor4t.wathe.index.tag.WatheItemTags.GUNS))
                    && dSq < bestGunSq) {
                bestGunSq = dSq;
                bestGun = b;
            }
        }
        return bestGun != null ? bestGun : bestAny;
    }

    /** GROUP election (A.2): closest + mild socialness tie-breaker (weight 9.0, Item 2.2). */
    private static BotController electGroupResponder(List<BotController> listeners, ServerPlayerEntity speaker) {
        List<BotController> ranked = new ArrayList<>(listeners);
        ranked.sort(Comparator.comparingDouble((BotController b) ->
                b.bot.squaredDistanceTo(speaker) - b.personality.socialness * 9.0));
        if (ranked.isEmpty()) return null;
        List<BotController> top = ranked.size() > 3 ? ranked.subList(0, 3) : ranked;
        BotController elected = SpeechScheduler.leastRecentSpeaker(top);
        return elected != null ? elected : ranked.get(0);
    }

    private static String rosterSnippet(ServerPlayerEntity speaker) {
        List<String> names = new ArrayList<>();
        for (ServerPlayerEntity p : speaker.getServerWorld().getPlayers()) {
            if (p.isAlive() && !p.isSpectator()) names.add(p.getName().getString());
        }
        return String.join(",", names.subList(0, Math.min(8, names.size())));
    }

    // ------------------------------------------------------------------ A.8 testimony

    /** Who answers about {@code subject}: visible-now witness first, else freshest sighting. */
    private record WitnessPick(BotController witness, boolean visibleNow, Vec3d sightingPos,
                               long sightingAge, boolean vague) {}

    private static WitnessPick findWitness(BotRegistry registry, List<BotController> listeners,
                                           ServerPlayerEntity subject, ServerPlayerEntity speaker, long now) {
        // Live-FOV shortcut (critical immersion check): someone sees them right now.
        for (BotController listener : listeners) {
            if (listener.bot.getUuid().equals(subject.getUuid())) continue;
            if (!seesRightNow(listener, subject, now)) continue;
            return new WitnessPick(listener, true, subject.getPos(), 0L, false);
        }
        // Sighting memory: freshest recent sighting of the mentioned player.
        BotController freshest = null;
        BotMemory.Sighting freshestSighting = null;
        long freshestAge = Long.MAX_VALUE;
        for (BotController listener : listeners) {
            if (listener.bot.getUuid().equals(subject.getUuid())) continue;
            BotMemory.Sighting s = listener.memory.latestSighting(subject.getUuid()).orElse(null);
            if (s == null) continue;
            long age = now - s.tick();
            if (age > SIGHTING_MAX_AGE_TICKS || age >= freshestAge) continue;
            freshest = listener;
            freshestSighting = s;
            freshestAge = age;
        }
        if (freshest == null) return null;

        // Exposure cost (foundation for Feature I): a killer who was near a fresh body
        // recently answers vaguely or stays quiet rather than placing themselves.
        boolean exposed = freshest.role != null && freshest.role.canUseKiller() && recentBodyClue(freshest, now);
        if (exposed && ThreadLocalRandom.current().nextFloat() < 0.5f) {
            return null; // silence
        }
        return new WitnessPick(freshest, false, freshestSighting.pos(), freshestAge, exposed);
    }

    private static boolean seesRightNow(BotController bot, ServerPlayerEntity subject, long now) {
        if (bot.bot.getWorld() != subject.getWorld()) return false;
        if (bot.bot.squaredDistanceTo(subject) > 14.0 * 14.0) return false;
        if (!redero.wathebots.bot.BotSight.canSee(bot.bot, subject)) return false;
        if (!BotMemory.isInFieldOfView(bot.bot, subject.getEyePos())) return false;
        BotMemory.Sighting s = bot.memory.latestSighting(subject.getUuid()).orElse(null);
        return s != null && now - s.tick() <= 60;
    }

    private static boolean recentBodyClue(BotController bot, long now) {
        for (BotMemory.Clue c : bot.memory.recentClues()) {
            if (now - c.tick() > 20L * 30L) continue;
            if (c.type().contains("BODY")) return true;
        }
        return false;
    }

    private static void dispatchTestimony(WitnessPick pick, ServerPlayerEntity subject,
                                          ServerPlayerEntity speaker, String transcript, long now) {
        BotController witness = pick.witness();
        String name = subject.getName().getString();
        String area = describeArea(pick.sightingPos());
        String detail = String.format(Locale.ROOT,
                "mentioned_testimony subject=%s %s area=%s age=%ds exposure=%s",
                name,
                pick.visibleNow() ? "visible right now" : "last sighted",
                area,
                pick.sightingAge() / 20L,
                pick.vague() ? "risky" : "safe");
        boolean llmOnline = !SpeechPayloads.llmClients().isEmpty();
        witness.steering.face(pick.visibleNow() ? subject.getEyePos() : speaker.getEyePos());
        String phraseKey = pick.visibleNow() ? "SIGHTING_VISIBLE" : pick.vague() ? "SIGHTING_VAGUE" : "SIGHTING_REPORT";
        SpeechCoordinator.requestSpeech(
                witness, "curious", "TESTIMONY", name, detail, transcript, phraseKey,
                llmOnline ? speaker.getUuid() : null,
                20.0f, Priority.P2_REACTIVE, false, area);
        LOGGER.info("[wathebots] testimony: {} answers about {}{} ({})",
                witness.name, name, pick.visibleNow() ? " — visible now" : " (" + area + ")",
                pick.vague() ? "vague, exposure risk" : "specific");
    }

    private static String describeArea(Vec3d pos) {
        if (pos == null) return "far end";
        try {
            var grid = NavGridManager.get();
            if (grid != null && grid.isComplete()) {
                return grid.describeArea(BlockPos.ofFloored(pos));
            }
        } catch (Throwable ignored) {}
        return "far end";
    }

    // ------------------------------------------------------------------ A.6/A.7 hearsay on bot lines

    /**
     * Called for every finalized bot utterance: names spoken aloud become HEARSAY /
     * MENTIONED clues in nearby listeners' memories, weighted by the speaker's
     * credibility in that listener's eyes (A.6/A.7).
     */
    public static void onBotUtterance(BotController speakerBot, String text, long now) {
        if (speakerBot == null || text == null || text.isBlank()) return;
        BotRegistry registry = BotRegistry.get();
        if (registry == null || speakerBot.bot == null) return;
        NameResolver.Resolved resolved = NameResolver.resolve(speakerBot.bot, text, true);
        if (resolved.mentioned().isEmpty()) return;

        BotConfig cfg = BotConfig.get();
        double range = cfg.speechHearRange > 0 ? cfg.speechHearRange : FALLBACK_HEAR_RANGE;
        double rangeSq = range * range;
        for (BotController listener : registry.all()) {
            if (listener == speakerBot || !listener.isAlive() || listener.bot.isSpectator()) continue;
            if (listener.bot.getWorld() != speakerBot.bot.getWorld()) continue;
            if (listener.bot.squaredDistanceTo(speakerBot.bot) > rangeSq) continue;
            float cred = 0.70f * listener.memory.getCredibility(speakerBot.bot.getUuid());
            for (ServerPlayerEntity mentioned : resolved.mentioned()) {
                if (mentioned.getUuid().equals(listener.bot.getUuid())) continue;
                String snippet = text.length() > 70 ? text.substring(0, 70) : text;
                listener.memory.addClue("HEARSAY", mentioned.getName().getString(),
                        speakerBot.name + " said: " + snippet, now, cred);
                if (registry.isBot(mentioned)) {
                    listener.memory.addClue("MENTIONED", mentioned.getName().getString(),
                            "named by " + speakerBot.name, now, cred);
                }
            }
        }
    }

    // ------------------------------------------------------------------ housekeeping

    private static void schedule(long atTick, Runnable action) {
        synchronized (DELAYED) {
            DELAYED.addLast(new Delayed(atTick, action));
        }
    }

    /** Drain deferred murmurs/testimonies; called every server tick from {@link SpeechCoordinator#tick(long)}. */
    public static void tick(long now) {
        List<Runnable> due = null;
        synchronized (DELAYED) {
            var it = DELAYED.iterator();
            while (it.hasNext()) {
                Delayed d = it.next();
                if (d.atTick() > now) continue;
                it.remove();
                if (due == null) due = new ArrayList<>();
                due.add(d.action());
            }
        }
        if (due != null) {
            for (Runnable r : due) {
                try {
                    r.run();
                } catch (Throwable t) {
                    LOGGER.warn("[wathebots] deferred speech action failed", t);
                }
            }
        }
    }

    public static void clear() {
        synchronized (DELAYED) {
            DELAYED.clear();
        }
        LAST_NAME_OVERHEARD.clear();
        LAST_TESTIMONY.clear();
        LAST_CHAT_HEARD.clear();
        PersuasionEngine.clear();
        ADDR_DIRECT.set(0);
        ADDR_GROUP.set(0);
        ADDR_AMBIENT.set(0);
        NEAR_MISS.set(0);
        TESTIMONIES.set(0);
        MURMURS.set(0);
        UNRESOLVED_NAMES.clear();
    }

    /** Telemetry for {@code /wathebots speech status} (A.4 unresolved names, A.2 modes). */
    public static String telemetry() {
        String names;
        synchronized (UNRESOLVED_NAMES) {
            names = UNRESOLVED_NAMES.isEmpty() ? "none" : String.join(",", UNRESOLVED_NAMES);
        }
        return String.format(Locale.ROOT,
                "addr d=%d g=%d a=%d unresolvedNames=%d[%s] testimony=%d murmur=%d",
                ADDR_DIRECT.get(), ADDR_GROUP.get(), ADDR_AMBIENT.get(),
                UNRESOLVED_NAMES.size(), names, TESTIMONIES.get(), MURMURS.get());
    }

    /** Remember a genuinely unresolved near-miss token (A.4), keeping the list bounded and ordered. */
    private static void recordUnresolved(String token) {
        if (token == null || token.isBlank()) return;
        synchronized (UNRESOLVED_NAMES) {
            if (!UNRESOLVED_NAMES.add(token)) return;
            while (UNRESOLVED_NAMES.size() > UNRESOLVED_CAP) {
                var it = UNRESOLVED_NAMES.iterator();
                it.next();
                it.remove();
            }
        }
    }

    /** Diagnostic: how would this line resolve? ({@code /wathebots speech resolve <speaker> <text>}) */
    public static String describeResolution(ServerPlayerEntity speaker, String text) {
        NameResolver.Resolved r = NameResolver.resolve(speaker, text);
        StringBuilder sb = new StringBuilder();
        sb.append("mode=").append(r.mode());
        if (r.primary() != null) sb.append(" primary=").append(r.primary().getName().getString());
        sb.append(" mentions=");
        if (r.mentioned().isEmpty()) sb.append("none");
        for (int i = 0; i < r.mentioned().size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(r.mentioned().get(i).getName().getString());
        }
        if (r.hadNearMiss()) sb.append(" nearMiss=").append(r.nearMissToken());
        return sb.toString();
    }

    public static boolean hasLlmClients() {
        return !SpeechPayloads.llmClients().isEmpty();
    }

    private static boolean isPoisonAlertPhrase(String lower) {
        if (lower == null || lower.isEmpty()) return false;
        return lower.contains("i'm poisoned")
                || lower.contains("im poisoned")
                || lower.contains("i got poisoned")
                || lower.contains("been poisoned")
                || lower.contains("was poisoned")
                || lower.contains("am poisoned")
                || lower.contains("feel poisoned")
                || lower.contains("feeling poisoned")
                || lower.contains("poisoned me")
                || lower.contains("drink is poisoned")
                || lower.contains("food is poisoned")
                || lower.contains("bed is poisoned")
                || lower.contains("platter is poisoned")
                || lower.contains("it's poisoned")
                || lower.contains("its poisoned")
                || lower.contains("scorpion");
    }

    private static boolean isLocationQuestionPhrase(String lower) {
        if (lower == null || lower.isEmpty()) return false;
        return lower.contains("where are you")
                || lower.contains("where u at")
                || lower.contains("where you at")
                || lower.contains("where are we")
                || lower.contains("which car")
                || lower.contains("what car")
                || lower.contains("where is everyone")
                || lower.contains("where is everybody");
    }
}
