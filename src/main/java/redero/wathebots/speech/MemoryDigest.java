package redero.wathebots.speech;

import dev.doctor4t.wathe.cca.PlayerMoodComponent;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.BlockPos;
import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotMemory;
import redero.wathebots.nav.NavGridManager;
import redero.wathebots.nav.TrainNavGrid;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * P5c strictly-redacted, observation-only memory digest for client-side LLM workers.
 *
 * <p><b>Security invariant:</b> LLM workers run on players' own machines, so this
 * builder NEVER accesses {@code bot.role}, internal behavior phases, hidden inventory,
 * teammate IDs, or {@code PlayerPoisonComponent.poisoner}. Every line comes solely
 * from what the bot visibly observed, heard, visited, or naturally feels.
 */
public final class MemoryDigest {

    public static final int MAX_CHARS = 640;

    private MemoryDigest() {}

    /**
     * Build a compact, natural-language digest (max ~8 lines / {@value #MAX_CHARS} chars)
     * tailored to the player's {@code intent} (alibi, witness, suspect, greeting, etc.).
     */
    public static String build(BotController bot, ServerPlayerEntity partner, String intent, long now) {
        if (bot == null || bot.bot == null) return "";
        String normIntent = intent == null ? "" : intent.toUpperCase(Locale.ROOT);
        List<String> lines = new ArrayList<>(8);

        // 1. Live spatial grounding + mood + blackout + 1-on-1 isolation
        StringBuilder rightNow = new StringBuilder();
        rightNow.append("Right now: ").append(bot.describeSpatialContext());
        if (bot.isBlackoutActivePublic()) {
            rightNow.append("; lights are out (blackout)");
        }
        if (partner != null && partner.getUuid().equals(bot.tenseWithUuid)) {
            rightNow.append("; just the two of you here");
        }
        try {
            if (PlayerMoodComponent.KEY.get(bot.bot).isLowerThanMid()) {
                rightNow.append("; feeling on edge");
            }
        } catch (Throwable ignored) {}
        lines.add(rightNow.toString());

        // 2. Relationship to current conversation partner (natural adjectives, zero raw floats)
        if (partner != null) {
            UUID pid = partner.getUuid();
            StringBuilder rel = new StringBuilder();
            rel.append("Talking to ").append(partner.getName().getString()).append(": ");
            rel.append(trustPhrase(bot.memory.getTrust(pid)));
            if (bot.memory.isSuspectedKiller(pid, now)) {
                String why = bot.memory.suspicionReason(pid, now);
                rel.append("; you suspect them").append(humanReason(why));
            }
            lines.add(rel.toString());
        }

        // 3. Visited train areas (prioritized when asked an alibi or location question)
        List<String> visited = bot.recentVisitedAreas();
        boolean alibiFocus = normIntent.contains("ALIBI") || normIntent.contains("LOCATION");
        if (!visited.isEmpty() && alibiFocus) {
            lines.add("Where you've been: " + String.join(" -> ", visited));
        }

        // 4. Recent player sightings with relative age + visible weapons only
        List<BotMemory.Sighting> sightings = bot.memory.recentSightings(now, 20L * 150L);
        if (!sightings.isEmpty()) {
            int limit = normIntent.contains("WITNESS") || normIntent.contains("SUSPECT") ? 4 : 3;
            List<String> seenParts = new ArrayList<>(limit);
            for (BotMemory.Sighting s : sightings) {
                if (partner != null && s.playerId().equals(partner.getUuid()) && now - s.tick() < 60L) {
                    continue; // already standing right in front of us
                }
                String area = describeArea(s.pos());
                String item = s.holdingKnife() ? " holding a knife!"
                        : (s.holdingGun() ? " holding a gun" : "");
                seenParts.add(s.name() + " in " + area + item + " (" + relativeAge(now - s.tick()) + ")");
                if (seenParts.size() >= limit) break;
            }
            if (!seenParts.isEmpty()) {
                lines.add("Recently saw: " + String.join("; ", seenParts));
            }
        }

        // 5. Intent-scored observational clues (bodies, heard sounds, open doors, poison, hearsay, peace-sign)
        List<BotMemory.Clue> clues = bot.memory.recentClues();
        if (!clues.isEmpty()) {
            List<BotMemory.Clue> ranked = new ArrayList<>();
            for (BotMemory.Clue c : clues) {
                if ("PLAYER_SAID".equals(c.type()) || "SMALL_TALK".equals(c.type())) continue;
                ranked.add(c);
            }
            ranked.sort(Comparator.comparingDouble((BotMemory.Clue c) -> scoreClue(c, normIntent, now)).reversed());
            List<String> clueParts = new ArrayList<>(3);
            Set<String> seenKeys = new LinkedHashSet<>();
            for (BotMemory.Clue c : ranked) {
                String formatted = formatClue(c, now);
                if (formatted.isEmpty()) continue;
                if (!seenKeys.add(c.type() + "|" + c.subject())) continue;
                clueParts.add(formatted);
                if (clueParts.size() >= 3) break;
            }
            if (!clueParts.isEmpty()) {
                lines.add("Noticed: " + String.join("; ", clueParts));
            }
        }

        // 6. Recent pairs seen together
        List<BotMemory.PairObservation> pairs = bot.memory.recentPairs(now, 20L * 150L);
        if (!pairs.isEmpty()) {
            List<String> pairParts = new ArrayList<>(2);
            Set<String> pairDedup = new LinkedHashSet<>();
            for (BotMemory.PairObservation p : pairs) {
                String label = p.nameA() + " & " + p.nameB();
                if (!pairDedup.add(label)) continue;
                pairParts.add(label + " (" + relativeAge(now - p.tick()) + ")");
                if (pairParts.size() >= 2) break;
            }
            if (!pairParts.isEmpty()) {
                lines.add("Seen together: " + String.join("; ", pairParts));
            }
        }

        // 7. People currently suspected (names + observable reason only)
        List<UUID> suspectIds = bot.memory.activeSuspectIds(now);
        if (!suspectIds.isEmpty()) {
            List<String> suspParts = new ArrayList<>(2);
            for (UUID sid : suspectIds) {
                if (partner != null && sid.equals(partner.getUuid())) continue; // already in Talking to
                String sName = resolveName(bot, sid);
                if (sName == null) continue;
                String why = bot.memory.suspicionReason(sid, now);
                suspParts.add(sName + humanReason(why));
                if (suspParts.size() >= 2) break;
            }
            if (!suspParts.isEmpty()) {
                lines.add("Suspicious of: " + String.join(", ", suspParts));
            }
        }

        // 8. Visited areas (non-alibi queries still include it at the bottom if space permits)
        if (!visited.isEmpty() && !alibiFocus) {
            lines.add("Visited: " + String.join(" -> ", visited));
        }

        StringBuilder out = new StringBuilder();
        for (String line : lines) {
            if (line == null || line.isBlank()) continue;
            if (!out.isEmpty()) {
                if (out.length() + 1 + line.length() > MAX_CHARS) break;
                out.append('\n');
            }
            if (out.length() + line.length() > MAX_CHARS) {
                int remain = MAX_CHARS - out.length();
                if (remain > 20) out.append(line, 0, remain - 1).append('…');
                break;
            }
            out.append(line);
        }
        return out.toString();
    }

