package redero.wathebots.bot.movement;

import carpet.fakes.ServerPlayerInterface;
import carpet.helpers.EntityPlayerActionPack;
import carpet.helpers.EntityPlayerActionPack.Action;
import carpet.helpers.EntityPlayerActionPack.ActionType;
import dev.doctor4t.wathe.block.SmallDoorBlock;
import dev.doctor4t.wathe.block_entity.SmallDoorBlockEntity;
import dev.doctor4t.wathe.index.WatheItems;
import net.minecraft.block.BlockState;
import net.minecraft.block.enums.DoubleBlockHalf;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import redero.wathebots.config.BotConfig;
import redero.wathebots.game.WatheActions;

import java.util.List;
import java.util.Optional;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Per-tick movement driver backed by Carpet's {@link EntityPlayerActionPack}.
 * <ul>
 *   <li><b>Smooth head interpolation</b> (capped deg/tick, no jarring 1-tick snaps).</li>
 *   <li><b>Local separation</b> so bots flow around each other instead of colliding.</li>
 *   <li><b>Obstacle feelers</b> (left/right whiskers) so bots steer around chairs, tables and walls.</li>
 *   <li><b>Stuck recovery</b> (strafe slide on strike 1, backoff + re-target on strike 2 — never hops onto counters).</li>
 *   <li><b>Door interaction</b> supporting both {@code event} and {@code keys} modes.</li>
 * </ul>
 */
public class Steering {
    private static final double ARRIVAL_DIST_SQ = 1.35 * 1.35;
    private static final double SPRINT_DIST_SQ = 10.0 * 10.0;
    private static final int STUCK_WINDOW_TICKS = 22;
    private static final double STUCK_MIN_MOVE_SQ = 0.30 * 0.30;
    private static final int BACKOFF_DURATION_TICKS = 14;
    private static final int DOOR_COOLDOWN_TICKS = 20;
    private static final double SEPARATION_RADIUS = 1.6;
    private static final double WAYPOINT_REACH_SQ = 0.75 * 0.75;
    private static final int WP_PROGRESS_WINDOW = 50;
    private static final double WP_MIN_PROGRESS_SQ = 0.30 * 0.30;
    private static final int WP_MAX_SKIPS = 3;
    private static final float WALK_TURN_SPEED = 13.5f;
    private static final float IDLE_TURN_SPEED = 8.5f;
    private static final float ALERT_TURN_SPEED = 20.0f;

    private final ServerPlayerEntity bot;
    private final EntityPlayerActionPack actionPack;

    private Vec3d target;
    private boolean allowSprint = true;

    private float desiredYaw;
    private float desiredPitch;
    private boolean hasDesiredLook;

    private Vec3d stuckAnchor;
    private int stuckWindowTicks;
    private int stuckStrikes;
    private int backoffTicks;
    private int yieldTicks;
    private float yieldStrafe;
    private int hallwayPhraseCooldown;
    private Runnable onHallwayYield;
    private Runnable onRequestRepath;
    private Runnable onStuckGiveUp;
    private Runnable onEquipKey;
    private int consecutiveSnaps;
    private BlockPos lastSnapPos;
    private long lastSnapLogTick = Long.MIN_VALUE / 4;
    private int suppressedSnapLogs;
    private int peaceSignTicks;
    private int headNodTicks;
    private int headShakeTicks;
    private float animBaseYaw;
    private float animBasePitch;
    private int doorCooldownTicks;
    private BlockPos pendingCloseCabinDoor;
    private boolean suppressDoorAutoOpen;
    private int gaitTick;
    private float gaitAmplitude;
    private float backoffStrafe;
    private float feelerBias; // remembers left/right turn choice to avoid jitter

    // Nav-grid path following (AsyncPathfinder waypoints; null = direct steering)
    private List<BlockPos> waypoints;
    private int wpIndex;
    private int wpSkipStrikes;
    private Vec3d wpProgressAnchor;
    private int wpProgressTicks;

    public Steering(ServerPlayerEntity bot) {
        this.bot = bot;
        this.actionPack = ((ServerPlayerInterface) bot).getActionPack();
        this.desiredYaw = bot.getYaw();
        this.desiredPitch = bot.getPitch();
    }

    public boolean hasTarget() {
        return target != null;
    }

    public Vec3d target() {
        return target;
    }

    public void setTarget(Vec3d target, boolean allowSprint) {
        if (bot.hasVehicle()) {
            bot.stopRiding();
        }
        boolean distinctTarget = this.target == null || target == null
                || this.target.squaredDistanceTo(target) > 2.25 * 2.25;
        this.target = target;
        this.allowSprint = allowSprint;
        this.stuckAnchor = bot.getPos();
        this.stuckWindowTicks = 0;
        this.stuckStrikes = 0;
        this.backoffTicks = 0;
        this.feelerBias = 0.0f;
        if (distinctTarget) {
            this.consecutiveSnaps = 0;
            this.lastSnapPos = null;
        }
        clearWaypoints();
    }

    /** Install a nav-grid path; its waypoints temporarily override the direct target. */
    public void setWaypoints(List<BlockPos> path) {
        this.waypoints = path == null || path.isEmpty() ? null : List.copyOf(path);
        this.wpIndex = 0;
        this.wpSkipStrikes = 0;
        this.wpProgressAnchor = null;
        this.wpProgressTicks = 0;
    }

