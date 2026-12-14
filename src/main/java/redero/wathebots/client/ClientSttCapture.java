package redero.wathebots.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.net.SpeechPayloads.PlayerSpeechPayload;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.TargetDataLine;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Local Push-to-Talk STT capture + HTTP transcription (whisper.cpp {@code /inference}
 * or OpenAI-compatible {@code /v1/audio/transcriptions}). Sends only the compact
 * text transcript ({@link PlayerSpeechPayload}) to the server.
 */
public final class ClientSttCapture {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-stt");
    private static final Gson GSON = new Gson();
    private static final int SAMPLE_RATE = 16_000;
    private static final int MIN_BYTES = SAMPLE_RATE * 2 / 3; // ~0.33s
    private static final int MAX_BYTES = SAMPLE_RATE * 2 * 8; // 8s max
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wathebots-stt-worker");
        t.setDaemon(true);
        return t;
    });
    private static final AtomicBoolean RECORDING = new AtomicBoolean(false);
    /** P5b F.4: roster CSV pushed by the server (SpeechRosterPayload) for prompt biasing. */
    private static volatile String rosterNames = "";
    /** Shift was held at some point during the current capture → whisper candidate. */
    private static final AtomicBoolean WHISPER_HINT = new AtomicBoolean(false);
    /** Fixed WATHE vocabulary appended to every prompt (names come from the roster push). */
    private static final String WATHE_TERMS =
            "crowbar, vigilante, knife, poison, scorpion, body bag, dining car, bar car, "
                    + "cabins, gangway, roof, lounge, killer, innocent, revolver";

    private ClientSttCapture() {}

    /** Called from the SpeechRosterPayload receiver on join / round start. */
    public static void setRoster(String namesCsv) {
        rosterNames = namesCsv == null ? "" : namesCsv;
    }

    /** Called every client tick while PTT is held; latches the whisper modifier. */
    public static void noteWhisperModifier(boolean shiftDown) {
        if (shiftDown) WHISPER_HINT.set(true);
    }

    /** Start capturing microphone PCM until {@link #stopAndTranscribe()} is called. */
    public static void startRecording() {
        if (!ClientVoiceConfig.get().enableStt) return;
        if (!RECORDING.compareAndSet(false, true)) return;
        WHISPER_HINT.set(false);

        EXEC.submit(() -> {
            AudioFormat fmt = new AudioFormat(SAMPLE_RATE, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                LOGGER.debug("[wathebots-stt] no compatible microphone line found");
                RECORDING.set(false);
                return;
            }
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            try (TargetDataLine line = (TargetDataLine) AudioSystem.getLine(info)) {
                line.open(fmt);
                line.start();
                byte[] buf = new byte[2048];
                while (RECORDING.get() && pcm.size() < MAX_BYTES) {
                    int n = line.read(buf, 0, buf.length);
                    if (n > 0) pcm.write(buf, 0, n);
                }
                line.stop();
            } catch (Exception e) {
                LOGGER.debug("[wathebots-stt] mic capture failed: {}", e.getMessage());
                RECORDING.set(false);
                return;
            }
            byte[] audio = pcm.toByteArray();
            if (audio.length < MIN_BYTES) return;
            transcribeAndSend(ClientVoiceConfig.get(), wrapWav(audio, SAMPLE_RATE), audio);
        });
    }

    public static void stopAndTranscribe() {
        RECORDING.set(false);
    }

    /** Mean squared amplitude of 16-bit LE PCM, normalized to [0, 1] (whisper heuristic). */
    private static float meanRms(byte[] pcm16le) {
        if (pcm16le.length < 2) return 0f;
        ByteBuffer bb = ByteBuffer.wrap(pcm16le).order(ByteOrder.LITTLE_ENDIAN);
        double sum = 0;
        int n = 0;
        while (bb.remaining() >= 2 && n < pcm16le.length / 2) {
            double v = bb.getShort() / 32768.0;
            sum += v * v;
            n++;
        }
        return n == 0 ? 0f : (float) Math.sqrt(sum / n);
    }

    /** Roster + WATHE vocabulary prompt for Whisper biasing (F.4); empty when no roster yet. */
    private static String buildPrompt() {
        String names = rosterNames;
        if (names == null || names.isBlank()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("The Last Voyage of the Harpy Express. Passengers: ").append(names).append(". ");
        sb.append("Terms: ").append(WATHE_TERMS).append('.');
        return sb.toString();
    }

    private static void transcribeAndSend(ClientVoiceConfig cfg, byte[] wavBytes, byte[] rawPcm) {
        try {
            String boundary = "----WatheBotsBoundary" + System.nanoTime();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            // Prompt-biasing fields first (whisper.cpp reads initial_prompt, OpenAI-compatible reads prompt).
            String prompt = buildPrompt();
            if (!prompt.isEmpty()) {
                for (String field : new String[]{"initial_prompt", "prompt"}) {
                    String part = "--" + boundary + "\r\n"
                            + "Content-Disposition: form-data; name=\"" + field + "\"\r\n\r\n"
                            + prompt + "\r\n";
                    body.write(part.getBytes(StandardCharsets.UTF_8));
                }
            }
            String header = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
                    + "Content-Type: audio/wav\r\n\r\n";
            body.write(header.getBytes(StandardCharsets.UTF_8));
            body.write(wavBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(cfg.sttEndpoint))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();

            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                LOGGER.debug("[wathebots-stt] HTTP {}", resp.statusCode());
                return;
            }
            JsonObject root = GSON.fromJson(resp.body(), JsonObject.class);
            String text = root != null && root.has("text") ? root.get("text").getAsString().trim() : "";
            if (!text.isEmpty() && ClientPlayNetworking.canSend(PlayerSpeechPayload.ID)) {
                // isWhisper (P5b): Shift held during PTT, or a genuinely soft voice (RMS heuristic).
                boolean whisper = WHISPER_HINT.get() || meanRms(rawPcm) < 0.035f;
                ClientPlayNetworking.send(new PlayerSpeechPayload(text, whisper));
            }
        } catch (Exception e) {
            LOGGER.debug("[wathebots-stt] transcription failed: {}", e.getMessage());
        }
    }

    private static byte[] wrapWav(byte[] pcm16le, int sampleRate) {
        ByteBuffer hdr = ByteBuffer.allocate(44 + pcm16le.length).order(ByteOrder.LITTLE_ENDIAN);
        hdr.put("RIFF".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(36 + pcm16le.length);
        hdr.put("WAVE".getBytes(StandardCharsets.US_ASCII));
        hdr.put("fmt ".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(16);
        hdr.putShort((short) 1);
        hdr.putShort((short) 1);
        hdr.putInt(sampleRate);
        hdr.putInt(sampleRate * 2);
        hdr.putShort((short) 2);
        hdr.putShort((short) 16);
        hdr.put("data".getBytes(StandardCharsets.US_ASCII));
        hdr.putInt(pcm16le.length);
        hdr.put(pcm16le);
        return hdr.array();
    }
}
