package redero.wathebots.bot;

import java.util.Locale;
import java.util.Random;

/**
 * Randomized, seeded personality traits + one discrete quirk per bot.
 * All traits are in {@code [0, 1]}.
 */
public class BotPersonality {
    public enum Quirk {
        /** Flees much farther from threats */
        RUNNER,
        /** Longer reaction delays */
        SLOW,
        /** Follows and peeks at bodies/players eagerly */
        NOSY,
        /** Rarely panics or flees far */
        CALM,
        /** Better aim and faster reaction times */
        SHARP,
        /** Easier to sway into false accusations */
        PARANOID
    }

    public enum GaitStyle {
        DIRECT,
        STRAFE_CASUAL,
        SWAYING
    }

    public final float aggression;
    public final float caution;
    public final float curiosity;
    public final float skill;
    public final float steadiness;
    public final float socialness;
    /** Willingness (as killer) to risk a 1-witness kill and try to frame the witness. */
    public final float crazy;
    public final Quirk quirk;
    public final GaitStyle gait;

    public BotPersonality(Random random) {
        this.aggression = 0.15f + random.nextFloat() * 0.80f;
        this.caution = 0.15f + random.nextFloat() * 0.80f;
        this.curiosity = 0.15f + random.nextFloat() * 0.80f;
        this.skill = 0.25f + random.nextFloat() * 0.70f;
        this.steadiness = 0.20f + random.nextFloat() * 0.75f;
        this.socialness = 0.15f + random.nextFloat() * 0.80f;
        // Most killers stay cautious; a minority are reckless enough to kill with 1 witness
        this.crazy = random.nextFloat() * random.nextFloat();
        Quirk[] quirks = Quirk.values();
        this.quirk = quirks[random.nextInt(quirks.length)];
        GaitStyle[] gaits = GaitStyle.values();
        this.gait = gaits[random.nextInt(gaits.length)];
    }

    public float hitChance() {
        float base = 0.45f + skill * 0.50f;
        if (quirk == Quirk.SHARP) base += 0.10f;
        if (quirk == Quirk.SLOW) base -= 0.08f;
        return Math.min(0.95f, Math.max(0.25f, base));
    }

    public int reactionDelayTicks(Random random, int minTicks, int maxTicks) {
        float slowness = 1.0f - skill * 0.6f;
        if (quirk == Quirk.SLOW) slowness += 0.45f;
        if (quirk == Quirk.SHARP) slowness -= 0.25f;
        slowness = Math.max(0.35f, Math.min(1.6f, slowness));
        int span = Math.max(1, maxTicks - minTicks);
        return Math.round((minTicks + random.nextInt(span)) * slowness);
    }

    public boolean willingToRiskOneWitness(Random random) {
        // Requires a decent crazy trait, and even then only happens sometimes
        if (crazy < 0.35f) return false;
        return random.nextFloat() < (crazy * 0.65f);
    }

    public String summary() {
        return String.format(Locale.ROOT,
                "quirk=%s gait=%s agg=%.2f cau=%.2f cur=%.2f skl=%.2f std=%.2f soc=%.2f crz=%.2f",
                quirk, gait, aggression, caution, curiosity, skill, steadiness, socialness, crazy);
    }

    /** P5c: casual, everyday personality vibe tags for LLM prompts (never raw float dumps). */
    public String naturalTraits() {
        java.util.List<String> traits = new java.util.ArrayList<>(4);
        traits.add(caution >= 0.65f ? "careful" : (caution <= 0.35f ? "reckless" : "chill"));
        traits.add(curiosity >= 0.65f ? "curious" : (curiosity <= 0.35f ? "zoned out" : "easygoing"));
        traits.add(socialness >= 0.65f ? "chatty" : (socialness <= 0.35f ? "quiet" : "friendly"));
        switch (quirk) {
            case PARANOID -> traits.add("a bit jumpy");
            case NOSY -> traits.add("nosy");
            case RUNNER -> traits.add("easily spooked");
            case SLOW -> traits.add("super laid-back");
            case SHARP -> traits.add("straightforward");
            case CALM -> traits.add("jokey and relaxed");
        }
        return String.join(", ", traits);
    }
}
