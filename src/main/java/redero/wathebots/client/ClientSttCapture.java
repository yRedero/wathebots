package redero.wathebots.client;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.net.SpeechPayloads.PlayerSpeechPayload;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.Line;
import javax.sound.sampled.Mixer;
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
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Push-to-Talk microphone capture → local Whisper STT HTTP server ({@code whisper.cpp}
 * {@code whisper-server} on {@code :8178/inference} or OpenAI-compatible {@code /v1/audio/transcriptions})
 * → sends {@link PlayerSpeechPayload} to the server so nearby bots hear and reply!
 *
 * <p>P5B2 upgrades:
 * <ul>
 *   <li>Live actionbar mic level meter ({@code ● Listening [▮▮▮▯▯]}) while PTT is held.</li>
 *   <li>Explicit error states (no mic, clip too short, Whisper offline, nothing heard).</li>
 *   <li>Optional {@code sttMicDevice} substring selection across system mixers.</li>
 *   <li>Fixes quiet-mic auto-whisper bug: RMS heuristic gated behind {@code sttAutoWhisperByRms} (default false).</li>
 *   <li>Local {@code [STT]} chat echo + feeds {@link PhraseHudRenderer} above the hotbar.</li>
 * </ul>
 */
public final class ClientSttCapture {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-stt");
    private static final Gson GSON = new Gson();
    private static final int SAMPLE_RATE = 16000;
    private static final int MAX_SECONDS = 8;
    private static final int MAX_BYTES = SAMPLE_RATE * 2 * MAX_SECONDS;
    private static final int MIN_BYTES = SAMPLE_RATE * 2 / 3; // ~0.33s minimum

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
    /** Rolling chunk RMS updated while recording for the live actionbar meter. */
    private static volatile float liveRms = 0f;
    /** Tracks whether the actionbar currently holds our Listening indicator so we clear it cleanly. */
    private static volatile boolean showingListeningBar = false;

    /** Fixed WATHE vocabulary appended to every prompt (names come from the roster push). */
    private static final String WATHE_TERMS =
            "crowbar, vigilante, knife, poison, scorpion, body bag, dining car, bar car, "
                    + "cabins, gangway, roof, lounge, killer, innocent, revolver";

    /** Common Whisper silence hallucinations filtered out before sending to bots. */
    private static final Set<String> HALLUCINATIONS = Set.of(
            "you", "you.", "thank you", "thank you.", "thanks for watching", "thanks for watching.",
            "thanks for watching!", "thank you for watching", "thank you for watching.",
            "bye", "bye.", "goodbye", "goodbye.", "okay", "ok", "hmm", "uh", "um",
            "music", "applause", "laughter", "silence", "bell"
    );

    private ClientSttCapture() {}

    /** Called from the SpeechRosterPayload receiver on join / round start. */
    public static void setRoster(String namesCsv) {
        rosterNames = namesCsv == null ? "" : namesCsv;
    }

    /** Called every client tick while PTT is held; latches the whisper modifier. */
    public static void noteWhisperModifier(boolean shiftDown) {
        if (shiftDown) WHISPER_HINT.set(true);
    }

    /** Per-client-tick HUD update: animates the live mic meter while PTT is held. */
    public static void tickHud(MinecraftClient client) {
        if (client == null || client.player == null) return;
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (RECORDING.get() && cfg.showSttFeedback) {
            float rms = liveRms;
            // Scale so normal speaking RMS (~0.02–0.12) fills 3–4 of 5 bars cleanly.
            int filled = Math.min(5, Math.max(0, (int) Math.round((rms / 0.10f) * 5.0f)));
            if (rms > 0.004f && filled == 0) filled = 1;
            StringBuilder bars = new StringBuilder(5);
            for (int i = 0; i < 5; i++) {
                bars.append(i < filled ? '\u25AE' : '\u25AF');
            }
            boolean whisper = WHISPER_HINT.get();
            MutableText hud = Text.literal("\u25CF ").formatted(Formatting.RED)
                    .append(Text.literal(whisper ? "Whispering [" : "Listening [").formatted(Formatting.WHITE))
                    .append(Text.literal(bars.toString()).formatted(filled >= 4 ? Formatting.YELLOW : Formatting.GREEN))
                    .append(Text.literal("]").formatted(Formatting.WHITE));
            client.player.sendMessage(hud, true);
            showingListeningBar = true;
        } else if (showingListeningBar) {
            showingListeningBar = false;
            client.player.sendMessage(Text.empty(), true);
        }
    }

