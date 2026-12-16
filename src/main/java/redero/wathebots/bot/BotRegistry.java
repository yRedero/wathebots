package redero.wathebots.bot;

import carpet.patches.EntityPlayerMPFake;
import dev.doctor4t.wathe.cca.MapVariablesWorldComponent;
import net.minecraft.entity.Entity;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.GameMode;
import net.minecraft.world.World;
import redero.wathebots.nav.AsyncPathfinder;
import redero.wathebots.nav.NavGridManager;

import java.util.*;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * Owns all bots on a server: spawning (Carpet fake players), resolution of the
 * async spawn, removal, and the per-tick brain dispatch.
 */
public class BotRegistry {
    private static final int SPAWN_TIMEOUT_TICKS = 600;
    /** how long a spawn request waits for its target chunk before spawning as-is */
    private static final int CHUNK_WAIT_TICKS = 100;

    private static BotRegistry instance;

    private final MinecraftServer server;
    private final Map<String, BotController> bots = new LinkedHashMap<>();
    private final Map<UUID, BotController> byUuid = new HashMap<>();
    /** lowercased name -> pending spawn: waiting for chunks, then created, then online */
    private final Map<String, SpawnRequest> pendingSpawns = new LinkedHashMap<>();
    /** scatter/jitter randomness (Yarn's world Random does not extend java.util.Random) */
    private final Random random = new Random();
    /** Rotate through name pools so consecutive fills don't keep spawning the same people */
    private final Set<String> recentlyUsedNames = new HashSet<>();
    /** Throttle createFake calls (prevents Mojang profile-fetch bursts kicking players at 30+ bots) */
    private int nextCreateTick;

    public BotRegistry(MinecraftServer server) {
        this.server = server;
    }

    public static BotRegistry get() {
        return instance;
    }

    public static void init(MinecraftServer server) {
        instance = new BotRegistry(server);
        LOGGER.info("[wathebots] registry ready");
    }

    public static void stop() {
        instance = null;
    }

    public static boolean isBot(Entity entity) {
        BotRegistry reg = instance;
        return reg != null && entity != null && reg.byUuid.containsKey(entity.getUuid());
    }

    /** Notify nearby bots of an audible world event (gunshot, crowbar jamming a door, etc.). */
    public static void broadcastNoise(ServerWorld world, Vec3d pos, double radius,
                                      UUID sourceId, String reason, float loudness) {
        BotRegistry reg = instance;
        if (reg == null) return;
        double rSq = radius * radius;
        for (BotController controller : reg.bots.values()) {
            if (controller.bot.getWorld() != world) continue;
            if (sourceId != null && controller.bot.getUuid().equals(sourceId)) continue;
            if (controller.bot.squaredDistanceTo(pos) <= rSq) {
                controller.hearNoise(pos, reason, loudness);
            }
        }
    }

    public Collection<BotController> all() {
        return Collections.unmodifiableCollection(bots.values());
    }

    public BotController byName(String name) {
        return bots.get(name.toLowerCase(Locale.ROOT));
    }

    public BotController byUuid(UUID id) {
        return byUuid.get(id);
    }

    /** Item 6.1 / 4.1: count living bots currently executing or holding a roof/ledge ambush. */
    public int countActiveRoofAmbushers() {
        int count = 0;
        for (BotController c : bots.values()) {
            if (c.isAlive() && (c.isAmbushingLedge() || c.isRoofAmbushActive())) {
                count++;
            }
        }
        return count;
    }

    // ---------------------------------------------------------------- spawning

    /** where to put a newly spawned bot */
    public record SpawnPoint(Vec3d position, float yaw) {}

    /** mutable state of one pending spawn: requested position, display name, lifecycle flags */
    private static final class SpawnRequest {
        final String displayName;
        final SpawnPoint point;
        int requestedAt;
        boolean created;

        SpawnRequest(String displayName, SpawnPoint point, int requestedAt) {
            this.displayName = displayName;
            this.point = point;
            this.requestedAt = requestedAt;
        }
    }

