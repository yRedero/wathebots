package redero.wathebots.client;

import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import org.lwjgl.openal.AL10;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Iterator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Plays synthesized mono 16-bit PCM buffers as 3D positional OpenAL sources
 * anchored to the speaking bot's live entity position (natural stereo panning,
 * distance rolloff, and Sound Physics Remastered compatibility).
 */
public final class SpatialAudioEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger("wathebots-audio");
    private static final int MAX_ACTIVE_SOURCES = 6;

    private record ActiveSource(int sourceId, int bufferId, UUID speakerId, double fallbackX, double fallbackY, double fallbackZ) {}

    private static final List<ActiveSource> ACTIVE = new CopyOnWriteArrayList<>();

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
            float volume) {
        if (pcm16le == null || pcm16le.length < 2) return;
        cleanupFinished();
        while (ACTIVE.size() >= MAX_ACTIVE_SOURCES) {
            ActiveSource oldest = ACTIVE.remove(0);
            AL10.alSourceStop(oldest.sourceId);
            AL10.alDeleteSources(oldest.sourceId);
            AL10.alDeleteBuffers(oldest.bufferId);
        }

        try {
            ByteBuffer direct = ByteBuffer.allocateDirect(pcm16le.length).order(ByteOrder.nativeOrder());
            direct.put(pcm16le).flip();

            int buffer = AL10.alGenBuffers();
            AL10.alBufferData(buffer, AL10.AL_FORMAT_MONO16, direct, sampleRate);

            int source = AL10.alGenSources();
            AL10.alSourcei(source, AL10.AL_BUFFER, buffer);
            AL10.alSourcef(source, AL10.AL_GAIN, Math.max(0.0f, Math.min(1.5f, volume)));
            AL10.alSourcei(source, AL10.AL_SOURCE_RELATIVE, AL10.AL_FALSE);
            AL10.alSourcef(source, AL10.AL_REFERENCE_DISTANCE, 4.0f);
            AL10.alSourcef(source, AL10.AL_MAX_DISTANCE, Math.max(8.0f, maxRange));
            AL10.alSourcef(source, AL10.AL_ROLLOFF_FACTOR, 1.0f);
            AL10.alSource3f(source, AL10.AL_POSITION, (float) x, (float) y + 1.5f, (float) z);
            AL10.alSourcePlay(source);

            ACTIVE.add(new ActiveSource(source, buffer, speakerId, x, y + 1.5, z));
        } catch (Exception e) {
            LOGGER.debug("[wathebots-audio] OpenAL playback failed: {}", e.getMessage());
        }
    }

    /** Called every client tick to track moving bots and free finished OpenAL sources. */
    public static void tick(MinecraftClient client) {
        if (ACTIVE.isEmpty()) return;
        Iterator<ActiveSource> it = ACTIVE.iterator();
        while (it.hasNext()) {
            ActiveSource s = it.next();
            int state = AL10.alGetSourcei(s.sourceId, AL10.AL_SOURCE_STATE);
            if (state != AL10.AL_PLAYING && state != AL10.AL_PAUSED) {
                AL10.alDeleteSources(s.sourceId);
                AL10.alDeleteBuffers(s.bufferId);
                ACTIVE.remove(s);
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
    }

    private static void cleanupFinished() {
        for (ActiveSource s : ACTIVE) {
            int state = AL10.alGetSourcei(s.sourceId, AL10.AL_SOURCE_STATE);
            if (state != AL10.AL_PLAYING && state != AL10.AL_PAUSED) {
                AL10.alDeleteSources(s.sourceId);
                AL10.alDeleteBuffers(s.bufferId);
                ACTIVE.remove(s);
            }
        }
    }

    private static Entity findEntityByUuid(MinecraftClient client, UUID uuid) {
        if (client.world == null || uuid == null) return null;
        for (Entity e : client.world.getEntities()) {
            if (uuid.equals(e.getUuid())) return e;
        }
        return null;
    }
}
