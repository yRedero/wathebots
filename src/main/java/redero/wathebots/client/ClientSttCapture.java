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
 * Client-side Speech-to-Text capture supporting TWO paths:
 * <ol>
 *   <li><b>Primary (Simple Voice Chat):</b> receives 48 kHz mono PCM directly from
 *       {@link WatheBotsVoicechatPlugin} ({@code ClientSoundEvent}), downsamples 3:1 to 16 kHz,
 *       segments utterances on a 650 ms silence gap (or 8 s max), respects SVC's own PTT/VAD/mute/whisper,
 *       and avoids mic contention &amp; {@code V}-key collision completely.</li>
 *   <li><b>Fallback (standalone PTT):</b> when SVC is absent or {@code sttUseVoiceChat = false},
 *       captures 16 kHz mono PCM from {@link TargetDataLine} while the fallback PTT key ({@code B})
 *       is held.</li>
 * </ol>
 *
 * <p>All live feedback (mic meter, transcribing state, Whisper errors, recognized transcript) renders
 * directly inside {@link PhraseHudRenderer} so it stays visible during live WATHE rounds where vanilla
 * hotbar/actionbar and player chat are hidden.
 */
public final class ClientSttCapture {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-stt");
    private static final Gson GSON = new Gson();
    private static final int SAMPLE_RATE = 16000;
    private static final int MAX_SECONDS = 8;
    private static final int MAX_BYTES = SAMPLE_RATE * 2 * MAX_SECONDS;
    private static final int MIN_BYTES = SAMPLE_RATE * 2 / 3; // ~0.33s minimum
    private static final long SVC_SILENCE_FLUSH_MS = 650L;

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .build();
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "wathebots-stt-worker");
        t.setDaemon(true);
        return t;
    });

    // Standalone TargetDataLine PTT state
    private static final AtomicBoolean RECORDING = new AtomicBoolean(false);
    private static final AtomicBoolean WHISPER_HINT = new AtomicBoolean(false);

    // Simple Voice Chat ClientSoundEvent capture state (48 kHz -> 16 kHz)
    private static final AtomicBoolean SVC_CONNECTED = new AtomicBoolean(false);
    private static final AtomicBoolean SVC_ACTIVE = new AtomicBoolean(false);
    private static final AtomicBoolean SVC_WHISPER = new AtomicBoolean(false);
    private static final Object SVC_LOCK = new Object();
    private static final ByteArrayOutputStream SVC_PCM = new ByteArrayOutputStream(SAMPLE_RATE * 2 * 4);
    private static volatile long svcLastFrameMs = 0L;

    /** P5b F.4: roster CSV pushed by the server (SpeechRosterPayload) for prompt biasing. */
    private static volatile String rosterNames = "";
    /** Rolling chunk RMS updated while recording (either SVC or standalone) for the live HUD meter. */
    private static volatile float liveRms = 0f;
    /** Tracks whether the HUD status slot currently holds our Listening bar so we clear only that. */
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

    /** Called by {@link WatheBotsVoicechatPlugin} on SVC connect/disconnect. */
    public static void setVoicechatConnected(boolean connected) {
        SVC_CONNECTED.set(connected);
        if (!connected) {
            clearSvcBuffer();
        }
        LOGGER.info("[wathebots-stt] Simple Voice Chat {}", connected ? "connected (mic capture active)" : "disconnected");
    }

    public static boolean isVoicechatConnected() {
        return SVC_CONNECTED.get();
    }

    /** Reset transient buffers on server disconnect. */
    public static void reset() {
        RECORDING.set(false);
        WHISPER_HINT.set(false);
        clearSvcBuffer();
        liveRms = 0f;
        showingListeningBar = false;
    }

    private static void clearSvcBuffer() {
        synchronized (SVC_LOCK) {
            SVC_PCM.reset();
            SVC_ACTIVE.set(false);
            SVC_WHISPER.set(false);
            svcLastFrameMs = 0L;
        }
    }

    /**
     * Called on Simple Voice Chat's audio thread whenever the local player transmits a mic frame
     * (48 kHz mono 16-bit PCM). Must remain fast &amp; non-blocking.
     */
    public static void onVoicechatSoundFrame(short[] pcm48k, boolean isWhispering) {
        if (pcm48k == null || pcm48k.length < 3) return;
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.enableStt || !cfg.sttUseVoiceChat) return;
        if (RECORDING.get()) return; // standalone fallback PTT currently owns capture

        // Downsample 48 kHz -> 16 kHz (3:1 integer decimation with 3-tap box average) + compute RMS
        int outSamples = pcm48k.length / 3;
        byte[] down = new byte[outSamples * 2];
        double sumSq = 0.0;
        for (int i = 0; i < outSamples; i++) {
            int base = i * 3;
            int avg = (pcm48k[base] + pcm48k[base + 1] + pcm48k[base + 2]) / 3;
            short s = (short) Math.max(Short.MIN_VALUE, Math.min(Short.MAX_VALUE, avg));
            down[i * 2] = (byte) (s & 0xFF);
            down[i * 2 + 1] = (byte) ((s >>> 8) & 0xFF);
            double norm = s / 32768.0;
            sumSq += norm * norm;
        }
        liveRms = outSamples > 0 ? (float) Math.sqrt(sumSq / outSamples) : 0f;

        byte[] flushNow = null;
        boolean flushWhisper = false;
        synchronized (SVC_LOCK) {
            SVC_PCM.write(down, 0, down.length);
            svcLastFrameMs = System.currentTimeMillis();
            SVC_ACTIVE.set(true);
            if (isWhispering) SVC_WHISPER.set(true);
            if (SVC_PCM.size() >= MAX_BYTES) {
                flushNow = SVC_PCM.toByteArray();
                flushWhisper = SVC_WHISPER.getAndSet(false);
                SVC_PCM.reset();
                SVC_ACTIVE.set(false);
            }
        }
        if (flushNow != null) {
            submitAudioForTranscription(flushNow, flushWhisper, true);
        }
    }

    /** Called every client tick while standalone fallback PTT is held; latches the whisper modifier. */
    public static void noteWhisperModifier(boolean shiftDown) {
        if (shiftDown) WHISPER_HINT.set(true);
    }

    /** Per-client-tick HUD update: flushes ended SVC utterances and animates the live mic meter. */
    public static void tickHud(MinecraftClient client) {
        if (client == null || client.player == null) return;
        ClientVoiceConfig cfg = ClientVoiceConfig.get();

        // Check if a Simple Voice Chat utterance just ended (650 ms without frames)
        if (SVC_ACTIVE.get()) {
            long idleMs = System.currentTimeMillis() - svcLastFrameMs;
            if (idleMs >= SVC_SILENCE_FLUSH_MS) {
                byte[] audio;
                boolean whisper;
                synchronized (SVC_LOCK) {
                    audio = SVC_PCM.toByteArray();
                    whisper = SVC_WHISPER.getAndSet(false);
                    SVC_PCM.reset();
                    SVC_ACTIVE.set(false);
                }
                liveRms = 0f;
                if (audio.length >= MIN_BYTES) {
                    submitAudioForTranscription(audio, whisper, true);
                } else if (showingListeningBar) {
                    showingListeningBar = false;
                    PhraseHudRenderer.clearSttStatus();
                }
            }
        }

        boolean svcLive = SVC_ACTIVE.get();
        boolean pttLive = RECORDING.get();
        if ((pttLive || svcLive) && cfg.showSttFeedback) {
            float rms = liveRms;
            // Scale so normal speaking RMS (~0.02–0.12) fills 3–4 of 5 bars cleanly.
            int filled = Math.min(5, Math.max(0, (int) Math.round((rms / 0.10f) * 5.0f)));
            if (rms > 0.004f && filled == 0) filled = 1;
            StringBuilder bars = new StringBuilder(5);
            for (int i = 0; i < 5; i++) {
                bars.append(i < filled ? '\u25AE' : '\u25AF');
            }
            boolean whisper = svcLive ? SVC_WHISPER.get() : WHISPER_HINT.get();
            MutableText hud = Text.literal("\u25CF ").formatted(Formatting.RED)
                    .append(Text.literal(whisper ? "Whispering [" : "Listening [").formatted(Formatting.WHITE))
                    .append(Text.literal(bars.toString()).formatted(filled >= 4 ? Formatting.YELLOW : Formatting.GREEN))
                    .append(Text.literal("]").formatted(Formatting.WHITE));
            if (svcLive) {
                hud.append(Text.literal(" (SVC)").formatted(Formatting.GRAY));
            }
            PhraseHudRenderer.setSttStatus(hud, 400L);
            if (!cfg.showPhraseHud) {
                client.player.sendMessage(hud, true);
            }
            showingListeningBar = true;
        } else if (showingListeningBar) {
            showingListeningBar = false;
            PhraseHudRenderer.clearSttStatus();
            if (!cfg.showPhraseHud) {
                client.player.sendMessage(Text.empty(), true);
            }
        }
    }

    /** Start capturing standalone fallback PTT microphone PCM until {@link #stopAndTranscribe()} is called. */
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
                showStatusHud(Text.literal("\uD83C\uDFA4 No microphone found").formatted(Formatting.RED));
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
                showStatusHud(Text.literal("\uD83C\uDFA4 No microphone found").formatted(Formatting.RED));
                return;
            } finally {
                RECORDING.set(false);
                liveRms = 0f;
            }

            byte[] audio = pcm.toByteArray();
            if (audio.length < MIN_BYTES) {
                showStatusHud(Text.literal("Clip too short").formatted(Formatting.YELLOW));
                return;
            }
            showStatusHud(Text.literal("\u2026 Transcribing\u2026").formatted(Formatting.YELLOW));
            transcribeAndSend(ClientVoiceConfig.get(), wrapWav(audio, SAMPLE_RATE), audio, WHISPER_HINT.get(), false);
        });
    }

    public static void stopAndTranscribe() {
        RECORDING.set(false);
    }

    private static void submitAudioForTranscription(byte[] audio, boolean explicitWhisper, boolean fromSvc) {
        if (audio == null || audio.length < MIN_BYTES) return;
        showStatusHud(Text.literal("\u2026 Transcribing\u2026").formatted(Formatting.YELLOW));
        EXEC.submit(() -> transcribeAndSend(ClientVoiceConfig.get(), wrapWav(audio, SAMPLE_RATE), audio, explicitWhisper, fromSvc));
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

    private static String extractTranscript(String rawBody) {
        if (rawBody == null) return "";
        String trimmed = rawBody.trim();
        if (trimmed.isEmpty()) return "";
        if (trimmed.startsWith("{")) {
            try {
                JsonObject root = GSON.fromJson(trimmed, JsonObject.class);
                if (root != null && root.has("text") && !root.get("text").isJsonNull()) {
                    return root.get("text").getAsString().trim();
                }
            } catch (Exception ignored) {
                // Fall through to plain-text handling
            }
        }
        return trimmed;
    }

    private static void transcribeAndSend(ClientVoiceConfig cfg, byte[] wavBytes, byte[] rawPcm,
                                          boolean explicitWhisper, boolean fromSvc) {
        try {
            String boundary = "----WatheBotsBoundary" + System.nanoTime();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            // Request JSON response explicitly (whisper.cpp /inference & OpenAI-compat both honor response_format=json)
            writeFormField(body, boundary, "response_format", "json");
            String prompt = buildPrompt();
            if (!prompt.isEmpty()) {
                writeFormField(body, boundary, "initial_prompt", prompt);
                writeFormField(body, boundary, "prompt", prompt);
            }
            String header = "--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n"
                    + "Content-Type: audio/wav\r\n\r\n";
            body.write(header.getBytes(StandardCharsets.UTF_8));
            body.write(wavBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(cfg.sttEndpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();

            HttpResponse<String> resp = HTTP.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                LOGGER.warn("[wathebots-stt] HTTP {} from {}", resp.statusCode(), cfg.sttEndpoint);
                showStatusHud(Text.literal("Whisper offline (" + endpointPortLabel(cfg.sttEndpoint) + "?)")
                        .formatted(Formatting.RED));
                return;
            }
            String text = extractTranscript(resp.body());
            if (isHallucination(text)) {
                if (!fromSvc) {
                    showStatusHud(Text.literal("Nothing heard").formatted(Formatting.GRAY));
                } else {
                    clearStatusHud();
                }
                return;
            }
            boolean whisper = explicitWhisper
                    || (cfg.sttAutoWhisperByRms && meanRms(rawPcm) < 0.035f);

            LOGGER.info("[wathebots-stt] transcribed ({}, whisper={}): \"{}\"",
                    fromSvc ? "svc" : "ptt", whisper, text);
            showRecognizedFeedback(cfg, text, whisper);

            MinecraftClient client = MinecraftClient.getInstance();
            if (client != null) {
                client.execute(() -> {
                    if (ClientPlayNetworking.canSend(PlayerSpeechPayload.ID)) {
                        ClientPlayNetworking.send(new PlayerSpeechPayload(text, whisper));
                    }
                });
            }
        } catch (Exception e) {
            LOGGER.warn("[wathebots-stt] transcription failed ({}): {}", cfg.sttEndpoint, e.getMessage());
            showStatusHud(Text.literal("Whisper offline (" + endpointPortLabel(cfg.sttEndpoint) + "?)")
                    .formatted(Formatting.RED));
        }
    }

    private static void writeFormField(ByteArrayOutputStream body, String boundary, String name, String value)
            throws java.io.IOException {
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + value + "\r\n";
        body.write(part.getBytes(StandardCharsets.UTF_8));
    }

    private static void showStatusHud(Text message) {
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.showSttFeedback) return;
        showingListeningBar = false;
        PhraseHudRenderer.setSttStatus(message, 3500L);
        if (!cfg.showPhraseHud) {
            MinecraftClient client = MinecraftClient.getInstance();
            if (client != null) {
                client.execute(() -> {
                    if (client.player != null) client.player.sendMessage(message, true);
                });
            }
        }
    }

    private static void clearStatusHud() {
        showingListeningBar = false;
        PhraseHudRenderer.clearSttStatus();
    }

    private static void showRecognizedFeedback(ClientVoiceConfig cfg, String text, boolean whisper) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null) return;
        client.execute(() -> {
            showingListeningBar = false;
            PhraseHudRenderer.clearSttStatus();
            if (cfg.showPhraseHud) {
                PhraseHudRenderer.pushPlayerTranscript(text, whisper);
            }
            if (cfg.showSttFeedback) {
                if (client.player != null && !cfg.showPhraseHud) {
                    String prefix = whisper ? "Whispered: \"" : "Heard: \"";
                    client.player.sendMessage(
                            Text.literal(prefix + text + "\"").formatted(Formatting.AQUA), true);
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
