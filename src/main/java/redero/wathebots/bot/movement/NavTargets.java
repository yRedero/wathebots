package redero.wathebots.bot.movement;

import dev.doctor4t.wathe.block.DoorPartBlock;
import dev.doctor4t.wathe.block.DrinkTrayBlock;
import dev.doctor4t.wathe.block.FoodPlatterBlock;
import dev.doctor4t.wathe.block.MountableBlock;
import dev.doctor4t.wathe.block.TrimmedBedBlock;
import dev.doctor4t.wathe.block.WatheButtonBlock;
import dev.doctor4t.wathe.block.entity.SeatEntity;
import dev.doctor4t.wathe.block_entity.BeveragePlateBlockEntity;
import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import dev.doctor4t.wathe.index.WatheEntities;
import net.minecraft.block.BlockState;
import net.minecraft.block.DoorBlock;
import net.minecraft.entity.Entity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;

import java.util.Optional;
import java.util.Random;

/**
 * Waypoint selection, seat discovery/mounting, and local door probing.
 */
public final class NavTargets {
    private static final int FIND_ATTEMPTS = 14;

    private NavTargets() {}

    /**
     * Pick a medium/long-range wander target inside WATHE's {@code playArea}, biased
     * strongly along the train's long axis so bots actually travel between cars
     * instead of pacing in tiny circles.
     */
    public static Optional<Vec3d> pickInGameTarget(ServerWorld world, ServerPlayerEntity bot, Random random) {
        return pickAlongAxis(world, bot, random, 12.0, 38.0, 4.0);
    }

    /** Pick a long-term destination in a different car further along the train. */
    public static Optional<Vec3d> pickLongTermTarget(ServerWorld world, ServerPlayerEntity bot, Random random) {
        return pickAlongAxis(world, bot, random, 18.0, 48.0, 4.5);
    }

    private static Optional<Vec3d> pickAlongAxis(
            ServerWorld world, ServerPlayerEntity bot, Random random,
            double minDist, double maxDist, double minorSpread) {
        Box playArea;
        try {
            playArea = MapVariablesWorldComponent.KEY.get(world).getPlayArea();
        } catch (Exception e) {
            return Optional.empty();
        }
        if (playArea == null) return Optional.empty();

        double sizeX = playArea.maxX - playArea.minX;
        double sizeZ = playArea.maxZ - playArea.minZ;
        if (sizeX < 2.0 || sizeZ < 2.0) return Optional.empty();

        boolean alongX = sizeX >= sizeZ;
        int baseY = (int) Math.floor(bot.getY());

        for (int attempt = 0; attempt < FIND_ATTEMPTS; attempt++) {
            double sign = random.nextBoolean() ? 1.0 : -1.0;
            double major = sign * (minDist + random.nextDouble() * (maxDist - minDist));
            double minor = (random.nextDouble() - 0.5) * 2.0 * minorSpread;

            double tx = alongX ? bot.getX() + major : bot.getX() + minor;
            double tz = alongX ? bot.getZ() + minor : bot.getZ() + major;

            // Bounce back inside playArea if near an end of the train
            if (alongX) {
                if (tx < playArea.minX + 2.0 || tx > playArea.maxX - 2.0) {
                    tx = bot.getX() - major;
                }
            } else {
                if (tz < playArea.minZ + 2.0 || tz > playArea.maxZ - 2.0) {
                    tz = bot.getZ() - major;
                }
            }

            tx = MathHelper.clamp(tx, playArea.minX + 1.5, playArea.maxX - 1.5);
            tz = MathHelper.clamp(tz, playArea.minZ + 1.5, playArea.maxZ - 1.5);

            Optional<Vec3d> floor = snapToFloor(world, tx, baseY, tz);
            if (floor.isPresent()) {
                return floor;
            }
        }
        return Optional.empty();
    }

