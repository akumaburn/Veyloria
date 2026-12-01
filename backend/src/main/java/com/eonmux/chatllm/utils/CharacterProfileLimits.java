package com.eonmux.chatllm.utils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Bounds of a character's physical profile and base attributes. The text
 * widths mirror the {@code character} columns in {@code schema.sql}; the
 * attribute range is the one the character form, the card, and the LLM
 * prompts use. Generators cap their output to these bounds, and the
 * GraphQL boundary rejects user input outside them.
 */
public final class CharacterProfileLimits {

    public static final int ATTRIBUTE_MIN = 1;
    public static final int ATTRIBUTE_MAX = 20;
    public static final int AGE_MIN = 0;
    public static final int AGE_MAX = 1_000_000;

    /** The six base attributes, in card order. */
    public static final List<String> ATTRIBUTES = List.of(
            "strength", "dexterity", "constitution", "intelligence", "wisdom", "charisma");

    /** Short profile text fields and their column widths in characters. */
    public static final Map<String, Integer> TEXT_FIELD_MAX;

    static {
        Map<String, Integer> widths = new LinkedHashMap<>();
        widths.put("gender", 60);
        widths.put("pronouns", 40);
        widths.put("height", 60);
        widths.put("build", 80);
        widths.put("hair", 120);
        widths.put("eyes", 80);
        widths.put("nationality", 80);
        widths.put("stationDomain", 60);
        TEXT_FIELD_MAX = java.util.Collections.unmodifiableMap(widths);
    }

    private CharacterProfileLimits() {
    }

    /** Column width of a profile text field. */
    public static int maxLength(String field) {
        Integer max = TEXT_FIELD_MAX.get(field);
        if (max == null) throw new IllegalArgumentException("Unknown profile field: " + field);
        return max;
    }

    /**
     * Fits generated profile text into its column: stripped, cut to the
     * column width on a code-point boundary, and null when blank.
     */
    public static String fitGenerated(String field, String value) {
        if (value == null) return null;
        String clean = value.strip();
        if (clean.isEmpty()) return null;
        int max = maxLength(field);
        if (clean.codePointCount(0, clean.length()) <= max) return clean;
        return clean.substring(0, clean.offsetByCodePoints(0, max)).strip();
    }

    /** Clamps a generated attribute score into the shared range. */
    public static int clampAttribute(int score) {
        return Math.max(ATTRIBUTE_MIN, Math.min(ATTRIBUTE_MAX, score));
    }

    /**
     * Rejects user-supplied profile text longer than its column.
     *
     * @throws IllegalArgumentException with a user-facing message
     */
    public static void requireTextWithinLimit(String field, Object value) {
        if (value == null) return;
        String text = value.toString();
        int max = maxLength(field);
        if (text.codePointCount(0, text.length()) > max) {
            throw new IllegalArgumentException(label(field) + " must be " + max + " characters or fewer.");
        }
    }

    /**
     * Validates a user-supplied attribute score.
     *
     * @return the score, or null when absent
     * @throws IllegalArgumentException with a user-facing message when out of range
     */
    public static Integer requireAttributeInRange(Object value, String field) {
        if (value == null) return null;
        int score = ((Number) value).intValue();
        if (score < ATTRIBUTE_MIN || score > ATTRIBUTE_MAX) {
            throw new IllegalArgumentException(label(field) + " must be between "
                    + ATTRIBUTE_MIN + " and " + ATTRIBUTE_MAX + ".");
        }
        return score;
    }

    /**
     * Validates a user-supplied age in years.
     *
     * @return the age, or null when absent
     * @throws IllegalArgumentException with a user-facing message when out of range
     */
    public static Integer requireAgeInRange(Object value) {
        if (value == null) return null;
        int years = ((Number) value).intValue();
        if (years < AGE_MIN || years > AGE_MAX) {
            throw new IllegalArgumentException("Age must be between 0 and 1,000,000 years.");
        }
        return years;
    }

    /**
     * Validates every profile field present in a GraphQL input map: text
     * widths, age, and attribute scores.
     *
     * @throws IllegalArgumentException naming the first field out of bounds
     */
    public static void validateInput(Map<String, Object> input) {
        for (String field : TEXT_FIELD_MAX.keySet()) {
            requireTextWithinLimit(field, input.get(field));
        }
        requireTextWithinLimit("stationDomain", input.get("stationDomain"));
        requireTier(input, "station", StationRules.STATIONS);
        requireTier(input, "powerTier", PowerRules.TIERS);
        requireAgeInRange(input.get("ageYears"));
        for (String attribute : ATTRIBUTES) {
            requireAttributeInRange(input.get(attribute), attribute);
        }
    }

    /**
     * A hierarchy tier must be null, blank (an absent select value — the
     * form always sends {@code station: ''}), or a member of its shared
     * vocabulary.
     */
    private static void requireTier(Map<String, Object> input, String field, java.util.List<String> values) {
        Object value = input.get(field);
        if (value == null || value.toString().isBlank()) return;
        String text = value.toString().strip().toLowerCase(java.util.Locale.ROOT);
        if (!values.contains(text)) {
            throw new IllegalArgumentException(label(field) + " must be one of: " + String.join(", ", values));
        }
    }

    private static String label(String field) {
        return java.lang.Character.toUpperCase(field.charAt(0)) + field.substring(1);
    }
}
