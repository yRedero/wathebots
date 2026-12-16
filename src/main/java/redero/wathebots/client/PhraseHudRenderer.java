package redero.wathebots.client;

import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.font.TextRenderer;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.render.RenderTickCounter;
import net.minecraft.text.MutableText;
import net.minecraft.text.Text;
import net.minecraft.util.Formatting;
import net.minecraft.util.math.MathHelper;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Iterator;
import java.util.List;

/**
 * Phrase-by-phrase speech HUD and live STT status badge rendered centered above the bottom band.
 *
 * <p>P5B3 F7/Item 1 upgrades:
 * <ul>
 *   <li>Renders at {@code z = +350} so stacked transcripts and STT feedback stay cleanly visible
 *       above Minecraft's chat overlay and live WATHE round overlays (where normal players have
 *       no chat access and vanilla hotbar/actionbar are hidden).</li>
 *   <li>Includes a dedicated STT status line ({@code ● Listening [▮▮▮▯▯] (SVC)}, {@code … Transcribing…},
 *       and explicit Whisper/mic errors) directly inside the HUD rather than relying on the hidden
 *       vanilla actionbar.</li>
 *   <li>Defaults to showing the player's own STT transcripts ({@code phraseHudShowBots = false});
 *       bot speech can be enabled in {@code config/wathebots-client.json}.</li>
 * </ul>
 */
public final class PhraseHudRenderer {
    private static final long PHRASE_STAGGER_MS = 800L;
    private static final long LINE_LIFETIME_MS = 4000L;
    private static final long FADE_DURATION_MS = 900L;
    private static final int MAX_CHUNK_CHARS = 48;
    private static final int LINE_HEIGHT = 13;
    /**
     * MC 1.21.1's {@code InGameHud} {@code LayeredDrawer} steps Z by +200 per layer (placing
     * {@code ChatHud} around z = +600..+1400 and writing chat background boxes to the depth buffer),
     * then pops back to z = 0 before {@code HudRenderCallback} runs. Translating to +3500 keeps the
     * phrase overlay strictly in front of ChatHud (avoiding depth-test vanishing where chat sits)
     * while staying well inside MC's [-21000, -1000] GUI depth frustum (-11000 + 3500 = -7500).
     */
    private static final float HUD_Z_OFFSET = 3500.0f;

    private record QueuedPhrase(String speaker, String phrase, Formatting speakerColor, long releaseAtMs) {}
    private record ActiveLine(String speaker, String phrase, Formatting speakerColor, long shownAtMs) {}

    private static final Object LOCK = new Object();
    private static final Deque<QueuedPhrase> PENDING = new ArrayDeque<>();
    private static final List<ActiveLine> ACTIVE = new ArrayList<>();
    private static long nextAvailableDropMs = 0L;

    /** Dedicated live STT status badge (mic meter / transcribing / errors), independent of vanilla actionbar. */
    private static Text sttStatusText;
    private static long sttStatusExpiresAtMs = 0L;

    private PhraseHudRenderer() {}

    public static void init() {
        HudRenderCallback.EVENT.register(PhraseHudRenderer::render);
    }

    /** Update the live STT status badge rendered just beneath the phrase stack. */
    public static void setSttStatus(Text status, long ttlMs) {
        if (status == null || ttlMs <= 0L) {
            clearSttStatus();
            return;
        }
        long expires = System.currentTimeMillis() + ttlMs;
        synchronized (LOCK) {
            sttStatusText = status;
            sttStatusExpiresAtMs = expires;
        }
    }

    public static void clearSttStatus() {
        synchronized (LOCK) {
            sttStatusText = null;
            sttStatusExpiresAtMs = 0L;
        }
    }

    /** Push the local player's recognized STT transcript into the phrase HUD. */
    public static void pushPlayerTranscript(String text, boolean isWhisper) {
        if (!ClientVoiceConfig.get().showPhraseHud) return;
        if (text == null || text.isBlank()) return;
        String label = isWhisper ? "You (whisper)" : "You";
        Formatting color = isWhisper ? Formatting.AQUA : Formatting.GREEN;
        enqueuePhrases(label, text, color);
    }

