package redero.wathebots.bot;

import dev.doctor4t.wathe.cca.PlayerMoodComponent;
import dev.doctor4t.wathe.entity.PlayerBodyEntity;
import dev.doctor4t.wathe.game.GameConstants;
import dev.doctor4t.wathe.index.WatheItems;
import dev.doctor4t.wathe.index.tag.WatheItemTags;
import net.minecraft.item.ItemStack;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;

import java.util.*;

/**
 * Per-bot perception & short-term memory. Updated periodically via LOS raychecks
 * so bots only react to players, weapons, and bodies they can legitimately see.
 */
public class BotMemory {
    private static final double SIGHT_RANGE = 22.0;
    private static final double BODY_RANGE = 16.0;
    /** Horizontal half-FOV (degrees) — bots only perceive what is actually on their screen. */
    private static final float HALF_FOV_YAW_DEG = 58.0f;
    private static final float HALF_FOV_PITCH_DEG = 48.0f;
    private static final long SUSPECT_TTL_TICKS = 20L * 45L;

    public record Sighting(UUID playerId, String name, Vec3d pos, long tick,
                           boolean holdingKnife, boolean holdingGun) {
        /** Convenience alias for the poison-awareness call sites (P5b4). */
        public UUID uuid() {
            return playerId;
        }
    }

    /** Structured talking point / clue stored for later deduction or SpeechIntent serialization. */
    public record Clue(String type, String subject, String detail, long tick, float confidence) {}

    /** Two players sighted close together (used for paired-disappearance deductions). */
    public record PairObservation(UUID a, UUID b, String nameA, String nameB, long tick) {}

    private record Suspicion(float confidence, String reason, long untilTick) {}

    private final Map<UUID, Sighting> sightings = new HashMap<>();
    private final Map<UUID, Suspicion> seenKillers = new HashMap<>();
    /** Reporter credibility in [0.1, 1.0]: drops if caught lying or holding a knife. */
    private final Map<UUID, Float> credibility = new HashMap<>();
    /** Personal trust in [0.0, 1.0]: governs who a bot is willing to confide reports to. */
    private final Map<UUID, Float> trust = new HashMap<>();
    /** Rate-limit clean sighting accrual (P5B3 F4): max 1 per 15 s, capped at 12. */
    private static final long CLEAN_SIGHTING_INTERVAL_TICKS = 20L * 15L;
    private static final int MAX_CLEAN_SIGHTINGS = 12;

    /** Tracks how many recent clean (no-knife) sightings we have of each player. */
    private final Map<UUID, Integer> cleanSightings = new HashMap<>();
    private final Map<UUID, Long> lastCleanSightingTick = new HashMap<>();
    /** Car X-segment (~24 blocks) -> last tick visited (for process-of-elimination sweeps). */
    private final Map<Integer, Long> visitedSegments = new HashMap<>();
    /** Rolling buffer of structured clues (capped at 12) for future speech/deduction. */
    private final Deque<Clue> clues = new ArrayDeque<>();
    /** Rolling buffer of recent pair sightings (capped at 16). */
    private final Deque<PairObservation> pairs = new ArrayDeque<>();
    private final Set<UUID> investigatedBodies = new HashSet<>();
    private PlayerBodyEntity nearestUnseenBody;
    /** Known vigilante (spotted holding a gun) for role-specific reactions. */
    private UUID knownVigilanteId;
    private String knownVigilanteName;
    private Vec3d knownVigilantePos;
    private long knownVigilanteTick;

    public void reset() {
        sightings.clear();
        seenKillers.clear();
        credibility.clear();
        trust.clear();
        cleanSightings.clear();
        lastCleanSightingTick.clear();
        visitedSegments.clear();
        clues.clear();
        pairs.clear();
        investigatedBodies.clear();
        nearestUnseenBody = null;
        knownVigilanteId = null;
        knownVigilanteName = null;
        knownVigilantePos = null;
        knownVigilanteTick = 0;
    }

    public Optional<UUID> knownVigilanteId() {
        return Optional.ofNullable(knownVigilanteId);
    }

    public Optional<String> knownVigilanteName() {
        return Optional.ofNullable(knownVigilanteName);
    }

    public Optional<Vec3d> knownVigilantePos() {
        return Optional.ofNullable(knownVigilantePos);
    }

    public void recordVouch(UUID playerId) {
        int next = Math.min(MAX_CLEAN_SIGHTINGS, cleanSightings.getOrDefault(playerId, 0) + 2);
        cleanSightings.put(playerId, next);
        adjustTrust(playerId, 0.08f);
    }

