package redero.wathebots.bot;

/**
 * Lifecycle phase of a bot, driven by WATHE's GameEvents.
 */
public enum BotPhase {
    /** spawned, standing around (lobby / ready area) */
    LOBBY,
    /** game initialized: has a role, playing */
    IN_GAME,
    /** game finalized/ended */
    ENDED
}