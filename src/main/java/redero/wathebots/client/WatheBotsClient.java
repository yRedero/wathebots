package redero.wathebots.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.net.SpeechPayloads;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.util.concurrent.CompletableFuture;

/**
 * Optional client-side entrypoint for Wathe Bots (P4b–P5B2 full voice loop):
 * <ul>
 *   <li>Hot-reloads {@code wathebots-client.json} on world join and auto-probes local Ollama
 *       every 10s so starting voice services mid-game works automatically with zero restart!</li>
 *   <li>Runs {@link ClientLlmWorker} off-thread when assigned an {@link SpeechPayloads.LlmJobPayload}.</li>
 *   <li>Plays finalized {@link SpeechPayloads.BotUtterancePayload} via 3D {@link SpatialAudioEngine}
 *       (Sound Physics Remastered compatible), optional chat subtitles, and {@link PhraseHudRenderer}.</li>
 *   <li>Captures live microphone audio via Simple Voice Chat ({@link WatheBotsVoicechatPlugin})
 *       with standalone Push-to-Talk fallback rebound to {@code B} (avoiding SVC's {@code V} GUI key),
 *       and renders both STT status and phrase-by-phrase transcripts in {@link PhraseHudRenderer}.</li>
 * </ul>
 */
public class WatheBotsClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-client");
    private static KeyBinding pttKey;
    private static KeyBinding configKey;
    private static boolean wasPttDown;
    private static boolean pendingOpenConfig;
    private static int probeTicker;
    private static Boolean lastAdvertisedLlm;
    private static Boolean lastAdvertisedTts;
    private static Boolean lastAdvertisedBusy;

    @Override
    public void onInitializeClient() {
        ClientVoiceConfig.load();
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        LOGGER.info("[wathebots-client] init (llm={} model={} tts={} stt={} phraseHud={})",
                cfg.enableLlmWorker, cfg.llmModel, cfg.enableTts, cfg.enableStt, cfg.showPhraseHud);

        // Item 8: phrase-by-phrase speech HUD above the hotbar.
        // Client alias /wbhudtest avoids shadowing server-side /wathebots subcommands;
        // server-side /wathebots hudtest also triggers this via HudTestPayload S2C!
        PhraseHudRenderer.init();
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("wbhudtest").executes(ctx -> {
                PhraseHudRenderer.runHudTest();
                return 1;
            }));
            dispatcher.register(ClientCommandManager.literal("wbconfig").executes(ctx -> {
                pendingOpenConfig = true;
                return 1;
            }));
        });

        // P5B3: Rebound off V (Simple Voice Chat's default GUI keybind) to B for standalone fallback PTT
        pttKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wathebots.stt_ptt",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_B,
                "category.wathebots.voice"));

        // P5d: Dedicated in-game Cloth Config keybind (works mid-round even when chat is disabled)
        configKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wathebots.open_config",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_RIGHT_BRACKET,
                "category.wathebots.voice"));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            // Re-read wathebots-client.json on every join so edits work without restarting Minecraft!
            ClientVoiceConfig.load();
            PhraseHudRenderer.clear();
            lastAdvertisedLlm = null;
            lastAdvertisedTts = null;
            lastAdvertisedBusy = null;
            probeTicker = 0;
            probeAndAdvertiseAsync(client, true);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            PhraseHudRenderer.clear();
            ClientSttCapture.reset();
            ClientServerConfigCache.clear();
            pendingOpenConfig = false;
            lastAdvertisedLlm = null;
            lastAdvertisedTts = null;
            lastAdvertisedBusy = null;
        });

        // 1. Server dispatches a grounded LLM job to ONE opted-in client
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.LlmJobPayload.ID, (job, ctx) -> {
            ClientLlmWorker.submit(job);
        });

        // 2. Server broadcasts finalized LLM utterance to nearby clients for 3D TTS + optional subtitles/HUD
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.BotUtterancePayload.ID, (utterance, ctx) -> {
            ClientTtsPlayer.speak(ctx.client(), utterance);
            ctx.client().execute(() -> {
                if (ctx.client().player != null
                        && ctx.client().player.squaredDistanceTo(utterance.x(), utterance.y(), utterance.z()) <= 14.0 * 14.0) {
                    ClientSttCapture.recordBotUtterance(utterance.text());
                }
                ClientVoiceConfig c = ClientVoiceConfig.get();
                if (c.showPhraseHud && c.phraseHudShowBots) {
                    PhraseHudRenderer.pushBotUtterance(utterance.speakerName(), utterance.text(), utterance.tone());
                }
                if (!c.showSubtitles || ctx.client().inGameHud == null) return;
                Formatting toneColor = PhraseHudRenderer.colorForTone(utterance.tone());
                MutableText text = Text.literal("[")
                        .formatted(Formatting.DARK_GRAY)
                        .append(Text.literal(utterance.speakerName()).formatted(toneColor))
                        .append(Text.literal("] ").formatted(Formatting.DARK_GRAY))
                        .append(Text.literal(utterance.text()).formatted(Formatting.WHITE));
                ctx.client().inGameHud.getChatHud().addMessage(text);
            });
        });

        // 3. P5b F.4 / P5c: roster + language push — feeds Whisper initial_prompt & language lock
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.SpeechRosterPayload.ID, (roster, ctx) -> {
            ClientSttCapture.setRoster(roster.namesCsv(), roster.language());
            LOGGER.debug("[wathebots-client] roster (lang={}): {}", roster.language(), roster.namesCsv());
        });

        // 3b. Item 8: /wathebots hudtest S2C trigger (works from client chat or RCON without shadowing /wathebots)
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.HudTestPayload.ID, (payload, ctx) -> {
            ctx.client().execute(PhraseHudRenderer::runHudTest);
        });

        // 3c. P5d: server BotConfig snapshot + OP edit permission sync
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.ServerConfigSyncPayload.ID, (payload, ctx) -> {
            ClientServerConfigCache.update(payload.configJson(), payload.canEdit());
            LOGGER.debug("[wathebots-client] synced server config (canEdit={})", payload.canEdit());
        });

        // 3d. P5d: /wathebots config S2C open-screen trigger
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.OpenConfigPayload.ID, (payload, ctx) -> {
            ctx.client().execute(() -> pendingOpenConfig = true);
        });

        // 4. Per-client-tick: 3D OpenAL positions, phrase HUD, STT PTT + live meter, and 10s capability re-probe
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            SpatialAudioEngine.tick(client);
            PhraseHudRenderer.tick(client);
            ClientSttCapture.tickHud(client);
            while (configKey != null && configKey.wasPressed()) {
                openConfigScreen(client);
            }
            if (pendingOpenConfig) {
                pendingOpenConfig = false;
                openConfigScreen(client);
            }
            if (pttKey != null) {
                boolean down = pttKey.isPressed();
                if (down && !wasPttDown) ClientSttCapture.startRecording();
                else if (!down && wasPttDown) ClientSttCapture.stopAndTranscribe();
                wasPttDown = down;
                // P5b: latch the whisper modifier while PTT is held (Shift = quiet voice).
                if (down && "shift".equalsIgnoreCase(ClientVoiceConfig.get().sttWhisperModifier)) {
                    long handle = client.getWindow().getHandle();
                    if (GLFW.glfwGetKey(handle, GLFW.GLFW_KEY_LEFT_SHIFT) == GLFW.GLFW_PRESS
                            || GLFW.glfwGetKey(handle, GLFW.GLFW_KEY_RIGHT_SHIFT) == GLFW.GLFW_PRESS) {
                        ClientSttCapture.noteWhisperModifier(true);
                    }
                }
            }
            if (client.getNetworkHandler() != null && ++probeTicker >= 200) {
                probeTicker = 0;
                probeAndAdvertiseAsync(client, false);
            }
        });
    }

    /**
     * Checks off-thread whether the configured local LLM port is actually listening;
     * only advertises {@code hasLlm=true} when reachable (and automatically upgrades
     * mid-game as soon as the player starts Ollama!).
     */
    private static void probeAndAdvertiseAsync(MinecraftClient client, boolean forceReload) {
        CompletableFuture.runAsync(() -> {
            if (forceReload) ClientVoiceConfig.load();
            ClientVoiceConfig c = ClientVoiceConfig.get();
            boolean llmLive = c.enableLlmWorker && isEndpointReachable(c.llmEndpoint);
            boolean ttsWant = c.enableTts;
            boolean busyNow = llmLive && ClientLlmWorker.isBusy();
            if (Boolean.valueOf(llmLive).equals(lastAdvertisedLlm)
                    && Boolean.valueOf(ttsWant).equals(lastAdvertisedTts)
                    && Boolean.valueOf(busyNow).equals(lastAdvertisedBusy)) {
                return;
            }
            client.execute(() -> {
                if (ClientPlayNetworking.canSend(SpeechPayloads.SpeechCapabilityPayload.ID)) {
                    ClientPlayNetworking.send(new SpeechPayloads.SpeechCapabilityPayload(llmLive, ttsWant, busyNow));
                    lastAdvertisedLlm = llmLive;
                    lastAdvertisedTts = ttsWant;
                    lastAdvertisedBusy = busyNow;
                    LOGGER.info("[wathebots-client] advertised capability: llm={} tts={} busy={}", llmLive, ttsWant, busyNow);
                }
            });
        });
    }

    /** P5c: push an immediate busy-state update when ClientLlmWorker saturates or frees up. */
    public static void notifyLlmBusyChanged() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || !Boolean.TRUE.equals(lastAdvertisedLlm)) return;
        boolean busyNow = ClientLlmWorker.isBusy();
        if (Boolean.valueOf(busyNow).equals(lastAdvertisedBusy)) return;
        boolean ttsWant = Boolean.TRUE.equals(lastAdvertisedTts);
        client.execute(() -> {
            if (ClientPlayNetworking.canSend(SpeechPayloads.SpeechCapabilityPayload.ID)) {
                ClientPlayNetworking.send(new SpeechPayloads.SpeechCapabilityPayload(true, ttsWant, busyNow));
                lastAdvertisedBusy = busyNow;
            }
        });
    }

    /** Returns true when Cloth Config is installed on the client. */
    public static boolean isClothConfigLoaded() {
        FabricLoader loader = FabricLoader.getInstance();
        return loader.isModLoaded("cloth-config") || loader.isModLoaded("cloth-config2");
    }

    /** Opens the 5-tab Cloth Config screen, or shows an overlay notice if Cloth Config is missing. */
    public static void openConfigScreen(MinecraftClient client) {
        if (client == null) return;
        if (!isClothConfigLoaded()) {
            if (client.player != null) {
                client.player.sendMessage(
                        Text.literal("Wathe Bots: Install Cloth Config (15.x) to open the in-game settings screen.")
                                .formatted(Formatting.RED),
                        true);
            }
            return;
        }
        client.setScreen(WatheBotsConfigScreen.create(client.currentScreen));
    }

    /** Re-probes local LLM/TTS reachability immediately after saving the in-game config screen. */
    public static void refreshCapabilityAfterConfigChange() {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.getNetworkHandler() == null) return;
        lastAdvertisedLlm = null;
        lastAdvertisedTts = null;
        lastAdvertisedBusy = null;
        probeTicker = 0;
        probeAndAdvertiseAsync(client, false);
    }

    private static boolean isEndpointReachable(String url) {
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() != null ? uri.getHost() : "127.0.0.1";
            int port = uri.getPort() > 0 ? uri.getPort() : ("https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80);
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress(host, port), 350);
                return true;
            }
        } catch (Exception e) {
            return false;
        }
    }
}