    public void clearWaypoints() {
        this.waypoints = null;
        this.wpIndex = 0;
        this.wpSkipStrikes = 0;
        this.wpProgressAnchor = null;
        this.wpProgressTicks = 0;
    }

    public void clearPendingDoorClose() {
        this.pendingCloseCabinDoor = null;
    }

    public boolean hasWaypoints() {
        return waypoints != null;
    }

    public void stop() {
        this.target = null;
        this.stuckAnchor = null;
        this.stuckWindowTicks = 0;
        this.stuckStrikes = 0;
        this.consecutiveSnaps = 0;
        this.lastSnapPos = null;
        this.backoffTicks = 0;
        this.yieldTicks = 0;
        this.feelerBias = 0.0f;
        clearWaypoints();
        this.actionPack.setSprinting(false);
        this.actionPack.stopMovement();
    }

    public void setGaitAmplitude(float amp) {
        this.gaitAmplitude = amp;
    }

    public void setOnHallwayYield(Runnable callback) {
        this.onHallwayYield = callback;
    }

    public void setOnRequestRepath(Runnable callback) {
        this.onRequestRepath = callback;
    }

    public void setOnStuckGiveUp(Runnable callback) {
        this.onStuckGiveUp = callback;
    }

    public void setOnEquipKey(Runnable callback) {
        this.onEquipKey = callback;
    }

    public void setSuppressDoorAutoOpen(boolean suppress) {
        this.suppressDoorAutoOpen = suppress;
    }

    /** Set a smooth idle look angle (interpolated gradually each tick). */
    public void lookAtIdle(float yaw, float pitch) {
        this.desiredYaw = yaw;
        this.desiredPitch = MathHelper.clamp(pitch, -55.0f, 55.0f);
        this.hasDesiredLook = true;
        applySmoothLook(IDLE_TURN_SPEED);
    }

    /** Smoothly turn head toward a world point (e.g. a suspect, body, or buddy). */
    public void face(Vec3d point) {
        setDesiredLookAt(point);
        applySmoothLook(ALERT_TURN_SPEED);
    }

    /**
     * Precision walk directly toward {@code point} WITHOUT obstacle-feeler deflection
     * or gait weave (used on the narrow outside bar/ledge and doorway threshold).
     */
    public void walkPreciselyTo(Vec3d point, float forwardScale) {
        walkPreciselyTo(point, forwardScale, false);
    }

    public void walkPreciselyTo(Vec3d point, float forwardScale, boolean sneak) {
        double dx = point.x - bot.getX();
        double dz = point.z - bot.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        actionPack.setSneaking(sneak);
        if (horiz < 0.04) {
            actionPack.setForward(0.0f);
            actionPack.setStrafing(0.0f);
            actionPack.setSprinting(false);
            return;
        }
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        actionPack.look(yaw, 0.0f);
        actionPack.setSprinting(false);
        actionPack.setStrafing(0.0f);
        actionPack.setForward(MathHelper.clamp(forwardScale, 0.20f, 1.0f));
    }

    /**
     * Push straight into a ladder facing {@code towardWall} to climb smoothly up onto the roof.
     */
    public void climbLadder(net.minecraft.util.math.Direction towardWall) {
        float yaw = switch (towardWall) {
            case SOUTH -> 0.0f;
            case WEST -> 90.0f;
            case NORTH -> 180.0f;
            case EAST -> -90.0f;
            default -> bot.getYaw();
        };
        actionPack.look(yaw, -15.0f);
        actionPack.setSprinting(false);
        actionPack.setStrafing(0.0f);
        actionPack.setForward(1.0f);
        actionPack.setSneaking(false);
    }

    public void holdStill() {
        holdStill(false);
    }

    public void holdStill(boolean sneak) {
        actionPack.setForward(0.0f);
        actionPack.setStrafing(0.0f);
        actionPack.setSprinting(false);
        actionPack.setSneaking(sneak);
    }

    /** Briefly crouch-tap 2–3 times as a friendly non-verbal "peace sign" greeting. */
    public void triggerPeaceSign() {
        if (peaceSignTicks <= 0) {
            peaceSignTicks = 24;
        }
    }

    /** Brief non-verbal vertical head nod (agreement / greeting). */
    public void triggerHeadNod() {
        if (headNodTicks <= 0 && headShakeTicks <= 0) {
            headNodTicks = 18;
            animBaseYaw = bot.getYaw();
            animBasePitch = bot.getPitch();
        }
    }

    /** Brief non-verbal horizontal head shake (suspicion / disagreement). */
    public void triggerHeadShake() {
        if (headShakeTicks <= 0 && headNodTicks <= 0) {
            headShakeTicks = 20;
            animBaseYaw = bot.getYaw();
            animBasePitch = bot.getPitch();
        }
    }