    /** Start capturing microphone PCM until {@link #stopAndTranscribe()} is called. */
    public static void startRecording() {
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.enableStt) return;
        if (!RECORDING.compareAndSet(false, true)) return;
        WHISPER_HINT.set(false);
        liveRms = 0f;

        EXEC.submit(() -> {
            AudioFormat fmt = new AudioFormat(SAMPLE_RATE, 16, 1, true, false);
            TargetDataLine opened = openMicLine(fmt, cfg.sttMicDevice);
            if (opened == null) {
                RECORDING.set(false);
                liveRms = 0f;
                showStatusActionbar(Text.literal("\uD83C\uDFA4 No microphone found").formatted(Formatting.RED));
                return;
            }
            ByteArrayOutputStream pcm = new ByteArrayOutputStream();
            try (TargetDataLine line = opened) {
                line.open(fmt);
                line.start();
                byte[] buf = new byte[2048];
                while (RECORDING.get() && pcm.size() < MAX_BYTES) {
                    int n = line.read(buf, 0, buf.length);
                    if (n > 0) {
                        pcm.write(buf, 0, n);
                        liveRms = meanRms(buf, n);
                    }
                }
                line.stop();
            } catch (Exception e) {
                LOGGER.warn("[wathebots-stt] mic capture failed: {}", e.getMessage());
                RECORDING.set(false);
                liveRms = 0f;
                showStatusActionbar(Text.literal("\uD83C\uDFA4 No microphone found").formatted(Formatting.RED));
                return;
            } finally {
                RECORDING.set(false);
                liveRms = 0f;
            }

            byte[] audio = pcm.toByteArray();
            if (audio.length < MIN_BYTES) {
                showStatusActionbar(Text.literal("Clip too short").formatted(Formatting.YELLOW));
                return;
            }
            showStatusActionbar(Text.literal("\u2026 Transcribing\u2026").formatted(Formatting.YELLOW));
            transcribeAndSend(ClientVoiceConfig.get(), wrapWav(audio, SAMPLE_RATE), audio);
        });
    }

    public static void stopAndTranscribe() {
        RECORDING.set(false);
    }

    /**
     * Open a {@link TargetDataLine} matching {@code cfg.sttMicDevice} (case-insensitive substring
     * on mixer name/description), falling back to the default system line with a warning if absent.
     */
    private static TargetDataLine openMicLine(AudioFormat fmt, String preferredDevice) {
        DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
        String needle = preferredDevice == null ? "" : preferredDevice.trim().toLowerCase(Locale.ROOT);
        if (!needle.isEmpty()) {
            for (Mixer.Info mixerInfo : AudioSystem.getMixerInfo()) {
                String label = (mixerInfo.getName() + " " + mixerInfo.getDescription()).toLowerCase(Locale.ROOT);
                if (!label.contains(needle)) continue;
                try {
                    Mixer mixer = AudioSystem.getMixer(mixerInfo);
                    if (mixer.isLineSupported(info)) {
                        Line line = mixer.getLine(info);
                        if (line instanceof TargetDataLine tdl) {
                            LOGGER.info("[wathebots-stt] opened mic mixer '{}'", mixerInfo.getName());
                            return tdl;
                        }
                    }
                } catch (Exception e) {
                    LOGGER.debug("[wathebots-stt] skipped mixer '{}': {}", mixerInfo.getName(), e.getMessage());
                }
            }
            LOGGER.warn("[wathebots-stt] sttMicDevice '{}' matched no compatible mixer; falling back to default", preferredDevice);
        }
        try {
            if (!AudioSystem.isLineSupported(info)) {
                LOGGER.warn("[wathebots-stt] no compatible default microphone line found");
                return null;
            }
            TargetDataLine tdl = (TargetDataLine) AudioSystem.getLine(info);
            LOGGER.info("[wathebots-stt] opened default system microphone line");
            return tdl;
        } catch (Exception e) {
            LOGGER.warn("[wathebots-stt] failed opening default microphone line: {}", e.getMessage());
            return null;
        }
    }

    /** Mean squared amplitude of 16-bit LE PCM, normalized to [0, 1]. */
    private static float meanRms(byte[] pcm16le) {
        return meanRms(pcm16le, pcm16le.length);
    }

    private static float meanRms(byte[] pcm16le, int len) {
        int clamped = Math.min(len, pcm16le.length);
        if (clamped < 2) return 0f;
        ByteBuffer bb = ByteBuffer.wrap(pcm16le, 0, clamped).order(ByteOrder.LITTLE_ENDIAN);
        double sum = 0;
        int n = 0;
        while (bb.remaining() >= 2) {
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

    private static boolean isHallucination(String text) {
        if (text == null) return true;
        String trimmed = text.trim();
        if (trimmed.isEmpty()) return true;
        if ((trimmed.startsWith("[") && trimmed.endsWith("]"))
                || (trimmed.startsWith("(") && trimmed.endsWith(")"))) {
            return true;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (HALLUCINATIONS.contains(lower)) return true;
        return lower.startsWith("subtitles by")
                || lower.startsWith("transcribed by")
                || lower.contains("amara.org")
                || lower.contains("subscribe to");
    }

    private static String endpointPortLabel(String endpoint) {
        try {
            URI uri = URI.create(endpoint);
            if (uri.getPort() > 0) return ":" + uri.getPort();
        } catch (Exception ignored) {}
        return ":8178";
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
                LOGGER.warn("[wathebots-stt] HTTP {} from {}", resp.statusCode(), cfg.sttEndpoint);
                showStatusActionbar(Text.literal("Whisper offline (" + endpointPortLabel(cfg.sttEndpoint) + "?)")
                        .formatted(Formatting.RED));
                return;
            }
            JsonObject root = GSON.fromJson(resp.body(), JsonObject.class);
            String text = root != null && root.has("text") ? root.get("text").getAsString().trim() : "";
            if (isHallucination(text)) {
                showStatusActionbar(Text.literal("Nothing heard").formatted(Formatting.GRAY));
                return;
            }
            // isWhisper (P5B2): Shift held during PTT, or RMS heuristic ONLY when explicitly opted in.
            boolean whisper = WHISPER_HINT.get()
                    || (cfg.sttAutoWhisperByRms && meanRms(rawPcm) < 0.035f);

            showRecognizedFeedback(cfg, text, whisper);

            if (ClientPlayNetworking.canSend(PlayerSpeechPayload.ID)) {
                ClientPlayNetworking.send(new PlayerSpeechPayload(text, whisper));
            }
        } catch (Exception e) {
            LOGGER.warn("[wathebots-stt] transcription failed: {}", e.getMessage());
            showStatusActionbar(Text.literal("Whisper offline (" + endpointPortLabel(cfg.sttEndpoint) + "?)")
                    .formatted(Formatting.RED));
        }
    }

    private static void showStatusActionbar(Text message) {
        if (!ClientVoiceConfig.get().showSttFeedback) return;
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) return;
        client.execute(() -> {
            if (client.player != null) {
                showingListeningBar = false;
                client.player.sendMessage(message, true);
            }
        });
    }

    private static void showRecognizedFeedback(ClientVoiceConfig cfg, String text, boolean whisper) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) return;
        client.execute(() -> {
            showingListeningBar = false;
            if (cfg.showPhraseHud) {
                PhraseHudRenderer.pushPlayerTranscript(text, whisper);
            }
            if (cfg.showSttFeedback) {
                if (client.player != null) {
                    // Clear the "... Transcribing..." actionbar once the transcript lands
                    if (cfg.showPhraseHud) {
                        client.player.sendMessage(Text.empty(), true);
                    } else {
                        String prefix = whisper ? "Whispered: \"" : "Heard: \"";
                        client.player.sendMessage(
                                Text.literal(prefix + text + "\"").formatted(Formatting.AQUA), true);
                    }
                }
                if (cfg.sttChatEcho && client.inGameHud != null) {
                    MutableText chat = Text.literal(whisper ? "[STT/whisper] " : "[STT] ")
                            .formatted(Formatting.DARK_GRAY)
                            .append(Text.literal(text).formatted(Formatting.WHITE));
                    client.inGameHud.getChatHud().addMessage(chat);
                }
            }
        });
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
