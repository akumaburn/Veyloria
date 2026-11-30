package com.eonmux.chatllm.utils;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class CharacterProfileLimitsTest {

    @Test void theTextWidthsMatchTheCharacterColumns() {
        assertEquals(Map.of("gender", 60, "pronouns", 40, "height", 60, "build", 80,
                "hair", 120, "eyes", 80, "nationality", 80, "stationDomain", 60),
                CharacterProfileLimits.TEXT_FIELD_MAX);
    }

    @Test void generatedTextIsStrippedCutAndBlankBecomesNull() {
        assertEquals("Japanese", CharacterProfileLimits.fitGenerated("nationality", "  Japanese "));
        assertEquals(80, CharacterProfileLimits.fitGenerated("nationality", "x".repeat(300)).length());
        assertNull(CharacterProfileLimits.fitGenerated("eyes", "   "));
        assertNull(CharacterProfileLimits.fitGenerated("eyes", null));
    }

    @Test void cuttingNeverSplitsASurrogatePair() {
        String emoji = "😀";
        String fitted = CharacterProfileLimits.fitGenerated("pronouns", emoji.repeat(41));
        assertEquals(40, fitted.codePointCount(0, fitted.length()));
        assertFalse(java.lang.Character.isHighSurrogate(fitted.charAt(fitted.length() - 1)));
    }

    @Test void generatedScoresAreClampedIntoTheSharedRange() {
        assertEquals(1, CharacterProfileLimits.clampAttribute(-4));
        assertEquals(20, CharacterProfileLimits.clampAttribute(99));
        assertEquals(12, CharacterProfileLimits.clampAttribute(12));
    }

    @Test void userInputOutsideTheLimitsIsRejectedWithTheFieldName() {
        var tooLong = assertThrows(IllegalArgumentException.class,
                () -> CharacterProfileLimits.validateInput(Map.of("gender", "g".repeat(61))));
        assertEquals("Gender must be 60 characters or fewer.", tooLong.getMessage());
        var tooStrong = assertThrows(IllegalArgumentException.class,
                () -> CharacterProfileLimits.validateInput(Map.of("strength", 21)));
        assertEquals("Strength must be between 1 and 20.", tooStrong.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> CharacterProfileLimits.validateInput(Map.of("ageYears", -1)));
        assertDoesNotThrow(() -> CharacterProfileLimits.validateInput(
                Map.of("gender", "g".repeat(60), "strength", 20, "charisma", 1, "ageYears", 0)));
    }
}
