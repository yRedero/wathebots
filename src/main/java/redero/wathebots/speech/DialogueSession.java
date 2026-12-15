package redero.wathebots.speech;

import net.minecraft.server.network.ServerPlayerEntity;
import redero.wathebots.bot.BotController;
import redero.wathebots.config.BotConfig;
import redero.wathebots.net.SpeechPayloads.LlmJobPayload;
import redero.wathebots.speech.SpeechScheduler.Priority;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * P5c server-side multi-turn dialogue session manager.
 *
 * <p>Tracks per-{@code (botUuid, playerUuid)} conversation turns, engages a
 * provisional focus lock on the bot the moment a player speaks (so the bot
 * stops wandering and faces the speaker while Ollama generates), preempts
 * older conversations when a second human speaks up close, and serializes
 * secondary responders so two nearby bots react sequentially instead of
 * talking over each other.
 */
public final class DialogueSession {

    public record Turn(char speaker, String text, long tick) {}

    public static final class Session {
        public final int sessionId;
        public final UUID botId;
        public final UUID playerId;
        public final String playerName;
        public final Deque<Turn> turns = new ArrayDeque<>();
        public long lastActivityTick;
        public int turnCount;
        public boolean provisional;

        Session(int sessionId, UUID botId, UUID playerId, String playerName, long now) {
            this.sessionId = sessionId;
            this.botId = botId;
            this.playerId = playerId;
            this.playerName = playerName;
            this.lastActivityTick = now;
        }

        void append(char role, String text, long now) {
            if (text == null || text.isBlank()) return;
            String clipped = text.replace('\n', ' ').trim();
            if (clipped.length() > 176) clipped = clipped.substring(0, 176).trim();
            turns.addLast(new Turn(role, clipped, now));
            while (turns.size() > MAX_STORED_TURNS) turns.removeFirst();
            lastActivityTick = now;
            if (role == 'A') turnCount++;
        }

        /** Up to {@code maxEntries} recent turns formatted as {@code "U|<text>"} / {@code "A|<text>"}. */
        public List<String> recentHistory(int maxEntries) {
            List<Turn> all = new ArrayList<>(turns);
            int start = Math.max(0, all.size() - maxEntries);
            List<String> out = new ArrayList<>(all.size() - start);
            for (int i = start; i < all.size(); i++) {
                Turn t = all.get(i);
                out.add(t.speaker() + "|" + t.text());
            }
            return out;
        }
    }

    /** Queued second bot waiting for the primary bot's reply so they never talk simultaneously. */
    private record PendingSecondary(
            UUID primaryBotId,
            String primaryBotName,
            BotController secondaryBot,
            ServerPlayerEntity speaker,
            String transcript,
            String tone,
            String intent,
            float maxRange,
            boolean greeting,
            long createdTick
    ) {}

    private record Key(UUID botId, UUID playerId) {}

    private static final int MAX_STORED_TURNS = 12;
    private static final int HISTORY_WIRE_LIMIT = 6;
    private static final int PROVISIONAL_FOCUS_TICKS = 20 * 10; // 10 s while Ollama generates
    private static final int POST_REPLY_FOCUS_TICKS = 20 * 6;   // 6 s attentive pause for follow-up
    private static final long SECONDARY_MAX_WAIT_TICKS = 20L * 6L;

    private static final AtomicInteger NEXT_SESSION_ID = new AtomicInteger();
    private static final Map<Key, Session> SESSIONS = new ConcurrentHashMap<>();
    /** Bot UUID -> player UUID it is currently locked in conversation with. */
    private static final Map<UUID, UUID> ACTIVE_PARTNER = new ConcurrentHashMap<>();
    /** Primary bot UUID -> queued secondary responder waiting for the primary line. */
    private static final Map<UUID, PendingSecondary> PENDING_SECONDARIES = new ConcurrentHashMap<>();

    private DialogueSession() {}

