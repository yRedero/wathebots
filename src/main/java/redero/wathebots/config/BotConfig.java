package redero.wathebots.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import carpet.CarpetSettings;
import net.minecraft.server.MinecraftServer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * JSON config at config/wathebots.json. Defaults are written on first load.
 */
public class BotConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Gson COMPACT_GSON = new Gson();
    private static BotConfig instance;

    // --- spawning ---
    public List<String> botNames = List.of(
            "Arthur", "Clara", "Edith", "Franklin", "Georgie", "Harold", "Ivy", "Jack",
            "Katherine", "Lionel", "Mabel", "Nathaniel", "Ottoline", "Percival", "Quinn",
            "Rosalind", "Silas", "Theodore", "Ursula", "Vivian", "Walter", "Xiomara",
            "Yusuf", "Zelda", "Alfred", "Beatrice", "Cecil", "Dorothy", "Ernest",
            "Florence", "Gustav", "Hazel", "Ignatius", "June", "Kenneth", "Lottie",
            "Montgomery", "Nellie", "Otis", "Pearl", "Rufus", "Susanna", "Tommy",
            "Wilhelmina", "Agatha", "Boris", "Cornelius", "Delia"
    );
    /** Curated pool of real Mojang-verified Minecraft usernames (Carpet fetches their real skins). */
    public List<String> realAccountNames = List.of(
            "doctor4t", "Grian", "MumboJumbo", "Etho", "Docm77", "Xisuma", "BdoubleO100",
            "GoodTimesWithScar", "PearlescentMoon", "GeminiTay", "Smallishbeans", "SolidarityGaming",
            "ImpulseSV", "Tango", "Skizzleman", "Zedaph", "Keralis", "Welsknight", "cubfan135",
            "FalseSymmetry", "ZombieCleo", "Stressmonster101", "Rendog", "iJevin", "VintageBeef",
            "Hypnotizd", "xBCrafted", "JoeHills", "CaptainSparklez", "AntVenom", "Ilmango", "gnembon",
            "Technoblade", "Philza", "WilburSoot", "TommyInnit", "Tubbo", "Ranboo", "Fundy",
            "Nihachu", "Hannahxxrose", "Purpled", "Punz", "Sapnap", "GeorgeNotFound", "BadBoyHalo",
            "Skeppy", "DanTDM", "Stampylonghead", "LDShadowLady", "InTheLittleWood", "ScottSmajor",
            "Shubble", "MythicalSausage", "fWhip", "Pixlriffs", "JoeyGraceffa", "KatherineElizabeth",
            "fruitberries", "Illumina", "Couriway", "Feinberg", "Hbomb94", "Krtzyy", "PeteZahHutt",
            "Quig", "Seapeekay", "TapL", "Wisp", "Bitzel", "Slimecicle", "JSchlatt", "ConnorEatsPants",
            "Foolish_Gamers", "Sam", "Awesamdude", "Eret", "JackManifoldTV", "Puffy", "KarlJacobs"
    );
    public int defaultFillCount = 8;
    /** how far (blocks) bots scatter inside the ready area */
    public double spawnScatter = 3.0;
    /** set carpet rule allowListingFakePlayers on server start so bots show in the tab list */
    public boolean listFakePlayers = true;

    // --- behavior (P1+) ---
    /** door access for bots: "event" = AllowPlayerOpenLockedDoor returns true, "keys" = real key handling (P3) */
    public String doorMode = "event";
    /** ticks between bot brain updates (staggered per bot) */
    public int brainTickInterval = 5;
    /** broadcast witness reports / false accusations in chat (off by default: chat is disabled in WATHE rounds) */
    public boolean enableChatReports = false;
    /** debug: show structured clues & shared talking points to op players */
    public boolean debugClues = false;
    /** automatically move bots back into readyArea after a round ends */
    public boolean autoReboardLobby = true;
    /** auto-start the WATHE round once every online player (including bots) is aboard the train */
    public boolean autoStartWhenAllReady = false;
    /** countdown seconds after everyone boards before auto-starting (1..30) */
    public int autoStartCountdownSeconds = 5;

    // --- P4b distributed speech ---
    /** Language passed to client LLM workers (e.g. "en", "de"). */
    public String speechLanguage = "en";
    /** Ticks before an unanswered client LLM job expires (80 = 4s). */
    public int speechLlmTimeoutTicks = 80;
    /** Maximum concurrent in-flight LLM jobs across all connected clients. */
    public int speechMaxConcurrentJobs = 4;
    /** When true, bots only speak when a client LLM worker generates the line (no template fallback). */
    public boolean speechRequireLlm = true;

    // --- P5a chatter scheduler (spec §7.3) ---
    /** Max bot utterances per budget window, all bots combined (P0 interrupts bypass it). */
    public int speechMaxUtterancesPerWindow = 3;
    /** Length of the utterance budget window in ticks (200 = 10 s). */
    public int speechWindowTicks = 200;
    /** Round-start settling phase in ticks (1800 = 90 s): ambient budget halved, first-words stagger active. */
    public int speechRoundStartSilenceTicks = 1800;
    /** B.4: promote ~25% of Lane-S ambient events to the LLM lane when a worker is online. */
    public boolean speechLlmForAmbient = false;

    // --- P5 speech & conversation (implementation guide §3.3) ---
    /** Normal earshot radius in blocks; whisper earshot is this / 2.75. */
    public double speechHearRange = 22.0;
    /** Max Levenshtein distance for fuzzy name resolution (P5b). */
    public int speechNameFuzziness = 1;
    /** Extra name → alias/mishearing overrides merged on top of the curated table (P5b). */
    public Map<String, List<String>> speechNameAliases = new HashMap<>();
    /** Typed chat parity: route ServerMessageEvents.CHAT_MESSAGE through SpeechNlu (P5a). */
    public boolean speechEnableChatInput = true;
    /** Unbacked role-vocabulary leak guard on LLM output (P5c). */
    public boolean speechLeakGuard = true;
    /** Hardcore leak guard: also block observation words absent from the digest (P5c). */
    public boolean speechLeakGuardHardcore = false;
    /** Dialogue sessions close after this much idle time (1200 = 60 s, P5c). */
    public int speechSessionIdleTicks = 1200;
    /** Max turns per dialogue session before the bot wraps up (P5c). */
    public int speechMaxTurns = 8;

    public static BotConfig get() {
        if (instance == null) load();
        return instance;
    }

    public static void load() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("wathebots.json");
        BotConfig config;
        if (Files.exists(path)) {
            try {
                config = GSON.fromJson(Files.readString(path), BotConfig.class);
                if (config == null) config = new BotConfig();
            } catch (Exception e) {
                LOGGER.warn("[wathebots] could not read {}, using defaults", path, e);
                config = new BotConfig();
            }
        } else {
            config = new BotConfig();
        }
        sanitize(config);
        instance = config;
        save();
    }

    public static void save() {
        if (instance == null) instance = new BotConfig();
        sanitize(instance);
        Path path = FabricLoader.getInstance().getConfigDir().resolve("wathebots.json");
        try {
            Files.writeString(path, GSON.toJson(instance));
            LOGGER.debug("[wathebots] wrote config to {}", path);
        } catch (IOException e) {
            LOGGER.warn("[wathebots] could not write config to {}", path, e);
        }
    }

    /** Serializes the active config to JSON for client/server config sync. */
    public static String toJson() {
        return toJson(get());
    }

    /** Serializes a specific BotConfig snapshot to compact JSON. */
    public static String toJson(BotConfig cfg) {
        return COMPACT_GSON.toJson(cfg != null ? cfg : new BotConfig());
    }

    /** Deserializes a BotConfig snapshot from JSON, returning null on invalid input. */
    public static BotConfig fromJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            BotConfig parsed = GSON.fromJson(json, BotConfig.class);
            if (parsed == null) return null;
            sanitize(parsed);
            return parsed;
        } catch (Exception e) {
            LOGGER.warn("[wathebots] failed parsing BotConfig JSON", e);
            return null;
        }
    }

    /** Returns an independent deep copy suitable for editing in the Cloth Config screen. */
    public BotConfig copy() {
        BotConfig copy = fromJson(toJson(this));
        return copy != null ? copy : new BotConfig();
    }

    /** Applies sanitized fields from {@code incoming} into the live singleton instance. */
    public static void applyFrom(BotConfig incoming) {
        if (incoming == null) return;
        sanitize(incoming);
        BotConfig target = get();
        target.botNames = new ArrayList<>(incoming.botNames);
        target.realAccountNames = new ArrayList<>(incoming.realAccountNames);
        target.defaultFillCount = incoming.defaultFillCount;
        target.spawnScatter = incoming.spawnScatter;
        target.listFakePlayers = incoming.listFakePlayers;
        target.doorMode = incoming.doorMode;
        target.brainTickInterval = incoming.brainTickInterval;
        target.enableChatReports = incoming.enableChatReports;
        target.debugClues = incoming.debugClues;
        target.autoReboardLobby = incoming.autoReboardLobby;
        target.autoStartWhenAllReady = incoming.autoStartWhenAllReady;
        target.autoStartCountdownSeconds = incoming.autoStartCountdownSeconds;
        target.speechLanguage = incoming.speechLanguage;
        target.speechLlmTimeoutTicks = incoming.speechLlmTimeoutTicks;
        target.speechMaxConcurrentJobs = incoming.speechMaxConcurrentJobs;
        target.speechRequireLlm = incoming.speechRequireLlm;
        target.speechMaxUtterancesPerWindow = incoming.speechMaxUtterancesPerWindow;
        target.speechWindowTicks = incoming.speechWindowTicks;
        target.speechRoundStartSilenceTicks = incoming.speechRoundStartSilenceTicks;
        target.speechLlmForAmbient = incoming.speechLlmForAmbient;
        target.speechHearRange = incoming.speechHearRange;
        target.speechNameFuzziness = incoming.speechNameFuzziness;
        target.speechNameAliases = incoming.speechNameAliases != null
                ? new HashMap<>(incoming.speechNameAliases)
                : new HashMap<>();
        target.speechEnableChatInput = incoming.speechEnableChatInput;
        target.speechLeakGuard = incoming.speechLeakGuard;
        target.speechLeakGuardHardcore = incoming.speechLeakGuardHardcore;
        target.speechSessionIdleTicks = incoming.speechSessionIdleTicks;
        target.speechMaxTurns = incoming.speechMaxTurns;
    }

    /** Applies live runtime side effects (Carpet listing rule + Whisper roster/language broadcast). */
    public static void applyRuntimeEffects(MinecraftServer server) {
        BotConfig cfg = get();
        CarpetSettings.allowListingFakePlayers = cfg.listFakePlayers;
        if (server != null) {
            redero.wathebots.net.SpeechPayloads.broadcastRoster(server);
            redero.wathebots.net.SpeechPayloads.broadcastServerConfig(server);
        }
    }

    /** Clamps numeric bounds and fills null/empty collections so invalid edits cannot break runtime loops. */
    public static void sanitize(BotConfig cfg) {
        BotConfig defaults = new BotConfig();
        if (cfg.botNames == null || cfg.botNames.isEmpty()) {
            cfg.botNames = new ArrayList<>(defaults.botNames);
        } else {
            List<String> clean = new ArrayList<>();
            for (String s : cfg.botNames) {
                if (s != null && !s.isBlank()) clean.add(s.trim());
            }
            cfg.botNames = clean.isEmpty() ? new ArrayList<>(defaults.botNames) : clean;
        }
        if (cfg.realAccountNames == null || cfg.realAccountNames.isEmpty()) {
            cfg.realAccountNames = new ArrayList<>(defaults.realAccountNames);
        } else {
            List<String> clean = new ArrayList<>();
            for (String s : cfg.realAccountNames) {
                if (s != null && !s.isBlank()) clean.add(s.trim());
            }
            cfg.realAccountNames = clean.isEmpty() ? new ArrayList<>(defaults.realAccountNames) : clean;
        }
        cfg.defaultFillCount = Math.max(1, Math.min(64, cfg.defaultFillCount));
        if (!Double.isFinite(cfg.spawnScatter)) cfg.spawnScatter = defaults.spawnScatter;
        cfg.spawnScatter = Math.max(0.0, Math.min(16.0, cfg.spawnScatter));
        if (cfg.doorMode == null || (!cfg.doorMode.equals("event") && !cfg.doorMode.equals("keys"))) {
            cfg.doorMode = defaults.doorMode;
        }
        cfg.brainTickInterval = Math.max(1, Math.min(20, cfg.brainTickInterval));
        cfg.autoStartCountdownSeconds = Math.max(1, Math.min(30, cfg.autoStartCountdownSeconds));
        if (cfg.speechLanguage == null || cfg.speechLanguage.isBlank()) {
            cfg.speechLanguage = defaults.speechLanguage;
        } else {
            cfg.speechLanguage = cfg.speechLanguage.trim().toLowerCase(java.util.Locale.ROOT);
        }
        cfg.speechLlmTimeoutTicks = Math.max(20, Math.min(400, cfg.speechLlmTimeoutTicks));
        cfg.speechMaxConcurrentJobs = Math.max(1, Math.min(16, cfg.speechMaxConcurrentJobs));
        cfg.speechMaxUtterancesPerWindow = Math.max(1, Math.min(20, cfg.speechMaxUtterancesPerWindow));
        cfg.speechWindowTicks = Math.max(20, Math.min(1200, cfg.speechWindowTicks));
        cfg.speechRoundStartSilenceTicks = Math.max(0, Math.min(6000, cfg.speechRoundStartSilenceTicks));
        if (!Double.isFinite(cfg.speechHearRange)) cfg.speechHearRange = defaults.speechHearRange;
        cfg.speechHearRange = Math.max(6.0, Math.min(64.0, cfg.speechHearRange));
        cfg.speechNameFuzziness = Math.max(0, Math.min(3, cfg.speechNameFuzziness));
        if (cfg.speechNameAliases == null) cfg.speechNameAliases = new HashMap<>();
        cfg.speechSessionIdleTicks = Math.max(200, Math.min(6000, cfg.speechSessionIdleTicks));
        cfg.speechMaxTurns = Math.max(1, Math.min(24, cfg.speechMaxTurns));
    }
}