    private static double scoreClue(BotMemory.Clue c, String intent, long now) {
        long ageTicks = Math.max(0L, now - c.tick());
        double recency = Math.max(0.1, 1.0 - (ageTicks / (20.0 * 180.0)));
        double base = c.confidence() * 0.6 + recency * 0.4;
        String t = c.type() == null ? "" : c.type();
        if (t.equals("SELF_POISONED") || t.equals("PLAYER_POISONED") || t.equals("SAW_KNIFE") || t.equals("SAW_PSYCHO")) {
            base += 0.9;
        } else if (t.equals("BODY_FOUND") || t.equals("SAW_KILLER_ITEM") || t.equals("SAW_OUTSIDE")) {
            base += 0.7;
        }
        if (intent.contains("ALIBI") && (t.equals("DRINK") || t.equals("EAT") || t.equals("SLEEP"))) {
            base += 0.85;
        }
        if ((intent.contains("WITNESS") || intent.contains("SUSPECT") || intent.contains("ACCUSER"))
                && (t.equals("HEARD_SOUND") || t.equals("HEARSAY") || t.equals("DOOR_JAMMED_OPEN")
                || t.equals("BODY_FOUND") || t.equals("SAW_KNIFE") || t.equals("SAW_PSYCHO"))) {
            base += 0.55;
        }
        if (intent.contains("POISON") && t.contains("POISON")) {
            base += 1.2;
        }
        return base;
    }

