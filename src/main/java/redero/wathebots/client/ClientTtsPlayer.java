package redero.wathebots.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.minecraft.client.MinecraftClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.net.SpeechPayloads.BotUtterancePayload;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Off-thread local TTS synthesizer. Supports:
 * <ul>
 *   <li>{@code "http"}: OpenAI-compatible {@code /v1/audio/speech} (Kokoro-FastAPI, Piper HTTP, etc.)</li>
 *   <li>{@code "cli"}: local {@code espeak-ng --stdout} subprocess fallback</li>
 * </ul>
 * Decodes returned WAV bytes into 16-bit mono PCM and plays via {@link SpatialAudioEngine}.
 */
public final class ClientTtsPlayer {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-tts");
    private static final Gson GSON = new Gson();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wathebots-tts-worker");
        t.setDaemon(true);
        return t;
    });

    private ClientTtsPlayer() {}

    public static void speak(MinecraftClient client, BotUtterancePayload utterance) {
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.enableTts || utterance.text() == null || utterance.text().isBlank()) return;

        EXEC.submit(() -> {
            try {
                byte[] wav = "cli".equalsIgnoreCase(cfg.ttsBackend)
                        ? synthesizeCli(cfg, utterance.text())
                        : synthesizeHttp(cfg, utterance.text(), utterance.voiceSeed());
                if (wav == null || wav.length < 44) return;

                try (AudioInputStream raw = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav))) {
                    AudioFormat src = raw.getFormat();
                    AudioFormat target = new AudioFormat(
                            AudioFormat.Encoding.PCM_SIGNED,
                            src.getSampleRate(),
                            16,
                            1,
                            2,
                            src.getSampleRate(),
                            false);
                    try (AudioInputStream pcmStream = AudioSystem.getAudioInputStream(target, raw)) {
                        byte[] pcm = pcmStream.readAllBytes();
                        int sampleRate = Math.round(target.getSampleRate());
                        UUID id = safeUuid(utterance.speakerUuid());
                        client.execute(() -> SpatialAudioEngine.playPcm16Mono(
                                id, pcm, sampleRate,
                                utterance.x(), utterance.y(), utterance.z(),
                                utterance.maxRange(), cfg.ttsVolume, utterance.priority()));
                    }
                }
            } catch (Exception e) {
                LOGGER.debug("[wathebots-tts] synthesis failed: {}", e.getMessage());
            }
        });
    }

    private static byte[] synthesizeHttp(ClientVoiceConfig cfg, String text, int voiceSeed) throws Exception {
        List<String> voices = cfg.ttsVoices;
        String voice = (voices == null || voices.isEmpty())
                ? "af_heart"
                : voices.get(Math.floorMod(voiceSeed, voices.size()));

        JsonObject body = new JsonObject();
        body.addProperty("model", "kokoro");
        body.addProperty("input", text);
        body.addProperty("voice", voice);
        body.addProperty("response_format", "wav");

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(cfg.ttsEndpoint))
                .timeout(Duration.ofSeconds(4))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(body)))
                .build();

        HttpResponse<byte[]> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofByteArray());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IllegalStateException("TTS HTTP " + resp.statusCode());
        }
        return resp.body();
    }

    private static byte[] synthesizeCli(ClientVoiceConfig cfg, String text) throws Exception {
        Process p = new ProcessBuilder(cfg.ttsCliCommand, "--stdout", text).start();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        p.getInputStream().transferTo(out);
        p.waitFor();
        return out.toByteArray();
    }

    private static UUID safeUuid(String s) {
        try {
            return UUID.fromString(s);
        } catch (Exception e) {
            return new UUID(0L, 0L);
        }
    }
}
