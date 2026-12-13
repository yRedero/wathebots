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
 * Generates natural spoken dialogue AND optional {@code [ACTION:...]} gameplay decisions.
 */
public final class ClientLlmWorker {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-llm");
    private static final Gson GSON = new Gson();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final ExecutorService EXEC = Executors.newFixedThreadPool(2, r -> {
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
        boolean hasPlayerSpeech = job.heardPrompt() != null && !job.heardPrompt().isBlank();

        String actionRules = hasPlayerSpeech
                ? "\nIf what they said warrants a physical action, append ONE tag at the VERY END of your reply:\n"
                  + "- [ACTION:GOTO_CAR=bar] or dining, cabins, outside, front, back (if they report a dead body/clue in another car or ask you to check a car)\n"
                  + "- [ACTION:FOLLOW] (if they ask you to follow/come with them and you trust them)\n"
                  + "- [ACTION:SUSPECT=PlayerName] (if they accuse or report someone suspicious)\n"
                  + "- [ACTION:VOUCH=PlayerName] (if they vouch for someone's innocence)\n"
                  + "- [ACTION:BACK_AWAY] (if they threaten you or sound dangerous)\n"
                  + "Omit the tag if just chatting."
                : "";

        String systemPrompt =
                "You are " + job.speakerName() + ", a real human player in a tense murder-mystery game aboard a luxury night train (The Harpy Express). "
                        + "Personality: " + job.personaTag() + ". "
                        + "Speak in language '" + lang + "' — ONE short, casual, natural spoken sentence (6–18 words, like real voice chat). "
                        + "NEVER repeat prompt labels like 'Tone:' or 'Context:', NEVER say 'small talk', no quotes, no asterisks, no stage directions."
                        + actionRules;

        StringBuilder user = new StringBuilder();
        user.append("Situation (").append(job.tone()).append("): ").append(job.clueType());
        if (!job.subject().isBlank()) user.append(" — ").append(job.subject());
        user.append('\n');
        if (!job.detail().isBlank()) user.append("Info: ").append(job.detail()).append('\n');
        if (!job.recentClues().isBlank()) user.append("Your memory: ").append(job.recentClues()).append('\n');
        if (hasPlayerSpeech) {
            user.append(job.subject()).append(" just said to you: \"").append(job.heardPrompt()).append("\"\n");
            user.append("Reply directly to them (plus optional [ACTION:...] at the end):");
        } else {
            user.append("What do you say out loud right now?");
        }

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
        body.addProperty("max_tokens", 64);
        body.addProperty("temperature", 0.8);
        body.addProperty("stream", false);

        HttpRequest.Builder req = HttpRequest.newBuilder()
                .uri(URI.create(cfg.llmEndpoint))
                .timeout(Duration.ofMillis(3800))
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