    private static String formatClue(BotMemory.Clue c, long now) {
        String age = relativeAge(now - c.tick());
        String t = c.type() == null ? "" : c.type();
        String subj = c.subject() == null ? "" : c.subject();
        String det = c.detail() == null ? "" : c.detail();
        return switch (t) {
            case "SAW_KNIFE" -> "saw " + subj + " with a knife " + det + " (" + age + ")";
            case "SAW_PSYCHO" -> "saw " + subj + " on a bat rampage " + det + " (" + age + ")";
            case "SAW_KILLER_ITEM" -> "saw " + subj + " holding " + det + " (" + age + ")";
            case "SAW_VIGILANTE" -> "saw " + subj + " carrying a gun " + det + " (" + age + ")";
            case "SAW_OUTSIDE" -> "saw " + subj + " out on the exterior/roof (" + age + ")";
            case "BODY_FOUND" -> "found " + det + " (" + age + ")";
            case "SELF_POISONED" -> det + " (" + age + ")";
            case "PLAYER_POISONED" -> det + " (" + age + ")";
            case "HEARD_SOUND" -> "heard " + subj + (det.isBlank() ? "" : " " + det) + " (" + age + ")";
            case "DOOR_JAMMED_OPEN" -> "open exterior door (" + age + ")";
            case "PEACE_GREET" -> subj + " crouched friendly at you (" + age + ")";
            case "HEARSAY" -> det + " (" + age + ")";
            case "DRINK" -> "grabbed a drink " + det + " (" + age + ")";
            case "EAT" -> "had food " + det + " (" + age + ")";
            case "SLEEP" -> "rested " + det + " (" + age + ")";
            default -> subj.isBlank() ? "" : (subj + ": " + det + " (" + age + ")");
        };
    }

    private static String trustPhrase(float trust) {
        if (trust >= 0.72f) return "you trust them";
        if (trust >= 0.52f) return "you feel comfortable around them";
        if (trust >= 0.35f) return "you're still unsure about them";
        return "you barely trust them";
    }

    private static String humanReason(String raw) {
        if (raw == null || raw.isBlank()) return "";
        return switch (raw) {
            case "saw_knife" -> " (saw them with a knife)";
            case "saw_psycho" -> " (saw them rampaging with a bat)";
            case "saw_killer_item" -> " (saw them holding something shady)";
            case "saw_outside" -> " (saw them sneaking outside)";
            case "near_body" -> " (saw them near a body)";
            case "near_poisoned_player" -> " (they were right near someone poisoned)";
            case "player_said", "llm_dialogue" -> " (someone warned you about them)";
            case "hallucination" -> " (thought you saw a glint earlier)";
            default -> "";
        };
    }

    private static String resolveName(BotController bot, UUID id) {
        var s = bot.memory.latestSighting(id);
        if (s.isPresent()) return s.get().name();
        var server = bot.bot.getServer();
        if (server != null) {
            ServerPlayerEntity p = server.getPlayerManager().getPlayer(id);
            if (p != null) return p.getName().getString();
        }
        return null;
    }

    private static String describeArea(net.minecraft.util.math.Vec3d pos) {
        TrainNavGrid grid = NavGridManager.get();
        if (grid != null && grid.isComplete()) {
            return grid.describeArea(BlockPos.ofFloored(pos));
        }
        return "the train";
    }

    private static String relativeAge(long ageTicks) {
        long secs = Math.max(0L, ageTicks / 20L);
        if (secs < 12) return "just now";
        if (secs < 50) return "~" + ((secs / 10) * 10) + "s ago";
        long mins = Math.max(1L, Math.round(secs / 60.0));
        return "~" + mins + "m ago";
    }
}
