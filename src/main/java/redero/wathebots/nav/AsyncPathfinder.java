package redero.wathebots.nav;

import net.minecraft.util.math.BlockPos;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * A* path search over a {@link TrainNavGrid}, run on two daemon worker threads so
 * the server thread never blocks. Workers only read the grid's immutable arrays —
 * no world access off-thread — and hand results back through a queue that
 * {@code BotRegistry.tick()} drains on the main thread.
 *
 * <p>Cost model: 1.0 per flat step, √2 diagonal, ×1.25 for dy=±1 (step/stair),
 * +1.5 entering a door cell, +0.35 next to furniture. Locked doors (non-empty key
 * name) are impassable unless the requesting bot carries the matching key or the
 * door mode lets bots open any door. Expansion cap keeps pathological searches
 * bounded; an exhausted search returns the best partial path.</p>
 *
 * <p>Staleness: every {@link #request} bumps a per-bot generation; a worker skips
 * jobs whose generation was superseded, and the controller double-checks the goal
 * when the result is applied.</p>
 */
public final class AsyncPathfinder {
    private static final int WORKERS = 2;
    private static final int MAX_EXPANSIONS = 9000;
    private static final double SQRT2 = Math.sqrt(2.0);
    private static final double DOOR_COST = 1.5;
    private static final double STEP_COST_MULT = 1.25;
    private static final double FURNITURE_PENALTY = 0.35;
    private static final int COST_SCALE = 100;

    /** 26-neighborhood: 8 horizontal dirs × dy ∈ {-1, 0, 1}, minus the zero vector */
    private static final int[][] DIRS = buildDirs();

    public record Job(UUID botId, long generation, TrainNavGrid grid,
                      BlockPos from, BlockPos to, Set<String> keys,
                      boolean doorsUnlockable, boolean allowRoof) {}

    public record PathResult(UUID botId, long generation, BlockPos goal,
                             List<BlockPos> path, boolean complete, long micros) {}

    public record Stats(long requests, long runs, long skippedStale, long avgMs, long maxMs) {}

    private static volatile boolean started;
    private static final LinkedBlockingQueue<Job> JOBS = new LinkedBlockingQueue<>();
    private static final ConcurrentLinkedQueue<PathResult> RESULTS = new ConcurrentLinkedQueue<>();
    private static final Map<UUID, Long> LATEST_GEN = new ConcurrentHashMap<>();
    private static final Set<UUID> IN_FLIGHT = ConcurrentHashMap.newKeySet();
    private static final AtomicLong GEN = new AtomicLong();
    private static final AtomicLong REQUESTS = new AtomicLong();
    private static final AtomicLong RUNS = new AtomicLong();
    private static final AtomicLong SKIPPED = new AtomicLong();
    private static final AtomicLong TOTAL_MICROS = new AtomicLong();
    private static final AtomicLong MAX_MICROS = new AtomicLong();

    private AsyncPathfinder() {}

    // ------------------------------------------------------------------ main-thread API

    /**
     * Queue an async search. {@code from}/{@code to} are snapped to the nearest
     * walkable cells first; a request that snaps to nothing (or to the same cell)
     * is skipped. Main thread only.
     *
     * @return the snapped goal cell the job will search for, or {@code null} when skipped
     */
    public static BlockPos request(UUID botId, TrainNavGrid grid, BlockPos from, BlockPos to,
                                   Collection<String> keyNames, boolean doorsUnlockable) {
        return request(botId, grid, from, to, keyNames, doorsUnlockable, false);
    }

    public static BlockPos request(UUID botId, TrainNavGrid grid, BlockPos from, BlockPos to,
                                   Collection<String> keyNames, boolean doorsUnlockable, boolean allowRoof) {
        ensureStarted();
        REQUESTS.incrementAndGet();
        BlockPos a = grid.nearestWalkable(from, 3);
        BlockPos b = grid.nearestWalkable(to, 3);
        if (a == null || b == null || a.equals(b)) return null;
        long gen = GEN.incrementAndGet();
        LATEST_GEN.put(botId, gen);
        IN_FLIGHT.add(botId);
        JOBS.add(new Job(botId, gen, grid, a, b, Set.copyOf(keyNames), doorsUnlockable, allowRoof));
        return b;
    }

    /** Poll one finished result (main thread). {@code null} when the queue is empty. */
    public static PathResult pollResult() {
        return RESULTS.poll();
    }

    /** Called by the drainer after a result was consumed or dropped. */
    public static void markDrained(UUID botId) {
        IN_FLIGHT.remove(botId);
    }

    public static boolean inFlight(UUID botId) {
        return IN_FLIGHT.contains(botId);
    }

    public static void cancel(UUID botId) {
        LATEST_GEN.remove(botId);
        IN_FLIGHT.remove(botId);
    }

    public static Stats stats() {
        long runs = Math.max(1, RUNS.get());
        return new Stats(REQUESTS.get(), RUNS.get(), SKIPPED.get(),
                TOTAL_MICROS.get() / runs / 1000, MAX_MICROS.get() / 1000);
    }

    // ------------------------------------------------------------------ workers

    private static synchronized void ensureStarted() {
        if (started) return;
        started = true;
        for (int i = 1; i <= WORKERS; i++) {
            Thread t = new Thread(AsyncPathfinder::workerLoop, "wathebots-nav-" + i);
            t.setDaemon(true);
            t.start();
        }
        LOGGER.info("[wathebots] pathfinder workers started ({})", WORKERS);
    }

    private static void workerLoop() {
        while (true) {
            Job job;
            try {
                job = JOBS.poll(400, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            if (job == null) continue;
            Long latest = LATEST_GEN.get(job.botId());
            if (latest == null || latest != job.generation()) {
                SKIPPED.incrementAndGet(); // superseded or cancelled while queued
                continue;
            }
            long t0 = System.nanoTime();
            try {
                PathResult result = search(job, t0);
                long micros = (System.nanoTime() - t0) / 1000;
                RUNS.incrementAndGet();
                TOTAL_MICROS.addAndGet(micros);
                MAX_MICROS.accumulateAndGet(micros, Math::max);
                RESULTS.add(result);
            } catch (Exception e) {
                LOGGER.warn("[wathebots] path search failed for {}", job.botId(), e);
            }
        }
    }
    // ------------------------------------------------------------------ A*

    private static PathResult search(Job job, long t0) {
        TrainNavGrid grid = job.grid();
        BlockPos from = job.from();
        BlockPos to = job.to();
        int startIdx = grid.index(from.getX(), from.getY(), from.getZ());
        int goalIdx = grid.index(to.getX(), to.getY(), to.getZ());

        HashMap<Integer, Integer> gScore = new HashMap<>();
        HashMap<Integer, Integer> cameFrom = new HashMap<>();
        HashSet<Integer> closed = new HashSet<>();
        PriorityQueue<int[]> open = new PriorityQueue<>(
                (a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[2], b[2]));

        gScore.put(startIdx, 0);
        int hStart = heuristic(grid, from, to);
        open.add(new int[]{hStart, startIdx, hStart});

        int expansions = 0;
        boolean complete = false;
        int bestIdx = startIdx;
        double bestDist = straightDist(from, to);

        while (!open.isEmpty()) {
            int[] cur = open.poll();
            int idx = cur[1];
            if (idx == goalIdx) {
                complete = true;
                break;
            }
            if (!closed.add(idx)) continue;
            if (++expansions > MAX_EXPANSIONS) break;

            BlockPos p = grid.posOf(idx);
            double d = straightDist(p, to);
            if (d < bestDist) {
                bestDist = d;
                bestIdx = idx;
            }

            int curG = gScore.getOrDefault(idx, Integer.MAX_VALUE);
            byte srcFlags = grid.flagsAt(p.getX(), p.getY(), p.getZ());

            for (int[] dir : DIRS) {
                int dx = dir[0], dy = dir[1], dz = dir[2];
                int nx = p.getX() + dx, ny = p.getY() + dy, nz = p.getZ() + dz;
                if (!grid.contains(nx, ny, nz)) continue;
                byte dstFlags = grid.flagsAt(nx, ny, nz);
                if ((dstFlags & (TrainNavGrid.F_WALKABLE | TrainNavGrid.F_DOOR)) == 0) continue;
                if ((dstFlags & TrainNavGrid.F_TRAIN_DOOR) != 0) continue; // crowbar-only exterior train door
                if (!job.allowRoof() && (dstFlags & TrainNavGrid.F_ROOF) != 0) continue;

                // locked-door gating (doors are portals; key name decides)
                if ((dstFlags & TrainNavGrid.F_DOOR) != 0) {
                    String keyName = grid.doorKeyName(nx, ny, nz);
                    if (keyName != null && !keyName.isEmpty()
                            && !job.doorsUnlockable() && !job.keys().contains(keyName)) {
                        continue;
                    }
                }

                // step rule: vertical moves need a step-like cell on one side
                if (dy != 0 && (srcFlags & TrainNavGrid.F_STEP) == 0
                        && (dstFlags & TrainNavGrid.F_STEP) == 0) {
                    continue;
                }

                // Item 3.1/3.2: edge-midpoint AABB sweep mask + strict no-corner-cutting on diagonals
                if ((dx != 0 || dz != 0) && !grid.canCrossHorizontal(p.getX(), p.getY(), p.getZ(), dx, dz)) {
                    continue;
                }
                if (dx != 0 && dz != 0) {
                    byte c1 = grid.flagsAt(p.getX() + dx, p.getY(), p.getZ());
                    byte c2 = grid.flagsAt(p.getX(), p.getY(), p.getZ() + dz);
                    if ((c1 & TrainNavGrid.F_WALKABLE) == 0 || (c2 & TrainNavGrid.F_WALKABLE) == 0) {
                        continue;
                    }
                    if ((c1 & (TrainNavGrid.F_DOOR | TrainNavGrid.F_CORRIDOR)) != 0
                            || (c2 & (TrainNavGrid.F_DOOR | TrainNavGrid.F_CORRIDOR)) != 0) {
                        continue;
                    }
                    if (dy != 0) {
                        byte d1 = grid.flagsAt(p.getX() + dx, ny, p.getZ());
                        byte d2 = grid.flagsAt(p.getX(), ny, p.getZ() + dz);
                        if ((d1 & TrainNavGrid.F_WALKABLE) == 0 || (d2 & TrainNavGrid.F_WALKABLE) == 0) {
                            continue;
                        }
                    }
                }

                double cost = (dx != 0 && dz != 0 ? SQRT2 : 1.0)
                        * (dy != 0 ? STEP_COST_MULT : 1.0);
                if ((dstFlags & TrainNavGrid.F_DOOR) != 0) cost += DOOR_COST;
                if ((dstFlags & TrainNavGrid.F_FURNITURE) != 0) cost += FURNITURE_PENALTY;

                int nIdx = grid.index(nx, ny, nz);
                if (closed.contains(nIdx)) continue;
                int ng = curG + (int) Math.round(cost * COST_SCALE);
                Integer old = gScore.get(nIdx);
                if (old != null && ng >= old) continue;
                gScore.put(nIdx, ng);
                cameFrom.put(nIdx, idx);
                int h = heuristic(grid, new BlockPos(nx, ny, nz), to);
                open.add(new int[]{ng + h, nIdx, h});
            }
        }

        // reconstruct: full path when the goal was popped, else best partial
        List<BlockPos> raw = new ArrayList<>();
        int node = complete ? goalIdx : bestIdx;
        int guard = 0;
        while (node != startIdx && cameFrom.containsKey(node) && guard++ < 100_000) {
            raw.add(grid.posOf(node));
            node = cameFrom.get(node);
        }
        raw.add(from);
        Collections.reverse(raw);

        return new PathResult(job.botId(), job.generation(), to, compress(raw), complete,
                (System.nanoTime() - t0) / 1000);
    }

    private static int heuristic(TrainNavGrid grid, BlockPos from, BlockPos to) {
        int dx = Math.abs(to.getX() - from.getX());
        int dy = Math.abs(to.getY() - from.getY());
        int dz = Math.abs(to.getZ() - from.getZ());
        int flat = Math.max(dx, dz) + (int) Math.round((SQRT2 - 1.0) * Math.min(dx, dz));
        return (flat + dy) * COST_SCALE;
    }

    private static double straightDist(BlockPos a, BlockPos b) {
        double dx = a.getX() - b.getX();
        double dy = a.getY() - b.getY();
        double dz = a.getZ() - b.getZ();
        return Math.sqrt(dx * dx + dy * dy + dz * dz);
    }

    /** drop collinear intermediate waypoints (direction changes and endpoints kept) */
    private static List<BlockPos> compress(List<BlockPos> pts) {
        if (pts.size() <= 2) return pts;
        List<BlockPos> out = new ArrayList<>();
        out.add(pts.get(0));
        for (int i = 1; i < pts.size() - 1; i++) {
            BlockPos a = pts.get(i - 1), b = pts.get(i), c = pts.get(i + 1);
            int abx = b.getX() - a.getX(), abz = b.getZ() - a.getZ();
            int bcx = c.getX() - b.getX(), bcz = c.getZ() - b.getZ();
            if (abx != bcx || abz != bcz) out.add(b);
        }
        out.add(pts.get(pts.size() - 1));
        return out;
    }

    private static int[][] buildDirs() {
        List<int[]> dirs = new ArrayList<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    if (dx == 0 && dz == 0 && dy == 0) continue;
                    dirs.add(new int[]{dx, dy, dz});
                }
            }
        }
        return dirs.toArray(new int[0][]);
    }
}
