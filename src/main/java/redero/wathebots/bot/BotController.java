package redero.wathebots.bot;

import carpet.patches.EntityPlayerMPFake;
import dev.doctor4t.wathe.api.Role;
import dev.doctor4t.wathe.cca.GameWorldComponent;
import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import dev.doctor4t.wathe.cca.PlayerMoodComponent;
import dev.doctor4t.wathe.index.WatheItems;
import net.minecraft.block.BlockState;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.shape.VoxelShape;
import redero.wathebots.bot.movement.NavTargets;
import redero.wathebots.bot.movement.Steering;
import redero.wathebots.config.BotConfig;
import redero.wathebots.nav.AsyncPathfinder;
import redero.wathebots.nav.NavGridManager;
import redero.wathebots.nav.TrainNavGrid;
import redero.wathebots.role.InnocentBehavior;
import redero.wathebots.role.KillerBehavior;
import redero.wathebots.role.RoleBehavior;
import redero.wathebots.role.VigilanteBehavior;
import redero.wathebots.speech.SpeechScheduler.Priority;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * One bot: its fake player, perception memory, current game phase, movement driver
 * and role behavior.
 */
public class BotController {
    private static final int SIGHT_SCAN_INTERVAL = 15;

    public final EntityPlayerMPFake bot;
    public final String name;
    public final Random random;
    public final BotPersonality personality;
    public final Steering steering;
    public final BotMemory memory = new BotMemory();

    public BotPhase phase = BotPhase.LOBBY;
    public Role role;

    private enum ActivityGoal {
        /** Travel to a social lounge/bar or cabin in another car. */
        VISIT_CAR,
        /** Find a nearby couch/bar stool and sit down for a while. */
        SIT_LOUNGE,
        /** Pause calmly in an open social/cabin area and glance around smoothly. */
        LINGER,
        /** Low/moderate-priority mood task: head to an open-sky spot for fresh air. */
        FRESH_AIR,
        /** Low/moderate-priority mood task: grab food from a platter and eat it. */
        EAT,
        /** Low/moderate-priority mood task: grab a drink from a tray and drink it. */
        DRINK,
        /** Low/moderate-priority mood task: sleep in own cabin bed (or nearby unoccupied bed). */
        SLEEP
    }

    private RoleBehavior behavior;
    private int age;
    private int scanOffset;
    private int pauseTicks;
    private int nextLobbyLookTick;
    private int reboardTicks;
    private Vec3d reboardTarget;
    private int lobbyRepathTicks;
    private Vec3d lobbyProgressAnchor;
    private int lobbyStuckRetries;
    private boolean lobbySettled;
    private int lobbySettleTicks;
    private BlockPos lobbySeatTarget;

    // Long-term activity goal state
    private ActivityGoal activityGoal = ActivityGoal.VISIT_CAR;
    private BlockPos targetSeat;
    private BlockPos targetTaskPos;
    private BlockPos homeDoorPos;
    private int consumeTicks;
    private int goalTimerTicks;
    private int nextIdleLookTick;
    private int nextSocialTalkTick;

    // Exterior roof-climb / ledge-ambush state machine
    private enum RoofPhase {
        NONE, APPROACH_INSIDE, OPEN_DOOR, STEP_OUTSIDE, SLIDE_TO_LADDER, CLIMB_LADDER,
        STEP_ONTO_ROOF, STEP_TO_GANGWAY, STEP_TO_CENTER, AMBUSH_LEDGE, AMBUSH_STRIKE
    }
    private RoofPhase roofPhase = RoofPhase.NONE;
    private TrainNavGrid.RoofRoute roofRoute;
    private boolean roofForceOpen;
    private boolean roofAmbushOnly;
    private int roofTimerTicks;
    private UUID ambushTargetId;
    private int ambushWindupTicks;
    private int ambushTargetWindup;

    // Guaranteed non-killer revolver drop check (runs 2 ticks after WATHE's 4-tick Scheduler drop)
    private int pendingRevolverDropTicks;

    // Item 5.2 / 5.4: explicit held-item window & contraband watchdog
    private int allowHeldItemTicks;
    private int contrabandHeldNoWindowTicks;
    private int watchdogCooldownTicks;

    // Item 6.2: per-target cooldown for SAW_OUTSIDE suspicion clues
    private final Map<UUID, Long> outsideSpotCooldown = new HashMap<>();

    // LLM-driven social/investigation directives (from [ACTION:...] tags)
    private UUID llmFollowId;
    private int llmFollowTicks;
    private Vec3d llmInvestigatePos;
    private int llmInvestigateTicks;

    // Seat re-sit guard: after leaving a seat (timer expiry OR forced dismount,
    // e.g. a killer breaking off a stalk) the bot remembers it and ignores both
    // that seat and new SIT_LOUNGE goals for a short cooldown while it walks away.
    private boolean seated;
    private BlockPos lastSeatPos;
    private int seatCooldownTicks;

    // Async nav-grid path state (AsyncPathfinder)
    private BlockPos navGoal; // snapped goal of the pending/active path request

    // Un-bury / suffocation guard (eye-in-block sampling, see tickUnburyGuard)
    private int unburyCounter;
    private int buriedSamples;
    private Vec3d lastSafePos;
    // P5B3 F1: wall-rescue cooldown, same-cell escalation & log rate-limit
    private long wallRescueCooldownUntilTick = 0L;
    private long lastWallRescueTick = Long.MIN_VALUE / 4;
    private long lastWallRescueLogTick = Long.MIN_VALUE / 4;
    private int suppressedWallRescueLogs = 0;
    private BlockPos lastWallRescueCell;
    private int sameCellWallRescues = 0;
    // P5B3 F2: unreachable goal blacklist + PARTIAL-path strike escalation
    private static final long UNREACHABLE_GOAL_TTL_TICKS = 20L * 30L;
    private final Map<BlockPos, Long> unreachableGoals = new HashMap<>();
    private BlockPos lastPartialGoalBucket;
    private int consecutivePartialStrikes = 0;
    private long lastPartialLogTick = Long.MIN_VALUE / 4;

    // Peace-sign mirroring (crouch-spam detection for nearby players)
    private final Map<UUID, Boolean> lastSneakState = new HashMap<>();
    private final Map<UUID, Integer> sneakTapCount = new HashMap<>();
    private final Map<UUID, Integer> sneakTapWindow = new HashMap<>();
    private final Map<UUID, Integer> greetingCooldown = new HashMap<>();

    // 1-on-1 isolation unease (alone with just 1 other alive player in FOV)
    public UUID tenseWithUuid;

    // P5c: provisional conversation focus lock + visited area trail + last witnessed body/clue position
    private UUID conversationFocusId;
    private long conversationFocusUntilTick = 0L;
    private final java.util.Deque<String> visitedAreas = new java.util.ArrayDeque<>(6);
    private Vec3d lastBodyOrCluePos;

    // P5B4: fair self-poison awareness & tainted food/drink/bed avoidance (never reads poisoner UUID)
    private BlockPos lastConsumedPos;
    private String lastConsumedType;
    private String lastConsumedArea;
    private long lastConsumedTick = Long.MIN_VALUE / 4;
    private boolean wasPoisoned = false;
    private final Map<BlockPos, Long> poisonedAvoidBlocks = new HashMap<>();
    private final Map<String, Long> poisonedAvoidAreas = new HashMap<>();

    public BotController(EntityPlayerMPFake bot) {
        this.bot = bot;
        this.name = bot.getName().getString();
        this.random = new Random(bot.getUuid().getLeastSignificantBits() ^ System.nanoTime());
        this.personality = new BotPersonality(this.random);
        this.steering = new Steering(bot);
        float gaitAmp = switch (this.personality.gait) {
            case DIRECT -> 0.0f;
            case STRAFE_CASUAL -> 0.22f;
            case SWAYING -> 0.34f;
        };
        this.steering.setGaitAmplitude(gaitAmp);
        this.steering.setOnHallwayYield(this::onHallwayYield);
        this.steering.setOnRequestRepath(() -> {
            if (phase == BotPhase.LOBBY) {
                lobbyRepathTicks = 40;
                return;
            }
            Vec3d t = steering.target();
            if (t != null) moveTo(t, false);
        });
        this.steering.setOnStuckGiveUp(this::onStuckGiveUp);
        this.steering.setOnEquipKey(() -> requestHoldItem(12));
        // Hash-seeded idle offsets so 8 bots never glance/small-talk on the same tick.
        this.nextIdleLookTick = this.random.nextInt(95);
        this.nextSocialTalkTick = 40 + this.random.nextInt(200);
        this.scanOffset = Math.abs(bot.getUuid().hashCode()) % SIGHT_SCAN_INTERVAL;
        this.nextLobbyLookTick = 40 + random.nextInt(80);
    }

    public ServerPlayerEntity player() {
        return bot;
    }

    public boolean isAlive() {
        return bot.isAlive();
    }

    /** called from WatheGameBridge on ON_FINISH_INITIALIZE — roles are assigned by now */
    /** Current chosen interior boarding spot in the lobby (used to spread bots out across the train). */
    public Vec3d lobbyTargetPos() {
        return reboardTarget;
    }

    public void onFinishInitialize(GameWorldComponent game) {
        this.role = game.getRole(bot);
        this.phase = BotPhase.IN_GAME;
        this.lobbySettled = false;
        this.lobbySettleTicks = 0;
        this.lobbySeatTarget = null;
        this.reboardTarget = null;
        this.memory.reset();
        if (bot.hasVehicle()) bot.stopRiding();
        this.seated = false;
        this.targetSeat = null;
        this.targetTaskPos = null;
        this.homeDoorPos = null;
        this.consumeTicks = 0;
        this.roofPhase = RoofPhase.NONE;
        this.roofRoute = null;
        this.roofTimerTicks = 0;
        this.ambushTargetId = null;
        this.ambushWindupTicks = 0;
        this.ambushTargetWindup = 0;
        this.pendingRevolverDropTicks = 0;
        this.allowHeldItemTicks = 0;
        this.contrabandHeldNoWindowTicks = 0;
        this.watchdogCooldownTicks = 0;
        this.outsideSpotCooldown.clear();
        this.unreachableGoals.clear();
        this.wallRescueCooldownUntilTick = 0L;
        this.sameCellWallRescues = 0;
        this.lastWallRescueCell = null;
        this.suppressedWallRescueLogs = 0;
        this.lastPartialGoalBucket = null;
        this.consecutivePartialStrikes = 0;
        this.llmFollowId = null;
        this.llmFollowTicks = 0;
        this.llmInvestigatePos = null;
        this.llmInvestigateTicks = 0;
        this.navGoal = null;
        this.buriedSamples = 0;
        this.lastSneakState.clear();
        this.sneakTapCount.clear();
        this.sneakTapWindow.clear();
        this.greetingCooldown.clear();
        this.tenseWithUuid = null;
        this.conversationFocusId = null;
        this.conversationFocusUntilTick = 0L;
        this.visitedAreas.clear();
        this.lastBodyOrCluePos = null;
        this.lastConsumedPos = null;
        this.lastConsumedType = null;
        this.lastConsumedArea = null;
        this.lastConsumedTick = Long.MIN_VALUE / 4;
        this.wasPoisoned = false;
        this.poisonedAvoidBlocks.clear();
        this.poisonedAvoidAreas.clear();
        AsyncPathfinder.cancel(bot.getUuid());
        this.steering.stop();
        redero.wathebots.game.WatheActions.enforceEmptyHand(bot, role != null && role.canUseKiller());
        // stagger first move so all bots don't bolt on the exact same tick
        this.pauseTicks = 20 + random.nextInt(60);

        if (role != null && role.canUseKiller()) {
            this.behavior = new KillerBehavior();
        } else if (role != null && role.identifier().getPath().contains("vigilante")) {
            this.behavior = new VigilanteBehavior();
        } else {
            this.behavior = new InnocentBehavior();
        }
        this.behavior.onStart(this);
        LOGGER.info("[wathebots] {} entered the game as {} ({})",
                name, role == null ? "?" : role.identifier(), behavior.getClass().getSimpleName());
    }

    public void onGameStart() {
        // ON_GAME_START fires just before initialize; phase completes in onFinishInitialize
        if (this.phase == BotPhase.LOBBY) {
            this.phase = BotPhase.IN_GAME;
            this.steering.stop();
        }
    }

    public void onGameStop() {
        this.phase = BotPhase.ENDED;
        if (bot.isSleeping()) bot.wakeUp();
        if (this.behavior != null) {
            this.behavior.onStop(this);
            this.behavior = null;
        }
        this.pendingRevolverDropTicks = 0;
        this.ambushWindupTicks = 0;
        this.ambushTargetWindup = 0;
        redero.wathebots.game.WatheActions.cancelKnifePrepare(bot);
        this.navGoal = null;
        AsyncPathfinder.cancel(bot.getUuid());
        this.steering.stop();
    }

