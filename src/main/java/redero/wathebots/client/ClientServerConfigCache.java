package redero.wathebots.client;

import redero.wathebots.config.BotConfig;

/**
 * Client-side cache of the active server's {@link BotConfig} snapshot and whether
 * the local player has OP level 2+ permission to modify it via the in-game Cloth Config UI.
 */
public final class ClientServerConfigCache {
    private static volatile BotConfig syncedServerConfig;
    private static volatile boolean canEditServer;
    private static volatile boolean connectedToServer;

    private ClientServerConfigCache() {}

    public static void update(String configJson, boolean canEdit) {
        BotConfig parsed = BotConfig.fromJson(configJson);
        if (parsed != null) {
            syncedServerConfig = parsed;
        }
        canEditServer = canEdit;
        connectedToServer = true;
    }

    public static void clear() {
        syncedServerConfig = null;
        canEditServer = false;
        connectedToServer = false;
    }

    public static boolean isConnectedToServer() {
        return connectedToServer;
    }

    public static boolean canEditServer() {
        return !connectedToServer || canEditServer;
    }

    public static boolean hasSyncedSnapshot() {
        return syncedServerConfig != null;
    }

    /**
     * Returns an independent editable copy: the synced server config when connected,
     * or the local {@code config/wathebots.json} when editing offline from the Title Screen.
     */
    public static BotConfig getEditableCopy() {
        BotConfig source = syncedServerConfig;
        if (source != null) {
            return source.copy();
        }
        return BotConfig.get().copy();
    }
}
