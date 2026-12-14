package redero.wathebots.speech;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import redero.wathebots.config.BotConfig;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * P5b name resolution & addressing (spec A.1–A.8): turns a transcript into
 * <em>who was addressed</em> and <em>who was merely mentioned</em>.
 *
 * <p>Roster = every living, non-spectating {@link ServerPlayerEntity} in the
 * speaker's world — bots <b>and</b> humans (bots talk to players by name too).
 *
 * <p>Pipeline, first confident hit per token/bigram wins:
 * <ol>
 *   <li>normalize (lowercase, NFKD diacritics, punctuation → space, collapse)</li>
 *   <li>exact token/bigram match against full names</li>
 *   <li>unambiguous ≥3-char prefix ({@code "viv"} → Vivian)</li>
 *   <li>alias / Whisper-mishearing table (curated + {@code speechNameAliases})</li>
 *   <li>fuzzy Levenshtein with margin rule ({@code "morris"} → Boris, near-misses flagged)</li>
 *   <li>contextual boost: of two candidates, the one within 4 blk facing the speaker wins</li>
 * </ol>
 *
 * <p>Addressing modes (A.2): a name only makes the speaker <b>DIRECT</b> when the
 * transcript actually addresses it (name at the front, after a greeting, with a
 * comma, or standing alone). {@code "Where is Vivian?"} mentions Vivian but is
 * {@link Mode#AMBIENT} — that is the witness-summons path (A.8), not an address.
 */
public final class NameResolver {
    public enum Mode { DIRECT, DIRECT_BYSTANDERS, GROUP, AMBIENT }

    /**
     * Resolution result; {@code primary} is the elected addressee (may be human, may be null).
     * {@code nearMissTokens} holds tokens that were close to a name but failed the margin rule
     * (A.4 telemetry: real mishearings we should add to the alias table).
     */
    public record Resolved(
            Mode mode,
            ServerPlayerEntity primary,
            List<ServerPlayerEntity> mentioned,
            List<String> nearMissTokens
    ) {
        public Resolved {
            nearMissTokens = nearMissTokens == null ? List.of() : List.copyOf(nearMissTokens);
        }

        public boolean anyMentioned() {
            return !mentioned.isEmpty();
        }

        public boolean hadNearMiss() {
            return !nearMissTokens.isEmpty();
        }

        public String nearMissToken() {
            return nearMissTokens.isEmpty() ? null : nearMissTokens.get(0);
        }
    }

    /** Group-address keyword phrases (normalized, token sequences). */
    private static final List<String> GROUP_PHRASES = List.of(
            "hey everyone", "hey guys", "hey everybody", "everybody", "everyone",
            "listen up", "yo all", "you guys", "all of you", "hey all");

    /** Greeting words that may precede an address ("hey Boris, ...", "oh Boris, ..."). */
    private static final Set<String> ADDRESS_PREFIXES = Set.of(
            "hey", "hi", "hello", "oi", "yo", "ok", "okay", "listen", "look", "so", "well",
            "morning", "evening", "oh", "ah");

    /**
     * Function words skipped by the prefix/fuzzy stages (A.4): they are never name
     * candidates, yet sit within edit distance 2 of short names ("hey"↔"ivy").
     * Exact names and aliases are matched before this gate and stay unaffected.
     */
    private static final Set<String> NON_NAME_WORDS = Set.of(
            "hey", "hi", "hello", "oh", "ah", "eh", "er", "um", "hm", "hmm", "well",
            "ok", "okay", "so", "yes", "yeah", "no", "nope", "please", "sorry", "yo",
            "oi", "psst", "look", "listen", "here", "there", "who", "what", "why",
            "how", "when", "where", "again", "maybe", "then", "come", "over");

    /** Hand-curated short forms & typical Whisper mishearings for the 48 configured bot names. */
    private static final Map<String, List<String>> ALIASES = new HashMap<>();

    static {
        alias("Arthur", "art", "artie", "arther");
        alias("Clara", "claire", "clare", "clarra");
        alias("Edith", "edie", "edy", "edyth");
        alias("Franklin", "frank", "frankie", "franklyn");
        alias("Georgie", "george", "georg", "geordie", "georgy");
        alias("Harold", "harry", "harolt", "harrold");
        alias("Ivy", "ivey", "ivy");
        alias("Jack", "jac", "jackie", "jak");
        alias("Katherine", "kate", "kathy", "catherine", "kath", "kathryn");
        alias("Lionel", "lyonel", "lion", "lionell");
        alias("Mabel", "mable", "mabell");
        alias("Nathaniel", "nathan", "nat", "nate", "nathanial");
        alias("Ottoline", "otto", "ottie", "ottilia", "otto line", "ottoline");
        alias("Percival", "percy", "persival", "percivel");
        alias("Quinn", "quin", "queen", "quinn");
        alias("Rosalind", "roz", "ros", "rozalind", "rosalyn");
        alias("Silas", "silus", "sylas", "silus");
        alias("Theodore", "theo", "ted", "theodor", "thedore");
        alias("Ursula", "erula", "ursala", "ursulla");
        alias("Vivian", "viv", "vivi", "vivien", "vivienne");
        alias("Walter", "walt", "walther", "wolter");
        alias("Xiomara", "simona", "ziomara", "zee", "xiomarra");
        alias("Yusuf", "yusef", "yousuf", "joseph", "yussuf");
        alias("Zelda", "zeldy", "selda", "zellda");
        alias("Alfred", "alf", "alfredo", "alfread");
        alias("Beatrice", "bea", "beatrix", "beatris", "beatrice");
        alias("Cecil", "sesil", "cecyl", "sisil");
        alias("Dorothy", "dot", "dottie", "dorthy", "dorothea");
        alias("Ernest", "ernie", "earnest", "ernst");
        alias("Florence", "flo", "florie", "florens", "florenz");
        alias("Gustav", "gustaf", "gus", "gustave");
        alias("Hazel", "haze", "hazle", "hazell");
        alias("Ignatius", "iggy", "ignatious", "ignatz");
        alias("June", "junie", "joon", "june");
        alias("Kenneth", "ken", "kenny", "kennet", "kennith");
        alias("Lottie", "lottie", "charlotte");
        alias("Montgomery", "monty", "montgomry", "montgomerie");
        alias("Nellie", "nell", "nelly", "nelley");
        alias("Otis", "odis", "otter", "oatis", "ottis");
        alias("Pearl", "perle", "purl", "pearl");
        alias("Rufus", "roofus", "rufas", "rufus");
        alias("Susanna", "sue", "susan", "suzanne", "susana");
        alias("Tommy", "tom", "thomas", "tommie", "tomi");
        alias("Wilhelmina", "wilma", "mina", "willa", "wilhemina", "wilhelmena");
        alias("Agatha", "aggie", "agata", "agitha");
        alias("Boris", "morris", "doris", "borris", "boris");
        alias("Cornelius", "cory", "neil", "cornelious", "cornell");
        alias("Delia", "dahlia", "deelia", "deliah");
    }

    private NameResolver() {}

    private static void alias(String canonical, String... variants) {
        ALIASES.put(canonical.toLowerCase(Locale.ROOT), List.of(variants));
    }

    // ------------------------------------------------------------------ public API

    /** Resolve a transcript spoken by {@code speaker} against the living roster of its world. */
    public static Resolved resolve(ServerPlayerEntity speaker, String transcript) {
        return resolve(speaker, transcript, false);
    }

    /**
     * Resolve a transcript. {@code fromBotUtterance} marks lines produced by a bot
     * (A.7) — those still resolve names, they simply cannot address a human directly
     * through the player-facing prompt path.
     */
    public static Resolved resolve(ServerPlayerEntity speaker, String transcript, boolean fromBotUtterance) {
        if (speaker == null || transcript == null) return ambient(List.of());
        MinecraftServer server = speaker.getServer();
        if (server == null) return ambient(List.of());

        List<ServerPlayerEntity> roster = new ArrayList<>();
        for (ServerPlayerEntity p : speaker.getServerWorld().getPlayers()) {
            if (p.isAlive() && !p.isSpectator()) roster.add(p);
        }
        if (roster.isEmpty()) return ambient(List.of());

        List<String> tokens = normalizeTokens(transcript);
        if (tokens.isEmpty()) return ambient(List.of());

        Map<String, ServerPlayerEntity> byLowerName = new LinkedHashMap<>();
        for (ServerPlayerEntity p : roster) {
            String n = p.getName().getString().toLowerCase(Locale.ROOT);
            if (!n.isEmpty()) byLowerName.putIfAbsent(n, p);
        }

        Map<String, ServerPlayerEntity> aliasMap = buildAliasMap(byLowerName);

        Set<ServerPlayerEntity> mentioned = new LinkedHashSet<>();
        Map<java.util.UUID, Integer> firstMatchIndex = new HashMap<>();
        Set<Integer> claimedTokenIndexes = new java.util.HashSet<>();
        List<String> nearMissTokens = new ArrayList<>();

        for (int i = 0; i < tokens.size(); i++) {
            if (claimedTokenIndexes.contains(i)) continue;
            String token = tokens.get(i);
            String bigram = i + 1 < tokens.size() ? token + " " + tokens.get(i + 1) : null;

            // 1+2. exact full name — token, then bigram.
            ServerPlayerEntity hit = null;
            int span = 1;
            if (byLowerName.containsKey(token)) {
                hit = byLowerName.get(token);
            } else if (bigram != null && byLowerName.containsKey(bigram)) {
                hit = byLowerName.get(bigram);
                span = 2;
            }
            // 4. alias / mishearing table (token before bigram so "otto" wins over "otto line").
            if (hit == null && aliasMap.containsKey(token)) {
                hit = aliasMap.get(token);
            } else if (hit == null && bigram != null && aliasMap.containsKey(bigram)) {
                hit = aliasMap.get(bigram);
                span = 2;
            }
            // Common speech words never take part in prefix/fuzzy matching — otherwise
            // "hey" (dist 2 from "Ivy") would pollute the unresolved-name telemetry.
            // Exact names and aliases still win above regardless.
            boolean nonNameWord = NON_NAME_WORDS.contains(token);

            // 3. unambiguous prefix (≥3 chars).
            if (hit == null && !nonNameWord && token.length() >= 3) {
                List<ServerPlayerEntity> prefixHits = new ArrayList<>();
                for (Map.Entry<String, ServerPlayerEntity> e : byLowerName.entrySet()) {
                    if (e.getKey().startsWith(token) && !prefixHits.contains(e.getValue())) {
                        prefixHits.add(e.getValue());
                    }
                }
                hit = pickContextual(speaker, prefixHits);
            }
            // 5. fuzzy with margin rule; near-miss telemetry otherwise.
            if (hit == null && !nonNameWord) {
                String bestToken = null;
                int bestDist = Integer.MAX_VALUE;
                int secondDist = Integer.MAX_VALUE;
                for (String name : byLowerName.keySet()) {
                    int d = levenshtein(token, name);
                    if (d < bestDist) {
                        secondDist = bestDist;
                        bestDist = d;
                        bestToken = name;
                    } else if (d < secondDist) {
                        secondDist = d;
                    }
                }
                int cfg = Math.max(1, BotConfig.get().speechNameFuzziness);
                int allowed = Math.max(1, Math.min(cfg, Math.max(1, token.length() / 4)));
                if (bestToken != null && bestDist <= allowed && (bestDist == 0 || secondDist - bestDist >= 2)) {
                    hit = byLowerName.get(bestToken);
                } else if (bestToken != null && bestDist <= allowed) {
                    // Try contextual facing boost on tied/close fuzzy candidates before giving up
                    List<ServerPlayerEntity> closeCandidates = new ArrayList<>();
                    for (Map.Entry<String, ServerPlayerEntity> e : byLowerName.entrySet()) {
                        if (levenshtein(token, e.getKey()) <= bestDist + 1 && !closeCandidates.contains(e.getValue())) {
                            closeCandidates.add(e.getValue());
                        }
                    }
                    hit = pickContextual(speaker, closeCandidates);
                    if (hit == null) nearMissTokens.add(token);
                } else if (bestToken != null && bestDist <= 2) {
                    nearMissTokens.add(token);
                }
            }
            if (hit != null) {
                mentioned.add(hit);
                firstMatchIndex.putIfAbsent(hit.getUuid(), i);
                claimedTokenIndexes.add(i);
                if (span == 2) claimedTokenIndexes.add(i + 1);
            }
        }

        // Contextual boost for weak (prefix/fuzzy) matches that ended on >1 candidate is
        // already handled inside pickContextual; nothing left to do here.

        if (mentioned.isEmpty()) {
            if (hasGroupKeyword(tokens)) {
                return new Resolved(Mode.GROUP, null, List.of(), nearMissTokens);
            }
            return new Resolved(Mode.AMBIENT, null, List.of(), nearMissTokens);
        }

        // A.2: a resolved name is only an ADDRESS when the transcript is actually aimed
        // at it; otherwise it is a mention (witness summons, A.8).
        ServerPlayerEntity addressed = null;
        int addressedIdx = Integer.MAX_VALUE;
        if (!fromBotUtterance) {
            for (ServerPlayerEntity m : mentioned) {
                int idx = firstMatchIndex.getOrDefault(m.getUuid(), Integer.MAX_VALUE);
                if (isAddressForm(transcript, tokens, idx)) {
                    addressed = m;
                    addressedIdx = idx;
                    break;
                }
            }
        }

        if (addressed == null) {
            boolean group = hasGroupKeyword(tokens);
            return new Resolved(group ? Mode.GROUP : Mode.AMBIENT, null, List.copyOf(mentioned), nearMissTokens);
        }

        if (mentioned.size() > 1) {
            // Only treat as GROUP when a group keyword is present OR a second person is co-addressed at the front
            // ("Boris and Vivian, listen"). "Boris, shoot Clara!" / "Boris, did you see Clara?" stay Mode.DIRECT!
            boolean coAddressed = false;
            for (ServerPlayerEntity m : mentioned) {
                if (m.getUuid().equals(addressed.getUuid())) continue;
                int otherIdx = firstMatchIndex.getOrDefault(m.getUuid(), Integer.MAX_VALUE);
                if (otherIdx == addressedIdx + 2
                        && addressedIdx + 1 < tokens.size()
                        && ("and".equals(tokens.get(addressedIdx + 1)) || "or".equals(tokens.get(addressedIdx + 1)))) {
                    coAddressed = true;
                    break;
                }
            }
            if (hasGroupKeyword(tokens) || coAddressed) {
                return new Resolved(Mode.GROUP, addressed, List.copyOf(mentioned), nearMissTokens);
            }
        }
        return new Resolved(Mode.DIRECT, addressed, List.copyOf(mentioned), nearMissTokens);
    }

    public static boolean hasGroupKeyword(List<String> tokens) {
        String joined = " " + String.join(" ", tokens) + " ";
        for (String phrase : GROUP_PHRASES) {
            if (joined.contains(" " + phrase + " ")) return true;
        }
        return false;
    }

    /** Normalize a transcript into lowercase, punctuation-free tokens (diacritics stripped). */
    public static List<String> normalizeTokens(String transcript) {
        if (transcript == null) return List.of();
        String s = Normalizer.normalize(transcript, Normalizer.Form.NFKD)
                .replaceAll("\\p{M}+", "")
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9 ]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (s.isEmpty()) return List.of();
        return List.of(s.split(" "));
    }

    // ------------------------------------------------------------------ internals

    private static Resolved ambient(List<ServerPlayerEntity> mentioned) {
        return new Resolved(Mode.AMBIENT, null, mentioned, List.of());
    }

    private static Map<String, ServerPlayerEntity> buildAliasMap(Map<String, ServerPlayerEntity> byLowerName) {
        Map<String, ServerPlayerEntity> map = new HashMap<>();
        for (Map.Entry<String, List<String>> e : ALIASES.entrySet()) {
            ServerPlayerEntity target = byLowerName.get(e.getKey());
            if (target == null) continue;
            for (String alias : e.getValue()) {
                map.putIfAbsent(alias.toLowerCase(Locale.ROOT), target);
            }
        }
        // Player-supplied overrides: {"Vivian": ["viv", "vivi"]}
        Map<String, List<String>> overrides = BotConfig.get().speechNameAliases;
        if (overrides != null) {
            for (Map.Entry<String, List<String>> e : overrides.entrySet()) {
                ServerPlayerEntity target = byLowerName.get(e.getKey().toLowerCase(Locale.ROOT));
                if (target == null || e.getValue() == null) continue;
                for (String alias : e.getValue()) {
                    if (alias != null && !alias.isBlank()) {
                        map.put(alias.toLowerCase(Locale.ROOT), target);
                    }
                }
            }
        }
        return map;
    }

    /**
     * Address-form test (A.2): the name's matched token stands at the front of the
     * transcript, directly after a greeting prefix, or as a stand-alone call
     * ("Boris!"). "Where is Boris?" is a mention, not an address.
     */
    private static boolean isAddressForm(String rawTranscript, List<String> tokens, int matchIndex) {
        if (matchIndex == Integer.MAX_VALUE || tokens.isEmpty()) return false;
        if (tokens.size() == 1) return true;                 // stand-alone call: "Boris!"
        if (matchIndex == 0) return true;                    // "Boris, where were you?"
        // after one greeting prefix: "hey Boris, ..." / "hi Vivian"
        if (matchIndex == 1 && ADDRESS_PREFIXES.contains(tokens.get(0))) return true;
        // trailing vocative after a comma: "Where were you, Boris?" / "Did you hear that, Clara!"
        if (matchIndex == tokens.size() - 1 && rawTranscript != null) {
            int lastComma = rawTranscript.lastIndexOf(',');
            if (lastComma >= 0) {
                String tail = rawTranscript.substring(lastComma + 1).replaceAll("[^a-zA-Z0-9 ]", "").trim();
                if (!tail.isEmpty() && tail.split("\s+").length <= 2) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Of several weak candidates, the one within 4 blocks facing the speaker wins (A.1.6). */
    private static ServerPlayerEntity pickContextual(ServerPlayerEntity speaker, List<ServerPlayerEntity> candidates) {
        if (candidates.isEmpty()) return null;
        if (candidates.size() == 1) return candidates.get(0);
        ServerPlayerEntity facing = null;
        int facingCount = 0;
        for (ServerPlayerEntity c : candidates) {
            if (c.squaredDistanceTo(speaker) <= 4.0 * 4.0 && faces(c, speaker.getEyePos())) {
                facing = c;
                facingCount++;
            }
        }
        return facingCount == 1 ? facing : null;
    }

    private static boolean faces(ServerPlayerEntity observer, Vec3d target) {
        Vec3d eye = observer.getEyePos();
        double dx = target.x - eye.x;
        double dz = target.z - eye.z;
        if (dx * dx + dz * dz < 0.25) return true;
        float targetYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float delta = Math.abs(MathHelper.wrapDegrees(targetYaw - observer.getHeadYaw()));
        return delta <= 65.0f;
    }

    private static int levenshtein(String a, String b) {
        int[] prev = new int[b.length() + 1];
        int[] cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= b.length(); j++) {
                int cost = ca == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = cur;
            cur = tmp;
        }
        return prev[b.length()];
    }
}