    /** Advance smooth head rotation (and any active peace-sign/nod/shake rhythm) when standing still or sitting. */
    public void tickIdleLook() {
        if (peaceSignTicks > 0) {
            peaceSignTicks--;
            // 2–3 quick crouch taps: 4 ticks down, 4 ticks up
            actionPack.setSneaking((peaceSignTicks / 4) % 2 == 1 && peaceSignTicks > 0);
            if (peaceSignTicks == 0) actionPack.setSneaking(false);
        }
        if (headNodTicks > 0) {
            headNodTicks--;
            float offset = (float) Math.sin((18 - headNodTicks) * 0.65) * 14.0f;
            actionPack.look(animBaseYaw, MathHelper.clamp(animBasePitch + offset, -75.0f, 75.0f));
            return;
        }
        if (headShakeTicks > 0) {
            headShakeTicks--;
            float offset = (float) Math.sin((20 - headShakeTicks) * 0.72) * 18.0f;
            actionPack.look(animBaseYaw + offset, MathHelper.clamp(animBasePitch, -75.0f, 75.0f));
            return;
        }
        if (hasDesiredLook) {
            applySmoothLook(IDLE_TURN_SPEED);
        }
    }

    private void setDesiredLookAt(Vec3d point) {
        double dx = point.x - bot.getX();
        double dy = point.y - bot.getEyeY();
        double dz = point.z - bot.getZ();
        double horiz = Math.sqrt(dx * dx + dz * dz);
        this.desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        this.desiredPitch = MathHelper.clamp((float) -Math.toDegrees(Math.atan2(dy, Math.max(0.001, horiz))), -60.0f, 60.0f);
        this.hasDesiredLook = true;
    }

    private boolean reachedWaypoint(int i) {
        BlockPos wpPos = waypoints.get(i);
        ServerWorld world = bot.getServerWorld();
        if (world.isChunkLoaded(wpPos)) {
            BlockState st = world.getBlockState(wpPos);
            // Never advance past a closed door waypoint before opening and stepping through it!
            if (st.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock) {
                if (!st.get(dev.doctor4t.wathe.block.DoorPartBlock.OPEN)) {
                    return false;
                }
                Vec3d wp = wpPos.toCenterPos();
                double wdx = wp.x - bot.getX();
                double wdz = wp.z - bot.getZ();
                return wdx * wdx + wdz * wdz <= 0.48 * 0.48;
            }
            if (st.getBlock() instanceof net.minecraft.block.DoorBlock
                    && !st.get(net.minecraft.block.DoorBlock.OPEN)) {
                return false;
            }
        }
        Vec3d wp = wpPos.toCenterPos();
        double wdx = wp.x - bot.getX();
        double wdz = wp.z - bot.getZ();
        return wdx * wdx + wdz * wdz <= WAYPOINT_REACH_SQ;
    }

