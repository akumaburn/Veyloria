package com.eonmux.chatllm.comfyui;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * How a character should read in a picture: gender presentation and life
 * stage, taken from the profile's own words.
 *
 * <p>Naming the presentation once ("man") is not enough for SDXL checkpoints
 * biased toward young women: they draw one for an 18-year-old man and a
 * 68-year-old man alike. The subject holds only when the noun carries the
 * life stage ("elderly man", "teenage girl"), short cues repeat the
 * presentation, and the negative prompt rules out the opposite presentation
 * and age.
 */
final class SubjectPresentation {

    enum Gender { MASCULINE, FEMININE, UNSPECIFIED }

    enum Stage { CHILD, TEEN, YOUNG_ADULT, ADULT, MIDDLE_AGED, ELDERLY, UNKNOWN }

    private static final Set<String> FEMININE_WORDS = Set.of(
        "woman", "women", "female", "girl", "lady", "feminine", "fem", "she", "her", "hers");
    private static final Set<String> MASCULINE_WORDS = Set.of(
        "man", "men", "male", "boy", "gentleman", "masculine", "masc", "he", "him", "his");

    private SubjectPresentation() {
    }

    /**
     * The presentation the gender field names, or failing that the pronouns.
     * Words that name both presentations, or neither, decide nothing.
     */
    static Gender gender(String gender, String pronouns) {
        Gender fromGender = presentationOf(gender);
        return fromGender != Gender.UNSPECIFIED ? fromGender : presentationOf(pronouns);
    }

    private static Gender presentationOf(String text) {
        if (text == null || text.isBlank()) return Gender.UNSPECIFIED;
        Set<String> words = Arrays.stream(text.toLowerCase(Locale.ROOT).split("[^a-z]+"))
            .filter(word -> !word.isEmpty())
            .collect(Collectors.toSet());
        boolean feminine = words.stream().anyMatch(FEMININE_WORDS::contains);
        boolean masculine = words.stream().anyMatch(MASCULINE_WORDS::contains);
        if (feminine == masculine) return Gender.UNSPECIFIED;
        return feminine ? Gender.FEMININE : Gender.MASCULINE;
    }

    static Stage stage(Integer ageYears) {
        if (ageYears == null || ageYears < 0) return Stage.UNKNOWN;
        if (ageYears < 13) return Stage.CHILD;
        if (ageYears < 18) return Stage.TEEN;
        if (ageYears < 30) return Stage.YOUNG_ADULT;
        if (ageYears < 45) return Stage.ADULT;
        if (ageYears < 60) return Stage.MIDDLE_AGED;
        return Stage.ELDERLY;
    }

    /**
     * The subject noun: "young man", "teenage girl", "elderly woman". A
     * gender that names neither presentation ("Non-binary") is kept as a
     * modifier on a person noun.
     */
    static String noun(Gender gender, Stage stage, String rawGender) {
        return switch (gender) {
            case MASCULINE -> switch (stage) {
                case CHILD -> "boy";
                case TEEN -> "teenage boy";
                case YOUNG_ADULT -> "young man";
                case MIDDLE_AGED -> "middle-aged man";
                case ELDERLY -> "elderly man";
                case ADULT, UNKNOWN -> "man";
            };
            case FEMININE -> switch (stage) {
                case CHILD -> "girl";
                case TEEN -> "teenage girl";
                case YOUNG_ADULT -> "young woman";
                case MIDDLE_AGED -> "middle-aged woman";
                case ELDERLY -> "elderly woman";
                case ADULT, UNKNOWN -> "woman";
            };
            case UNSPECIFIED -> {
                String person = switch (stage) {
                    case CHILD -> "child";
                    case TEEN -> "teenager";
                    case YOUNG_ADULT -> "young adult";
                    case MIDDLE_AGED -> "middle-aged person";
                    case ELDERLY -> "elderly person";
                    case ADULT, UNKNOWN -> "person";
                };
                String modifier = rawGender == null ? "" : rawGender.strip().toLowerCase(Locale.ROOT);
                yield modifier.isEmpty() ? person : modifier + " " + person;
            }
        };
    }

    /**
     * The age adjective of a stage noun ("teenage boy", "elderly man"), empty
     * for stages whose noun splits no further. Only for a known presentation;
     * an unspecified one keeps its whole noun.
     */
    static String ageAdjective(Gender gender, Stage stage) {
        if (gender == Gender.UNSPECIFIED) return "";
        return switch (stage) {
            case TEEN -> "teenage";
            case MIDDLE_AGED -> "middle-aged";
            case ELDERLY -> "elderly";
            default -> "";
        };
    }

    /** The person word of a stage, without its age adjective. */
    static String personNoun(Gender gender, Stage stage) {
        return switch (gender) {
            case MASCULINE -> switch (stage) {
                case CHILD, TEEN -> "boy";
                default -> "man";
            };
            case FEMININE -> switch (stage) {
                case CHILD, TEEN -> "girl";
                default -> "woman";
            };
            case UNSPECIFIED -> switch (stage) {
                case CHILD -> "child";
                case TEEN -> "teenager";
                case YOUNG_ADULT -> "young adult";
                default -> "person";
            };
        };
    }

    /** Stages whose noun already says the age, making the digits redundant. */
    static boolean nounCarriesAge(Stage stage) {
        return stage == Stage.TEEN || stage == Stage.MIDDLE_AGED || stage == Stage.ELDERLY;
    }

    /** The full subject phrase: "an 18-year-old young man", "a teenage boy". */
    static String lead(Gender gender, Stage stage, Integer ageYears, String rawGender) {
        String noun = noun(gender, stage, rawGender);
        if (nounCarriesAge(stage) || ageYears == null || ageYears < 0) return withArticle(noun);
        return PromptEnhancer.aged(ageYears) + " " + noun;
    }

    /** Short cues that repeat the presentation and age after the subject noun. */
    static String cues(Gender gender, Stage stage) {
        boolean adult = stage != Stage.CHILD && stage != Stage.TEEN;
        String presentation = switch (gender) {
            case MASCULINE -> adult ? "male, masculine features" : "male";
            case FEMININE -> adult ? "female, feminine features" : "female";
            case UNSPECIFIED -> "";
        };
        String age = switch (stage) {
            case MIDDLE_AGED -> "mature face";
            case ELDERLY -> "aged face, wrinkled skin";
            default -> "";
        };
        return PromptEnhancer.joinTags(presentation, age);
    }

    /** The opposite presentation and age, for the negative prompt. */
    static String negative(Gender gender, Stage stage) {
        String presentation = switch (gender) {
            case MASCULINE -> "woman, female, girl, feminine, breasts";
            case FEMININE -> "man, male, boy, masculine, beard, mustache";
            case UNSPECIFIED -> "";
        };
        String age = switch (stage) {
            case CHILD, TEEN, YOUNG_ADULT -> "old, elderly, wrinkles";
            case MIDDLE_AGED -> "young, youthful, teenager";
            case ELDERLY -> "young, youthful, smooth skin, teenager";
            case ADULT, UNKNOWN -> "";
        };
        return PromptEnhancer.joinTags(presentation, age);
    }

    static String withArticle(String phrase) {
        return "aeiou".indexOf(phrase.charAt(0)) >= 0 ? "an " + phrase : "a " + phrase;
    }
}