    /** Return the most recent player seen alone/close with {@code victimId} within {@code maxAgeTicks}. */
    public Optional<PairObservation> lastSeenWith(UUID victimId, long now, long maxAgeTicks) {
        PairObservation latest = null;
        for (PairObservation p : pairs) {
            if (now - p.tick > maxAgeTicks) continue;
            if (p.a.equals(victimId) || p.b.equals(victimId)) {
                latest = p;
            }
        }
        return Optional.ofNullable(latest);
    }

    public void addClue(String type, String subject, String detail, long tick, float confidence) {
        clues.addLast(new Clue(type, subject, detail, tick, confidence));
        while (clues.size() > 12) clues.removeFirst();
    }

    public List<Clue> recentClues() {
        return List.copyOf(clues);
    }

    /** True once a corpse has decomposed into a skeleton ("I'm late to this kill"). */
    public static boolean isBodySkeleton(PlayerBodyEntity body) {
        return body.age >= GameConstants.TIME_TO_DECOMPOSITION;
    }

    /** Return players sighted near {@code pos} within the last {@code maxAgeTicks} (exit retracing). */
    public List<Sighting> playersRecentlyNear(Vec3d pos, double radius, long now, long maxAgeTicks) {
        double rSq = radius * radius;
        List<Sighting> result = new ArrayList<>();
        for (Sighting s : sightings.values()) {
            if (now - s.tick <= maxAgeTicks && s.pos.squaredDistanceTo(pos) <= rSq) {
                result.add(s);
            }
        }
        return result;
    }

    /** Mark the ~24-block train car segment containing {@code blockX} as recently visited. */
    public void recordVisitedX(int blockX, long now) {
        visitedSegments.put(Math.floorDiv(blockX, 24), now);
    }

    /** Suggest an X coordinate in the least-recently-visited car segment within {@code [minX, maxX]}. */
    public Optional<Integer> leastVisitedCarX(int minX, int maxX, long now) {
        int segMin = Math.floorDiv(minX, 24);
        int segMax = Math.floorDiv(maxX, 24);
        if (segMax <= segMin) return Optional.empty();
        int bestSeg = segMin;
        long oldest = Long.MAX_VALUE;
        for (int seg = segMin; seg <= segMax; seg++) {
            long last = visitedSegments.getOrDefault(seg, -1L);
            if (last < oldest) {
                oldest = last;
                bestSeg = seg;
            }
        }
        // Only redirect if that segment hasn't been visited in at least 20 seconds
        if (oldest != -1L && now - oldest < 20L * 20L) return Optional.empty();
        return Optional.of(bestSeg * 24 + 12);
    }

    public void markBodyInvestigated(UUID bodyId) {
        investigatedBodies.add(bodyId);
        if (nearestUnseenBody != null && nearestUnseenBody.getUuid().equals(bodyId)) {
            nearestUnseenBody = null;
        }
    }

    public PlayerBodyEntity nearestUnseenBody() {
        if (nearestUnseenBody != null && nearestUnseenBody.isRemoved()) {
            nearestUnseenBody = null;
        }
        return nearestUnseenBody;
    }

    public boolean isSuspectedKiller(UUID playerId, long now) {
        Suspicion s = seenKillers.get(playerId);
        return s != null && now <= s.untilTick;
    }

    public float suspicionConfidence(UUID playerId, long now) {
        Suspicion s = seenKillers.get(playerId);
        if (s == null || now > s.untilTick) return 0.0f;
        return s.confidence;
    }

    public void reportSuspicion(UUID playerId, String reason, float confidence, long untilTick) {
        Suspicion existing = seenKillers.get(playerId);
        if (existing == null || confidence > existing.confidence || untilTick > existing.untilTick) {
            seenKillers.put(playerId, new Suspicion(
                    Math.max(confidence, existing == null ? 0.0f : existing.confidence),
                    reason,
                    Math.max(untilTick, existing == null ? 0L : existing.untilTick)));
        }
        adjustTrust(playerId, -0.30f * confidence);
        // P5B3 F4: meaningful suspicion erases or sharply decays stale clean-sighting bias
        if (confidence >= 0.60f) {
            cleanSightings.remove(playerId);
            lastCleanSightingTick.remove(playerId);
        } else if (confidence >= 0.38f) {
            int cur = cleanSightings.getOrDefault(playerId, 0);
            int decayed = Math.max(0, (cur / 2) - 1);
            if (decayed == 0) cleanSightings.remove(playerId);
            else cleanSightings.put(playerId, decayed);
        }
    }

    public float getTrust(UUID playerId) {
        return trust.getOrDefault(playerId, 0.5f);
    }