    /**
     * Find a collision-free standing column near (x, baseY, z), preferring the bot's
     * current Y level and full-height floor blocks (avoiding bar tables/stools/couches).
     */
    public static Optional<Vec3d> snapToFloor(ServerWorld world, double x, int baseY, double z) {
        int bx = (int) Math.floor(x);
        int bz = (int) Math.floor(z);
        int[] yOffsets = {0, -1, 1, -2, 2};
        for (int dy : yOffsets) {
            BlockPos feet = new BlockPos(bx, baseY + dy, bz);
            if (!world.isChunkLoaded(feet)) continue;
            BlockPos below = feet.down();
            if (world.getBlockState(feet).getCollisionShape(world, feet).isEmpty()
                    && world.getBlockState(feet.up()).getCollisionShape(world, feet.up()).isEmpty()
                    && world.getBlockState(below).isSideSolidFullSquare(world, below, Direction.UP)) {
                return Optional.of(new Vec3d(feet.getX() + 0.5, feet.getY(), feet.getZ() + 0.5));
            }
        }
        return Optional.empty();
    }

    /**
     * Find an unoccupied {@link MountableBlock} (couch, bar stool, chair) near the bot.
     *
     * @param exclude seat to ignore (the one the bot just left — re-sit loop guard), may be {@code null}
     */
    public static Optional<BlockPos> findNearbySeat(ServerWorld world, ServerPlayerEntity bot, int radius, Random random, BlockPos exclude) {
        return findNearbySeat(world, bot, radius, random, exclude, 0.5f);
    }

    /**
     * Group-aware seat selection: social bots prefer seats near other players (1.5–6b)
     * so they naturally sit together in bars and lounges; low-socialness bots/killers
     * pick quieter seats.
     */
    public static Optional<BlockPos> findNearbySeat(ServerWorld world, ServerPlayerEntity bot, int radius, Random random, BlockPos exclude, float socialness) {
        BlockPos origin = bot.getBlockPos();
        BlockPos best = null;
        double bestScore = -Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    if (!world.isChunkLoaded(pos)) continue;
                    if (exclude != null && pos.equals(exclude)) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!(state.getBlock() instanceof MountableBlock)) continue;
                    if (!world.getBlockState(pos.up()).getCollisionShape(world, pos.up()).isEmpty()) continue;
                    boolean occupied = !world.getEntitiesByClass(
                            SeatEntity.class, Box.of(pos.toCenterPos(), 1.0, 1.0, 1.0), Entity::isAlive).isEmpty();
                    if (occupied) continue;

