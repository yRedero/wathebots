package redero.wathebots.bot;

import carpet.patches.EntityPlayerMPFake;
import dev.doctor4t.wathe.api.Role;
import dev.doctor4t.wathe.cca.GameWorldComponent;
import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import redero.wathebots.bot.movement.NavTargets;
import redero.wathebots.bot.movement.Steering;
import redero.wathebots.config.BotConfig;
import redero.wathebots.role.InnocentBehavior;
import redero.wathebots.role.KillerBehavior;
import redero.wathebots.role.RoleBehavior;
import redero.wathebots.role.VigilanteBehavior;

import java.util.Optional;
import java.util.Random;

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
        /** Travel to a destination in another car further along the train. */
        VISIT_CAR,
        /** Find a nearby couch/bar stool and sit down for a while. */
        SIT_LOUNGE,
        /** Pause calmly and glance around smoothly. */
        LINGER
    }

    private RoleBehavior behavior;
    private int age;
    private int scanOffset;
    private int pauseTicks;
    private int nextLobbyLookTick;
    private int reboardTicks;
    private Vec3d reboardTarget;

    // Long-term activity goal state
    private ActivityGoal activityGoal = ActivityGoal.VISIT_CAR;
    private BlockPos targetSeat;
    private int goalTimerTicks;
    private int nextIdleLookTick;

    // Seat re-sit guard: after leaving a seat (timer expiry OR forced dismount,
    // e.g. a killer breaking off a stalk) the bot remembers it and ignores both
    // that seat and new SIT_LOUNGE goals for a short cooldown while it walks away.
    private boolean seated;
    private BlockPos lastSeatPos;
    private int seatCooldownTicks;

    public BotController(EntityPlayerMPFake bot) {
        this.bot = bot;
        this.name = bot.getName().getString();
        this.random = new Random(bot.getUuid().getLeastSignificantBits() ^ System.nanoTime());
        this.personality = new BotPersonality(this.random);
        this.steering = new Steering(bot);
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
    public void onFinishInitialize(GameWorldComponent game) {
        this.role = game.getRole(bot);
        this.phase = BotPhase.IN_GAME;
        this.memory.reset();
        if (bot.hasVehicle()) bot.stopRiding();
        this.seated = false;
        this.steering.stop();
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
        if (this.behavior != null) {
            this.behavior.onStop(this);
            this.behavior = null;
        }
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
        this.activityGoal = ActivityGoal.VISIT_CAR;
        this.targetSeat = null;
        this.goalTimerTicks = 0;
        this.seated = false;
        this.lastSeatPos = null;
        this.seatCooldownTicks = 0;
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

        switch (phase) {
            case LOBBY -> tickLobby();
            case IN_GAME -> tickInGame();
            case ENDED -> {
                if (steering.hasTarget()) steering.stop();
            }
        }
    }

    private void tickLobby() {
        // After a round ends, WATHE returns players to spawnPos (outside readyArea).
        // Automatically walk/re-board into readyArea so the next round can start seamlessly.
        if (BotConfig.get().autoReboardLobby) {
            try {
                Box ready = MapVariablesWorldComponent.KEY.get(bot.getServerWorld()).getReadyArea();
                if (ready != null && (ready.maxX - ready.minX) > 2 && !ready.contains(bot.getPos())) {
                    if (reboardTarget == null || !ready.contains(reboardTarget)) {
                        double x = ready.getCenter().x + (random.nextDouble() - 0.5) * 6.0;
                        double z = ready.getCenter().z + (random.nextDouble() - 0.5) * Math.max(1.0, (ready.maxZ - ready.minZ) - 2.0);
                        reboardTarget = new Vec3d(x, ready.minY + 1.0, z);
                        steering.setTarget(reboardTarget, true);
                    }
                    reboardTicks++;
                    // Fallback: if blocked by a closed lobby railing/wall for too long, step aboard
                    if (reboardTicks > 20 * 18) {
                        bot.teleport(bot.getServerWorld(),
                                reboardTarget.x, reboardTarget.y, reboardTarget.z,
                                bot.getYaw(), bot.getPitch());
                        steering.stop();
                        reboardTicks = 0;
                        return;
                    }
                    steering.tick();
                    return;
                }
                if (reboardTicks > 0 || reboardTarget != null) {
                    reboardTicks = 0;
                    reboardTarget = null;
                    steering.stop();
                }
            } catch (Exception ignored) {}
        }

        // Inside readyArea: stay put and smoothly glance around occasionally
        if (age >= nextLobbyLookTick) {
            float yaw = bot.getYaw() + (random.nextFloat() - 0.5f) * 75.0f;
            float pitch = (random.nextFloat() - 0.5f) * 16.0f;
            steering.lookAtIdle(yaw, pitch);
            nextLobbyLookTick = age + 70 + random.nextInt(130);
        } else {
            steering.tickIdleLook();
        }
    }

    private void tickInGame() {
        // Periodic LOS perception scan (staggered across bots)
        if ((age + scanOffset) % SIGHT_SCAN_INTERVAL == 0) {
            memory.scan(bot, bot.getServerWorld().getTime());
        }

        if (behavior != null) {
            behavior.tick(this);
        } else {
            tickWander(random.nextFloat() < 0.35f);
        }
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
                    Optional<BlockPos> seat = NavTargets.findNearbySeat(bot.getServerWorld(), bot, 7, random, exclude);
                    if (seat.isPresent()) {
                        targetSeat = seat.get();
                        steering.setTarget(targetSeat.toCenterPos(), false);
                    } else {
                        pickNextActivityGoal();
                    }
                    return;
                }
                if (bot.squaredDistanceTo(targetSeat.toCenterPos()) <= 2.2 * 2.2) {
                    steering.stop();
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
            case VISIT_CAR -> {
                if (!steering.hasTarget()) {
                    Optional<Vec3d> target = NavTargets.pickLongTermTarget(bot.getServerWorld(), bot, random);
                    if (target.isEmpty()) {
                        target = NavTargets.pickInGameTarget(bot.getServerWorld(), bot, random);
                    }
                    if (target.isPresent()) {
                        steering.setTarget(target.get(), allowSprint);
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
        float roll = random.nextFloat();
        if (roll < 0.32f && seatCooldownTicks <= 0) {
            activityGoal = ActivityGoal.SIT_LOUNGE;
            pauseTicks = 10 + random.nextInt(20);
        } else if (roll < 0.52f) {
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

    private void tickAmbientLook() {
        if (age >= nextIdleLookTick) {
            float yaw = bot.getYaw() + (random.nextFloat() - 0.5f) * 80.0f;
            float pitch = (random.nextFloat() - 0.5f) * 18.0f;
            steering.lookAtIdle(yaw, pitch);
            nextIdleLookTick = age + 55 + random.nextInt(95);
        } else {
            steering.tickIdleLook();
        }
    }

    public int age() {
        return age;
    }
}