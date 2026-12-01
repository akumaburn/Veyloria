package com.eonmux.chatllm.utils;

import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The hierarchy of order: a character's standing in a social pecking order,
 * plus the domain that pecking order belongs to.
 *
 * <p>Stations only compare inside one domain: a dean outranks a student at
 * the academy, a captain outranks a rating on a ship, but a dean and a
 * captain meeting in a tavern outrank nobody. That is why every station
 * carries a domain label, and why cross-domain scenes have no rank axis at
 * all. A character may hold at most one station; the story's primary world
 * is the one that counts.
 */
public final class StationRules {

    /** Stations from lowest to highest, in display and comparison order. */
    public static final List<String> STATIONS =
            List.of("outcast", "commoner", "established", "prominent", "ruler");

    /** Role words that mark the top of a hierarchy. */
    private static final Set<String> RULER_WORDS = Set.copyOf(List.of(
            "king", "queen", "prince", "princess", "emperor", "empress", "ruler",
            "lord", "lady", "baron", "count", "countess", "duke", "duchess", "governor",
            "president", "chancellor", "headmaster", "headmistress", "dean",
            "admiral", "captain", "commander", "chief", "priestess", "archpriest",
            "sheriff", "minister", "bishop", "abbot", "abbess"));

    /** Role words that mark the trusted middle. */
    private static final Set<String> ESTABLISHED_WORDS = Set.copyOf(List.of(
            "professor", "lecturer", "doctor", "officer", "sergeant",
            "lieutenant", "merchant", "guild", "priest", "scholar", "artisan",
            "innkeeper", "blacksmith", "physician", "magistrate", "secretary"));

    /** Role words that mark the bottom of a hierarchy. */
    private static final Set<String> OUTCAST_WORDS = Set.copyOf(List.of(
            "outcast", "exile", "beggar", "criminal", "thief", "pirate", "fugitive",
            "traitor", "outlaw", "vagrant", "disgraced", "pariah", "prostitute"));

    private StationRules() {
    }

    /** The canonical lowercase station, or null when the value is not one. */
    public static String canonical(String value) {
        if (value == null || value.isBlank()) return null;
        String lower = value.strip().toLowerCase(Locale.ROOT);
        return STATIONS.contains(lower) ? lower : null;
    }

    /** The station above, or null at the top; the UI's promotion hint. */
    public static String next(String station) {
        String canonical = canonical(station);
        if (canonical == null) return null;
        int index = STATIONS.indexOf(canonical);
        return index >= 0 && index + 1 < STATIONS.size() ? STATIONS.get(index + 1) : null;
    }

    /** 1-5 rank of the station, 0 when unknown; for sorting only. */
    public static int rank(String station) {
        String canonical = canonical(station);
        if (canonical == null) return 0;
        return STATIONS.indexOf(canonical) + 1;
    }

    /**
     * The station a generated character implies from its role's wording.
     * Nothing known means a commoner: the default person in most worlds.
     */
    public static String derive(String roleText) {
        String role = roleText == null ? "" : roleText.toLowerCase(Locale.ROOT);
        if (containsAny(role, OUTCAST_WORDS)) return "outcast";
        if (containsAny(role, RULER_WORDS)) return "ruler";
        if (containsAny(role, ESTABLISHED_WORDS)) return "established";
        return "commoner";
    }

    /** Capitalized form for labels: "Prominent", "Ruler". */
    public static String display(String station) {
        String canonical = canonical(station);
        if (canonical == null) return station == null ? "" : station.strip();
        return Character.toUpperCase(canonical.charAt(0)) + canonical.substring(1);
    }

    /**
     * Whole-word match only: a plain substring would read "count" inside
     * "accountant" or "elder" inside "elderly".
     */
    private static boolean containsAny(String value, Set<String> words) {
        if (value == null || value.isBlank()) return false;
        for (String token : value.toLowerCase(Locale.ROOT).split("[^\\p{L}]+")) {
            if (words.contains(token)) return true;
        }
        return false;
    }
}
