package com.eonmux.chatllm.comfyui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SDXL prompt assembly: subject first, one fixed portrait framing, physical
 * traits with their nouns, clothing from the appearance, and no invented
 * names, scene state, or duplicated quality words.
 */
class PromptEnhancerTest {

    private static PromptEnhancer.CharacterProfile profile(String name, String hair, String eyes,
                                                           String gender, Integer age, String build,
                                                           String nationality, String description) {
        PromptEnhancer.CharacterProfile p = new PromptEnhancer.CharacterProfile();
        p.name = name;
        p.hair = hair;
        p.eyes = eyes;
        p.gender = gender;
        p.ageYears = age;
        p.build = build;
        p.nationality = nationality;
        p.description = description;
        return p;
    }

    private static PromptEnhancer.CharacterProfile elara() {
        PromptEnhancer.CharacterProfile p = profile("Elara Vane", "Ash-blonde, often messy", "Grey", "Woman", 18,
            "Slender and tense", "Thornwallian",
            "Second-Year Student, House Cinder. A prodigy in elemental theory who struggles with social dynamics, "
                + "Elara is a sharp-tongued student of House Cinder who has begun noticing the cracks in the academy’s ancient wards.");
        p.appearance = "Wears the standard House Cinder grey robes, often stained with ink. Her posture is rigid, "
            + "shoulders hunched as if trying to take up less space. She carries a worn leather-bound journal everywhere.";
        return p;
    }

    private static PromptEnhancer.CharacterProfile nat(String nationality, String gender, Integer age) {
        PromptEnhancer.CharacterProfile p = new PromptEnhancer.CharacterProfile();
        p.nationality = nationality;
        p.gender = gender;
        p.ageYears = age;
        return p;
    }

