package redero.wathebots.nav;

import dev.doctor4t.wathe.block.DoorPartBlock;
import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.block.FenceBlock;
import net.minecraft.block.WallBlock;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.shape.VoxelShape;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Multi-step A* pathfinder for the pre-game lobby (station -> train boarding / {@code readyArea}).
 * <p>
 * Built lazily over the bounding volume enclosing {@code spawnPos} and {@code readyArea}, respecting
 * WATHE's no-jump physics (auto-step &lt;= 0.60 block across stairs/slabs, step-down, and passable doors)
 * so bots route smoothly around railings, pillars, stairs, and doorways instead of sprinting straight
 * into walls.
 */
public final class LobbyNavigator {
    private static final int MAX_CELLS = 360_000;
    private static final int MAX_EXPANSIONS = 12_000;
    private static final int PAD_XZ = 14;
    private static final int PAD_Y = 6;
    private static final double AUTO_STEP_MAX = 0.62;
    private static final double PLAYER_HALF = 0.30;

    private static final byte F_WALKABLE = 1;
    private static final byte F_DOOR = 2;
    private static final byte F_DOUBLE_DOOR = 4;

    private static final int[][] DIRS_4 = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
    private static final int[][] DIRS_8 = {
            {1, 0}, {-1, 0}, {0, 1}, {0, -1},
            {1, 1}, {1, -1}, {-1, 1}, {-1, -1}
    };

    private static LobbyNavigator cached;
    private static Box cachedReadyArea;
    private static long cachedAtTick = Long.MIN_VALUE / 4;

    private final int minX, minY, minZ;
    private final int sx, sy, sz;
    private final byte[] flags;
    private final float[] floorTopY; // absolute Y of the standing surface in each walkable cell

    private LobbyNavigator(int minX, int minY, int minZ, int sx, int sy, int sz) {
        this.minX = minX;
        this.minY = minY;
        this.minZ = minZ;
        this.sx = sx;
        this.sy = sy;
        this.sz = sz;
        int total = sx * sy * sz;
        this.flags = new byte[total];
        this.floorTopY = new float[total];
    }

    public static void invalidate() {
        cached = null;
        cachedReadyArea = null;
    }

    /** Return (or lazily sample) the lobby grid spanning {@code botPos}, {@code spawnPos}, and {@code readyArea}. */
    public static LobbyNavigator getOrBuild(ServerWorld world, BlockPos botPos, Box readyArea) {
        if (world == null || readyArea == null) return null;
        long now = world.getTime();
        if (cached != null && readyArea.equals(cachedReadyArea)
                && cached.contains(botPos.getX(), botPos.getY(), botPos.getZ())
                && (now - cachedAtTick) < 20L * 300L) {
            return cached;
        }

        double x0 = Math.min(readyArea.minX, botPos.getX());
        double x1 = Math.max(readyArea.maxX, botPos.getX());
        double y0 = Math.min(readyArea.minY, botPos.getY());
        double y1 = Math.max(readyArea.maxY, botPos.getY());
        double z0 = Math.min(readyArea.minZ, botPos.getZ());
        double z1 = Math.max(readyArea.maxZ, botPos.getZ());

        try {
            var spawn = MapVariablesWorldComponent.KEY.get(world).getSpawnPos();
            if (spawn != null && spawn.pos != null) {
                x0 = Math.min(x0, spawn.pos.x);
                x1 = Math.max(x1, spawn.pos.x);
                y0 = Math.min(y0, spawn.pos.y);
                y1 = Math.max(y1, spawn.pos.y);
                z0 = Math.min(z0, spawn.pos.z);
                z1 = Math.max(z1, spawn.pos.z);
            }
        } catch (Exception ignored) {}

        int minX = (int) Math.floor(x0) - PAD_XZ;
        int maxX = (int) Math.ceil(x1) + PAD_XZ;
        int minY = (int) Math.floor(y0) - PAD_Y;
        int maxY = (int) Math.ceil(y1) + PAD_Y;
        int minZ = (int) Math.floor(z0) - PAD_XZ;
        int maxZ = (int) Math.ceil(z1) + PAD_XZ;

        int sx = maxX - minX + 1;
        int sy = Math.min(28, Math.max(6, maxY - minY + 1));
        int sz = maxZ - minZ + 1;
        if ((long) sx * sy * sz > MAX_CELLS) {
            // Trim padding to fit budget
            minX = (int) Math.floor(x0) - 6;
            maxX = (int) Math.ceil(x1) + 6;
            minZ = (int) Math.floor(z0) - 6;
            maxZ = (int) Math.ceil(z1) + 6;
            sx = maxX - minX + 1;
            sz = maxZ - minZ + 1;
            if ((long) sx * sy * sz > MAX_CELLS) return null;
        }

        LobbyNavigator nav = new LobbyNavigator(minX, minY, minZ, sx, sy, sz);
        nav.sample(world);
        cached = nav;
        cachedReadyArea = readyArea;
        cachedAtTick = now;
        LOGGER.info("[wathebots] lobby nav grid built: {}x{}x{} (x {}..{}, y {}..{}, z {}..{})",
                sx, sy, sz, minX, minX + sx - 1, minY, minY + sy - 1, minZ, minZ + sz - 1);
        return nav;
    }

