package redero.wathebots.client;

import com.terraformersmc.modmenu.api.ConfigScreenFactory;
import com.terraformersmc.modmenu.api.ModMenuApi;

/**
 * Exposes Wathe Bots' Cloth Config screen on ModMenu's Mods list when Cloth Config is loaded.
 */
public class WatheBotsModMenuIntegration implements ModMenuApi {
    @Override
    public ConfigScreenFactory<?> getModConfigScreenFactory() {
        if (!WatheBotsClient.isClothConfigLoaded()) {
            return parent -> null;
        }
        return WatheBotsConfigScreen::create;
    }
}
