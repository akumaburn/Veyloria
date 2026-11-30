package com.eonmux.chatllm.services;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MessageVisibilityTest {

    private static long placeholders(String sql) {
        return sql.chars().filter(c -> c == '?').count();
    }

    @Test void sharedHasNoParameters() {
        assertEquals("m.privateCharacterId IS NULL", MessageVisibility.shared("m"));
        assertEquals("privateCharacterId IS NULL", MessageVisibility.shared(""));
        assertEquals(0, placeholders(MessageVisibility.shared("m")));
    }

    @Test void aViewerSeesSharedMessagesAndTheirOwnThreads() {
        String sql = MessageVisibility.visibleToUser("m");
        assertEquals("(m.privateUserId IS NULL OR m.privateUserId = ?)", sql);
        assertEquals(1, placeholders(sql));
    }

    @Test void aCharacterKnowsItsThreadsItsLinesAndWhatItWitnessed() {
        String sql = MessageVisibility.knownByCharacter("m");
        assertEquals(3, placeholders(sql), "callers bind the character id three times");
        assertTrue(sql.contains("m.privateCharacterId = ?"), sql);
        assertTrue(sql.contains("m.audience IS NULL"), "legacy rows without an audience stay known");
        assertTrue(sql.contains("JSON_CONTAINS(m.audience, JSON_QUOTE(?))"), sql);
        assertTrue(sql.contains("m.characterId = ?"), "a character always knows its own lines");
    }

    @Test void theAudienceSnapshotTakesThePresentCast() {
        String sql = MessageVisibility.AUDIENCE_SNAPSHOT;
        assertEquals(1, placeholders(sql));
        assertTrue(sql.contains("cc.isActive = TRUE"), sql);
        assertTrue(sql.contains("cc.isIntroduced = TRUE OR cc.isIntroduced IS NULL"), sql);
    }

    @Test void privateChannelsAreScopedToOnePlayer() {
        assertEquals("conversation:c1:private:u1:message-stream", PrivateMessageChannels.stream("c1", "u1"));
        assertNotEquals(PrivateMessageChannels.stream("c1", "u1"), PrivateMessageChannels.stream("c1", "u2"));
    }
}
