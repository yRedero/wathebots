package redero.wathebots.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * JSON config at config/wathebots.json. Defaults are written on first load.
 */
public class BotConfig {
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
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

    // --- P4b distributed speech ---
    /** Language passed to client LLM workers (e.g. "en", "de"). */
    public String speechLanguage = "en";
    /** Ticks before an unanswered client LLM job expires (80 = 4s). */
    public int speechLlmTimeoutTicks = 80;
    /** Maximum concurrent in-flight LLM jobs across all connected clients. */
    public int speechMaxConcurrentJobs = 4;
    /** When true, bots only speak when a client LLM worker generates the line (no template fallback). */
    public boolean speechRequireLlm = true;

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
        instance = config;
        save();
    }

    public static void save() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("wathebots.json");
        try {
            Files.writeString(path, GSON.toJson(instance));
            LOGGER.debug("[wathebots] wrote config to {}", path);
        } catch (IOException e) {
            LOGGER.warn("[wathebots] could not write config to {}", path, e);
        }
    }
}