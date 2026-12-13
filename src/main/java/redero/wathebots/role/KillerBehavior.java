package redero.wathebots.role;

import dev.doctor4t.wathe.api.WatheGameModes;
import dev.doctor4t.wathe.cca.GameTimeComponent;
import dev.doctor4t.wathe.cca.GameWorldComponent;
import dev.doctor4t.wathe.cca.PlayerShopComponent;
import dev.doctor4t.wathe.cca.WorldBlackoutComponent;
import dev.doctor4t.wathe.index.WatheItems;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotReportBus;
import redero.wathebots.config.BotConfig;
import redero.wathebots.game.WatheActions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Stealth-aware killer behavior:
 * <ul>
 *   <li>Waits out an initial scatter grace period so everyone spreads across the train.</li>
 *   <li>Keeps the knife <b>holstered</b> whenever witnesses are watching.</li>
 *   <li>By default only stabs with <b>0 witnesses</b>. High-{@code crazy} killers may
 *       occasionally risk a kill with <b>1 witness</b> — then immediately frame that
 *       witness on {@link BotReportBus}!</li>
 *   <li>Walks away casually after a kill.</li>
 * </ul>
 */
public class KillerBehavior implements RoleBehavior {
    private static final double STAB_RANGE = 2.8;
    private static final double WITNESS_RANGE = 14.0;

    private final Set<UUID> teammates = new HashSet<>();
    private UUID targetId;
    private int reactionTicks;
    private int cooldownWalkAwayTicks;
    private int holsterDelayTicks;
    private int rebuyCheckTicks;
    private boolean secretMurderRound;

    @Override
    public void onStart(BotController ctx) {
        teammates.clear();
        targetId = null;
        reactionTicks = 0;
        // Let the lobby scatter along the train before hunting (20–40s, scaled by personality)
        int baseGrace = 20 * 20;
        int extra = Math.round(ctx.personality.caution * 20 * 18);
        cooldownWalkAwayTicks = baseGrace + ctx.random.nextInt(Math.max(1, extra));
        rebuyCheckTicks = 20;

        ServerWorld world = ctx.bot.getServerWorld();
        GameWorldComponent game = GameWorldComponent.KEY.get(world);
        secretMurderRound = game.getGameMode() == WatheGameModes.SECRET_MURDER;
        if (!secretMurderRound && game.getGameMode() != WatheGameModes.LOOSE_ENDS) {
            teammates.addAll(game.getAllKillerTeamPlayers());
            teammates.remove(ctx.bot.getUuid());
        }
    }