    /**
     * Open or continue a conversation session when {@code speaker} addresses {@code bot}.
     * Preempts an older partner if a different player addresses the bot directly or within 8 blocks.
     * Immediately places {@code bot} into provisional conversation focus so it stops &amp; faces the speaker.
     */
    public static Session beginProvisional(BotController bot, ServerPlayerEntity speaker,
                                           String playerText, boolean directAddress, long now) {
        if (bot == null || speaker == null) return null;
        UUID botId = bot.bot.getUuid();
        UUID playerId = speaker.getUuid();

        // Second-human preemption: if another player was talking earlier and this speaker is
        // directly addressing or within 8 blocks, gracefully close the stale partner lock.
        UUID prevPartner = ACTIVE_PARTNER.get(botId);
        if (prevPartner != null && !prevPartner.equals(playerId)) {
            boolean closeEnough = directAddress || bot.bot.squaredDistanceTo(speaker) <= 8.0 * 8.0;
            if (closeEnough) {
                SESSIONS.remove(new Key(botId, prevPartner));
                ACTIVE_PARTNER.put(botId, playerId);
            }
        } else {
            ACTIVE_PARTNER.put(botId, playerId);
        }

        BotConfig cfg = BotConfig.get();
        long idleLimit = Math.max(200, cfg.speechSessionIdleTicks);
        int maxTurns = Math.max(2, cfg.speechMaxTurns);

        Key key = new Key(botId, playerId);
        Session session = SESSIONS.get(key);
        if (session == null
                || now - session.lastActivityTick > idleLimit
                || session.turnCount >= maxTurns) {
            session = new Session(NEXT_SESSION_ID.incrementAndGet(), botId, playerId,
                    speaker.getName().getString(), now);
            SESSIONS.put(key, session);
        }
        synchronized (session) {
            session.append('U', playerText, now);
            session.provisional = true;
        }
        bot.enterConversationFocus(playerId, PROVISIONAL_FOCUS_TICKS);
        return session;
    }

    /** Retrieve up to 6 recent turns formatted for {@link LlmJobPayload#history()}. */
    public static List<String> recentHistory(UUID botId, UUID playerId) {
        if (botId == null || playerId == null) return List.of();
        Session session = SESSIONS.get(new Key(botId, playerId));
        if (session == null) return List.of();
        synchronized (session) {
            return session.recentHistory(HISTORY_WIRE_LIMIT);
        }
    }

    /** Record the bot's finalized reply, settle focus lock, and trigger any queued secondary responder. */
    public static void recordBotReply(BotController bot, UUID playerId, int sessionId, String reply, long now) {
        if (bot == null) return;
        UUID botId = bot.bot.getUuid();
        if (playerId != null) {
            Session session = SESSIONS.get(new Key(botId, playerId));
            if (session != null && (sessionId <= 0 || session.sessionId == sessionId)) {
                synchronized (session) {
                    session.append('A', reply, now);
                    session.provisional = false;
                }
                int maxTurns = Math.max(2, BotConfig.get().speechMaxTurns);
                if (session.turnCount >= maxTurns) {
                    bot.clearConversationFocus();
                } else {
                    bot.enterConversationFocus(playerId, POST_REPLY_FOCUS_TICKS);
                }
            }
        }
        dispatchSecondary(botId, reply, now);
    }

    /** Called when an in-flight conversational LLM job times out or fails. */
    public static void onTimeoutOrAbort(BotController bot, UUID playerId, int sessionId, long now) {
        if (bot == null) return;
        UUID botId = bot.bot.getUuid();
        if (playerId != null) {
            Session session = SESSIONS.get(new Key(botId, playerId));
            if (session != null && (sessionId <= 0 || session.sessionId == sessionId)) {
                synchronized (session) {
                    session.provisional = false;
                }
            }
        }
        bot.clearConversationFocus();
        dispatchSecondary(botId, null, now);
    }

