package redero.wathebots.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Client-only voice config saved at {@code config/wathebots-client.json}.
 * Never loaded by dedicated servers.
 */
public class ClientVoiceConfig {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-client");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static ClientVoiceConfig instance;

    // --- Distributed LLM Worker (enabled by default; auto-checked for reachability!) ---
    public boolean enableLlmWorker = true;
    public String llmEndpoint = "http://localhost:11434/v1/chat/completions";
    public String llmModel = "qwen3:8b";
    public String llmApiKey = "";
    /** Ollama keep_alive sent in every worker request to avoid mid-round cold unloads. */
    public String llmKeepAlive = "15m";

    // --- Local 3D TTS (optional, per-client) ---
    public boolean enableTts = true;
    /** "http" (Kokoro/Piper OpenAI-compatible /v1/audio/speech) or "cli" (espeak-ng/piper subprocess). */
    public String ttsBackend = "http";
    public String ttsEndpoint = "http://localhost:8880/v1/audio/speech";
    public String ttsCliCommand = "espeak-ng";
    public List<String> ttsVoices = List.of(
            "af_heart", "af_bella", "af_nicole", "af_sarah", "af_sky",
            "am_adam", "am_fenrir", "am_michael", "am_puck", "am_eric",
            "bf_emma", "bf_isabella", "bf_alice",
            "bm_george", "bm_fable", "bm_lewis"
    );
    public float ttsVolume = 0.9f;
    /** E.5 audio budget: max bot voices playing simultaneously within 16 blocks of the listener. */
    public int ttsMaxConcurrentVoices = 2;

    // --- Local STT (enabled by default; gracefully ignored if port 8178 is offline) ---
    public boolean enableStt = true;
    public String sttEndpoint = "http://localhost:8178/inference";
    /** Capture mic audio directly from Simple Voice Chat ClientSoundEvent (recommended in Harpy Express); fallback PTT key is B. */
    public boolean sttUseVoiceChat = true;
    /** Held with PTT to mark the capture as a whisper ({@code isWhisper=true}); "shift" or "none". */
    public String sttWhisperModifier = "shift";
    /** Show live PTT mic meter, explicit error states, and recognized transcript feedback. */
    public boolean showSttFeedback = true;
    /** Echo recognized STT transcript to local chat as {@code [STT] <text>} (when showSttFeedback is true). */
    public boolean sttChatEcho = true;
    /** Auto-mark quiet mics (< 0.035 RMS) as whisper; OFF by default (Shift+PTT only). */
    public boolean sttAutoWhisperByRms = false;
    /** Optional case-insensitive substring match against AudioSystem mixer names; "" = system default. */
    public String sttMicDevice = "";

    // --- UI ---
    /** Show bot utterances in the chat HUD. */
    public boolean showSubtitles = true;
    /** Phrase-by-phrase speech HUD rendered just above the hotbar (TimeRenderer band). */
    public boolean showPhraseHud = true;
    /** Include nearby bot utterances in the phrase HUD (default false = player's own STT transcript only). */
    public boolean phraseHudShowBots = false;
    /** Max stacked lines in the phrase HUD (default 3; set to 1 for single-line replacement). */
    public int phraseHudMaxLines = 3;

    public static ClientVoiceConfig get() {
        if (instance == null) load();
        return instance;
    }

    public static void load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("wathebots-client.json");
        ClientVoiceConfig cfg;
        if (Files.exists(path)) {
            try {
                cfg = GSON.fromJson(Files.readString(path), ClientVoiceConfig.class);
                if (cfg == null) cfg = new ClientVoiceConfig();
            } catch (Exception e) {
                LOGGER.warn("[wathebots-client] failed reading {}, using defaults", path, e);
                cfg = new ClientVoiceConfig();
            }
        } else {
            cfg = new ClientVoiceConfig();
        }
        if (cfg.phraseHudMaxLines < 1) cfg.phraseHudMaxLines = 1;
        if (cfg.llmKeepAlive == null) cfg.llmKeepAlive = "15m";
        if (cfg.sttMicDevice == null) cfg.sttMicDevice = "";
        instance = cfg;
        save();
    }

    public static void save() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("wathebots-client.json");
        try {
            Files.writeString(path, GSON.toJson(instance));
        } catch (IOException e) {
            LOGGER.warn("[wathebots-client] failed writing {}", path, e);
        }
    }
}
