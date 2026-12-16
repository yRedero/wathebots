package redero.wathebots;

import carpet.CarpetSettings;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.command.BotsCommand;
import redero.wathebots.config.BotConfig;
import redero.wathebots.game.WatheGameBridge;

public class WatheBots implements ModInitializer {
    public static final String MOD_ID = "wathebots";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    @Override
    public void onInitialize() {
        LOGGER.info("[wathebots] initializing");

        BotConfig.load();
        redero.wathebots.net.SpeechPayloads.init();
        redero.wathebots.speech.SpeechNlu.initChatHook(); // G.1: typed chat parity
        WatheGameBridge.init();
        BotsCommand.register();

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            BotRegistry.init(server);
            if (BotConfig.get().listFakePlayers) {
                CarpetSettings.allowListingFakePlayers = true;
                LOGGER.info("[wathebots] carpet rule allowListingFakePlayers=true");
            }
        });

        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            redero.wathebots.game.AutoStartManager.reset();
            BotRegistry.stop();
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            BotRegistry registry = BotRegistry.get();
            if (registry != null) registry.tick();
            redero.wathebots.game.AutoStartManager.tick(server);
        });
    }
}