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

import java.util.ArrayList;
import java.util.List;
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
    private static final Set<UUID> LLM_BUSY_CLIENTS = ConcurrentHashMap.newKeySet();
    private static final Map<UUID, Boolean> TTS_CLIENTS = new ConcurrentHashMap<>();

    private SpeechPayloads() {}

    /** C2S: client advertises local LLM/TTS availability plus whether its LLM worker is currently busy. */
    public record SpeechCapabilityPayload(boolean hasLlm, boolean hasTts, boolean workerBusy) implements CustomPayload {
        public static final Id<SpeechCapabilityPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "speech_capability"));

        public static final PacketCodec<RegistryByteBuf, SpeechCapabilityPayload> CODEC =
                PacketCodec.tuple(
                        PacketCodecs.BOOL, SpeechCapabilityPayload::hasLlm,
                        PacketCodecs.BOOL, SpeechCapabilityPayload::hasTts,
                        PacketCodecs.BOOL, SpeechCapabilityPayload::workerBusy,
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

    /**
     * S2C: compact, redacted LLM generation job dispatched to ONE opted-in client worker.
     * P5c adds conversation mode, intent, server-pre-gated {@code allowedActionsMask},
     * {@code sessionId}, observation-only {@code digest}, and multi-turn {@code history}.
     */
    public record LlmJobPayload(
            String requestId,
            String speakerUuid,
            String speakerName,
            String personaTag,
            String tone,
            String clueType,
            String subject,
            String detail,
            String recentClues,
            String heardPrompt,
            String language,
            byte mode,
            String intent,
            int allowedActionsMask,
            int sessionId,
            String digest,
            List<String> history
    ) implements CustomPayload {
        public static final byte MODE_CONVERSATION = 0;
        public static final byte MODE_REACTION = 1;
        public static final byte MODE_REPORT = 2;

        // Server-pre-gated action mask bits (LLM is only shown actions legal right now)
        public static final int ACT_GOTO_CAR     = 1 << 0;
        public static final int ACT_FOLLOW       = 1 << 1;
        public static final int ACT_STOP_FOLLOW  = 1 << 2;
        public static final int ACT_LEAD_TO_CLUE = 1 << 3;
        public static final int ACT_SUSPECT      = 1 << 4;
        public static final int ACT_VOUCH        = 1 << 5;
        public static final int ACT_BACK_AWAY    = 1 << 6;

        public static final Id<LlmJobPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "llm_job"));

        public static final PacketCodec<RegistryByteBuf, LlmJobPayload> CODEC =
                PacketCodec.of(
                        (v, buf) -> {
                            buf.writeString(v.requestId, 64);
                            buf.writeString(v.speakerUuid, 40);
                            buf.writeString(v.speakerName, 32);
                            buf.writeString(v.personaTag, 96);
                            buf.writeString(v.tone, 24);
                            buf.writeString(v.clueType, 32);
                            buf.writeString(v.subject, 64);
                            buf.writeString(v.detail, 256);
                            buf.writeString(v.recentClues, 256);
                            buf.writeString(v.heardPrompt, 256);
                            buf.writeString(v.language, 16);
                            buf.writeByte(v.mode);
                            buf.writeString(v.intent == null ? "" : v.intent, 32);
                            buf.writeInt(v.allowedActionsMask);
                            buf.writeInt(v.sessionId);
                            buf.writeString(v.digest == null ? "" : v.digest, 640);
                            List<String> hist = v.history == null ? List.of() : v.history;
                            int count = Math.min(6, hist.size());
                            buf.writeVarInt(count);
                            for (int i = 0; i < count; i++) {
                                String entry = hist.get(i);
                                buf.writeString(entry == null ? "" : (entry.length() > 180 ? entry.substring(0, 180) : entry), 180);
                            }
                        },
                        buf -> {
                            String reqId = buf.readString(64);
                            String spUuid = buf.readString(40);
                            String spName = buf.readString(32);
                            String persona = buf.readString(96);
                            String tone = buf.readString(24);
                            String clueType = buf.readString(32);
                            String subject = buf.readString(64);
                            String detail = buf.readString(256);
                            String recentClues = buf.readString(256);
                            String heardPrompt = buf.readString(256);
                            String lang = buf.readString(16);
                            byte mode = buf.readByte();
                            String intent = buf.readString(32);
                            int mask = buf.readInt();
                            int sessionId = buf.readInt();
                            String digest = buf.readString(640);
                            int count = Math.max(0, Math.min(6, buf.readVarInt()));
                            List<String> hist = new ArrayList<>(count);
                            for (int i = 0; i < count; i++) {
                                hist.add(buf.readString(180));
                            }
                            return new LlmJobPayload(
                                    reqId, spUuid, spName, persona, tone, clueType,
                                    subject, detail, recentClues, heardPrompt, lang,
                                    mode, intent, mask, sessionId, digest, hist);
                        });

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** S2C: finalized bot utterance broadcast to nearby clients for local 3D TTS playback. */
    public record BotUtterancePayload(
            String speakerUuid,
            String speakerName,
            int voiceSeed,
            String tone,
            int priority,
            String text,
            double x,
            double y,
            double z,
            float maxRange
    ) implements CustomPayload {
        public static final Id<BotUtterancePayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "bot_utterance"));

        public static final PacketCodec<RegistryByteBuf, BotUtterancePayload> CODEC =
                PacketCodec.of(
                        (v, buf) -> {
                            buf.writeString(v.speakerUuid, 40);
                            buf.writeString(v.speakerName, 32);
                            buf.writeInt(v.voiceSeed);
                            buf.writeString(v.tone, 24);
                            buf.writeInt(v.priority);
                            buf.writeString(v.text, 200);
                            buf.writeDouble(v.x);
                            buf.writeDouble(v.y);
                            buf.writeDouble(v.z);
                            buf.writeFloat(v.maxRange);
                        },
                        buf -> new BotUtterancePayload(
                                buf.readString(40),
                                buf.readString(32),
                                buf.readInt(),
                                buf.readString(24),
                                buf.readInt(),
                                buf.readString(200),
                                buf.readDouble(),
                                buf.readDouble(),
                                buf.readDouble(),
                                buf.readFloat()
                        ));

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** C2S: local STT transcript + Whisper confidence [0..1] sent from a player's client to nearby bots. */
    public record PlayerSpeechPayload(String transcript, boolean isWhisper, float confidence) implements CustomPayload {
        public static final Id<PlayerSpeechPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "player_speech"));

        public static final PacketCodec<RegistryByteBuf, PlayerSpeechPayload> CODEC =
                PacketCodec.tuple(
                        PacketCodecs.STRING, PlayerSpeechPayload::transcript,
                        PacketCodecs.BOOL, PlayerSpeechPayload::isWhisper,
                        PacketCodecs.FLOAT, PlayerSpeechPayload::confidence,
                        PlayerSpeechPayload::new);

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /**
     * S2C (P5b F.4 / P5c): the living roster as a comma-separated name list plus server speech
     * language (e.g. {@code "en"}, {@code "de"}). Clients feed both to Whisper so bot names and
     * spoken language lock at the source; refreshed on join and at every round start.
     */
    public record SpeechRosterPayload(String namesCsv, String language) implements CustomPayload {
        public static final Id<SpeechRosterPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "speech_roster"));

        public static final PacketCodec<RegistryByteBuf, SpeechRosterPayload> CODEC =
                PacketCodec.tuple(
                        PacketCodecs.STRING, SpeechRosterPayload::namesCsv,
                        PacketCodecs.STRING, SpeechRosterPayload::language,
                        SpeechRosterPayload::new);

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** S2C trigger for deterministic {@code /wathebots hudtest} phrase-HUD preview (Item 8). */
    public record HudTestPayload() implements CustomPayload {
        public static final Id<HudTestPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "hud_test"));

        public static final PacketCodec<RegistryByteBuf, HudTestPayload> CODEC =
                PacketCodec.unit(new HudTestPayload());

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** S2C snapshot of server-side {@code BotConfig} plus whether this player can edit it (OP level >= 2). */
    public record ServerConfigSyncPayload(String configJson, boolean canEdit) implements CustomPayload {
        public static final Id<ServerConfigSyncPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "server_config_sync"));

        public static final PacketCodec<RegistryByteBuf, ServerConfigSyncPayload> CODEC =
                PacketCodec.tuple(
                        PacketCodecs.STRING, ServerConfigSyncPayload::configJson,
                        PacketCodecs.BOOL, ServerConfigSyncPayload::canEdit,
                        ServerConfigSyncPayload::new);

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** C2S request from an OP client to save & apply updated server-side {@code BotConfig} values. */
    public record ServerConfigUpdatePayload(String configJson) implements CustomPayload {
        public static final Id<ServerConfigUpdatePayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "server_config_update"));

        public static final PacketCodec<RegistryByteBuf, ServerConfigUpdatePayload> CODEC =
                PacketCodec.tuple(
                        PacketCodecs.STRING, ServerConfigUpdatePayload::configJson,
                        ServerConfigUpdatePayload::new);

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    /** S2C trigger for {@code /wathebots config} to open the in-game Cloth Config screen. */
    public record OpenConfigPayload() implements CustomPayload {
        public static final Id<OpenConfigPayload> ID =
                new Id<>(Identifier.of(WatheBots.MOD_ID, "open_config"));

        public static final PacketCodec<RegistryByteBuf, OpenConfigPayload> CODEC =
                PacketCodec.unit(new OpenConfigPayload());

        @Override
        public Id<? extends CustomPayload> getId() {
            return ID;
        }
    }

    public static void init() {
        PayloadTypeRegistry.playS2C().register(LlmJobPayload.ID, LlmJobPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(BotUtterancePayload.ID, BotUtterancePayload.CODEC);
        PayloadTypeRegistry.playS2C().register(SpeechRosterPayload.ID, SpeechRosterPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(HudTestPayload.ID, HudTestPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(ServerConfigSyncPayload.ID, ServerConfigSyncPayload.CODEC);
        PayloadTypeRegistry.playS2C().register(OpenConfigPayload.ID, OpenConfigPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(SpeechCapabilityPayload.ID, SpeechCapabilityPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(SpeechResultPayload.ID, SpeechResultPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(PlayerSpeechPayload.ID, PlayerSpeechPayload.CODEC);
        PayloadTypeRegistry.playC2S().register(ServerConfigUpdatePayload.ID, ServerConfigUpdatePayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(SpeechCapabilityPayload.ID, (payload, ctx) -> {
            UUID id = ctx.player().getUuid();
            if (payload.hasLlm()) {
                LLM_CLIENTS.add(id);
                if (payload.workerBusy()) LLM_BUSY_CLIENTS.add(id);
                else LLM_BUSY_CLIENTS.remove(id);
            } else {
                LLM_CLIENTS.remove(id);
                LLM_BUSY_CLIENTS.remove(id);
            }
            TTS_CLIENTS.put(id, payload.hasTts());
            LOGGER.debug("[wathebots] speech capability from {}: llm={} tts={} busy={}",
                    ctx.player().getName().getString(), payload.hasLlm(), payload.hasTts(), payload.workerBusy());
        });

        ServerPlayNetworking.registerGlobalReceiver(SpeechResultPayload.ID, (payload, ctx) -> {
            redero.wathebots.speech.SpeechCoordinator.onLlmResult(ctx.server(), ctx.player(), payload);
        });

        ServerPlayNetworking.registerGlobalReceiver(PlayerSpeechPayload.ID, (payload, ctx) -> {
            redero.wathebots.speech.SpeechNlu.onPlayerSpeech(
                    ctx.player(), payload.transcript(), payload.isWhisper(), payload.confidence());
        });

        ServerPlayNetworking.registerGlobalReceiver(ServerConfigUpdatePayload.ID, (payload, ctx) -> {
            ServerPlayerEntity sender = ctx.player();
            if (!sender.hasPermissionLevel(2)) {
                LOGGER.warn("[wathebots] ignoring server config update from non-op {}", sender.getName().getString());
                sendServerConfig(sender);
                return;
            }
            redero.wathebots.config.BotConfig parsed = redero.wathebots.config.BotConfig.fromJson(payload.configJson());
            if (parsed == null) {
                LOGGER.warn("[wathebots] ignoring malformed server config update from {}", sender.getName().getString());
                sendServerConfig(sender);
                return;
            }
            redero.wathebots.config.BotConfig.applyFrom(parsed);
            redero.wathebots.config.BotConfig.save();
            redero.wathebots.config.BotConfig.applyRuntimeEffects(ctx.server());
            LOGGER.info("[wathebots] server config updated via in-game UI by {}", sender.getName().getString());
        });

        // P5b F.4 + P5d: hand every joining client the Whisper roster and synced server config.
        net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            pushRoster(handler.getPlayer());
            sendServerConfig(handler.getPlayer());
        });
    }

    /** Build the roster CSV (living, non-spectating players — bots and humans alike). */
    public static String rosterCsv(MinecraftServer server) {
        if (server == null) return "";
        StringBuilder sb = new StringBuilder();
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (!p.isAlive() || p.isSpectator()) continue;
            if (!sb.isEmpty()) sb.append(',');
            sb.append(p.getName().getString());
        }
        return sb.toString();
    }

    /** Push the current roster + configured speech language to one player (join) or everyone (round start). */
    public static void pushRoster(ServerPlayerEntity target) {
        if (target == null || target.networkHandler == null) return;
        if (!ServerPlayNetworking.canSend(target, SpeechRosterPayload.ID)) return;
        String lang = redero.wathebots.config.BotConfig.get().speechLanguage;
        if (lang == null || lang.isBlank()) lang = "en";
        ServerPlayNetworking.send(target, new SpeechRosterPayload(rosterCsv(target.getServer()), lang));
    }

    public static void broadcastRoster(MinecraftServer server) {
        if (server == null) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            pushRoster(p);
        }
    }

    public static java.util.List<UUID> llmClients() {
        return java.util.List.copyOf(LLM_CLIENTS);
    }

    public static boolean isWorkerBusy(UUID playerId) {
        return playerId != null && LLM_BUSY_CLIENTS.contains(playerId);
    }

    public static int idleLlmWorkerCount() {
        int idle = 0;
        for (UUID id : LLM_CLIENTS) {
            if (!LLM_BUSY_CLIENTS.contains(id)) idle++;
        }
        return idle;
    }

    public static boolean sendLlmJob(ServerPlayerEntity target, LlmJobPayload payload) {
        if (target == null || target.networkHandler == null || !ServerPlayNetworking.canSend(target, LlmJobPayload.ID)) {
            return false;
        }
        ServerPlayNetworking.send(target, payload);
        return true;
    }

    public static void broadcastUtterance(MinecraftServer server, BotUtterancePayload payload, double rangeSq) {
        if (server == null) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (p.networkHandler == null || !ServerPlayNetworking.canSend(p, BotUtterancePayload.ID)) continue;
            double dx = p.getX() - payload.x();
            double dy = p.getY() - payload.y();
            double dz = p.getZ() - payload.z();
            if (dx * dx + dy * dy + dz * dz <= rangeSq) {
                ServerPlayNetworking.send(p, payload);
            }
        }
    }

    public static boolean sendHudTest(ServerPlayerEntity target) {
        if (target == null || target.networkHandler == null || !ServerPlayNetworking.canSend(target, HudTestPayload.ID)) {
            return false;
        }
        ServerPlayNetworking.send(target, new HudTestPayload());
        return true;
    }

    public static int broadcastHudTest(MinecraftServer server) {
        if (server == null) return 0;
        int sent = 0;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            if (sendHudTest(p)) sent++;
        }
        return sent;
    }

    public static boolean sendServerConfig(ServerPlayerEntity target) {
        if (target == null || target.networkHandler == null || !ServerPlayNetworking.canSend(target, ServerConfigSyncPayload.ID)) {
            return false;
        }
        ServerPlayNetworking.send(target, new ServerConfigSyncPayload(
                redero.wathebots.config.BotConfig.toJson(),
                target.hasPermissionLevel(2)));
        return true;
    }

    public static void broadcastServerConfig(MinecraftServer server) {
        if (server == null) return;
        for (ServerPlayerEntity p : server.getPlayerManager().getPlayerList()) {
            sendServerConfig(p);
        }
    }

    public static boolean sendOpenConfig(ServerPlayerEntity target) {
        if (target == null || target.networkHandler == null || !ServerPlayNetworking.canSend(target, OpenConfigPayload.ID)) {
            return false;
        }
        sendServerConfig(target);
        ServerPlayNetworking.send(target, new OpenConfigPayload());
        return true;
    }

    public static void clearPlayer(UUID playerId) {
        LLM_CLIENTS.remove(playerId);
        LLM_BUSY_CLIENTS.remove(playerId);
        TTS_CLIENTS.remove(playerId);
    }
}
