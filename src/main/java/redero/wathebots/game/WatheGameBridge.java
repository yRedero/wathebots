package redero.wathebots.game;

import dev.doctor4t.wathe.api.GameMode;
import dev.doctor4t.wathe.api.event.AllowPlayerOpenLockedDoor;
import dev.doctor4t.wathe.api.event.GameEvents;
import dev.doctor4t.wathe.cca.GameWorldComponent;
import net.minecraft.world.World;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.nav.NavGridManager;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Bridges WATHE's game lifecycle into the bot brains:
 *
 * <pre>
 * startGame            → status STARTING (readyArea count includes bots!)
 * initializeGame       → ON_GAME_START → roles/keys/items assigned → ON_FINISH_INITIALIZE
 * ...round...
 * finalizeGame         → ON_GAME_STOP → cleanup → ON_FINISH_FINALIZE
 * </pre>
 */
public final class WatheGameBridge {
    private WatheGameBridge() {}

    public static void init() {
        // --- lifecycle ---
        GameEvents.ON_GAME_START.register(WatheGameBridge::onGameStart);
        GameEvents.ON_FINISH_INITIALIZE.register(WatheGameBridge::onFinishInitialize);
        GameEvents.ON_GAME_STOP.register(WatheGameBridge::onGameStop);
        GameEvents.ON_FINISH_FINALIZE.register(WatheGameBridge::onFinishFinalize);

        // --- doors: in "event" mode bots may open locked cabin doors; NEVER bypass WATHE's crowbar lock on TrainDoorBlock OR killer lockpick jams ---
        AllowPlayerOpenLockedDoor.EVENT.register(player -> {
            if (!BotRegistry.isBot(player)) return false;
            World world = player.getWorld();
            boolean gameRunning = GameWorldComponent.KEY.get(world).isRunning();
            // In the pre-game lobby, bots are always allowed to open boarding TrainDoorBlocks by hand
            if (!gameRunning) {
                return true;
            }
            if ("keys".equalsIgnoreCase(redero.wathebots.config.BotConfig.get().doorMode)) return false;
            boolean trainMoving = dev.doctor4t.wathe.cca.TrainWorldComponent.KEY.get(world).getSpeed() > 0;
            net.minecraft.util.math.Vec3d eye = player.getEyePos();
            net.minecraft.util.math.Vec3d end = eye.add(
                    net.minecraft.util.math.Vec3d.fromPolar(player.getPitch(), player.getYaw()).multiply(5.0));
            net.minecraft.util.hit.BlockHitResult hit = world.raycast(
                    new net.minecraft.world.RaycastContext(
                            eye,
                            end,
                            net.minecraft.world.RaycastContext.ShapeType.OUTLINE,
                            net.minecraft.world.RaycastContext.FluidHandling.NONE,
                            player));
            if (hit.getType() == net.minecraft.util.hit.HitResult.Type.BLOCK) {
                net.minecraft.util.math.BlockPos hitPos = hit.getBlockPos();
                net.minecraft.block.BlockState hitState = world.getBlockState(hitPos);
                if (trainMoving && hitState.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock) {
                    return false;
                }
                if (hitState.getBlock() instanceof dev.doctor4t.wathe.block.SmallDoorBlock) {
                    net.minecraft.util.math.BlockPos lower = hitState.get(dev.doctor4t.wathe.block.SmallDoorBlock.HALF)
                            == net.minecraft.block.enums.DoubleBlockHalf.UPPER ? hitPos.down() : hitPos;
                    if (world.getBlockEntity(lower) instanceof dev.doctor4t.wathe.block_entity.SmallDoorBlockEntity doorBe
                            && doorBe.isJammed()) {
                        return false;
                    }
                    return true;
                }
            }
            // Fail-closed fallback: if the bot interacted slightly off-axis, refuse if any locked TrainDoorBlock or jammed door is within reach
            for (net.minecraft.util.math.BlockPos near : net.minecraft.util.math.BlockPos.iterateOutwards(player.getBlockPos(), 2, 1, 2)) {
                net.minecraft.block.BlockState nearState = world.getBlockState(near);
                if (trainMoving && nearState.getBlock() instanceof dev.doctor4t.wathe.block.TrainDoorBlock
                        && !nearState.get(dev.doctor4t.wathe.block.DoorPartBlock.OPEN)) {
                    return false;
                }
                if (nearState.getBlock() instanceof dev.doctor4t.wathe.block.SmallDoorBlock) {
                    net.minecraft.util.math.BlockPos lower = nearState.get(dev.doctor4t.wathe.block.SmallDoorBlock.HALF)
                            == net.minecraft.block.enums.DoubleBlockHalf.UPPER ? near.down() : near;
                    if (world.getBlockEntity(lower) instanceof dev.doctor4t.wathe.block_entity.SmallDoorBlockEntity doorBe
                            && doorBe.isJammed()) {
                        return false;
                    }
                }
            }
            return true;
        });

        LOGGER.info("[wathebots] game bridge registered");
    }

    private static void onGameStart(GameMode gameMode) {
        AutoStartManager.reset();
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        LOGGER.info("[wathebots] game starting: {}", gameMode);
        for (BotController controller : registry.all()) {
            controller.onGameStart();
        }
    }

    private static void onFinishInitialize(World world, GameWorldComponent game) {
        // the train template was just re-cloned into the play area → fresh grid snapshot
        NavGridManager.onRoundStart();
        // P5a E.4: fresh staggered round — per-bot first-words delays, cleared budgets
        redero.wathebots.speech.SpeechScheduler.onRoundStart(world.getServer());
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        for (BotController controller : registry.all()) {
            if (controller.bot.getWorld() == world) {
                controller.onFinishInitialize(game);
            }
        }
    }

    private static void onGameStop(GameMode gameMode) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        LOGGER.info("[wathebots] game stopping: {}", gameMode);
        for (BotController controller : registry.all()) {
            controller.onGameStop();
        }
    }

    private static void onFinishFinalize(World world, GameWorldComponent game) {
        BotRegistry registry = BotRegistry.get();
        if (registry == null) return;
        for (BotController controller : registry.all()) {
            if (controller.bot.getWorld() == world) {
                controller.onFinishFinalize();
            }
        }
    }
}