    public void onFinishFinalize() {
        this.role = null;
        this.phase = BotPhase.LOBBY;
        if (this.behavior != null) {
            this.behavior.onStop(this);
            this.behavior = null;
        }
        this.memory.reset();
        BotReportBus.clear();
        this.steering.stop();
        this.pauseTicks = 0;
        this.reboardTicks = 0;
        this.reboardTarget = null;
        this.lobbyRepathTicks = 0;
        this.lobbyProgressAnchor = null;
        this.lobbyStuckRetries = 0;
        this.lobbySettled = false;
        this.lobbySettleTicks = 0;
        this.lobbySeatTarget = null;
        this.activityGoal = ActivityGoal.VISIT_CAR;
        this.targetSeat = null;
        this.targetTaskPos = null;
        this.homeDoorPos = null;
        this.consumeTicks = 0;
        this.roofPhase = RoofPhase.NONE;
        this.roofRoute = null;
        this.roofTimerTicks = 0;
        this.llmFollowId = null;
        this.llmFollowTicks = 0;
        this.llmInvestigatePos = null;
        this.llmInvestigateTicks = 0;
        this.goalTimerTicks = 0;
        this.seated = false;
        this.lastSeatPos = null;
        this.seatCooldownTicks = 0;
        this.navGoal = null;
        this.buriedSamples = 0;
        this.lastConsumedPos = null;
        this.lastConsumedType = null;
        this.lastConsumedArea = null;
        this.lastConsumedTick = Long.MIN_VALUE / 4;
        this.wasPoisoned = false;
        this.poisonedAvoidBlocks.clear();
        this.poisonedAvoidAreas.clear();
        AsyncPathfinder.cancel(bot.getUuid());
        if (bot.isSleeping()) bot.wakeUp();
        if (bot.hasVehicle()) bot.stopRiding();
        this.nextLobbyLookTick = age + 40 + random.nextInt(80);
    }

    /** per-server-tick dispatch (called by BotRegistry) */
    public void tick() {
        age++;
        if (seatCooldownTicks > 0) seatCooldownTicks--;
        if (!bot.isAlive() || bot.isSpectator()) {
            if (steering.hasTarget()) steering.stop();
            return;
        }

        tickUnburyGuard();

        switch (phase) {
            case LOBBY -> tickLobby();
            case IN_GAME -> tickInGame();
            case ENDED -> {
                if (steering.hasTarget()) steering.stop();
            }
        }
    }

