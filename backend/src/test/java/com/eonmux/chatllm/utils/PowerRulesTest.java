package com.eonmux.chatllm.utils;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PowerRulesTest {

    @Test void vocabularyIsCanonical() {
        assertEquals("legendary", PowerRules.canonical("Legendary"));
        assertNull(PowerRules.canonical("ruler"));
        assertNull(PowerRules.canonical(null));
    }

    @Test void attributesDriveTheTier() {
        // An ordinary person: all 10s.
        assertEquals("capable", PowerRules.derive(10, 10, 10, 10, 10, 10, "Merchant"));
        // Heroic scores make a seasoned soldier.
        assertEquals("seasoned", PowerRules.derive(17, 16, 16, 15, 14, 13, "Soldier"));
        // The same scores in a command role read as elite.
        assertEquals("elite", PowerRules.derive(17, 16, 16, 15, 14, 13, "Knight Captain"));
        // Heroic scores with a grand role reach the top.
        assertEquals("legendary", PowerRules.derive(18, 17, 17, 16, 16, 15, "Battle Champion"));
        // Low scores stay weak even with a strong word.
        assertEquals("weak", PowerRules.derive(6, 6, 6, 6, 6, 6, "Master Swordsman"));
        // A student with average scores is untrained.
        assertEquals("weak", PowerRules.derive(9, 9, 9, 9, 9, 9, "First-year student"));
        // No scores at all assumes an ordinary person.
        assertEquals("capable", PowerRules.derive(null, null, null, null, null, null, "Innkeeper"));
    }

    @Test void wordsOnlyMatchWhole() {
        // "master" inside "headmaster" or "high" inside "highland" must not
        // strengthen a weak character.
        assertEquals("capable", PowerRules.derive(11, 11, 11, 11, 11, 11, "Highland shepherd"));
        // "aide" is a weak word whole; "headmaster" is not in the power set.
        assertEquals("weak", PowerRules.derive(11, 11, 11, 11, 11, 11, "Headmaster's aide"));
        assertEquals("elite", PowerRules.derive(15, 15, 15, 15, 15, 15, "Master of the guild"));
    }

    @Test void orderingAndPromotion() {
        assertEquals(5, PowerRules.rank("legendary"));
        assertEquals(0, PowerRules.rank("nonsense"));
        assertEquals("elite", PowerRules.next("seasoned"));
        assertNull(PowerRules.next("legendary"));
    }
}
