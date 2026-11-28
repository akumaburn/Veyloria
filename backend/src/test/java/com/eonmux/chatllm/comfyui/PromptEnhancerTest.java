package com.eonmux.chatllm.comfyui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Prompt-identity tests: the per-character fragment must make two distinct
 * characters produce distinct prompts, which is what keeps ComfyUI's
 * execution cache from serving one rendered sheet to the whole roster.
 */
class PromptEnhancerTest {

    private PromptEnhancer.CharacterProfile profile(String name, String hair, String eyes,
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

    private PromptEnhancer.CharacterProfile nat(String nationality, String gender, Integer age) {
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
    void distinctCharactersYieldDistinctFragments() {
        PromptEnhancer.CharacterProfile viper =
            profile("Viper", "black hair", "ice-blue eyes", "female", 34, "lean", null,
                "Corporate Assassin. A silent killer in the employ of Zenith Corp.");
        PromptEnhancer.CharacterProfile jinx =
            profile("Jinx", "pink hair", "green eyes", "female", 28, "athletic", null,
                "Rail-yard demolition crew chief with a taste for controlled burns.");

        String a = PromptEnhancer.identityFragment(viper);
        String b = PromptEnhancer.identityFragment(jinx);
        assertNotEquals(a, b, "two roster members must not share an identity fragment");
        assertTrue(a.contains("Viper"));
        assertTrue(b.contains("Jinx"));
        assertTrue(a.contains("black hair"));
        assertTrue(b.contains("green eyes"));
    }

    @Test
    void skipsNullFields() {
        PromptEnhancer.CharacterProfile minimal =
            profile("Ezra", null, null, null, null, null, null, "Quiet dockhand.");
        String frag = PromptEnhancer.identityFragment(minimal);
        assertTrue(frag.contains("Ezra"));
        assertTrue(frag.contains("Quiet dockhand"));
        assertFalse(frag.contains("null"));
        assertFalse(frag.contains(", ,"));
    }

    @Test
    void nameOnlyWhenNoOtherFields() {
        PromptEnhancer.CharacterProfile nameOnly = profile("Lyra", null, null, null, null, null, null, null);
        assertEquals("Lyra", PromptEnhancer.identityFragment(nameOnly));
    }

    @Test
    void ageRenderedAsYearsOld() {
        PromptEnhancer.CharacterProfile aged = profile("Mara", null, null, null, 41, null, null, null);
        assertTrue(PromptEnhancer.identityFragment(aged).contains("41 years old"));
    }

    @Test
    void longDescriptionIsTruncated() {
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 50; i++) big.append("very long descriptive phrase number ").append(i).append(" ");
        PromptEnhancer.CharacterProfile longDesc =
            profile("Tessa", null, null, null, null, null, null, big.toString());
        String frag = PromptEnhancer.identityFragment(longDesc);
        assertTrue(frag.length() < 400, "identity fragment stays bounded: " + frag.length());
    }

    @Test
    void nationalityLeadFrontLoadsAgeAndGender() {
        PromptEnhancer.CharacterProfile yuki =
            profile("Yuki", "black hair", null, "Female", 34, null, "Japanese", null);
        String frag = PromptEnhancer.identityFragment(yuki);
        assertTrue(frag.startsWith("a 34-year-old Japanese female,"),
            "the nationality lead must open the fragment: " + frag);
        assertFalse(frag.contains(" years old"), "age folds into the lead and must not repeat: " + frag);
        assertEquals(1, count(frag, "female"), "gender folds into the lead and must not repeat: " + frag);
    }

    @Test
    void nationalityLeadCoversMissingAgeAndGender() {
        assertEquals("", PromptEnhancer.nationalityLead(nat(null, "Woman", 34)));
        assertEquals("Japanese", PromptEnhancer.nationalityLead(nat("Japanese", null, null)));
        assertEquals("Japanese woman", PromptEnhancer.nationalityLead(nat("Japanese", "Woman", null)));
        assertEquals("a 34-year-old Japanese person", PromptEnhancer.nationalityLead(nat("Japanese", null, 34)));
    }

    @Test
    void missingNationalityKeepsTheLegacyTagOrder() {
        PromptEnhancer.CharacterProfile mara = profile("Mara", null, null, "Woman", 41, null, null, null);
        String frag = PromptEnhancer.identityFragment(mara);
        assertTrue(frag.startsWith("Mara, Woman, 41 years old"),
            "without a nationality the fragment keeps its original tag order: " + frag);
    }
}
