package redero.wathebots.net;

import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryByteBuf;
import net.minecraft.network.codec.PacketCodec;
import net.minecraft.network.codec.PacketCodecs;
import net.minecraft.network.packet.CustomPayload;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.Identifier;
import redero.wathebots.WatheBots;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static redero.wathebots.WatheBots.LOGGER;

/**
 * P4b foundation: compact server↔client payload protocol for distributed
 * client-side LLM phrasing and local TTS.
 */
public final class SpeechPayloads {
    private static final Set<UUID> LLM_CLIENTS = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Boolean> TTS_CLIENTS = new ConcurrentHashMap<>();

    private SpeechPayloads() {}

    /** S2C: compact structured talking point sent from a bot's clue buffer. */
    public record SpeechIntentPayload(
            String requestId,
            String speakerUuid,
            String speakerName,
            String tone,
            String clueType,
            String subject,
            String detail,
            float confidence
    ) implements CustomPayload {
        public static final Id<SpeechIntentPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "speech_intent"));

        public static final PacketCodec<RegistryByteBuf, SpeechIntentPayload> CODEC =
                PacketCodec.of(
                        (value, buf) -> {
                            buf.writeString(value.requestId, 64);
                            buf.writeString(value.speakerUuid, 40);
                            buf.writeString(value.speakerName, 32);
                            buf.writeString(value.tone, 24);
                            buf.writeString(value.clueType, 32);
                            buf.writeString(value.subject, 64);
                            buf.writeString(value.detail, 128);
                            buf.writeFloat(value.confidence);
                        },
                        buf -> new SpeechIntentPayload(
                                buf.readString(64),
                                buf.readString(40),
                                buf.readString(32),
                                buf.readString(24),
                                buf.readString(32),
                                buf.readString(64),
                                buf.readString(128),
                                buf.readFloat()
                        ));

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** C2S: client advertises whether it offers local LLM phrasing and/or local TTS. */
    public record SpeechCapabilityPayload(boolean hasLlm, boolean hasTts) implements CustomPayload {
        public static final Id<SpeechCapabilityPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "speech_capability"));

        public static final PacketCodec<RegistryByteBuf, SpeechCapabilityPayload> CODEC =
                PacketCodec.tuple(
                        PacketCodecs.BOOL, SpeechCapabilityPayload::hasLlm,
                        PacketCodecs.BOOL, SpeechCapabilityPayload::hasTts,
                        SpeechCapabilityPayload::new);

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** C2S: phrased line returned by the assigned client LLM worker. */
    public record SpeechResultPayload(String requestId, String text) implements CustomPayload {
        public static final Id<SpeechResultPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "speech_result"));

        public static final PacketCodec<RegistryByteBuf, SpeechResultPayload> CODEC =
                PacketCodec.tuple(
                        PacketCodecs.STRING, SpeechResultPayload::requestId,
                        PacketCodecs.STRING, SpeechResultPayload::text,
                        SpeechResultPayload::new);

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    public static void init() {
        PayloadTypeRegistry.playS2C().register(SpeechIntentPayload.ID, SpeechIntentPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(SpeechCapabilityPayload.ID, SpeechCapabilityPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(SpeechResultPayload.ID, SpeechResultPayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(SpeechCapabilityPayload.ID, (payload, ctx) -> {
            UUID id = ctx.player().getUuid();
            if (payload.hasLlm()) LLM_CLIENTS.add(id);
            else LLM_CLIENTS.remove(id);
            TTS_CLIENTS.put(id, payload.hasTts());
            LOGGER.info("[wathebots] speech capability from {}: llm={} tts={}",
                    ctx.player().getName().getString(), payload.hasLlm(), payload.hasTts());
        });

        ServerPlayNetworking.registerGlobalReceiver(SpeechResultPayload.ID, (payload, ctx) -> {
            LOGGER.debug("[wathebots] speech result {} from {}: {}",
                    payload.requestId(), ctx.player().getName().getString(), payload.text());
        });
    }

    public static void clearPlayer(UUID playerId) {
        LLM_CLIENTS.remove(playerId);
        TTS_CLIENTS.remove(playerId);
    }

    /** Send a {@link SpeechIntentPayload} to connected real clients that can receive it. */
    public static void broadcastIntent(MinecraftServer server, SpeechIntentPayload payload) {
        if (server == null) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (p.networkHandler != null && ServerPlayNetworking.canSend(p, SpeechIntentPayload.ID)) {
                ServerPlayNetworking.send(p, payload);
            }
        }
    }
}
