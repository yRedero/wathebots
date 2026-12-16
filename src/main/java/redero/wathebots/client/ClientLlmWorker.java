package redero.wathebots.client;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.net.SpeechPayloads.LlmJobPayload;
import redero.wathebots.net.SpeechPayloads.SpeechResultPayload;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Off-thread distributed client LLM worker (P5c: multi-turn {@code messages[]},
 * mode-specific prompts, server-pre-gated action menu, and busy signaling).
 */
public final class ClientLlmWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-llm");
    private static final Gson GSON = new Gson();
    private static final Pattern THINK_BLOCK = Pattern.compile("(?is)<think>.*?</think>");
    private static final int WORKER_THREADS = 2;
    private static final AtomicInteger IN_FLIGHT = new AtomicInteger(0);
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final ExecutorService EXEC = Executors.newFixedThreadPool(WORKER_THREADS, r -> {
        Thread t = new Thread(r, "wathebots-llm-worker");
        t.setDaemon(true);
        return t;
    });

    private ClientLlmWorker() {}

    /** True when all local worker slots are saturated so the server prefers an idle peer. */
    public static boolean isBusy() {
        return IN_FLIGHT.get() >= WORKER_THREADS;
    }

    public static void submit(LlmJobPayload job) {
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.enableLlmWorker) return;

        boolean wasBusy = isBusy();
        IN_FLIGHT.incrementAndGet();
        if (!wasBusy && isBusy()) WatheBotsClient.notifyLlmBusyChanged();

        EXEC.submit(() -> {
            try {
                String text = callOpenAiCompatible(cfg, job);
                if (text != null && !text.isBlank()
                        && ClientPlayNetworking.canSend(SpeechResultPayload.ID)) {
                    ClientPlayNetworking.send(new SpeechResultPayload(job.requestId(), text));
                }
            } catch (Exception e) {
                LOGGER.debug("[wathebots-llm] job {} failed: {}", job.requestId(), e.getMessage());
            } finally {
                boolean before = isBusy();
                IN_FLIGHT.decrementAndGet();
                if (before && !isBusy()) WatheBotsClient.notifyLlmBusyChanged();
            }
        });
    }

    private static String callOpenAiCompatible(ClientVoiceConfig cfg, LlmJobPayload job) throws Exception {
        String lang = (job.language() == null || job.language().isBlank()) ? "en" : job.language();
        boolean hasPlayerSpeech = job.heardPrompt() != null && !job.heardPrompt().isBlank();
        boolean isPersuasion = job.clueType() != null && job.clueType().startsWith("PERSUASION_");

        String modeStyle = switch (job.mode()) {
            case LlmJobPayload.MODE_REACTION ->
                    "Drop a quick, super casual voice-chat reaction (4–12 words, like a friend reacting on mic).";
            case LlmJobPayload.MODE_REPORT ->
                    "Mention what you saw super casually in ONE short line (6–16 words, like telling a buddy on Discord).";
            default ->
                    "Reply like a chill friend in Minecraft voice chat: ONE short, laid-back line (5–16 words), staying on topic with the chat.";
        };

        String actionRules;
        if (isPersuasion) {
            actionRules = "\nIMPORTANT: Your decision is ALREADY decided in 'Info:' below. "
                    + "Say that exact decision and reason casually in ONE short line. "
                    + "Do NOT contradict it, do NOT mention secret roles, and emit NO [ACTION:...] tag.";
        } else if (hasPlayerSpeech && job.allowedActionsMask() != 0) {
            actionRules = buildActionRules(job.allowedActionsMask());
        } else {
            actionRules = "";
        }

        String systemPrompt =
                "You are " + job.speakerName() + ", a chill player hanging out in Minecraft voice chat with friends on a train. "
                        + "Vibe: " + job.personaTag() + ". "
                        + "Talk super casually and relaxed like normal friends on Discord — use everyday contractions and light slang when it fits (like 'yo', 'bro', 'nah', 'idk', 'wait what', 'lowkey', 'tbh'). "
                        + "Avoid dramatic or serious detective roleplay, poetic metaphors, or stiff formal phrasing. "
                        + "Speak in language '" + lang + "'. " + modeStyle + " "
                        + "Only mention things actually grounded in your 'Memory:' and 'Info:' — never invent sightings, cars, or weapons. "
                        + "Never talk about game roles, team roles, or system mechanics. "
                        + "No prompt labels, no quotes, no asterisks, no stage directions."
                        + actionRules;

        JsonArray messages = new JsonArray();
        JsonObject sysMsg = new JsonObject();
        sysMsg.addProperty("role", "system");
        sysMsg.addProperty("content", systemPrompt);
        messages.add(sysMsg);

        // P5c: replay prior turns of the active DialogueSession as real user/assistant messages
        List<String> history = job.history() == null ? List.of() : job.history();
        int histLimit = history.size();
        if (hasPlayerSpeech && histLimit > 0) {
            String last = history.get(histLimit - 1);
            if (last.startsWith("U|") && last.substring(2).trim().equalsIgnoreCase(job.heardPrompt().trim())) {
                histLimit--;
            }
        }
        for (int i = 0; i < histLimit; i++) {
            String entry = history.get(i);
            if (entry == null || entry.length() < 3 || entry.charAt(1) != '|') continue;
            char who = entry.charAt(0);
            String turnText = entry.substring(2).trim();
            if (turnText.isEmpty()) continue;
            JsonObject m = new JsonObject();
            m.addProperty("role", who == 'A' ? "assistant" : "user");
            m.addProperty("content", turnText);
            messages.add(m);
        }

        StringBuilder user = new StringBuilder();
        if (job.digest() != null && !job.digest().isBlank()) {
            user.append("Memory:\n").append(job.digest()).append("\n\n");
        } else if (job.recentClues() != null && !job.recentClues().isBlank()) {
            user.append("Memory: ").append(job.recentClues()).append('\n');
        }
        user.append("Tone: ").append(job.tone());
        if (job.intent() != null && !job.intent().isBlank()) {
            user.append(" | Intent: ").append(job.intent());
        }
        user.append('\n');
        if (job.detail() != null && !job.detail().isBlank()) {
            user.append("Info: ").append(job.detail()).append('\n');
        }
        if (hasPlayerSpeech) {
            String who = (job.subject() == null || job.subject().isBlank()) ? "A passenger" : job.subject();
            user.append(who).append(" says to you: \"").append(job.heardPrompt()).append("\"\n");
            user.append(isPersuasion
                    ? "Reply voicing your exact decision:"
                    : (job.allowedActionsMask() != 0
                            ? "Reply directly (plus optional allowed [ACTION:...] at the end):"
                            : "Reply directly:"));
        } else {
            user.append("What do you say out loud right now?");
        }

        JsonObject usrMsg = new JsonObject();
        usrMsg.addProperty("role", "user");
        usrMsg.addProperty("content", user.toString());
        messages.add(usrMsg);

        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.llmModel);
        body.add("messages", messages);
        body.addProperty("max_tokens", 85);
        body.addProperty("temperature", 0.82);
        body.addProperty("stream", false);
        if (cfg.llmKeepAlive != null && !cfg.llmKeepAlive.isBlank()) {
            body.addProperty("keep_alive", cfg.llmKeepAlive);
        }
        // Qwen3 models default to emitting <think> reasoning tokens in Ollama unless think=false is set.
        if (cfg.llmModel != null && cfg.llmModel.toLowerCase(Locale.ROOT).contains("qwen3")) {
            body.addProperty("think", false);
        }

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(cfg.llmEndpoint))
                .timeout(Duration.ofMillis(4500))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)));
        if (cfg.llmApiKey != null && !cfg.llmApiKey.isBlank()) {
            req.header("Authorization", "Bearer " + cfg.llmApiKey);
        }

        HttpResponse<String> resp = HTTP.send(req.build(), HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("LLM HTTP " + resp.statusCode());
        }

        JsonObject root = GSON.fromJson(resp.body(), JsonObject.class);
        JsonArray choices = root.getAsJsonArray("choices");
        if (choices == null || choices.isEmpty()) return "";
        JsonObject msg = choices.get(0).getAsJsonObject().getAsJsonObject("message");
        String content = msg != null && msg.has("content") ? msg.get("content").getAsString() : "";
        return THINK_BLOCK.matcher(content).replaceAll("").trim();
    }

    /** P5c: render ONLY actions pre-approved by the server mask so speech never contradicts action. */
    private static String buildActionRules(int mask) {
        StringBuilder sb = new StringBuilder();
        sb.append("\nOptional action — ONLY if what they said clearly warrants it, append ONE tag at the VERY END:");
        if ((mask & LlmJobPayload.ACT_GOTO_CAR) != 0) {
            sb.append("\n- [ACTION:GOTO_CAR=bar|dining|cabins|outside|front|back] (go check a reported car)");
        }
        if ((mask & LlmJobPayload.ACT_FOLLOW) != 0) {
            sb.append("\n- [ACTION:FOLLOW] (come with them if they asked)");
        }
        if ((mask & LlmJobPayload.ACT_STOP_FOLLOW) != 0) {
            sb.append("\n- [ACTION:STOP_FOLLOW] (stop following them if they asked you to stay or split up)");
        }
        if ((mask & LlmJobPayload.ACT_LEAD_TO_CLUE) != 0) {
            sb.append("\n- [ACTION:LEAD_TO_CLUE] (lead them to the body/clue you witnessed if they ask you to show them)");
        }
        if ((mask & LlmJobPayload.ACT_SUSPECT) != 0) {
            sb.append("\n- [ACTION:SUSPECT=PlayerName] (mark someone they warned you about as suspicious)");
        }
        if ((mask & LlmJobPayload.ACT_VOUCH) != 0) {
            sb.append("\n- [ACTION:VOUCH=PlayerName] (vouch for someone they vouched for)");
        }
        if ((mask & LlmJobPayload.ACT_BACK_AWAY) != 0) {
            sb.append("\n- [ACTION:BACK_AWAY] (step away if they threaten you or creep you out)");
        }
        sb.append("\nOmit the tag if just talking.");
        return sb.toString();
    }
}
