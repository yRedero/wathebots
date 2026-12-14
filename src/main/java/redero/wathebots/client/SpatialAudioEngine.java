package redero.wathebots.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import org.lwjgl.openal.AL10;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Plays synthesized mono 16-bit PCM buffers as 3D positional OpenAL sources
 * anchored to the speaking bot's live entity position (natural stereo panning,
 * distance rolloff, and Sound Physics Remastered compatibility).
 *
 * <p>P5a E.5 audio budget: at most {@code ttsMaxConcurrentVoices} (default 2)
 * voices may sound within 16 blocks of the listener at once; excess requests
 * wait in a small FIFO (max 3, oldest dropped) and start as nearby voices end.
 *
 * <p>P5a.4 extras: a new line from a speaker who is still talking replaces the
 * older source (no self-overlap), and a P0 interrupt ({@code priority <= 0})
 * bypasses the cap and ducks all other voices by 40% until it finishes.
 */
public final class SpatialAudioEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-audio");
    private static final int MAX_ACTIVE_SOURCES = 6;
    private static final double PROXIMITY_RADIUS = 16.0;
    private static final int MAX_QUEUED = 3;
    private static final float DUCK_FACTOR = 0.6f;

    private record ActiveSource(int sourceId, int bufferId, UUID speakerId, double fallbackX, double fallbackY, double fallbackZ) {}

    private record Pending(UUID speakerId, byte[] pcm16le, int sampleRate,
                           double x, double y, double z, float maxRange, float volume, int priority) {}

    private static final List<ActiveSource> ACTIVE = new CopyOnWriteArrayList<>();
    private static final Deque<Pending> QUEUE = new ArrayDeque<>();
    /** sourceId → gain before ducking, for every voice muted under the current P0. */
    private static final java.util.Map<Integer, Float> DUCKED_GAINS = new java.util.HashMap<>();
    private static int duckMaster = -1;
    private static MinecraftClient lastClient;

    private SpatialAudioEngine() {}

    /** Must be called on the client render/main thread where OpenAL context is current. */
    public static void playPcm16Mono(
            UUID speakerId,
            byte[] pcm16le,
            int sampleRate,
            double x,
            double y,
            double z,
            float maxRange,
            float volume,
            int priority) {
        if (pcm16le == null || pcm16le.length < 2) return;
        cleanupFinished();

        Pending pending = new Pending(speakerId, pcm16le, sampleRate, x, y, z, maxRange, volume, priority);
        boolean interrupt = priority <= 0; // P0_INTERRUPT: bypasses the proximity cap
        if (!interrupt && (proximityBusy() || ACTIVE.size() >= MAX_ACTIVE_SOURCES)) {
            // E.5: too many nearby voices — queue it (oldest queued is dropped when full).
            while (QUEUE.size() >= MAX_QUEUED) QUEUE.pollFirst();
            QUEUE.addLast(pending);
            return;
        }

        // No self-overlap: a new line from the same speaker interrupts their own older one.
        for (ActiveSource s : ACTIVE) {
            if (s.speakerId() != null && s.speakerId().equals(speakerId)) {
                boolean wasMaster = s.sourceId() == duckMaster;
                killSource(s);
                if (wasMaster) restoreDucks();
            }
        }

        int sourceId = start(pending);
        if (interrupt && sourceId >= 0) duckOthers(sourceId);
    }

    /** Called every client tick to track moving bots, free finished sources and flush the queue. */
    public static void tick(MinecraftClient client) {
        lastClient = client;
        if (ACTIVE.isEmpty() && QUEUE.isEmpty()) return;
        Iterator<ActiveSource> it = ACTIVE.iterator();
        while (it.hasNext()) {
            ActiveSource s = it.next();
            int state = AL10.alGetSourcei(s.sourceId, AL10.AL_SOURCE_STATE);
            if (state != AL10.AL_PLAYING && state != AL10.AL_PAUSED) {
                boolean wasMaster = s.sourceId() == duckMaster;
                killSource(s);
                if (wasMaster) restoreDucks();
                continue;
            }
            if (client.world != null) {
                Entity entity = findEntityByUuid(client, s.speakerId);
                if (entity != null) {
                    AL10.alSource3f(s.sourceId, AL10.AL_POSITION,
                            (float) entity.getX(), (float) entity.getEyeY(), (float) entity.getZ());
                } else {
                    AL10.alSource3f(s.sourceId, AL10.AL_POSITION,
                            (float) s.fallbackX, (float) s.fallbackY, (float) s.fallbackZ);
                }
            }
        }

        // Flush queued voices as soon as the proximity budget frees up.
        int cap = Math.max(1, ClientVoiceConfig.get().ttsMaxConcurrentVoices);
        while (!QUEUE.isEmpty() && !proximityBusy() && ACTIVE.size() < MAX_ACTIVE_SOURCES) {
            start(QUEUE.pollFirst());
        }
    }

    /** True when at least {@code ttsMaxConcurrentVoices} voices sound within 16 blocks of the listener. */
    private static boolean proximityBusy() {
        if (ACTIVE.isEmpty()) return false;
        int cap = Math.max(1, ClientVoiceConfig.get().ttsMaxConcurrentVoices);
        int nearby = 0;
        double lx = Double.NaN, ly = 0, lz = 0;
        Entity listener = lastClient != null ? lastClient.player : null;
        if (listener != null) {
            lx = listener.getX();
            ly = listener.getY();
            lz = listener.getZ();
        }
        if (Double.isNaN(lx)) return false; // no listener yet — don't gate
        double radiusSq = PROXIMITY_RADIUS * PROXIMITY_RADIUS;
        for (ActiveSource s : ACTIVE) {
            double dx = s.fallbackX - lx, dy = s.fallbackY - ly, dz = s.fallbackZ - lz;
            if (dx * dx + dy * dy + dz * dz <= radiusSq) {
                if (++nearby >= cap) return true;
            }
        }
        return false;
    }

    private static int start(Pending p) {
        try {
            ByteBuffer direct = ByteBuffer.allocateDirect(p.pcm16le().length).order(ByteOrder.nativeOrder());
            direct.put(p.pcm16le()).flip();

            int buffer = AL10.alGenBuffers();
            AL10.alBufferData(buffer, AL10.AL_FORMAT_MONO16, direct, p.sampleRate());

            int source = AL10.alGenSources();
            AL10.alSourcei(source, AL10.AL_BUFFER, buffer);
            AL10.alSourcef(source, AL10.AL_GAIN, Math.max(0.0f, Math.min(1.5f, p.volume())));
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
            AL10.alSourcef(source, AL10.AL_REFERENCE_DISTANCE, 4.0f);
            AL10.alSourcef(source, AL10.AL_MAX_DISTANCE, Math.max(8.0f, p.maxRange()));
            AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 1.0f);
            AL10.alSource3f(source, AL10.AL_POSITION, (float) p.x(), (float) p.y() + 1.5f, (float) p.z());
            AL10.alSourcePlay(source);

            ACTIVE.add(new ActiveSource(source, buffer, p.speakerId(), p.x(), p.y() + 1.5, p.z()));
            return source;
        } catch (Exception e) {
            LOGGER.debug("[wathebots-audio] OpenAL playback failed: {}", e.getMessage());
            return -1;
        }
    }

    private static void cleanupFinished() {
        for (ActiveSource s : ACTIVE) {
            int state = AL10.alGetSourcei(s.sourceId, AL10.AL_SOURCE_STATE);
            if (state != AL10.AL_PLAYING && state != AL10.AL_PAUSED) {
                boolean wasMaster = s.sourceId() == duckMaster;
                killSource(s);
                if (wasMaster) restoreDucks();
            }
        }
    }

    private static void killSource(ActiveSource s) {
        AL10.alDeleteSources(s.sourceId);
        AL10.alDeleteBuffers(s.bufferId);
        ACTIVE.remove(s);
        DUCKED_GAINS.remove(s.sourceId());
    }

    /** P0 interrupt: duck every other active voice by 40% until the interrupting source ends. */
    private static void duckOthers(int masterSourceId) {
        duckMaster = masterSourceId;
        for (ActiveSource s : ACTIVE) {
            if (s.sourceId() == masterSourceId) continue;
            float current = DUCKED_GAINS.containsKey(s.sourceId())
                    ? DUCKED_GAINS.get(s.sourceId())
                    : AL10.alGetSourcef(s.sourceId(), AL10.AL_GAIN);
            DUCKED_GAINS.put(s.sourceId(), current);
            AL10.alSourcef(s.sourceId(), AL10.AL_GAIN, current * DUCK_FACTOR);
        }
    }

    /** The interrupting voice finished — put every ducked voice back to its original gain. */
    private static void restoreDucks() {
        for (ActiveSource s : ACTIVE) {
            Float gain = DUCKED_GAINS.get(s.sourceId());
            if (gain != null) AL10.alSourcef(s.sourceId(), AL10.AL_GAIN, gain);
        }
        DUCKED_GAINS.clear();
        duckMaster = -1;
    }

    private static Entity findEntityByUuid(MinecraftClient client, UUID uuid) {
        if (client.world == null || uuid == null) return null;
        for (Entity e : client.world.getEntities()) {
            if (uuid.equals(e.getUuid())) return e;
        }
        return null;
    }
}