    /**
     * Request one bot. The actual createFake happens from {@link #tick()} once the
     * target chunk is really loaded: carpet places the player asynchronously (profile
     * fetch callback), and on a cold server the train interior is not loaded yet —
     * a bot placed into phantom air falls through the floor and suffocates once the
     * chunks appear underneath it. Returns false if the name is taken (bot, pending
     * or a real player).
     */
    public boolean spawn(String name, SpawnPoint point) {
        String key = name.toLowerCase(Locale.ROOT);
        if (bots.containsKey(key) || pendingSpawns.containsKey(key)) {
            LOGGER.warn("[wathebots] name '{}' already used", name);
            return false;
        }
        if (findOnline(key) != null) {
            LOGGER.warn("[wathebots] '{}' is already a player on this server", name);
            return false;
        }
        pendingSpawns.put(key, new SpawnRequest(name, point, (int) server.getOverworld().getTime()));
        LOGGER.info("[wathebots] spawn requested for '{}' at {}", name, point.position());
        return true;
    }

    /**
     * Fill the lobby with n randomly named bots scattered around WATHE's lobby spawn point.
     */
    public int fill(int count) {
        return fillFromPool(redero.wathebots.config.BotConfig.get().botNames, count);
    }

    /**
     * Fill the lobby with n bots using real Mojang-verified Minecraft account names
     * (Carpet automatically resolves their real skins).
     */
    public int fillReal(int count) {
        return fillFromPool(redero.wathebots.config.BotConfig.get().realAccountNames, count);
    }

    private int fillFromPool(List<String> sourcePool, int count) {
        List<String> fresh = new ArrayList<>();
        for (String n : sourcePool) {
            if (!recentlyUsedNames.contains(n.toLowerCase(Locale.ROOT))) {
                fresh.add(n);
            }
        }
        if (fresh.size() < count) {
            // Pool exhausted — reset rotation and draw from the full pool
            recentlyUsedNames.clear();
            fresh = new ArrayList<>(sourcePool);
        }
        Collections.shuffle(fresh, random);
        int spawned = 0;
        for (String name : fresh) {
            if (spawned >= count) break;
            if (spawn(name, randomSpawnPoint())) {
                recentlyUsedNames.add(name.toLowerCase(Locale.ROOT));
                spawned++;
            }
        }
        return spawned;
    }

    /**
     * Spawn point for bots: inside WATHE's {@code readyArea} (so {@code /wathe:start}
     * and autostart count them immediately), scattered around the center along X/Z.
     * Fallbacks: WATHE's lobby {@code spawnPos}, then the online players' centroid.
     */
    public SpawnPoint randomSpawnPoint() {
        ServerWorld overworld = server.getOverworld();
        double scatter = redero.wathebots.config.BotConfig.get().spawnScatter;
        try {
            MapVariablesWorldComponent areas = MapVariablesWorldComponent.KEY.get(overworld);
            Box readyArea = areas.getReadyArea();
            if (readyArea != null && (readyArea.maxX - readyArea.minX) > 2 && (readyArea.maxZ - readyArea.minZ) > 2) {
                Vec3d center = readyArea.getBottomCenter();
                double halfX = Math.min(scatter, (readyArea.maxX - readyArea.minX) * 0.5 - 1.0);
                double halfZ = Math.min(scatter, (readyArea.maxZ - readyArea.minZ) * 0.5 - 1.0);
                double x = center.x + (random.nextDouble() - 0.5) * 2 * Math.max(0.0, halfX);
                double z = center.z + (random.nextDouble() - 0.5) * 2 * Math.max(0.0, halfZ);
                return new SpawnPoint(new Vec3d(x, readyArea.minY + 1.0, z), random.nextFloat() * 360.0f);
            }
            MapVariablesWorldComponent.PosWithOrientation spawnPos = areas.getSpawnPos();
            if (spawnPos != null && spawnPos.pos != null) {
                Vec3d base = spawnPos.pos;
                double x = base.x + (random.nextDouble() - 0.5) * 2 * scatter;
                double z = base.z + (random.nextDouble() - 0.5) * 2 * scatter;
                float yaw = (float) (spawnPos.yaw + (random.nextDouble() - 0.5) * 90.0);
                return new SpawnPoint(new Vec3d(x, base.y, z), yaw);
            }
        } catch (Exception e) {
            LOGGER.debug("[wathebots] spawn point lookup failed, falling back to player centroid", e);
        }
        // fallback: centroid of online players
        List<ServerPlayerEntity> players = server.getPlayerManager().getPlayerList();
        if (players.isEmpty()) return new SpawnPoint(new Vec3d(0, 100, 0), 0);
        double cx = players.stream().mapToDouble(Entity::getX).average().orElse(0);
        double cz = players.stream().mapToDouble(Entity::getZ).average().orElse(0);
        double cy = players.stream().mapToDouble(Entity::getY).average().orElse(100);
        return new SpawnPoint(
                new Vec3d(cx + (random.nextDouble() - 0.5) * 2 * scatter, cy,
                        cz + (random.nextDouble() - 0.5) * 2 * scatter),
                random.nextFloat() * 360.0f);
    }

