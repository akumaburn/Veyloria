package com.eonmux.chatllm.utils;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class OpeningCastHierarchyTest {

    private static OpeningCastSelector.Candidate member(String id, String role,
                                                        String station, String domain, String power) {
        return new OpeningCastSelector.Candidate(id, id, 0, role, role, station, domain, power);
    }

    @Test void oneRulerAmongOutsidersIsPenalized() {
        List<OpeningCastSelector.Candidate> academy =
                List.of(member("dean", "Headmaster", "ruler", "Academy", "seasoned"),
                        member("prof", "Professor", "established", "Academy", "capable"),
                        member("student", "Student", "commoner", "Academy", "weak"));
        List<OpeningCastSelector.Candidate> mixed =
                List.of(member("dean", "Headmaster", "ruler", "Academy", "seasoned"),
                        member("rogue", "Outlaw thief", "outcast", "Street", "capable"),
                        member("soldier", "Mercenary", "commoner", "Guild", "seasoned"));
        assertTrue(OpeningCastSelector.hierarchyPenalty(mixed)
                > OpeningCastSelector.hierarchyPenalty(academy));
    }

    @Test void aCoherentGroupIsNotPenalized() {
        List<OpeningCastSelector.Candidate> party =
                List.of(member("knight", "Knight", "established", "Guild", "seasoned"),
                        member("rogue", "Scout", "commoner", "Guild", "capable"),
                        member("healer", "Herbalist", "commoner", "Guild", "capable"));
        assertEquals(0.0, OpeningCastSelector.hierarchyPenalty(party));
    }

    @Test void twoRulersAreASummitNotAScene() {
        List<OpeningCastSelector.Candidate> summit =
                List.of(member("king", "King", "ruler", "Court", "seasoned"),
                        member("dean", "Dean", "ruler", "Academy", "seasoned"));
        assertTrue(OpeningCastSelector.hierarchyPenalty(summit) > 0);
    }

    @Test void unknownTiersCostNothing() {
        List<OpeningCastSelector.Candidate> legacy =
                List.of(new OpeningCastSelector.Candidate("a", "A", 0, "Hunter", "Hunter"),
                        new OpeningCastSelector.Candidate("b", "B", 0, "Sailor", "Sailor"));
        assertEquals(0.0, OpeningCastSelector.hierarchyPenalty(legacy));
    }

    @Test void selectionPrefersAPlausibleGroupOverAContradictoryOne() {
        OpeningCastSelector.Candidate dean = member("dean", "Headmaster of the academy", "ruler", "Academy", "seasoned");
        OpeningCastSelector.Candidate prof = member("prof", "Professor of history", "established", "Academy", "capable");
        OpeningCastSelector.Candidate student = member("student", "First-year student", "commoner", "Academy", "weak");
        OpeningCastSelector.Candidate rogue = member("rogue", "Outlaw thief on the run", "outcast", "Street", "capable");
        // An academy scenario fits a coherent academy group better than one
        // mixing the headmaster with a street outlaw.
        List<String> chosen = OpeningCastSelector.select(
                List.of(dean, prof, student, rogue), Map.of(),
                "Academy term begins: professors and students gather in the hall", 3);
        assertEquals(3, chosen.size());
        assertFalse(chosen.contains("dean") && chosen.contains("rogue"),
                "the headmaster and the outlaw should not share the opening: " + chosen);
    }
}
