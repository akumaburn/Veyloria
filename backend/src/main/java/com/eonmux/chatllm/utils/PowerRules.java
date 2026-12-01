package com.eonmux.chatllm.utils;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The hierarchy of power: what a character can do. One shared vocabulary so
 * generation, prompts, and the UI speak the same tiers.
 *
 * <p>Power is capability, not status: a legendary swordsman can be an
 * outcast, and a king can be frail. It is mostly static over a story — it
 * changes through events (training, wounds, revelations), not through talk.
 */
public final class PowerRules {

    /** Tiers from weakest to strongest, in display and comparison order. */
    public static final List<String> TIERS =
            List.of("weak", "capable", "seasoned", "elite", "legendary");

    /** Role words that mark a profession of arms or crafts of consequence. */
    private static final Set<String> POWER_WORDS = Set.copyOf(List.of(
            "archmage", "legend", "champion", "general", "high", "master", "elder",
            "grand", "chief", "captain", "commander", "warlord", "sorcerer", "battle",
            "veteran", "elite", "knight", "assassin", "inquisitor", "swordmaster"));

    /** Role words that mark untrained or sheltered walks of life. */
    private static final Set<String> WEAK_WORDS = Set.copyOf(List.of(
            "student", "apprentice", "trainee", "novice", "intern", "errand",
            "servant", "farmhand", "squire", "cadet", "freshman", "aide"));

    private PowerRules() {
    }

    /** The canonical lowercase tier name, or null when the value is not a tier. */
    public static String canonical(String value) {
        if (value == null || value.isBlank()) return null;
        String lower = value.strip().toLowerCase(Locale.ROOT);
        return TIERS.contains(lower) ? lower : null;
    }

    /**
     * The tier a generated character implies, from the average of its base
     * attributes and its role's wording. Attribute averages of 10 are an
     * ordinary person; the extremes are rare by the generation rules.
     */
    public static String derive(Integer strength, Integer dexterity, Integer constitution,
                                Integer intelligence, Integer wisdom, Integer charisma,
                                String roleText) {
        int known = 0, total = 0;
        for (Integer score : new Integer[]{strength, dexterity, constitution,
                intelligence, wisdom, charisma}) {
            if (score != null) {
                known++;
                total += score;
            }
        }
        double average = known == 0 ? 10.0 : (double) total / known;
        String role = roleText == null ? "" : roleText.toLowerCase(Locale.ROOT);

        boolean strongRole = containsAny(role, POWER_WORDS);
        boolean weakRole = containsAny(role, WEAK_WORDS);

        if (average >= 16.5) return strongRole ? "legendary" : "elite";
        if (average >= 14.0) return strongRole ? "elite" : "seasoned";
        if (average >= 11.5) return weakRole ? "capable" : "seasoned";
        if (average >= 8.5) return weakRole ? "weak" : "capable";
        return "weak";
    }

    /**
     * The tier above, or null at the top. Used when a story event promotes
     * someone and the UI offers the next step.
     */
    public static String next(String tier) {
        String canonical = canonical(tier);
        if (canonical == null) return null;
        int index = TIERS.indexOf(canonical);
        return index >= 0 && index + 1 < TIERS.size() ? TIERS.get(index + 1) : null;
    }

    /** 1-5 rank of the tier, 0 when unknown; for sorting only. */
    public static int rank(String tier) {
        String canonical = canonical(tier);
        if (canonical == null) return 0;
        return TIERS.indexOf(canonical) + 1;
    }

    /**
     * Whole-word match only: a plain substring would read "dr" inside
     * "children", "high" inside "highland", or "elder" inside "elderly".
     */
    private static boolean containsAny(String value, Set<String> words) {
        if (value == null || value.isBlank()) return false;
        for (String token : value.toLowerCase(Locale.ROOT).split("[^\\p{L}]+")) {
            if (words.contains(token)) return true;
        }
        return false;
    }
}