    private void sample(ServerWorld world) {
        BlockPos.Mutable m = new BlockPos.Mutable();
        for (int x = minX; x < minX + sx; x++) {
            for (int z = minZ; z < minZ + sz; z++) {
                m.set(x, minY, z);
                if (!world.isChunkLoaded(m)) continue;
                for (int y = minY; y < minY + sy; y++) {
                    m.set(x, y, z);
                    BlockState feetState = world.getBlockState(m);
                    int idx = index(x, y, z);

                    if (feetState.getBlock() instanceof DoorPartBlock
                            || feetState.getBlock() instanceof DoorBlock) {
                        // Only the LOWER half of a 2-block-tall door with floor support underneath is a walkable door cell
                        if (feetState.getBlock() instanceof DoorBlock
                                && feetState.get(DoorBlock.HALF) == net.minecraft.block.enums.DoubleBlockHalf.UPPER) {
                            continue;
                        }
                        if (feetState.getBlock() instanceof dev.doctor4t.wathe.block.SmallDoorBlock
                                && feetState.get(dev.doctor4t.wathe.block.SmallDoorBlock.HALF)
                                        == net.minecraft.block.enums.DoubleBlockHalf.UPPER) {
                            continue;
                        }
                        BlockPos belowDoor = m.down();
                        VoxelShape belowDoorShape = world.getBlockState(belowDoor).getCollisionShape(world, belowDoor);
                        if (belowDoorShape.isEmpty()) continue;
                        flags[idx] = (byte) (F_WALKABLE | F_DOOR);
                        floorTopY[idx] = (float) ((y - 1) + belowDoorShape.getBoundingBox().maxY);
                        continue;
                    }

                    // Never stand on fences/walls (tall 1.5 collision boxes)
                    if (feetState.getBlock() instanceof FenceBlock || feetState.getBlock() instanceof WallBlock) {
                        continue;
                    }

                    VoxelShape feetShape = feetState.getCollisionShape(world, m);
                    BlockPos headPos = m.up();
                    VoxelShape headShape = world.getBlockState(headPos).getCollisionShape(world, headPos);

                    boolean standPartial = !feetShape.isEmpty()
                            && feetShape.getBoundingBox().maxY <= AUTO_STEP_MAX;
                    if (!feetShape.isEmpty() && !standPartial) {
                        if (!TrainNavGrid.fitsPlayerInCell(feetShape, headShape)) continue;
                    } else if (!headShape.isEmpty()) {
                        if (!TrainNavGrid.fitsPlayerInCell(net.minecraft.util.shape.VoxelShapes.empty(), headShape)) {
                            continue;
                        }
                    }

                    // Compute actual standing surface top Y (partial block inside cell OR block directly below)
                    double surfaceY;
                    if (standPartial) {
                        surfaceY = y + feetShape.getBoundingBox().maxY;
                    } else {
                        BlockPos belowPos = m.down();
                        BlockState belowState = world.getBlockState(belowPos);
                        if (belowState.getBlock() instanceof FenceBlock || belowState.getBlock() instanceof WallBlock) {
                            continue;
                        }
                        VoxelShape belowShape = belowState.getCollisionShape(world, belowPos);
                        if (belowShape.isEmpty()) continue;
                        double belowMax = belowShape.getBoundingBox().maxY;
                        if (belowMax > 1.05) continue; // tall fence/railing below
                        surfaceY = (y - 1) + belowMax;
                    }

                    // Check headroom above surfaceY (at least 1.75 blocks clear)
                    if (standPartial && surfaceY - y > 0.35) {
                        BlockPos above2 = m.up(2);
                        VoxelShape above2Shape = world.getBlockState(above2).getCollisionShape(world, above2);
                        if (!above2Shape.isEmpty() && (y + 2 + above2Shape.getBoundingBox().minY) < surfaceY + 1.72) {
                            continue;
                        }
                    }

                    flags[idx] = F_WALKABLE;
                    floorTopY[idx] = (float) surfaceY;
                }
            }
        }
        // Tag side-by-side vanilla double doors so A* prefers the wide 2-block opening
        for (int x = minX; x < minX + sx; x++) {
            for (int y = minY; y < minY + sy; y++) {
                for (int z = minZ; z < minZ + sz; z++) {
                    int idx = index(x, y, z);
                    if ((flags[idx] & F_DOOR) == 0) continue;
                    m.set(x, y, z);
                    if (redero.wathebots.bot.movement.NavTargets.findDoubleDoorPartner(world, m).isPresent()) {
                        flags[idx] |= F_DOUBLE_DOOR;
                    }
                }
            }
        }
    }