    @Override
    public void tick(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        ctx.memory.recordVisitedX(bot.getBlockX(), bot.getServerWorld().getTime());

        // Periodic killer economy & item decision making
        if (--rebuyCheckTicks <= 0) {
            rebuyCheckTicks = 60;
            considerShopPurchases(ctx);
        }

        // Always keep knife holstered while blending in
        boolean knifeReady = WatheActions.hasItem(bot, s -> s.isOf(WatheItems.KNIFE))
                && !bot.getItemCooldownManager().isCoolingDown(WatheItems.KNIFE);

        if (holsterDelayTicks > 0) {
            holsterDelayTicks--;
            if (holsterDelayTicks == 0) {
                holsterKnife(bot);
            }
            ctx.tickWander(false);
            return;
        }

        boolean blackout = false;
        boolean lateRound = false;
        try {
            blackout = WorldBlackoutComponent.KEY.get(bot.getWorld()).isBlackoutActive();
            int remaining = GameTimeComponent.KEY.get(bot.getWorld()).getTime();
            lateRound = remaining > 0 && remaining < 20 * 120; // under 2 minutes left
        } catch (Exception ignored) {}

        // Capitalize immediately when ANY killer activates a blackout!
        if (blackout && cooldownWalkAwayTicks > 20) {
            cooldownWalkAwayTicks = Math.min(cooldownWalkAwayTicks, 20);
        }

        // Active evidence cleanup: if carrying a BODY_BAG and a corpse is nearby with 0 witnesses, bag it
        if (WatheActions.hasItem(bot, s -> s.isOf(WatheItems.BODY_BAG)) && ctx.canUseRoof()) {
            var bodies = bot.getServerWorld().getEntitiesByClass(
                    dev.doctor4t.wathe.entity.PlayerBodyEntity.class,
                    bot.getBoundingBox().expand(4.0),
                    b -> !b.isRemoved());
            if (!bodies.isEmpty()) {
                var body = bodies.get(0);
                if (bot.squaredDistanceTo(body) <= 3.0 * 3.0) {
                    if (WatheActions.tryBagBody(bot, body)) {
                        holsterDelayTicks = 6;
                        return;
                    }
                } else {
                    ctx.moveTo(body.getPos(), false);
                    ctx.steering.tick();
                    return;
                }
            }
        }

        // Active scorpion bed trap: when alone near an unoccupied bed, plant it!
        if (WatheActions.hasItem(bot, s -> s.isOf(WatheItems.SCORPION)) && ctx.canUseRoof()) {
            var bed = redero.wathebots.bot.movement.NavTargets.findNearbyBed(
                    bot.getServerWorld(), bot.getBlockPos(), 10);
            if (bed.isPresent()) {
                var pos = bed.get();
                if (bot.squaredDistanceTo(pos.toCenterPos()) <= 2.8 * 2.8) {
                    if (WatheActions.tryPlaceScorpion(bot, pos)) {
                        holsterDelayTicks = 6;
                        return;
                    }
                } else {
                    ctx.moveTo(pos.toCenterPos(), false);
                    ctx.steering.tick();
                    return;
                }
            }
        }

        // Active poison vial use: when alone near an unpoisoned food/drink tray, poison it!
        if (WatheActions.hasItem(bot, s -> s.isOf(WatheItems.POISON_VIAL)) && ctx.canUseRoof()) {
            var tray = redero.wathebots.bot.movement.NavTargets.findNearbyFoodOrDrinkTray(
                    bot.getServerWorld(), bot.getBlockPos(), ctx.random.nextBoolean(), 10);
            if (tray.isPresent()) {
                var pos = tray.get();
                if (bot.getServerWorld().getBlockEntity(pos) instanceof dev.doctor4t.wathe.block_entity.BeveragePlateBlockEntity plate
                        && plate.getPoisoner() == null) {
                    if (bot.squaredDistanceTo(pos.toCenterPos()) <= 2.8 * 2.8) {
                        if (WatheActions.tryPoisonTray(bot, pos)) {
                            holsterDelayTicks = 6;
                            return;
                        }
                    } else {
                        ctx.moveTo(pos.toCenterPos(), false);
                        ctx.steering.tick();
                        return;
                    }
                }
            }
        }

        // Active crowbar use: if carrying a CROWBAR and alone near an exterior vestibule door,
        // jam it open and occasionally wait on the outside bar to ambush investigators!
        if (WatheActions.hasItem(bot, s -> s.isOf(WatheItems.CROWBAR))
                && !bot.getItemCooldownManager().isCoolingDown(WatheItems.CROWBAR)
                && ctx.canUseRoof()) {
            var grid = redero.wathebots.nav.NavGridManager.get();
            if (grid != null && grid.isComplete()) {
                var route = grid.findNearestRoofRoute(bot.getServerWorld(), bot.getBlockPos());
                if (route != null && bot.squaredDistanceTo(route.doorPos().toCenterPos()) <= 3.5 * 3.5) {
                    if (ctx.random.nextFloat() < 0.65f) {
                        if (ctx.commandClimbRoof(false, true)) return; // outside bar ambush
                    } else if (WatheActions.tryCrowbarDoor(bot, route.doorPos())) {
                        holsterDelayTicks = 6;
                        return;
                    }
                }
            }
        }

        if ((cooldownWalkAwayTicks > 0 && !(blackout && cooldownWalkAwayTicks < 100)) || !knifeReady) {
            if (cooldownWalkAwayTicks > 0) cooldownWalkAwayTicks--;
            holsterKnife(bot);
            // Panic-sprint away right after a risky kill; walk calmly once composed
            boolean panicSprint = cooldownWalkAwayTicks > 140 && ctx.personality.steadiness < 0.55f;
            ctx.tickWander(panicSprint);
            return;
        }

        // When patrolling the train roof, stay on the roof centerline instead of stalling toward targets inside!
        if (bot.getY() >= 125.5 && !ctx.isClimbingRoof()) {
            holsterKnife(bot);
            ctx.tickWander(false);
            return;
        }

        ServerPlayerEntity target = resolveTarget(ctx);
        if (target == null) {
            holsterKnife(bot);
            // Process-of-elimination sweep: head toward the least-recently-visited car segment
            if (!ctx.steering.hasTarget()) {
                var grid = redero.wathebots.nav.NavGridManager.get();
                if (grid != null && grid.isComplete()) {
                    var stats = grid.stats();
                    var unvisitedX = ctx.memory.leastVisitedCarX(
                            stats.minX() + 10, stats.minX() + stats.sx() - 10, bot.getServerWorld().getTime());
                    if (unvisitedX.isPresent()) {
                        var spot = grid.nearestWalkable(
                                new net.minecraft.util.math.BlockPos(unvisitedX.get(), bot.getBlockY(), bot.getBlockZ()), 6);
                        if (spot != null && grid.componentAt(spot) == grid.componentAt(grid.nearestWalkable(bot.getBlockPos(), 3))) {
                            ctx.moveTo(spot.toCenterPos(), false);
                            ctx.steering.tick();
                            return;
                        }
                    }
                }
            }
            ctx.tickWander(false);
            return;
        }

        double dist = bot.distanceTo(target);
        if (dist <= STAB_RANGE && bot.canSee(target)) {
            List<ServerPlayerEntity> witnesses = findWitnesses(bot, target);
            boolean canKill;
            ServerPlayerEntity frameWitness = null;

            if (witnesses.isEmpty()) {
                canKill = true;
            } else if (witnesses.size() == 1
                    && (blackout || lateRound || ctx.personality.willingToRiskOneWitness(ctx.random))) {
                canKill = true;
                frameWitness = witnesses.get(0);
            } else {
                canKill = false;
            }

            if (!canKill) {
                // Too many eyes — optionally drop a firecracker distraction, then keep knife hidden
                if (witnesses.size() >= 2 && WatheActions.hasItem(bot, s -> s.isOf(WatheItems.FIRECRACKER))
                        && ctx.random.nextFloat() < 0.35f) {
                    WatheActions.tryUseFirecracker(bot);
                }
                holsterKnife(bot);
                reactionTicks = 0;
                cooldownWalkAwayTicks = 40 + ctx.random.nextInt(60);
                targetId = null;
                ctx.tickWander(false);
                return;
            }

            WatheActions.selectHotbarSlot(bot, s -> s.isOf(WatheItems.KNIFE));
            ctx.steering.face(target.getEyePos());
            if (reactionTicks <= 0) {
                int base = ctx.personality.reactionDelayTicks(ctx.random, 8, 26);
                // In secret_murder everyone is dangerous (incl. roof threats) — react faster
                if (secretMurderRound) base = Math.max(5, Math.round(base * 0.7f));
                reactionTicks = base;
            } else {
                reactionTicks--;
                if (reactionTicks == 0) {
                    // On an open-sky outside carriage with 0 witnesses, try knocking the target off the train!
                    if (witnesses.isEmpty() && bot.getServerWorld().isSkyVisible(target.getBlockPos())
                            && ctx.random.nextFloat() < 0.45f) {
                        var dir = target.getPos().subtract(bot.getPos());
                        double sideZ = target.getZ() >= -536.0 ? 1.0 : -1.0;
                        target.addVelocity(dir.x * 0.12, 0.28, sideZ * 0.72);
                        target.velocityModified = true;
                        bot.swingHand(net.minecraft.util.Hand.MAIN_HAND);
                        targetId = null;
                        holsterDelayTicks = 10;
                        cooldownWalkAwayTicks = 100 + ctx.random.nextInt(120);
                        return;
                    }
                    if (WatheActions.tryStab(bot, target)) {
                        targetId = null;
                        // Keep the knife visibly drawn briefly before holstering (readable & fair)
                        holsterDelayTicks = 12 + ctx.random.nextInt(8);
                        if (frameWitness != null) {
                            String wName = frameWitness.getName().getString();
                            BotReportBus.reportSighting(
                                    ctx,
                                    frameWitness.getUuid(),
                                    wName,
                                    "WAIT — " + wName + " just killed " + target.getName().getString() + " right in front of me!",
                                    0.58f,
                                    true);
                        }
                        cooldownWalkAwayTicks = (lateRound ? 80 : 160) + ctx.random.nextInt(lateRound ? 90 : 200);
                        ctx.steering.stop();
                    }
                    return;
                }
            }
            return;
        }

        // Stalk toward the target with knife hidden (using A* pathing via moveTo)
        holsterKnife(bot);
        reactionTicks = 0;
        if (!ctx.steering.hasTarget() || ctx.steering.target().squaredDistanceTo(target.getPos()) > 9.0) {
            ctx.moveTo(target.getPos(), dist > 10.0 && ctx.personality.aggression > 0.5f);
        }
        ctx.steering.tick();
    }