    /**
     * Failsafe for path following: if the bot barely moves over a window of ticks
     * while following a path, skip the stubborn waypoint; after too many skips,
     * drop the path entirely and fall back to direct steering (where the regular
     * stuck recovery takes over).
     */
    private void tickWaypointProgress() {
        if (wpProgressAnchor == null) {
            wpProgressAnchor = bot.getPos();
            wpProgressTicks = 0;
            return;
        }
        wpProgressTicks++;
        if (wpProgressTicks < WP_PROGRESS_WINDOW) return;
        wpProgressTicks = 0;
        double ax = wpProgressAnchor.x;
        double az = wpProgressAnchor.z;
        double movedSq = (ax - bot.getX()) * (ax - bot.getX()) + (az - bot.getZ()) * (az - bot.getZ());
        wpProgressAnchor = bot.getPos();
        if (movedSq < WP_MIN_PROGRESS_SQ) {
            wpSkipStrikes++;
            LOGGER.info("[wathebots] {} skipping stubborn waypoint {}/{} on path (moved {} in {}t)",
                    bot.getName().getString(), wpIndex + 1,
                    waypoints == null ? 0 : waypoints.size(),
                    String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(movedSq)), WP_PROGRESS_WINDOW);
            if (waypoints == null || wpSkipStrikes >= WP_MAX_SKIPS || wpIndex >= waypoints.size() - 1) {
                clearWaypoints();
            } else {
                wpIndex++;
            }
        }
    }

    private void applySmoothLook(float maxDegPerTick) {
        float curYaw = bot.getYaw();
        float curPitch = bot.getPitch();
        float dyaw = MathHelper.wrapDegrees(desiredYaw - curYaw);
        float dpitch = desiredPitch - curPitch;

        float stepYaw = MathHelper.clamp(dyaw * 0.45f, -maxDegPerTick, maxDegPerTick);
        if (Math.abs(dyaw) < 0.8f) stepYaw = dyaw;
        float stepPitch = MathHelper.clamp(dpitch * 0.4f, -maxDegPerTick * 0.7f, maxDegPerTick * 0.7f);
        if (Math.abs(dpitch) < 0.8f) stepPitch = dpitch;

        actionPack.look(curYaw + stepYaw, MathHelper.clamp(curPitch + stepPitch, -75.0f, 75.0f));
    }

    /**
     * Advance steering by one server tick.
     *
     * @return {@code true} if the bot has reached its target or abandoned it after
     *         getting stuck.
     */
    public boolean tick() {
        if (doorCooldownTicks > 0) doorCooldownTicks--;
        if (hallwayPhraseCooldown > 0) hallwayPhraseCooldown--;

        // Tight-hallway yielding: step aside and press against the wall/doorway while another player passes
        if (yieldTicks > 0) {
            yieldTicks--;
            actionPack.setSprinting(false);
            actionPack.setForward(0.0f);
            actionPack.setStrafing(yieldStrafe);
            tickIdleLook();
            return false;
        }

        if (backoffTicks > 0) {
            backoffTicks--;
            actionPack.setSprinting(false);
            actionPack.setForward(-0.7f);
            actionPack.setStrafing(backoffStrafe);
            tickIdleLook();
            if (backoffTicks == 0) {
                stop();
                return true;
            }
            return false;
        }

        if (target == null) {
            tickIdleLook();
            return true;
        }

        // --- nav-grid waypoint following: the active waypoint temporarily becomes the goal ---
        Vec3d goal = target;
        boolean followingPath = false;
        if (waypoints != null) {
            if (wpIndex >= waypoints.size()) {
                clearWaypoints();
            } else {
                followingPath = true;
                while (wpIndex < waypoints.size() - 1 && reachedWaypoint(wpIndex)) wpIndex++;
                goal = waypoints.get(wpIndex).toCenterPos();
                if (wpIndex == waypoints.size() - 1 && reachedWaypoint(wpIndex)) {
                    // final waypoint reached — hand back to the direct-target arrival logic
                    clearWaypoints();
                    goal = target;
                    followingPath = false;
                } else {
                    tickWaypointProgress();
                }
            }
        }

        double dx = goal.x - bot.getX();
        double dz = goal.z - bot.getZ();
        double horizDistSq = dx * dx + dz * dz;

        if (!followingPath && horizDistSq <= ARRIVAL_DIST_SQ) {
            stop();
            return true;
        }

        // Open closed doors right in front of the bot (or directly on our active path waypoint).
        // Exterior TrainDoorBlocks are locked while the train is moving (crowbar-only),
        // but open freely by hand when stationary in the lobby (speed == 0).
        if (doorCooldownTicks == 0 && !suppressDoorAutoOpen) {
            ServerWorld doorWorld = bot.getServerWorld();
            boolean trainMoving = dev.doctor4t.wathe.cca.GameWorldComponent.KEY.get(doorWorld).isRunning()
                    && dev.doctor4t.wathe.cca.TrainWorldComponent.KEY.get(doorWorld).getSpeed() > 0;
            Optional<BlockPos> door = NavTargets.findClosedDoorAhead(bot);
            // Also check active/next path waypoint so bots turning from a platform into a train door open it immediately
            if (door.isEmpty() && followingPath && waypoints != null) {
                int maxCheck = Math.min(waypoints.size() - 1, wpIndex + 1);
                for (int wi = wpIndex; wi <= maxCheck; wi++) {
                    BlockPos wp = waypoints.get(wi);
                    if (!doorWorld.isChunkLoaded(wp)) continue;
                    if (bot.getEyePos().squaredDistanceTo(wp.toCenterPos()) > 3.4 * 3.4) continue;
                    BlockState wSt = doorWorld.getBlockState(wp);
                    if (wSt.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock) {
                        BlockPos lower = NavTargets.lowerSmallDoorPos(doorWorld, wp);
                        BlockState lSt = doorWorld.getBlockState(lower);
                        if (lSt.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock
                                && !lSt.get(dev.doctor4t.wathe.block.DoorPartBlock.OPEN)) {
                            door = Optional.of(lower);
                            break;
                        }
                    } else if (wSt.getBlock() instanceof net.minecraft.block.DoorBlock) {
                        BlockPos lower = NavTargets.lowerVanillaDoorPos(doorWorld, wp);
                        BlockState lSt = doorWorld.getBlockState(lower);
                        if (lSt.getBlock() instanceof net.minecraft.block.DoorBlock
                                && !lSt.get(net.minecraft.block.DoorBlock.OPEN)) {
                            door = Optional.of(lower);
                            break;
                        }
                    }
                }
            }
            if (door.isPresent()) {
                BlockPos d = door.get();
                var navGrid = redero.wathebots.nav.NavGridManager.get();
                BlockState dState = doorWorld.getBlockState(d);
                boolean isTrainDoor = dState.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock;
                // Only block TrainDoorBlock / exterior roof doors when the train is moving (in-game)
                if (trainMoving && (isTrainDoor
                        || (navGrid != null && (navGrid.isExteriorRoofDoor(d) || navGrid.isTrainDoor(d))))) {
                    door = Optional.empty();
                }
            }
            if (door.isPresent()) {
                BlockPos d = door.get();
                BlockState targetDoorState = doorWorld.getBlockState(d);
                boolean isStationaryTrainDoor = !trainMoving
                        && targetDoorState.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock;
                if (NavTargets.isJammedDoor(doorWorld, d)) {
                    doorCooldownTicks = DOOR_COOLDOWN_TICKS;
                    backoffTicks = BACKOFF_DURATION_TICKS;
                    backoffStrafe = bot.getRandom().nextBoolean() ? 0.7f : -0.7f;
                    actionPack.setSprinting(false);
                    return false;
                }
                if (!isStationaryTrainDoor && "keys".equalsIgnoreCase(BotConfig.get().doorMode) && !tryEquipDoorKey(d)) {
                    // Fallback: if trapped inside another player's cabin, press the custom door-side exit button
                    Optional<BlockPos> exitBtn = NavTargets.findDoorExitButton(doorWorld, d);
                    if (exitBtn.isPresent()) {
                        BlockPos btn = exitBtn.get();
                        setDesiredLookAt(btn.toCenterPos());
                        applySmoothLook(ALERT_TURN_SPEED);
                        NavTargets.interactBlock(bot, btn);
                        doorCooldownTicks = DOOR_COOLDOWN_TICKS;
                        return false;
                    }
                    doorCooldownTicks = DOOR_COOLDOWN_TICKS;
                    backoffTicks = BACKOFF_DURATION_TICKS;
                    backoffStrafe = bot.getRandom().nextBoolean() ? 0.7f : -0.7f;
                    actionPack.setSprinting(false);
                    return false;
                }
                setDesiredLookAt(new Vec3d(d.getX() + 0.5, d.getY() + 0.9, d.getZ() + 0.5));
                applySmoothLook(ALERT_TURN_SPEED);
                if (targetDoorState.getBlock() instanceof net.minecraft.block.DoorBlock) {
                    // Use exact BlockPos interaction on vanilla doors so we never accidentally slam an open double-door partner shut!
                    BlockPos lower = NavTargets.lowerVanillaDoorPos(doorWorld, d);
                    BlockState lowerSt = doorWorld.getBlockState(lower);
                    if (lowerSt.getBlock() instanceof net.minecraft.block.DoorBlock
                            && !lowerSt.get(net.minecraft.block.DoorBlock.OPEN)) {
                        NavTargets.interactBlock(bot, lower);
                    }
                    // Also swing open the paired leaf of a double door so bots use the full 2-block-wide opening
                    NavTargets.findDoubleDoorPartner(doorWorld, lower).ifPresent(partner -> {
                        BlockState pSt = doorWorld.getBlockState(partner);
                        if (pSt.getBlock() instanceof net.minecraft.block.DoorBlock
                                && !pSt.get(net.minecraft.block.DoorBlock.OPEN)) {
                            NavTargets.interactBlock(bot, partner);
                        }
                    });
                    doorCooldownTicks = 12;
                } else if (isStationaryTrainDoor) {
                    // Stationary lobby TrainDoorBlock: use exact BlockPos interaction (supports lower/upper LOS
                    // from a slightly lower platform and never accidentally closes an already-open train door!)
                    BlockPos lower = NavTargets.lowerSmallDoorPos(doorWorld, d);
                    BlockState lowerSt = doorWorld.getBlockState(lower);
                    if (lowerSt.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock
                            && !lowerSt.get(dev.doctor4t.wathe.block.DoorPartBlock.OPEN)) {
                        NavTargets.interactDoorBlock(doorWorld, bot, lower);
                    }
                    doorCooldownTicks = 12;
                } else if (Math.abs(MathHelper.wrapDegrees(desiredYaw - bot.getYaw())) <= 28.0f) {
                    actionPack.start(ActionType.USE, Action.once());
                    doorCooldownTicks = DOOR_COOLDOWN_TICKS;
                    BlockState opened = doorWorld.getBlockState(d);
                    // Only close interior cabin doors behind us — never close exterior vestibule doors!
                    if (opened.getBlock() instanceof SmallDoorBlock
                            && !(opened.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock)) {
                        pendingCloseCabinDoor = d;
                    }
                }
            }
        }

        // Close cabin door behind us once we have stepped through it (1.6–3.2 blocks past)
        if (pendingCloseCabinDoor != null && doorCooldownTicks == 0) {
            double dSq = bot.squaredDistanceTo(pendingCloseCabinDoor.toCenterPos());
            if (dSq > 3.5 * 3.5) {
                pendingCloseCabinDoor = null;
            } else if (dSq >= 1.6 * 1.6) {
                ServerWorld world = bot.getServerWorld();
                BlockState st = world.getBlockState(pendingCloseCabinDoor);
                if (st.getBlock() instanceof SmallDoorBlock
                        && !(st.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock)
                        && st.get(dev.doctor4t.wathe.block.DoorPartBlock.OPEN)
                        && !NavTargets.isJammedDoor(world, pendingCloseCabinDoor)) {
                    setDesiredLookAt(pendingCloseCabinDoor.toCenterPos());
                    applySmoothLook(ALERT_TURN_SPEED);
                    if (Math.abs(MathHelper.wrapDegrees(desiredYaw - bot.getYaw())) <= 32.0f) {
                        NavTargets.interactBlock(bot, pendingCloseCabinDoor);
                        doorCooldownTicks = DOOR_COOLDOWN_TICKS;
                        pendingCloseCabinDoor = null;
                    }
                } else {
                    pendingCloseCabinDoor = null;
                }
            }
        }

        // Check for a head-on encounter in a tight hallway: yield by stepping against the wall/doorway
        if (checkHallwayYield()) {
            return false;
        }

        // Smooth doorway centering for both WATHE doors and vanilla single/double doors:
        // guides bots through the wide center seam of double doors and away from open hinge leaves
        ServerWorld steerWorld = bot.getServerWorld();
        Vec3d doorGoal = goal;
        boolean passingDoor = false;
        boolean passingDoubleDoor = false;
        BlockPos curPos = bot.getBlockPos();
        BlockState curState = steerWorld.getBlockState(curPos);
        BlockPos activeWp = (followingPath && waypoints != null && wpIndex < waypoints.size())
                ? waypoints.get(wpIndex) : null;
        BlockState wpState = activeWp != null && steerWorld.isChunkLoaded(activeWp)
                ? steerWorld.getBlockState(activeWp) : null;

        if (curState.getBlock() instanceof net.minecraft.block.DoorBlock) {
            passingDoor = true;
            passingDoubleDoor = NavTargets.findDoubleDoorPartner(steerWorld, curPos).isPresent();
            Vec3d passPt = NavTargets.vanillaDoorPassPoint(steerWorld, curPos, bot.getPos(), goal.y);
            if (Math.hypot(passPt.x - bot.getX(), passPt.z - bot.getZ()) >= 0.22) {
                doorGoal = passPt;
            }
        } else if (wpState != null && wpState.getBlock() instanceof net.minecraft.block.DoorBlock
                && bot.squaredDistanceTo(activeWp.toCenterPos()) <= 3.0 * 3.0) {
            passingDoor = true;
            passingDoubleDoor = NavTargets.findDoubleDoorPartner(steerWorld, activeWp).isPresent();
            doorGoal = NavTargets.vanillaDoorPassPoint(steerWorld, activeWp, bot.getPos(), goal.y);
        } else if (curState.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock) {
            passingDoor = true;
            doorGoal = new Vec3d(curPos.getX() + 0.5, goal.y, curPos.getZ() + 0.5);
            if (Math.hypot(doorGoal.x - bot.getX(), doorGoal.z - bot.getZ()) < 0.35) {
                doorGoal = goal;
            }
        } else if (wpState != null && wpState.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock
                && bot.squaredDistanceTo(activeWp.toCenterPos()) <= 2.4 * 2.4) {
            passingDoor = true;
            doorGoal = new Vec3d(activeWp.getX() + 0.5, goal.y, activeWp.getZ() + 0.5);
        }

        // Compute desired direction vector + local separation from nearby players (softened in doorways so bots don't get shoved into frames)
        Vec3d moveDir = new Vec3d(doorGoal.x - bot.getX(), 0.0, doorGoal.z - bot.getZ()).normalize();
        Vec3d sep = computeSeparation();
        if (sep.lengthSquared() > 0.001) {
            double sepWeight = passingDoor ? (passingDoubleDoor ? 0.50 : 0.30) : 0.95;
            moveDir = moveDir.add(sep.multiply(sepWeight)).normalize();
        }

        // Obstacle feelers: gently deflect around chairs, stools, tables, and wall corners
        // (disabled while cleanly aligned through a doorway so feelers never bounce off the jamb into the door leaf)
        double desiredAngle = Math.atan2(moveDir.z, moveDir.x);
        if (!passingDoor && isBlockedAhead(desiredAngle, 0.95)) {
            double leftAngle = desiredAngle - Math.toRadians(42);
            double rightAngle = desiredAngle + Math.toRadians(42);
            double wideLeft = desiredAngle - Math.toRadians(76);
            double wideRight = desiredAngle + Math.toRadians(76);
            boolean leftClear = !isBlockedAhead(leftAngle, 1.0);
            boolean rightClear = !isBlockedAhead(rightAngle, 1.0);

            if (leftClear && !rightClear) {
                desiredAngle = leftAngle;
                feelerBias = -1.0f;
            } else if (rightClear && !leftClear) {
                desiredAngle = rightAngle;
                feelerBias = 1.0f;
            } else if (leftClear && rightClear) {
                desiredAngle = feelerBias >= 0 ? rightAngle : leftAngle;
            } else if (!isBlockedAhead(wideLeft, 0.95)) {
                desiredAngle = wideLeft;
                feelerBias = -1.0f;
            } else if (!isBlockedAhead(wideRight, 0.95)) {
                desiredAngle = wideRight;
                feelerBias = 1.0f;
            }
            moveDir = new Vec3d(Math.cos(desiredAngle), 0.0, Math.sin(desiredAngle));
        }

        // Smoothly turn head toward the steering direction
        Vec3d lookPoint = bot.getPos().add(moveDir.multiply(4.0)).add(0, bot.getStandingEyeHeight() - 0.15, 0);
        setDesiredLookAt(lookPoint);
        applySmoothLook(WALK_TURN_SPEED);

        // Project moveDir onto the bot's actual facing so movement feels natural even mid-turn
        double yawRad = Math.toRadians(bot.getYaw());
        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        double rightX = -Math.cos(yawRad);
        double rightZ = -Math.sin(yawRad);
        float forward = (float) MathHelper.clamp(moveDir.x * fwdX + moveDir.z * fwdZ, -0.4, 1.0);
        float strafe = (float) MathHelper.clamp(moveDir.x * rightX + moveDir.z * rightZ, -0.85, 0.85);
        // Subtle organic strafe weave so bots don't march in dead-straight robotic lines (paused inside doorways)
        if (!passingDoor && gaitAmplitude > 0.0f && forward > 0.5f && backoffTicks == 0 && yieldTicks == 0) {
            gaitTick++;
            float weave = (float) Math.sin(gaitTick * 0.12) * gaitAmplitude;
            strafe = MathHelper.clamp(strafe + weave, -0.85f, 0.85f);
        }

        actionPack.setForward(forward);
        actionPack.setStrafing(strafe);
        actionPack.setSprinting(allowSprint && horizDistSq > SPRINT_DIST_SQ && forward > 0.7f);

        // Stuck detection: strafe around furniture on strike 1, back off & re-target on strike 2
        stuckWindowTicks++;
        if (stuckWindowTicks >= STUCK_WINDOW_TICKS) {
            Vec3d now = bot.getPos();
            if (stuckAnchor != null && now.squaredDistanceTo(stuckAnchor) < STUCK_MIN_MOVE_SQ) {
                stuckStrikes++;
                if (stuckStrikes == 1) {
                    float slide = feelerBias != 0 ? feelerBias * 0.85f : (bot.getRandom().nextBoolean() ? 0.85f : -0.85f);
                    actionPack.setStrafing(slide);
                    backoffStrafe = slide;
                } else {
                    // Item 3.3 / P5B3 F2: nav-clamped stuck recovery with per-target give-up escalation
                    var grid = redero.wathebots.nav.NavGridManager.get();
                    BlockPos safe = grid != null
                            ? grid.nearestClearWalkable(bot.getServerWorld(), bot.getBlockPos(), 4, lastSnapPos)
                            : null;
                    if (safe == null && grid != null) {
                        safe = grid.nearestWalkable(bot.getBlockPos(), 4);
                    }
                    long tickNow = bot.getServerWorld().getTime();
                    boolean repeatedSpot = safe != null && safe.equals(lastSnapPos);
                    consecutiveSnaps++;

                    if (consecutiveSnaps >= 2 || repeatedSpot) {
                        // Escalate: abandon unreachable goal instead of snapping in place forever
                        if (tickNow - lastSnapLogTick >= 100L) {
                            String extra = suppressedSnapLogs > 0 ? " (suppressed " + suppressedSnapLogs + ")" : "";
                            redero.wathebots.WatheBots.LOGGER.info(
                                    "[wathebots] {} stuck give-up after {} snaps near {}{}",
                                    bot.getName().getString(),
                                    consecutiveSnaps,
                                    safe != null ? safe.toShortString() : bot.getBlockPos().toShortString(),
                                    extra);
                            lastSnapLogTick = tickNow;
                            suppressedSnapLogs = 0;
                        } else {
                            suppressedSnapLogs++;
                        }
                        if (onStuckGiveUp != null) {
                            onStuckGiveUp.run();
                        } else {
                            stop();
                        }
                    } else if (safe != null) {
                        bot.teleport(bot.getServerWorld(),
                                safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5,
                                bot.getYaw(), bot.getPitch());
                        bot.velocityModified = true;
                        clearWaypoints();
                        stuckStrikes = 0;
                        lastSnapPos = safe.toImmutable();
                        actionPack.setSprinting(false);
                        if (tickNow - lastSnapLogTick >= 100L) {
                            String extra = suppressedSnapLogs > 0 ? " (suppressed " + suppressedSnapLogs + ")" : "";
                            redero.wathebots.WatheBots.LOGGER.info(
                                    "[wathebots] {} stuck snap+repath to {}{}",
                                    bot.getName().getString(), safe.toShortString(), extra);
                            lastSnapLogTick = tickNow;
                            suppressedSnapLogs = 0;
                        } else {
                            suppressedSnapLogs++;
                        }
                        if (onRequestRepath != null) onRequestRepath.run();
                    } else {
                        backoffTicks = BACKOFF_DURATION_TICKS;
                        backoffStrafe = bot.getRandom().nextBoolean() ? 0.7f : -0.7f;
                        actionPack.setSprinting(false);
                    }
                }
            } else {
                stuckStrikes = 0;
                consecutiveSnaps = 0;
                lastSnapPos = null;
            }
            stuckAnchor = now;
            stuckWindowTicks = 0;
        }

        return false;
    }

    /**
     * In tight luxury-train hallways where walls sit closely on both sides, if another
     * alive player is approaching head-on within 2.8b, one player deterministically
     * steps sideways against the wall/door recess so the other can squeeze past.
     */
    private boolean checkHallwayYield() {
        double yawRad = Math.toRadians(bot.getYaw());
        double fwdAngle = Math.atan2(Math.cos(yawRad), -Math.sin(yawRad));
        boolean tightLeft = isBlockedAhead(fwdAngle - Math.PI * 0.5, 1.15);
        boolean tightRight = isBlockedAhead(fwdAngle + Math.PI * 0.5, 1.15);
        if (!tightLeft || !tightRight) return false;

        double fwdX = -Math.sin(yawRad);
        double fwdZ = Math.cos(yawRad);
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            double dx = other.getX() - bot.getX();
            double dz = other.getZ() - bot.getZ();
            double distSq = dx * dx + dz * dz;
            if (distSq > 2.8 * 2.8 || distSq < 0.01) continue;
            double dist = Math.sqrt(distSq);
            double dotAhead = (dx * fwdX + dz * fwdZ) / dist;
            if (dotAhead < 0.65) continue; // not directly in front of us

            // Deterministic tie-breaker so only one of two bots yields
            if (bot.getUuid().compareTo(other.getUuid()) > 0) {
                yieldTicks = 28 + bot.getRandom().nextInt(18);
                // Prefer stepping into a doorway recess if one side is slightly deeper
                boolean leftDeeper = !isBlockedAhead(fwdAngle - Math.PI * 0.5, 0.85);
                boolean rightDeeper = !isBlockedAhead(fwdAngle + Math.PI * 0.5, 0.85);
                if (leftDeeper && !rightDeeper) {
                    yieldStrafe = -0.85f;
                } else if (rightDeeper && !leftDeeper) {
                    yieldStrafe = 0.85f;
                } else {
                    yieldStrafe = bot.getRandom().nextBoolean() ? 0.8f : -0.8f;
                }
                setDesiredLookAt(other.getEyePos());
                actionPack.setSprinting(false);
                actionPack.setForward(0.0f);
                actionPack.setStrafing(yieldStrafe);
                // Only say hallway-passing phrases when actually standing in a corridor cell (not inside a cabin!)
                var grid = redero.wathebots.nav.NavGridManager.get();
                boolean inRealHallway = grid != null
                        && (grid.flagsAt(bot.getBlockX(), bot.getBlockY(), bot.getBlockZ())
                                & redero.wathebots.nav.TrainNavGrid.F_CORRIDOR) != 0;
                if (inRealHallway && onHallwayYield != null && hallwayPhraseCooldown == 0) {
                    hallwayPhraseCooldown = 140;
                    onHallwayYield.run();
                }
                return true;
            }
        }
        return false;
    }

    /** Push gently away from nearby alive players so bots don't collide and stack. */
    private Vec3d computeSeparation() {
        double sx = 0.0;
        double sz = 0.0;
        double rSq = SEPARATION_RADIUS * SEPARATION_RADIUS;
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            double dx = bot.getX() - other.getX();
            double dz = bot.getZ() - other.getZ();
            double dSq = dx * dx + dz * dz;
            if (dSq > 0.0001 && dSq < rSq) {
                double d = Math.sqrt(dSq);
                double weight = (SEPARATION_RADIUS - d) / SEPARATION_RADIUS;
                sx += (dx / d) * weight;
                sz += (dz / d) * weight;
            }
        }
        return new Vec3d(sx, 0.0, sz);
    }

    /** Check whether walking {@code dist} blocks along {@code angleRad} hits a solid block/chair OR drops off a train edge. */
    private boolean isBlockedAhead(double angleRad, double dist) {
        ServerWorld world = bot.getServerWorld();
        double px = bot.getX() + Math.cos(angleRad) * dist;
        double pz = bot.getZ() + Math.sin(angleRad) * dist;
        BlockPos feet = BlockPos.ofFloored(px, bot.getY() + 0.25, pz);
        BlockPos head = feet.up();
        if (!world.isChunkLoaded(feet)) return false;
        BlockState feetState = world.getBlockState(feet);
        // Treat closed doors as passable for feelers (the door opener handles them)
        if (feetState.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock
                || feetState.getBlock() instanceof net.minecraft.block.DoorBlock) {
            return false;
        }
        if (!redero.wathebots.nav.TrainNavGrid.fitsPlayerInCell(
                feetState.getCollisionShape(world, feet),
                world.getBlockState(head).getCollisionShape(world, head))) {
            return true;
        }
        // Ledge guard: prevent walking off the open outside carriage OR train roof edge into the void
        BlockPos below = feet.down();
        boolean hasFloor = !feetState.getCollisionShape(world, feet).isEmpty()
                || !world.getBlockState(below).getCollisionShape(world, below).isEmpty();
        if (!hasFloor && bot.getY() < 125.0) {
            BlockPos below2 = below.down();
            hasFloor = !world.getBlockState(below2).getCollisionShape(world, below2).isEmpty();
        }
        return !hasFloor;
    }

    /**
     * In {@code keys} door mode, check whether a {@link SmallDoorBlock} requires a key.
     * Returns {@code true} if the door is unlocked or a matching key/lockpick was equipped.
     */
    private boolean tryEquipDoorKey(BlockPos pos) {
        ServerWorld world = bot.getServerWorld();
        BlockState state = world.getBlockState(pos);
        if (!(state.getBlock() instanceof SmallDoorBlock)) return true;
        BlockPos lower = state.get(SmallDoorBlock.HALF) == DoubleBlockHalf.LOWER ? pos : pos.down();
        if (!(world.getBlockEntity(lower) instanceof SmallDoorBlockEntity doorBe)) return true;
        if (doorBe.isOpen()) return true;
        if (doorBe.isJammed()) return false;
        String keyName = doorBe.getKeyName();
        if (keyName == null || keyName.isEmpty()) return true;

        int keySlot = WatheActions.equipFromInventory(bot, stack -> {
            if (!stack.isOf(WatheItems.KEY)) return false;
            LoreComponent lore = stack.get(DataComponentTypes.LORE);
            return lore != null && !lore.lines().isEmpty()
                    && lore.lines().getFirst().getString().equals(keyName);
        });
        if (keySlot >= 0) {
            if (onEquipKey != null) onEquipKey.run();
            return true;
        }
        int pickSlot = WatheActions.equipFromInventory(bot, stack -> stack.isOf(WatheItems.LOCKPICK));
        if (pickSlot >= 0) {
            if (onEquipKey != null) onEquipKey.run();
            return true;
        }
        return false;
    }
}
