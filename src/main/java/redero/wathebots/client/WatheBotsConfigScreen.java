package redero.wathebots.client;

import me.shedaniel.clothconfig2.api.ConfigBuilder;
import me.shedaniel.clothconfig2.api.ConfigCategory;
import me.shedaniel.clothconfig2.api.ConfigEntryBuilder;
import me.shedaniel.clothconfig2.impl.builders.SubCategoryBuilder;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import redero.wathebots.config.BotConfig;
import redero.wathebots.net.SpeechPayloads;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Cloth Config 15.x in-game settings screen for Wathe Bots (5 tabs):
 * <ol>
 *   <li>Voice &amp; STT (client — {@code wathebots-client.json})</li>
 *   <li>LLM &amp; 3D TTS (client — {@code wathebots-client.json})</li>
 *   <li>HUD &amp; Subtitles (client — {@code wathebots-client.json})</li>
 *   <li>Bots &amp; Gameplay (server — OP-gated live sync via {@code ServerConfigUpdatePayload})</li>
 *   <li>Speech &amp; AI Rules (server — OP-gated live sync via {@code ServerConfigUpdatePayload})</li>
 * </ol>
 * Isolated to this class so dedicated servers and clients without Cloth Config never load Cloth classes.
 */
public final class WatheBotsConfigScreen {
    private static final String[] WHISPER_MODIFIERS = new String[]{"shift", "none"};
    private static final String[] TTS_BACKENDS = new String[]{"http", "cli"};
    private static final String[] DOOR_MODES = new String[]{"event", "keys"};

    private WatheBotsConfigScreen() {}

    public static Screen create(Screen parent) {
        ClientVoiceConfig clientCfg = ClientVoiceConfig.get();
        ClientVoiceConfig clientDefaults = new ClientVoiceConfig();

        boolean connected = ClientServerConfigCache.isConnectedToServer();
        boolean canEditServer = ClientServerConfigCache.canEditServer();
        BotConfig serverWorking = ClientServerConfigCache.getEditableCopy();
        BotConfig serverDefaults = new BotConfig();

        ConfigBuilder builder = ConfigBuilder.create()
                .setParentScreen(parent)
                .setTitle(Text.translatable("screen.wathebots.config.title"))
                .setTransparentBackground(true);

        ConfigEntryBuilder eb = builder.entryBuilder();

        buildVoiceSttTab(builder, eb, clientCfg, clientDefaults);
        buildLlmTtsTab(builder, eb, clientCfg, clientDefaults);
        buildHudTab(builder, eb, clientCfg, clientDefaults);
        buildServerBotsTab(builder, eb, serverWorking, serverDefaults, connected, canEditServer);
        buildServerSpeechTab(builder, eb, serverWorking, serverDefaults, connected, canEditServer);

        builder.setSavingRunnable(() -> {
            sanitizeClientConfig(clientCfg);
            ClientVoiceConfig.save();
            if (!clientCfg.showPhraseHud) {
                PhraseHudRenderer.clear();
            }
            WatheBotsClient.refreshCapabilityAfterConfigChange();

            if (canEditServer) {
                BotConfig.sanitize(serverWorking);
                if (connected) {
                    if (ClientPlayNetworking.canSend(SpeechPayloads.ServerConfigUpdatePayload.ID)) {
                        ClientPlayNetworking.send(
                                new SpeechPayloads.ServerConfigUpdatePayload(BotConfig.toJson(serverWorking)));
                    }
                } else {
                    BotConfig.applyFrom(serverWorking);
                    BotConfig.save();
                }
            }
        });

        return builder.build();
    }

