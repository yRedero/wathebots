package redero.wathebots.role;

import dev.doctor4t.wathe.index.tag.WatheItemTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.game.WatheActions;

/**
 * Fallible vigilante behavior:
 * <ul>
 *   <li>Fires at firsthand knife suspects OR sufficiently confident rumors/body-proximity
 *       suspicions in {@link redero.wathebots.bot.BotMemory} (can be swayed by framing killers!).</li>
 *   <li>Accuracy roll driven by {@link BotPersonality#hitChance()} — misses still play sound,
 *       muzzle flash, and cooldown via {@link WatheActions#tryShootMiss}.</li>
 *   <li>Otherwise behaves like an alert passenger.</li>
 * </ul>
 */
public class VigilanteBehavior implements RoleBehavior {
    private static final double SHOOT_RANGE = 22.0;

    private final InnocentBehavior fallback = new InnocentBehavior();
    private int aimTicks;
    private int shotCooldownTicks;

    @Override
    public void onStart(BotController ctx) {
        fallback.onStart(ctx);
        aimTicks = 0;
        shotCooldownTicks = 0;
    }

    @Override
    public void tick(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        if (shotCooldownTicks > 0) shotCooldownTicks--;

        // Keep the revolver visibly in hand during WATHE's 4-tick non-killer drop delay
        if (ctx.isRevolverDropPending()) {
            aimTicks = 0;
            fallback.tick(ctx);
            return;
        }

        boolean hasGun = WatheActions.hasItem(bot, s -> s.isIn(WatheItemTags.GUNS));
        if (hasGun && shotCooldownTicks == 0) {
            ServerPlayerEntity suspect = findVisibleSuspect(ctx);
            if (suspect != null) {
                // Item 5.2: explicit 10t hold window while aiming/firing the revolver
                ctx.requestHoldItem(10);
                WatheActions.equipFromInventory(bot, s -> s.isIn(WatheItemTags.GUNS));
                ctx.steering.stop();
                ctx.steering.face(suspect.getEyePos());
                if (aimTicks <= 0) {
                    int base = ctx.personality.reactionDelayTicks(ctx.random, 14, 34);
                    // Faster reflex showdown when already tense in a 1-on-1 isolation stand-off
                    if (suspect.getUuid().equals(ctx.tenseWithUuid)) {
                        base = Math.max(6, Math.round(base * 0.65f));
                    }
                    aimTicks = base;
                } else {
                    aimTicks--;
                    if (aimTicks == 0) {
                        boolean hit = ctx.random.nextFloat() < ctx.personality.hitChance();
                        boolean fired = hit
                                ? WatheActions.tryShoot(bot, suspect)
                                : WatheActions.tryShootMiss(bot, suspect.getName().getString());
                        if (fired) {
                            shotCooldownTicks = 60;
                            ctx.requestHoldItem(8);
                        }
                        return;
                    }
                }
                return;
            }
        }

        aimTicks = 0;
        // Keep revolver holstered when not actively aiming at a suspect (Item 5)
        if (!ctx.isRevolverDropPending() && bot.getMainHandStack().isIn(WatheItemTags.GUNS)) {
            WatheActions.enforceEmptyHand(bot, false);
        }
        fallback.tick(ctx);
    }

    private ServerPlayerEntity findVisibleSuspect(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        ServerWorld world = bot.getServerWorld();
        long now = world.getTime();
        float minConfidence = 0.50f + ctx.personality.caution * 0.25f;
        if (ctx.personality.quirk == BotPersonality.Quirk.PARANOID) {
            minConfidence -= 0.15f;
        }

        ServerPlayerEntity best = null;
        double bestDistSq = SHOOT_RANGE * SHOOT_RANGE;

        var grid = redero.wathebots.nav.NavGridManager.get();
        for (ServerPlayerEntity other : world.getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            float conf = ctx.memory.suspicionConfidence(other.getUuid(), now);
            boolean psycho = WatheActions.isPsychoActive(other)
                    || other.getMainHandStack().isOf(dev.doctor4t.wathe.index.WatheItems.BAT);
            boolean suspiciousRoof = grid != null && grid.isSuspiciousExterior(other.getBlockPos())
                    && (ctx.personality.aggression >= 0.50f || conf >= 0.90f);
            if (!psycho && conf < minConfidence && !suspiciousRoof) continue;
            double dSq = other.squaredDistanceTo(bot);
            if (dSq < bestDistSq && redero.wathebots.bot.BotSight.canSee(bot, other)) {
                bestDistSq = dSq;
                best = other;
            }
        }
        if (best != null) return best;
        // Also draw/target anyone openly holding a killer-only contraband item in FOV
        return ctx.memory.nearestVisibleKillerItemHolder(bot).orElse(null);
    }
}