    /**
     * Spend killer balance purposefully based on role needs and personality:
     * 1) Knife first, 2) Lockpick in keys doorMode, 3) Crowbar for exterior/roof access,
     * 4) Blackout (200) before hunting when bold, 5) Psycho Mode (300) for high-crazy killers.
     */
    private void considerShopPurchases(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        int balance = PlayerShopComponent.KEY.get(bot).balance;
        if (balance < 25) return;

        // 1. Always secure a knife first (100)
        if (!WatheActions.hasItem(bot, s -> s.isOf(WatheItems.KNIFE))) {
            WatheActions.tryBuy(bot, WatheItems.KNIFE);
            return;
        }

        // 2. In keys mode, buy a lockpick (50) so locked cabin doors don't block hunts
        if ("keys".equalsIgnoreCase(BotConfig.get().doorMode)
                && balance >= 50
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.LOCKPICK))) {
            WatheActions.tryBuy(bot, WatheItems.LOCKPICK);
            return;
        }

        // 3. Aggressive or crazy killers buy a crowbar (25) to open exterior/roof routes
        if (balance >= 75
                && (ctx.personality.aggression > 0.45f || ctx.personality.crazy > 0.35f)
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.CROWBAR))) {
            WatheActions.tryBuy(bot, WatheItems.CROWBAR);
            return;
        }

        // 3b. Distraction firecracker (10)
        if (balance >= 10
                && ctx.personality.aggression > 0.35f
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.FIRECRACKER))) {
            WatheActions.tryBuy(bot, WatheItems.FIRECRACKER);
            return;
        }

        // 3c. Patient/cautious killers buy a Poison Vial (100) to spike food platters or drink trays
        if (balance >= 100
                && ctx.personality.caution > 0.45f
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.POISON_VIAL))
                && ctx.random.nextFloat() < 0.45f) {
            WatheActions.tryBuy(bot, WatheItems.POISON_VIAL);
            return;
        }

        // 3d. Tricky killers buy a Scorpion (150) to trap a cabin bed
        if (balance >= 150
                && ctx.personality.crazy > 0.40f
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.SCORPION))
                && ctx.random.nextFloat() < 0.35f) {
            WatheActions.tryBuy(bot, WatheItems.SCORPION);
            return;
        }

        // 4. High-caution killers buy a Body Bag (200) to clean up evidence
        if (balance >= 200
                && ctx.personality.caution > 0.55f
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.BODY_BAG))) {
            WatheActions.tryBuy(bot, WatheItems.BODY_BAG);
            return;
        }

        // 5. High-crazy killers with 300+ may trigger Psycho Mode
        if (balance >= 300 && ctx.personality.crazy > 0.65f && ctx.random.nextFloat() < 0.35f) {
            WatheActions.tryBuy(bot, WatheItems.PSYCHO_MODE);
            return;
        }

        // 6. Bold killers with 200+ trigger a Blackout right before hunting
        if (balance >= 200 && cooldownWalkAwayTicks <= 40
                && ctx.personality.aggression > 0.4f && ctx.random.nextFloat() < 0.4f) {
            WatheActions.tryBuy(bot, WatheItems.BLACKOUT);
        }
    }

    private void holsterKnife(ServerPlayerEntity bot) {
        if (bot.getMainHandStack().isOf(WatheItems.KNIFE)) {
            int safe = WatheActions.selectHotbarSlot(bot, s -> !s.isOf(WatheItems.KNIFE));
            if (safe < 0) {
                // Pick an empty slot so we aren't openly carrying the knife
                for (int i = 0; i < 9; i++) {
                    if (bot.getInventory().getStack(i).isEmpty()) {
                        bot.getInventory().selectedSlot = i;
                        break;
                    }
                }
            }
        }
    }

    private List<ServerPlayerEntity> findWitnesses(ServerPlayerEntity killer, ServerPlayerEntity target) {
        List<ServerPlayerEntity> result = new ArrayList<>();
        double witnessSq = WITNESS_RANGE * WITNESS_RANGE;
        for (ServerPlayerEntity other : killer.getServerWorld().getPlayers()) {
            if (other == killer || other == target) continue;
            if (!other.isAlive() || other.isSpectator()) continue;
            if (teammates.contains(other.getUuid())) continue;
            if (other.squaredDistanceTo(killer) <= witnessSq && other.canSee(killer)) {
                result.add(other);
            }
        }
        return result;
    }

    private ServerPlayerEntity resolveTarget(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        ServerWorld world = bot.getServerWorld();
        if (targetId != null) {
            ServerPlayerEntity existing = world.getServer().getPlayerManager().getPlayer(targetId);
            if (existing != null && existing.isAlive() && !existing.isSpectator()) {
                return existing;
            }
            targetId = null;
        }

        UUID knownVig = ctx.memory.knownVigilanteId().orElse(null);

        // Prefer isolated targets (fewer nearby players)
        ServerPlayerEntity best = null;
        double bestScore = Double.MAX_VALUE;
        for (ServerPlayerEntity candidate : world.getPlayers()) {
            if (candidate == bot || !candidate.isAlive() || candidate.isSpectator()) continue;
            if (teammates.contains(candidate.getUuid())) continue;
            double dist = candidate.distanceTo(bot);
            int nearby = 0;
            for (ServerPlayerEntity other : world.getPlayers()) {
                if (other == bot || other == candidate || !other.isAlive() || other.isSpectator()) continue;
                if (other.distanceTo(candidate) < WITNESS_RANGE) nearby++;
            }
            double score = dist + nearby * 18.0;
            // Avoid the known vigilante (strongly deprioritize unless desperate/isolated!)
            if (knownVig != null && candidate.getUuid().equals(knownVig)) {
                score += 35.0;
            }
            // Teammate opportunity: prioritize a civilian currently near a killer teammate (double-team!)
            for (UUID mateId : teammates) {
                ServerPlayerEntity mate = world.getServer().getPlayerManager().getPlayer(mateId);
                if (mate != null && mate.isAlive() && !mate.isSpectator()
                        && mate.squaredDistanceTo(candidate) <= 6.5 * 6.5) {
                    score -= 14.0;
                    break;
                }
            }
            // Killer instinct: prioritize targets with low mood (easier to isolate/gaslight!)
            try {
                float mood = dev.doctor4t.wathe.cca.PlayerMoodComponent.KEY.get(candidate).getMood();
                if (mood < 0.55f) score -= 10.0;
            } catch (Exception ignored) {}
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        if (best != null) targetId = best.getUuid();
        return best;
    }
}
