package redero.wathebots.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.net.SpeechPayloads;

/**
 * Optional client-side entrypoint for Wathe Bots (P4b full voice loop):
 * <ul>
 *   <li>Advertises local LLM/TTS capability on server join.</li>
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

    @Override
    public void onInitializeClient() {
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        LOGGER.info("[wathebots-client] init (llm={} tts={} stt={})",
                cfg.enableLlmWorker, cfg.enableTts, cfg.enableStt);

        pttKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.wathebots.stt_ptt",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_V,
                "category.wathebots.voice"));

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            ClientVoiceConfig c = ClientVoiceConfig.get();
            if (ClientPlayNetworking.canSend(SpeechPayloads.SpeechCapabilityPayload.ID)) {
                ClientPlayNetworking.send(new SpeechPayloads.SpeechCapabilityPayload(c.enableLlmWorker, c.enableTts));
            }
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

        // 3. Per-client-tick: update 3D OpenAL positions & poll STT Push-to-Talk
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            SpatialAudioEngine.tick(client);
            if (pttKey != null) {
                boolean down = pttKey.isPressed();
                if (down && !wasPttDown) ClientSttCapture.startRecording();
                else if (!down && wasPttDown) ClientSttCapture.stopAndTranscribe();
                wasPttDown = down;
            }
        });
    }
}
