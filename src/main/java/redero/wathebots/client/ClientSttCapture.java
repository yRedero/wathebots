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

    private ClientSttCapture() {}

    /** Start capturing microphone PCM until {@link #stopAndTranscribe()} is called. */
    public static void startRecording() {
        if (!ClientVoiceConfig.get().enableStt) return;
        if (!RECORDING.compareAndSet(false, true)) return;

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
            transcribeAndSend(ClientVoiceConfig.get(), wrapWav(audio, SAMPLE_RATE));
        });
    }

    public static void stopAndTranscribe() {
        RECORDING.set(false);
    }

    private static void transcribeAndSend(ClientVoiceConfig cfg, byte[] wavBytes) {
        try {
            String boundary = "----WatheBotsBoundary" + System.nanoTime();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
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
                ClientPlayNetworking.send(new PlayerSpeechPayload(text, false));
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
