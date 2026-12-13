package redero.wathebots.speech;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.text.Text;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotMemory;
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

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Server-side coordinator for distributed client-side LLM phrase generation.
 * Zero GPU and zero audio bandwidth on the server: dispatches compact
 * {@link LlmJobPayload} jobs round-robin to one opted-in client, sanitizes the
 * returned text, and broadcasts finalized {@link BotUtterancePayload} to nearby clients.
 */
public final class SpeechCoordinator {
    private static final long BOT_SPEECH_COOLDOWN_TICKS = 20L * 7L;

    private record PendingJob(
            String requestId,
            UUID speakerId,
            String speakerName,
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

    /** Request a natural, LLM-generated utterance for a bot. */
    public static void requestSpeech(
            BotController speaker,
            String tone,
            String clueType,
            String subject,
            String detail,
            String heardPrompt,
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
        if (PENDING.size() >= Math.max(1, cfg.speechMaxConcurrentJobs)) return;

        List<UUID> workers = SpeechPayloads.llmClients();
        if (workers.isEmpty()) {
            TOTAL_DROPPED_NO_LLM.incrementAndGet();
            return;
        }

        // Round-robin pick an online LLM client capable of receiving LlmJobPayload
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
        LlmJobPayload job = new LlmJobPayload(
                requestId,
                speaker.bot.getUuidAsString(),
                speaker.name,
                personaTag.length() > 96 ? personaTag.substring(0, 96) : personaTag,
                tone == null ? "casual" : tone,
                clueType == null ? "CHAT" : clueType,
                subject == null ? "" : subject,
                detail == null ? "" : detail,
                recentClues,
                heardPrompt == null ? "" : (heardPrompt.length() > 256 ? heardPrompt.substring(0, 256) : heardPrompt),
                cfg.speechLanguage == null ? "en" : cfg.speechLanguage);

        if (SpeechPayloads.sendLlmJob(chosen, job)) {
            PENDING.put(requestId, new PendingJob(
                    requestId,
                    speaker.bot.getUuid(),
                    speaker.name,
                    job.tone(),
                    speaker.bot.getX(),
                    speaker.bot.getY(),
                    speaker.bot.getZ(),
                    maxRange,
                    now));
            LAST_SPOKE_TICK.put(speaker.bot.getUuid(), now);
            TOTAL_DISPATCHED.incrementAndGet();
        }
    }

    /** Called when an assigned client returns a generated line via {@link SpeechResultPayload}. */
    public static void onLlmResult(MinecraftServer server, ServerPlayerEntity fromClient, SpeechResultPayload result) {
        PendingJob job = PENDING.remove(result.requestId());
        if (job == null) return;
        String clean = sanitize(result.text());
        if (clean.isEmpty()) return;

        TOTAL_COMPLETED.incrementAndGet();
        BotUtterancePayload out = new BotUtterancePayload(
                job.speakerId().toString(),
                job.speakerName(),
                job.speakerId().hashCode(),
                job.tone(),
                clean,
                job.x(),
                job.y(),
                job.z(),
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

    private static String sanitize(String raw) {
        if (raw == null) return "";
        String s = raw.replace('\n', ' ').replace('\r', ' ').trim();
        // Strip outer quotes if the model wrapped the line
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            s = s.substring(1, s.length() - 1).trim();
        }
        // Guard against leaking internal identifiers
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