    public boolean contains(int x, int y, int z) {
        return x >= minX && x < minX + sx && y >= minY && y < minY + sy && z >= minZ && z < minZ + sz;
    }

    private int index(int x, int y, int z) {
        return ((x - minX) * sy + (y - minY)) * sz + (z - minZ);
    }

    private BlockPos posOf(int idx) {
        int z = minZ + idx % sz;
        int rest = idx / sz;
        int y = minY + rest % sy;
        int x = minX + rest / sy;
        return new BlockPos(x, y, z);
    }

    public boolean isWalkable(int x, int y, int z) {
        return contains(x, y, z) && (flags[index(x, y, z)] & F_WALKABLE) != 0;
    }

    public BlockPos nearestWalkable(BlockPos pos, int radius) {
        for (int r = 0; r <= radius; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != r) continue;
                    for (int dy : new int[]{0, -1, 1, -2, 2}) {
                        int x = pos.getX() + dx;
                        int y = pos.getY() + dy;
                        int z = pos.getZ() + dz;
                        if (isWalkable(x, y, z)) return new BlockPos(x, y, z);
                    }
                }
            }
        }
        return null;
    }

    /** True if {@code pos} is a door cell or immediately adjacent (within 1 block XZ) to a door cell. */
    public boolean isNearDoor(BlockPos pos) {
        if (pos == null) return false;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                int x = pos.getX() + dx;
                int y = pos.getY();
                int z = pos.getZ() + dz;
                if (contains(x, y, z) && (flags[index(x, y, z)] & F_DOOR) != 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Pick a spread-out walkable floor spot inside {@code readyArea} so bots board cleanly without clumping. */
    public BlockPos pickReadyStandSpot(ServerWorld world, Box readyArea, Random random) {
        return pickReadyStandSpot(world, readyArea, random, List.of());
    }

    /**
     * Pick a spread-out walkable interior spot strictly inside {@code readyArea}, avoiding doorway
     * thresholds (so bots walk all the way inside the train instead of blocking train doors) and
     * spreading away from {@code takenSpots} already claimed by other bots.
     */
    public BlockPos pickReadyStandSpot(ServerWorld world, Box readyArea, Random random,
                                       List<net.minecraft.util.math.Vec3d> takenSpots) {
        List<BlockPos> interiorClear = new ArrayList<>();
        List<BlockPos> fallbackClear = new ArrayList<>();
        int x0 = (int) Math.floor(readyArea.minX + 0.8);
        int x1 = (int) Math.floor(readyArea.maxX - 0.8);
        int y0 = (int) Math.floor(readyArea.minY);
        int y1 = (int) Math.floor(readyArea.maxY - 1.0);
        int z0 = (int) Math.floor(readyArea.minZ + 0.8);
        int z1 = (int) Math.floor(readyArea.maxZ - 0.8);
        for (int x = x0; x <= x1; x++) {
            for (int y = y0; y <= y1; y++) {
                for (int z = z0; z <= z1; z++) {
                    if (!isWalkable(x, y, z)) continue;
                    if ((flags[index(x, y, z)] & F_DOOR) != 0) continue;
                    BlockPos p = new BlockPos(x, y, z);
                    if (!TrainNavGrid.isCellCenterClear(world, p)) continue;
                    fallbackClear.add(p);
                    if (!isNearDoor(p)) {
                        interiorClear.add(p);
                    }
                }
            }
        }
        List<BlockPos> pool = interiorClear.isEmpty() ? fallbackClear : interiorClear;
        if (pool.isEmpty()) {
            BlockPos center = BlockPos.ofFloored(readyArea.getCenter().x, readyArea.minY + 1.0, readyArea.getCenter().z);
            return nearestWalkable(center, 4);
        }
        if (takenSpots != null && !takenSpots.isEmpty() && pool.size() > 1) {
            List<BlockPos> uncrowded = new ArrayList<>();
            for (BlockPos p : pool) {
                double cx = p.getX() + 0.5;
                double cz = p.getZ() + 0.5;
                boolean tooClose = false;
                for (var t : takenSpots) {
                    double dx = t.x - cx;
                    double dz = t.z - cz;
                    if (dx * dx + dz * dz < 1.8 * 1.8) {
                        tooClose = true;
                        break;
                    }
                }
                if (!tooClose) uncrowded.add(p);
            }
            if (!uncrowded.isEmpty()) {
                pool = uncrowded;
            }
        }
        return pool.get(random.nextInt(pool.size()));
    }

    /**
     * Run multi-step A* from {@code rawStart} to {@code rawGoal} respecting no-jump auto-step physics.
     * Returns pruned corner/stair/door waypoints (excluding the starting cell), or empty if unreachable.
     */
    public List<BlockPos> computePath(ServerWorld world, BlockPos rawStart, BlockPos rawGoal) {
        BlockPos start = nearestWalkable(rawStart, 3);
        BlockPos goal = nearestWalkable(rawGoal, 3);
        if (start == null || goal == null) return List.of();
        if (start.equals(goal)) return List.of(goal);

        int n = flags.length;
        float[] gScore = new float[n];
        int[] parent = new int[n];
        boolean[] closed = new boolean[n];
        Arrays.fill(gScore, Float.POSITIVE_INFINITY);
        Arrays.fill(parent, -1);

        int startIdx = index(start.getX(), start.getY(), start.getZ());
        int goalIdx = index(goal.getX(), goal.getY(), goal.getZ());
        gScore[startIdx] = 0.0f;

        PriorityQueue<long[]> open = new PriorityQueue<>((a, b) -> Long.compare(a[0], b[0]));
        open.add(new long[]{packF(heuristic(start, goal)), startIdx});

        int expansions = 0;
        int bestIdx = startIdx;
        float bestH = heuristic(start, goal);

        while (!open.isEmpty() && expansions < MAX_EXPANSIONS) {
            int cur = (int) open.poll()[1];
            if (closed[cur]) continue;
            closed[cur] = true;
            expansions++;

            if (cur == goalIdx) {
                return pruneWaypoints(reconstruct(parent, cur));
            }

            BlockPos cp = posOf(cur);
            float curH = heuristic(cp, goal);
            if (curH < bestH) {
                bestH = curH;
                bestIdx = cur;
            }
            float curTop = floorTopY[cur];
            boolean curDoor = (flags[cur] & F_DOOR) != 0;

            for (int[] d : DIRS_8) {
                int dx = d[0], dz = d[1];
                boolean diag = (dx != 0 && dz != 0);
                // No corner cutting on diagonals: require both orthogonal neighbors walkable (allow wide double doors)
                if (diag) {
                    boolean curDouble = (flags[cur] & F_DOUBLE_DOOR) != 0;
                    if (curDoor && !curDouble) continue;
                    if (!hasWalkableColumn(cp.getX() + dx, cp.getY(), cp.getZ())
                            || !hasWalkableColumn(cp.getX(), cp.getY(), cp.getZ() + dz)) {
                        continue;
                    }
                }
                for (int dy = -2; dy <= 1; dy++) {
                    int nx = cp.getX() + dx;
                    int ny = cp.getY() + dy;
                    int nz = cp.getZ() + dz;
                    if (!isWalkable(nx, ny, nz)) continue;
                    int nIdx = index(nx, ny, nz);
                    if (closed[nIdx]) continue;

                    float nextTop = floorTopY[nIdx];
                    float rise = nextTop - curTop;
                    // Strictly enforce WATHE's no-jump physics: can only step up <= 0.62 blocks (stairs/slabs)
                    if (rise > AUTO_STEP_MAX) continue;
                    if (rise < -2.2f) continue;

                    boolean nextDoor = (flags[nIdx] & F_DOOR) != 0;
                    boolean curDoubleDoor = (flags[cur] & F_DOUBLE_DOOR) != 0;
                    boolean nextDoubleDoor = (flags[nIdx] & F_DOUBLE_DOOR) != 0;
                    if (diag && nextDoor && !nextDoubleDoor) continue;
                    if (!curDoor && !nextDoor && !edgeClear(world, cp.getX(), curTop, cp.getZ(), nx, nextTop, nz)) {
                        continue;
                    }

                    float stepCost = diag ? 1.414f : 1.0f;
                    if (Math.abs(rise) > 0.05f) stepCost += 0.15f;
                    if (nextDoor) stepCost += nextDoubleDoor ? 0.05f : 0.25f;
                    float candG = gScore[cur] + stepCost;
                    if (candG < gScore[nIdx]) {
                        gScore[nIdx] = candG;
                        parent[nIdx] = cur;
                        float f = candG + heuristic(nx, ny, nz, goal);
                        open.add(new long[]{packF(f), nIdx});
                    }
                }
            }
        }

        // Partial progress fallback if goal itself was behind a closed barrier: return path to closest reachable spot
        if (bestIdx != startIdx && bestH < heuristic(start, goal) - 1.5f) {
            return pruneWaypoints(reconstruct(parent, bestIdx));
        }
        return List.of();
    }

    private boolean hasWalkableColumn(int x, int y, int z) {
        for (int dy = -1; dy <= 1; dy++) {
            if (isWalkable(x, y + dy, z)) {
                byte f = flags[index(x, y + dy, z)];
                if ((f & F_DOOR) == 0 || (f & F_DOUBLE_DOOR) != 0) return true;
            }
        }
        return false;
    }

    private static boolean edgeClear(ServerWorld world, int x1, float top1, int z1, int x2, float top2, int z2) {
        double mx = (x1 + x2) * 0.5 + 0.5;
        double mz = (z1 + z2) * 0.5 + 0.5;
        double baseY = Math.max(top1, top2);
        Box sweep = new Box(
                mx - PLAYER_HALF, baseY + 0.52, mz - PLAYER_HALF,
                mx + PLAYER_HALF, baseY + 1.72, mz + PLAYER_HALF);
        int bx0 = (int) Math.floor(sweep.minX);
        int bx1 = (int) Math.floor(sweep.maxX);
        int by0 = (int) Math.floor(sweep.minY);
        int by1 = (int) Math.floor(sweep.maxY);
        int bz0 = (int) Math.floor(sweep.minZ);
        int bz1 = (int) Math.floor(sweep.maxZ);
        for (int bx = bx0; bx <= bx1; bx++) {
            for (int by = by0; by <= by1; by++) {
                for (int bz = bz0; bz <= bz1; bz++) {
                    BlockPos bp = new BlockPos(bx, by, bz);
                    if (!world.isChunkLoaded(bp)) continue;
                    BlockState st = world.getBlockState(bp);
                    if (st.getBlock() instanceof DoorPartBlock || st.getBlock() instanceof DoorBlock) continue;
                    VoxelShape shape = st.getCollisionShape(world, bp);
                    if (shape.isEmpty()) continue;
                    Box local = sweep.offset(-bx, -by, -bz);
                    for (Box b : shape.getBoundingBoxes()) {
                        if (b.intersects(local)) return false;
                    }
                }
            }
        }
        return true;
    }

    private List<BlockPos> reconstruct(int[] parent, int endIdx) {
        List<BlockPos> rev = new ArrayList<>();
        int cur = endIdx;
        while (cur >= 0) {
            rev.add(posOf(cur));
            cur = parent[cur];
        }
        Collections.reverse(rev);
        if (rev.size() > 1) rev.remove(0); // drop starting cell
        return rev;
    }

    /** Keep turning corners, elevation changes, doors, and at least one waypoint every 4 blocks. */
    private List<BlockPos> pruneWaypoints(List<BlockPos> raw) {
        if (raw.size() <= 2) return raw;
        List<BlockPos> out = new ArrayList<>();
        out.add(raw.get(0));
        int sinceLast = 1;
        for (int i = 1; i < raw.size() - 1; i++) {
            BlockPos prev = raw.get(i - 1);
            BlockPos cur = raw.get(i);
            BlockPos next = raw.get(i + 1);
            int dx1 = cur.getX() - prev.getX();
            int dy1 = cur.getY() - prev.getY();
            int dz1 = cur.getZ() - prev.getZ();
            int dx2 = next.getX() - cur.getX();
            int dy2 = next.getY() - cur.getY();
            int dz2 = next.getZ() - cur.getZ();
            boolean isDoor = contains(cur.getX(), cur.getY(), cur.getZ())
                    && (flags[index(cur.getX(), cur.getY(), cur.getZ())] & F_DOOR) != 0;
            boolean nextIsDoor = contains(next.getX(), next.getY(), next.getZ())
                    && (flags[index(next.getX(), next.getY(), next.getZ())] & F_DOOR) != 0;
            boolean prevIsDoor = contains(prev.getX(), prev.getY(), prev.getZ())
                    && (flags[index(prev.getX(), prev.getY(), prev.getZ())] & F_DOOR) != 0;
            // Keep door cells AND the immediate approach/exit cells so bots line up perpendicular to TrainDoorBlocks
            if (isDoor || nextIsDoor || prevIsDoor || dx1 != dx2 || dy1 != dy2 || dz1 != dz2 || sinceLast >= 4) {
                out.add(cur);
                sinceLast = 0;
            } else {
                sinceLast++;
            }
        }
        out.add(raw.get(raw.size() - 1));
        return out;
    }

    private static float heuristic(BlockPos a, BlockPos b) {
        return heuristic(a.getX(), a.getY(), a.getZ(), b);
    }

    private static float heuristic(int x, int y, int z, BlockPos b) {
        float dx = Math.abs(x - b.getX());
        float dz = Math.abs(z - b.getZ());
        float dy = Math.abs(y - b.getY());
        float diag = Math.min(dx, dz);
        return (dx + dz) + (1.414f - 2.0f) * diag + dy * 1.25f;
    }

    private static long packF(float f) {
        return (long) Float.floatToRawIntBits(f) & 0xFFFFFFFFL;
    }
}
