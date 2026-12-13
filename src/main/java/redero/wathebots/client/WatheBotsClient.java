package redero.wathebots.client;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.net.SpeechPayloads;

import java.util.ArrayDeque;
import java.util.Deque;

/**
 * Optional client-side entrypoint for Wathe Bots (P4b foundation).
 * Receives compact {@link SpeechPayloads.SpeechIntentPayload} packets from the server
 * and advertises client LLM/TTS capability.
 *
 * <p><b>Note:</b> {@link SpeechTemplateRenderer} is a <i>temporary fallback only</i>
 * (used strictly for offline testing / timeout recovery when no distributed client-side
 * LLM responds). Final player-facing speech will be generated dynamically from the
 * structured {@link SpeechPayloads.SpeechIntentPayload} fields by the client LLM.</p>
 */
public class WatheBotsClient implements ClientModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-client");
    private static final Deque<String> RECENT_LINES = new ArrayDeque<>();
    /** Temporary fallback toggle until distributed client-side LLM phrasing is plugged in. */
    private static boolean useFallbackTemplates = true;

    @Override
    public void onInitializeClient() {
        LOGGER.info("[wathebots-client] initializing SpeechIntent listener");

        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            if (ClientPlayNetworking.canSend(SpeechPayloads.SpeechCapabilityPayload.ID)) {
                ClientPlayNetworking.send(new SpeechPayloads.SpeechCapabilityPayload(false, false));
            }
        });

        ClientPlayNetworking.registerGlobalReceiver(SpeechPayloads.SpeechIntentPayload.ID, (payload, ctx) -> {
            if (!useFallbackTemplates) return; // Final version uses distributed client-side LLM phrasing
            String line = SpeechTemplateRenderer.render(payload);
            ctx.client().execute(() -> {
                String formatted = "[" + payload.speakerName() + "] " + line;
                RECENT_LINES.addLast(formatted);
                while (RECENT_LINES.size() > 32) RECENT_LINES.removeFirst();

                if (ctx.client().inGameHud == null) return;
                Formatting toneColor = switch (payload.tone() == null ? "" : payload.tone()) {
                    case "scream" -> Formatting.RED;
                    case "accusation", "gaslight" -> Formatting.GOLD;
                    case "alert" -> Formatting.YELLOW;
                    case "curious" -> Formatting.AQUA;
                    default -> Formatting.GRAY;
                };
                MutableText text = Text.literal("[")
                        .formatted(Formatting.DARK_GRAY)
                        .append(Text.literal(payload.speakerName()).formatted(toneColor))
                        .append(Text.literal("] ").formatted(Formatting.DARK_GRAY))
                        .append(Text.literal(line).formatted(Formatting.WHITE));
                // Local-only HUD display (never sends to disabled server chat)
                ctx.client().inGameHud.getChatHud().addMessage(text);
            });
        });
    }
}
