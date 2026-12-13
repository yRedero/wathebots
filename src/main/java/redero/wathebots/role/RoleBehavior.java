package redero.wathebots.role;

import redero.wathebots.bot.BotController;

/**
 * Per-role decision logic attached to a {@link BotController} during {@code IN_GAME}.
 */
public interface RoleBehavior {
    default void onStart(BotController ctx) {}

    void tick(BotController ctx);

    default void onStop(BotController ctx) {}
}
