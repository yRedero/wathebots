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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Off-thread distributed client LLM worker.
 * Calls a local OpenAI-compatible HTTP endpoint (Ollama, llama-server, etc.) using
 * Java 21's built-in {@link HttpClient} with zero extra dependencies.
 */
public final class ClientLlmWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-llm");
    private static final Gson GSON = new Gson();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wathebots-llm-worker");
        t.setDaemon(true);
        return t;
    });

    private ClientLlmWorker() {}

    public static void submit(LlmJobPayload job) {
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.enableLlmWorker) return;

        EXEC.submit(() -> {
            try {
                String text = callOpenAiCompatible(cfg, job);
                if (text != null && !text.isBlank()
                        && ClientPlayNetworking.canSend(SpeechResultPayload.ID)) {
                    ClientPlayNetworking.send(new SpeechResultPayload(job.requestId(), text));
                }
            } catch (Exception e) {
                LOGGER.debug("[wathebots-llm] job {} failed: {}", job.requestId(), e.getMessage());
            }
        });
    }

    private static String callOpenAiCompatible(ClientVoiceConfig cfg, LlmJobPayload job) throws Exception {
        String lang = (job.language() == null || job.language().isBlank()) ? "en" : job.language();
        String systemPrompt =
                "You are " + job.speakerName() + ", a passenger on a luxury murder-mystery train (The Harpy Express). "
                        + "Traits: " + job.personaTag() + ". "
                        + "Reply in language code '" + lang + "' with ONE short natural spoken sentence (max 18 words). "
                        + "No quotes, no stage directions, no markdown, never reveal internal role names. "
                        + "Stay strictly grounded in the given clues and situation.";

        StringBuilder user = new StringBuilder();
        user.append("Tone: ").append(job.tone()).append('\n');
        user.append("Event: ").append(job.clueType());
        if (!job.subject().isBlank()) user.append(" about ").append(job.subject());
        user.append('\n');
        if (!job.detail().isBlank()) user.append("Context: ").append(job.detail()).append('\n');
        if (!job.recentClues().isBlank()) user.append("Recent clues: ").append(job.recentClues()).append('\n');
        if (!job.heardPrompt().isBlank()) user.append("Someone nearby just said: \"").append(job.heardPrompt()).append("\"\n");
        user.append("Say your line:");

        JsonObject sysMsg = new JsonObject();
        sysMsg.addProperty("role", "system");
        sysMsg.addProperty("content", systemPrompt);
        JsonObject usrMsg = new JsonObject();
        usrMsg.addProperty("role", "user");
        usrMsg.addProperty("content", user.toString());

        JsonArray messages = new JsonArray();
        messages.add(sysMsg);
        messages.add(usrMsg);

        JsonObject body = new JsonObject();
        body.addProperty("model", cfg.llmModel);
        body.add("messages", messages);
        body.addProperty("max_tokens", 48);
        body.addProperty("temperature", 0.75);
        body.addProperty("stream", false);

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(cfg.llmEndpoint))
                .timeout(Duration.ofMillis(3500))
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
        return msg != null && msg.has("content") ? msg.get("content").getAsString().trim() : "";
    }
}
