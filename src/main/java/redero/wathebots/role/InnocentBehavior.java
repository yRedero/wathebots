package redero.wathebots.role;

import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import dev.doctor4t.wathe.cca.WorldBlackoutComponent;
import dev.doctor4t.wathe.entity.PlayerBodyEntity;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.bot.BotReportBus;
import redero.wathebots.bot.movement.NavTargets;

import java.util.Optional;

/**
 * Innocent passenger behavior driven by {@link BotPersonality}:
 * <ul>
 *   <li>Reports visible knife holders via {@link BotReportBus} and flees (scaled by {@code caution}/quirk).</li>
 *   <li>Investigates unseen {@link PlayerBodyEntity} corpses and may suspect/report a player lingering nearby.</li>
 *   <li>Occasionally huddles near another passenger or pauses calmly instead of constantly pacing.</li>
 * </ul>
 */
public class InnocentBehavior implements RoleBehavior {
    private static final double BODY_APPROACH_SQ = 2.6 * 2.6;

    private int bodyLookTicks;
    private PlayerBodyEntity inspectingBody;
    private int socialPauseTicks;

    @Override
    public void onStart(BotController ctx) {
        bodyLookTicks = 0;
        inspectingBody = null;
        socialPauseTicks = 0;
    }

    @Override
    public void tick(BotController ctx) {
        ServerPlayerEntity bot = ctx.bot;
        BotPersonality p = ctx.personality;

        double fleeDist = 10.0 + p.caution * 7.0;
        if (p.quirk == BotPersonality.Quirk.RUNNER) fleeDist += 6.0;
        if (p.quirk == BotPersonality.Quirk.CALM) fleeDist -= 4.0;

        // 1. Flee from a visible knife holder & shout a witness report
        Optional<ServerPlayerEntity> threat = ctx.memory.nearestVisibleKnifeHolder(bot);
        if (threat.isPresent() && threat.get().distanceTo(bot) < fleeDist) {
            if (bot.isSleeping()) bot.wakeUp();
            if (bot.hasVehicle()) bot.stopRiding();
            ServerPlayerEntity killer = threat.get();
            inspectingBody = null;
            bodyLookTicks = 0;
            socialPauseTicks = 0;

            boolean psycho = redero.wathebots.game.WatheActions.isPsychoActive(killer)
                    || killer.getMainHandStack().isOf(dev.doctor4t.wathe.index.WatheItems.BAT);
            // Panic scream when fleeing from a knife/psycho killer (no quiet confiding to the killer!)
            BotReportBus.emitScream(
                    ctx,
                    killer.getUuid(),
                    killer.getName().getString(),
                    psycho
                            ? "HELP! " + killer.getName().getString() + " went psycho with a bat!"
                            : "HELP! " + killer.getName().getString() + " has a knife!");
            BotReportBus.reportSighting(
                    ctx,
                    killer.getUuid(),
                    killer.getName().getString(),
                    psycho
                            ? killer.getName().getString() + " is in psycho mode!"
                            : "I saw " + killer.getName().getString() + " with a knife!",
                    psycho ? 1.0f : 0.85f,
                    false);

            Vec3d away = fleeTarget(bot.getServerWorld(), bot, killer.getPos());
            ctx.steering.setTarget(away, true);
            ctx.steering.tick();
            return;
        }

        // 1a-ext (Item 6.3): back away from and report anyone suspected of climbing on the roof/exterior ledge
        long nowTick = bot.getServerWorld().getTime();
        for (ServerPlayerEntity other : bot.getServerWorld().getPlayers()) {
            if (other == bot || !other.isAlive() || other.isSpectator()) continue;
            if (other.squaredDistanceTo(bot) > 10.0 * 10.0) continue;
            if (ctx.memory.suspicionConfidence(other.getUuid(), nowTick) >= 0.75f
                    && redero.wathebots.bot.BotMemory.isInFieldOfView(bot, other.getEyePos())
                    && redero.wathebots.bot.BotSight.canSee(bot, other)) {
                var grid = redero.wathebots.nav.NavGridManager.get();
                if (grid != null && grid.isSuspiciousExterior(other.getBlockPos())) {
                    BotReportBus.reportSighting(
                            ctx, other.getUuid(), other.getName().getString(),
                            other.getName().getString() + " is up on the roof!",
                            0.90f, false);
                    Vec3d away = fleeTarget(bot.getServerWorld(), bot, other.getPos());
                    ctx.steering.setTarget(away, false);
                    ctx.steering.tick();
                    return;
                }
            }
        }

        // 1b. Notice and quietly report someone holding a killer-only contraband item (crowbar, lockpick, etc.)
        Optional<ServerPlayerEntity> contrabandHolder = ctx.memory.nearestVisibleKillerItemHolder(bot);
        if (contrabandHolder.isPresent() && contrabandHolder.get().distanceTo(bot) < fleeDist + 2.0) {
            ServerPlayerEntity suspect = contrabandHolder.get();
            String itemName = suspect.getMainHandStack().getItem().getName().getString();
            BotReportBus.reportSighting(
                    ctx,
                    suspect.getUuid(),
                    suspect.getName().getString(),
                    "Hey, why does " + suspect.getName().getString() + " have a " + itemName + "?",
                    0.78f,
                    false);
        }

        // 2. React to an unseen body (first check for a dropped revolver nearby to pick up!)
        var droppedGuns = bot.getServerWorld().getEntitiesByClass(
                net.minecraft.entity.ItemEntity.class,
                bot.getBoundingBox().expand(10.0),
                item -> !item.isRemoved()
                        && item.getStack().isIn(dev.doctor4t.wathe.index.tag.WatheItemTags.GUNS)
                        && !bot.equals(item.getOwner()));
        if (!droppedGuns.isEmpty() && !redero.wathebots.game.WatheActions.hasItem(
                bot, s -> s.isIn(dev.doctor4t.wathe.index.tag.WatheItemTags.GUNS))) {
            var gunItem = droppedGuns.get(0);
            if (redero.wathebots.bot.BotMemory.isInFieldOfView(bot, gunItem.getPos()) && redero.wathebots.bot.BotSight.canSee(bot, gunItem)) {
                ctx.moveTo(gunItem.getPos(), true);
                ctx.steering.tick();
                return;
            }
        }

        if (inspectingBody != null) {
            if (inspectingBody.isRemoved()) {
                inspectingBody = null;
                bodyLookTicks = 0;
            } else if (bodyLookTicks > 0) {
                ctx.steering.stop();
                ctx.steering.lookAtIdle(bot.getYaw(), 35.0f);
                bodyLookTicks--;
                if (bodyLookTicks == 0) {
                    boolean skeleton = redero.wathebots.bot.BotMemory.isBodySkeleton(inspectingBody);
                    long now = bot.getServerWorld().getTime();
                    BotReportBus.announceBodyFound(ctx, inspectingBody.getPos(), skeleton);
                    // Notice anyone lingering near the body (potential false accusation!)
                    Optional<ServerPlayerEntity> nearby = ctx.memory.nearestPlayerTo(
                            bot, inspectingBody.getPos(), skeleton ? 4.5 : 7.5);
                    if (nearby.isPresent()) {
                        ServerPlayerEntity suspect = nearby.get();
                        float conf = p.quirk == BotPersonality.Quirk.PARANOID ? 0.78f : 0.62f;
                        if (skeleton) conf *= 0.55f; // late discovery → less sure the person there did it
                        long ttl = skeleton ? 20L * 45L : 20L * 120L;
                        ctx.memory.reportSuspicion(
                                suspect.getUuid(), skeleton ? "near_old_body" : "near_body", conf,
                                now + ttl);
                        if (!skeleton) {
                            ctx.memory.penalizeCredibility(suspect.getUuid(), 0.35f);
                        }
                        if (!skeleton && ctx.random.nextFloat() < 0.7f) {
                            BotReportBus.reportSighting(
                                    ctx,
                                    suspect.getUuid(),
                                    suspect.getName().getString(),
                                    "Found a body and " + suspect.getName().getString() + " was right there!",
                                    conf,
                                    false);
                        }
                    }
                    // Fresh unreported body: retrace who was recently seen leaving this area!
                    if (!skeleton) {
                        for (var s : ctx.memory.playersRecentlyNear(inspectingBody.getPos(), 13.0, now, 20L * 14L)) {
                            if (nearby.isPresent() && nearby.get().getUuid().equals(s.playerId())) continue;
                            float retraceConf = (p.quirk == BotPersonality.Quirk.PARANOID ? 0.62f : 0.48f)
                                    * (0.7f + p.curiosity * 0.3f);
                            ctx.memory.reportSuspicion(
                                    s.playerId(), "left_crime_scene", retraceConf, now + 20L * 90L);
                        }
                        // Paired-disappearance clue: if we know the victim's owner, check who they were last seen alone with
                        java.util.UUID victimId = inspectingBody.getPlayerUuid();
                        if (victimId != null) {
                            ctx.memory.lastSeenWith(victimId, now, 20L * 45L).ifPresent(pair -> {
                                java.util.UUID partnerId = pair.a().equals(victimId) ? pair.b() : pair.a();
                                String partnerName = pair.a().equals(victimId) ? pair.nameB() : pair.nameA();
                                ctx.memory.reportSuspicion(partnerId, "paired_last_seen", 0.65f, now + 20L * 120L);
                                ctx.memory.addClue("PAIRED_LAST_SEEN", partnerName, "victim=" + victimId, now, 0.65f);
                                ctx.steering.triggerHeadShake();
                            });
                        }
                    }
                    ctx.memory.markBodyInvestigated(inspectingBody.getUuid());
                    inspectingBody = null;
                    // After finding a fresh body, try to find the known vigilante to warn them!
                    if (!skeleton) {
                        ctx.memory.knownVigilanteId().ifPresent(vigId -> {
                            ServerPlayerEntity vig = bot.getServerWorld().getServer().getPlayerManager().getPlayer(vigId);
                            if (vig != null && vig.isAlive() && !vig.isSpectator()) {
                                ctx.moveTo(vig.getPos(), true);
                            } else {
                                ctx.memory.knownVigilantePos().ifPresent(pos -> ctx.moveTo(pos, true));
                            }
                        });
                    }
                }
                return;
            } else if (bot.squaredDistanceTo(inspectingBody) <= BODY_APPROACH_SQ) {
                bodyLookTicks = 25 + ctx.random.nextInt(35);
                ctx.steering.stop();
                return;
            } else {
                ctx.steering.setTarget(inspectingBody.getPos(), p.quirk == BotPersonality.Quirk.NOSY);
                ctx.steering.tick();
                return;
            }
        }

        float inspectChance = 0.4f + p.curiosity * 0.5f + (p.quirk == BotPersonality.Quirk.NOSY ? 0.25f : 0.0f);
        PlayerBodyEntity unseen = ctx.memory.nearestUnseenBody();
        if (unseen != null && ctx.random.nextFloat() < inspectChance) {
            inspectingBody = unseen;
            ctx.steering.setTarget(unseen.getPos(), false);
            ctx.steering.tick();
            return;
        }

        // 3. During a blackout, cautious/paranoid innocents stick close to another player
        boolean blackout = false;
        try {
            blackout = WorldBlackoutComponent.KEY.get(bot.getWorld()).isBlackoutActive();
        } catch (Exception ignored) {}
        if (blackout && (p.caution > 0.45f || p.quirk == BotPersonality.Quirk.PARANOID)) {
            Optional<ServerPlayerEntity> buddy = ctx.memory.nearestPlayerTo(bot, bot.getPos(), 14.0);
            if (buddy.isPresent() && buddy.get().distanceTo(bot) > 3.2) {
                ctx.moveTo(buddy.get().getPos(), true);
                ctx.steering.tick();
                return;
            }
            ctx.steering.stop();
            ctx.steering.tickIdleLook();
            return;
        }

        // 4. Occasional human pause / huddle near another passenger (+ friendly sneak-tap peace sign!)
        if (socialPauseTicks > 0) {
            socialPauseTicks--;
            ctx.steering.stop();
            ctx.steering.tickIdleLook();
            return;
        }
        if (!ctx.steering.hasTarget() && ctx.random.nextFloat() < (0.015f + p.socialness * 0.02f)) {
            Optional<ServerPlayerEntity> buddy = ctx.memory.nearestPlayerTo(bot, bot.getPos(), 10.0);
            if (buddy.isPresent()) {
                if (buddy.get().distanceTo(bot) <= 3.5) {
                    socialPauseTicks = 40 + ctx.random.nextInt(60);
                    ctx.steering.face(buddy.get().getEyePos());
                    if (buddy.get().isSneaking() || ctx.random.nextFloat() < (0.25f + p.socialness * 0.4f)) {
                        ctx.steering.triggerPeaceSign();
                    }
                    // When attending a social gathering, prefer sitting down with the group!
                    if (ctx.random.nextFloat() < 0.65f) {
                        ctx.requestSitGoal();
                    }
                    return;
                } else {
                    ctx.moveTo(buddy.get().getPos(), false);
                    ctx.steering.tick();
                    return;
                }
            }
        }

        // 4. Default: wander the train
        ctx.tickWander(ctx.random.nextFloat() < (0.15f + p.aggression * 0.15f));
    }

    static Vec3d fleeTarget(ServerWorld world, ServerPlayerEntity bot, Vec3d threatPos) {
        Vec3d dir = bot.getPos().subtract(threatPos);
        if (dir.lengthSquared() < 0.01) {
            dir = new Vec3d(1, 0, 0);
        }
        dir = dir.normalize();
        Vec3d raw = bot.getPos().add(dir.multiply(12.0));
        try {
            Box play = MapVariablesWorldComponent.KEY.get(world).getPlayArea();
            if (play != null) {
                double cx = MathHelper.clamp(raw.x, play.minX + 1.5, play.maxX - 1.5);
                double cz = MathHelper.clamp(raw.z, play.minZ + 1.5, play.maxZ - 1.5);
                Optional<Vec3d> floor = NavTargets.snapToFloor(world, cx, (int) Math.floor(bot.getY()), cz);
                if (floor.isPresent()) return floor.get();
                return new Vec3d(cx, bot.getY(), cz);
            }
        } catch (Exception ignored) {}
        return raw;
    }
}