    private static int count(String haystack, String needle) {
        int count = 0, index = 0;
        while ((index = haystack.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    @Test
    void qualityTagsLeadAndTheSubjectFollowsBeforeTheFraming() {
        String prompt = PromptEnhancer.portraitPrompt(elara(), "");
        // Early tokens weigh most: style first, then the subject and its cues
        // beside it, then the fixed framing.
        assertTrue(prompt.startsWith(PromptEnhancer.QUALITY_SUFFIX + ", an 18-year-old Thornwallian young woman, "
            + "female, feminine features, " + PromptEnhancer.PORTRAIT_FRAMING), prompt);
        assertTrue(prompt.endsWith(PromptEnhancer.PORTRAIT_SETTING), prompt);
    }

    @Test
    void portraitGivesTraitsTheirNounsAndUsesTheAppearance() {
        String prompt = PromptEnhancer.portraitPrompt(elara(), "");
        assertTrue(prompt.contains("ash-blonde hair, often messy"), prompt);
        assertTrue(prompt.contains("grey eyes"), prompt);
        assertTrue(prompt.contains("slender and tense build"), prompt);
        assertTrue(prompt.contains("House Cinder grey robes"), prompt);
        // Sentence-case grammar words read as prose; they are lowercased.
        assertFalse(prompt.contains("Wears standard"), prompt);
        assertTrue(prompt.contains("wears standard"), prompt);
        assertFalse(prompt.contains("prodigy"), "backstory stays out when an appearance exists: " + prompt);
    }

    @Test
    void portraitLeavesOutTheNameAndRepeatsNoQualityWord() {
        String prompt = PromptEnhancer.portraitPrompt(elara(), "");
        assertFalse(prompt.contains("Elara"), prompt);
        // One aesthetic tag family, stated once.
        assertEquals(1, count(prompt, "best quality"), prompt);
        assertEquals(1, count(prompt, "sharp focus"), prompt);
        assertFalse(prompt.contains("photorealistic"), prompt);
        assertFalse(prompt.contains(", ,"), prompt);
        assertTrue(prompt.length() < 660, "portrait prompt stays compact: " + prompt.length());
    }

    @Test
    void portraitIsIdenticalOnEveryRender() {
        assertEquals(PromptEnhancer.portraitPrompt(elara(), ""), PromptEnhancer.portraitPrompt(elara(), ""));
    }

    @Test
    void portraitNegativeRejectsOtherFramings() {
        assertTrue(PromptEnhancer.PORTRAIT_NEGATIVE.contains("full body"));
        assertTrue(PromptEnhancer.PORTRAIT_NEGATIVE.contains("back view"));
        assertTrue(PromptEnhancer.PORTRAIT_NEGATIVE.endsWith(PromptEnhancer.BASE_NEGATIVE));
    }

    @Test
    void subjectDescriptionCarriesNoShotOrQualityWords() {
        String subject = PromptEnhancer.subjectDescription(elara());
        assertTrue(subject.startsWith("an 18-year-old Thornwallian young woman, female, feminine features"), subject);
        assertFalse(subject.contains("portrait"), subject);
        assertFalse(subject.contains("photorealistic"), subject);
        assertEquals("", PromptEnhancer.subjectDescription(null));
    }

    @Test
    void missingProfileStillYieldsAFramedPortrait() {
        String prompt = PromptEnhancer.portraitPrompt(null, "");
        assertTrue(prompt.startsWith(PromptEnhancer.QUALITY_SUFFIX + ", a person, "
            + PromptEnhancer.PORTRAIT_FRAMING), prompt);
        assertTrue(PromptEnhancer.portraitNegative(null, "").endsWith(PromptEnhancer.PORTRAIT_NEGATIVE));
    }

    @Test
    void distinctCharactersYieldDistinctFragments() {
        String a = PromptEnhancer.identityFragment(
            profile("Viper", "black hair", "ice-blue eyes", "female", 34, "lean", null, "Corporate Assassin."));
        String b = PromptEnhancer.identityFragment(
            profile("Jinx", "pink hair", "green eyes", "female", 28, "athletic", null, "Demolition crew chief."));
        assertNotEquals(a, b);
        assertTrue(a.contains("black hair"), a);
        assertTrue(b.contains("green eyes"), b);
        assertFalse(a.contains("Viper"), "invented names mean nothing to SDXL: " + a);
    }

    @Test
    void skipsNullFields() {
        String frag = PromptEnhancer.identityFragment(
            profile("Ezra", null, null, null, null, null, null, "Quiet dockhand."));
        assertEquals("a person, Quiet dockhand", frag);
    }

    @Test
    void ageAndGenderFormTheLeadWithoutANationality() {
        assertEquals("a 41-year-old woman", PromptEnhancer.subjectLead(nat(null, "Woman", 41)));
        assertEquals("a woman", PromptEnhancer.subjectLead(nat(null, "Woman", null)));
        assertEquals("a person", PromptEnhancer.subjectLead(nat(null, null, null)));
    }

    @Test
    void longDescriptionIsTruncatedAtAPhraseBoundary() {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 50; i++) big.append("very long descriptive phrase number ").append(i).append(". ");
        String detail = PromptEnhancer.visualDetail(profile("Tessa", null, null, null, null, null, null, big.toString()));
        assertTrue(detail.length() <= PromptEnhancer.PORTRAIT_DETAIL_CHARS, detail);
        assertFalse(detail.endsWith(","), detail);
    }

    @Test
    void nationalityLeadFrontLoadsAgeAndGender() {
        String frag = PromptEnhancer.identityFragment(
            profile("Yuki", "black hair", null, "Female", 34, null, "Japanese", null));
        assertTrue(frag.startsWith("a 34-year-old Japanese woman,"), frag);
        assertEquals(1, count(frag, "female"), frag);
    }

    @Test
    void nationalityLeadCoversMissingAgeAndGender() {
        assertEquals("", PromptEnhancer.nationalityLead(nat(null, "Woman", 34)));
        assertEquals("a Japanese person", PromptEnhancer.nationalityLead(nat("Japanese", null, null)));
        assertEquals("a Japanese woman", PromptEnhancer.nationalityLead(nat("Japanese", "Woman", null)));
        assertEquals("a 34-year-old Japanese person", PromptEnhancer.nationalityLead(nat("Japanese", null, 34)));
    }

    @Test
    void dottedOrEmptyTraitsAreDropped() {
        assertEquals("", PromptEnhancer.withNoun("...", "hair", "hair"));
        assertEquals("", PromptEnhancer.withNoun(" . ", "eye", "eyes"));
    }

    @Test
    void nationalityPhrasesStayReadableAcrossAges() {
        // Age adjectives precede the nationality; the digits would be redundant.
        assertEquals("a teenage Thornwall boy",
            PromptEnhancer.nationalityLead(nat("Thornwall", "Man", 17)));
        assertEquals("an elderly Japanese man",
            PromptEnhancer.nationalityLead(nat("Japanese", "Man", 68)));
        assertEquals("a 34-year-old Japanese woman",
            PromptEnhancer.nationalityLead(nat("Japanese", "Woman", 34)));
    }

    @Test
    void traitNounsAreAddedOnlyWhenMissing() {
        assertEquals("grey eyes", PromptEnhancer.withNoun("Grey", "eye", "eyes"));
        assertEquals("green eyes", PromptEnhancer.withNoun("green eyes", "eye", "eyes"));
        assertEquals("black hair, braided", PromptEnhancer.withNoun("Black, braided.", "hair", "hair"));
        assertEquals("", PromptEnhancer.withNoun("  ", "hair", "hair"));
    }

    @Test
    void ageTakesTheArticleItIsSpokenWith() {
        assertEquals("an 18-year-old", PromptEnhancer.aged(18));
        assertEquals("an 8-year-old", PromptEnhancer.aged(8));
        assertEquals("an 11-year-old", PromptEnhancer.aged(11));
        assertEquals("an 80-year-old", PromptEnhancer.aged(80));
        assertEquals("a 34-year-old", PromptEnhancer.aged(34));
        assertEquals("a 1-year-old", PromptEnhancer.aged(1));
        assertEquals("an 8000-year-old", PromptEnhancer.aged(8000));
        assertEquals("a 1100-year-old", PromptEnhancer.aged(1100));
        assertEquals("an 11000-year-old", PromptEnhancer.aged(11000));
        assertEquals("an 18000-year-old", PromptEnhancer.aged(18000));
        assertEquals("a 110000-year-old", PromptEnhancer.aged(110000));
    }

    @Test
    void aManIsPromptedAsMaleAndNeverAsFemale() {
        PromptEnhancer.CharacterProfile p = profile("Thaddeus Grey", "Gray, thinning", "Brown", "Man", 18,
            "Average", "Thornwall", "First-year student.");
        String prompt = PromptEnhancer.portraitPrompt(p, "");
        assertTrue(prompt.contains("young man"), prompt);
        assertTrue(prompt.contains("male, masculine features"), prompt);
        assertFalse(prompt.contains("woman"), prompt);
        assertFalse(prompt.contains("female, feminine"), prompt);
        String negative = PromptEnhancer.portraitNegative(p, "");
        assertTrue(negative.contains("woman, female, girl"), negative);
        assertTrue(negative.contains("full body"), negative);
    }

    @Test
    void ageShowsInTheNounAndTheNegative() {
        PromptEnhancer.CharacterProfile elder = profile("Bramwick", "White", null, "Man", 68, null, null, null);
        assertTrue(PromptEnhancer.portraitPrompt(elder, "").contains("elderly man"), "68 reads as elderly");
        assertTrue(PromptEnhancer.portraitPrompt(elder, "").contains("wrinkled skin"));
        assertTrue(PromptEnhancer.portraitNegative(elder, "").contains("young, youthful"));

        PromptEnhancer.CharacterProfile teen = profile("Caelum", "Dark", null, "Man", 17, null, null, null);
        String teenPrompt = PromptEnhancer.portraitPrompt(teen, "");
        assertTrue(teenPrompt.contains("teenage boy"), teenPrompt);
        assertTrue(PromptEnhancer.portraitNegative(teen, "").contains("old, elderly"));
    }

    @Test
    void pronounsSpeakWhenGenderIsBlank() {
        assertEquals(SubjectPresentation.Gender.FEMININE,
            SubjectPresentation.gender("", "she/her"));
        assertEquals(SubjectPresentation.Gender.MASCULINE,
            SubjectPresentation.gender("", "he/him"));
        assertEquals(SubjectPresentation.Gender.UNSPECIFIED,
            SubjectPresentation.gender("", "they/them"));
        assertEquals(SubjectPresentation.Gender.UNSPECIFIED, SubjectPresentation.gender(null, null));
        // A nonbinary gender is kept as the modifier on a person noun.
        assertEquals("a 20-year-old non-binary young adult",
            SubjectPresentation.lead(SubjectPresentation.Gender.UNSPECIFIED,
                SubjectPresentation.Stage.YOUNG_ADULT, 20, "Non-binary"));
        assertEquals("a young adult",
            SubjectPresentation.lead(SubjectPresentation.Gender.UNSPECIFIED,
                SubjectPresentation.Stage.YOUNG_ADULT, null, null));
    }

    @Test
    void narrativeKeepsWordsEndingInArticles() {
        String text = PromptEnhancer.narrativeToPrompt("Elara is a student of the academy. She is tense.");
        assertEquals("Elara is student of academy, tense", text);
    }
}