    private void tickLobby() {
        // After a round ends (or on initial spawn), WATHE places players outside readyArea.
        // Pathfind cleanly out of the lobby, open stationary TrainDoorBlocks by hand, walk THROUGH
        // the train doors, and settle into a spread-out spot (or seat) well inside the train.
        if (BotConfig.get().autoReboardLobby) {
            try {
                ServerWorld world = bot.getServerWorld();
                Box ready = MapVariablesWorldComponent.KEY.get(world).getReadyArea();
                if (ready != null && (ready.maxX - ready.minX) > 2) {
                    boolean insideTrain = ready.contains(bot.getPos());
                    if (!insideTrain) {
                        lobbySettled = false;
                        lobbySettleTicks = 0;
                        lobbySeatTarget = null;
                        if (bot.hasVehicle()) bot.stopRiding();
                    }

                    // Keep navigating while outside the train OR while walking past the doorway to our interior spot
                    if (!insideTrain || !lobbySettled) {
                        boolean needPlan = (reboardTarget == null || !ready.contains(reboardTarget));
                        if (!insideTrain) {
                            reboardTicks++;
                        } else {
                            lobbySettleTicks++;
                        }
                        lobbyRepathTicks++;

                        // Once inside the train, check if we reached our chosen interior spot away from the doors
                        if (insideTrain && reboardTarget != null) {
                            double dx = reboardTarget.x - bot.getX();
                            double dz = reboardTarget.z - bot.getZ();
                            var navCheck = redero.wathebots.nav.LobbyNavigator.getOrBuild(world, bot.getBlockPos(), ready);
                            boolean blockingDoor = navCheck != null && navCheck.isNearDoor(bot.getBlockPos());
                            if ((dx * dx + dz * dz <= 1.25 * 1.25 && !blockingDoor)
                                    || (lobbySettleTicks >= 140 && !blockingDoor)
                                    || lobbySettleTicks >= 220) {
                                lobbySettled = true;
                                reboardTicks = 0;
                                lobbyRepathTicks = 0;
                                lobbyStuckRetries = 0;
                                lobbyProgressAnchor = null;
                                steering.stop();
                                // Optionally pick a free seat strictly inside the train so bots relax while waiting
                                if (random.nextFloat() < 0.55f) {
                                    NavTargets.findNearbySeat(world, bot, 5, random, null, personality.socialness)
                                            .filter(seat -> ready.contains(seat.toCenterPos()))
                                            .ifPresent(seat -> {
                                                lobbySeatTarget = seat;
                                                steering.setTarget(seat.toCenterPos(), false);
                                            });
                                }
                                return;
                            }
                        }

                        // Detect stall along lobby route every 40 ticks and recalculate a fresh multi-step path
                        if (lobbyProgressAnchor == null) {
                            lobbyProgressAnchor = bot.getPos();
                        } else if (lobbyRepathTicks >= 40) {
                            double movedSq = bot.getPos().squaredDistanceTo(lobbyProgressAnchor);
                            lobbyProgressAnchor = bot.getPos();
                            lobbyRepathTicks = 0;
                            if (movedSq < 0.70 * 0.70 || (!steering.hasWaypoints() && !insideTrain)) {
                                needPlan = true;
                                lobbyStuckRetries++;
                            }
                        }

                        if (needPlan) {
                            var lobbyNav = redero.wathebots.nav.LobbyNavigator.getOrBuild(world, bot.getBlockPos(), ready);
                            // Collect other bots' boarding targets so everyone spreads out inside the train
                            List<Vec3d> takenSpots = new ArrayList<>();
                            BotRegistry reg = BotRegistry.get();
                            if (reg != null) {
                                for (BotController other : reg.all()) {
                                    if (other != this && other.lobbyTargetPos() != null) {
                                        takenSpots.add(other.lobbyTargetPos());
                                    } else if (other != this && ready.contains(other.bot.getPos())) {
                                        takenSpots.add(other.bot.getPos());
                                    }
                                }
                            }
                            // Keep the existing boarding target on first stall so bots queuing at doors don't oscillate
                            BlockPos goalCell;
                            if (reboardTarget != null && ready.contains(reboardTarget) && lobbyStuckRetries < 2) {
                                goalCell = BlockPos.ofFloored(reboardTarget);
                            } else {
                                goalCell = lobbyNav != null
                                        ? lobbyNav.pickReadyStandSpot(world, ready, random, takenSpots)
                                        : null;
                            }
                            if (goalCell != null) {
                                reboardTarget = new Vec3d(goalCell.getX() + 0.5, goalCell.getY(), goalCell.getZ() + 0.5);
                                var path = lobbyNav != null
                                        ? lobbyNav.computePath(world, bot.getBlockPos(), goalCell)
                                        : List.<BlockPos>of();
                                // Walk smoothly through double doors, platform steps, and stationary TrainDoorBlocks
                                steering.setTarget(reboardTarget, false);
                                if (!path.isEmpty()) {
                                    steering.setWaypoints(path);
                                }
                            } else {
                                double x = ready.getCenter().x + (random.nextDouble() - 0.5) * 6.0;
                                double z = ready.getCenter().z + (random.nextDouble() - 0.5) * Math.max(1.0, (ready.maxZ - ready.minZ) - 2.0);
                                reboardTarget = new Vec3d(x, ready.minY + 1.0, z);
                                steering.setTarget(reboardTarget, false);
                            }
                        }

                        // Last-resort safety fallback ONLY when genuinely unable to board from outside after 45s / 8 retries
                        if (!insideTrain && (reboardTicks > 20 * 45 || lobbyStuckRetries >= 8)) {
                            if (reboardTarget != null) {
                                bot.teleport(world, reboardTarget.x, reboardTarget.y, reboardTarget.z,
                                        bot.getYaw(), bot.getPitch());
                            }
                            steering.stop();
                            lobbySettled = true;
                            reboardTicks = 0;
                            lobbyRepathTicks = 0;
                            lobbyStuckRetries = 0;
                            lobbyProgressAnchor = null;
                            return;
                        }
                        steering.tick();
                        return;
                    }

                    // Settled inside the train: walk to optional seat inside readyArea and sit down
                    if (lobbySeatTarget != null && !bot.hasVehicle()) {
                        if (!ready.contains(lobbySeatTarget.toCenterPos())) {
                            lobbySeatTarget = null;
                            steering.stop();
                        } else if (bot.getPos().squaredDistanceTo(lobbySeatTarget.toCenterPos()) <= 1.55 * 1.55) {
                            NavTargets.sitOn(bot, lobbySeatTarget);
                            lobbySeatTarget = null;
                            steering.stop();
                        } else {
                            lobbySettleTicks++;
                            if (lobbySettleTicks > 280) {
                                lobbySeatTarget = null;
                                steering.stop();
                            } else {
                                steering.tick();
                                return;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}
        }

        // Inside readyArea: stay put and smoothly glance around occasionally
        // Staggered perception scan already in the lobby (P5b A.8): sightings recorded
        // pre-round make mention-triggered testimony work from the moment bots board.
        if ((age + scanOffset) % SIGHT_SCAN_INTERVAL == 0) {
            memory.scan(bot, bot.getServerWorld().getTime());
        }
        tickEmptyHandGuard();
        if (age >= nextLobbyLookTick) {
            float yaw = bot.getYaw() + (random.nextFloat() - 0.5f) * 75.0f;
            float pitch = (random.nextFloat() - 0.5f) * 16.0f;
            steering.lookAtIdle(yaw, pitch);
            nextLobbyLookTick = age + 70 + random.nextInt(130);
        } else {
            steering.tickIdleLook();
        }
    }

    /** Schedule a 6-tick check after shooting a non-murderer so the revolver is always dropped. */
    public void scheduleRevolverDropVerify() {
        this.pendingRevolverDropTicks = 6;
        requestHoldItem(6);
    }

    /** True while waiting for WATHE's 4-tick revolver drop delay after hitting a non-murderer. */
    public boolean isRevolverDropPending() {
        return pendingRevolverDropTicks > 0;
    }

    private void tickInGame() {
        // Item 3.4: proactive wall-suffocation rescue (runs every tick, cheap grid check)
        guardAgainstWallSuffocation();
        // Deterministic verification that shooting a non-murderer always drops the revolver
        if (pendingRevolverDropTicks > 0) {
            pendingRevolverDropTicks--;
            if (pendingRevolverDropTicks == 0) {
                redero.wathebots.game.WatheActions.dropRevolverPenalty(bot);
            }
        }
        // Item 5.2: per-tick empty-hand enforcement & watchdog
        tickEmptyHandGuard();

        // Periodic LOS perception scan (staggered across bots)
        if ((age + scanOffset) % SIGHT_SCAN_INTERVAL == 0) {
            long scanNow = bot.getServerWorld().getTime();
            memory.scan(bot, scanNow);
            recordVisitedArea();
            var unseenBody = memory.nearestUnseenBody();
            if (unseenBody != null) {
                lastBodyOrCluePos = unseenBody.getPos();
                boolean skeleton = BotMemory.isBodySkeleton(unseenBody);
                memory.addClue("BODY_FOUND", "body",
                        (skeleton ? "an old skeleton" : "a fresh body") + " in " + describePosArea(unseenBody.getBlockPos()),
                        scanNow, 1.0f);
            }
            checkOutsideSuspicion();
            updateIsolationAlert();
            checkOpenExteriorDoorCuriosity();
        }
        // Instant crouch-spam greeting mirroring (every 4 ticks)
        if ((age + scanOffset) % 4 == 0) {
            tickPeaceSignMirror();
        }
        // Fair self-poison awareness (reads only own poisonTicks > 0, never poisoner UUID)
        if ((age + scanOffset) % 5 == 0) {
            tickPoisonAwareness();
        }

        // If an innocent picks up a dropped revolver, step up into VigilanteBehavior!
        if (behavior instanceof InnocentBehavior
                && redero.wathebots.game.WatheActions.hasItem(bot, s -> s.isIn(dev.doctor4t.wathe.index.tag.WatheItemTags.GUNS))) {
            behavior.onStop(this);
            behavior = new VigilanteBehavior();
            behavior.onStart(this);
            LOGGER.info("[wathebots] {} picked up a gun and switched to VigilanteBehavior", name);
        }

        // Active exterior roof-climb / ledge-ambush state machine overrides normal behavior
        if (roofPhase != RoofPhase.NONE) {
            tickRoofRoute();
            return;
        }

        // Active LLM-chosen directive (following a player or heading to inspect a reported wagon),
        // yielding immediately if we spot a knife threat or an unseen corpse at the scene!
        if (tickLlmDirective()) {
            return;
        }

        // P5c: provisional conversation focus — pause wandering & face the speaker while replying
        if (tickConversationFocus()) {
            return;
        }

        if (behavior != null) {
            behavior.tick(this);
        } else {
            tickWander(random.nextFloat() < 0.35f);
        }
    }

    /** Mirror a player who crouches 2+ times at us within FOV (works even while seated). */
    private void tickPeaceSignMirror() {
        long now = bot.getServerWorld().getTime();
        greetingCooldown.entrySet().removeIf(e -> e.getValue() <= age);
        sneakTapWindow.entrySet().removeIf(e -> {
            if (e.getValue() <= age) {
                sneakTapCount.remove(e.getKey());
                return true;
            }
            return false;
        });

        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (other.squaredDistanceTo(bot) > 6.5 * 6.5) continue;
            UUID id = other.getUuid();
            boolean sneaking = other.isSneaking();
            boolean was = lastSneakState.getOrDefault(id, false);
            lastSneakState.put(id, sneaking);

            if (sneaking && !was && BotMemory.isInFieldOfView(bot, other.getEyePos())) {
                if (greetingCooldown.containsKey(id)) continue;
                int count = sneakTapCount.getOrDefault(id, 0) + 1;
                sneakTapCount.put(id, count);
                sneakTapWindow.put(id, age + 35);
                if (count >= 2) {
                    steering.face(other.getEyePos());
                    if (!memory.isSuspectedKiller(id, now)) {
                        steering.triggerPeaceSign();
                        steering.triggerHeadNod();
                        memory.adjustTrust(id, 0.12f);
                        memory.addClue("PEACE_GREET", other.getName().getString(),
                                "friendly crouch-greet in " + currentAreaName(), now, 0.65f);
                    } else {
                        steering.triggerHeadShake();
                    }
                    greetingCooldown.put(id, age + 140);
                    sneakTapCount.remove(id);
                }
            }
        }
    }

    /** Track when we're alone with just 1 other alive player nearby (heightens alertness). */
    private void updateIsolationAlert() {
        UUID only = null;
        int count = 0;
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (other.squaredDistanceTo(bot) <= 12.0 * 12.0 && BotMemory.isInFieldOfView(bot, other.getEyePos())) {
                only = other.getUuid();
                count++;
                if (count > 1) break;
            }
        }
        tenseWithUuid = (count == 1) ? only : null;
    }

    /**
     * Long-term activity loop used by role behaviors when they have nothing urgent to do:
     * alternates between travelling to another car, sitting on a real couch/bar stool,
     * and lingering calmly while looking around smoothly.
     */
    public void tickWander(boolean allowSprint) {
        if (pauseTicks > 0) {
            pauseTicks--;
            tickAmbientLook();
            return;
        }

        // Social seating urge: if wandering/lingering with nothing urgent and we see someone sitting nearby, go join them!
        if (!seated && seatCooldownTicks <= 0
                && (activityGoal == ActivityGoal.VISIT_CAR || activityGoal == ActivityGoal.LINGER)
                && bot.getY() < 125.0) {
            for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
                if (other == bot || !other.isAlive() || other.isSpectator() || !other.hasVehicle()) continue;
                if (!(other.getVehicle() instanceof dev.doctor4t.wathe.block.entity.SeatEntity)) continue;
                if (other.squaredDistanceTo(bot) > 8.5 * 8.5) continue;
                if (!BotMemory.isInFieldOfView(bot, other.getEyePos())) continue;
                if (!BotSight.canSee(bot, other)) continue;
                if (random.nextFloat() < 0.04f + personality.socialness * 0.05f) {
                    requestSitGoal();
                    break;
                }
            }
        }

        // Urgent mood interrupt: if sanity drops below 0.55 while idle/wandering/sitting, go handle the task!
        if (activityGoal == ActivityGoal.VISIT_CAR || activityGoal == ActivityGoal.LINGER || activityGoal == ActivityGoal.SIT_LOUNGE) {
            if ((age + scanOffset) % 40 == 0) {
                try {
                    PlayerMoodComponent mc = PlayerMoodComponent.KEY.get(bot);
                    if (mc.getMood() < 0.55f && !mc.tasks.isEmpty()) {
                        if (seated && bot.hasVehicle()) {
                            bot.stopRiding();
                            seated = false;
                            rememberSeatCooldown();
                        }
                        pickNextActivityGoal();
                    }
                } catch (Exception ignored) {}
            }
        }

        switch (activityGoal) {
            case SIT_LOUNGE -> {
                if (seated) {
                    if (!bot.hasVehicle()) {
                        // Forced dismount mid-sit (e.g. we started stalking/fleeing):
                        // remember the seat and do something else for a while first.
                        seated = false;
                        rememberSeatCooldown();
                        pickNextActivityGoal();
                        return;
                    }
                    // Sitting comfortably — look around gently until timer expires
                    goalTimerTicks--;
                    tickAmbientLook();
                    if (goalTimerTicks <= 0) {
                        bot.stopRiding();
                        seated = false;
                        rememberSeatCooldown();
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (targetSeat == null) {
                    BlockPos exclude = seatCooldownTicks > 0 ? lastSeatPos : null;
                    float social = canUseRoof() ? Math.min(0.4f, personality.socialness) : personality.socialness;
                    Optional<BlockPos> seat = NavTargets.findNearbySeat(bot.getServerWorld(), bot, 7, random, exclude, social);
                    if (seat.isPresent()) {
                        targetSeat = seat.get();
                        moveTo(targetSeat.toCenterPos(), false);
                    } else {
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (bot.squaredDistanceTo(targetSeat.toCenterPos()) <= 2.2 * 2.2) {
                    steering.stop();
                    steering.face(targetSeat.toCenterPos());
                    if (NavTargets.sitOn(bot, targetSeat)) {
                        seated = true;
                        goalTimerTicks = 160 + random.nextInt(220); // sit 8–19s
                    } else {
                        targetSeat = null;
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (steering.tick()) {
                    // Arrived or couldn't reach seat
                    if (!NavTargets.sitOn(bot, targetSeat)) {
                        targetSeat = null;
                        pickNextActivityGoal();
                    } else {
                        seated = true;
                        goalTimerTicks = 160 + random.nextInt(220);
                    }
                }
            }
            case LINGER -> {
                goalTimerTicks--;
                tickAmbientLook();
                if (goalTimerTicks <= 0) {
                    pickNextActivityGoal();
                }
            }
            case FRESH_AIR -> {
                if (!steering.hasTarget()) {
                    TrainNavGrid grid = NavGridManager.get();
                    BlockPos sky = grid != null && grid.isComplete()
                            ? grid.findSkyVisibleReachable(bot.getServerWorld(), bot.getBlockPos(), canUseRoof(), random)
                            : null;
                    if (sky != null) {
                        moveTo(new Vec3d(sky.getX() + 0.5, sky.getY(), sky.getZ() + 0.5), false);
                        goalTimerTicks = 200; // breathe fresh air up to 10s once arrived
                    } else {
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (steering.tick()) {
                    // Arrived at sky-visible spot: pause until mood task clears or timer runs out
                    activityGoal = ActivityGoal.LINGER;
                    goalTimerTicks = 180;
                }
            }
            case EAT, DRINK -> {
                boolean wantDrink = activityGoal == ActivityGoal.DRINK;
                if (consumeTicks > 0) {
                    consumeTicks--;
                    requestHoldItem(4);
                    if (!bot.isUsingItem()) {
                        var act = bot.getMainHandStack().getUseAction();
                        if (act == net.minecraft.util.UseAction.EAT || act == net.minecraft.util.UseAction.DRINK) {
                            bot.setCurrentHand(net.minecraft.util.Hand.MAIN_HAND);
                        } else {
                            // Finished eating/drinking or empty hand
                            consumeTicks = 0;
                            redero.wathebots.game.WatheActions.selectEmptyHand(bot);
                            pickNextActivityGoal();
                        }
                    }
                    return;
                }
                if (targetTaskPos == null) {
                    long nowTick = bot.getServerWorld().getTime();
                    Optional<BlockPos> tray = NavTargets.findNearbyFoodOrDrinkTray(
                            bot.getServerWorld(), bot.getBlockPos(), wantDrink, 36);
                    if (tray.isPresent() && !isPoisonRiskBlock(tray.get(), nowTick)) {
                        targetTaskPos = tray.get();
                        moveTo(targetTaskPos.toCenterPos(), false);
                    } else {
                        // Move toward another car to look for a clean platter/tray
                        activityGoal = ActivityGoal.VISIT_CAR;
                    }
                    return;
                }
                if (bot.squaredDistanceTo(targetTaskPos.toCenterPos()) <= 2.6 * 2.6) {
                    steering.stop();
                    steering.face(targetTaskPos.toCenterPos());
                    redero.wathebots.game.WatheActions.selectEmptyHand(bot);
                    NavTargets.interactBlock(bot, targetTaskPos);
                    var act = bot.getMainHandStack().getUseAction();
                    if (act == net.minecraft.util.UseAction.EAT || act == net.minecraft.util.UseAction.DRINK) {
                        requestHoldItem(14);
                        bot.setCurrentHand(net.minecraft.util.Hand.MAIN_HAND);
                        consumeTicks = 50;
                        long nowTick = bot.getServerWorld().getTime();
                        String consumeArea = currentAreaName();
                        lastConsumedPos = targetTaskPos;
                        lastConsumedType = wantDrink ? "drink" : "food";
                        lastConsumedArea = consumeArea;
                        lastConsumedTick = nowTick;
                        memory.addClue(wantDrink ? "DRINK" : "EAT", name, "in " + consumeArea,
                                nowTick, 0.7f);
                    } else {
                        targetTaskPos = null;
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (steering.tick()) {
                    targetTaskPos = null;
                    pickNextActivityGoal();
                }
            }
            case SLEEP -> {
                if (bot.isSleeping()) {
                    steering.holdStill();
                    // Guard against detached sleeping pose (if displaced > 1.6 blk from sleeping bed, wake cleanly)
                    boolean onBed = bot.getSleepingPosition()
                            .map(sp -> bot.squaredDistanceTo(sp.toCenterPos()) <= 1.6 * 1.6)
                            .orElse(false);
                    goalTimerTicks--;
                    boolean stillNeedsSleep = false;
                    try {
                        stillNeedsSleep = PlayerMoodComponent.KEY.get(bot).tasks.containsKey(PlayerMoodComponent.Task.SLEEP);
                    } catch (Exception ignored) {}
                    if (!onBed || goalTimerTicks <= 0 || !stillNeedsSleep) {
                        bot.wakeUp();
                        targetTaskPos = null;
                        pauseTicks = 10;
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (targetTaskPos == null) {
                    ensureHomeDoorDiscovered();
                    BlockPos searchOrigin = homeDoorPos != null ? homeDoorPos : bot.getBlockPos();
                    Optional<BlockPos> bed = NavTargets.findNearbyBed(bot.getServerWorld(), searchOrigin, 28);
                    if (bed.isEmpty() && homeDoorPos != null) {
                        bed = NavTargets.findNearbyBed(bot.getServerWorld(), bot.getBlockPos(), 36);
                    }
                    if (bed.isPresent() && !isPoisonRiskBlock(bed.get(), bot.getServerWorld().getTime())) {
                        targetTaskPos = bed.get();
                        // Path to a clear walkable stand cell beside the bed (never into the bed's hitbox!)
                        BlockPos stand = NavTargets.findAdjacentBedStand(bot.getServerWorld(), targetTaskPos)
                                .orElse(targetTaskPos);
                        moveTo(new Vec3d(stand.getX() + 0.5, stand.getY(), stand.getZ() + 0.5), false);
                    } else {
                        activityGoal = ActivityGoal.VISIT_CAR;
                    }
                    return;
                }
                if (bot.squaredDistanceTo(targetTaskPos.toCenterPos()) <= 2.35 * 2.35
                        && NavTargets.hasClearBlockSight(bot.getServerWorld(), bot, targetTaskPos)) {
                    steering.stop();
                    bot.setVelocity(0.0, bot.getVelocity().y, 0.0);
                    bot.velocityModified = true;
                    steering.face(targetTaskPos.toCenterPos());
                    NavTargets.interactBlock(bot, targetTaskPos);
                    if (bot.isSleeping()) {
                        goalTimerTicks = 240; // up to 12s nap
                        long nowTick = bot.getServerWorld().getTime();
                        String sleepArea = currentAreaName();
                        lastConsumedPos = targetTaskPos;
                        lastConsumedType = "bed";
                        lastConsumedArea = sleepArea;
                        lastConsumedTick = nowTick;
                        memory.addClue("SLEEP", name, "in " + sleepArea,
                                nowTick, 0.7f);
                    } else {
                        targetTaskPos = null;
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (steering.tick()) {
                    // One final reach attempt after arriving at the adjacent stand cell
                    if (bot.squaredDistanceTo(targetTaskPos.toCenterPos()) <= 2.6 * 2.6
                            && NavTargets.hasClearBlockSight(bot.getServerWorld(), bot, targetTaskPos)) {
                        steering.stop();
                        bot.setVelocity(0.0, bot.getVelocity().y, 0.0);
                        bot.velocityModified = true;
                        steering.face(targetTaskPos.toCenterPos());
                        NavTargets.interactBlock(bot, targetTaskPos);
                        if (bot.isSleeping()) {
                            goalTimerTicks = 240;
                            memory.addClue("SLEEP", name, currentAreaName(),
                                    bot.getServerWorld().getTime(), 0.7f);
                            return;
                        }
                    }
                    targetTaskPos = null;
                    pickNextActivityGoal();
                }
            }
            case VISIT_CAR -> {
                if (!steering.hasTarget()) {
                    // When on the train roof, smoothly patrol the wide clear center strip (z=-536) instead of stalling toward c=7 inside!
                    if (bot.getY() >= 125.5) {
                        TrainNavGrid grid = NavGridManager.get();
                        int dir = random.nextBoolean() ? 1 : -1;
                        int tx = bot.getBlockX() + dir * (6 + random.nextInt(14));
                        int tz = -536 + (random.nextInt(3) - 1); // z=-537..-535 wide clear center strip
                        if (grid != null) {
                            var s = grid.stats();
                            tx = Math.max(s.minX() + 10, Math.min(s.minX() + s.sx() - 10, tx));
                        }
                        steering.setTarget(new Vec3d(tx + 0.5, bot.getY(), tz + 0.5), false);
                        return;
                    }
                    Optional<Vec3d> target = Optional.empty();
                    TrainNavGrid grid = NavGridManager.get();
                    if (grid != null && grid.isComplete()) {
                        BlockPos reachable = grid.randomSocialSpotFrom(bot.getBlockPos(), 10.0, 48.0, canUseRoof(), random);
                        if (reachable != null) {
                            target = Optional.of(new Vec3d(reachable.getX() + 0.5, reachable.getY(), reachable.getZ() + 0.5));
                        }
                    }
                    if (target.isEmpty()) {
                        target = NavTargets.pickLongTermTarget(bot.getServerWorld(), bot, random);
                    }
                    if (target.isEmpty()) {
                        target = NavTargets.pickInGameTarget(bot.getServerWorld(), bot, random);
                    }
                    if (target.isPresent()) {
                        moveTo(target.get(), allowSprint);
                    } else {
                        pauseTicks = 40;
                    }
                    return;
                }
                if (steering.tick()) {
                    pickNextActivityGoal();
                }
            }
        }
    }

    private void pickNextActivityGoal() {
        targetSeat = null;
        targetTaskPos = null;
        consumeTicks = 0;
        navGoal = null; // drop any pending path for the previous goal
        AsyncPathfinder.cancel(bot.getUuid());
        boolean inCorridor = false;
        TrainNavGrid grid = NavGridManager.get();
        if (grid != null) {
            byte f = grid.flagsAt(bot.getBlockX(), bot.getBlockY(), bot.getBlockZ());
            inCorridor = (f & (TrainNavGrid.F_CORRIDOR | TrainNavGrid.F_DOOR)) != 0;
        }
        // Mood-driven mission urge: check promptly when mood drops (never leave sanity tasks ignored!)
        try {
            PlayerMoodComponent moodComp = PlayerMoodComponent.KEY.get(bot);
            float mood = moodComp.getMood();
            if (mood < 0.90f && !moodComp.tasks.isEmpty()) {
                float urge = mood < 0.55f ? 0.95f : 0.72f;
                if (random.nextFloat() < urge) {
                    if (moodComp.tasks.containsKey(PlayerMoodComponent.Task.OUTSIDE)) {
                        activityGoal = ActivityGoal.FRESH_AIR;
                        pauseTicks = 5 + random.nextInt(12);
                        logTaskStart("FRESH_AIR", mood);
                        return;
                    }
                    if (moodComp.tasks.containsKey(PlayerMoodComponent.Task.DRINK)) {
                        activityGoal = ActivityGoal.DRINK;
                        pauseTicks = 5 + random.nextInt(12);
                        logTaskStart("DRINK", mood);
                        return;
                    }
                    if (moodComp.tasks.containsKey(PlayerMoodComponent.Task.EAT)) {
                        activityGoal = ActivityGoal.EAT;
                        pauseTicks = 5 + random.nextInt(12);
                        logTaskStart("EAT", mood);
                        return;
                    }
                    if (moodComp.tasks.containsKey(PlayerMoodComponent.Task.SLEEP)) {
                        activityGoal = ActivityGoal.SLEEP;
                        pauseTicks = 5 + random.nextInt(12);
                        logTaskStart("SLEEP", mood);
                        return;
                    }
                }
            }
        } catch (Exception ignored) {}

        float roll = random.nextFloat();
        if (roll < 0.52f && seatCooldownTicks <= 0) {
            activityGoal = ActivityGoal.SIT_LOUNGE;
            pauseTicks = 10 + random.nextInt(20);
        } else if (!inCorridor && roll < 0.66f) {
            // Only linger in open social/cabin spaces, never stop in narrow hallways or doorways
            activityGoal = ActivityGoal.LINGER;
            goalTimerTicks = 80 + random.nextInt(120); // 4–10s calm pause
            steering.stop();
        } else {
            activityGoal = ActivityGoal.VISIT_CAR;
            pauseTicks = 15 + random.nextInt(35);
        }
    }

    /** Remember the seat we just left and block re-sitting (same seat AND new sit goals) briefly. */
    private void rememberSeatCooldown() {
        if (targetSeat != null) lastSeatPos = targetSeat;
        targetSeat = null;
        seatCooldownTicks = 120 + random.nextInt(121); // 6–12 s
    }

    // ---------------------------------------------------------------- async nav integration

    /**
     * Long-distance move: steer directly right away and additionally request an async
     * A* path over the train nav grid when the goal is far; the waypoints take over
     * steering as soon as the search result lands (see {@link #onPathResult}).
     */
    /** Request a sit-down goal immediately (e.g. when joining a social gathering). */
    public void requestSitGoal() {
        if (!seated && seatCooldownTicks <= 0) {
            activityGoal = ActivityGoal.SIT_LOUNGE;
            targetSeat = null;
            pauseTicks = 0;
        }
    }

    /**
     * Start a verified exterior route from vestibule door → outside bar → ladder → roof
     * (or stop on the outside bar in ambush mode).
     */
    public boolean commandClimbRoof(boolean forceOpen, boolean ambushOnly) {
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null || !grid.isComplete()) return false;
        TrainNavGrid.RoofRoute route = grid.findNearestRoofRoute(bot.getServerWorld(), bot.getBlockPos());
        if (route == null) return false;
        if (bot.isSleeping()) bot.wakeUp();
        if (bot.hasVehicle()) bot.stopRiding();
        steering.clearPendingDoorClose();
        seated = false;
        targetSeat = null;
        pauseTicks = 0;
        roofRoute = route;
        roofForceOpen = forceOpen;
        roofAmbushOnly = ambushOnly;
        roofTimerTicks = 0;
        roofPhase = RoofPhase.APPROACH_INSIDE;
        moveTo(route.insideStand().toCenterPos(), false);
        LOGGER.info("[wathebots] {} starting roof route: door={} outside={} ladder={} gangway={} center={} ambush={}",
                name, route.doorPos(), route.outsideStand(), route.ladderBase(),
                route.roofGangway(), route.roofCenter(), ambushOnly);
        return true;
    }

    public boolean isClimbingRoof() {
        return roofPhase != RoofPhase.NONE;
    }

    public boolean isAmbushingLedge() {
        return roofPhase == RoofPhase.AMBUSH_LEDGE || roofPhase == RoofPhase.AMBUSH_STRIKE;
    }

    public boolean isRoofAmbushActive() {
        return roofPhase != RoofPhase.NONE
                && (roofAmbushOnly || roofPhase == RoofPhase.AMBUSH_LEDGE || roofPhase == RoofPhase.AMBUSH_STRIKE);
    }

    public TrainNavGrid.RoofRoute activeRoofRoute() {
        return roofRoute;
    }

    public void abortRoofRoute() {
        roofPhase = RoofPhase.NONE;
        roofRoute = null;
        roofTimerTicks = 0;
        ambushTargetId = null;
        ambushWindupTicks = 0;
        ambushTargetWindup = 0;
        redero.wathebots.game.WatheActions.cancelKnifePrepare(bot);
        steering.setSuppressDoorAutoOpen(false);
        steering.holdStill(false);
        redero.wathebots.game.WatheActions.enforceEmptyHand(bot, role != null && role.canUseKiller());
    }

    /** P5c: public blackout check for MemoryDigest grounding. */
    public boolean isBlackoutActivePublic() {
        return isBlackoutActive();
    }

    private boolean isBlackoutActive() {
        try {
            return dev.doctor4t.wathe.cca.WorldBlackoutComponent.KEY.get(bot.getWorld()).isBlackoutActive();
        } catch (Exception ignored) {
            return false;
        }
    }

    /** True if any non-teammate player can see the bot or {@code doorPos} (or is within 5.5 blk of the door). */
    private boolean hasExteriorWitness(BlockPos doorPos, double range) {
        ServerWorld world = bot.getServerWorld();
        var game = GameWorldComponent.KEY.get(world);
        boolean ffa = game.getGameMode() == dev.doctor4t.wathe.api.WatheGameModes.SECRET_MURDER
                || game.getGameMode() == dev.doctor4t.wathe.api.WatheGameModes.LOOSE_ENDS;
        var killers = ffa ? java.util.Set.<UUID>of() : game.getAllKillerTeamPlayers();
        double rSq = range * range;
        Vec3d doorCenter = doorPos.toCenterPos();
        for (ServerPlayerEntity other : world.getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (killers.contains(other.getUuid())) continue;
            if (other.squaredDistanceTo(doorCenter) <= 5.5 * 5.5) return true;
            if (other.squaredDistanceTo(bot) <= rSq && BotSight.canSee(other, bot)) return true;
            if (other.squaredDistanceTo(doorCenter) <= rSq
                    && NavTargets.hasClearBlockSight(world, other, doorPos)) return true;
        }
        return false;
    }

    /** Verify solid ledge/floor support exists directly under {@code pos} before stepping outside. */
    private static boolean hasExteriorLedgeSupport(ServerWorld world, BlockPos pos) {
        if (!world.isChunkLoaded(pos)) return false;
        if (!world.getBlockState(pos).getCollisionShape(world, pos).isEmpty()) return true;
        return !world.getBlockState(pos.down()).getCollisionShape(world, pos.down()).isEmpty();
    }

    private void tickRoofRoute() {
        if (roofRoute == null) {
            abortRoofRoute();
            return;
        }
        roofTimerTicks++;
        // Safety check: fell off the train
        if (bot.getY() < roofRoute.doorPos().getY() - 1.5) {
            LOGGER.warn("[wathebots] {} slipped off during roof phase {} at {}", name, roofPhase, bot.getPos());
            abortRoofRoute();
            return;
        }
        // Item 4.2: clean 22s (440t) timeout for ambush phases, 30s (600t) for climbs
        boolean wasAmbush = (roofPhase == RoofPhase.AMBUSH_LEDGE || roofPhase == RoofPhase.AMBUSH_STRIKE);
        int maxTicks = wasAmbush ? 440 : 600;
        if (roofTimerTicks > maxTicks) {
            LOGGER.info("[wathebots] {} roof route timed out in phase {} at {}", name, roofPhase, bot.getPos());
            abortRoofRoute();
            if (wasAmbush && behavior instanceof KillerBehavior kb) {
                kb.onRoofAmbushFinished(this);
            }
            return;
        }

        var d = roofRoute.towardWall();
        Vec3d doorCenter = roofRoute.doorPos().toCenterPos();
        // Hug the train wall side (+towardWall * 0.16) of the 0.5-wide exterior ledge (player radius=0.30,
        // leaving 0.04 clearance from the wall and 0.16 inside the outer drop edge — never negative/outward!).
        Vec3d outsideHug = new Vec3d(
                roofRoute.outsideStand().getX() + 0.5 + d.getOffsetX() * 0.16,
                roofRoute.outsideStand().getY(),
                roofRoute.outsideStand().getZ() + 0.5 + d.getOffsetZ() * 0.16);
        Vec3d ladderHug = new Vec3d(
                roofRoute.ladderBase().getX() + 0.5 + d.getOffsetX() * 0.16,
                roofRoute.ladderBase().getY(),
                roofRoute.ladderBase().getZ() + 0.5 + d.getOffsetZ() * 0.16);

        switch (roofPhase) {
            case APPROACH_INSIDE -> {
                Vec3d insideTarget = roofRoute.insideStand().toCenterPos();
                double dx = insideTarget.x - bot.getX();
                double dz = insideTarget.z - bot.getZ();
                double distSq = dx * dx + dz * dz;
                // Suppress bare-hand door auto-open near the exterior door so OPEN_DOOR checks witnesses & uses crowbar!
                steering.setSuppressDoorAutoOpen(distSq <= 4.0 * 4.0);
                if (!roofForceOpen && distSq <= 6.0 * 6.0 && !isBlackoutActive()
                        && hasExteriorWitness(roofRoute.doorPos(), 14.0)) {
                    LOGGER.info("[wathebots] {} aborted exterior approach (witnesses near {})", name, roofRoute.doorPos());
                    abortRoofRoute();
                    if (behavior instanceof KillerBehavior kb) kb.onRoofAmbushFinished(this);
                    return;
                }
                if (distSq <= 1.25 * 1.25) {
                    steering.stop();
                    roofPhase = RoofPhase.OPEN_DOOR;
                    roofTimerTicks = 0;
                    return;
                }
                if (!steering.hasWaypoints() && roofTimerTicks % 50 == 1) {
                    moveTo(insideTarget, false);
                }
                if (steering.tick()) {
                    steering.walkPreciselyTo(insideTarget, 0.65f, false);
                }
            }
            case OPEN_DOOR -> {
                steering.setSuppressDoorAutoOpen(true);
                steering.holdStill(false);
                steering.face(doorCenter);
                var world = bot.getServerWorld();
                // Re-check witnesses right at the door before pulling crowbar or opening it!
                if (!roofForceOpen && !isBlackoutActive() && hasExteriorWitness(roofRoute.doorPos(), 14.0)) {
                    LOGGER.info("[wathebots] {} aborted exterior door open (witnesses spotted at {})", name, roofRoute.doorPos());
                    abortRoofRoute();
                    if (behavior instanceof KillerBehavior kb) kb.onRoofAmbushFinished(this);
                    return;
                }
                // Verify exterior ledge support actually exists before stepping out
                if (!hasExteriorLedgeSupport(world, roofRoute.outsideStand())
                        || !hasExteriorLedgeSupport(world, roofRoute.ladderBase())) {
                    LOGGER.warn("[wathebots] {} aborted exterior exit — missing ledge support at {}", name, roofRoute.outsideStand());
                    abortRoofRoute();
                    if (behavior instanceof KillerBehavior kb) kb.onRoofAmbushFinished(this);
                    return;
                }
                var st = world.getBlockState(roofRoute.doorPos());
                boolean isOpen = st.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock
                        && st.get(dev.doctor4t.wathe.block.DoorPartBlock.OPEN);
                if (!isOpen) {
                    if (roofTimerTicks == 3) {
                        var be = world.getBlockEntity(roofRoute.doorPos());
                        if (be instanceof dev.doctor4t.wathe.block_entity.DoorBlockEntity doorBe) {
                            if (redero.wathebots.game.WatheActions.hasItem(bot, s -> s.isOf(WatheItems.CROWBAR))
                                    && !bot.getItemCooldownManager().isCoolingDown(WatheItems.CROWBAR)) {
                                requestHoldItem(16);
                                redero.wathebots.game.WatheActions.tryCrowbarDoor(bot, roofRoute.doorPos());
                            } else if (roofForceOpen) {
                                doorBe.toggle(false);
                            } else if (!(st.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock)
                                    || dev.doctor4t.wathe.cca.TrainWorldComponent.KEY.get(world).getSpeed() == 0) {
                                NavTargets.interactBlock(bot, roofRoute.doorPos());
                            } else {
                                LOGGER.info("[wathebots] {} aborted exterior door open (crowbar required at {})",
                                        name, roofRoute.doorPos());
                                abortRoofRoute();
                                if (behavior instanceof KillerBehavior kb) kb.onRoofAmbushFinished(this);
                                return;
                            }
                        }
                    }
                    if (roofTimerTicks > 40) {
                        LOGGER.warn("[wathebots] {} could not open exterior door {}", name, roofRoute.doorPos());
                        abortRoofRoute();
                        if (behavior instanceof KillerBehavior kb) kb.onRoofAmbushFinished(this);
                    }
                    return;
                }
                roofPhase = RoofPhase.STEP_OUTSIDE;
                roofTimerTicks = 0;
            }
            case STEP_OUTSIDE -> {
                double dx = outsideHug.x - bot.getX();
                double dz = outsideHug.z - bot.getZ();
                if (dx * dx + dz * dz <= 0.25 * 0.25) {
                    steering.holdStill(true);
                    bot.setVelocity(0.0, bot.getVelocity().y, 0.0);
                    bot.velocityModified = true;
                    // Always slide 1 block to the side beside the solid wall while sneaking
                    roofPhase = RoofPhase.SLIDE_TO_LADDER;
                    roofTimerTicks = 0;
                    return;
                }
                // Hold SNEAK so vanilla clipAtLedge() makes falling off the narrow exterior bar impossible!
                steering.walkPreciselyTo(outsideHug, 0.45f, true);
            }
            case SLIDE_TO_LADDER -> {
                double dx = ladderHug.x - bot.getX();
                double dz = ladderHug.z - bot.getZ();
                if (dx * dx + dz * dz <= 0.28 * 0.28) {
                    steering.holdStill(roofAmbushOnly);
                    bot.setVelocity(0.0, bot.getVelocity().y, 0.0);
                    bot.velocityModified = true;
                    roofPhase = roofAmbushOnly ? RoofPhase.AMBUSH_LEDGE : RoofPhase.CLIMB_LADDER;
                    roofTimerTicks = 0;
                    return;
                }
                steering.walkPreciselyTo(ladderHug, 0.42f, true);
            }
            case CLIMB_LADDER -> {
                if (bot.getY() >= roofRoute.roofTargetY() - 0.35) {
                    roofPhase = RoofPhase.STEP_ONTO_ROOF;
                    roofTimerTicks = 0;
                    return;
                }
                steering.climbLadder(d);
            }
            case STEP_ONTO_ROOF -> {
                Vec3d edgeTarget = roofRoute.roofEdge().toCenterPos();
                double dx = edgeTarget.x - bot.getX();
                double dz = edgeTarget.z - bot.getZ();
                if (dx * dx + dz * dz <= 0.75 * 0.75) {
                    roofPhase = RoofPhase.STEP_TO_GANGWAY;
                    roofTimerTicks = 0;
                    return;
                }
                steering.walkPreciselyTo(edgeTarget, 0.75f);
            }
            case STEP_TO_GANGWAY -> {
                Vec3d gangwayTarget = roofRoute.roofGangway().toCenterPos();
                double dx = gangwayTarget.x - bot.getX();
                double dz = gangwayTarget.z - bot.getZ();
                if (dx * dx + dz * dz <= 0.55 * 0.55) {
                    roofPhase = RoofPhase.STEP_TO_CENTER;
                    roofTimerTicks = 0;
                    return;
                }
                steering.walkPreciselyTo(gangwayTarget, 0.70f);
            }
            case STEP_TO_CENTER -> {
                Vec3d centerTarget = roofRoute.roofCenter().toCenterPos();
                double dx = centerTarget.x - bot.getX();
                double dz = centerTarget.z - bot.getZ();
                if (dx * dx + dz * dz <= 0.75 * 0.75) {
                    steering.stop();
                    LOGGER.info("[wathebots] {} REACHED ROOF CENTER at {}", name, bot.getBlockPos());
                    abortRoofRoute();
                    // Hold position calmly on the wide center strip between the two roof bars
                    activityGoal = ActivityGoal.LINGER;
                    goalTimerTicks = 160;
                    pauseTicks = 80;
                    return;
                }
                steering.walkPreciselyTo(centerTarget, 0.75f);
            }
            case AMBUSH_LEDGE -> {
                steering.holdStill(true);
                steering.face(doorCenter);
                // Item 4.3: ambush lone investigators within 3.8 blk with LOS → AMBUSH_STRIKE,
                // or escape straight up the ladder to the roof if 2+ players arrive!
                if (role != null && role.canUseKiller()) {
                    var world = bot.getServerWorld();
                    GameWorldComponent game = GameWorldComponent.KEY.get(world);
                    boolean ffa = game.getGameMode() == dev.doctor4t.wathe.api.WatheGameModes.SECRET_MURDER
                            || game.getGameMode() == dev.doctor4t.wathe.api.WatheGameModes.LOOSE_ENDS;
                    var killers = ffa ? java.util.Set.<UUID>of() : game.getAllKillerTeamPlayers();
                    int nearbyEnemies = 0;
                    ServerPlayerEntity loneTarget = null;
                    for (ServerPlayerEntity other : world.getPlayers()) {
                        if (other == bot || !other.isAlive() || other.isSpectator()) continue;
                        if (killers.contains(other.getUuid())) continue;
                        double dDoorSq = other.squaredDistanceTo(doorCenter);
                        double dBotSq = other.squaredDistanceTo(bot);
                        if ((dBotSq <= 4.5 * 4.5 || dDoorSq <= 3.8 * 3.8) && BotSight.canSee(bot, other)) {
                            nearbyEnemies++;
                            if (dDoorSq <= 3.8 * 3.8 || dBotSq <= 3.8 * 3.8) loneTarget = other;
                        }
                    }
                    if (nearbyEnemies >= 2) {
                        roofAmbushOnly = false;
                        roofPhase = RoofPhase.CLIMB_LADDER;
                        roofTimerTicks = 0;
                        LOGGER.info("[wathebots] {} ambush spotted {} players — escaping up ladder to roof!", name, nearbyEnemies);
                        return;
                    }
                    if (loneTarget != null) {
                        ambushTargetId = loneTarget.getUuid();
                        requestHoldItem(28);
                        redero.wathebots.game.WatheActions.beginKnifePrepare(bot);
                        ambushWindupTicks = 0;
                        ambushTargetWindup = Math.max(16, personality.reactionDelayTicks(random, 18, 30));
                        roofPhase = RoofPhase.AMBUSH_STRIKE;
                        roofTimerTicks = 0;
                        LOGGER.info("[wathebots] {} ambush striking {} from ledge!", name, loneTarget.getName().getString());
                        return;
                    }
                }
            }
            case AMBUSH_STRIKE -> {
                ServerPlayerEntity target = ambushTargetId != null
                        ? bot.getServer().getPlayerManager().getPlayer(ambushTargetId) : null;
                if (target == null || !target.isAlive() || target.isSpectator()
                        || target.squaredDistanceTo(bot) > 6.0 * 6.0) {
                    redero.wathebots.game.WatheActions.cancelKnifePrepare(bot);
                    redero.wathebots.game.WatheActions.enforceEmptyHand(bot, true);
                    roofAmbushOnly = false;
                    roofPhase = RoofPhase.CLIMB_LADDER;
                    roofTimerTicks = 0;
                    ambushTargetId = null;
                    ambushWindupTicks = 0;
                    ambushTargetWindup = 0;
                    return;
                }
                requestHoldItem(16);
                redero.wathebots.game.WatheActions.beginKnifePrepare(bot);
                ambushWindupTicks++;
                steering.face(target.getEyePos());
                // Step inward past the ledge toward insideStand / target at realistic charging pace
                Vec3d stepGoal = bot.squaredDistanceTo(target) > 2.4 * 2.4
                        ? roofRoute.insideStand().toCenterPos()
                        : target.getPos();
                steering.walkPreciselyTo(stepGoal, 0.65f);
                if (ambushWindupTicks >= ambushTargetWindup
                        && bot.distanceTo(target) <= 2.6 && BotSight.canSee(bot, target)) {
                    boolean struck = redero.wathebots.game.WatheActions.tryStab(bot, target)
                            || redero.wathebots.game.WatheActions.tryShoot(bot, target);
                    if (struck) {
                        redero.wathebots.game.WatheActions.enforceEmptyHand(bot, true);
                        LOGGER.info("[wathebots] {} ambush strike succeeded on {} — escaping!", name, target.getName().getString());
                        abortRoofRoute();
                        if (behavior instanceof KillerBehavior kb) {
                            kb.onRoofAmbushFinished(this);
                        }
                        return;
                    }
                }
            }
            case NONE -> {}
        }
    }

    /** Debug/command hook: force this bot to path immediately to {@code goal}. */
    public void forceGoto(Vec3d goal, boolean allowRoof) {
        if (bot.isSleeping()) bot.wakeUp();
        if (bot.hasVehicle()) bot.stopRiding();
        steering.clearPendingDoorClose();
        seated = false;
        targetSeat = null;
        pauseTicks = 0;
        activityGoal = ActivityGoal.VISIT_CAR;
        steering.setTarget(goal, false);
        navGoal = null;
        TrainNavGrid grid = NavGridManager.get();
        if (grid != null) {
            navGoal = AsyncPathfinder.request(bot.getUuid(), grid,
                    BlockPos.ofFloored(bot.getPos()), BlockPos.ofFloored(goal),
                    collectKeyNames(), doorsUnlockable(), allowRoof);
        }
    }

    public boolean canUseRoof() {
        if (role == null || !role.canUseKiller()) return false;
        // Killers make sure no non-teammate witnesses are watching before heading onto the roof
        ServerWorld world = bot.getServerWorld();
        var game = GameWorldComponent.KEY.get(world);
        var killers = game.getAllKillerTeamPlayers();
        for (ServerPlayerEntity other : world.getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (killers.contains(other.getUuid())) continue;
            if (other.squaredDistanceTo(bot) <= 14.0 * 14.0 && BotSight.canSee(other, bot)) {
                return false;
            }
        }
        return true;
    }

    /**
     * React to a nearby sound (crowbar jamming a door, gunshot, etc.), gated by
     * personality traits so different bots turn, investigate, or shrug it off.
     */
    public void hearNoise(Vec3d pos, String reason, float loudness) {
        if (!bot.isAlive() || bot.isSpectator() || phase != BotPhase.IN_GAME) return;
        float interest = loudness * (0.35f + personality.curiosity * 0.45f + personality.caution * 0.2f);
        if (personality.quirk == BotPersonality.Quirk.NOSY) interest += 0.25f;
        if (personality.quirk == BotPersonality.Quirk.PARANOID) interest += 0.2f;
        if (personality.quirk == BotPersonality.Quirk.CALM) interest -= 0.25f;
        if (random.nextFloat() >= Math.min(0.95f, Math.max(0.1f, interest))) return;

        // Always glance toward the sound smoothly and log/share what we heard
        steering.face(pos);
        long now = bot.getServerWorld().getTime();
        String detail = "heard " + reason + " in " + describePosArea(pos);
        memory.addClue("HEARD_SOUND", reason, detail, now, loudness);
        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                this, loudness >= 0.9f ? "alert" : "curious", "HEARD_SOUND",
                reason, detail, null, 24.0f, Priority.P2_REACTIVE);
        if (BotConfig.get().debugClues) {
            net.minecraft.text.Text line = net.minecraft.text.Text.literal("[sound] " + name + ": " + detail);
            for (ServerPlayerEntity p : bot.getServer().getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(line, false);
            }
        }
        // Curious/alert bots (not killers sneaking around) may walk over to inspect loud sounds
        // Vigilantes sprint straight toward screams!
        boolean isScream = "scream".equals(reason);
        if (!canUseRoof() && !seated && (isScream && behavior instanceof VigilanteBehavior
                || random.nextFloat() < (0.25f + personality.curiosity * 0.45f))) {
            moveTo(pos, isScream);
        }
    }

    private static BlockPos goalBucket(BlockPos pos) {
        return new BlockPos(pos.getX() >> 1, pos.getY(), pos.getZ() >> 1);
    }

    private boolean isGoalBlacklisted(BlockPos goal, long now) {
        if (goal == null) return false;
        Long until = unreachableGoals.get(goalBucket(goal));
        if (until == null) return false;
        if (now >= until) {
            unreachableGoals.remove(goalBucket(goal));
            return false;
        }
        return true;
    }

    private void blacklistGoal(BlockPos goal, long now) {
        if (goal == null) return;
        if (unreachableGoals.size() > 32) {
            unreachableGoals.entrySet().removeIf(e -> now >= e.getValue());
        }
        unreachableGoals.put(goalBucket(goal), now + UNREACHABLE_GOAL_TTL_TICKS);
    }

    /** Abandon an unreachable/pinched target, blacklist it for 30s, and pick a fresh reachable anchor. */
    private void onStuckGiveUp() {
        if (phase == BotPhase.LOBBY) {
            steering.stop();
            lobbySeatTarget = null;
            lobbyRepathTicks = 40;
            lobbyStuckRetries++;
            return;
        }
        long now = bot.getServerWorld().getTime();
        BlockPos failed = navGoal != null
                ? navGoal
                : (steering.target() != null ? BlockPos.ofFloored(steering.target()) : null);
        blacklistGoal(failed, now);
        steering.stop();
        navGoal = null;
        AsyncPathfinder.cancel(bot.getUuid());
        goalTimerTicks = 0;
        pauseTicks = Math.max(pauseTicks, 15);
        consecutivePartialStrikes = 0;
        lastPartialGoalBucket = null;
        pickReachableEscape();
    }

    private void pickReachableEscape() {
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null || !grid.isComplete()) return;
        long now = bot.getServerWorld().getTime();
        for (int attempt = 0; attempt < 4; attempt++) {
            BlockPos escape = grid.randomReachableFrom(bot.getBlockPos(), 4.0, 16.0, random);
            if (escape != null && !isGoalBlacklisted(escape, now)
                    && TrainNavGrid.isCellCenterClear(bot.getServerWorld(), escape)) {
                moveTo(new Vec3d(escape.getX() + 0.5, escape.getY(), escape.getZ() + 0.5), false);
                return;
            }
        }
    }

    public void moveTo(Vec3d goal, boolean allowSprint) {
        if (bot.isSleeping()) bot.wakeUp();
        BlockPos goalPos = BlockPos.ofFloored(goal);
        long now = bot.getServerWorld().getTime();
        if (isGoalBlacklisted(goalPos, now)) {
            LOGGER.debug("[wathebots] {} skipping blacklisted goal {}", name, goalPos.toShortString());
            return;
        }
        steering.setTarget(goal, allowSprint);
        navGoal = null;
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null) return;
        // Only skip A* on very short unobstructed hops so nearby cabin doors/beds always route cleanly
        if (bot.squaredDistanceTo(goal) < 5.5 * 5.5
                && NavTargets.hasClearBlockSight(bot.getServerWorld(), bot, goalPos)) {
            return;
        }
        navGoal = AsyncPathfinder.request(bot.getUuid(), grid,
                BlockPos.ofFloored(bot.getPos()), goalPos,
                collectKeyNames(), doorsUnlockable(), canUseRoof());
    }

    /** Drain hook from BotRegistry: apply the path only if it still matches our current goal. */
    public void onPathResult(AsyncPathfinder.PathResult result) {
        AsyncPathfinder.markDrained(result.botId());
        if (navGoal == null || !navGoal.equals(result.goal())) return; // stale or superseded
        if (!steering.hasTarget()) return;
        long now = bot.getServerWorld().getTime();
        if (result.complete()) {
            consecutivePartialStrikes = 0;
            lastPartialGoalBucket = null;
            steering.setWaypoints(result.path());
            LOGGER.debug("[wathebots] {} got path to {} ({} waypoints)", name, result.goal(), result.path().size());
        } else {
            if (now - lastPartialLogTick >= 200L) {
                LOGGER.info("[wathebots] {} path to {} PARTIAL ({} waypoints)",
                        name, result.goal(), result.path().size());
                lastPartialLogTick = now;
            } else {
                LOGGER.debug("[wathebots] {} path to {} PARTIAL ({} waypoints)",
                        name, result.goal(), result.path().size());
            }
            if (result.path().size() <= 2) {
                BlockPos bucket = goalBucket(result.goal());
                if (bucket.equals(lastPartialGoalBucket)) {
                    consecutivePartialStrikes++;
                } else {
                    lastPartialGoalBucket = bucket;
                    consecutivePartialStrikes = 1;
                }
                if (consecutivePartialStrikes >= 2) {
                    blacklistGoal(result.goal(), now);
                    steering.stop();
                    navGoal = null;
                    goalTimerTicks = 0;
                    consecutivePartialStrikes = 0;
                    lastPartialGoalBucket = null;
                    pickReachableEscape();
                    return;
                }
            }
            steering.setWaypoints(result.path());
        }
    }

    /** Key names carried in the inventory (lore line 1 of each {@code WatheItems.KEY} = the door's key name). */
    private Set<String> collectKeyNames() {
        Set<String> keys = new HashSet<>();
        for (ItemStack stack : bot.getInventory().main) {
            String keyName = keyNameOf(stack);
            if (keyName != null) keys.add(keyName);
        }
        String offhand = keyNameOf(bot.getOffHandStack());
        if (offhand != null) keys.add(offhand);
        return keys;
    }

    private void ensureHomeDoorDiscovered() {
        if (homeDoorPos != null) return;
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null || !grid.isComplete()) return;
        for (String keyName : collectKeyNames()) {
            BlockPos found = grid.findDoorByKeyName(keyName);
            if (found != null) {
                homeDoorPos = found;
                return;
            }
        }
    }

    private static String keyNameOf(ItemStack stack) {
        if (stack == null || !stack.isOf(WatheItems.KEY)) return null;
        LoreComponent lore = stack.get(DataComponentTypes.LORE);
        if (lore == null || lore.lines().isEmpty()) return null;
        return lore.lines().getFirst().getString();
    }

    /** Event mode lets bots open any locked door by interaction; in keys mode only a lockpick generalizes. */
    private boolean doorsUnlockable() {
        if (!"keys".equalsIgnoreCase(BotConfig.get().doorMode)) return true;
        for (ItemStack stack : bot.getInventory().main) {
            if (stack.isOf(WatheItems.LOCKPICK)) return true;
        }
        return bot.getOffHandStack().isOf(WatheItems.LOCKPICK);
    }

    // ---------------------------------------------------------------- un-bury / suffocation guard

    /**
     * Samples the eye position every 10 ticks; three consecutive samples inside a
     * colliding block mean the bot is pinned against a wall/railing and taking
     * suffocation damage (observed twice after round-end lobby teleports). Teleports
     * it somewhere breathable instead of waiting for Carpet to disconnect the corpse.
     */
    private void tickUnburyGuard() {
        if (bot.isSleeping() || bot.hasVehicle()) {
            buriedSamples = 0;
            return;
        }
        if (++unburyCounter < 10) return;
        unburyCounter = 0;
        ServerWorld world = bot.getServerWorld();
        Vec3d eye = bot.getEyePos();
        BlockPos eyePos = BlockPos.ofFloored(eye);
        boolean buried = false;
        if (world.isChunkLoaded(eyePos)) {
            VoxelShape shape = world.getBlockState(eyePos).getCollisionShape(world, eyePos);
            if (!shape.isEmpty()) {
                // Check individual collision boxes (not the outer union box, which false-triggers on dual side panels!)
                for (Box b : shape.getBoundingBoxes()) {
                    if (eye.x >= eyePos.getX() + b.minX && eye.x < eyePos.getX() + b.maxX
                            && eye.y >= eyePos.getY() + b.minY && eye.y < eyePos.getY() + b.maxY
                            && eye.z >= eyePos.getZ() + b.minZ && eye.z < eyePos.getZ() + b.maxZ) {
                        buried = true;
                        break;
                    }
                }
            }
        }
        if (buried) {
            if (++buriedSamples >= 3) emergencyUnbury();
        } else {
            buriedSamples = 0;
            lastSafePos = bot.getPos();
        }
    }

    private void emergencyUnbury() {
        ServerWorld world = bot.getServerWorld();
        LOGGER.warn("[wathebots] {} buried at {} — un-burying", name, BlockPos.ofFloored(bot.getEyePos()));
        if (bot.isSleeping()) bot.wakeUp();
        if (bot.hasVehicle()) bot.stopRiding();
        steering.stop();
        navGoal = null;
        AsyncPathfinder.cancel(bot.getUuid());
        targetSeat = null;
        seated = false;
        activityGoal = ActivityGoal.VISIT_CAR;
        goalTimerTicks = 0;
        pauseTicks = 40 + random.nextInt(60);
        buriedSamples = 0;

        Vec3d dest = findBreathableSpot(world, lastSafePos != null ? lastSafePos : bot.getPos());
        if (dest == null) dest = findBreathableColumnUp(world, bot.getPos());
        if (dest != null) {
            bot.teleport(world, dest.x, dest.y, dest.z, bot.getYaw(), bot.getPitch());
            bot.velocityModified = true;
            lastSafePos = dest;
            LOGGER.info("[wathebots] {} un-buried to {}", name, dest);
        }
    }

    /** Ring scan around {@code center} for a cell with clear feet+head and something solid below. */
    private static Vec3d findBreathableSpot(ServerWorld world, Vec3d center) {
        BlockPos base = BlockPos.ofFloored(center);
        for (int ring = 0; ring <= 4; ring++) {
            for (int dx = -ring; dx <= ring; dx++) {
                for (int dz = -ring; dz <= ring; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue;
                    for (int yOff : new int[]{0, 1, -1, 2}) {
                        BlockPos p = base.add(dx, yOff, dz);
                        if (!world.isChunkLoaded(p)) continue;
                        if (!world.getBlockState(p).getCollisionShape(world, p).isEmpty()) continue;
                        BlockPos head = p.up();
                        if (!world.getBlockState(head).getCollisionShape(world, head).isEmpty()) continue;
                        BlockPos below = p.down();
                        BlockState belowState = world.getBlockState(below);
                        boolean supported = !belowState.getCollisionShape(world, below).isEmpty()
                                || belowState.isSideSolidFullSquare(world, below, Direction.UP);
                        if (!supported) continue;
                        return new Vec3d(p.getX() + 0.5, p.getY(), p.getZ() + 0.5);
                    }
                }
            }
        }
        return null;
    }

    /** Last resort: straight up from the current position until feet+head are clear. */
    private static Vec3d findBreathableColumnUp(ServerWorld world, Vec3d pos) {
        BlockPos base = BlockPos.ofFloored(pos);
        for (int y = 0; y <= 5; y++) {
            BlockPos p = base.up(y);
            if (!world.getBlockState(p).getCollisionShape(world, p).isEmpty()) continue;
            BlockPos head = p.up();
            if (!world.getBlockState(head).getCollisionShape(world, head).isEmpty()) continue;
            return new Vec3d(p.getX() + 0.5, p.getY(), p.getZ() + 0.5);
        }
        return null;
    }

    private void tickAmbientLook() {
        // When idle/seated near another player, turn head toward them and occasionally make small talk!
        if (age >= nextSocialTalkTick) {
            for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
                if (other == bot || !other.isAlive() || other.isSpectator() || other.isSleeping()) continue;
                if (other.squaredDistanceTo(bot) > 6.5 * 6.5) continue;
                if (!BotMemory.isInFieldOfView(bot, other.getEyePos())) continue;
                if (!BotSight.canSee(bot, other)) continue;
                steering.face(other.getEyePos());
                if (random.nextFloat() < 0.35f + personality.socialness * 0.45f) {
                    if (!memory.isSuspectedKiller(other.getUuid(), bot.getServerWorld().getTime())) {
                        if (random.nextFloat() < 0.45f) steering.triggerHeadNod();
                        // Peaceful small-talk together builds a clean alibi vouch!
                        memory.recordVouch(other.getUuid());
                    }
                    String otherName = other.getName().getString();
                    String detail = seated ? "chatting while seated" : "small talk";
                    long talkNow = bot.getServerWorld().getTime();
                    memory.addClue("SMALL_TALK", otherName, detail, talkNow, 0.5f);
                    // B.2 relationship variants: vouched friend / suspected / stranger.
                    // P4 ambient — the scheduler's first-words gate (E.4) keeps the opening 90 s calm.
                    String talkKey;
                    if (memory.isSuspectedKiller(other.getUuid(), talkNow)) {
                        talkKey = "SMALL_TALK_SUSPECT";
                    } else if (memory.getTrust(other.getUuid()) >= 0.38f) {
                        talkKey = "SMALL_TALK_VOUCHED";
                    } else {
                        talkKey = "SMALL_TALK_STRANGER";
                    }
                    redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                            this, "casual", "SMALL_TALK", otherName, detail, null, talkKey,
                            null, 14.0f, Priority.P4_AMBIENT, false);
                    if (BotConfig.get().debugClues) {
                        net.minecraft.text.Text line = net.minecraft.text.Text.literal(
                                "[talk] " + name + " -> " + otherName + " (" + detail + ")");
                        for (ServerPlayerEntity p : bot.getServer().getPlayerManager().getPlayerList()) {
                            if (p.hasPermissionLevel(2)) p.sendMessage(line, false);
                        }
                    }
                }
                nextSocialTalkTick = age + 120 + random.nextInt(140);
                return;
            }
            nextSocialTalkTick = age + 40;
        }
        if (age >= nextIdleLookTick) {
            float yaw = bot.getYaw() + (random.nextFloat() - 0.5f) * 80.0f;
            float pitch = (random.nextFloat() - 0.5f) * 18.0f;
            steering.lookAtIdle(yaw, pitch);
            nextIdleLookTick = age + 55 + random.nextInt(95);
        } else {
            steering.tickIdleLook();
        }
    }

    private int doorCuriosityCooldown;

    /** Non-killers notice an open/jammed exterior door, comment on it, and may peek over (feeding ledge ambushes!). */
    private void checkOpenExteriorDoorCuriosity() {
        if (doorCuriosityCooldown > 0) {
            doorCuriosityCooldown -= SIGHT_SCAN_INTERVAL;
            return;
        }
        if (role != null && role.canUseKiller()) {
            if (isRoofAmbushActive()) return;
            if (behavior instanceof KillerBehavior kb
                    && kb.activeStrategy() == KillerBehavior.KillerStrategy.STALK_ISOLATED) {
                return;
            }
        }
        if (seated || roofPhase != RoofPhase.NONE) return;
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null || !grid.isComplete()) return;
        TrainNavGrid.RoofRoute route = grid.findNearestRoofRoute(bot.getServerWorld(), bot.getBlockPos());
        if (route == null) return;
        if (bot.squaredDistanceTo(route.doorPos().toCenterPos()) > 9.0 * 9.0) return;
        var st = bot.getServerWorld().getBlockState(route.doorPos());
        if (!(st.getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock)
                || !st.get(dev.doctor4t.wathe.block.DoorPartBlock.OPEN)) {
            return;
        }
        if (!BotMemory.isInFieldOfView(bot, route.doorPos().toCenterPos())) return;
        doorCuriosityCooldown = 20 * 25;
        String detail = "exterior door is open in " + describePosArea(route.doorPos());
        memory.addClue("DOOR_JAMMED_OPEN", "door", detail, bot.getServerWorld().getTime(), 0.72f);
        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                this, "curious", "DOOR_JAMMED_OPEN", "door",
                "Why is the exterior door open?", null, 22.0f, Priority.P2_REACTIVE);
        if (BotConfig.get().debugClues) {
            net.minecraft.text.Text line = net.minecraft.text.Text.literal(
                    "[clue] " + name + ": Why is the exterior door open? (" + route.doorPos().toShortString() + ")");
            for (ServerPlayerEntity p : bot.getServer().getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(line, false);
            }
        }
        if (personality.curiosity > 0.45f || personality.quirk == BotPersonality.Quirk.NOSY) {
            steering.face(route.doorPos().toCenterPos());
            moveTo(route.insideStand().toCenterPos(), false);
        }
    }

    private void onHallwayYield() {
        String[] phrases = {"Excuse me!", "Oh, go ahead.", "Tight hallway!", "After you."};
        String phrase = phrases[random.nextInt(phrases.length)];
        memory.addClue("HALLWAY_EXCUSE", name, phrase, bot.getServerWorld().getTime(), 0.4f);
        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                this, "casual", "HALLWAY_EXCUSE", name, phrase, null, 12.0f, Priority.P2_REACTIVE);
        if (BotConfig.get().debugClues) {
            net.minecraft.text.Text line = net.minecraft.text.Text.literal("[talk] " + name + ": " + phrase);
            for (ServerPlayerEntity p : bot.getServer().getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(line, false);
            }
        }
    }

    private void logTaskStart(String taskName, float mood) {
        if (BotConfig.get().debugClues) {
            net.minecraft.text.Text line = net.minecraft.text.Text.literal(
                    String.format(java.util.Locale.ROOT, "[task] %s starting %s (mood=%.2f)", name, taskName, mood));
            for (ServerPlayerEntity p : bot.getServer().getPlayerManager().getPlayerList()) {
                if (p.hasPermissionLevel(2)) p.sendMessage(line, false);
            }
        }
    }

    public String currentAreaName() {
        if (phase == BotPhase.LOBBY) {
            try {
                MapVariablesWorldComponent mapVars = MapVariablesWorldComponent.KEY.get(bot.getServerWorld());
                if (mapVars != null && mapVars.getReadyArea() != null
                        && mapVars.getReadyArea().contains(bot.getPos())) {
                    return "the boarding area";
                }
            } catch (Exception ignored) {}
            return "the lobby";
        }
        return describePosArea(bot.getBlockPos());
    }

    /** Roof check for the position description (P5b4 integration fix: the delivered
     *  call site used a no-arg {@code isOnRoof()} that was never shipped). */
    private boolean isOnRoofAt(BlockPos pos) {
        TrainNavGrid g = NavGridManager.get();
        return g != null && g.isComplete() && g.isOnRoof(pos);
    }

    public String describePosArea(BlockPos pos) {
        if (pos == null) return "the train";
        TrainNavGrid grid = NavGridManager.get();
        return grid != null && grid.isComplete() ? grid.describeArea(pos) : "the train";
    }

    public String describePosArea(Vec3d pos) {
        return pos == null ? "the train" : describePosArea(BlockPos.ofFloored(pos));
    }

    /**
     * Compact, grounded spatial context for LLM dialogue so bots always know where they
     * stand, what car section they are in, their posture, and who is visibly beside them.
     */
    public String describeSpatialContext() {
        String area = currentAreaName();
        StringBuilder sb = new StringBuilder(area);
        if (phase == BotPhase.IN_GAME) {
            TrainNavGrid grid = NavGridManager.get();
            if (grid != null && grid.isComplete()) {
                String section = grid.describeCarSection(bot.getBlockPos());
                if (!section.isEmpty() && !area.contains(section)) {
                    sb.append(" (").append(section).append(" of train)");
                }
            }
        }
        if (bot.isSleeping()) {
            sb.append(", lying in bed");
        } else if (bot.hasVehicle() || seated) {
            sb.append(", seated");
        } else if (isOnRoofAt(bot.getBlockPos())) {
            sb.append(", outside");
        } else if (steering.hasTarget()) {
            sb.append(", walking");
        } else {
            sb.append(", standing");
        }
        List<String> nearby = new ArrayList<>();
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (other.squaredDistanceTo(bot) > 9.5 * 9.5) continue;
            if (!BotSight.canSee(bot, other)) continue;
            nearby.add(other.getName().getString());
            if (nearby.size() >= 3) break;
        }
        if (nearby.isEmpty()) {
            sb.append(", alone");
        } else {
            sb.append(", with ").append(String.join(", ", nearby));
        }
        return sb.toString();
    }

    /** Record a warned food/drink/bed block or area so this bot avoids consuming from it. */
    public void markPoisonedRisk(BlockPos suspectBlock, String area, long now) {
        if (suspectBlock != null) {
            poisonedAvoidBlocks.put(suspectBlock.toImmutable(), now + 20L * 120L);
        }
        if (area != null && !area.isBlank()) {
            poisonedAvoidAreas.put(area.toLowerCase(java.util.Locale.ROOT), now + 20L * 60L);
        }
    }

    public boolean isPoisonRiskBlock(BlockPos pos, long now) {
        if (pos == null) return false;
        poisonedAvoidBlocks.entrySet().removeIf(e -> e.getValue() < now);
        poisonedAvoidAreas.entrySet().removeIf(e -> e.getValue() < now);
        for (BlockPos p : poisonedAvoidBlocks.keySet()) {
            if (p.getSquaredDistance(pos) <= 2.5 * 2.5) return true;
        }
        String area = describePosArea(pos).toLowerCase(java.util.Locale.ROOT);
        return poisonedAvoidAreas.containsKey(area);
    }

    /**
     * Fair poison self-awareness: detects only the bot's own {@code poisonTicks > 0}
     * (never reads {@code poisoner} UUID), warns nearby passengers, marks the last
     * consumed food/drink/bed suspicious, and seeks help.
     */
    private void tickPoisonAwareness() {
        if (!bot.isAlive() || bot.isSpectator() || phase != BotPhase.IN_GAME) return;
        int ticks = 0;
        try {
            var pc = dev.doctor4t.wathe.cca.PlayerPoisonComponent.KEY.get(bot);
            if (pc != null) ticks = pc.poisonTicks;
        } catch (Throwable ignored) {
            return;
        }
        if (ticks <= 0) {
            wasPoisoned = false;
            return;
        }
        if (wasPoisoned) return;
        wasPoisoned = true;

        long now = bot.getServerWorld().getTime();
        String curArea = currentAreaName();
        boolean recentConsume = lastConsumedType != null && (now - lastConsumedTick) <= 20L * 45L;
        String suspectArea = recentConsume && lastConsumedArea != null ? lastConsumedArea : curArea;
        String srcDesc = recentConsume
                ? ("the " + lastConsumedType + " in " + suspectArea)
                : ("something in " + curArea);

        markPoisonedRisk(recentConsume ? lastConsumedPos : null, suspectArea, now);
        memory.addClue("SELF_POISONED", name, "I feel poisoned after " + srcDesc, now, 1.0f);
        BotReportBus.reportPoisonWarning(this, recentConsume ? lastConsumedPos : null,
                recentConsume ? lastConsumedType : "something", suspectArea);

        redero.wathebots.speech.SpeechCoordinator.requestSpeech(
                this, "alert", "SELF_POISONED", name,
                "I've been poisoned! Suspect " + srcDesc + ". Warn nearby passengers not to touch it.",
                null, "SELF_POISONED", null, 30.0f,
                Priority.P0_INTERRUPT, false, suspectArea);

        // Non-killers stop resting and run toward the vigilante or nearest trusted passenger for help
        if (role == null || !role.canUseKiller()) {
            if (bot.isSleeping()) bot.wakeUp();
            if (bot.hasVehicle()) {
                bot.stopRiding();
                seated = false;
            }
            Vec3d helpTarget = memory.knownVigilantePos().orElse(null);
            if (helpTarget == null) {
                double bestSq = 28.0 * 28.0;
                for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
                    if (other == bot || !other.isAlive() || other.isSpectator()) continue;
                    if (memory.isSuspectedKiller(other.getUuid(), now)) continue;
                    double dSq = other.squaredDistanceTo(bot);
                    if (dSq > 3.5 * 3.5 && dSq < bestSq) {
                        bestSq = dSq;
                        helpTarget = other.getPos();
                    }
                }
            }
            if (helpTarget != null) {
                moveTo(helpTarget, true);
            }
        }
    }

    /** P5c: record distinct train car/area transitions for truthful alibis in MemoryDigest. */
    private void recordVisitedArea() {
        String area = currentAreaName();
        if (area == null || area.isBlank() || "the train".equals(area)) return;
        if (!area.equals(visitedAreas.peekLast())) {
            visitedAreas.addLast(area);
            while (visitedAreas.size() > 5) visitedAreas.removeFirst();
        }
    }

    public List<String> recentVisitedAreas() {
        return List.copyOf(visitedAreas);
    }

    public Vec3d lastBodyOrCluePos() {
        return lastBodyOrCluePos;
    }

    public void noteBodyOrCluePos(Vec3d pos) {
        if (pos != null) this.lastBodyOrCluePos = pos;
    }

    /** P5c: hold this bot attentive & facing {@code speakerId} while Ollama generates or awaits a follow-up. */
    public void enterConversationFocus(UUID speakerId, int durationTicks) {
        if (speakerId == null || bot.getServerWorld() == null) return;
        this.conversationFocusId = speakerId;
        this.conversationFocusUntilTick = bot.getServerWorld().getTime() + Math.max(20, durationTicks);
    }

    public void clearConversationFocus() {
        this.conversationFocusId = null;
        this.conversationFocusUntilTick = 0L;
    }

    public boolean isInConversationFocus(long now) {
        return conversationFocusId != null && now < conversationFocusUntilTick;
    }

    private boolean tickConversationFocus() {
        if (conversationFocusId == null) return false;
        long now = bot.getServerWorld().getTime();
        if (now >= conversationFocusUntilTick || bot.isSleeping()) {
            clearConversationFocus();
            return false;
        }
        // Immediately drop focus for lethal emergencies or unseen bodies
        if (memory.nearestUnseenBody() != null || memory.nearestVisibleKnifeHolder(bot).isPresent()) {
            clearConversationFocus();
            return false;
        }
        ServerPlayerEntity speaker = bot.getServer() != null
                ? bot.getServer().getPlayerManager().getPlayer(conversationFocusId) : null;
        if (speaker == null || !speaker.isAlive() || speaker.isSpectator()
                || bot.squaredDistanceTo(speaker) > 14.0 * 14.0) {
            clearConversationFocus();
            return false;
        }
        // Pause wandering and smoothly face the speaker
        steering.stop();
        steering.face(speaker.getEyePos());
        return true;
    }

    public boolean isFollowing(UUID playerId) {
        return llmFollowTicks > 0 && playerId != null && playerId.equals(llmFollowId);
    }

    /** P5c: called on server thread when the bot's LLM chooses {@code [ACTION:STOP_FOLLOW]}. */
    public boolean applyLlmStopFollow() {
        if (llmFollowId == null && llmFollowTicks <= 0) return false;
        llmFollowId = null;
        llmFollowTicks = 0;
        steering.stop();
        return true;
    }

    /** P5c: called on server thread when the bot's LLM chooses {@code [ACTION:LEAD_TO_CLUE]}. */
    public boolean applyLlmLeadToClue(ServerPlayerEntity companion) {
        if (lastBodyOrCluePos == null) return false;
        if (bot.hasVehicle()) bot.stopRiding();
        seated = false;
        llmFollowId = null;
        llmFollowTicks = 0;
        clearConversationFocus();
        llmInvestigatePos = lastBodyOrCluePos;
        llmInvestigateTicks = 20 * 30;
        // Walk (not sprint) so the player can keep up while being led to the scene
        moveTo(llmInvestigatePos, false);
        return true;
    }

    /** Called on server thread when the bot's LLM chooses {@code [ACTION:FOLLOW]}. */
    public boolean applyLlmFollow(ServerPlayerEntity leader, int durationTicks) {
        if (leader == null || !leader.isAlive() || leader.isSpectator()) return false;
        long now = bot.getServerWorld().getTime();
        // Cautious non-killers refuse to follow someone they already suspect is a killer!
        if ((role == null || !role.canUseKiller()) && memory.isSuspectedKiller(leader.getUuid(), now)) {
            applyLlmBackAway(leader.getPos());
            return false;
        }
        if (bot.hasVehicle()) bot.stopRiding();
        seated = false;
        llmInvestigatePos = null;
        llmInvestigateTicks = 0;
        llmFollowId = leader.getUuid();
        llmFollowTicks = durationTicks;
        return true;
    }

    /** Called on server thread when the bot's LLM chooses {@code [ACTION:GOTO_CAR=<tag>]}. */
    public boolean applyLlmGotoLandmark(String carTag) {
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null || !grid.isComplete()) return false;
        BlockPos dest = grid.findLandmarkFrom(carTag, bot.getBlockPos(), canUseRoof());
        if (dest == null) return false;
        if (bot.hasVehicle()) bot.stopRiding();
        seated = false;
        llmFollowId = null;
        llmFollowTicks = 0;
        llmInvestigatePos = new Vec3d(dest.getX() + 0.5, dest.getY(), dest.getZ() + 0.5);
        llmInvestigateTicks = 20 * 28; // up to 28s travel/check
        moveTo(llmInvestigatePos, personality.curiosity > 0.55f);
        return true;
    }

    /** Called on server thread when the bot's LLM chooses {@code [ACTION:BACK_AWAY]}. */
    public void applyLlmBackAway(Vec3d threatPos) {
        if (bot.hasVehicle()) bot.stopRiding();
        seated = false;
        llmFollowId = null;
        llmFollowTicks = 0;
        Vec3d away = bot.getPos().subtract(threatPos);
        if (away.horizontalLengthSquared() < 0.01) {
            away = new Vec3d(random.nextBoolean() ? 1.0 : -1.0, 0, 0);
        }
        Vec3d dir = new Vec3d(away.x, 0, away.z).normalize().multiply(9.0);
        llmInvestigatePos = bot.getPos().add(dir);
        llmInvestigateTicks = 20 * 6;
        moveTo(llmInvestigatePos, true);
    }

    private boolean tickLlmDirective() {
        // Yield immediately to role behavior if a visible knife or unseen body appears!
        if (memory.nearestUnseenBody() != null || memory.nearestVisibleKnifeHolder(bot).isPresent()) {
            llmFollowId = null;
            llmFollowTicks = 0;
            llmInvestigatePos = null;
            llmInvestigateTicks = 0;
            return false;
        }
        if (llmFollowTicks > 0 && llmFollowId != null) {
            llmFollowTicks--;
            ServerPlayerEntity leader = bot.getServer().getPlayerManager().getPlayer(llmFollowId);
            if (leader == null || !leader.isAlive() || leader.isSpectator()
                    || memory.isSuspectedKiller(llmFollowId, bot.getServerWorld().getTime())) {
                llmFollowId = null;
                llmFollowTicks = 0;
                return false;
            }
            double dSq = bot.squaredDistanceTo(leader);
            if (dSq > 3.2 * 3.2) {
                if (!steering.hasTarget() || steering.target().squaredDistanceTo(leader.getPos()) > 4.0) {
                    moveTo(leader.getPos(), dSq > 9.0 * 9.0);
                }
                steering.tick();
            } else {
                steering.stop();
                steering.face(leader.getEyePos());
            }
            if (llmFollowTicks == 0) llmFollowId = null;
            return true;
        }
        if (llmInvestigateTicks > 0 && llmInvestigatePos != null) {
            llmInvestigateTicks--;
            if (bot.squaredDistanceTo(llmInvestigatePos) <= 2.4 * 2.4 || steering.tick()) {
                // Reached the reported wagon — scan right away and hand back to normal behavior!
                memory.scan(bot, bot.getServerWorld().getTime());
                llmInvestigatePos = null;
                llmInvestigateTicks = 0;
                activityGoal = ActivityGoal.LINGER;
                goalTimerTicks = 100;
                return false;
            }
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ Item 5: empty-hand hold windows & watchdog

    /** Grant a short window (in ticks) during which the bot is permitted to hold an active weapon/item. */
    public void requestHoldItem(int ticks) {
        allowHeldItemTicks = Math.max(allowHeldItemTicks, ticks);
    }

    private void tickEmptyHandGuard() {
        if (redero.wathebots.game.WatheActions.isPsychoActive(bot)) {
            redero.wathebots.game.WatheActions.equipFromInventory(bot, s -> s.isOf(WatheItems.BAT));
            contrabandHeldNoWindowTicks = 0;
            return;
        }
        boolean isKiller = role != null && role.canUseKiller();
        if (watchdogCooldownTicks > 0) watchdogCooldownTicks--;
        if (allowHeldItemTicks > 0) {
            allowHeldItemTicks--;
            contrabandHeldNoWindowTicks = 0;
            if (allowHeldItemTicks == 0 && consumeTicks == 0 && !bot.isUsingItem()) {
                redero.wathebots.game.WatheActions.enforceEmptyHand(bot, isKiller);
            }
            return;
        }
        if (consumeTicks > 0 || bot.isUsingItem()) {
            contrabandHeldNoWindowTicks = 0;
            return;
        }
        var main = bot.getMainHandStack();
        var off = bot.getOffHandStack();
        boolean holdingBad = redero.wathebots.game.WatheActions.isContraband(main)
                || redero.wathebots.game.WatheActions.isContraband(off)
                || (isKiller && (!main.isEmpty() || !off.isEmpty()));
        if (holdingBad) {
            redero.wathebots.game.WatheActions.enforceEmptyHand(bot, isKiller);
            // Re-check after enforce: if still holding contraband (e.g. totally full inventory), feed watchdog
            var afterMain = bot.getMainHandStack();
            var afterOff = bot.getOffHandStack();
            if (redero.wathebots.game.WatheActions.isContraband(afterMain)
                    || redero.wathebots.game.WatheActions.isContraband(afterOff)) {
                contrabandHeldNoWindowTicks++;
                if (BotConfig.get().debugClues && contrabandHeldNoWindowTicks > 200 && watchdogCooldownTicks == 0) {
                    String heldName = !afterMain.isEmpty()
                            ? afterMain.getItem().getName().getString()
                            : afterOff.getItem().getName().getString();
                    LOGGER.warn("[wathebots][watchdog] {} held {} for {}t without window",
                            name, heldName, contrabandHeldNoWindowTicks);
                    watchdogCooldownTicks = 2000;
                }
            } else {
                contrabandHeldNoWindowTicks = 0;
            }
        } else {
            contrabandHeldNoWindowTicks = 0;
        }
    }

    // ------------------------------------------------------------------ Item 3.4: proactive wall-suffocation rescue

    /**
     * Per-tick wall-suffocation guard (P5B3 F1): cooldown + center-breathable destination verification
     * + escalating rescue (r=4 excluding offending cell -> r=8 / lastSafePos -> reachable anchor) + log rate-limit.
     */
    private void guardAgainstWallSuffocation() {
        if (roofPhase != RoofPhase.NONE) return; // roof state machine intentionally steps on narrow ledges
        // Never rescue/teleport a bot that is legitimately sleeping in a bed or seated on a SeatEntity!
        if (bot.isSleeping() || bot.hasVehicle()) return;
        ServerWorld world = bot.getServerWorld();
        long now = world.getTime();

        boolean inWallDamage = bot.hurtTime > 0 && bot.getRecentDamageSource() != null
                && "inWall".equals(bot.getRecentDamageSource().getName());
        if (!inWallDamage && now < wallRescueCooldownUntilTick) return;

        BlockPos feetPos = bot.getBlockPos();
        TrainNavGrid grid = NavGridManager.get();
        boolean insideWall = bot.isInsideWall();
        boolean trapped = inWallDamage || insideWall;

        // Cheap grid check when grounded: if feet cell is non-walkable in a completed grid, verify collision
        if (!trapped && bot.isOnGround() && grid != null && grid.isComplete()
                && grid.contains(feetPos.getX(), feetPos.getY(), feetPos.getZ())
                && !grid.isWalkable(feetPos.getX(), feetPos.getY(), feetPos.getZ())) {
            if (world.isChunkLoaded(feetPos)) {
                VoxelShape feetShape = world.getBlockState(feetPos).getCollisionShape(world, feetPos);
                VoxelShape headShape = world.getBlockState(feetPos.up()).getCollisionShape(world, feetPos.up());
                if (!TrainNavGrid.fitsPlayerInCell(feetShape, headShape)
                        && !(world.getBlockState(feetPos).getBlock() instanceof dev.doctor4t.wathe.block.DoorPartBlock)) {
                    trapped = true;
                }
            }
        }
        if (!trapped) return;

        if (feetPos.equals(lastWallRescueCell) && (now - lastWallRescueTick) <= 120L) {
            sameCellWallRescues++;
        } else {
            lastWallRescueCell = feetPos.toImmutable();
            sameCellWallRescues = 1;
        }
        lastWallRescueTick = now;

        // Escalate away from offending cell so a tight trim block can never oscillate 20x/sec
        Vec3d dest = null;
        if (sameCellWallRescues >= 3 && grid != null && grid.isComplete()) {
            BlockPos anchor = grid.randomReachableFrom(feetPos, 3.0, 12.0, random);
            if (anchor != null && TrainNavGrid.isCellCenterClear(world, anchor)) {
                dest = new Vec3d(anchor.getX() + 0.5, anchor.getY(), anchor.getZ() + 0.5);
            }
        }
        if (dest == null && sameCellWallRescues >= 2) {
            BlockPos wider = grid != null ? grid.nearestClearWalkable(world, feetPos, 8, feetPos) : null;
            if (wider != null) {
                dest = new Vec3d(wider.getX() + 0.5, wider.getY(), wider.getZ() + 0.5);
            } else if (lastSafePos != null && lastSafePos.squaredDistanceTo(bot.getPos()) > 2.25) {
                dest = findBreathableSpot(world, lastSafePos);
            }
        }
        if (dest == null) {
            BlockPos exclude = (insideWall || sameCellWallRescues >= 1) ? feetPos : null;
            BlockPos safe = grid != null ? grid.nearestClearWalkable(world, feetPos, 4, exclude) : null;
            if (safe != null) {
                dest = new Vec3d(safe.getX() + 0.5, safe.getY(), safe.getZ() + 0.5);
            } else {
                dest = findBreathableSpot(world, lastSafePos != null ? lastSafePos : bot.getPos());
            }
        }
        if (dest == null) return;

        if (bot.hasVehicle()) bot.stopRiding();
        bot.teleport(world, dest.x, dest.y, dest.z, bot.getYaw(), bot.getPitch());
        bot.velocityModified = true;
        if (sameCellWallRescues >= 2) {
            blacklistGoal(navGoal, now);
            steering.stop();
            goalTimerTicks = 0;
        } else {
            steering.holdStill();
            steering.clearWaypoints();
        }
        navGoal = null;
        AsyncPathfinder.cancel(bot.getUuid());
        lastSafePos = dest;
        wallRescueCooldownUntilTick = now + (sameCellWallRescues >= 3 ? 60L : 20L);

        if (now - lastWallRescueLogTick >= 100L) {
            String extra = suppressedWallRescueLogs > 0 ? " (suppressed " + suppressedWallRescueLogs + ")" : "";
            LOGGER.info("[wathebots] {} rescued from wall at {} -> {} (lvl {}){}",
                    name, feetPos.toShortString(), BlockPos.ofFloored(dest).toShortString(), sameCellWallRescues, extra);
            lastWallRescueLogTick = now;
            suppressedWallRescueLogs = 0;
        } else {
            suppressedWallRescueLogs++;
            LOGGER.debug("[wathebots] {} rescued from wall at {} -> {} (lvl {})",
                    name, feetPos.toShortString(), BlockPos.ofFloored(dest).toShortString(), sameCellWallRescues);
        }
    }

    // ------------------------------------------------------------------ Item 6.2: outside/roof suspicion scan

    private void checkOutsideSuspicion() {
        if (role != null && role.canUseKiller()) return;
        TrainNavGrid grid = NavGridManager.get();
        if (grid == null || !grid.isComplete()) return;
        ServerWorld world = bot.getServerWorld();
        long now = world.getTime();
        for (ServerPlayerEntity other : world.getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (other.squaredDistanceTo(bot) > 22.0 * 22.0) continue;
            BlockPos otherPos = other.getBlockPos();
            if (!grid.isSuspiciousExterior(otherPos)) continue;
            if (!BotMemory.isInFieldOfView(bot, other.getEyePos()) || !BotSight.canSee(bot, other)) continue;

            UUID otherId = other.getUuid();
            Long prev = outsideSpotCooldown.get(otherId);
            if (prev != null && now - prev < 600L) continue;
            outsideSpotCooldown.put(otherId, now);

            boolean onRoof = grid.isOnRoof(otherPos);
            float conf = onRoof ? 0.90f : 0.78f;
            String otherName = other.getName().getString();
            memory.addClue("SAW_OUTSIDE", otherName,
                    "seen on " + (onRoof ? "roof" : "ledge") + " at " + otherPos.toShortString(), now, conf);
            memory.reportSuspicion(otherId, "saw_outside_train", conf, now + 20L * 60L);
            memory.adjustTrust(otherId, -0.45f);
            memory.penalizeCredibility(otherId, 0.45f);
            LOGGER.info("[wathebots] {} logged SAW_OUTSIDE for {} ({}, conf={})",
                    name, otherName, onRoof ? "roof" : "ledge", String.format(java.util.Locale.ROOT, "%.2f", conf));

            BotReportBus.reportSighting(
                    this, otherId, otherName,
                    otherName + " was up on the " + (onRoof ? "roof!" : "exterior ledge!"),
                    conf, false);
        }
    }

    // ------------------------------------------------------------------ Item 7.3: sighting-only shoot order tracking

    /**
     * Called when {@link redero.wathebots.speech.PersuasionEngine} returns {@code AGREE_SHOOT}.
     * Raises suspicion to 0.95 and investigates the target's <b>last-sighted position in memory only</b>
     * (never reads live world coordinates).
     */
    public boolean applyLlmShootOrder(ServerPlayerEntity target, long now) {
        if (target == null || !target.isAlive() || target.isSpectator()) return false;
        UUID targetId = target.getUuid();
        memory.reportSuspicion(targetId, "persuaded_shoot", 0.95f, now + 20L * 60L);
        memory.addClue("PERSUADED_TARGET", target.getName().getString(), "agreed to pursue", now, 0.95f);

        Optional<BotMemory.Sighting> last = memory.latestSighting(targetId);
        if (last.isPresent()) {
            BotMemory.Sighting s = last.get();
            boolean stale = (now - s.tick()) > 20L * 30L;
            if (bot.hasVehicle()) bot.stopRiding();
            seated = false;
            llmFollowId = null;
            llmFollowTicks = 0;
            llmInvestigatePos = s.pos();
            llmInvestigateTicks = 20 * 30;
            moveTo(s.pos(), !stale);
            LOGGER.info("[wathebots] {} pursuing {} at last-sighted pos {} (age={}s)",
                    name, target.getName().getString(), BlockPos.ofFloored(s.pos()).toShortString(),
                    (now - s.tick()) / 20L);
            return true;
        }
        // Never sighted: patrol toward a social hub while keeping 0.95 suspicion active
        return applyLlmGotoLandmark("bar");
    }

    public int age() {
        return age;
    }
}