    public void adjustTrust(UUID playerId, float delta) {
        float next = Math.max(0.0f, Math.min(1.0f, getTrust(playerId) + delta));
        trust.put(playerId, next);
    }

    /** True if the bot is comfortable confiding a witness report to {@code playerId}. */
    public boolean canConfideIn(UUID playerId, long now) {
        return !isSuspectedKiller(playerId, now) && getTrust(playerId) >= 0.38f;
    }

    public Optional<ServerPlayerEntity> nearestPlayerTo(ServerPlayerEntity observer, Vec3d pos, double radius) {
        ServerPlayerEntity best = null;
        double bestDistSq = radius * radius;
        for (ServerPlayerEntity other : observer.getServerWorld().getPlayers()) {
            if (other == observer || !other.isAlive() || other.isSpectator()) continue;
            double dSq = other.squaredDistanceTo(pos);
            if (dSq < bestDistSq) {
                bestDistSq = dSq;
                best = other;
            }
        }
        return Optional.ofNullable(best);
    }

    public float getCredibility(UUID playerId) {
        return credibility.getOrDefault(playerId, 1.0f);
    }

    public void penalizeCredibility(UUID playerId, float amount) {
        float next = Math.max(0.1f, getCredibility(playerId) - amount);
        credibility.put(playerId, next);
    }

    public int getCleanSightings(UUID playerId) {
        return cleanSightings.getOrDefault(playerId, 0);
    }

    public String summary(long now) {
        return String.format(Locale.ROOT, "sightings=%d suspects=%d lowCred=%d clues=%d",
                sightings.size(),
                seenKillers.values().stream().filter(s -> s.untilTick >= now).count(),
                credibility.values().stream().filter(c -> c < 0.8f).count(),
                clues.size());
    }

    public Optional<Sighting> latestSighting(UUID playerId) {
        return Optional.ofNullable(sightings.get(playerId));
    }

    /** P5c: all sightings within {@code maxAgeTicks}, sorted newest first (for MemoryDigest). */
    public List<Sighting> recentSightings(long now, long maxAgeTicks) {
        List<Sighting> out = new ArrayList<>();
        for (Sighting s : sightings.values()) {
            if (now - s.tick() <= maxAgeTicks) out.add(s);
        }
        out.sort(Comparator.comparingLong(Sighting::tick).reversed());
        return out;
    }

    /** P5c: recent paired sightings within {@code maxAgeTicks}, sorted newest first. */
    public List<PairObservation> recentPairs(long now, long maxAgeTicks) {
        List<PairObservation> out = new ArrayList<>();
        for (PairObservation p : pairs) {
            if (now - p.tick() <= maxAgeTicks) out.add(p);
        }
        out.sort(Comparator.comparingLong(PairObservation::tick).reversed());
        return out;
    }

    /** P5c: currently active suspected player UUIDs (ordered by confidence descending). */
    public List<UUID> activeSuspectIds(long now) {
        List<Map.Entry<UUID, Suspicion>> active = new ArrayList<>();
        for (Map.Entry<UUID, Suspicion> e : seenKillers.entrySet()) {
            if (now <= e.getValue().untilTick) active.add(e);
        }
        active.sort((a, b) -> Float.compare(b.getValue().confidence, a.getValue().confidence));
        List<UUID> ids = new ArrayList<>(active.size());
        for (var e : active) ids.add(e.getKey());
        return ids;
    }

    /** P5c: observable reason string for an active suspicion (or empty string). */
    public String suspicionReason(UUID playerId, long now) {
        Suspicion s = seenKillers.get(playerId);
        if (s == null || now > s.untilTick) return "";
        return s.reason == null ? "" : s.reason;
    }