    /** Queue a second nearby bot to reply right after {@code primaryBot} finishes speaking. */
    public static void queueSecondary(BotController primaryBot, BotController secondaryBot,
                                      ServerPlayerEntity speaker, String transcript, String tone,
                                      String intent, float maxRange, boolean greeting, long now) {
        if (primaryBot == null || secondaryBot == null || speaker == null) return;
        if (primaryBot == secondaryBot) return;
        PENDING_SECONDARIES.put(primaryBot.bot.getUuid(), new PendingSecondary(
                primaryBot.bot.getUuid(), primaryBot.name, secondaryBot, speaker,
                transcript, tone, intent, maxRange, greeting, now));
    }

    private static void dispatchSecondary(UUID primaryBotId, String primaryReply, long now) {
        PendingSecondary pending = PENDING_SECONDARIES.remove(primaryBotId);
        if (pending == null) return;
        BotController sec = pending.secondaryBot();
        ServerPlayerEntity speaker = pending.speaker();
        if (sec == null || !sec.isAlive() || sec.bot.isSpectator()) return;
        if (speaker == null || !speaker.isAlive() || speaker.isSpectator()) return;
        if (sec.bot.squaredDistanceTo(speaker) > 14.0 * 14.0) return;

        Session session = beginProvisional(sec, speaker, pending.transcript(), false, now);
        int sid = session != null ? session.sessionId : 0;
        String detail = "Speaker=" + speaker.getName().getString()
                + " | " + pending.primaryBotName()
                + (primaryReply != null && !primaryReply.isBlank()
                        ? " just replied: \"" + primaryReply + "\" — chime in briefly without repeating them"
                        : " stayed quiet — chime in briefly");
        int mask = SpeechCoordinator.computeAllowedActionsMask(sec, speaker, pending.intent(), now);
        SpeechCoordinator.requestSpeech(
                sec, pending.tone(), "PLAYER_CONVERSATION", speaker.getName().getString(),
                detail, pending.transcript(), pending.greeting() ? "GREETING_REPLY" : null,
                speaker.getUuid(), pending.maxRange(), Priority.P1_CONVERSATIONAL,
                pending.greeting(), null, LlmJobPayload.MODE_CONVERSATION, pending.intent(), mask, sid);
    }

    /** Periodic cleanup called every server tick from {@link SpeechScheduler#tick(long)}. */
    public static void tick(long now) {
        long idleLimit = Math.max(200, BotConfig.get().speechSessionIdleTicks);
        Iterator<Map.Entry<Key, Session>> it = SESSIONS.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Key, Session> e = it.next();
            Session s = e.getValue();
            if (now - s.lastActivityTick > idleLimit) {
                it.remove();
                ACTIVE_PARTNER.remove(s.botId, s.playerId);
            }
        }
        Iterator<Map.Entry<UUID, PendingSecondary>> sit = PENDING_SECONDARIES.entrySet().iterator();
        while (sit.hasNext()) {
            Map.Entry<UUID, PendingSecondary> e = sit.next();
            if (now - e.getValue().createdTick() > SECONDARY_MAX_WAIT_TICKS) {
                sit.remove();
            }
        }
    }

    public static void clear() {
        SESSIONS.clear();
        ACTIVE_PARTNER.clear();
        PENDING_SECONDARIES.clear();
    }

    public static int activeCount() {
        return SESSIONS.size();
    }

    /** Format active multi-turn dialogue sessions for {@code /wathebots speech transcript [botName]}. */
    public static List<String> formatSessionsForBot(UUID botId) {
        List<String> lines = new ArrayList<>();
        for (Session s : SESSIONS.values()) {
            if (botId != null && !s.botId.equals(botId)) continue;
            synchronized (s) {
                lines.add(String.format(Locale.ROOT, "Session #%d with %s (turns=%d, provisional=%b):",
                        s.sessionId, s.playerName, s.turnCount, s.provisional));
                for (Turn t : s.turns) {
                    lines.add("  " + (t.speaker() == 'U' ? s.playerName : "Bot") + ": " + t.text());
                }
            }
        }
        return lines;
    }
}
