package redero.wathebots.client;

import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.events.ClientSoundEvent;
import de.maxhenkel.voicechat.api.events.ClientVoicechatConnectionEvent;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import net.fabricmc.api.EnvType;
import net.fabricmc.loader.api.FabricLoader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Optional Simple Voice Chat plugin ({@code "voicechat"} entrypoint in {@code fabric.mod.json}).
 *
 * <p>Only instantiated by Fabric when Simple Voice Chat is installed. On dedicated servers,
 * {@link #registerEvents(EventRegistration)} returns immediately without loading any client
 * classes so headless servers with SVC never touch {@code MinecraftClient}.
 *
 * <p>On clients, listens to {@link ClientSoundEvent} (48 kHz mono PCM right before SVC encodes
 * the player's mic stream) and forwards frames to {@link ClientSttCapture}, respecting SVC's own
 * PTT/VAD/mute/whisper bindings with zero microphone contention or keybind conflict.
 */
public final class WatheBotsVoicechatPlugin implements VoicechatPlugin {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-svc");

    @Override
    public String getPluginId() {
        return "wathebots";
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        if (FabricLoader.getInstance().getEnvironmentType() != EnvType.CLIENT) {
            return;
        }
        ClientBridge.register(registration);
        LOGGER.info("[wathebots-svc] registered Simple Voice Chat client STT audio hook");
    }

    /** Isolated inner class so dedicated servers never classload {@link ClientSttCapture}. */
    private static final class ClientBridge {
        private ClientBridge() {}

        static void register(EventRegistration registration) {
            registration.registerEvent(ClientVoicechatConnectionEvent.class,
                    event -> ClientSttCapture.setVoicechatConnected(event.isConnected()));
            registration.registerEvent(ClientSoundEvent.class,
                    event -> ClientSttCapture.onVoicechatSoundFrame(event.getRawAudio(), event.isWhispering()));
        }
    }
}
