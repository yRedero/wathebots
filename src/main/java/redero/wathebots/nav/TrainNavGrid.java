package redero.wathebots.nav;

import dev.doctor4t.wathe.block.DoorPartBlock;
import dev.doctor4t.wathe.block_entity.DoorBlockEntity;
import net.minecraft.block.BlockState;
import net.minecraft.block.StairsBlock;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;
import net.minecraft.util.shape.VoxelShapes;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Incremental walkability snapshot of WATHE's {@code playArea} (the train interior).
 *
 * <p>The Harpy Express train is a static structure: WATHE clones it from a template
 * region into a fixed paste box at round start ("Train reset") and never moves it
 * during the round. But with simulation distance 8 the 370-block-long play area is
 * never fully loaded at once, so sampling is <b>incremental</b>: {@link #buildPass}
 * samples as many not-yet-loaded columns as fit into a small time budget and is
 * called again every ~10 ticks. Unsampled columns read as walls, so A* plans inside
 * the sampled frontier; as bots move and chunks load, the grid grows.</p>
 *
 * <p>All sampling happens on the server thread (block-state reads); the arrays and
 * the concurrent door-key map are then read lock-free by {@link AsyncPathfinder}
 * workers. Element-wise writes are atomic, so a worker may briefly see a stale flag
 * — harmless.</p>
 *
 * <p>Cell rules (feet position {@code (x, y, z)}):</p>
 * <ul>
 *   <li>{@link #F_WALKABLE}: body fits (feet cell empty <i>or</i> a standable partial
 *       block inside it, e.g. slab/carpet with top ≤ 0.65) and either the block below
 *       is a full-top or step-like support, or the cell itself holds that standable
 *       partial block.</li>
 *   <li>{@link #F_DOOR}: door cell — a portal node in A*, passability gated by key
 *       name / door mode, never by the open state at build time.</li>
 *   <li>Height changes: {@code dy = ±1} edges only when one of the two cells carries
 *       {@link #F_STEP}. Full-cube to full-cube height changes are walls — this keeps
 *       bots from pathing up onto bar counters and table tops.</li>
 *   <li>{@link #F_CORRIDOR}: solid-ish on two opposite sides (tight hallway).</li>
 *   <li>{@link #F_FURNITURE}: neighbouring column has collision — mild A* cost
 *       penalty so bots prefer aisle centres.</li>
 * </ul>
 */
public final class TrainNavGrid {
    public static final byte F_WALKABLE = 1;
    public static final byte F_DOOR = 2;
    public static final byte F_CORRIDOR = 4;
    public static final byte F_FURNITURE = 8;
    public static final byte F_STEP = 16;
    /** Exterior/roof/ladder cells (y above main interior deck): gated per-role in A*. */
    public static final byte F_ROOF = 32;
    /** Exterior crowbar-locked {@link dev.doctor4t.wathe.block.TrainDoorBlock}: never an A* portal or component bridge. */
    public static final byte F_TRAIN_DOOR = 64;

    private static final int MAX_HEIGHT = 18;
    private static final long MAX_CELLS = 600_000L;
    /**
     * Partial block inside the feet cell you can stand on (slab, carpet, plate, …).
     * Jumping is disabled server-side (redero), so only vanilla auto-step (~0.58)
     * height changes are climbable — keep this at/below that.
     */
    private static final double STANDABLE_MAX_Y = 0.6;
    /** support block below the feet that counts as step-like (same auto-step limit) */
    private static final double STEP_SUPPORT_MAX_Y = 0.6;

    /** 8 horizontal directions matching neighborMask bits 0..7 (N, NE, E, SE, S, SW, W, NW). */
    private static final int[][] HORIZ_DIRS = {
            {0, -1}, {1, -1}, {1, 0}, {1, 1}, {0, 1}, {-1, 1}, {-1, 0}, {-1, -1}
    };

    private final int minX, minY, minZ;
    private final int sx, sy, sz;
    private final byte[] cells;
    /** 8-bit horizontal edge-midpoint passability mask per cell (built on server thread). */
    private final byte[] neighborMasks;
    private volatile boolean masksReady;
    private final boolean[] sampledCols; // sx*sz, raster over (x, z)
    /** Verified exterior route from vestibule door → outside bar → ladder → roof edge → gangway → center strip. */
    public record RoofRoute(
            BlockPos insideStand,
            BlockPos doorPos,
            BlockPos outsideStand,
            BlockPos ladderBase,
            Direction towardWall,
            BlockPos roofEdge,
            BlockPos roofGangway,
            BlockPos roofCenter,
            int roofTargetY
    ) {}

    private final Map<Integer, String> doorKeys = new ConcurrentHashMap<>();
    /** Base positions of vertical ladders discovered during sampling (for roof climbs). */
    private final Set<BlockPos> ladderBases = ConcurrentHashMap.newKeySet();
    /** Exterior vestibule doors adjacent to roof ladders (never auto-opened by casual wandering). */
    private final Set<BlockPos> exteriorRoofDoors = ConcurrentHashMap.newKeySet();
    /** Dynamic wagon landmark anchors discovered during sampling (bar, dining, cabins, outside). */
    private final Set<BlockPos> barAnchors = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> diningAnchors = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> cabinAnchors = ConcurrentHashMap.newKeySet();
    private final Set<BlockPos> outsideAnchors = ConcurrentHashMap.newKeySet();
    /** Connected component id per cell (0 = unassigned/blocked, >0 = reachable island). */
    private volatile int[] components;
    private volatile int componentCount;

    private int cursor;
    private int sampledCount;
    private int walkableCount;
    private int doorCount;
    private int corridorCount;
    private final long createdTick;
    private long buildNanos;

    private TrainNavGrid(int minX, int minY, int minZ, int sx, int sy, int sz,
                         byte[] cells, boolean[] sampledCols, long createdTick) {
        this.minX = minX; this.minY = minY; this.minZ = minZ;
        this.sx = sx; this.sy = sy; this.sz = sz;
        this.cells = cells;
        this.neighborMasks = new byte[cells.length];
        this.sampledCols = sampledCols;
        this.createdTick = createdTick;
    }

    /** Allocate a grid for the play area. Pure bounds math, no world reads. */
    public static TrainNavGrid create(Box playArea, long nowTick) {
        if (playArea == null) return null;
        int bx0 = (int) Math.floor(playArea.minX);
        int bx1 = (int) Math.floor(playArea.maxX);
        int bz0 = (int) Math.floor(playArea.minZ);
        int bz1 = (int) Math.floor(playArea.maxZ);
        int by0 = (int) Math.floor(playArea.minY);
        int by1 = (int) Math.floor(playArea.maxY);
        if (bx1 < bx0 || bz1 < bz0 || by1 < by0) return null;
        if (by1 - by0 + 1 > MAX_HEIGHT) by1 = by0 + MAX_HEIGHT - 1;

        int gx = bx1 - bx0 + 1;
        int gy = by1 - by0 + 1;
        int gz = bz1 - bz0 + 1;
        if (gx < 2 || gy < 2 || gz < 2) return null;
        long volume = (long) gx * gy * gz;
        if (volume > MAX_CELLS) return null;

        return new TrainNavGrid(bx0, by0, bz0, gx, gy, gz,
                new byte[(int) volume], new boolean[gx * gz], nowTick);
    }

    // ------------------------------------------------------------------ incremental sampling

    public boolean isComplete() {
        return sampledCount >= sampledCols.length;
    }

    public double progress() {
        return sampledCols.length == 0 ? 1.0 : (double) sampledCount / sampledCols.length;
    }

    /**
     * Sample not-yet-sampled columns until the time budget (nanos) runs out or
     * everything is done. Server thread only.
     *
     * @return {@code true} when the grid is now complete
     */
    public boolean buildPass(ServerWorld world, long budgetNanos) {
        long t0 = System.nanoTime();
        while (cursor < sampledCols.length) {
            int colIdx = cursor++;
            if (sampledCols[colIdx]) continue;
            int x = minX + colIdx / sz;
            int z = minZ + colIdx % sz;
            if (!world.isChunkLoaded(new BlockPos(x, minY, z))) continue; // picked up on a later pass
            sampledCols[colIdx] = true;
            sampledCount++;
            sampleColumn(world, x, z);
            if (!isComplete() && System.nanoTime() - t0 > budgetNanos) {
                cursor = 0; // rewind: columns skipped for unloaded chunks must be retried
                return false;
            }
        }
        cursor = 0; // full sweep done (or nothing left to sample) — rescan for late-loading chunks
        buildNanos += System.nanoTime() - t0;
        boolean done = isComplete();
        if (done && components == null) {
            computeNeighborMasks(world);
            computeComponents();
            indexExteriorRoofDoors(world);
        }
        return done;
    }

    /**
     * Flood-fill walkable/door cells into connected components using the same step rules
     * as {@link AsyncPathfinder} (26-neighbor, {@code dy!=0} only via {@link #F_STEP}).
     * Runs once after the grid completes (< 1 ms for ~2k walkable cells).
     */
    /**
     * Build the 8-bit horizontal passability mask per walkable/door cell (Item 3.1):
     * sweeps a 0.6x1.8 player AABB across each edge midpoint at both foot levels so thin
     * walls, railings, and diagonal corners cannot be clipped through. Server thread only.
     */
    private void computeNeighborMasks(ServerWorld world) {
        for (int idx = 0; idx < cells.length; idx++) {
            byte srcFlags = cells[idx];
            if ((srcFlags & (F_WALKABLE | F_DOOR)) == 0) continue;
            if ((srcFlags & F_TRAIN_DOOR) != 0) continue;
            BlockPos p = posOf(idx);
            int x = p.getX(), y = p.getY(), z = p.getZ();
            int mask = 0;
            for (int bit = 0; bit < 8; bit++) {
                int dx = HORIZ_DIRS[bit][0];
                int dz = HORIZ_DIRS[bit][1];
                boolean diag = (dx != 0 && dz != 0);
                if (diag) {
                    byte f1 = flagsAt(x + dx, y, z);
                    byte f2 = flagsAt(x, y, z + dz);
                    if ((f1 & F_WALKABLE) == 0 || (f2 & F_WALKABLE) == 0) continue;
                    if ((f1 & (F_DOOR | F_CORRIDOR)) != 0 || (f2 & (F_DOOR | F_CORRIDOR)) != 0) continue;
                }
                boolean passable = false;
                for (int dy = -1; dy <= 1; dy++) {
                    int nx = x + dx, ny = y + dy, nz = z + dz;
                    if (!contains(nx, ny, nz)) continue;
                    byte dstFlags = cells[index(nx, ny, nz)];
                    if ((dstFlags & (F_WALKABLE | F_DOOR)) == 0) continue;
                    if ((dstFlags & F_TRAIN_DOOR) != 0) continue;
                    if (dy != 0 && (srcFlags & F_STEP) == 0 && (dstFlags & F_STEP) == 0) continue;
                    if (!diag && ((srcFlags & F_DOOR) != 0 || (dstFlags & F_DOOR) != 0)) {
                        passable = true;
                        break;
                    }
                    if (isEdgeMidpointClear(world, x, y, z, nx, ny, nz)) {
                        passable = true;
                        break;
                    }
                }
                if (passable) mask |= (1 << bit);
            }
            neighborMasks[idx] = (byte) mask;
        }
        this.masksReady = true;
    }

    /** Sweep a 0.6x1.8 player AABB at the midpoint between (x,y,z) and (nx,ny,nz) at both foot levels. */
    private static boolean isEdgeMidpointClear(ServerWorld world, int x, int y, int z, int nx, int ny, int nz) {
        double mx = (x + nx) * 0.5 + 0.5;
        double mz = (z + nz) * 0.5 + 0.5;
        int minFootY = Math.min(y, ny);
        int maxFootY = Math.max(y, ny);
        for (int fy = minFootY; fy <= maxFootY; fy++) {
            // Player hitbox (0.58 wide, 1.75 tall) raised 0.52 off floor (below vanilla 0.60 auto-step;
            // jumping is disabled in WATHE) so carpets, slabs, and vestibule door sills don't sever train cars.
            Box box = new Box(mx - 0.29, fy + 0.52, mz - 0.29, mx + 0.29, fy + 1.80, mz + 0.29);
            int bx0 = (int) Math.floor(box.minX);
            int bx1 = (int) Math.floor(box.maxX);
            int by0 = (int) Math.floor(box.minY);
            int by1 = (int) Math.floor(box.maxY);
            int bz0 = (int) Math.floor(box.minZ);
            int bz1 = (int) Math.floor(box.maxZ);
            for (int bx = bx0; bx <= bx1; bx++) {
                for (int by = by0; by <= by1; by++) {
                    for (int bz = bz0; bz <= bz1; bz++) {
                        BlockPos bp = new BlockPos(bx, by, bz);
                        if (!world.isChunkLoaded(bp)) continue;
                        BlockState st = world.getBlockState(bp);
                        if (st.getBlock() instanceof DoorPartBlock) continue;
                        VoxelShape shape = st.getCollisionShape(world, bp);
                        if (shape.isEmpty()) continue;
                        Box localBox = box.offset(-bx, -by, -bz);
                        if (intersects(shape, localBox)) return false;
                    }
                }
            }
        }
        return true;
    }

    public static int neighborBit(int dx, int dz) {
        if (dx == 0 && dz == -1) return 0;
        if (dx == 1 && dz == -1) return 1;
        if (dx == 1 && dz == 0) return 2;
        if (dx == 1 && dz == 1) return 3;
        if (dx == 0 && dz == 1) return 4;
        if (dx == -1 && dz == 1) return 5;
        if (dx == -1 && dz == 0) return 6;
        if (dx == -1 && dz == -1) return 7;
        return -1;
    }

    /** 8-bit horizontal edge passability mask (N, NE, E, SE, S, SW, W, NW) at cell (x,y,z). */
    public byte neighborMask(int x, int y, int z) {
        if (!contains(x, y, z)) return 0;
        return neighborMasks[index(x, y, z)];
    }

    /** True if horizontal crossing (dx, dz) from (x, y, z) passed the edge-midpoint AABB sweep. */
    public boolean canCrossHorizontal(int x, int y, int z, int dx, int dz) {
        if (!masksReady) return true;
        int bit = neighborBit(dx, dz);
        if (bit < 0) return true;
        return (neighborMask(x, y, z) & (1 << bit)) != 0;
    }

    /** True when {@code pos} sits in the roof band (Item 6.1: F_ROOF or y >= minY + 8). */
    public boolean isOnRoof(BlockPos pos) {
        if (pos == null) return false;
        return (flagsAt(pos.getX(), pos.getY(), pos.getZ()) & F_ROOF) != 0 || pos.getY() >= minY + 8;
    }

    /**
     * True when {@code pos} is a suspicious killer exterior spot (roof or narrow exterior ledge/ladder),
     * while explicitly excluding legitimate civilian flatcar/fresh-air cells ({@code outsideAnchors}).
     */
    public boolean isSuspiciousExterior(BlockPos pos) {
        if (pos == null) return false;
        if (isOnRoof(pos)) return true;
        // Legit flatcar / open exterior walkway cells are F_WALKABLE (not F_ROOF) and sky-visible
        if ((flagsAt(pos.getX(), pos.getY(), pos.getZ()) & F_WALKABLE) != 0
                && outsideAnchors.contains(pos)) {
            return false;
        }
        // Check if standing on/beside a roof-route exterior ladder/gold ledge (outside the jammed vestibule door)
        for (BlockPos ladder : ladderBases) {
            if (Math.abs(pos.getY() - ladder.getY()) <= 3
                    && Math.abs(pos.getX() - ladder.getX()) <= 2
                    && Math.abs(pos.getZ() - ladder.getZ()) <= 1) {
                // Exclude interior vestibule cells (already F_WALKABLE inside the train)
                if ((flagsAt(pos.getX(), pos.getY(), pos.getZ()) & F_WALKABLE) == 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private void computeComponents() {
        int[] comp = new int[cells.length];
        int nextId = 0;
        int[] queue = new int[Math.max(16, walkableCount + doorCount)];
        for (int idx = 0; idx < cells.length; idx++) {
            if (comp[idx] != 0) continue;
            if ((cells[idx] & (F_WALKABLE | F_DOOR)) == 0) continue;
            if ((cells[idx] & F_TRAIN_DOOR) != 0) continue;
            nextId++;
            int head = 0, tail = 0;
            comp[idx] = nextId;
            queue[tail++] = idx;
            while (head < tail) {
                int cur = queue[head++];
                BlockPos p = posOf(cur);
                byte srcFlags = cells[cur];
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dy = -1; dy <= 1; dy++) {
                        for (int dz = -1; dz <= 1; dz++) {
                            if (dx == 0 && dy == 0 && dz == 0) continue;
                            int nx = p.getX() + dx, ny = p.getY() + dy, nz = p.getZ() + dz;
                            if (!contains(nx, ny, nz)) continue;
                            int nIdx = index(nx, ny, nz);
                            if (comp[nIdx] != 0) continue;
                            byte dstFlags = cells[nIdx];
                            if ((dstFlags & (F_WALKABLE | F_DOOR)) == 0) continue;
                            if ((dstFlags & F_TRAIN_DOOR) != 0) continue;
                            if (dy != 0 && (srcFlags & F_STEP) == 0 && (dstFlags & F_STEP) == 0) continue;
                            if (dx != 0 || dz != 0) {
                                if (!canCrossHorizontal(p.getX(), p.getY(), p.getZ(), dx, dz)) continue;
                            }
                            if (dx != 0 && dz != 0) {
                                byte f1 = flagsAt(p.getX() + dx, p.getY(), p.getZ());
                                byte f2 = flagsAt(p.getX(), p.getY(), p.getZ() + dz);
                                if ((f1 & F_WALKABLE) == 0 || (f2 & F_WALKABLE) == 0) continue;
                                if ((f1 & (F_DOOR | F_CORRIDOR)) != 0 || (f2 & (F_DOOR | F_CORRIDOR)) != 0) continue;
                                if (dy != 0) {
                                    byte d1 = flagsAt(p.getX() + dx, ny, p.getZ());
                                    byte d2 = flagsAt(p.getX(), ny, p.getZ() + dz);
                                    if ((d1 & F_WALKABLE) == 0 || (d2 & F_WALKABLE) == 0) continue;
                                }
                            }
                            comp[nIdx] = nextId;
                            if (tail < queue.length) queue[tail++] = nIdx;
                        }
                    }
                }
            }
        }
        this.componentCount = nextId;
        this.components = comp;
    }

    /** Connected component id at {@code pos}, or 0 if not computed/walkable. */
    public int componentAt(BlockPos pos) {
        int[] comp = this.components;
        if (comp == null) return 0;
        if (!contains(pos.getX(), pos.getY(), pos.getZ())) return 0;
        return comp[index(pos.getX(), pos.getY(), pos.getZ())];
    }

    public int componentCount() {
        return componentCount;
    }

    /**
     * Pick a guaranteed-reachable walkable cell in the same connected component as
     * {@code from}, preferring cells at least {@code minDist} blocks away (and up to
     * {@code maxDist}). Returns {@code null} if components aren't ready yet.
     */
    public BlockPos randomReachableFrom(BlockPos from, double minDist, double maxDist, java.util.Random random) {
        return randomReachableFrom(from, minDist, maxDist, false, random);
    }

    public BlockPos randomReachableFrom(BlockPos from, double minDist, double maxDist,
                                        boolean allowRoof, java.util.Random random) {
        int[] comp = this.components;
        if (comp == null) return null;
        BlockPos start = nearestWalkable(from, 3);
        if (start == null) return null;
        int myComp = comp[index(start.getX(), start.getY(), start.getZ())];
        if (myComp == 0) return null;

        double minSq = minDist * minDist;
        double maxSq = maxDist * maxDist;
        BlockPos best = null;
        int seenInRange = 0;
        BlockPos anyBest = null;
        int seenAny = 0;
        for (int idx = 0; idx < cells.length; idx++) {
            if (comp[idx] != myComp) continue;
            if ((cells[idx] & F_WALKABLE) == 0) continue; // prefer floor cells, not stopping inside doorways
            if (!allowRoof && (cells[idx] & F_ROOF) != 0) continue;
            BlockPos p = posOf(idx);
            double dSq = p.getSquaredDistance(start);
            if (dSq >= minSq && dSq <= maxSq) {
                seenInRange++;
                if (random.nextInt(seenInRange) == 0) best = p;
            } else if (dSq >= 9.0) {
                seenAny++;
                if (random.nextInt(seenAny) == 0) anyBest = p;
            }
        }
        return best != null ? best : anyBest;
    }

    /**
     * Pick a reachable open social-wagon/cabin cell (explicitly excluding narrow
     * {@link #F_CORRIDOR} and {@link #F_DOOR} cells), falling back to {@link #randomReachableFrom}.
     */
    public BlockPos randomSocialSpotFrom(BlockPos from, double minDist, double maxDist,
                                         boolean allowRoof, java.util.Random random) {
        int[] comp = this.components;
        if (comp == null) return null;
        BlockPos start = nearestWalkable(from, 3);
        if (start == null) return null;
        int myComp = comp[index(start.getX(), start.getY(), start.getZ())];
        if (myComp == 0) return null;

        double minSq = minDist * minDist;
        double maxSq = maxDist * maxDist;
        BlockPos best = null;
        int seen = 0;
        for (int idx = 0; idx < cells.length; idx++) {
            if (comp[idx] != myComp) continue;
            byte f = cells[idx];
            if ((f & F_WALKABLE) == 0) continue;
            if ((f & (F_CORRIDOR | F_DOOR)) != 0) continue; // stay out of hallways/doorways
            if (!allowRoof && (f & F_ROOF) != 0) continue;
            BlockPos p = posOf(idx);
            double dSq = p.getSquaredDistance(start);
            if (dSq >= minSq && dSq <= maxSq) {
                seen++;
                if (random.nextInt(seen) == 0) best = p;
            }
        }
        return best != null ? best : randomReachableFrom(from, minDist, maxDist, allowRoof, random);
    }

    /**
     * Find a reachable cell where the sky is visible (e.g. cargo flatcar / open deck)
     * so bots can fulfill WATHE's {@code OUTSIDE} ("get some fresh air") mood task.
     */
    public BlockPos findSkyVisibleReachable(ServerWorld world, BlockPos from, boolean allowRoof, java.util.Random random) {
        int[] comp = this.components;
        if (comp == null) return null;
        BlockPos start = nearestWalkable(from, 3);
        if (start == null) return null;
        int myComp = comp[index(start.getX(), start.getY(), start.getZ())];
        if (myComp == 0) return null;

        BlockPos best = null;
        int seen = 0;
        for (int idx = 0; idx < cells.length; idx++) {
            if (comp[idx] != myComp) continue;
            byte f = cells[idx];
            if ((f & F_WALKABLE) == 0) continue;
            if (!allowRoof && (f & F_ROOF) != 0) continue;
            BlockPos p = posOf(idx);
            if (!world.isChunkLoaded(p)) continue;
            if (world.isSkyVisible(p)) {
                seen++;
                if (random.nextInt(seen) == 0) best = p;
            }
        }
        return best;
    }

    /**
     * Find the nearest {@link #F_ROOF} cell reachable in the same connected component
     * as {@code from} (via ladders/stairs). Falls back to the nearest exterior vestibule
     * door ({@code z=-539/-533} style side door) when no roof path is open yet.
     */
    /**
     * Find the nearest complete exterior route (inside door → outside platform →
     * stainless-steel ladder → roof) reachable from {@code from}.
     */
    public RoofRoute findNearestRoofRoute(ServerWorld world, BlockPos from) {
        BlockPos start = nearestWalkable(from, 3);
        int myComp = start != null ? componentAt(start) : 0;

        RoofRoute best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (BlockPos ladder : ladderBases) {
            Direction towardWall = null;
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos behind = ladder.offset(d);
                if (!world.getBlockState(behind).getCollisionShape(world, behind).isEmpty()) {
                    towardWall = d;
                    break;
                }
            }
            if (towardWall == null) continue;

            BlockPos doorPos = null;
            Direction left = towardWall.rotateYCounterclockwise();
            Direction right = towardWall.rotateYClockwise();
            for (Direction side : new Direction[]{left, right}) {
                BlockPos candidate = ladder.offset(side).offset(towardWall);
                if (isDoor(candidate.getX(), candidate.getY(), candidate.getZ())) {
                    doorPos = candidate;
                    break;
                }
            }
            if (doorPos == null) continue;

            BlockPos outsideStand = doorPos.offset(towardWall.getOpposite());
            BlockPos insideStand = doorPos.offset(towardWall);

            if (myComp != 0 && components != null) {
                int doorComp = componentAt(doorPos);
                int inComp = componentAt(insideStand);
                if (doorComp != myComp && inComp != myComp) continue;
            }

            int topY = ladder.getY();
            while (topY < minY + sy - 1
                    && world.getBlockState(new BlockPos(ladder.getX(), topY + 1, ladder.getZ())).getBlock() instanceof net.minecraft.block.LadderBlock) {
                topY++;
            }
            int roofTargetY = topY + 2;
            BlockPos roofEdge = new BlockPos(ladder.getX(), roofTargetY, ladder.getZ()).offset(towardWall, 1);
            // Walk across the clear gangway x (same x as door) into the wide center strip (avoiding iron_trapdoor + stainless_steel_branch!)
            BlockPos roofGangway = new BlockPos(doorPos.getX(), roofTargetY, doorPos.getZ());
            BlockPos roofCenter = new BlockPos(doorPos.getX(), roofTargetY, doorPos.getZ()).offset(towardWall, 3);
            if (contains(roofCenter.getX(), roofCenter.getY(), roofCenter.getZ())
                    && !isWalkable(roofCenter.getX(), roofCenter.getY(), roofCenter.getZ())) {
                for (int dy : new int[]{1, -1}) {
                    BlockPos alt = roofCenter.up(dy);
                    if (contains(alt.getX(), alt.getY(), alt.getZ()) && isWalkable(alt.getX(), alt.getY(), alt.getZ())) {
                        roofCenter = alt;
                        break;
                    }
                }
            }

            double dSq = doorPos.getSquaredDistance(from);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = new RoofRoute(insideStand, doorPos, outsideStand, ladder, towardWall,
                        roofEdge, roofGangway, roofCenter, roofTargetY);
            }
        }
        return best;
    }

    public List<BlockPos> ladderBases() {
        return List.copyOf(ladderBases);
    }

    /** True if {@code pos} (lower or upper half) is an exterior vestibule door leading to an outside ledge/ladder. */
    public boolean isExteriorRoofDoor(BlockPos pos) {
        if (pos == null) return false;
        return exteriorRoofDoors.contains(pos) || exteriorRoofDoors.contains(pos.down());
    }

    private void indexExteriorRoofDoors(ServerWorld world) {
        for (BlockPos ladder : ladderBases) {
            Direction towardWall = null;
            for (Direction d : Direction.Type.HORIZONTAL) {
                BlockPos behind = ladder.offset(d);
                if (!world.getBlockState(behind).getCollisionShape(world, behind).isEmpty()) {
                    towardWall = d;
                    break;
                }
            }
            if (towardWall == null) continue;
            Direction left = towardWall.rotateYCounterclockwise();
            Direction right = towardWall.rotateYClockwise();
            for (Direction side : new Direction[]{left, right}) {
                BlockPos candidate = ladder.offset(side).offset(towardWall);
                if (isDoor(candidate.getX(), candidate.getY(), candidate.getZ())) {
                    exteriorRoofDoors.add(candidate.toImmutable());
                    exteriorRoofDoors.add(candidate.up().toImmutable());
                }
            }
        }
    }

    /** Coarse longitudinal train section ("front", "middle", "rear") from grid X bounds. */
    public String describeCarSection(BlockPos pos) {
        if (pos == null || sx < 24) return "";
        double frac = (pos.getX() - minX) / (double) Math.max(1, sx);
        if (frac < 0.33) return "rear";
        if (frac > 0.67) return "front";
        return "middle";
    }

    /** Describe which wagon/zone {@code pos} is in (passed as grounded location context to speech/LLM). */
    public String describeArea(BlockPos pos) {
        if (pos == null) return "the train";
        if (isOnRoof(pos) || pos.getY() >= minY + 8) {
            return pos.getY() >= minY + 5 ? "the roof" : "the outside ledge";
        }
        if (isSuspiciousExterior(pos)) {
            return "the outside ledge";
        }
        double bestSq = 16.0 * 16.0;
        String best = null;
        for (BlockPos p : barAnchors) {
            double d = p.getSquaredDistance(pos);
            if (d < bestSq) { bestSq = d; best = "bar"; }
        }
        for (BlockPos p : diningAnchors) {
            double d = p.getSquaredDistance(pos);
            if (d < bestSq) { bestSq = d; best = "dining"; }
        }
        for (BlockPos p : cabinAnchors) {
            double d = p.getSquaredDistance(pos);
            if (d < bestSq) { bestSq = d; best = "cabins"; }
        }
        for (BlockPos p : outsideAnchors) {
            double d = p.getSquaredDistance(pos);
            if (d < bestSq) { bestSq = d; best = "outside"; }
        }
        if ("bar".equals(best)) return "the bar car";
        if ("dining".equals(best)) return "the dining car";
        if ("outside".equals(best)) return "the open deck";
        if ("cabins".equals(best)) {
            boolean inHall = (flagsAt(pos.getX(), pos.getY(), pos.getZ()) & F_CORRIDOR) != 0;
            return inHall ? "the cabin hallway" : "the cabins";
        }
        String section = describeCarSection(pos);
        return section.isEmpty() ? "the corridor" : "the " + section + " corridor";
    }

    /**
     * Resolve a spoken wagon landmark name ({@code bar}, {@code dining}, {@code cabins},
     * {@code outside}, {@code front}, {@code back}) into a reachable walkable cell from {@code from}.
     */
    public BlockPos findLandmarkFrom(String rawTag, BlockPos from, boolean allowRoof) {
        if (rawTag == null || rawTag.isBlank()) return null;
        String tag = rawTag.trim().toLowerCase(Locale.ROOT);
        BlockPos start = nearestWalkable(from, 3);
        int myComp = start != null ? componentAt(start) : 0;

        if (tag.contains("front") || tag.contains("engine") || tag.contains("head")) {
            return findExtremeReachable(myComp, allowRoof, true);
        }
        if (tag.contains("back") || tag.contains("rear") || tag.contains("tail") || tag.contains("caboose")) {
            return findExtremeReachable(myComp, allowRoof, false);
        }

        Set<BlockPos> anchors;
        if (tag.contains("bar") || tag.contains("drink")) {
            anchors = barAnchors;
        } else if (tag.contains("din") || tag.contains("lounge") || tag.contains("food") || tag.contains("restaurant")) {
            anchors = diningAnchors.isEmpty() ? barAnchors : diningAnchors;
        } else if (tag.contains("cabin") || tag.contains("room") || tag.contains("bed") || tag.contains("sleep")) {
            anchors = cabinAnchors;
        } else if (tag.contains("out") || tag.contains("air") || tag.contains("cargo") || tag.contains("flat")) {
            anchors = outsideAnchors;
        } else {
            return null;
        }
        if (anchors.isEmpty()) return null;

        // Pick a reachable walkable cell near the anchor cluster (preferring another car if we're already right on one)
        BlockPos best = null;
        double bestScore = Double.MAX_VALUE;
        for (BlockPos anchor : anchors) {
            BlockPos snap = nearestWalkable(anchor, 4);
            if (snap == null) continue;
            if (!allowRoof && (flagsAt(snap.getX(), snap.getY(), snap.getZ()) & F_ROOF) != 0) continue;
            if (myComp != 0 && componentAt(snap) != myComp) continue;
            double d = Math.sqrt(snap.getSquaredDistance(from));
            // Prefer moving at least 6 blocks if possible so "check the other cabin/bar" actually travels
            double score = d < 4.0 ? d + 40.0 : d;
            if (score < bestScore) {
                bestScore = score;
                best = snap;
            }
        }
        return best;
    }

    private BlockPos findExtremeReachable(int myComp, boolean allowRoof, boolean wantMaxX) {
        BlockPos best = null;
        int bestX = wantMaxX ? Integer.MIN_VALUE : Integer.MAX_VALUE;
        for (int idx = 0; idx < cells.length; idx++) {
            byte f = cells[idx];
            if ((f & F_WALKABLE) == 0) continue;
            if (!allowRoof && (f & F_ROOF) != 0) continue;
            if (myComp != 0 && components != null && components[idx] != myComp) continue;
            BlockPos p = posOf(idx);
            if (wantMaxX ? p.getX() > bestX : p.getX() < bestX) {
                bestX = p.getX();
                best = p;
            }
        }
        return best;
    }

    public BlockPos nearestRoofFrom(BlockPos from) {
        BlockPos start = nearestWalkable(from, 3);
        int myComp = start != null ? componentAt(start) : 0;

        BlockPos bestReachable = null;
        double bestReachableSq = Double.MAX_VALUE;
        BlockPos bestDoor = null;
        double bestDoorSq = Double.MAX_VALUE;

        for (int idx = 0; idx < cells.length; idx++) {
            byte f = cells[idx];
            BlockPos p = posOf(idx);
            double dSq = p.getSquaredDistance(from);
            if ((f & F_WALKABLE) != 0 && (f & F_ROOF) != 0) {
                if (myComp != 0 && components != null && components[idx] == myComp && dSq < bestReachableSq) {
                    bestReachableSq = dSq;
                    bestReachable = p;
                }
            } else if ((f & F_DOOR) != 0 && myComp != 0 && components != null && components[idx] == myComp) {
                // Prefer exterior vestibule side doors (where ladders sit)
                if (p.getZ() <= minZ + 12 || p.getZ() >= minZ + sz - 13) {
                    if (dSq < bestDoorSq) {
                        bestDoorSq = dSq;
                        bestDoor = p;
                    }
                }
            }
        }
        return bestReachable != null ? bestReachable : bestDoor;
    }

    private void sampleColumn(ServerWorld world, int x, int z) {
        for (int y = minY; y < minY + sy; y++) {
            BlockPos feet = new BlockPos(x, y, z);
            BlockState state = world.getBlockState(feet);
            int idx = index(x, y, z);

            if (state.getBlock() instanceof dev.doctor4t.wathe.block.BarBlock
                    || state.getBlock() instanceof dev.doctor4t.wathe.block.BarStoolBlock
                    || state.getBlock() instanceof dev.doctor4t.wathe.block.DrinkTrayBlock) {
                barAnchors.add(feet.toImmutable());
            } else if (state.getBlock() instanceof dev.doctor4t.wathe.block.FoodPlatterBlock
                    || state.getBlock() instanceof dev.doctor4t.wathe.block.LoungeCouch) {
                diningAnchors.add(feet.toImmutable());
            } else if (state.getBlock() instanceof dev.doctor4t.wathe.block.TrimmedBedBlock) {
                cabinAnchors.add(feet.toImmutable());
            }

            if (state.getBlock() instanceof net.minecraft.block.LadderBlock) {
                BlockState below = world.getBlockState(feet.down());
                if (!(below.getBlock() instanceof net.minecraft.block.LadderBlock)) {
                    ladderBases.add(feet.toImmutable());
                }
            }

            if (state.getBlock() instanceof DoorPartBlock) {
                boolean trainDoor = state.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock;
                cells[idx] |= trainDoor ? (byte) (F_DOOR | F_TRAIN_DOOR) : F_DOOR;
                if (trainDoor) {
                    exteriorRoofDoors.add(feet.toImmutable());
                }
                doorCount++;
                if (!doorKeys.containsKey(idx)) {
                    // the block entity sits on the lower half of a double-tall door
                    DoorBlockEntity be = world.getBlockEntity(feet) instanceof DoorBlockEntity d
                            ? d
                            : world.getBlockEntity(feet.down()) instanceof DoorBlockEntity u ? u : null;
                    String keyName = be != null && be.getKeyName() != null ? be.getKeyName() : "";
                    doorKeys.put(idx, keyName);
                }
                continue; // doors are portals; open/closed state is irrelevant here
            }

            BlockPos headPos = feet.up();
            VoxelShape headShape = world.getBlockState(headPos).getCollisionShape(world, headPos);
            VoxelShape feetShape = state.getCollisionShape(world, feet);
            boolean standPartial = !feetShape.isEmpty()
                    && feetShape.getBoundingBox().maxY <= STANDABLE_MAX_Y;
            if (!feetShape.isEmpty() && !standPartial) {
                // Allow thin side-lining panels (e.g. ebony_panel) when a 0.6-wide player hitbox still fits
                if (!fitsPlayerBox(feetShape, headShape)) continue;
            } else if (!headShape.isEmpty() && !fitsPlayerBox(VoxelShapes.empty(), headShape)) {
                continue;
            }

            boolean stepSupport;
            if (standPartial) {
                stepSupport = true; // standing on a partial block inside this cell
            } else {
                BlockPos belowPos = feet.down();
                BlockState below = world.getBlockState(belowPos);
                if (below.isSideSolidFullSquare(world, belowPos, Direction.UP)) {
                    stepSupport = false;
                } else {
                    stepSupport = isStepLike(world, belowPos, below);
                    if (!stepSupport) continue; // floating over a pit / nothing below
                }
            }

            byte flags = F_WALKABLE;
            if (stepSupport) flags |= F_STEP;
            if (y >= minY + 9) flags |= F_ROOF; // roof/upper exterior band (e.g. y>=127 when playArea minY=118)
            if (isCorridor(world, x, y, z)) {
                flags |= F_CORRIDOR;
                corridorCount++;
            }
            if (hasFurnitureNeighbour(world, x, y, z)) flags |= F_FURNITURE;
            cells[idx] = flags;
            walkableCount++;
            if ((flags & F_ROOF) == 0 && world.isSkyVisible(feet.up())) {
                outsideAnchors.add(feet.toImmutable());
            }
        }
    }
    // ------------------------------------------------------------------ sampling helpers

    private static boolean isStepLike(ServerWorld world, BlockPos pos, BlockState state) {
        if (state.getBlock() instanceof StairsBlock) return true;
        VoxelShape shape = state.getCollisionShape(world, pos);
        if (shape.isEmpty()) return false;
        double maxY = shape.getBoundingBox().maxY;
        return maxY > 0 && maxY <= STEP_SUPPORT_MAX_Y;
    }

    /**
     * Check whether a vanilla player hitbox (0.6×1.8) fits anywhere horizontally inside
     * the cell without intersecting thin side panels or ledges (offsets tested: center + ±0.18).
     */
    public static boolean fitsPlayerInCell(VoxelShape feetShape, VoxelShape headShape) {
        return fitsPlayerBox(feetShape, headShape);
    }

    private static boolean fitsPlayerBox(VoxelShape feetShape, VoxelShape headShape) {
        double half = 0.29;
        double[] offsets = {0.0, -0.18, 0.18};
        for (double ox : offsets) {
            for (double oz : offsets) {
                Box feetBox = new Box(0.5 + ox - half, 0.05, 0.5 + oz - half,
                        0.5 + ox + half, 0.99, 0.5 + oz + half);
                Box headBox = new Box(0.5 + ox - half, 0.01, 0.5 + oz - half,
                        0.5 + ox + half, 0.80, 0.5 + oz + half);
                if (!intersects(feetShape, feetBox) && !intersects(headShape, headBox)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean intersects(VoxelShape shape, Box box) {
        if (shape.isEmpty()) return false;
        for (Box part : shape.getBoundingBoxes()) {
            if (part.intersects(box)) return true;
        }
        return false;
    }

    /** tight hallway: solid-ish collision on two opposite sides */
    private static boolean isCorridor(ServerWorld world, int x, int y, int z) {
        boolean west = sideBlocked(world, x - 1, y, z);
        boolean east = sideBlocked(world, x + 1, y, z);
        boolean north = sideBlocked(world, x, y, z - 1);
        boolean south = sideBlocked(world, x, y, z + 1);
        return (west && east) || (north && south);
    }

    private static boolean sideBlocked(ServerWorld world, int x, int y, int z) {
        BlockPos pos = new BlockPos(x, y, z);
        if (!world.isChunkLoaded(pos)) return false;
        BlockState state = world.getBlockState(pos);
        if (state.getBlock() instanceof DoorPartBlock) return false;
        return !state.getCollisionShape(world, pos).isEmpty();
    }

    /** any of the 4 horizontal neighbours has collision at feet or head height */
    private static boolean hasFurnitureNeighbour(ServerWorld world, int x, int y, int z) {
        int[][] dirs = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}};
        for (int[] d : dirs) {
            BlockPos side = new BlockPos(x + d[0], y, z + d[1]);
            BlockPos sideHead = side.up();
            if (!world.isChunkLoaded(side)) continue;
            BlockState s = world.getBlockState(side);
            BlockState sh = world.getBlockState(sideHead);
            if (!s.getCollisionShape(world, side).isEmpty()
                    || !sh.getCollisionShape(world, sideHead).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ queries

    public int index(int x, int y, int z) {
        return ((x - minX) * sy + (y - minY)) * sz + (z - minZ);
    }

    public boolean contains(int x, int y, int z) {
        return x >= minX && x < minX + sx && y >= minY && y < minY + sy && z >= minZ && z < minZ + sz;
    }

    public boolean isSampled(int x, int z) {
        if (x < minX || x >= minX + sx || z < minZ || z >= minZ + sz) return false;
        return sampledCols[(x - minX) * sz + (z - minZ)];
    }

    public byte flagsAt(int x, int y, int z) {
        if (!contains(x, y, z)) return 0;
        return cells[index(x, y, z)];
    }

    public boolean isWalkable(int x, int y, int z) {
        byte f = flagsAt(x, y, z);
        return (f & F_TRAIN_DOOR) == 0 && (f & (F_WALKABLE | F_DOOR)) != 0;
    }

    public boolean isDoor(int x, int y, int z) {
        return (flagsAt(x, y, z) & F_DOOR) != 0;
    }

    public boolean isTrainDoor(int x, int y, int z) {
        return (flagsAt(x, y, z) & F_TRAIN_DOOR) != 0;
    }

    public boolean isTrainDoor(BlockPos pos) {
        if (pos == null) return false;
        return isTrainDoor(pos.getX(), pos.getY(), pos.getZ())
                || isTrainDoor(pos.getX(), pos.getY() - 1, pos.getZ());
    }

    public String doorKeyName(int x, int y, int z) {
        return doorKeys.get(index(x, y, z));
    }

    /** Find the first door cell matching {@code keyName} (used to locate a bot's assigned cabin). */
    public BlockPos findDoorByKeyName(String keyName) {
        if (keyName == null || keyName.isEmpty()) return null;
        for (var e : doorKeys.entrySet()) {
            if (keyName.equals(e.getValue())) return posOf(e.getKey());
        }
        return null;
    }

    public BlockPos posOf(int idx) {
        int z = minZ + idx % sz;
        int rest = idx / sz;
        int y = minY + rest % sy;
        int x = minX + rest / sy;
        return new BlockPos(x, y, z);
    }

    public int cellCount() {
        return cells.length;
    }

    /**
     * Nearest walkable (or door) cell to {@code pos}: XZ rings, trying y, y−1, y+1.
     * Returns {@code null} when nothing fits (goal off the train / unsampled).
     */
    public BlockPos nearestWalkable(BlockPos pos, int radius) {
        for (int ring = 0; ring <= radius; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    for (int yOff : new int[]{0, -1, 1}) {
                        int x = pos.getX() + dx;
                        int y = pos.getY() + yOff;
                        int z = pos.getZ() + dz;
                        if (isWalkable(x, y, z)) return new BlockPos(x, y, z);
                    }
                }
            }
        }
        return null;
    }

    /**
     * True when a vanilla player hitbox (0.58x1.75) centered squarely at {@code (x+0.5, y, z+0.5)}
     * has no collision with feet or head blocks (and is not standing inside a door panel).
     * Used by wall-rescue and stuck-snap so teleports never land back inside thin wall trim.
     */
    public static boolean isCellCenterClear(ServerWorld world, BlockPos pos) {
        if (world == null || pos == null || !world.isChunkLoaded(pos)) return false;
        BlockState feetState = world.getBlockState(pos);
        if (feetState.getBlock() instanceof DoorPartBlock) return false;
        BlockPos headPos = pos.up();
        BlockState headState = world.getBlockState(headPos);
        if (headState.getBlock() instanceof DoorPartBlock) return false;

        VoxelShape feetShape = feetState.getCollisionShape(world, pos);
        VoxelShape headShape = headState.getCollisionShape(world, headPos);
        Box feetBox = new Box(0.5 - 0.29, 0.05, 0.5 - 0.29, 0.5 + 0.29, 0.99, 0.5 + 0.29);
        Box headBox = new Box(0.5 - 0.29, 0.01, 0.5 - 0.29, 0.5 + 0.29, 0.80, 0.5 + 0.29);
        return !intersects(feetShape, feetBox) && !intersects(headShape, headBox);
    }

    /**
     * Nearest walkable cell whose exact center is breathable/clear for a centered player hitbox,
     * optionally excluding {@code exclude} (e.g. the offending cell that just triggered wall-rescue).
     */
    public BlockPos nearestClearWalkable(ServerWorld world, BlockPos pos, int radius, BlockPos exclude) {
        for (int ring = 0; ring <= radius; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    for (int yOff : new int[]{0, -1, 1}) {
                        int x = pos.getX() + dx;
                        int y = pos.getY() + yOff;
                        int z = pos.getZ() + dz;
                        if (!isWalkable(x, y, z)) continue;
                        if (exclude != null && exclude.getX() == x && exclude.getY() == y && exclude.getZ() == z) {
                            continue;
                        }
                        BlockPos candidate = new BlockPos(x, y, z);
                        if (isCellCenterClear(world, candidate)) return candidate;
                    }
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ debug

    public record Stats(int minX, int minY, int minZ, int sx, int sy, int sz,
                        int columnsTotal, int columnsSampled,
                        int walkable, int doors, int corridors,
                        boolean complete, long createdTick, long buildMs) {}

    public Stats stats() {
        return new Stats(minX, minY, minZ, sx, sy, sz,
                sampledCols.length, sampledCount, walkableCount, doorCount, corridorCount,
                isComplete(), createdTick, buildNanos / 1_000_000);
    }

    /**
     * Top-down ASCII slice at absolute Y {@code y}: {@code .} walkable, {@code c} corridor,
     * {@code f} furniture-adjacent, {@code S} step support, {@code D} door, {@code #} blocked,
     * {@code ?} column not sampled yet, plus overlay markers for given positions.
     */
    public String ascii(int y, Map<BlockPos, Character> overlays) {
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT, "y=%d  x:%d..%d  z:%d..%d  sampled %.0f%%%n",
                y, minX, minX + sx - 1, minZ, minZ + sz - 1, progress() * 100.0));
        List<String> rows = new ArrayList<>();
        for (int z = minZ; z < minZ + sz; z++) {
            StringBuilder row = new StringBuilder();
            for (int x = minX; x < minX + sx; x++) {
                Character overlay = overlayAt(overlays, x, y, z);
                if (overlay != null) {
                    row.append(overlay);
                } else if (!isSampled(x, z)) {
                    row.append('?');
                } else {
                    byte flags = flagsAt(x, y, z);
                    if ((flags & F_DOOR) != 0) row.append('D');
                    else if ((flags & F_WALKABLE) == 0) row.append('#');
                    else if ((flags & F_CORRIDOR) != 0) row.append('c');
                    else if ((flags & F_FURNITURE) != 0) row.append('f');
                    else if ((flags & F_STEP) != 0) row.append('S');
                    else row.append('.');
                }
            }
            rows.add(row.toString());
        }
        for (int i = 0; i < rows.size(); i++) {
            sb.append(rows.get(i)).append('\n');
        }
        return sb.toString();
    }

    private static Character overlayAt(Map<BlockPos, Character> overlays, int x, int y, int z) {
        if (overlays == null) return null;
        for (Map.Entry<BlockPos, Character> e : overlays.entrySet()) {
            BlockPos p = e.getKey();
            if (p.getX() == x && p.getZ() == z && Math.abs(p.getY() - y) <= 2) return e.getValue();
        }
        return null;
    }
}