    // -------------------------------------------------------------------------
    // Tab 1: Voice & STT (Client)
    // -------------------------------------------------------------------------
    private static void buildVoiceSttTab(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            ClientVoiceConfig cfg,
            ClientVoiceConfig defaults) {
        ConfigCategory cat = builder.getOrCreateCategory(Text.translatable("screen.wathebots.config.tab.voice"));

        cat.addEntry(eb.startTextDescription(
                Text.literal("Client settings saved to config/wathebots-client.json. Press ']' anytime (even mid-round) to reopen.")
                        .formatted(Formatting.GRAY))
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Enable Speech-to-Text (STT)"), cfg.enableStt)
                .setDefaultValue(defaults.enableStt)
                .setTooltip(Text.literal("Sends your spoken microphone audio to local Whisper so bots hear and respond to you."))
                .setSaveConsumer(v -> cfg.enableStt = v)
                .build());

        cat.addEntry(eb.startStrField(Text.literal("Whisper STT Endpoint"), safeStr(cfg.sttEndpoint, defaults.sttEndpoint))
                .setDefaultValue(defaults.sttEndpoint)
                .setTooltip(Text.literal("Local whisper.cpp server URL (default: http://localhost:8178/inference)."))
                .setErrorSupplier(WatheBotsConfigScreen::validateHttpUrl)
                .setSaveConsumer(v -> cfg.sttEndpoint = v.trim())
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Capture Mic via Simple Voice Chat"), cfg.sttUseVoiceChat)
                .setDefaultValue(defaults.sttUseVoiceChat)
                .setTooltip(Text.literal("Recommended for Harpy Express: taps Simple Voice Chat directly (Push-to-Talk & Voice Activation). Fallback PTT key is B."))
                .setSaveConsumer(v -> cfg.sttUseVoiceChat = v)
                .build());

        String currentMod = normalizeChoice(cfg.sttWhisperModifier, WHISPER_MODIFIERS, defaults.sttWhisperModifier);
        cat.addEntry(eb.startSelector(Text.literal("Whisper Modifier Key"), WHISPER_MODIFIERS, currentMod)
                .setDefaultValue(defaults.sttWhisperModifier)
                .setNameProvider(v -> Text.literal("shift".equals(v) ? "Shift + PTT (Quiet Voice)" : "Disabled"))
                .setTooltip(Text.literal("Hold Shift while speaking with fallback PTT to whisper to nearby bots only."))
                .setSaveConsumer(v -> cfg.sttWhisperModifier = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Auto-Whisper on Quiet Mic"), cfg.sttAutoWhisperByRms)
                .setDefaultValue(defaults.sttAutoWhisperByRms)
                .setTooltip(Text.literal("Automatically marks low-volume speech (< 0.035 RMS) as a whisper. Keep OFF if your mic is quiet."))
                .setSaveConsumer(v -> cfg.sttAutoWhisperByRms = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Show Live STT Feedback"), cfg.showSttFeedback)
                .setDefaultValue(defaults.showSttFeedback)
                .setTooltip(Text.literal("Shows live mic meter, Whisper errors, and recognized transcripts on screen."))
                .setSaveConsumer(v -> cfg.showSttFeedback = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Echo Transcript in Chat"), cfg.sttChatEcho)
                .setDefaultValue(defaults.sttChatEcho)
                .setTooltip(Text.literal("Also prints [STT] <transcript> to local chat when Show Live STT Feedback is enabled."))
                .setSaveConsumer(v -> cfg.sttChatEcho = v)
                .build());

        cat.addEntry(eb.startStrField(Text.literal("Fallback Mic Device Filter"), safeStr(cfg.sttMicDevice, ""))
                .setDefaultValue(defaults.sttMicDevice)
                .setTooltip(Text.literal("Optional substring of a Java AudioSystem microphone name for fallback PTT. Leave blank for system default."))
                .setSaveConsumer(v -> cfg.sttMicDevice = v.trim())
                .build());
    }

    // -------------------------------------------------------------------------
    // Tab 2: LLM & 3D TTS (Client)
    // -------------------------------------------------------------------------
    private static void buildLlmTtsTab(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            ClientVoiceConfig cfg,
            ClientVoiceConfig defaults) {
        ConfigCategory cat = builder.getOrCreateCategory(Text.translatable("screen.wathebots.config.tab.llm"));

        SubCategoryBuilder llmSub = eb.startSubCategory(Text.literal("Local LLM Worker (Ollama / OpenAI-Compatible)"))
                .setExpanded(true);

        llmSub.add(eb.startBooleanToggle(Text.literal("Enable Distributed LLM Worker"), cfg.enableLlmWorker)
                .setDefaultValue(defaults.enableLlmWorker)
                .setTooltip(Text.literal("Lets this client phrase natural bot dialogue using your local LLM (auto-probed; ignored when offline)."))
                .setSaveConsumer(v -> cfg.enableLlmWorker = v)
                .build());

        llmSub.add(eb.startStrField(Text.literal("LLM Endpoint URL"), safeStr(cfg.llmEndpoint, defaults.llmEndpoint))
                .setDefaultValue(defaults.llmEndpoint)
                .setTooltip(Text.literal("OpenAI-compatible chat completions URL (Ollama default: http://localhost:11434/v1/chat/completions)."))
                .setErrorSupplier(WatheBotsConfigScreen::validateHttpUrl)
                .setSaveConsumer(v -> cfg.llmEndpoint = v.trim())
                .build());

        llmSub.add(eb.startStrField(Text.literal("LLM Model"), safeStr(cfg.llmModel, defaults.llmModel))
                .setDefaultValue(defaults.llmModel)
                .setTooltip(Text.literal("Model name served by Ollama/LM Studio (e.g. gemma3:4b or qwen3:8b)."))
                .setErrorSupplier(WatheBotsConfigScreen::validateNonBlank)
                .setSaveConsumer(v -> cfg.llmModel = v.trim())
                .build());

        llmSub.add(eb.startStrField(Text.literal("Ollama Keep-Alive"), safeStr(cfg.llmKeepAlive, defaults.llmKeepAlive))
                .setDefaultValue(defaults.llmKeepAlive)
                .setTooltip(Text.literal("Keeps the model warm in VRAM between turns to prevent mid-round cold stalls (e.g. 15m, 30m)."))
                .setSaveConsumer(v -> cfg.llmKeepAlive = v.trim().isEmpty() ? defaults.llmKeepAlive : v.trim())
                .build());

        llmSub.add(eb.startStrField(Text.literal("LLM API Key (Optional)"), safeStr(cfg.llmApiKey, ""))
                .setDefaultValue(defaults.llmApiKey)
                .setTooltip(Text.literal("Optional Bearer token for remote/authenticated endpoints. Leave blank for local Ollama."))
                .setSaveConsumer(v -> cfg.llmApiKey = v.trim())
                .build());

        cat.addEntry(llmSub.build());

        SubCategoryBuilder ttsSub = eb.startSubCategory(Text.literal("3D Spatial Text-to-Speech (TTS)"))
                .setExpanded(true);

        ttsSub.add(eb.startBooleanToggle(Text.literal("Enable 3D Bot Voices (TTS)"), cfg.enableTts)
                .setDefaultValue(defaults.enableTts)
                .setTooltip(Text.literal("Plays bot speech in 3D positional OpenAL audio from each bot's location on the train."))
                .setSaveConsumer(v -> cfg.enableTts = v)
                .build());

        String currentBackend = normalizeChoice(cfg.ttsBackend, TTS_BACKENDS, defaults.ttsBackend);
        ttsSub.add(eb.startSelector(Text.literal("TTS Backend"), TTS_BACKENDS, currentBackend)
                .setDefaultValue(defaults.ttsBackend)
                .setNameProvider(v -> Text.literal("http".equals(v) ? "HTTP (Kokoro / Piper API)" : "CLI (espeak-ng / piper)"))
                .setTooltip(Text.literal("HTTP talks to Kokoro/OpenAI-compatible TTS; CLI launches a local command."))
                .setSaveConsumer(v -> cfg.ttsBackend = v)
                .build());

        ttsSub.add(eb.startStrField(Text.literal("TTS HTTP Endpoint"), safeStr(cfg.ttsEndpoint, defaults.ttsEndpoint))
                .setDefaultValue(defaults.ttsEndpoint)
                .setTooltip(Text.literal("OpenAI-compatible /v1/audio/speech URL (Kokoro default: http://localhost:8880/v1/audio/speech)."))
                .setErrorSupplier(WatheBotsConfigScreen::validateHttpUrl)
                .setSaveConsumer(v -> cfg.ttsEndpoint = v.trim())
                .build());

        ttsSub.add(eb.startStrField(Text.literal("TTS CLI Command"), safeStr(cfg.ttsCliCommand, defaults.ttsCliCommand))
                .setDefaultValue(defaults.ttsCliCommand)
                .setTooltip(Text.literal("Executable used when TTS Backend is set to CLI (default: espeak-ng)."))
                .setSaveConsumer(v -> cfg.ttsCliCommand = v.trim().isEmpty() ? defaults.ttsCliCommand : v.trim())
                .build());

        int volumePct = clamp(Math.round(cfg.ttsVolume * 100f), 0, 150);
        int defaultVolPct = clamp(Math.round(defaults.ttsVolume * 100f), 0, 150);
        ttsSub.add(eb.startIntSlider(Text.literal("TTS Volume"), volumePct, 0, 150)
                .setDefaultValue(defaultVolPct)
                .setTextGetter(v -> Text.literal(v + "%"))
                .setTooltip(Text.literal("Master gain for 3D bot voices (0% to 150%)."))
                .setSaveConsumer(v -> cfg.ttsVolume = v / 100f)
                .build());

        ttsSub.add(eb.startIntSlider(
                        Text.literal("Max Simultaneous Bot Voices"),
                        clamp(cfg.ttsMaxConcurrentVoices, 1, 6), 1, 6)
                .setDefaultValue(defaults.ttsMaxConcurrentVoices)
                .setTextGetter(v -> Text.literal(v + " voice(s)"))
                .setTooltip(Text.literal("Audio budget: maximum bots speaking simultaneously within 16 blocks."))
                .setSaveConsumer(v -> cfg.ttsMaxConcurrentVoices = v)
                .build());

        ttsSub.add(eb.startStrList(
                        Text.literal("TTS Voice Pool"),
                        new ArrayList<>(cfg.ttsVoices != null && !cfg.ttsVoices.isEmpty() ? cfg.ttsVoices : defaults.ttsVoices))
                .setDefaultValue(new ArrayList<>(defaults.ttsVoices))
                .setExpanded(false)
                .setTooltip(Text.literal("Voice IDs assigned deterministically per bot (e.g. Kokoro af_heart, am_adam, bf_emma)."))
                .setSaveConsumer(list -> cfg.ttsVoices = cleanList(list, defaults.ttsVoices))
                .build());

        cat.addEntry(ttsSub.build());
    }

    // -------------------------------------------------------------------------
    // Tab 3: HUD & Subtitles (Client)
    // -------------------------------------------------------------------------
    private static void buildHudTab(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            ClientVoiceConfig cfg,
            ClientVoiceConfig defaults) {
        ConfigCategory cat = builder.getOrCreateCategory(Text.translatable("screen.wathebots.config.tab.hud"));

        cat.addEntry(eb.startBooleanToggle(Text.literal("Show Speech Phrase HUD"), cfg.showPhraseHud)
                .setDefaultValue(defaults.showPhraseHud)
                .setTooltip(Text.literal("Renders your live STT transcript above the hotbar — visible even while Harpy Express hides chat."))
                .setSaveConsumer(v -> cfg.showPhraseHud = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Show Bot Lines in Phrase HUD"), cfg.phraseHudShowBots)
                .setDefaultValue(defaults.phraseHudShowBots)
                .setTooltip(Text.literal("When ON, nearby bot utterances also appear in the above-hotbar phrase HUD (OFF = your own STT only)."))
                .setSaveConsumer(v -> cfg.phraseHudShowBots = v)
                .build());

        cat.addEntry(eb.startIntSlider(
                        Text.literal("Phrase HUD Max Stacked Lines"),
                        clamp(cfg.phraseHudMaxLines, 1, 6), 1, 6)
                .setDefaultValue(defaults.phraseHudMaxLines)
                .setTextGetter(v -> Text.literal(v == 1 ? "1 line (replace)" : v + " lines"))
                .setTooltip(Text.literal("Maximum stacked lines shown above the hotbar (default: 3)."))
                .setSaveConsumer(v -> cfg.phraseHudMaxLines = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Show Bot Chat Subtitles"), cfg.showSubtitles)
                .setDefaultValue(defaults.showSubtitles)
                .setTooltip(Text.literal("Prints [BotName] utterances in the chat box (useful in lobby/creative or spectator)."))
                .setSaveConsumer(v -> cfg.showSubtitles = v)
                .build());
    }

    // -------------------------------------------------------------------------
    // Tab 4: Bots & Gameplay (Server — OP-gated)
    // -------------------------------------------------------------------------
    private static void buildServerBotsTab(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            BotConfig cfg,
            BotConfig defaults,
            boolean connected,
            boolean canEdit) {
        ConfigCategory cat = builder.getOrCreateCategory(Text.translatable("screen.wathebots.config.tab.server_bots"));

        addServerPermissionBanner(cat, eb, connected, canEdit);

        if (!canEdit) {
            addReadOnlyRow(cat, eb, "Default Fill Count", String.valueOf(cfg.defaultFillCount));
            addReadOnlyRow(cat, eb, "Spawn Scatter", String.format(Locale.ROOT, "%.1f blocks", cfg.spawnScatter));
            addReadOnlyRow(cat, eb, "List Fake Players in Tab", cfg.listFakePlayers ? "Yes" : "No");
            addReadOnlyRow(cat, eb, "Door Access Mode", cfg.doorMode);
            addReadOnlyRow(cat, eb, "Brain Tick Interval", cfg.brainTickInterval + " ticks");
            addReadOnlyRow(cat, eb, "Auto-Reboard Lobby", cfg.autoReboardLobby ? "Yes" : "No");
            addReadOnlyRow(cat, eb, "Auto-Start When All Aboard", cfg.autoStartWhenAllReady ? "Yes" : "No");
            addReadOnlyRow(cat, eb, "Auto-Start Countdown", cfg.autoStartCountdownSeconds + "s");
            addReadOnlyRow(cat, eb, "Enable Chat Reports", cfg.enableChatReports ? "Yes" : "No");
            addReadOnlyRow(cat, eb, "Debug Clues (OP)", cfg.debugClues ? "Yes" : "No");
            addReadOnlyRow(cat, eb, "Bot Names Pool", cfg.botNames.size() + " names");
            addReadOnlyRow(cat, eb, "Real Account Pool", cfg.realAccountNames.size() + " accounts");
            return;
        }

        cat.addEntry(eb.startIntSlider(Text.literal("Default Fill Count"), clamp(cfg.defaultFillCount, 1, 32), 1, 32)
                .setDefaultValue(defaults.defaultFillCount)
                .setTextGetter(v -> Text.literal(v + " bots"))
                .setTooltip(Text.literal("Default number of bots used by fill commands."))
                .setSaveConsumer(v -> cfg.defaultFillCount = v)
                .build());

        cat.addEntry(eb.startDoubleField(Text.literal("Spawn Scatter Radius (Blocks)"), cfg.spawnScatter)
                .setDefaultValue(defaults.spawnScatter)
                .setMin(0.0)
                .setMax(16.0)
                .setTooltip(Text.literal("How far (in blocks) newly spawned bots spread out inside the lobby ready area."))
                .setSaveConsumer(v -> cfg.spawnScatter = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("List Fake Players in Tab List"), cfg.listFakePlayers)
                .setDefaultValue(defaults.listFakePlayers)
                .setTooltip(Text.literal("Sets Carpet's allowListingFakePlayers rule immediately so bots appear in the Tab list."))
                .setSaveConsumer(v -> cfg.listFakePlayers = v)
                .build());

        String currentDoorMode = normalizeChoice(cfg.doorMode, DOOR_MODES, defaults.doorMode);
        cat.addEntry(eb.startSelector(Text.literal("Bot Door Access Mode"), DOOR_MODES, currentDoorMode)
                .setDefaultValue(defaults.doorMode)
                .setNameProvider(v -> Text.literal("keys".equals(v) ? "Keys (Real Room Keys)" : "Event (Open Any Door)"))
                .setTooltip(Text.literal("'keys' enforces real room keys and crowbars; 'event' allows bots through locked doors via WATHE's hook."))
                .setSaveConsumer(v -> cfg.doorMode = v)
                .build());

        cat.addEntry(eb.startIntSlider(Text.literal("Brain Tick Interval"), clamp(cfg.brainTickInterval, 1, 20), 1, 20)
                .setDefaultValue(defaults.brainTickInterval)
                .setTextGetter(v -> Text.literal(v + " ticks (" + (v * 50) + "ms)"))
                .setTooltip(Text.literal("Ticks between staggered bot AI brain updates (default: 5 ticks = 4 Hz)."))
                .setSaveConsumer(v -> cfg.brainTickInterval = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Auto-Reboard Lobby After Round"), cfg.autoReboardLobby)
                .setDefaultValue(defaults.autoReboardLobby)
                .setTooltip(Text.literal("Automatically walks bots back into the lobby ready area when a round ends."))
                .setSaveConsumer(v -> cfg.autoReboardLobby = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Auto-Start When Everyone Is Aboard"), cfg.autoStartWhenAllReady)
                .setDefaultValue(defaults.autoStartWhenAllReady)
                .setTooltip(Text.literal("Automatically starts the round once every online player and bot is inside the lobby train."))
                .setSaveConsumer(v -> cfg.autoStartWhenAllReady = v)
                .build());

        cat.addEntry(eb.startIntSlider(Text.literal("Auto-Start Countdown"), clamp(cfg.autoStartCountdownSeconds, 1, 30), 1, 30)
                .setDefaultValue(defaults.autoStartCountdownSeconds)
                .setTextGetter(v -> Text.literal(v + "s"))
                .setTooltip(Text.literal("Seconds to wait once everyone (including bots) is aboard before starting the round."))
                .setSaveConsumer(v -> cfg.autoStartCountdownSeconds = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Broadcast Chat Witness Reports"), cfg.enableChatReports)
                .setDefaultValue(defaults.enableChatReports)
                .setTooltip(Text.literal("Off by default because Harpy Express disables chat mid-round. Enable for chat-only debugging."))
                .setSaveConsumer(v -> cfg.enableChatReports = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Debug Clues & Talking Points (OP)"), cfg.debugClues)
                .setDefaultValue(defaults.debugClues)
                .setTooltip(Text.literal("Shows structured bot clues, witness beliefs, and speech diagnostics to OP players."))
                .setSaveConsumer(v -> cfg.debugClues = v)
                .build());

        SubCategoryBuilder pools = eb.startSubCategory(Text.literal("Bot Name Pools"))
                .setExpanded(false);

        pools.add(eb.startStrList(Text.literal("Bot Names (/wathebots fill)"), new ArrayList<>(cfg.botNames))
                .setDefaultValue(new ArrayList<>(defaults.botNames))
                .setExpanded(false)
                .setTooltip(Text.literal("Names picked when spawning standard bots."))
                .setSaveConsumer(list -> cfg.botNames = cleanList(list, defaults.botNames))
                .build());

        pools.add(eb.startStrList(Text.literal("Real Account Skins (/wathebots fillreal)"), new ArrayList<>(cfg.realAccountNames))
                .setDefaultValue(new ArrayList<>(defaults.realAccountNames))
                .setExpanded(false)
                .setTooltip(Text.literal("Mojang usernames whose real skins Carpet fetches when using /wathebots fillreal."))
                .setSaveConsumer(list -> cfg.realAccountNames = cleanList(list, defaults.realAccountNames))
                .build());

        cat.addEntry(pools.build());
    }

    // -------------------------------------------------------------------------
    // Tab 5: Speech & AI Rules (Server — OP-gated)
    // -------------------------------------------------------------------------
    private static void buildServerSpeechTab(
            ConfigBuilder builder,
            ConfigEntryBuilder eb,
            BotConfig cfg,
            BotConfig defaults,
            boolean connected,
            boolean canEdit) {
        ConfigCategory cat = builder.getOrCreateCategory(Text.translatable("screen.wathebots.config.tab.server_speech"));

        addServerPermissionBanner(cat, eb, connected, canEdit);

        if (!canEdit) {
            addReadOnlyRow(cat, eb, "Speech Language", labelForLanguage(cfg.speechLanguage));
            addReadOnlyRow(cat, eb, "Bot Hearing Range", String.format(Locale.ROOT, "%.1f blocks", cfg.speechHearRange));
            addReadOnlyRow(cat, eb, "LLM Timeout", ticksLabel(cfg.speechLlmTimeoutTicks));
            addReadOnlyRow(cat, eb, "Max Concurrent LLM Jobs", String.valueOf(cfg.speechMaxConcurrentJobs));
            addReadOnlyRow(cat, eb, "Require LLM (No PhraseBank)", cfg.speechRequireLlm ? "Yes" : "No");
            addReadOnlyRow(cat, eb, "Use LLM for Ambient Chatter", cfg.speechLlmForAmbient ? "Yes" : "No");
            addReadOnlyRow(cat, eb, "Rate Limit", cfg.speechMaxUtterancesPerWindow + " / " + ticksLabel(cfg.speechWindowTicks));
            addReadOnlyRow(cat, eb, "Round-Start Silence", ticksLabel(cfg.speechRoundStartSilenceTicks));
            addReadOnlyRow(cat, eb, "Role Leak Guard", cfg.speechLeakGuard ? (cfg.speechLeakGuardHardcore ? "Hardcore" : "On") : "Off");
            addReadOnlyRow(cat, eb, "Dialogue Session", cfg.speechMaxTurns + " turns / " + ticksLabel(cfg.speechSessionIdleTicks) + " idle");
            addReadOnlyRow(cat, eb, "Name Match Fuzziness", "edit distance <= " + cfg.speechNameFuzziness);
            addReadOnlyRow(cat, eb, "Typed Chat Input", cfg.speechEnableChatInput ? "Yes" : "No");
            return;
        }

        String currentLang = (cfg.speechLanguage == null || cfg.speechLanguage.isBlank())
                ? defaults.speechLanguage
                : cfg.speechLanguage.trim().toLowerCase(Locale.ROOT);
        String[] langChoices = languageChoices(currentLang);
        cat.addEntry(eb.startSelector(Text.literal("Speech & Whisper Language"), langChoices, currentLang)
                .setDefaultValue(defaults.speechLanguage)
                .setNameProvider(WatheBotsConfigScreen::languageText)
                .setTooltip(Text.literal("Locks both bot dialogue language and every player's Whisper STT language (broadcasts live on save)."))
                .setSaveConsumer(v -> cfg.speechLanguage = v)
                .build());

        cat.addEntry(eb.startDoubleField(Text.literal("Bot Hearing Range (Blocks)"), cfg.speechHearRange)
                .setDefaultValue(defaults.speechHearRange)
                .setMin(6.0)
                .setMax(64.0)
                .setTooltip(Text.literal("How far away bots hear normal player speech (whispers use half this distance)."))
                .setSaveConsumer(v -> cfg.speechHearRange = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Role Leak Guard"), cfg.speechLeakGuard)
                .setDefaultValue(defaults.speechLeakGuard)
                .setTooltip(Text.literal("Blocks LLM lines that accidentally leak unbacked role words like 'killer', 'vigilante', or 'poison'."))
                .setSaveConsumer(v -> cfg.speechLeakGuard = v)
                .build());

        cat.addEntry(eb.startBooleanToggle(Text.literal("Hardcore Leak Guard"), cfg.speechLeakGuardHardcore)
                .setDefaultValue(defaults.speechLeakGuardHardcore)
                .setTooltip(Text.literal("Strict mode: also rejects observation words absent from the bot's memory digest."))
                .setSaveConsumer(v -> cfg.speechLeakGuardHardcore = v)
                .build());

        cat.addEntry(eb.startIntSlider(Text.literal("Dialogue Max Turns"), clamp(cfg.speechMaxTurns, 1, 24), 1, 24)
                .setDefaultValue(defaults.speechMaxTurns)
                .setTextGetter(v -> Text.literal(v + " turns"))
                .setTooltip(Text.literal("Maximum back-and-forth turns in one player-bot conversation before the bot wraps up."))
                .setSaveConsumer(v -> cfg.speechMaxTurns = v)
                .build());

        cat.addEntry(eb.startIntSlider(
                        Text.literal("Dialogue Session Idle Timeout"),
                        clamp(cfg.speechSessionIdleTicks, 200, 3600), 200, 3600)
                .setDefaultValue(defaults.speechSessionIdleTicks)
                .setTextGetter(v -> Text.literal(ticksLabel(v)))
                .setTooltip(Text.literal("Closes an active conversation after this much silence (default: 1200 ticks = 60s)."))
                .setSaveConsumer(v -> cfg.speechSessionIdleTicks = v)
                .build());

        SubCategoryBuilder llmSched = eb.startSubCategory(Text.literal("LLM Scheduling & Rate Limits"))
                .setExpanded(false);

        llmSched.add(eb.startIntSlider(
                        Text.literal("LLM Response Timeout"),
                        clamp(cfg.speechLlmTimeoutTicks, 20, 400), 20, 400)
                .setDefaultValue(defaults.speechLlmTimeoutTicks)
                .setTextGetter(v -> Text.literal(ticksLabel(v)))
                .setTooltip(Text.literal("How long the server waits for a client LLM worker before falling back to PhraseBank (default: 160 ticks = 8s)."))
                .setSaveConsumer(v -> cfg.speechLlmTimeoutTicks = v)
                .build());

        llmSched.add(eb.startIntSlider(
                        Text.literal("Max Concurrent LLM Jobs"),
                        clamp(cfg.speechMaxConcurrentJobs, 1, 16), 1, 16)
                .setDefaultValue(defaults.speechMaxConcurrentJobs)
                .setTextGetter(v -> Text.literal(v + " job(s)"))
                .setTooltip(Text.literal("Caps simultaneous LLM jobs dispatched across connected worker clients."))
                .setSaveConsumer(v -> cfg.speechMaxConcurrentJobs = v)
                .build());

        llmSched.add(eb.startBooleanToggle(Text.literal("Require LLM (Disable PhraseBank Fallback)"), cfg.speechRequireLlm)
                .setDefaultValue(defaults.speechRequireLlm)
                .setTooltip(Text.literal("If ON, bots stay silent instead of using canned phrases whenever no LLM worker is online."))
                .setSaveConsumer(v -> cfg.speechRequireLlm = v)
                .build());

        llmSched.add(eb.startBooleanToggle(Text.literal("Use LLM for Ambient Chatter"), cfg.speechLlmForAmbient)
                .setDefaultValue(defaults.speechLlmForAmbient)
                .setTooltip(Text.literal("Allows casual background chatter to use the LLM when a worker is idle (OFF saves GPU for direct conversations)."))
                .setSaveConsumer(v -> cfg.speechLlmForAmbient = v)
                .build());

        llmSched.add(eb.startIntSlider(
                        Text.literal("Max Bot Lines per Window"),
                        clamp(cfg.speechMaxUtterancesPerWindow, 1, 20), 1, 20)
                .setDefaultValue(defaults.speechMaxUtterancesPerWindow)
                .setTextGetter(v -> Text.literal(v + " lines"))
                .setTooltip(Text.literal("Prevents bot chatter storms by capping total utterances inside the sliding window."))
                .setSaveConsumer(v -> cfg.speechMaxUtterancesPerWindow = v)
                .build());

        llmSched.add(eb.startIntSlider(
                        Text.literal("Rate-Limit Window Length"),
                        clamp(cfg.speechWindowTicks, 20, 1200), 20, 1200)
                .setDefaultValue(defaults.speechWindowTicks)
                .setTextGetter(v -> Text.literal(ticksLabel(v)))
                .setTooltip(Text.literal("Length of the sliding speech rate-limit window (default: 200 ticks = 10s)."))
                .setSaveConsumer(v -> cfg.speechWindowTicks = v)
                .build());

        llmSched.add(eb.startIntSlider(
                        Text.literal("Round-Start Quiet Period"),
                        clamp(cfg.speechRoundStartSilenceTicks, 0, 2400), 0, 2400)
                .setDefaultValue(defaults.speechRoundStartSilenceTicks)
                .setTextGetter(v -> Text.literal(ticksLabel(v)))
                .setTooltip(Text.literal("Keeps ambient bot chatter quiet right after the train departs (default: 600 ticks = 30s)."))
                .setSaveConsumer(v -> cfg.speechRoundStartSilenceTicks = v)
                .build());

        cat.addEntry(llmSched.build());

        SubCategoryBuilder nluSub = eb.startSubCategory(Text.literal("Name Resolution & Input Routing"))
                .setExpanded(false);

        nluSub.add(eb.startIntSlider(
                        Text.literal("Name Match Fuzziness"),
                        clamp(cfg.speechNameFuzziness, 0, 3), 0, 3)
                .setDefaultValue(defaults.speechNameFuzziness)
                .setTextGetter(v -> Text.literal(v == 0 ? "Exact only" : "Edit distance <= " + v))
                .setTooltip(Text.literal("Tolerates Whisper misspellings of player/bot names (default: 2)."))
                .setSaveConsumer(v -> cfg.speechNameFuzziness = v)
                .build());

        nluSub.add(eb.startBooleanToggle(Text.literal("Route Typed Chat to Bots"), cfg.speechEnableChatInput)
                .setDefaultValue(defaults.speechEnableChatInput)
                .setTooltip(Text.literal("Lets bots react to typed Minecraft chat messages (in lobby/creative) as well as voice STT."))
                .setSaveConsumer(v -> cfg.speechEnableChatInput = v)
                .build());

        nluSub.add(eb.startStrList(
                        Text.literal("Custom Name Aliases (Name=alias1, alias2)"),
                        formatAliases(cfg.speechNameAliases))
                .setDefaultValue(List.of())
                .setExpanded(false)
                .setTooltip(Text.literal("Fix recurring Whisper mishearings, e.g. 'Ottoline=otto, auto line' or 'Redero=red arrow'."))
                .setSaveConsumer(lines -> cfg.speechNameAliases = parseAliases(lines))
                .build());

        cat.addEntry(nluSub.build());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    private static void addServerPermissionBanner(
            ConfigCategory cat, ConfigEntryBuilder eb, boolean connected, boolean canEdit) {
        Text banner;
        if (!connected) {
            banner = Text.literal("Offline / Title Screen — edits save directly to local config/wathebots.json.")
                    .formatted(Formatting.AQUA);
        } else if (canEdit) {
            banner = Text.literal("Connected as OP — saving applies immediately on the server and syncs to all players.")
                    .formatted(Formatting.GREEN);
        } else {
            banner = Text.literal("Read-Only — Server OP (level 2+) is required to change server settings.")
                    .formatted(Formatting.GOLD);
        }
        cat.addEntry(eb.startTextDescription(banner).build());
    }

    private static void addReadOnlyRow(ConfigCategory cat, ConfigEntryBuilder eb, String label, String value) {
        cat.addEntry(eb.startTextDescription(
                Text.literal(label + ": ").formatted(Formatting.GRAY)
                        .append(Text.literal(value).formatted(Formatting.WHITE)))
                .build());
    }

    private static Optional<Text> validateHttpUrl(String value) {
        if (value == null || value.isBlank()) {
            return Optional.of(Text.literal("URL cannot be empty."));
        }
        String trimmed = value.trim().toLowerCase(Locale.ROOT);
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            return Optional.of(Text.literal("Must start with http:// or https://"));
        }
        return Optional.empty();
    }

    private static Optional<Text> validateNonBlank(String value) {
        if (value == null || value.isBlank()) {
            return Optional.of(Text.literal("Value cannot be empty."));
        }
        return Optional.empty();
    }

    private static String safeStr(String value, String fallback) {
        return value != null ? value : fallback;
    }

    private static String normalizeChoice(String current, String[] allowed, String fallback) {
        if (current != null) {
            for (String option : allowed) {
                if (option.equalsIgnoreCase(current.trim())) {
                    return option;
                }
            }
        }
        return fallback;
    }

    private static String[] languageChoices(String current) {
        if ("en".equals(current) || "de".equals(current)) {
            return new String[]{"en", "de"};
        }
        return new String[]{current, "en", "de"};
    }

    private static Text languageText(String code) {
        return Text.literal(labelForLanguage(code));
    }

    private static String labelForLanguage(String code) {
        if ("en".equalsIgnoreCase(code)) return "English (en)";
        if ("de".equalsIgnoreCase(code)) return "Deutsch (de)";
        return code != null ? code : "en";
    }

    private static String ticksLabel(int ticks) {
        if (ticks == 0) return "0s (off)";
        double seconds = ticks / 20.0;
        if (ticks % 20 == 0) {
            return (ticks / 20) + "s (" + ticks + " ticks)";
        }
        return String.format(Locale.ROOT, "%.1fs (%d ticks)", seconds, ticks);
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static List<String> cleanList(List<String> raw, List<String> fallback) {
        List<String> cleaned = new ArrayList<>();
        if (raw != null) {
            for (String item : raw) {
                if (item != null && !item.isBlank()) {
                    cleaned.add(item.trim());
                }
            }
        }
        return cleaned.isEmpty() ? new ArrayList<>(fallback) : cleaned;
    }

    private static List<String> formatAliases(Map<String, List<String>> aliases) {
        List<String> lines = new ArrayList<>();
        if (aliases == null) return lines;
        for (Map.Entry<String, List<String>> entry : aliases.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank() || entry.getValue() == null) continue;
            List<String> cleanVals = new ArrayList<>();
            for (String v : entry.getValue()) {
                if (v != null && !v.isBlank()) cleanVals.add(v.trim());
            }
            if (!cleanVals.isEmpty()) {
                lines.add(entry.getKey().trim() + "=" + String.join(", ", cleanVals));
            }
        }
        return lines;
    }

    private static Map<String, List<String>> parseAliases(List<String> lines) {
        Map<String, List<String>> map = new LinkedHashMap<>();
        if (lines == null) return map;
        for (String line : lines) {
            if (line == null) continue;
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String key = line.substring(0, eq).trim();
            String rhs = line.substring(eq + 1);
            if (key.isEmpty()) continue;
            List<String> vals = new ArrayList<>();
            for (String part : rhs.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) vals.add(trimmed);
            }
            if (!vals.isEmpty()) {
                map.put(key, vals);
            }
        }
        return map;
    }

    private static void sanitizeClientConfig(ClientVoiceConfig cfg) {
        ClientVoiceConfig defaults = new ClientVoiceConfig();
        if (cfg.llmEndpoint == null || cfg.llmEndpoint.isBlank()) cfg.llmEndpoint = defaults.llmEndpoint;
        if (cfg.llmModel == null || cfg.llmModel.isBlank()) cfg.llmModel = defaults.llmModel;
        if (cfg.llmApiKey == null) cfg.llmApiKey = "";
        if (cfg.llmKeepAlive == null || cfg.llmKeepAlive.isBlank()) cfg.llmKeepAlive = defaults.llmKeepAlive;
        if (cfg.ttsBackend == null || (!cfg.ttsBackend.equals("http") && !cfg.ttsBackend.equals("cli"))) {
            cfg.ttsBackend = defaults.ttsBackend;
        }
        if (cfg.ttsEndpoint == null || cfg.ttsEndpoint.isBlank()) cfg.ttsEndpoint = defaults.ttsEndpoint;
        if (cfg.ttsCliCommand == null || cfg.ttsCliCommand.isBlank()) cfg.ttsCliCommand = defaults.ttsCliCommand;
        if (cfg.ttsVoices == null || cfg.ttsVoices.isEmpty()) cfg.ttsVoices = new ArrayList<>(defaults.ttsVoices);
        if (!Float.isFinite(cfg.ttsVolume)) cfg.ttsVolume = defaults.ttsVolume;
        cfg.ttsVolume = Math.max(0.0f, Math.min(1.5f, cfg.ttsVolume));
        cfg.ttsMaxConcurrentVoices = clamp(cfg.ttsMaxConcurrentVoices, 1, 6);
        if (cfg.sttEndpoint == null || cfg.sttEndpoint.isBlank()) cfg.sttEndpoint = defaults.sttEndpoint;
        if (cfg.sttWhisperModifier == null || (!cfg.sttWhisperModifier.equals("shift") && !cfg.sttWhisperModifier.equals("none"))) {
            cfg.sttWhisperModifier = defaults.sttWhisperModifier;
        }
        if (cfg.sttMicDevice == null) cfg.sttMicDevice = "";
        cfg.phraseHudMaxLines = clamp(cfg.phraseHudMaxLines, 1, 6);
    }
}