    /**
     * Find a valid standing spot near a requested position: feet and head clear of
     * collision, solid collision ground below. WATHE's lobby spawn points sit in
     * furniture-dense train interiors, so the raw point (and any scatter around it)
     * can be inside ledges, doors or couches. Prefers floor level (y == baseY, then
     * baseY-1, baseY+1, etc.) across column rings of radius 0..2 before climbing up
     * onto the car roof. Returns block centres. Empty means nothing fits — which also
     * happens while chunks are still loading (phantom air), so callers retry later.
     */
    private Optional<Vec3d> findStandingSpot(Vec3d requested) {
        ServerWorld world = server.getOverworld();
        int baseX = (int) Math.floor(requested.x);
        int baseZ = (int) Math.floor(requested.z);
        int baseY = (int) Math.floor(requested.y);
        int[] yOffsets = {0, -1, 1, 2, -2, 3, 4, 5, 6, 7};
        for (int dy : yOffsets) {
            int y = baseY + dy;
            for (int ring = 0; ring <= 2; ring++) {
                for (int dx = -ring; dx <= ring; dx++) {
                    for (int dz = -ring; dz <= ring; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) continue; // ring outline only
                        BlockPos feet = new BlockPos(baseX + dx, y, baseZ + dz);
                        if (world.getBlockState(feet).getCollisionShape(world, feet).isEmpty()
                                && world.getBlockState(feet.up()).getCollisionShape(world, feet.up()).isEmpty()
                                && !world.getBlockState(feet.down()).getCollisionShape(world, feet.down()).isEmpty()) {
                            return Optional.of(new Vec3d(feet.getX() + 0.5, y, feet.getZ() + 0.5));
                        }
                    }
                }
            }
        }
        return Optional.empty();
    }

    /** case-insensitive online player lookup (Yarn PlayerManager#getPlayer is exact-match) */
    private ServerPlayerEntity findOnline(String lowercasedName) {
        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            if (player.getName().getString().toLowerCase(Locale.ROOT).equals(lowercasedName)) {
                return player;
            }
        }
        return null;
    }

    // ---------------------------------------------------------------- removal

    public boolean remove(String name) {
        String key = name.toLowerCase(Locale.ROOT);
        BotController controller = bots.remove(key);
        if (controller == null) {
            pendingSpawns.remove(key);
            return false;
        }
        byUuid.remove(controller.bot.getUuid());
        despawn(controller);
        return true;
    }

    public int pendingSpawnCount() {
        return pendingSpawns.size();
    }

    public int removeAll() {
        int n = bots.size();
        for (BotController controller : new ArrayList<>(bots.values())) {
            byUuid.remove(controller.bot.getUuid());
            despawn(controller);
        }
        bots.clear();
        pendingSpawns.clear();
        return n;
    }

    /**
     * Clean despawn through the vanilla disconnect path (unplaces the player,
     * broadcasts the tab-list removal). Carpet's /player kill would only kill the
     * entity and leave a dead body in the player list.
     */
    private void despawn(BotController controller) {
        ServerPlayerEntity player = controller.bot;
        LOGGER.info("[wathebots] removing bot '{}'", controller.name);
        try {
            server.getPlayerManager().remove(player);
        } catch (Exception e) {
            LOGGER.warn("[wathebots] PlayerManager.remove failed for '{}', discarding", controller.name, e);
        }
        if (!player.isRemoved()) {
            player.discard();
        }
    }

    // ---------------------------------------------------------------- ticking

    public void tick() {
        int now = (int) server.getOverworld().getTime();
        redero.wathebots.speech.SpeechCoordinator.tick(now);

        // resolve pending spawns in two stages: first wait for the target chunk and
        // call createFake (carpet then places the player a few ticks later via its
        // async profile callback), then watch for the fake player to come online
        int createdThisTick = 0;
        Iterator<Map.Entry<String, SpawnRequest>> it = pendingSpawns.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, SpawnRequest> entry = it.next();
            String name = entry.getKey();
            SpawnRequest request = entry.getValue();
            int age = now - request.requestedAt;
            if (!request.created) {
                // Stagger createFake calls (1 every 6 ticks) so 30+ real-name bots never burst-kick players
                if (now < nextCreateTick || createdThisTick >= 1) {
                    continue;
                }
                ServerWorld overworld = server.getOverworld();
                Vec3d wanted = request.point.position();
                // kick the async chunk load for the 3x3 chunk neighborhood around the target
                // until the standing scan sees real blocks (the ±2 ring can straddle borders)
                int cx = (int) Math.floor(wanted.x) >> 4;
                int cz = (int) Math.floor(wanted.z) >> 4;
                for (int dx = -1; dx <= 1; dx++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        overworld.getChunk(cx + dx, cz + dz);
                    }
                }
                Optional<Vec3d> spot = findStandingSpot(wanted);
                if (spot.isPresent() || age > CHUNK_WAIT_TICKS) {
                    Vec3d pos = spot.orElse(wanted);
                    boolean created = EntityPlayerMPFake.createFake(
                            request.displayName, server, pos,
                            request.point.yaw(), 0.0,
                            World.OVERWORLD, GameMode.SURVIVAL, false);
                    if (!created) {
                        LOGGER.warn("[wathebots] createFake failed for '{}'", name);
                        it.remove();
                        continue;
                    }
                    request.created = true;
                    request.requestedAt = now;
                    createdThisTick++;
                    nextCreateTick = now + 6;
                    LOGGER.info("[wathebots] spawning bot '{}' at {}{}", name, pos,
                            spot.isPresent() ? "" : " (no standing spot found, spawning as-is)");
                }
                continue;
            }
            ServerPlayerEntity resolved = findOnline(name);
            if (resolved instanceof EntityPlayerMPFake fake) {
                BotController controller = new BotController(fake);
                bots.put(name, controller);
                byUuid.put(fake.getUuid(), controller);
                LOGGER.info("[wathebots] bot '{}' is online (uuid {})", name, fake.getUuid());
                redero.wathebots.net.SpeechPayloads.broadcastRoster(server);
                it.remove();
            } else if (age > SPAWN_TIMEOUT_TICKS) {
                LOGGER.warn("[wathebots] spawn of '{}' timed out", name);
                it.remove();
            }
        }

        // prune removed/disconnected bots (Carpet disconnects EntityPlayerMPFake on death)
        Iterator<Map.Entry<String, BotController>> botIt = bots.entrySet().iterator();
        while (botIt.hasNext()) {
            BotController controller = botIt.next().getValue();
            if (controller.bot.isRemoved() || controller.bot.networkHandler == null) {
                byUuid.remove(controller.bot.getUuid());
                botIt.remove();
                LOGGER.info("[wathebots] pruned disconnected bot '{}'", controller.name);
            }
        }

        // nav grid: incremental sampling while chunks load + drain finished async paths
        try {
            NavGridManager.tick(server);
        } catch (Exception e) {
            LOGGER.error("[wathebots] nav grid tick failed", e);
        }
        AsyncPathfinder.PathResult pathResult;
        while ((pathResult = AsyncPathfinder.pollResult()) != null) {
            BotController controller = byUuid.get(pathResult.botId());
            if (controller != null) {
                controller.onPathResult(pathResult);
            } else {
                AsyncPathfinder.markDrained(pathResult.botId());
            }
        }

        // brain dispatch
        for (BotController controller : bots.values()) {
            try {
                controller.tick();
            } catch (Exception e) {
                LOGGER.error("[wathebots] brain tick failed for '{}'", controller.name, e);
            }
        }
    }
}