    /** True only if {@code targetPos} lies within the bot's forward on-screen FOV cone. */
    public static boolean isInFieldOfView(ServerPlayerEntity observer, Vec3d targetPos) {
        Vec3d eye = observer.getEyePos();
        double dx = targetPos.x - eye.x;
        double dy = targetPos.y - eye.y;
        double dz = targetPos.z - eye.z;
        double horizSq = dx * dx + dz * dz;
        if (horizSq < 0.25) return true; // point-blank (touching)
        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float dyaw = Math.abs(MathHelper.wrapDegrees(targetYaw - observer.getHeadYaw()));
        if (dyaw > HALF_FOV_YAW_DEG) return false;
        float targetPitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(horizSq)));
        float dpitch = Math.abs(targetPitch - observer.getPitch());
        return dpitch <= HALF_FOV_PITCH_DEG;
    }

    /** True if {@code stack} is a killer-only contraband item. */
    public static boolean isKillerItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return stack.isOf(WatheItems.KNIFE)
                || stack.isOf(WatheItems.BAT)
                || stack.isOf(WatheItems.LOCKPICK)
                || stack.isOf(WatheItems.CROWBAR)
                || stack.isOf(WatheItems.GRENADE)
                || stack.isOf(WatheItems.POISON_VIAL)
                || stack.isOf(WatheItems.SCORPION)
                || stack.isOf(WatheItems.BODY_BAG)
                || stack.isOf(WatheItems.FIRECRACKER);
    }

    /** Return the nearest currently-visible (on-screen + LOS) player holding a knife or rampaging in Psycho Mode. */
    public Optional<ServerPlayerEntity> nearestVisibleKnifeHolder(ServerPlayerEntity observer) {
        ServerPlayerEntity best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (ServerPlayerEntity other : observer.getServerWorld().getPlayers()) {
            if (other == observer || !other.isAlive() || other.isSpectator()) continue;
            boolean armedThreat = other.getMainHandStack().isOf(WatheItems.KNIFE)
                    || other.getMainHandStack().isOf(WatheItems.BAT)
                    || redero.wathebots.game.WatheActions.isPsychoActive(other);
            if (!armedThreat) continue;
            double dSq = other.squaredDistanceTo(observer);
            if (dSq <= SIGHT_RANGE * SIGHT_RANGE && dSq < bestDistSq
                    && isInFieldOfView(observer, other.getEyePos())
                    && BotSight.canSee(observer, other)) {
                bestDistSq = dSq;
                best = other;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Return the nearest currently-visible player holding any killer-only contraband item. */
    public Optional<ServerPlayerEntity> nearestVisibleKillerItemHolder(ServerPlayerEntity observer) {
        ServerPlayerEntity best = null;
        double bestDistSq = Double.MAX_VALUE;
        for (ServerPlayerEntity other : observer.getServerWorld().getPlayers()) {
            if (other == observer || !other.isAlive() || other.isSpectator()) continue;
            if (!isKillerItem(other.getMainHandStack())) continue;
            double dSq = other.squaredDistanceTo(observer);
            if (dSq <= SIGHT_RANGE * SIGHT_RANGE && dSq < bestDistSq
                    && isInFieldOfView(observer, other.getEyePos())
                    && BotSight.canSee(observer, other)) {
                bestDistSq = dSq;
                best = other;
            }
        }
        return Optional.ofNullable(best);
    }

    /** Scan on-screen FOV + line-of-sight for nearby players and bodies. */
    public void scan(ServerPlayerEntity observer, long now) {
        ServerWorld world = observer.getServerWorld();
        boolean lowMoodPsychosis = false;
        try {
            lowMoodPsychosis = PlayerMoodComponent.KEY.get(observer).isLowerThanMid();
        } catch (Exception ignored) {}

        // Players (strictly on-screen FOV + unobstructed LOS)
        double sightSq = SIGHT_RANGE * SIGHT_RANGE;
        List<ServerPlayerEntity> visibleNow = new ArrayList<>();
        for (ServerPlayerEntity other : world.getPlayers()) {
            if (other == observer || !other.isAlive() || other.isSpectator()) continue;
            if (other.squaredDistanceTo(observer) > sightSq) continue;
            if (!isInFieldOfView(observer, other.getEyePos())) continue;
            if (!BotSight.canSee(observer, other)) continue;
            visibleNow.add(other);

            ItemStack main = other.getMainHandStack();
            boolean psycho = main.isOf(WatheItems.BAT)
                    || redero.wathebots.game.WatheActions.isPsychoActive(other);
            boolean knife = main.isOf(WatheItems.KNIFE);
            boolean otherKillerItem = !knife && !psycho && isKillerItem(main);
            boolean gun = main.isIn(WatheItemTags.GUNS);

            // Item psychosis at low mood: brief false knife glimpse (~1.5% per scan)
            if (!knife && !otherKillerItem && lowMoodPsychosis && observer.getRandom().nextFloat() < 0.015f) {
                reportSuspicion(other.getUuid(), "hallucination", 0.45f, now + 20L * 10L);
            }

            sightings.put(other.getUuid(), new Sighting(
                    other.getUuid(), other.getName().getString(), other.getPos(), now, knife, gun));
            if (gun && !knife) {
                if (!other.getUuid().equals(knownVigilanteId)) {
                    addClue("SAW_VIGILANTE", other.getName().getString(),
                            "in " + describeAreaFor(other.getBlockPos()), now, 0.90f);
                }
                knownVigilanteId = other.getUuid();
                knownVigilanteName = other.getName().getString();
                knownVigilantePos = other.getPos();
                knownVigilanteTick = now;
                adjustTrust(other.getUuid(), 0.20f);
            }
            if (psycho) {
                reportSuspicion(other.getUuid(), "saw_psycho", 1.0f, now + SUSPECT_TTL_TICKS);
                addClue("SAW_PSYCHO", other.getName().getString(),
                        "psycho rampage in " + describeAreaFor(other.getBlockPos()), now, 1.0f);
                penalizeCredibility(other.getUuid(), 0.85f);
                adjustTrust(other.getUuid(), -0.80f);
                cleanSightings.remove(other.getUuid());
            } else if (knife) {
                reportSuspicion(other.getUuid(), "saw_knife", 1.0f, now + SUSPECT_TTL_TICKS);
                addClue("SAW_KNIFE", other.getName().getString(),
                        "in " + describeAreaFor(other.getBlockPos()), now, 1.0f);
                penalizeCredibility(other.getUuid(), 0.7f);
                adjustTrust(other.getUuid(), -0.65f);
                cleanSightings.remove(other.getUuid());
            } else if (otherKillerItem) {
                String itemName = main.getItem().getName().getString();
                reportSuspicion(other.getUuid(), "saw_killer_item", 0.85f, now + SUSPECT_TTL_TICKS);
                addClue("SAW_KILLER_ITEM", other.getName().getString(), itemName, now, 0.85f);
                penalizeCredibility(other.getUuid(), 0.55f);
                adjustTrust(other.getUuid(), -0.50f);
                cleanSightings.remove(other.getUuid());
            } else if (!isSuspectedKiller(other.getUuid(), now)) {
                long lastClean = lastCleanSightingTick.getOrDefault(other.getUuid(), Long.MIN_VALUE / 4);
                if (now - lastClean >= CLEAN_SIGHTING_INTERVAL_TICKS) {
                    lastCleanSightingTick.put(other.getUuid(), now);
                    int cur = cleanSightings.getOrDefault(other.getUuid(), 0);
                    if (cur < MAX_CLEAN_SIGHTINGS) {
                        cleanSightings.put(other.getUuid(), cur + 1);
                    }
                    if (getTrust(other.getUuid()) < 0.80f) adjustTrust(other.getUuid(), 0.02f);
                }
            }
        }

        // Record paired-disappearance observations when 2 players are seen close together
        if (visibleNow.size() == 2) {
            ServerPlayerEntity p1 = visibleNow.get(0);
            ServerPlayerEntity p2 = visibleNow.get(1);
            if (p1.squaredDistanceTo(p2) <= 5.5 * 5.5) {
                pairs.addLast(new PairObservation(p1.getUuid(), p2.getUuid(),
                        p1.getName().getString(), p2.getName().getString(), now));
                while (pairs.size() > 16) pairs.removeFirst();
            }
        }

        // Expire old suspicions
        seenKillers.entrySet().removeIf(e -> e.getValue().untilTick < now);

        // Bodies (strictly on-screen FOV + LOS)
        Box box = observer.getBoundingBox().expand(BODY_RANGE);
        List<PlayerBodyEntity> bodies = world.getEntitiesByClass(
                PlayerBodyEntity.class, box,
                b -> !b.isRemoved() && !investigatedBodies.contains(b.getUuid()));
        PlayerBodyEntity closest = null;
        double bestDistSq = Double.MAX_VALUE;
        for (PlayerBodyEntity body : bodies) {
            double dSq = body.squaredDistanceTo(observer);
            if (dSq < bestDistSq
                    && isInFieldOfView(observer, body.getPos().add(0, 0.4, 0))
                    && BotSight.canSee(observer, body)) {
                bestDistSq = dSq;
                closest = body;
            }
        }
        nearestUnseenBody = closest;
    }

    /** Players this bot recently saw near {@code center} (fair observation-only lookup). */
    public List<Sighting> recentSightingsNear(Vec3d center, double radius, long now, long maxAgeTicks) {
        if (center == null) return List.of();
        double rSq = radius * radius;
        List<Sighting> matches = new ArrayList<>();
        for (Sighting s : sightings.values()) {
            if (now - s.tick() > maxAgeTicks) continue;
            if (s.pos().squaredDistanceTo(center) <= rSq) {
                matches.add(s);
            }
        }
        return matches;
    }

    private static String describeAreaFor(net.minecraft.util.math.BlockPos pos) {
        var grid = redero.wathebots.nav.NavGridManager.get();
        return grid != null && grid.isComplete() ? grid.describeArea(pos) : "the train";
    }
}
