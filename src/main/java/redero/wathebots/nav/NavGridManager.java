package redero.wathebots.nav;

import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Box;
import redero.wathebots.nav.TrainNavGrid.Stats;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Owns the current {@link TrainNavGrid}: rebuilt from WATHE's {@code playArea} on
 * every round start (the train template is re-cloned then), sampled incrementally
 * from {@code BotRegistry.tick()} in small time-budgeted passes while chunks load.
 */
public final class NavGridManager {
    /** sampling pass cadence + budget */
    private static final int PASS_INTERVAL_TICKS = 10;
    private static final long PASS_BUDGET_NANOS = 5_000_000L; // 5 ms

    private static TrainNavGrid grid;
    private static long lastPassTick = Long.MIN_VALUE / 4;
    private static int lastLoggedBucket = -1;

    private NavGridManager() {}

    public static TrainNavGrid get() {
        return grid;
    }

    /** called from WatheGameBridge on ON_FINISH_INITIALIZE — fresh template, fresh grid */
    public static void onRoundStart() {
        grid = null;
        lastPassTick = Long.MIN_VALUE / 4;
        lastLoggedBucket = -1;
        LOGGER.info("[wathebots] nav grid: round started, scheduling rebuild");
    }

    public static void invalidate() {
        grid = null;
        lastPassTick = Long.MIN_VALUE / 4;
        lastLoggedBucket = -1;
    }

    /** called every server tick from BotRegistry.tick() */
    public static void tick(MinecraftServer server) {
        ServerWorld world = server.getOverworld();
        if (grid == null) {
            Box playArea;
            try {
                playArea = MapVariablesWorldComponent.KEY.get(world).getPlayArea();
            } catch (Exception e) {
                return; // component not ready yet
            }
            grid = TrainNavGrid.create(playArea, world.getTime());
            if (grid == null) return;
            Stats s = grid.stats();
            LOGGER.info("[wathebots] nav grid created: {}×{}×{} cells over {} columns (playArea x {}..{}, z {}..{}, y {}..{})",
                    s.sx(), s.sy(), s.sz(), s.columnsTotal(),
                    s.minX(), s.minX() + s.sx() - 1, s.minZ(), s.minZ() + s.sz() - 1,
                    s.minY(), s.minY() + s.sy() - 1);
        }
        if (grid.isComplete()) return;
        long now = world.getTime();
        if (now - lastPassTick < PASS_INTERVAL_TICKS) return;
        lastPassTick = now;

        boolean complete = grid.buildPass(world, PASS_BUDGET_NANOS);
        int bucket = (int) (grid.progress() * 4.0);
        if (bucket != lastLoggedBucket || complete) {
            lastLoggedBucket = bucket;
            Stats s = grid.stats();
            LOGGER.info("[wathebots] nav grid {}% sampled — {} walkable, {} doors, {} corridors{}",
                    Math.round(grid.progress() * 100.0), s.walkable(), s.doors(), s.corridors(),
                    complete ? " — COMPLETE (" + s.buildMs() + " ms total)" : "");
        }
    }
}