package redero.wathebots.speech;

import redero.wathebots.bot.BotController;
import redero.wathebots.bot.BotPersonality;
import redero.wathebots.config.BotConfig;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * P5a Lane-S phrase bank (spec B.2 / implementation guide P5a.1): procedural,
 * personality-flavored lines that let the train talk <em>without any LLM client
 * online</em>. Keyed by {@code (lang, eventKey)} with optional quirk/tone tags
 * per line, weighted random selection and anti-repeat memory.
 *
 * <p><b>Per-language from day one:</b> the bank is a {@code Map<lang, Map<key, lines>>};
 * {@code "en"} is populated now and unknown languages fall back to {@code "en"}
 * (review Q2 — German content deferred post-playtest, structure ready).
 *
 * <p><b>Anti-repeat:</b> the last {@value #ANTI_REPEAT_PER_KEY} lines per
 * (speaker, key) plus a global net of the last {@value #GLOBAL_RECENT} lines
 * spoken by <em>anyone</em> are excluded while fresh alternatives exist — two
 * bots never open with the same line in the same minute.
 *
 * <p>Lines may contain {@code {subject}} (suspect name, sound reason, ...) and
 * {@code {area}} (fallback {@code "around here"} when blank).
 */
public final class PhraseBank {
    /** One bank line: text, relative weight, optional quirk restriction, optional tone tag. */
    public record Entry(String text, int weight, BotPersonality.Quirk quirk, String tone) {
        public Entry(String text, int weight) { this(text, weight, null, null); }
        public Entry(String text, int weight, BotPersonality.Quirk quirk) { this(text, weight, quirk, null); }
    }

    private static final Map<String, Map<String, List<Entry>>> BANKS = new HashMap<>();
    private static final String FALLBACK_LANG = "en";
    private static final int ANTI_REPEAT_PER_KEY = 3;
    private static final int GLOBAL_RECENT = 16;

    /** Per (speaker, eventKey) recent lines. */
    private static final Map<UUID, Map<String, Deque<String>>> RECENT = new ConcurrentHashMap<>();
    /** Cross-speaker recent lines so no two bots repeat each other. */
    private static final Deque<String> GLOBAL_LINES = new ArrayDeque<>();

    private static void put(String key, Entry... entries) {
        BANKS.computeIfAbsent(FALLBACK_LANG, k -> new HashMap<>()).put(key, List.of(entries));
    }

    /** Language-specific population (future {@code de} bank drops in here). */
    private static void putLang(String lang, String key, Entry... entries) {
        BANKS.computeIfAbsent(lang, k -> new HashMap<>()).put(key, List.of(entries));
    }

    private PhraseBank() {}

    static {
        // ---------------------------------------------------------------- small talk (seated/idle)

        put("SMALL_TALK_VOUCHED",
                new Entry("We're both still here. That counts for something.", 3),
                new Entry("Stay close. Whoever gets restless first draws attention.", 2),
                new Entry("You kept your cool back there. I noticed.", 2),
                new Entry("If this goes sideways, we stick together. Deal?", 2),
                new Entry("Good. Two sane people in one car is a miracle.", 2),
                new Entry("I'd rather share a cabin with you than anyone else tonight.", 2),
                new Entry("You've stuck by me all round. That means something.", 2),
                new Entry("Between us, this bench is the safest square footage.", 2),
                new Entry("Whatever tonight brings, we've got each other's backs. Probably.", 2),
                new Entry("You noticed that too, didn't you. Good. Sanity in numbers.", 2));

        put("SMALL_TALK_SUSPECT",
                new Entry("You were near the cabins earlier, weren't you?", 2),
                new Entry("Don't wander off. It's how people end up missing.", 2),
                new Entry("You've been quiet. Quiet enough to be suspicious.", 2),
                new Entry("Whatever you're thinking, say it out loud. Easier that way.", 2),
                new Entry("Standing next to me keeps us both honest.", 2),
                new Entry("You look at everyone the same way. Take it easy.", 2),
                new Entry("Talk to me like I'm a person, not a suspect. Unless.", 2),
                new Entry("You keep circling back. Either I'm right or you're guilty.", 2),
                new Entry("Every alibi sounds the same once you've heard three.", 2),
                new Entry("If you've got nothing to lose, prove it with your eyes.", 2));

        put("SMALL_TALK_STRANGER",
                new Entry("Cold enough to keep a killer honest.", 3),
                new Entry("First time in a car like this for me. Still getting used to the creaking.", 2),
                new Entry("Do you know where the dining car ended up? I lose track of everything.", 2),
                new Entry("Nice weather for it. Shame about the company.", 2),
                new Entry("I've been sitting here so long the bench has my name on it.", 2),
                new Entry("Someone should check the cargo car. Someone always should.", 2),
                new Entry("New faces are either brave or somebody's next of kin.", 2),
                new Entry("I've memorized every creak. You'd think it would help.", 2),
                new Entry("Point a light somewhere useful and we're both richer.", 2),
                new Entry("Somewhere out that window, nobody suspects anybody. Jealous.", 2),
                new Entry("Everybody boards with a story. Half of them keep it.", 2),
                new Entry("This car creaks like it's confessing something.", 2),
                new Entry("You've got a look about you. Haven't decided which yet.", 2));

        // ---------------------------------------------------------------- persuasion & outside clues (P5B2)

        put("PERSUASION_AGREE_SHOOT",
                new Entry("Alright, I've seen enough. I'm going after {subject}.", 3, null, "alert"),
                new Entry("Fine — {subject} has been acting off anyway. Stand back.", 2, null, "alert"),
                new Entry("You're right. I'll handle {subject} myself.", 2, null, "alert"));

        put("PERSUASION_HESITATE_NEED_PROOF",
                new Entry("Slow down — I need real proof before I pull the trigger on {subject}.", 3, null, "curious"),
                new Entry("Hold on, why {subject}? Tell me what you actually saw.", 2, null, "curious"),
                new Entry("I'm not shooting {subject} on a hunch. Keep watching them.", 2, null, "curious"));

        put("PERSUASION_REFUSE_TRUST_TARGET",
                new Entry("No way — {subject} has been clean every time I saw them.", 3, null, "casual"),
                new Entry("Forget it, I trust {subject}. Pick another suspect.", 2, null, "casual"),
                new Entry("I'm not shooting {subject}, they've been fine all round.", 2, null, "casual"));

        put("PERSUASION_REFUSE_SUSPECT_SPEAKER",
                new Entry("I don't trust you enough to take orders right now.", 3, null, "alert"),
                new Entry("Nice try — I'm watching you more than {subject}.", 2, null, "alert"),
                new Entry("Back off. Why are you so eager for me to shoot {subject}?", 2, null, "alert"));

        put("PERSUASION_NO_GUN",
                new Entry("With what? I don't have a gun on me.", 3, null, "casual"),
                new Entry("I'm unarmed — find the vigilante if you think it's {subject}.", 2, null, "casual"),
                new Entry("Can't help you there, I'm not carrying anything.", 2, null, "casual"));

        put("SAW_OUTSIDE",
                new Entry("Hold on — {subject} was up on the roof!", 3, null, "accusation"),
                new Entry("Why is {subject} climbing outside the train?!", 3, null, "accusation"),
                new Entry("I just saw {subject} out on the exterior ledge!", 2, null, "alert"));

        put("SAW_PSYCHO",
                new Entry("Run! {subject} snapped — they've got a bat in {area}!", 3, null, "alert"),
                new Entry("{subject} went psycho in {area}! Somebody shoot them!", 3, null, "alert"),
                new Entry("Get back! {subject} is swinging a bat around {area}!", 2, null, "alert"));

        put("SELF_POISONED",
                new Entry("Wait — I feel sick! I think I got poisoned in {area}!", 3, null, "alert"),
                new Entry("Don't touch anything in {area}, I've been poisoned!", 3, null, "alert"),
                new Entry("Something in {area} was poisoned — help, I'm not gonna make it!", 2, null, "alert"),
                new Entry("Ugh... my head's spinning! Stay away from {area}, it's poisoned!", 2, null, "alert"));

        put("PLAYER_POISONED_REPLY",
                new Entry("Wait, {subject} is poisoned?! Nobody eat or drink in {area}!", 3, null, "alert"),
                new Entry("Poisoned?! Who was hanging around {area} just now?", 3, null, "alert"),
                new Entry("Hold on {subject} — what did you touch in {area}? Stay clear of the trays!", 2, null, "alert"),
                new Entry("Great, a poisoner... everyone stay away from {area}!", 2, null, "alert"));

        put("KILLER_POISON_DEFLECT",
                new Entry("Wait, really? You didn't touch anything in {area}, did you?", 3, null, "casual"),
                new Entry("Seriously, {subject}? I barely went near {area} all round.", 2, null, "casual"),
                new Entry("That's awful — hope it wasn't one of the drinks in {area}.", 2, null, "casual"));

        put("LOCATION_SELF",
                new Entry("I'm right here in {area}.", 3, null, "casual"),
                new Entry("Over in {area} right now — why, what's up?", 2, null, "casual"),
                new Entry("Just hanging around {area}.", 2, null, "casual"),
                new Entry("In {area} at the moment — keeping an eye out.", 2, null, "casual"));

        // ---------------------------------------------------------------- heard sounds (P2 reactions)

        put("HEARD_SOUND_LOUD",
                new Entry("That was close. Too close for an accident.", 3, null, "alert"),
                new Entry("Loud enough that everyone has opinions now.", 2),
                new Entry("Whatever that was, it meant something.", 2),
                new Entry("Metal, noise, intent. That wasn't the train.", 2, null, "alert"),
                new Entry("Everyone heard that. Nobody saw anything. Classic.", 2),
                new Entry("That came from inside the train. Remember that.", 2),
                new Entry("Hands where I can see them. Including mine.", 2, null, "alert"),
                new Entry("That noise had a direction. Follow it with your eyes.", 2, null, "alert"));

        put("HEARD_SOUND_SUBTLE",
                new Entry("Did the floor just shift? Trains do that. Probably.", 3),
                new Entry("Footsteps, maybe. Or my own nerves.", 2),
                new Entry("Small sound, wrong place. Noting it.", 2, null, "curious"),
                new Entry("Something brushed past in the dark. Probably nothing.", 2),
                new Entry("Hear that faint scrape? Yeah. Me too.", 2),
                new Entry("A door settling, I bet. I'd better believe it.", 2),
                new Entry("Quiet sounds travel. That's the trick of them.", 2),
                new Entry("The quiet ones are the ones worth checking twice.", 2));

        put("HEARD_CROWBAR",
                new Entry("That was a crowbar. Metal on metal.", 3),
                new Entry("Someone's jamming doors.", 3),
                new Entry("Crowbar work. That's no accident.", 2),
                new Entry("Was that a door settling? Trains do that.", 2, BotPersonality.Quirk.CALM),
                new Entry("Hear that? Sounded like the west corridor.", 2),
                new Entry("Someone's busy with a door over there.", 2),
                new Entry("Metal on metal again. Someone's practiced.", 2),
                new Entry("That's picking work. Someone's opening what shouldn't open.", 2));

        put("HEARD_FIRECRACKER",
                new Entry("Firecracker! Who wastes a firecracker now?", 3),
                new Entry("That pop came from the next car. A distraction, maybe.", 2),
                new Entry("Loud, pointless, deliberate. Classic.", 2),
                new Entry("Sounded close. Closer than I like.", 2, BotPersonality.Quirk.CALM),
                new Entry("Everyone heard that. Everyone. So nobody panics.", 2),
                new Entry("A firecracker. Cheap noise, expensive mistake.", 2));

        put("HEARD_KNIFE",
                new Entry("A stab. Close range. That was a knife.", 3),
                new Entry("Someone swung near me. I felt it.", 2),
                new Entry("That wet sound... that's a blade.", 2),
                new Entry("A knife. In this car. Right now.", 2),
                new Entry("Blades don't echo like that. That was close.", 2),
                new Entry("Someone up close and personal. Knife range.", 2));

        put("HEARD_GUNSHOT",
                new Entry("Gunshot! Someone fired a gun!", 3),
                new Entry("That echo — the gun went off somewhere in here.", 3),
                new Entry("Shots. We're sitting in a metal tube with a shooter.", 2),
                new Entry("Steady. Gunshots mean panic, not verdicts. Yet.", 2, BotPersonality.Quirk.CALM),
                new Entry("Powder smoke. I smell it or I imagine it.", 2));

        put("HEARD_SCREAM",
                new Entry("Someone screamed. That's a person in trouble.", 3),
                new Entry("That voice — I know that voice.", 2),
                new Entry("A scream that close means we should move.", 3),
                new Entry("Whoever that was, they weren't scared for nothing.", 2),
                new Entry("...was that a door?", 2, BotPersonality.Quirk.PARANOID),
                new Entry("Probably nothing. Trains echo.", 2, BotPersonality.Quirk.CALM),
                new Entry("Stay where you can see the corridor.", 2),
                new Entry("That scream had an ending in it. I hope.", 2),
                new Entry("People scream like that when they're alone. Or wanted to be.", 2),
                new Entry("Short scream, or the kind that trails off? Matters.", 2));

        put("HEARD_BODY",
                new Entry("Something thudded over there. Heavy.", 2),
                new Entry("That wasn't luggage hitting the floor.", 2),
                new Entry("Footsteps stopped dead right before that. Interesting.", 2),
                new Entry("Heavy drop. Luggage doesn't land like that.", 2));

        put("HEARD_GENERIC",
                new Entry("What was that?", 3),
                new Entry("Did you hear that too?", 2),
                new Entry("Sounded like it came from the next car.", 2),
                new Entry("The train is talking again.", 2),
                new Entry("My ears or the train? Hard to tell.", 2),
                new Entry("Nothing. Probably. Definitely probably.", 2),
                new Entry("Train talk. Doesn't always mean passenger talk.", 2));

        // ---------------------------------------------------------------- body discovery

        put("BODY_FOUND_FRESH",
                new Entry("Body! I found a body!", 3, null, "alert"),
                new Entry("Stop everyone — there's a corpse just ahead.", 3, null, "alert"),
                new Entry("Someone should look. No — everyone should look.", 2),
                new Entry("I was sure I'd walk past nothing all round. There it is.", 2),
                new Entry("Don't touch anything. Just... look.", 2),
                new Entry("This is how it starts. Everyone remembers who stood still.", 2),
                new Entry("Gather round. Whoever's fastest gets a look first.", 2, null, "curious"),
                new Entry("That's not sleep. That's a body. Say it with me.", 2, null, "alert"),
                new Entry("Eyes on the body, then on each other. That's the order.", 2, null, "alert"),
                new Entry("Wherever they fell is where this story starts.", 2));

        put("BODY_SKELETON",
                new Entry("Only an old skeleton. Still — someone left that door open.", 2),
                new Entry("A skeleton. False alarm, but a strange one.", 2),
                new Entry("Bones. At least it's an old story.", 2),
                new Entry("Old bones. The train kept secrets longer than we have.", 2));

        // ---------------------------------------------------------------- reports, frames & screams

        put("REPORT",
                new Entry("{subject}. I saw enough to say {subject}'s name.", 3),
                new Entry("I'm saying it plain: it was {subject}.", 3),
                new Entry("{subject} wouldn't meet my eye. That's how I know.", 2),
                new Entry("I'm not guessing. {subject}, and I'd stake the ride on it.", 2),
                new Entry("{subject} had the look. You know the look.", 2),
                new Entry("Write {subject} down before someone talks us out of it.", 2),
                new Entry("{subject}. Write it down before it walks off.", 2),
                new Entry("I've watched {subject} long enough to say it aloud.", 2),
                new Entry("{subject}. My legs say it, my head agrees.", 2));

        put("FRAME",
                new Entry("{subject}, don't look so calm. Calm looks guilty tonight.", 3),
                new Entry("I'm framing it plain: {subject}. Say what you saw.", 3),
                new Entry("Everything points at {subject}. Everything.", 2),
                new Entry("{subject} kept steering the conversation. That's a tell.", 2),
                new Entry("Call it now or someone else will. It's {subject}.", 2),
                new Entry("If it isn't {subject}, then explain the timing.", 2),
                new Entry("{subject} moved like someone with a secret. Because one.", 2),
                new Entry("Somebody picked {subject} early. Smart. Visible.", 2));

        put("SCREAM",
                new Entry("{subject}! {subject} has a knife!", 3),
                new Entry("Help — it was {subject}!", 2),
                new Entry("{subject} came at me out of nowhere!", 3),
                new Entry("Get away from me, {subject}!", 2),
                new Entry("Someone stop him — {subject} did this!", 2),
                new Entry("{subject}! Someone — anyone — {subject}!", 2),
                new Entry("{subject}! Knife — it was a knife, {subject}!", 2));

        // ---------------------------------------------------------------- doors & hallways

        put("DOOR_JAMMED_OPEN",
                new Entry("Why is the exterior door open?", 3),
                new Entry("That door was barred. Barred, see?", 2),
                new Entry("Open door, empty corridor. Pick one.", 2),
                new Entry("Somebody jammed that door from the outside. Or didn't.", 2),
                new Entry("Doors don't open themselves on this train. Usually.", 2),
                new Entry("Barred from the outside. That's a message.", 2),
                new Entry("That door's been open since the last station. Noticed?", 2));

        put("HALLWAY_EXCUSE",
                new Entry("Excuse me.", 3),
                new Entry("Oh, go ahead.", 3),
                new Entry("Tight hallway.", 2),
                new Entry("After you.", 2),
                new Entry("Mind the step there.", 2),
                new Entry("Pardon — I'll wait.", 2));

        put("SIT_TOGETHER",
                new Entry("Sit with me a minute. Two heads, one bench.", 3, null, "casual"),
                new Entry("Let's share a seat until the next station.", 2, null, "casual"),
                new Entry("The bench is long enough for two. Sit.", 2, null, "casual"),
                new Entry("Stay where I can see you. Cozier that way.", 2, null, "casual"),
                new Entry("We both know the corridor is worse. Sit down.", 2, null, "casual"),
                new Entry("Side by side beats alone in the cold.", 2, null, "casual"),
                new Entry("Take the seat. I promise not to narrate.", 2, null, "casual"),
                new Entry("Two of us, one seat, zero reasons to wander.", 2, null, "casual"));

        put("FRESH_AIR",
                new Entry("Need a breath of real air. One car over, maybe.", 3, null, "casual"),
                new Entry("This cabin smells like fear and coal. Fresh air, anyone?", 2, null, "casual"),
                new Entry("I'm stepping out for a moment of night air.", 2, null, "casual"),
                new Entry("Too warm in here. The vestibule breathes better.", 2, null, "casual"),
                new Entry("Five seconds of snow-air and I'll be back.", 2, null, "casual"),
                new Entry("Doors, wind, no questions. That's the whole plan.", 2, null, "casual"),
                new Entry("Air in here's recycled. I'd like the real thing.", 2, null, "casual"));

        put("MOOD_EAT_DRINK",
                new Entry("Anyone got food? Thinking eats as much as walking.", 3, null, "casual"),
                new Entry("Could eat my weight in stew right about now.", 2, null, "casual"),
                new Entry("Drink first, deductions after. Priorities.", 2, null, "casual"),
                new Entry("My hands won't stop shaking. Tea would fix that.", 2, null, "casual"),
                new Entry("Somebody's kitchen car should still be stocked. Probably.", 2, null, "casual"),
                new Entry("Hunger's the least of our problems. Still hungry.", 2, null, "casual"),
                new Entry("Half a sandwich solves more than an alibi. Noted.", 2, null, "casual"),
                new Entry("Cold stew, warm hands. That's all I'm asking.", 2, null, "casual"));

        put("MOOD_SLEEP",
                new Entry("Long night ahead. I'll doze if you keep watch.", 3, null, "casual"),
                new Entry("Sleep is a luxury. Someone offer me some.", 2, null, "casual"),
                new Entry("I've blinked more than I've slept since boarding.", 2, null, "casual"),
                new Entry("Rest when the train rests. That's the plan.", 2, null, "casual"),
                new Entry("Whoever sleeps first gets stabbed first. Noted.", 2, null, "casual"),
                new Entry("Tired. Killer-tired. Bad combination.", 2, null, "casual"),
                new Entry("Eyes going. Wake me if the lights change.", 2, null, "casual"),
                new Entry("I'll nap sitting up. Keeps one eye on the door.", 2, null, "casual"));

        // ---------------------------------------------------------------- greetings & conversation fallbacks

        put("GREETING",
                new Entry("Evening. Or whatever this hour is called now.", 3, null, "casual"),
                new Entry("Hey. Good — another face I haven't buried yet.", 2, null, "casual"),
                new Entry("Oh, hi. You made me jump, not gonna lie.", 2, null, "casual"),
                new Entry("Hello there. Weather's murder, isn't it?", 2, null, "casual"),
                new Entry("Hey you. Still breathing? Excellent.", 2, null, "casual"),
                new Entry("Well met. Rare to see a friendly on this train.", 2, null, "casual"),
                new Entry("Hey. Stay a while — the corridors are worse company.", 2, null, "casual"),
                new Entry("There you are. I'd started talking to the lamp.", 2, null, "casual"),
                new Entry("Hey. You're further from suspicious than most.", 2, null, "casual"),
                new Entry("Oh good, a person. Not another silhouette.", 2, null, "casual"));

        put("GREETING_REPLY",
                new Entry("Evening. Or whatever hour this is.", 3),
                new Entry("Hey. Good — a familiar face.", 2),
                new Entry("Hello yourself. Wasn't sure we'd live to introductions.", 2),
                new Entry("Oh, hi. You nearly jumped out of me.", 2),
                new Entry("Hey there. You look like you've seen things.", 2),
                new Entry("Morning, afternoon, murder o'clock. Hello.", 2),
                new Entry("Hey. Breathe. We're both still on the manifest.", 2),
                new Entry("Hello. Sleep well? No? Same.", 2));

        put("MUMBLED_CLARIFY",
                new Entry("Wait, what was that? Train's loud.", 3),
                new Entry("Say that again — didn't catch it over the engine.", 3),
                new Entry("Huh? Speak up a bit.", 2),
                new Entry("Didn't quite catch that. One more time?", 2),
                new Entry("You broke up a little. What did you say?", 2));

        put("CONVERSATION_SHRUG",
                new Entry("Hm? Yeah... maybe.", 3),
                new Entry("Right. Right, exactly.", 2),
                new Entry("I hear you. Hard to argue with that.", 2),
                new Entry("Mm. That's one way to put it.", 2),
                new Entry("Yeah. We'll see about that.", 2),
                new Entry("Honestly? I hadn't thought of it that way.", 2),
                new Entry("Sure. Whatever the truth is, it'll come out.", 2),
                new Entry("Point taken. Eventually.", 2),
                new Entry("Hmm. Ask me again when the train stops.", 2),
                new Entry("That's fair. More or less.", 2),
                new Entry("Not really sure, honestly.", 2),
                new Entry("Could be. Everything's a could be tonight.", 2),
                new Entry("Mm. File that under maybe.", 2),
                new Entry("Sure. The train knows. Mostly.", 2));

        // ---------------------------------------------------------------- name reactions (P5b) & bystanders

        put("NAME_OVERHEARD",
                new Entry("Did someone just say my name?", 3),
                new Entry("Wait — was that me they said?", 2),
                new Entry("Someone said my name. Should I be flattered?", 2),
                new Entry("Heard that. Point it at me properly next time.", 2),
                new Entry("My name, out loud? Bold of you.", 2),
                new Entry("That sounded like me being said. Care to repeat it?", 2),
                new Entry("Names travel. Mine just did.", 2),
                new Entry("Someone's saying my name like it matters now.", 2));

        put("BYSTANDER_MURMUR",
                new Entry("What did he say?", 3, null, "casual"),
                new Entry("Wait, what was that about?", 3, null, "casual"),
                new Entry("Hold on — start over, I missed that.", 2, null, "casual"),
                new Entry("Hmm? Who'd they mean?", 2, null, "casual"),
                new Entry("Say that again, slower.", 2, null, "casual"),
                new Entry("Interesting. Keep going.", 2, null, "casual"),
                new Entry("Nobody whispers about me. It's rude.", 2, null, "casual"),
                new Entry("What did we miss? I just got here.", 2, null, "casual"),
                new Entry("Mm. And what do you make of that?", 2, null, "casual"),
                new Entry("Who's the subject? Name names.", 2, null, "casual"));

        // ---------------------------------------------------------------- testimony (P5b A.8)

        put("SIGHTING_VISIBLE",
                new Entry("{subject}? I can see them from here. Nothing to hide.", 3),
                new Entry("{subject} — right there. Ask me anything.", 3),
                new Entry("You mean {subject}? They're standing in plain sight.", 2),
                new Entry("{subject}, you don't have to wonder. I'm looking at them.", 2),
                new Entry("Him? She's right here. We're both fine.", 2),
                new Entry("{subject}. Visible, alive, and within my line of sight.", 2));

        put("SIGHTING_REPORT",
                new Entry("Last I saw {subject}, they were heading toward the {area}.", 3),
                new Entry("{subject}? I last had them in view near the {area}.", 3),
                new Entry("I saw {subject} not long ago — {area}, if I recall.", 2),
                new Entry("Him? {subject} was around the {area}, that's all I know.", 2),
                new Entry("Can't place them now, but {subject} was near the {area} recently.", 2),
                new Entry("Ask {subject} — or check the {area}. That's where I left them.", 2),
                new Entry("The last honest look at {subject} was by the {area}.", 2),
                new Entry("{subject}, {area}. I'd stake my word on that.", 2));

        put("SIGHTING_VAGUE",
                new Entry("{subject}? Around somewhere near the back, I think...", 3),
                new Entry("Somewhere around... I wouldn't swear to the car. {subject}, anyway.", 2),
                new Entry("I saw {subject} — or someone like them. Back half, maybe.", 2),
                new Entry("Honestly? Vague. {subject} was... back that way. I think.", 2),
                new Entry("I keep my eyes to myself, so — somewhere. {subject}, surely.", 2),
                new Entry("Could've been the {area}. Could've been nowhere. {subject}, though.", 2));

        // ---------------------------------------------------------------- round start & endgame

        put("ROUND_START",
                new Entry("Doors locked behind us. Well. Here we are.", 3),
                new Entry("All aboard. Try not to die before the next station.", 2),
                new Entry("Every car's warm. Somebody's keeping the boiler busy.", 2),
                new Entry("A strange little cast we've got. Charming, mostly.", 2),
                new Entry("I say we stay close until this feeling passes.", 2),
                new Entry("First stop's a while off. Might as well be civil about it.", 2),
                new Entry("Cold outside, worse company. Let's see what tonight brings.", 2),
                new Entry("Everything's in order. Except the feeling of being watched.", 2, BotPersonality.Quirk.PARANOID),
                new Entry("Ticket's punched. Destination: whoever survives.", 2),
                new Entry("Listen to that rail. It counts the miles and the bodies.", 2),
                new Entry("A full car at departure. Empty by morning, they say.", 2),
                new Entry("Steam up, lamps low. Textbook opening night for something.", 2));

        put("ENDGAME",
                new Entry("Down to who, what...?", 3),
                new Entry("Fewer of us every round. One of these corridors belongs to nobody now.", 2),
                new Entry("Whoever's left grinning — enjoy it while it lasts.", 2),
                new Entry("This close to the end, anybody could turn on anybody.", 2),
                new Entry("Last car, last lights. Don't blink.", 2),
                new Entry("Down to the final act. Mind your lines.", 2),
                new Entry("Fewer cars lit every round. Cozy, in a coffin way.", 2),
                new Entry("The list gets shorter. Not comfort, but something.", 2));

        // ---------------------------------------------------------------- train flavor (P3 topics, wired later)

        put("TRAIN_FLAVOR",
                new Entry("Feels like we're picking up speed.", 2),
                new Entry("Hear that? The rails singing under the floor.", 2),
                new Entry("This whole car sways like it's breathing.", 2),
                new Entry("Snow against the windows. Pretty, in a trapped kind of way.", 2),
                new Entry("Steam hisses like it's keeping a secret.", 2),
                new Entry("Every window's a mirror if you hold still enough.", 2),
                new Entry("Wheels keep time out here. Nobody's clock is right.", 2));
    }

    // ------------------------------------------------------------------ selection

    /** Convenience: pick with subject only (no tone/area). */
    public static String pick(BotController speaker, String eventKey, String subject) {
        return pick(speaker, eventKey, null, subject, null);
    }

    /**
     * Pick a line for {@code speaker} from bank key {@code eventKey}, flavored by
     * quirk and tone, replacing {@code {subject}} / {@code {area}} placeholders.
     * Returns {@code null} when nothing at all is in the bank.
     */
    public static String pick(BotController speaker, String eventKey, String tone, String subject, String area) {
        Map<String, List<Entry>> bank = BANKS.get(BotConfig.get().speechLanguage);
        if (bank == null) bank = BANKS.get(FALLBACK_LANG);
        if (bank == null) return null;

        List<Entry> all = bank.get(eventKey);
        if (all == null || all.isEmpty()) {
            all = bank.get("CONVERSATION_SHRUG");
            if (all == null) return null;
        }

        // Personality flavoring: quirk-tagged lines only for their quirk; fall back to untagged.
        List<Entry> eligible = new ArrayList<>();
        BotPersonality.Quirk quirk = speaker != null ? speaker.personality.quirk : null;
        for (Entry e : all) {
            if (e.quirk() == null || e.quirk() == quirk) eligible.add(e);
        }
        if (eligible.isEmpty()) {
            for (Entry e : all) {
                if (e.quirk() == null) eligible.add(e);
            }
        }
        if (eligible.isEmpty()) eligible = all;

        // Tone flavoring: prefer tone-tagged lines matching the job's tone (alert/curious/casual);
        // untagged lines always stay eligible. Empty result keeps the pre-tone pool.
        if (tone != null && !tone.isBlank()) {
            List<Entry> toned = new ArrayList<>();
            for (Entry e : eligible) {
                if (e.tone() == null || e.tone().equalsIgnoreCase(tone)) toned.add(e);
            }
            if (!toned.isEmpty()) eligible = toned;
        }

        // Anti-repeat: exclude this speaker's last lines for this key and the global
        // cross-speaker net while fresh alternatives exist.
        Deque<String> recent = speaker != null ? recentOf(speaker.bot.getUuid(), eventKey) : null;
        List<Entry> candidates = eligible;
        List<Entry> fresh = new ArrayList<>();
        for (Entry e : eligible) {
            if (recent != null && recent.contains(e.text())) continue;
            synchronized (GLOBAL_LINES) {
                if (GLOBAL_LINES.contains(e.text())) continue;
            }
            fresh.add(e);
        }
        if (!fresh.isEmpty()) candidates = fresh;

        Entry chosen = weightedPick(candidates, speaker != null ? speaker.random : new java.util.Random());
        String line = applyVars(chosen.text(), subject, area);

        if (recent != null) {
            recent.addLast(line);
            while (recent.size() > ANTI_REPEAT_PER_KEY) recent.removeFirst();
        }
        synchronized (GLOBAL_LINES) {
            GLOBAL_LINES.addLast(line);
            while (GLOBAL_LINES.size() > GLOBAL_RECENT) GLOBAL_LINES.removeFirst();
        }
        return line;
    }

    /** Lane-C offline/timeout fallback: a greeting reply or a conversational shrug. */
    public static String shrug(BotController speaker, boolean greeting) {
        return pick(speaker, greeting ? "GREETING_REPLY" : "CONVERSATION_SHRUG", null);
    }

    /** Map a {@code hearNoise} reason to its bank key. */
    public static String heardSoundKey(String reason) {
        if (reason == null) return "HEARD_GENERIC";
        return switch (reason) {
            case "crowbar" -> "HEARD_CROWBAR";
            case "firecracker" -> "HEARD_FIRECRACKER";
            case "knife" -> "HEARD_KNIFE";
            case "gunshot" -> "HEARD_GUNSHOT";
            case "scream" -> "HEARD_SCREAM";
            case "body_found" -> "HEARD_BODY";
            case "footstep", "footsteps", "door", "train_door", "walk" -> "HEARD_SOUND_SUBTLE";
            default -> "HEARD_SOUND_LOUD";
        };
    }

    public static void clear() {
        RECENT.clear();
        synchronized (GLOBAL_LINES) {
            GLOBAL_LINES.clear();
        }
    }

    // ------------------------------------------------------------------ internals

    private static Deque<String> recentOf(UUID speakerId, String eventKey) {
        return RECENT.computeIfAbsent(speakerId, k -> new ConcurrentHashMap<>())
                .computeIfAbsent(eventKey, k -> new ArrayDeque<>());
    }

    private static Entry weightedPick(List<Entry> entries, java.util.Random random) {
        int total = 0;
        for (Entry e : entries) total += Math.max(1, e.weight());
        int roll = random.nextInt(total);
        for (Entry e : entries) {
            roll -= Math.max(1, e.weight());
            if (roll < 0) return e;
        }
        return entries.get(entries.size() - 1);
    }

    private static String applyVars(String line, String subject, String area) {
        if (line.contains("{subject}")) {
            String s = subject == null || subject.isBlank() ? "someone" : subject;
            line = line.replace("{subject}", s);
        }
        if (line.contains("{area}")) {
            String a = area == null || area.isBlank() ? "around here" : area;
            line = line.replace("{area}", a);
        }
        return line;
    }
}