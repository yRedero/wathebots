package redero.wathebots.client;

import net.fabricmc.api.ClientModInitializer;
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
 * Optional client-side entrypoint for Wathe Bots (P4b full voice loop):
 * <ul>
 *   <li>Hot-reloads {@code wathebots-client.json} on world join and auto-probes local Ollama
 *       every 10s so starting voice services mid-game works automatically with zero restart!</li>
 *   <li>Runs {@link ClientLlmWorker} off-thread when assigned an {@link SpeechPayloads.LlmJobPayload}.</li>
 *   <li>Plays finalized {@link SpeechPayloads.BotUtterancePayload} via 3D {@link SpatialAudioEngine}
 *       (Sound Physics Remastered compatible) and optional local subtitles.</li>
 *   <li>Captures Push-to-Talk microphone input via {@link ClientSttCapture} (defaults to {@code V} key).</li>
 * </ul>
 */
public class WatheBotsClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-client");
    private static KeyBinding pttKey;
    private static boolean wasPttDown;
    private static int probeTicker;
    private static Boolean lastAdvertisedLlm;
    private static Boolean lastAdvertisedTts;

    @Override
    public void onInitializeClient() {
        ClientVoiceConfig.load();
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        LOGGER.info("[wathebots-client] init (llm={} tts={} stt={})",
                cfg.enableLlmWorker, cfg.enableTts, cfg.enableStt);

        pttKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wathebots.stt_ptt",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_V,
                "category.wathebots.voice"));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            // Re-read wathebots-client.json on every join so edits work without restarting Minecraft!
            ClientVoiceConfig.load();
            lastAdvertisedLlm = null;
            lastAdvertisedTts = null;
            probeTicker = 0;
            probeAndAdvertiseAsync(client, true);
        });

        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            lastAdvertisedLlm = null;
            lastAdvertisedTts = null;
        });

        // 1. Server dispatches a grounded LLM job to ONE opted-in client
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.LlmJobPayload.ID, (job, ctx) -> {
            ClientLlmWorker.submit(job);
        });

        // 2. Server broadcasts finalized LLM utterance to nearby clients for 3D TTS + optional subtitles
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.BotUtterancePayload.ID, (utterance, ctx) -> {
            ClientTtsPlayer.speak(ctx.client(), utterance);
            if (!ClientVoiceConfig.get().showSubtitles) return;
            ctx.client().execute(() -> {
                if (ctx.client().inGameHud == null) return;
                Formatting toneColor = switch (utterance.tone() == null ? "" : utterance.tone()) {
                    case "scream" -> Formatting.RED;
                    case "accusation", "gaslight" -> Formatting.GOLD;
                    case "alert" -> Formatting.YELLOW;
                    case "curious" -> Formatting.AQUA;
                    default -> Formatting.GRAY;
                };
                MutableText text = Text.literal("[")
                        .formatted(Formatting.DARK_GRAY)
                        .append(Text.literal(utterance.speakerName()).formatted(toneColor))
                        .append(Text.literal("] ").formatted(Formatting.DARK_GRAY))
                        .append(Text.literal(utterance.text()).formatted(Formatting.WHITE));
                ctx.client().inGameHud.getChatHud().addMessage(text);
            });
        });

        // 3. P5b F.4: roster push — feeds Whisper initial_prompt so bot names transcribe correctly
        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.SpeechRosterPayload.ID, (roster, ctx) -> {
            ClientSttCapture.setRoster(roster.namesCsv());
            LOGGER.debug("[wathebots-client] roster: {}", roster.namesCsv());
        });

        // 3. Per-client-tick: update 3D OpenAL positions, poll STT Push-to-Talk, and re-probe every 10s
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            SpatialAudioEngine.tick(client);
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
            if (Boolean.valueOf(llmLive).equals(lastAdvertisedLlm)
                    && Boolean.valueOf(ttsWant).equals(lastAdvertisedTts)) {
                return;
            }
            client.execute(() -> {
                if (ClientPlayNetworking.canSend(SpeechPayloads.SpeechCapabilityPayload.ID)) {
                    ClientPlayNetworking.send(new SpeechPayloads.SpeechCapabilityPayload(llmLive, ttsWant));
                    lastAdvertisedLlm = llmLive;
                    lastAdvertisedTts = ttsWant;
                    LOGGER.info("[wathebots-client] advertised capability: llm={} tts={}", llmLive, ttsWant);
                }
            });
        });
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
