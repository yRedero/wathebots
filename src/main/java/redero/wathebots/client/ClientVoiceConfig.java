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
    public String llmModel = "gemma3:4b";
    public String llmApiKey = "";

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
    /** Uses Simple Voice Chat mic stream when available, with standalone TargetDataLine fallback. */
    public boolean sttUseVoiceChat = true;
    /** Held with PTT to mark the capture as a whisper ({@code isWhisper=true}); "shift" or "none". */
    public String sttWhisperModifier = "shift";

    // --- UI ---
    public boolean showSubtitles = true;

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
