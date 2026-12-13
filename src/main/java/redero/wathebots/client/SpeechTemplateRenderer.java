package redero.wathebots.client;

import redero.wathebots.net.SpeechPayloads.SpeechIntentPayload;

import java.util.Random;

/**
 * Fast offline template fallback renderer for {@link SpeechIntentPayload}.
 * Produces varied, human-sounding phrasing with zero latency or GPU requirement
 * until an optional client-side LLM worker supplies a custom line.
 */
public final class SpeechTemplateRenderer {
    private static final Random RNG = new Random();

    private SpeechTemplateRenderer() {}

    public static String render(SpeechIntentPayload intent) {
        String subject = intent.subject() == null ? "" : intent.subject();
        String detail = intent.detail() == null ? "" : intent.detail();
        String type = intent.clueType() == null ? "" : intent.clueType();

        return switch (type) {
            case "SCREAM" -> pick(
                    "HELP! " + subject + " has a knife!",
                    "GET BACK! " + subject + " pulled a knife!",
                    "SOMEONE HELP, " + subject + " is coming at me!");
            case "REPORT", "FRAME" -> !detail.isBlank() ? detail : pick(
                    "Watch out for " + subject + ".",
                    "I don't trust " + subject + " at all.",
                    "Keep an eye on " + subject + ".");
            case "BODY_FOUND" -> "skeleton".equals(subject)
                    ? pick(
                            "Wait... there's an old skeleton over here.",
                            "I think I'm late to this one — it's already a skeleton.",
                            "Oh god, there are bones on the floor.")
                    : pick(
                            "There's a body over here! Someone help!",
                            "Oh no — I just found someone dead!",
                            "Everyone, there's a fresh body here!");
            case "SAW_KILLER_ITEM" -> !detail.isBlank() ? detail : pick(
                    "Why is " + subject + " carrying that?",
                    "Did anyone else see what " + subject + " was holding?",
                    "Hey, " + subject + " looks really suspicious.");
            case "DOOR_JAMMED_OPEN" -> pick(
                    "Why is the exterior door wide open?",
                    "Who pried this car door open?",
                    "Hold on... this outside door shouldn't be open.");
            case "HEARD_SOUND" -> switch (subject) {
                case "crowbar" -> pick(
                        "Did you hear that metal prying sound?",
                        "Sounds like someone forced a door open...",
                        "Whoa, that sounded like a crowbar.");
                case "gunshot" -> pick(
                        "Was that a gunshot?!",
                        "Someone just fired a revolver!",
                        "Did everyone hear that shot?");
                case "firecracker" -> pick(
                        "What was that loud popping?!",
                        "Who set off firecrackers on a train?",
                        "Ugh, that scared me — firecrackers!");
                case "scream" -> pick(
                        "Wait, did someone just scream?!",
                        "Someone's screaming down the train!",
                        "Go check — I heard a scream!");
                case "body_found" -> pick(
                        "Sounds like they found someone...",
                        "Oh no, did someone find a body?",
                        "Come on, let's check what happened!");
                default -> !detail.isBlank() ? detail : "Did you hear that?";
            };
            case "HALLWAY_EXCUSE" -> !detail.isBlank() ? detail : pick(
                    "Excuse me!",
                    "Oh, go ahead.",
                    "Tight hallway!",
                    "After you.");
            case "SMALL_TALK" -> pick(
                    "Pretty eerie train ride tonight, huh?",
                    "Everything seem quiet in this car?",
                    "Good to see someone else around.",
                    "Stay safe out here, okay?",
                    "Feels like everyone's on edge.");
            default -> !detail.isBlank() ? detail : "...";
        };
    }

    private static String pick(String... options) {
        return options[RNG.nextInt(options.length)];
    }
}
