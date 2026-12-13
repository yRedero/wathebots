package redero.wathebots.role;

import dev.doctor4t.wathe.api.WatheGameModes;
import dev.doctor4t.wathe.cca.GameWorldComponent;
import dev.doctor4t.wathe.index.WatheItems;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotReportBus;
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
        if (game.getGameMode() != WatheGameModes.SECRET_MURDER
                && game.getGameMode() != WatheGameModes.LOOSE_ENDS) {
            teammates.addAll(game.getAllKillerTeamPlayers());
            teammates.remove(ctx.bot.getUuid());
        }
    }

    @Override
    public void tick(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;

        // Ensure we have a knife (buy via PlayerShopComponent if needed)
        if (--rebuyCheckTicks <= 0) {
            rebuyCheckTicks = 40;
            if (!WatheActions.hasItem(bot, s -> s.isOf(WatheItems.KNIFE))) {
                WatheActions.tryBuy(bot, WatheItems.KNIFE);
            }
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

        if (cooldownWalkAwayTicks > 0 || !knifeReady) {
            if (cooldownWalkAwayTicks > 0) cooldownWalkAwayTicks--;
            holsterKnife(bot);
            ctx.tickWander(false);
            return;
        }

        ServerPlayerEntity target = resolveTarget(bot);
        if (target == null) {
            holsterKnife(bot);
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
            } else if (witnesses.size() == 1 && ctx.personality.willingToRiskOneWitness(ctx.random)) {
                canKill = true;
                frameWitness = witnesses.get(0);
            } else {
                canKill = false;
            }

            if (!canKill) {
                // Too many eyes — keep the knife hidden and act natural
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
                reactionTicks = ctx.personality.reactionDelayTicks(ctx.random, 8, 26);
            } else {
                reactionTicks--;
                if (reactionTicks == 0) {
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
                        cooldownWalkAwayTicks = 160 + ctx.random.nextInt(200);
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

    private ServerPlayerEntity resolveTarget(ServerPlayerEntity bot) {
        ServerWorld world = bot.getServerWorld();
        if (targetId != null) {
            ServerPlayerEntity existing = world.getServer().getPlayerManager().getPlayer(targetId);
            if (existing != null && existing.isAlive() && !existing.isSpectator()) {
                return existing;
            }
            targetId = null;
        }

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
            if (score < bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        if (best != null) targetId = best.getUuid();
        return best;
    }
}
