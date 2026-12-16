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
                new Entry("Yo we're still alive, that's a win.", 3),
                new Entry("Stick with me, I don't wanna wander around solo.", 2),
                new Entry("You seem super chill, I trust you.", 2),
                new Entry("Alright we're teaming up, don't betray me lol.", 2),
                new Entry("Glad you're here, everyone else is acting weird.", 2),
                new Entry("Let's just hang out here for a bit.", 2),
                new Entry("Honestly you've been chill the whole round.", 2),
                new Entry("This spot's pretty cozy ngl.", 2),
                new Entry("Got your back if anything pops off.", 2),
                new Entry("Okay good, at least I know you're cool.", 2));

        put("SMALL_TALK_SUSPECT",
                new Entry("Wait weren't you just by the cabins?", 2),
                new Entry("Bro why are you walking around like that?", 2),
                new Entry("You've been real quiet over there, what's up?", 2),
                new Entry("Idk man, you're acting kinda sus ngl.", 2),
                new Entry("Stay right where I can see you lol.", 2),
                new Entry("Why do you keep following me around?", 2),
                new Entry("You're giving me weird vibes right now tbh.", 2),
                new Entry("Wait what were you doing back there?", 2),
                new Entry("Hold up, where did you just come from?", 2),
                new Entry("Not saying it's you, just keeping an eye on you.", 2));

        put("SMALL_TALK_STRANGER",
                new Entry("Man it's freezing outside this train.", 3),
                new Entry("Wait which way is the bar again? I'm lost.", 2),
                new Entry("Anyone know where the food is? I'm starving.", 2),
                new Entry("Yo how's it going over here?", 2),
                new Entry("I've just been chilling in this car for a minute.", 2),
                new Entry("Has anything even happened yet?", 2),
                new Entry("Wait did everybody go to the back car?", 2),
                new Entry("This train is way bigger than I remember.", 2),
                new Entry("Honestly I'm just vibing right now.", 2),
                new Entry("Lowkey kinda peaceful in here.", 2),
                new Entry("Anyone seen anything weird yet?", 2),
                new Entry("I keep walking in circles on this train lol.", 2),
                new Entry("What's everyone up to?", 2));

        // ---------------------------------------------------------------- persuasion & outside clues (P5B2)

        put("PERSUASION_AGREE_SHOOT",
                new Entry("Alright bet, I'll go get {subject}.", 3, null, "alert"),
                new Entry("Yeah {subject} has been acting super sus anyway, I'm on it.", 2, null, "alert"),
                new Entry("Say less, I'll handle {subject}.", 2, null, "alert"));

        put("PERSUASION_HESITATE_NEED_PROOF",
                new Entry("Hold on, I need actual proof before I shoot {subject}.", 3, null, "curious"),
                new Entry("Wait why {subject}? What did you actually see?", 2, null, "curious"),
                new Entry("Nah I'm not shooting {subject} off a random guess.", 2, null, "curious"));

        put("PERSUASION_REFUSE_TRUST_TARGET",
                new Entry("Nah no way, {subject} has been totally chill every time I saw them.", 3, null, "casual"),
                new Entry("Forget that, I trust {subject}.", 2, null, "casual"),
                new Entry("I'm not shooting {subject}, they've been fine all round.", 2, null, "casual"));

        put("PERSUASION_REFUSE_SUSPECT_SPEAKER",
                new Entry("Bro I don't even trust you right now.", 3, null, "alert"),
                new Entry("Nice try, I'm watching you way more than {subject}.", 2, null, "alert"),
                new Entry("Wait why do you want me to shoot {subject} so bad?", 2, null, "alert"));

        put("PERSUASION_NO_GUN",
                new Entry("With what lol? I don't have a gun.", 3, null, "casual"),
                new Entry("Bro I'm unarmed, ask whoever has the gun.", 2, null, "casual"),
                new Entry("Can't help you there, I don't have anything on me.", 2, null, "casual"));

        put("SAW_OUTSIDE",
                new Entry("Yo {subject} is up on the roof!", 3, null, "accusation"),
                new Entry("Wait why the heck is {subject} climbing outside the train?!", 3, null, "accusation"),
                new Entry("Bro I just saw {subject} out on the ledge!", 2, null, "alert"));

        put("SAW_PSYCHO",
                new Entry("Run!! {subject} went psycho with a bat in {area}!", 3, null, "alert"),
                new Entry("Yo {subject} has a bat in {area}, somebody shoot them!", 3, null, "alert"),
                new Entry("Watch out, {subject} is swinging a bat around {area}!", 2, null, "alert"));

        put("SELF_POISONED",
                new Entry("Bro I feel sick, I think I got poisoned in {area}!", 3, null, "alert"),
                new Entry("Yo don't eat or drink in {area}, I'm poisoned!", 3, null, "alert"),
                new Entry("Uh oh, something in {area} was poisoned — I'm cooked!", 2, null, "alert"),
                new Entry("Ugh my head's spinning, stay away from {area}!", 2, null, "alert"));

        put("PLAYER_POISONED_REPLY",
                new Entry("Wait {subject} got poisoned?! Don't touch anything in {area}!", 3, null, "alert"),
                new Entry("Poisoned?! Who was just hanging around {area}?", 3, null, "alert"),
                new Entry("Oh no {subject}, what did you eat in {area}?", 2, null, "alert"),
                new Entry("Welp, stay away from the food in {area} everyone!", 2, null, "alert"));

        put("KILLER_POISON_DEFLECT",
                new Entry("Wait seriously? You didn't eat something bad in {area}, did you?", 3, null, "casual"),
                new Entry("No way {subject}, I wasn't even near {area}.", 2, null, "casual"),
                new Entry("Oof that sucks, hope the drinks in {area} aren't spiked.", 2, null, "casual"));

        put("LOCATION_SELF",
                new Entry("I'm just over in {area}.", 3, null, "casual"),
                new Entry("Hanging out in {area} right now, what's up?", 2, null, "casual"),
                new Entry("Just chilling in {area}.", 2, null, "casual"),
                new Entry("Over in {area} rn.", 2, null, "casual"));

        // ---------------------------------------------------------------- heard sounds (P2 reactions)

        put("HEARD_SOUND_LOUD",
                new Entry("Whoa, what the heck was that?!", 3, null, "alert"),
                new Entry("Yo did you guys hear that?", 2),
                new Entry("Okay that was super loud, what happened?", 2),
                new Entry("Uh, that definitely wasn't the train.", 2, null, "alert"),
                new Entry("Everyone heard that right?", 2),
                new Entry("That sounded pretty close tbh.", 2),
                new Entry("Wait what just went off over there?", 2, null, "alert"),
                new Entry("Ayo somebody check what that noise was.", 2, null, "alert"));

        put("HEARD_SOUND_SUBTLE",
                new Entry("Wait did someone just walk by?", 3),
                new Entry("Huh, thought I heard footsteps.", 2),
                new Entry("Wait what was that little noise?", 2, null, "curious"),
                new Entry("Probably nothing, idk.", 2),
                new Entry("Did you hear a door or was that just me?", 2),
                new Entry("Okay I'm probably just being jumpy.", 2),
                new Entry("Thought I heard something over there.", 2),
                new Entry("Wait did a door just open?", 2));

        put("HEARD_CROWBAR",
                new Entry("Yo that sounded like a crowbar!", 3),
                new Entry("Someone's messing with the doors over there.", 3),
                new Entry("Wait was that a crowbar?!", 2),
                new Entry("Probably just a door, idk.", 2, BotPersonality.Quirk.CALM),
                new Entry("Hear that clank? Someone's breaking open a door.", 2),
                new Entry("Someone's prying a door open nearby.", 2),
                new Entry("Uh oh, definitely heard metal on a door.", 2),
                new Entry("Who's got a crowbar over there?", 2));

        put("HEARD_FIRECRACKER",
                new Entry("Haha who threw a firecracker?!", 3),
                new Entry("That pop was a firecracker, watch out for a distraction.", 2),
                new Entry("Bruh that firecracker scared me.", 2),
                new Entry("Whoa that firecracker was right next to me.", 2, BotPersonality.Quirk.CALM),
                new Entry("Relax everyone, pretty sure that was just a firecracker.", 2),
                new Entry("Someone's spamming firecrackers over there.", 2));

        put("HEARD_KNIFE",
                new Entry("Whoa! I just heard a knife right nearby!", 3),
                new Entry("Yo someone pulled a knife over here!", 2),
                new Entry("Uh oh, that sounded like a blade!", 2),
                new Entry("Watch out, someone's got a knife in this car!", 2),
                new Entry("Wait did someone just pull a knife?!", 2),
                new Entry("Get back, that was definitely a knife sound!", 2));

        put("HEARD_GUNSHOT",
                new Entry("Whoa, gunshot!! Who's shooting?!", 3),
                new Entry("Yo someone just fired a gun!", 3),
                new Entry("Okay someone definitely just shot over there.", 2),
                new Entry("Chill, let's see who actually shot before panicking.", 2, BotPersonality.Quirk.CALM),
                new Entry("Shots fired! Anyone see who it was?", 2));

        put("HEARD_SCREAM",
                new Entry("Yo someone just screamed!", 3),
                new Entry("Wait who was that screaming?!", 2),
                new Entry("Someone's in trouble over there, let's check!", 3),
                new Entry("Whoa that did NOT sound good.", 2),
                new Entry("Wait was that a scream or am I tripping?", 2, BotPersonality.Quirk.PARANOID),
                new Entry("Probably nothing... hopefully.", 2, BotPersonality.Quirk.CALM),
                new Entry("Stay together, someone just yelled.", 2),
                new Entry("Uh oh, somebody just got jumped.", 2),
                new Entry("Did you hear that scream?!", 2),
                new Entry("Bro someone's yelling for help over there!", 2));

        put("HEARD_BODY",
                new Entry("Wait what was that thud?", 2),
                new Entry("Uh oh, something just dropped over there.", 2),
                new Entry("Did someone just go down?", 2),
                new Entry("That sounded heavy, someone check it out.", 2));

        put("HEARD_GENERIC",
                new Entry("Wait what was that?", 3),
                new Entry("Did you hear that too?", 2),
                new Entry("Sounded like it came from the next car.", 2),
                new Entry("Huh, weird noise.", 2),
                new Entry("Wait was that you or the train?", 2),
                new Entry("Probably nothing, idk.", 2),
                new Entry("Anyone else hear that?", 2));

        // ---------------------------------------------------------------- body discovery

        put("BODY_FOUND_FRESH",
                new Entry("Yo!! There's a body over here!", 3, null, "alert"),
                new Entry("Whoa, dead body right here!", 3, null, "alert"),
                new Entry("Guys come look, somebody got killed here!", 2),
                new Entry("Aw man, found a body.", 2),
                new Entry("Yo everyone come here, there's a body!", 2),
                new Entry("Welp, someone's dead right here.", 2),
                new Entry("Hey come check this out, found a body!", 2, null, "curious"),
                new Entry("Oh shoot, there's a dead body here!", 2, null, "alert"),
                new Entry("Whoa whoa, body right here! Who was just here?", 2, null, "alert"),
                new Entry("Rip, found somebody dead here.", 2));

        put("BODY_SKELETON",
                new Entry("Oh it's just an old skeleton, spooked me for a sec.", 2),
                new Entry("Found an old skeleton, been here a while.", 2),
                new Entry("Just bones, whoever died here was ages ago.", 2),
                new Entry("Whoa a skeleton — false alarm, it's super old.", 2));

        // ---------------------------------------------------------------- reports, frames & screams

        put("REPORT",
                new Entry("Yo it's {subject}, I'm pretty sure!", 3),
                new Entry("Guys it's literally {subject}!", 3),
                new Entry("{subject} was acting super sketchy ngl.", 2),
                new Entry("I'm not even kidding, it's {subject}.", 2),
                new Entry("Watch out for {subject}, seriously.", 2),
                new Entry("Pretty sure it's {subject}, keep an eye on them.", 2),
                new Entry("Hey everyone, {subject} is super sus!", 2),
                new Entry("I saw enough, it's gotta be {subject}.", 2),
                new Entry("Trust me, it's {subject}.", 2));

        put("FRAME",
                new Entry("Yo why is {subject} acting so quiet? Kinda sus.", 3),
                new Entry("Bro I'm telling you, it's {subject}!", 3),
                new Entry("Everything's pointing at {subject} rn.", 2),
                new Entry("{subject} is acting way too chill, that's sus.", 2),
                new Entry("Guys check {subject}, pretty sure it's them!", 2),
                new Entry("Wait if it's not {subject}, then who was it?", 2),
                new Entry("{subject} was just sneaking around over there!", 2),
                new Entry("Idk man, {subject} looked super guilty.", 2));

        put("SCREAM",
                new Entry("YO {subject} HAS A KNIFE!", 3),
                new Entry("Help!! It's {subject}!", 2),
                new Entry("Bro {subject} just tried to get me!", 3),
                new Entry("Get away from me {subject}!!", 2),
                new Entry("Somebody stop {subject}!", 2),
                new Entry("Run!! It's {subject}!", 2),
                new Entry("Ayo {subject} has a knife, watch out!", 2));

        // ---------------------------------------------------------------- doors & hallways

        put("DOOR_JAMMED_OPEN",
                new Entry("Wait why is the outside door open?", 3),
                new Entry("Yo somebody crowbarred this door open.", 2),
                new Entry("Uh oh, this door's wide open.", 2),
                new Entry("Who left the outside door open?", 2),
                new Entry("Wait someone broke open this train door!", 2),
                new Entry("That door's busted open, somebody went outside.", 2),
                new Entry("Heads up, the outside door's been pried open.", 2));

        put("HALLWAY_EXCUSE",
                new Entry("Oop, excuse me.", 3),
                new Entry("Oh go ahead, my bad.", 3),
                new Entry("Tight hallway lol.", 2),
                new Entry("After you.", 2),
                new Entry("Oops, squeezing past ya.", 2),
                new Entry("My bad, go on.", 2));

        put("SIT_TOGETHER",
                new Entry("Come sit here for a sec.", 3, null, "casual"),
                new Entry("Wanna just chill here for a bit?", 2, null, "casual"),
                new Entry("There's room on the couch, sit down.", 2, null, "casual"),
                new Entry("Let's just hang out on this bench.", 2, null, "casual"),
                new Entry("Way better sitting here than walking around.", 2, null, "casual"),
                new Entry("Pull up a seat, I'm taking a break.", 2, null, "casual"),
                new Entry("Come chill here, my legs are tired lol.", 2, null, "casual"),
                new Entry("Let's just sit and chat for a minute.", 2, null, "casual"));

        put("FRESH_AIR",
                new Entry("Gonna go grab some fresh air for a sec.", 3, null, "casual"),
                new Entry("Kind of stuffy in here, need some air.", 2, null, "casual"),
                new Entry("Brb, stepping out for some air.", 2, null, "casual"),
                new Entry("Gonna head over to the open car for a bit.", 2, null, "casual"),
                new Entry("Need five seconds of cold air, be right back.", 2, null, "casual"),
                new Entry("Heading out for a quick breath of air.", 2, null, "casual"),
                new Entry("Way too warm in here, gonna get some air.", 2, null, "casual"));

        put("MOOD_EAT_DRINK",
                new Entry("Anyone see any food? I'm starving.", 3, null, "casual"),
                new Entry("Gonna go grab a snack real quick.", 2, null, "casual"),
                new Entry("Need a drink first, then I'll worry about everything else.", 2, null, "casual"),
                new Entry("Heading to the bar for a drink.", 2, null, "casual"),
                new Entry("Hope there's still food left in the dining car.", 2, null, "casual"),
                new Entry("Brb grabbing a quick bite.", 2, null, "casual"),
                new Entry("Man I could really go for a snack right now.", 2, null, "casual"),
                new Entry("Gonna grab a drink, anyone coming?", 2, null, "casual"));

        put("MOOD_SLEEP",
                new Entry("Man I'm tired, gonna take a quick nap.", 3, null, "casual"),
                new Entry("Need a quick power nap tbh.", 2, null, "casual"),
                new Entry("Gonna go lie down in my cabin for a sec.", 2, null, "casual"),
                new Entry("Brb taking a nap, don't let anyone stab me lol.", 2, null, "casual"),
                new Entry("My eyes are closing, gonna catch a quick nap.", 2, null, "casual"),
                new Entry("Super sleepy rn, gonna rest for a bit.", 2, null, "casual"),
                new Entry("Wake me up if anything crazy happens.", 2, null, "casual"),
                new Entry("Gonna go crash in a bed for two seconds.", 2, null, "casual"));

        // ---------------------------------------------------------------- greetings & conversation fallbacks

        put("GREETING",
                new Entry("Yo, what's up?", 3, null, "casual"),
                new Entry("Hey! How's it going?", 2, null, "casual"),
                new Entry("Oh hey, you scared me for a sec lol.", 2, null, "casual"),
                new Entry("Sup! Anything going on?", 2, null, "casual"),
                new Entry("Heya, still alive I see.", 2, null, "casual"),
                new Entry("Yo, good to see a friendly face.", 2, null, "casual"),
                new Entry("Hey! What are you up to?", 2, null, "casual"),
                new Entry("Oh hey there!", 2, null, "casual"),
                new Entry("Hey, how's the round going so far?", 2, null, "casual"),
                new Entry("Yo! Everything chill over here?", 2, null, "casual"));

        put("GREETING_REPLY",
                new Entry("Hey, what's up!", 3),
                new Entry("Yo! How's it going?", 2),
                new Entry("Heya, just chilling.", 2),
                new Entry("Oh hi! Didn't see you there.", 2),
                new Entry("Sup! Everything good?", 2),
                new Entry("Hey hey!", 2),
                new Entry("Yo, just hanging around.", 2),
                new Entry("Hey! What's going on?", 2));

        put("MUMBLED_CLARIFY",
                new Entry("Wait what? Didn't catch that.", 3),
                new Entry("Huh? Say that again, train's loud.", 3),
                new Entry("Wait what did you say?", 2),
                new Entry("Sorry missed that, one more time?", 2),
                new Entry("You cut out a bit, what was that?", 2));

        put("CONVERSATION_SHRUG",
                new Entry("Hmm yeah, maybe.", 3),
                new Entry("Yeah fair enough.", 2),
                new Entry("True, true.", 2),
                new Entry("Haha yeah, makes sense.", 2),
                new Entry("Yeah we'll see I guess.", 2),
                new Entry("Honestly hadn't even thought of that.", 2),
                new Entry("Yeah idk tbh.", 2),
                new Entry("Fair point.", 2),
                new Entry("Lol yeah probably.", 2),
                new Entry("Yeah that's fair.", 2),
                new Entry("Not really sure honestly.", 2),
                new Entry("Could be, who knows.", 2),
                new Entry("Hmm maybe, idk.", 2),
                new Entry("Yeah I feel that.", 2));

        // ---------------------------------------------------------------- name reactions (P5b) & bystanders

        put("NAME_OVERHEARD",
                new Entry("Wait did someone just say my name?", 3),
                new Entry("Yo you talking about me?", 2),
                new Entry("Hey I heard my name, what's up?", 2),
                new Entry("Wait what about me?", 2),
                new Entry("Ayo why's my name coming up?", 2),
                new Entry("Huh? Did you call me?", 2),
                new Entry("Yo what'd you say about me?", 2),
                new Entry("Wait, me? What did I do?", 2));

        put("BYSTANDER_MURMUR",
                new Entry("Wait what did they say?", 3, null, "casual"),
                new Entry("Hold on, what's going on?", 3, null, "casual"),
                new Entry("Wait I missed that, what happened?", 2, null, "casual"),
                new Entry("Huh? Who are we talking about?", 2, null, "casual"),
                new Entry("Say that again?", 2, null, "casual"),
                new Entry("Ooh wait, tell me more.", 2, null, "casual"),
                new Entry("What's the tea over here?", 2, null, "casual"),
                new Entry("Wait what did I miss? I just walked in.", 2, null, "casual"),
                new Entry("Wait really?", 2, null, "casual"),
                new Entry("Who did what now?", 2, null, "casual"));

        // ---------------------------------------------------------------- testimony (P5b A.8)

        put("SIGHTING_VISIBLE",
                new Entry("{subject}? They're literally right there.", 3),
                new Entry("Right there, I can see {subject} from here.", 3),
                new Entry("{subject}'s standing right in front of us lol.", 2),
                new Entry("Look over there, {subject}'s right there.", 2),
                new Entry("They're right here, all good.", 2),
                new Entry("I can literally see {subject} right now.", 2));

        put("SIGHTING_REPORT",
                new Entry("Last time I saw {subject}, they were heading toward {area}.", 3),
                new Entry("{subject}? Saw them near {area} a bit ago.", 3),
                new Entry("Pretty sure I saw {subject} in {area} just now.", 2),
                new Entry("{subject} was around {area} earlier, that's all I know.", 2),
                new Entry("Not sure where they are now, saw {subject} by {area} though.", 2),
                new Entry("Try checking {area}, saw {subject} over there.", 2),
                new Entry("Last I saw {subject} they were chilling in {area}.", 2),
                new Entry("Yeah {subject} was in {area} like a minute ago.", 2));

        put("SIGHTING_VAGUE",
                new Entry("{subject}? Somewhere near the back I think, idk.", 3),
                new Entry("Saw {subject} somewhere around here, forget which car.", 2),
                new Entry("Think I saw {subject} heading toward the back maybe.", 2),
                new Entry("Honestly not sure, {subject} was back that way I think.", 2),
                new Entry("Haven't really been paying attention, somewhere around here probably.", 2),
                new Entry("Might've seen {subject} near {area}, not totally sure though.", 2));

        // ---------------------------------------------------------------- round start & endgame

        put("ROUND_START",
                new Entry("Alright here we go, gl everyone!", 3),
                new Entry("Welp, try not to die first lol.", 2),
                new Entry("Let's see how this round goes.", 2),
                new Entry("Okay everybody act normal.", 2),
                new Entry("Alright who's gonna be sus first?", 2),
                new Entry("Already feels sketchy in here lol.", 2, BotPersonality.Quirk.PARANOID),
                new Entry("Good luck guys, don't stab me.", 2),
                new Entry("Let's gooo, new round!", 2),
                new Entry("Alright I'm grabbing a seat first.", 2),
                new Entry("Round's on, everyone stay sharp!", 2));

        put("ENDGAME",
                new Entry("Whoa there's barely anyone left!", 3),
                new Entry("Wait how many of us are even alive right now?", 2),
                new Entry("Okay it's gotta be one of us left lol.", 2),
                new Entry("Down to the wire now, stay close.", 2),
                new Entry("Man everyone's dropping fast.", 2),
                new Entry("Okay don't split up now, barely anyone's left.", 2),
                new Entry("Well this got intense real quick.", 2),
                new Entry("Alright whoever's left, nobody do anything funny.", 2));

        // ---------------------------------------------------------------- train flavor (P3 topics, wired later)

        put("TRAIN_FLAVOR",
                new Entry("Whoa we're moving pretty fast.", 2),
                new Entry("Pretty chill train ride honestly.", 2),
                new Entry("Man it's snowing hard out there.", 2),
                new Entry("Kinda cozy in here with the snow outside.", 2),
                new Entry("Love the vibe of this train ngl.", 2),
                new Entry("Everything's super dark outside the windows.", 2),
                new Entry("Wonder how long this ride is.", 2));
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
            case "knife", "knife_prepare" -> "HEARD_KNIFE";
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