                    int nearby = 0;
                    for (ServerPlayerEntity other : world.getPlayers()) {
                        if (other == bot || !other.isAlive() || other.isSpectator()) continue;
                        double dSq = other.squaredDistanceTo(pos.toCenterPos());
                        if (dSq >= 1.5 * 1.5 && dSq <= 6.0 * 6.0) {
                            nearby++;
                        }
                    }
                    double score = (nearby * (socialness - 0.25) * 1.5)
                            - (Math.sqrt(dx * dx + dz * dz) * 0.15)
                            + random.nextDouble() * 1.25;
                    if (score > bestScore) {
                        bestScore = score;
                        best = pos;
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /** Seat a bot on a {@link MountableBlock} using WATHE's own {@link SeatEntity}, with strict LOS & reach checks. */
    public static boolean sitOn(ServerPlayerEntity bot, BlockPos seatPos) {
        ServerWorld world = bot.getServerWorld();
        BlockState state = world.getBlockState(seatPos);
        if (!(state.getBlock() instanceof MountableBlock mountable)) return false;
        Vec3d center = seatPos.toCenterPos();
        if (bot.getPos().subtract(center).length() > 1.65) return false;
        if (!hasClearBlockSight(world, bot, seatPos)) return false;
        boolean occupied = !world.getEntitiesByClass(
                SeatEntity.class, Box.of(center, 1.0, 1.0, 1.0), Entity::isAlive).isEmpty();
        if (occupied) return false;

        SeatEntity seat = WatheEntities.SEAT.create(world);
        if (seat == null) return false;
        Vec3d sitPos = Vec3d.of(seatPos).add(mountable.getSitPos(world, state, seatPos));
        seat.refreshPositionAndAngles(sitPos.x, sitPos.y, sitPos.z, 0.0f, 0.0f);
        seat.setSeatPos(seatPos);
        world.spawnEntity(seat);
        return bot.startRiding(seat);
    }

    /** True only if a ray from the bot's eyes hits {@code targetPos} directly (no wall/block in between). */
    public static boolean hasClearBlockSight(ServerWorld world, ServerPlayerEntity bot, BlockPos targetPos) {
        Vec3d start = bot.getEyePos();
        Vec3d end = targetPos.toCenterPos();
        BlockHitResult hit = world.raycast(new RaycastContext(
                start, end, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, bot));
        return hit.getType() == HitResult.Type.MISS || hit.getBlockPos().equals(targetPos);
    }

    /** True if {@code pos} (lower or upper half) is a WATHE {@link dev.doctor4t.wathe.block.SmallDoorBlock} jammed by a lockpick. */
    public static boolean isJammedDoor(ServerWorld world, BlockPos pos) {
        if (world == null || pos == null || !world.isChunkLoaded(pos)) return false;
        BlockState state = world.getBlockState(pos);
        if (!(state.getBlock() instanceof dev.doctor4t.wathe.block.SmallDoorBlock)) return false;
        BlockPos lower = state.get(dev.doctor4t.wathe.block.SmallDoorBlock.HALF)
                == net.minecraft.block.enums.DoubleBlockHalf.UPPER ? pos.down() : pos;
        return world.getBlockEntity(lower) instanceof dev.doctor4t.wathe.block_entity.SmallDoorBlockEntity doorBe
                && doorBe.isJammed();
    }

    /**
     * Look up to 2 blocks straight ahead of the bot for a closed WATHE door
     * ({@link DoorPartBlock}) or vanilla {@link DoorBlock} with unobstructed LOS.
     */
    public static Optional<BlockPos> findClosedDoorAhead(ServerPlayerEntity bot) {
        ServerWorld world = bot.getServerWorld();
        Vec3d forward = Vec3d.fromPolar(0.0f, bot.getYaw()).normalize();
        Vec3d origin = bot.getPos();

        for (double dist = 0.8; dist <= 2.0; dist += 0.6) {
            double sx = origin.x + forward.x * dist;
            double sz = origin.z + forward.z * dist;
            for (int dy = 0; dy <= 1; dy++) {
                BlockPos pos = BlockPos.ofFloored(sx, origin.y + dy, sz);
                BlockState state = world.getBlockState(pos);
                // Exterior TrainDoorBlocks are locked by WATHE while the train is moving (crowbar-only).
                if (state.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock
                        && dev.doctor4t.wathe.cca.TrainWorldComponent.KEY.get(world).getSpeed() > 0) {
                    continue;
                }
                if (isJammedDoor(world, pos)) {
                    continue;
                }
                boolean isClosed = (state.getBlock() instanceof DoorPartBlock && !state.get(DoorPartBlock.OPEN))
                        || (state.getBlock() instanceof DoorBlock && !state.get(DoorBlock.OPEN));
                if (isClosed && hasClearBlockSight(world, bot, pos)) {
                    return Optional.of(pos);
                }
            }
        }
        return Optional.empty();
    }

    /**
     * Find a nearby {@link FoodPlatterBlock} or {@link DrinkTrayBlock} that still has stored items.
     */
    public static Optional<BlockPos> findNearbyFoodOrDrinkTray(ServerWorld world, BlockPos origin, boolean wantDrink, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    if (!world.isChunkLoaded(pos)) continue;
                    BlockState state = world.getBlockState(pos);
                    boolean isDrinkBlock = state.getBlock() instanceof DrinkTrayBlock;
                    boolean isFoodBlock = state.getBlock() instanceof FoodPlatterBlock && !isDrinkBlock;
                    if (wantDrink ? !isDrinkBlock : !isFoodBlock) continue;
                    if (!(world.getBlockEntity(pos) instanceof BeveragePlateBlockEntity plate)) continue;
                    if (plate.getStoredItems().isEmpty()) continue;
                    double dSq = pos.getSquaredDistance(origin);
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        best = pos;
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Find a clear walkable floor cell immediately adjacent to the bed at {@code headPos}
     * (checking neighbors of both head and foot halves) so bots path cleanly beside the bed
     * instead of colliding into the bed block itself.
     */
    public static Optional<BlockPos> findAdjacentBedStand(ServerWorld world, BlockPos headPos) {
        if (world == null || headPos == null || !world.isChunkLoaded(headPos)) return Optional.empty();
        BlockState st = world.getBlockState(headPos);
        BlockPos footPos = (st.getBlock() instanceof TrimmedBedBlock)
                ? headPos.offset(st.get(TrimmedBedBlock.FACING).getOpposite())
                : headPos;
        for (BlockPos anchor : new BlockPos[]{headPos, footPos}) {
            for (Direction dir : Direction.Type.HORIZONTAL) {
                BlockPos cand = anchor.offset(dir);
                if (cand.equals(headPos) || cand.equals(footPos)) continue;
                if (!world.isChunkLoaded(cand)) continue;
                if (world.getBlockState(cand).getBlock() instanceof TrimmedBedBlock) continue;
                if (!redero.wathebots.nav.TrainNavGrid.isCellCenterClear(world, cand)) continue;
                if (world.getBlockState(cand.down()).getCollisionShape(world, cand.down()).isEmpty()) continue;
                return Optional.of(cand);
            }
        }
        return Optional.empty();
    }

    /**
     * Find an unoccupied {@link TrimmedBedBlock} near {@code origin}.
     */
    public static Optional<BlockPos> findNearbyBed(ServerWorld world, BlockPos origin, int radius) {
        BlockPos best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                for (int dy = -1; dy <= 1; dy++) {
                    BlockPos pos = origin.add(dx, dy, dz);
                    if (!world.isChunkLoaded(pos)) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!(state.getBlock() instanceof TrimmedBedBlock)) continue;
                    if (state.get(TrimmedBedBlock.OCCUPIED)) continue;
                    // Always return the HEAD block so bots sleep with their head in the pillow (not feet)
                    if (state.get(TrimmedBedBlock.PART) != net.minecraft.block.enums.BedPart.HEAD) continue;
                    double dSq = pos.getSquaredDistance(origin);
                    if (dSq < bestDistSq) {
                        bestDistSq = dSq;
                        best = pos;
                    }
                }
            }
        }
        return Optional.ofNullable(best);
    }

    /**
     * Find an active custom door-side exit button ({@link WatheButtonBlock}) adjacent to {@code doorPos}.
     * Used when a bot is inside another player's cabin and cannot unlock the door normally.
     */
    public static Optional<BlockPos> findDoorExitButton(ServerWorld world, BlockPos doorPos) {
        for (BlockPos p : BlockPos.iterateOutwards(doorPos, 1, 1, 1)) {
            if (p.equals(doorPos) || !world.isChunkLoaded(p)) continue;
            BlockState st = world.getBlockState(p);
            if (st.getBlock() instanceof WatheButtonBlock && st.get(WatheButtonBlock.ACTIVE)) {
                return Optional.of(p.toImmutable());
            }
        }
        return Optional.empty();
    }

    /**
     * Reach- and LOS-checked server-side right-click on {@code pos}.
     */
    public static boolean interactBlock(ServerPlayerEntity bot, BlockPos pos) {
        ServerWorld world = bot.getServerWorld();
        if (!world.isChunkLoaded(pos)) return false;
        BlockState targetState = world.getBlockState(pos);
        if (targetState.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock
                && !targetState.get(DoorPartBlock.OPEN)
                && dev.doctor4t.wathe.cca.TrainWorldComponent.KEY.get(world).getSpeed() > 0
                && !bot.getMainHandStack().isOf(dev.doctor4t.wathe.index.WatheItems.LOCKPICK)) {
            return false;
        }
        if (isJammedDoor(world, pos)) {
            return false;
        }
        if (bot.getEyePos().squaredDistanceTo(pos.toCenterPos()) > 3.6 * 3.6) return false;
        if (!hasClearBlockSight(world, bot, pos)) return false;
        BlockState state = world.getBlockState(pos);
        BlockHitResult hit = new BlockHitResult(pos.toCenterPos(), Direction.UP, pos, false);
        var res = bot.interactionManager.interactBlock(bot, world, bot.getMainHandStack(), Hand.MAIN_HAND, hit);
        return res.isAccepted() || state.getBlock() instanceof WatheButtonBlock;
    }
}