    /** Push a nearby bot utterance into the phrase HUD when {@code phraseHudShowBots} is enabled. */
    public static void pushBotUtterance(String speaker, String text, String tone) {
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.showPhraseHud || !cfg.phraseHudShowBots) return;
        if (text == null || text.isBlank()) return;
        enqueuePhrases(speaker == null ? "Passenger" : speaker, text, colorForTone(tone));
    }

    /**
     * Deterministic client-side test harness for {@code /wathebots hudtest} and {@code /wbhudtest}
     * (bypasses {@code phraseHudShowBots} so autoshot can verify mixed tones, stacking, and STT badge).
     */
    public static void runHudTest() {
        synchronized (LOCK) {
            PENDING.clear();
            ACTIVE.clear();
            nextAvailableDropMs = 0L;
        }
        enqueuePhrases("You", "Boris, did you see Clara near the bar car? She looked nervous.", Formatting.GREEN);
        enqueuePhrases("Boris", "Wait a second! I saw her slipping out the side door.", colorForTone("alert"));
        enqueuePhrases("Clara", "That's ridiculous! I was pouring a drink the whole time.", colorForTone("accusation"));
        setSttStatus(Text.literal("\u25CF ").formatted(Formatting.GREEN)
                .append(Text.literal("SVC Mic Ready (:8178)").formatted(Formatting.WHITE)), 4500L);
    }

    public static void clear() {
        synchronized (LOCK) {
            PENDING.clear();
            ACTIVE.clear();
            nextAvailableDropMs = 0L;
            sttStatusText = null;
            sttStatusExpiresAtMs = 0L;
        }
    }

    /** Shared tone→color mapping matching {@link WatheBotsClient}. */
    public static Formatting colorForTone(String tone) {
        return switch (tone == null ? "" : tone) {
            case "scream" -> Formatting.RED;
            case "accusation", "gaslight" -> Formatting.GOLD;
            case "alert" -> Formatting.YELLOW;
            case "curious" -> Formatting.AQUA;
            default -> Formatting.GRAY;
        };
    }

    private static void enqueuePhrases(String speaker, String text, Formatting speakerColor) {
        List<String> chunks = splitPhrases(text);
        if (chunks.isEmpty()) return;
        long now = System.currentTimeMillis();
        synchronized (LOCK) {
            long base = Math.max(now, nextAvailableDropMs);
            for (int i = 0; i < chunks.size(); i++) {
                long dropAt = base + (long) i * PHRASE_STAGGER_MS;
                PENDING.addLast(new QueuedPhrase(speaker, chunks.get(i), speakerColor, dropAt));
            }
            nextAvailableDropMs = base + (long) chunks.size() * PHRASE_STAGGER_MS;
        }
    }

    /** Advance pending staggered phrases into the visible stack and expire faded lines. */
    public static void tick(MinecraftClient client) {
        if (client == null || client.world == null) {
            clear();
            return;
        }
        long now = System.currentTimeMillis();
        int maxLines = Math.max(1, ClientVoiceConfig.get().phraseHudMaxLines);
        synchronized (LOCK) {
            while (!PENDING.isEmpty() && PENDING.peekFirst().releaseAtMs <= now) {
                QueuedPhrase q = PENDING.pollFirst();
                ACTIVE.add(new ActiveLine(q.speaker, q.phrase, q.speakerColor, now));
                while (ACTIVE.size() > maxLines) {
                    ACTIVE.remove(0);
                }
            }
            Iterator<ActiveLine> it = ACTIVE.iterator();
            while (it.hasNext()) {
                if (now - it.next().shownAtMs >= LINE_LIFETIME_MS) {
                    it.remove();
                }
            }
            if (PENDING.isEmpty() && nextAvailableDropMs < now) {
                nextAvailableDropMs = now;
            }
            if (sttStatusText != null && now >= sttStatusExpiresAtMs) {
                sttStatusText = null;
                sttStatusExpiresAtMs = 0L;
            }
        }
    }

    private static void render(DrawContext context, RenderTickCounter tickCounter) {
        MinecraftClient client = MinecraftClient.getInstance();
        if (client == null || client.player == null || client.options.hudHidden) return;
        ClientVoiceConfig cfg = ClientVoiceConfig.get();
        if (!cfg.showPhraseHud && !cfg.showSttFeedback) return;

        long now = System.currentTimeMillis();
        List<ActiveLine> snapshot;
        Text statusSnapshot;
        long statusRemaining;
        synchronized (LOCK) {
            snapshot = cfg.showPhraseHud && !ACTIVE.isEmpty() ? new ArrayList<>(ACTIVE) : List.of();
            if (cfg.showSttFeedback && sttStatusText != null && now < sttStatusExpiresAtMs) {
                statusSnapshot = sttStatusText;
                statusRemaining = sttStatusExpiresAtMs - now;
            } else {
                statusSnapshot = null;
                statusRemaining = 0L;
            }
        }
        if (snapshot.isEmpty() && statusSnapshot == null) return;

        TextRenderer tr = client.textRenderer;
        int screenW = context.getScaledWindowWidth();
        int screenH = context.getScaledWindowHeight();
        // Centered above the hotbar band; rendered at z=+3500 (+3501 text) so ChatHud's depth buffer never clips it.
        int bottomY = screenH - 64;

        context.getMatrices().push();
        context.getMatrices().translate(0.0f, 0.0f, HUD_Z_OFFSET);
        try {
            int count = snapshot.size();
            for (int i = 0; i < count; i++) {
                ActiveLine line = snapshot.get(i);
                long age = now - line.shownAtMs;
                if (age >= LINE_LIFETIME_MS) continue;

                float alphaFrac = 1.0f;
                long remaining = LINE_LIFETIME_MS - age;
                if (remaining < FADE_DURATION_MS) {
                    alphaFrac = Math.max(0.0f, remaining / (float) FADE_DURATION_MS);
                } else if (age < 140L) {
                    alphaFrac = Math.min(1.0f, age / 140.0f);
                }
                int alpha = MathHelper.clamp((int) (alphaFrac * 255.0f), 4, 255);
                if (alpha <= 4) continue;

                MutableText formatted = Text.literal("[")
                        .formatted(Formatting.DARK_GRAY)
                        .append(Text.literal(line.speaker).formatted(line.speakerColor))
                        .append(Text.literal("] ").formatted(Formatting.DARK_GRAY))
                        .append(Text.literal(line.phrase).formatted(Formatting.WHITE));

                int width = tr.getWidth(formatted);
                int x = (screenW - width) / 2;
                // Oldest on top (i = 0), newest closest to the bottom band (i = count - 1)
                int y = bottomY - (count - 1 - i) * LINE_HEIGHT;

                drawBackdrop(context, x - 5, y - 2, x + width + 5, y + 10, alphaFrac);
                int color = (alpha << 24) | 0xFFFFFF;
                context.getMatrices().push();
                context.getMatrices().translate(0.0f, 0.0f, 1.0f);
                context.drawTextWithShadow(tr, formatted, x, y, color);
                context.getMatrices().pop();
            }

            if (statusSnapshot != null) {
                float sAlphaFrac = statusRemaining < 350L
                        ? Math.max(0.0f, statusRemaining / 350.0f)
                        : 1.0f;
                int sAlpha = MathHelper.clamp((int) (sAlphaFrac * 255.0f), 4, 255);
                if (sAlpha > 4) {
                    int sw = tr.getWidth(statusSnapshot);
                    int sx = (screenW - sw) / 2;
                    int sy = screenH - 46;
                    drawBackdrop(context, sx - 5, sy - 2, sx + sw + 5, sy + 10, sAlphaFrac);
                    context.getMatrices().push();
                    context.getMatrices().translate(0.0f, 0.0f, 1.0f);
                    context.drawTextWithShadow(tr, statusSnapshot, sx, sy, (sAlpha << 24) | 0xFFFFFF);
                    context.getMatrices().pop();
                }
            }
        } finally {
            context.getMatrices().pop();
        }
    }

    private static void drawBackdrop(DrawContext context, int x1, int y1, int x2, int y2, float alphaFrac) {
        int bgAlpha = MathHelper.clamp((int) (alphaFrac * 172.0f), 0, 172);
        if (bgAlpha > 0) {
            context.fill(x1, y1, x2, y2, (bgAlpha << 24) | 0x090A0D);
        }
        int borderAlpha = MathHelper.clamp((int) (alphaFrac * 70.0f), 0, 70);
        if (borderAlpha > 0) {
            int border = (borderAlpha << 24) | 0xD8DCE6;
            context.fill(x1, y1, x2, y1 + 1, border);
            context.fill(x1, y2 - 1, x2, y2, border);
        }
    }

    /** Split text on sentence punctuation (.!?…) and word-wrap chunks exceeding {@value #MAX_CHUNK_CHARS} chars. */
    static List<String> splitPhrases(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        String cleaned = raw.replace('\n', ' ').replace('\r', ' ').replaceAll("\\s+", " ").trim();
        if (cleaned.isEmpty()) return out;

        List<String> sentences = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            cur.append(c);
            boolean boundary = (c == '.' || c == '!' || c == '?' || c == '…');
            if (boundary) {
                while (i + 1 < cleaned.length()) {
                    char next = cleaned.charAt(i + 1);
                    if (next == '.' || next == '!' || next == '?' || next == '…') {
                        cur.append(next);
                        i++;
                    } else {
                        break;
                    }
                }
                String s = cur.toString().trim();
                if (!s.isEmpty()) sentences.add(s);
                cur.setLength(0);
            }
        }
        String tail = cur.toString().trim();
        if (!tail.isEmpty()) sentences.add(tail);

        for (String sentence : sentences) {
            if (sentence.length() <= MAX_CHUNK_CHARS) {
                out.add(sentence);
                continue;
            }
            String[] words = sentence.split(" ");
            StringBuilder chunk = new StringBuilder();
            for (String w : words) {
                if (chunk.length() > 0 && chunk.length() + 1 + w.length() > MAX_CHUNK_CHARS) {
                    out.add(chunk.toString());
                    chunk.setLength(0);
                }
                if (chunk.length() > 0) chunk.append(' ');
                chunk.append(w);
            }
            if (chunk.length() > 0) out.add(chunk.toString());
        }
        return out;
    }
}
