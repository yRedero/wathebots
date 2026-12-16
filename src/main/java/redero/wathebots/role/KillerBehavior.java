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
import redero.wathebots.bot.BotMemory;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.bot.BotRegistry;
import redero.wathebots.bot.BotReportBus;
import redero.wathebots.config.BotConfig;
import redero.wathebots.game.WatheActions;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Stealth-aware killer behavior with six personality-weighted rotating strategies (P5B2 Item 4):
 * <ul>
 *   <li>{@link KillerStrategy#STALK_ISOLATED} — hunts targets with stale/isolated sightings.</li>
 *   <li>{@link KillerStrategy#POISON_SABOTEUR} — buys and spikes food platters / drink trays.</li>
 *   <li>{@link KillerStrategy#BLACKOUT_STRIKER} — triggers blackouts and capitalizes aggressively.</li>
 *   <li>{@link KillerStrategy#FIRECRACKER_LURER} — buys/drops firecrackers for noise-masked strikes.</li>
 *   <li>{@link KillerStrategy#SOCIAL_BLENDER} — blends into crowds and strikes when groups split.</li>
 *   <li>{@link KillerStrategy#ROOF_AMBUSH} — capped at 1 ambusher server-wide, ≤5–10% weight, 0% if caution &gt; 0.6.</li>
 * </ul>
 */
public class KillerBehavior implements RoleBehavior {
    public enum KillerStrategy {
        STALK_ISOLATED,
        POISON_SABOTEUR,
        BLACKOUT_STRIKER,
        FIRECRACKER_LURER,
        SOCIAL_BLENDER,
        ROOF_AMBUSH
    }

    private static final double STAB_RANGE = 2.8;
    private static final double KNIFE_PREPARE_RANGE = 4.6;
    private static final double KNIFE_ABORT_RANGE = 5.6;
    private static final double WITNESS_RANGE = 14.0;

    private final Set<UUID> teammates = new HashSet<>();
    private UUID targetId;
    private int reactionTicks;
    private int knifeChargeTicks;
    private int knifeTargetWindup;
    private int cooldownWalkAwayTicks;
    private int holsterDelayTicks;
    private int rebuyCheckTicks;
    private boolean secretMurderRound;

    private KillerStrategy activeStrategy = KillerStrategy.STALK_ISOLATED;
    private int strategyTimerTicks;
    private int roofAmbushCooldownTicks;

    public KillerStrategy activeStrategy() {
        return activeStrategy;
    }

    /** Called by {@link BotController} when a roof ambush finishes or aborts so the killer rotates cleanly. */
    public void onRoofAmbushFinished(BotController ctx) {
        roofAmbushCooldownTicks = 20 * 65; // 65s cooldown before eligible again
        rotateStrategy(ctx, true);
    }

    @Override
    public void onStart(BotController ctx) {
        teammates.clear();
        targetId = null;
        reactionTicks = 0;
        knifeChargeTicks = 0;
        knifeTargetWindup = 0;
        holsterDelayTicks = 0;
        roofAmbushCooldownTicks = 0;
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

        activeStrategy = KillerStrategy.STALK_ISOLATED;
        rotateStrategy(ctx, true); // never start straight into roof ambush during scatter grace
    }

    private void rotateStrategy(BotController ctx, boolean excludeRoof) {
        KillerStrategy prev = activeStrategy;
        BotPersonality p = ctx.personality;
        BotRegistry reg = BotRegistry.get();
        int activeAmbushers = reg != null ? reg.countActiveRoofAmbushers() : 0;

        int wStalk = 20 + Math.round(p.crazy * 24.0f + (1.0f - p.caution) * 18.0f);
        int wPoison = 14 + Math.round(p.skill * 30.0f + p.caution * 10.0f);
        int wBlackout = 14 + Math.round(p.aggression * 32.0f);
        int wFirecracker = 12 + Math.round(p.curiosity * 28.0f);
        int wSocial = 16 + Math.round(p.socialness * 28.0f)
                + (p.quirk == BotPersonality.Quirk.NOSY || p.quirk == BotPersonality.Quirk.CALM ? 12 : 0);

        // Roof ambush strictly capped: max 1 active globally, 0% if caution > 0.6, <= 5-10% total share
        boolean roofAllowed = !excludeRoof
                && activeAmbushers == 0
                && p.caution <= 0.60f
                && roofAmbushCooldownTicks <= 0;
        int otherTotal = wStalk + wPoison + wBlackout + wFirecracker + wSocial;
        int maxRoofWeight = secretMurderRound
                ? Math.max(4, otherTotal / 14)   // ~6.5% in secret_murder
                : Math.max(5, otherTotal / 11);  // ~8.3% in standard murder
        int wRoof = roofAllowed
                ? Math.min(maxRoofWeight, Math.max(3, Math.round((1.0f - p.caution) * 12.0f)))
                : 0;

        int[] weights = {wStalk, wPoison, wBlackout, wFirecracker, wSocial, wRoof};
        KillerStrategy[] vals = KillerStrategy.values();
        int total = 0;
        for (int w : weights) total += w;
        int roll = ctx.random.nextInt(Math.max(1, total));
        KillerStrategy chosen = KillerStrategy.STALK_ISOLATED;
        for (int i = 0; i < vals.length; i++) {
            roll -= weights[i];
            if (roll < 0) {
                chosen = vals[i];
                break;
            }
        }
        activeStrategy = chosen;
        // Rotate every 45–75 s (900–1500 ticks)
        strategyTimerTicks = 900 + ctx.random.nextInt(601);
        LOGGER.info("[wathebots] {} strategy {} -> {}", ctx.name, prev, activeStrategy);
    }

    @Override
    public void tick(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        long now = bot.getServerWorld().getTime();
        ctx.memory.recordVisitedX(bot.getBlockX(), now);

        if (roofAmbushCooldownTicks > 0) roofAmbushCooldownTicks--;
        if (--strategyTimerTicks <= 0) {
            rotateStrategy(ctx, false);
        }

        // Active Psycho Mode rampage: keep bat equipped, sprint at nearest target, ignore witnesses!
        if (WatheActions.isPsychoActive(bot)) {
            holsterDelayTicks = 0;
            cooldownWalkAwayTicks = 0;
            ctx.requestHoldItem(20);
            WatheActions.equipFromInventory(bot, s -> s.isOf(WatheItems.BAT));
            ServerPlayerEntity psychoTarget = resolvePsychoTarget(ctx);
            if (psychoTarget == null) {
                ctx.tickWander(true);
                return;
            }
            double pDist = bot.distanceTo(psychoTarget);
            if (pDist <= 3.1 && redero.wathebots.bot.BotSight.canSee(bot, psychoTarget)) {
                ctx.steering.face(psychoTarget.getEyePos());
                WatheActions.tryBatHit(bot, psychoTarget);
            }
            if (!ctx.steering.hasTarget() || ctx.steering.target().squaredDistanceTo(psychoTarget.getPos()) > 4.0) {
                ctx.moveTo(psychoTarget.getPos(), true);
            }
            ctx.steering.tick();
            return;
        }

        boolean knifeReady = WatheActions.hasItem(bot, s -> s.isOf(WatheItems.KNIFE))
                && !bot.getItemCooldownManager().isCoolingDown(WatheItems.KNIFE);

        boolean blackout = false;
        boolean lateRound = false;
        try {
            blackout = WorldBlackoutComponent.KEY.get(bot.getWorld()).isBlackoutActive();
            int remaining = GameTimeComponent.KEY.get(bot.getWorld()).getTime();
            lateRound = remaining > 0 && remaining < 20 * 120; // under 2 minutes left
        } catch (Exception ignored) {}

        // Periodic killer economy & item decision making (guided by active strategy & tactical context)
        if (--rebuyCheckTicks <= 0) {
            rebuyCheckTicks = 60;
            considerShopPurchases(ctx, blackout, lateRound, knifeReady);
        }

        if (holsterDelayTicks > 0) {
            holsterDelayTicks--;
            ctx.requestHoldItem(Math.max(1, holsterDelayTicks));
            if (holsterDelayTicks == 0) {
                holsterKnife(bot);
            }
            ctx.tickWander(false);
            return;
        }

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
                    ctx.requestHoldItem(14);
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
                    ctx.requestHoldItem(14);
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

        // Strategy: POISON_SABOTEUR (or opportunistic poison vial use when alone near an unpoisoned tray)
        if (WatheActions.hasItem(bot, s -> s.isOf(WatheItems.POISON_VIAL)) && ctx.canUseRoof()) {
            int searchRadius = activeStrategy == KillerStrategy.POISON_SABOTEUR ? 24 : 10;
            var tray = redero.wathebots.bot.movement.NavTargets.findNearbyFoodOrDrinkTray(
                    bot.getServerWorld(), bot.getBlockPos(), ctx.random.nextBoolean(), searchRadius);
            if (tray.isPresent()) {
                var pos = tray.get();
                if (bot.getServerWorld().getBlockEntity(pos) instanceof dev.doctor4t.wathe.block_entity.BeveragePlateBlockEntity plate
                        && plate.getPoisoner() == null) {
                    if (bot.squaredDistanceTo(pos.toCenterPos()) <= 2.8 * 2.8) {
                        ctx.requestHoldItem(14);
                        if (WatheActions.tryPoisonTray(bot, pos)) {
                            holsterDelayTicks = 6;
                            if (activeStrategy == KillerStrategy.POISON_SABOTEUR) {
                                rotateStrategy(ctx, false);
                            }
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

        // Strategy: ROOF_AMBUSH — strictly capped at 1 active ambusher globally (Item 4.1)
        if (activeStrategy == KillerStrategy.ROOF_AMBUSH
                && WatheActions.hasItem(bot, s -> s.isOf(WatheItems.CROWBAR))
                && !bot.getItemCooldownManager().isCoolingDown(WatheItems.CROWBAR)
                && ctx.canUseRoof()) {
            BotRegistry reg = BotRegistry.get();
            if (reg != null && reg.countActiveRoofAmbushers() >= 1) {
                // Another killer already claimed the roof ambush slot — rotate immediately
                rotateStrategy(ctx, true);
            } else {
                var grid = redero.wathebots.nav.NavGridManager.get();
                if (grid != null && grid.isComplete()) {
                    var route = grid.findNearestRoofRoute(bot.getServerWorld(), bot.getBlockPos());
                    if (route != null) {
                        if (bot.squaredDistanceTo(route.doorPos().toCenterPos()) <= 16.0 * 16.0) {
                            if (ctx.commandClimbRoof(false, true)) {
                                return;
                            }
                        } else {
                            ctx.moveTo(route.insideStand().toCenterPos(), false);
                            ctx.steering.tick();
                            return;
                        }
                    }
                }
            }
        }

        if ((cooldownWalkAwayTicks > 0 && !(blackout && cooldownWalkAwayTicks < 100)) || !knifeReady) {
            if (cooldownWalkAwayTicks > 0) cooldownWalkAwayTicks--;
            holsterKnife(bot);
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

        // Strategy: SOCIAL_BLENDER — blend calmly in populated areas until a clean 0-witness opportunity appears
        if (activeStrategy == KillerStrategy.SOCIAL_BLENDER && !blackout && !lateRound) {
            ServerPlayerEntity opportunistic = findImmediateZeroWitnessTarget(ctx);
            if (opportunistic == null) {
                holsterKnife(bot);
                ctx.tickWander(false);
                return;
            }
            targetId = opportunistic.getUuid();
        }

        ServerPlayerEntity target = resolveTarget(ctx, now);
        if (target == null) {
            holsterKnife(bot);
            if (!ctx.steering.hasTarget()) {
                var grid = redero.wathebots.nav.NavGridManager.get();
                if (grid != null && grid.isComplete()) {
                    var stats = grid.stats();
                    var unvisitedX = ctx.memory.leastVisitedCarX(
                            stats.minX() + 10, stats.minX() + stats.sx() - 10, now);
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
        boolean alreadyCharging = knifeTargetWindup > 0 && bot.isUsingItem() && bot.getActiveItem().isOf(WatheItems.KNIFE);
        double engageRange = alreadyCharging ? KNIFE_ABORT_RANGE : KNIFE_PREPARE_RANGE;
        if (dist <= engageRange && redero.wathebots.bot.BotSight.canSee(bot, target)) {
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
                // FIRECRACKER_LURER (or opportunistic): drop firecracker distraction to peel witnesses away
                float lureChance = activeStrategy == KillerStrategy.FIRECRACKER_LURER ? 0.80f : 0.35f;
                if (witnesses.size() >= 1 && WatheActions.hasItem(bot, s -> s.isOf(WatheItems.FIRECRACKER))
                        && ctx.random.nextFloat() < lureChance) {
                    WatheActions.cancelKnifePrepare(bot);
                    ctx.requestHoldItem(14);
                    WatheActions.tryUseFirecracker(bot);
                    holsterDelayTicks = 6;
                }
                holsterKnife(bot);
                reactionTicks = 0;
                knifeChargeTicks = 0;
                knifeTargetWindup = 0;
                cooldownWalkAwayTicks = 40 + ctx.random.nextInt(60);
                targetId = null;
                ctx.tickWander(false);
                return;
            }

            // Raise knife with WATHE's real prepare sound + UseAction.SPEAR animation and reactable windup (~1.0-1.8s)
            ctx.requestHoldItem(20);
            if (!WatheActions.beginKnifePrepare(bot)) {
                holsterKnife(bot);
                knifeChargeTicks = 0;
                knifeTargetWindup = 0;
                return;
            }
            if (knifeTargetWindup <= 0) {
                int base = Math.max(18, ctx.personality.reactionDelayTicks(ctx.random, 22, 38));
                if (secretMurderRound) base = Math.max(16, Math.round(base * 0.85f));
                knifeTargetWindup = base;
                knifeChargeTicks = 0;
            }
            knifeChargeTicks++;
            ctx.steering.face(target.getEyePos());
            if (dist > 1.85) {
                // Close distance at realistic knife-charging walk speed
                ctx.steering.walkPreciselyTo(target.getPos(), 0.58f);
            } else {
                ctx.steering.holdStill();
            }
            if (knifeChargeTicks >= knifeTargetWindup && dist <= STAB_RANGE) {
                ctx.requestHoldItem(12);
                if (WatheActions.tryStab(bot, target)) {
                    targetId = null;
                    knifeChargeTicks = 0;
                    knifeTargetWindup = 0;
                    reactionTicks = 0;
                    holsterDelayTicks = 12;
                    if (frameWitness != null) {
                        String wName = frameWitness.getName().getString();
                        BotReportBus.reportSighting(
                                ctx,
                                frameWitness.getUuid(),
                                wName,
                                "yo " + wName + " just killed " + target.getName().getString() + " right in front of me!",
                                0.58f,
                                true);
                    }
                    cooldownWalkAwayTicks = (lateRound ? 80 : 160) + ctx.random.nextInt(lateRound ? 90 : 200);
                    ctx.steering.stop();
                    // Rotate strategy immediately after every kill!
                    rotateStrategy(ctx, false);
                }
            }
            return;
        }

        // Stalk toward the target with empty hands (using A* pathing via moveTo)
        holsterKnife(bot);
        reactionTicks = 0;
        knifeChargeTicks = 0;
        knifeTargetWindup = 0;
        if (!ctx.steering.hasTarget() || ctx.steering.target().squaredDistanceTo(target.getPos()) > 9.0) {
            boolean sprint = dist > 10.0 && (ctx.personality.aggression > 0.5f
                    || activeStrategy == KillerStrategy.BLACKOUT_STRIKER && blackout);
            ctx.moveTo(target.getPos(), sprint);
        }
        ctx.steering.tick();
    }

    /**
     * Tactical gate for {@link WatheItems#BLACKOUT} (instant server-wide trigger on buy):
     * never fire blackout while one is already active, while on the roof/cooling down, or
     * when alone in an empty car — only trigger when a knife-ready killer has nearby targets
     * blocked by witnesses/crowds (or late-round pressure).
     */
    private boolean shouldTriggerBlackout(BotController ctx, boolean blackout, boolean lateRound, boolean knifeReady) {
        ServerPlayerEntity bot = ctx.bot;
        if (blackout || WatheActions.isPsychoActive(bot) || !knifeReady) return false;
        if (bot.getY() >= 125.0 || ctx.isClimbingRoof() || cooldownWalkAwayTicks > 30) return false;
        double range = lateRound ? 18.0 : 15.0;
        double rangeSq = range * range;
        int nearbyTargets = 0;
        boolean witnessBlocked = false;
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (teammates.contains(other.getUuid())) continue;
            if (other.squaredDistanceTo(bot) <= rangeSq) {
                nearbyTargets++;
                if (!findWitnesses(bot, other).isEmpty()) {
                    witnessBlocked = true;
                }
            }
        }
        if (nearbyTargets == 0) return false;
        return witnessBlocked || nearbyTargets >= 2 || lateRound;
    }

    private int countNearbyTargets(BotController ctx, double range) {
        ServerPlayerEntity bot = ctx.bot;
        double rSq = range * range;
        int count = 0;
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (teammates.contains(other.getUuid())) continue;
            if (other.squaredDistanceTo(bot) <= rSq) count++;
        }
        return count;
    }

    private ServerPlayerEntity resolvePsychoTarget(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        ServerPlayerEntity best = null;
        double bestScore = Double.MAX_VALUE;
        for (ServerPlayerEntity candidate : bot.getServerWorld().getPlayers()) {
            if (candidate == bot || !candidate.isAlive() || candidate.isSpectator()) continue;
            if (teammates.contains(candidate.getUuid())) continue;
            double dist = candidate.distanceTo(bot);
            double score = dist - (redero.wathebots.bot.BotSight.canSee(bot, candidate) ? 6.0 : 0.0);
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best;
    }

    /** Strategy-guided shop purchases; {@link WatheActions#tryBuy} automatically stows bought items out of hand. */
    private void considerShopPurchases(BotController ctx, boolean blackout, boolean lateRound, boolean knifeReady) {
        ServerPlayerEntity bot = ctx.bot;
        int balance = PlayerShopComponent.KEY.get(bot).balance;
        if (balance < 10) return;

        // 1. Always secure a knife first (100)
        if (balance >= 100 && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.KNIFE))) {
            WatheActions.tryBuy(bot, WatheItems.KNIFE);
            return;
        }

        // 2. Strategy-specific priority purchase
        switch (activeStrategy) {
            case POISON_SABOTEUR -> {
                if (balance >= 100 && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.POISON_VIAL))) {
                    WatheActions.tryBuy(bot, WatheItems.POISON_VIAL);
                    return;
                }
            }
            case BLACKOUT_STRIKER -> {
                if (balance >= 200 && shouldTriggerBlackout(ctx, blackout, lateRound, knifeReady)) {
                    WatheActions.tryBuy(bot, WatheItems.BLACKOUT);
                    return;
                }
            }
            case FIRECRACKER_LURER -> {
                if (balance >= 10 && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.FIRECRACKER))) {
                    WatheActions.tryBuy(bot, WatheItems.FIRECRACKER);
                    return;
                }
            }
            case ROOF_AMBUSH -> {
                if (balance >= 25 && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.CROWBAR))) {
                    WatheActions.tryBuy(bot, WatheItems.CROWBAR);
                    return;
                }
            }
            default -> {}
        }

        // 3. General utility purchases
        if ("keys".equalsIgnoreCase(BotConfig.get().doorMode)
                && balance >= 50
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.LOCKPICK))) {
            WatheActions.tryBuy(bot, WatheItems.LOCKPICK);
            return;
        }
        if (balance >= 150 && ctx.personality.crazy > 0.45f
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.SCORPION))
                && ctx.random.nextFloat() < 0.30f) {
            WatheActions.tryBuy(bot, WatheItems.SCORPION);
            return;
        }
        if (balance >= 200 && ctx.personality.caution > 0.55f
                && !WatheActions.hasItem(bot, s -> s.isOf(WatheItems.BODY_BAG))) {
            WatheActions.tryBuy(bot, WatheItems.BODY_BAG);
            return;
        }
        // Psycho Mode (300): trigger when inside the train with nearby targets (or late-round push)
        if (balance >= 300
                && !WatheActions.isPsychoActive(bot)
                && bot.getY() < 125.0 && !ctx.isClimbingRoof()
                && (ctx.personality.crazy > 0.50f || lateRound)
                && (countNearbyTargets(ctx, 18.0) >= 2 || (lateRound && countNearbyTargets(ctx, 22.0) >= 1))
                && ctx.random.nextFloat() < (lateRound ? 0.55f : 0.35f)) {
            if (WatheActions.tryBuy(bot, WatheItems.PSYCHO_MODE)) {
                LOGGER.info("[wathebots] {} activated PSYCHO MODE!", ctx.name);
                return;
            }
        }
        if (balance >= 200
                && shouldTriggerBlackout(ctx, blackout, lateRound, knifeReady)
                && ctx.personality.aggression > 0.45f && ctx.random.nextFloat() < 0.35f) {
            WatheActions.tryBuy(bot, WatheItems.BLACKOUT);
        }
    }

    @Override
    public void onStop(BotController ctx) {
        holsterKnife(ctx.bot);
        reactionTicks = 0;
        knifeChargeTicks = 0;
        knifeTargetWindup = 0;
    }

    private void holsterKnife(ServerPlayerEntity bot) {
        WatheActions.cancelKnifePrepare(bot);
        WatheActions.enforceEmptyHand(bot, true);
    }

    private ServerPlayerEntity findImmediateZeroWitnessTarget(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (teammates.contains(other.getUuid())) continue;
            if (other.squaredDistanceTo(bot) <= 4.5 * 4.5 && redero.wathebots.bot.BotSight.canSee(bot, other)
                    && findWitnesses(bot, other).isEmpty()) {
                return other;
            }
        }
        return null;
    }

    private List<ServerPlayerEntity> findWitnesses(ServerPlayerEntity killer, ServerPlayerEntity target) {
        List<ServerPlayerEntity> result = new ArrayList<>();
        double witnessSq = WITNESS_RANGE * WITNESS_RANGE;
        for (ServerPlayerEntity other : killer.getServerWorld().getPlayers()) {
            if (other == killer || other == target) continue;
            if (!other.isAlive() || other.isSpectator()) continue;
            if (teammates.contains(other.getUuid())) continue;
            if (other.squaredDistanceTo(killer) <= witnessSq && redero.wathebots.bot.BotSight.canSee(other, killer)) {
                result.add(other);
            }
        }
        return result;
    }

    private ServerPlayerEntity resolveTarget(BotController ctx, long now) {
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

            // D7 / Item 4.4: STALK_ISOLATED prefers targets whose latestSighting is stale or isolated
            if (activeStrategy == KillerStrategy.STALK_ISOLATED) {
                Optional<BotMemory.Sighting> last = ctx.memory.latestSighting(candidate.getUuid());
                if (last.isEmpty() || (now - last.get().tick()) > 20L * 25L) {
                    score -= 10.0;
                }
                if (nearby == 0) score -= 12.0;
            }

            if (knownVig != null && candidate.getUuid().equals(knownVig)) {
                score += 35.0;
            }
            for (UUID mateId : teammates) {
                ServerPlayerEntity mate = world.getServer().getPlayerManager().getPlayer(mateId);
                if (mate != null && mate.isAlive() && !mate.isSpectator()
                        && mate.squaredDistanceTo(candidate) <= 6.5 * 6.5) {
                    score -= 14.0;
                    break;
                }
            }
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
