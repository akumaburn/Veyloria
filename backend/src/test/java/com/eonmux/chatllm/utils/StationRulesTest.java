package com.eonmux.chatllm.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class StationRulesTest {

    @Test void vocabularyIsCanonicalAndCaseInsensitive() {
        assertEquals("ruler", StationRules.canonical("Ruler"));
        assertEquals("commoner", StationRules.canonical(" commoner "));
        assertNull(StationRules.canonical("archmage"));
        assertNull(StationRules.canonical(""));
        assertNull(StationRules.canonical(null));
    }

    @Test void rolesImpliedByWording() {
        assertEquals("ruler", StationRules.derive("Headmaster of Thornwall Academy"));
        assertEquals("ruler", StationRules.derive("Ship's Captain"));
        assertEquals("established", StationRules.derive("Professor of History"));
        assertEquals("established", StationRules.derive("Guild merchant"));
        assertEquals("outcast", StationRules.derive("Disgraced knight turned exile"));
        assertEquals("commoner", StationRules.derive("First-year student"));
        assertEquals("commoner", StationRules.derive(""));
        assertEquals("commoner", StationRules.derive(null));
    }

    @Test void orderingAndPromotion() {
        assertEquals(5, StationRules.rank("ruler"));
        assertEquals(1, StationRules.rank("outcast"));
        assertEquals(0, StationRules.rank("nonsense"));
        assertEquals("established", StationRules.next("commoner"));
        assertNull(StationRules.next("ruler"));
        assertNull(StationRules.next(null));
    }

    @Test void displayCapitalizes() {
        assertEquals("Prominent", StationRules.display("prominent"));
        assertEquals("Shipwright", StationRules.display("Shipwright"));
    }
}
