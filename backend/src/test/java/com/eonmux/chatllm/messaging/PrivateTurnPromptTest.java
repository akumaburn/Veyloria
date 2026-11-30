package com.eonmux.chatllm.messaging;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PrivateTurnPromptTest {

    private static final String ELARA = "11111111-1111-1111-1111-111111111111";
    private static final String BRAM = "22222222-2222-2222-2222-222222222222";
    private static final String AMIR = "aaaaaaaa-0000-0000-0000-000000000001";
    private static final String NOOR = "aaaaaaaa-0000-0000-0000-000000000002";

    private static JsonObject line(String role, String name, String characterId, String content, boolean priv) {
        return line(role, name, characterId, content, priv ? AMIR : null);
    }

    private static JsonObject line(String role, String name, String characterId, String content, String privateUser) {
        JsonObject line = new JsonObject().put("role", role).put("displayName", name).put("content", content);
        if (characterId != null) line.put("characterId", characterId);
        if (privateUser != null) line.put("private", true).put("privateUserId", privateUser);
        return line;
    }

    @Test void privateLinesInAGroupTurnBecomeLabelledContextNotPlayerTurns() {
        JsonArray history = new JsonArray()
            .add(line("user", "Amir", null, "Evening, all.", false))
            .add(line("user", "Amir", null, "Don't trust Bram.", true))
            .add(line("assistant", "Elara", ELARA, "Noted.", true));

        JsonArray relabelled = PrivateTurnPrompt.forGroupTurn(history);

        assertEquals("user", relabelled.getJsonObject(0).getString("role"));
        JsonObject fromPlayer = relabelled.getJsonObject(1);
        assertEquals("system", fromPlayer.getString("role"),
            "a private line must not count as the player's group turn");
        assertEquals("Amir, privately to you", fromPlayer.getString("displayName"));
        JsonObject own = relabelled.getJsonObject(2);
        assertEquals("system", own.getString("role"),
            "the character's private answer must not read as one of its group turns");
        assertEquals("You, privately to Amir", own.getString("displayName"));
        assertEquals("Don't trust Bram.", history.getJsonObject(1).getString("content"));
        assertEquals("user", history.getJsonObject(1).getString("role"), "the input history stays untouched");
    }

    @Test void theGroupRuleAppliesOnlyWhenTheHistoryHasPrivateLines() {
        JsonArray shared = new JsonArray().add(line("user", "Amir", null, "Hello.", false));
        assertFalse(PrivateTurnPrompt.hasPrivateLines(shared));
        assertFalse(PrivateTurnPrompt.hasPrivateLines(null));
        assertTrue(PrivateTurnPrompt.hasPrivateLines(shared.copy().add(line("user", "Amir", null, "Psst.", true))));
    }

    @Test void aPrivateReplyAnswersThePlayersLastPrivateLine() {
        JsonArray history = new JsonArray()
            .add(line("assistant", "Bram", BRAM, "*Bram pours the wine.*", false))
            .add(line("assistant", "Elara", ELARA, "Thank you, Bram.", false))
            .add(line("user", "Amir", null, "Meet me outside later?", true));

        JsonArray conversation = PrivateTurnPrompt.conversation(history, ELARA, AMIR, "Amir", null);

        assertEquals("[Bram]: *Bram pours the wine.*", conversation.getJsonObject(0).getString("content"));
        assertEquals("assistant", conversation.getJsonObject(1).getString("role"));
        JsonObject last = conversation.getJsonObject(conversation.size() - 1);
        assertEquals("user", last.getString("role"));
        assertEquals("[Amir, privately]: Meet me outside later?", last.getString("content"));
        assertEquals(3, conversation.size(), "no cue is needed when the player spoke last");
    }

    @Test void anOpeningEndsWithACueToDrawThePlayerAside() {
        JsonArray history = new JsonArray().add(line("user", "Amir", null, "Let's eat.", false));

        JsonArray conversation = PrivateTurnPrompt.conversation(history, ELARA, AMIR, "Amir", "warn Amir about Bram");

        String cue = conversation.getJsonObject(conversation.size() - 1).getString("content");
        assertTrue(cue.contains("You draw Amir aside"), cue);
        assertEquals("user", conversation.getJsonObject(conversation.size() - 1).getString("role"));
    }

    @Test void aReplyAfterTheCharactersOwnLineStillEndsOnAUserTurn() {
        JsonArray history = new JsonArray()
            .add(line("user", "Amir", null, "Psst.", true))
            .add(line("assistant", "Elara", ELARA, "What?", true));

        JsonArray conversation = PrivateTurnPrompt.conversation(history, ELARA, AMIR, "Amir", null);

        JsonObject last = conversation.getJsonObject(conversation.size() - 1);
        assertEquals("user", last.getString("role"));
        assertTrue(last.getString("content").contains("waiting for your private answer"));
    }

    @Test void theRulesKeepTheReplyPrivateAndNameTheReason() {
        String rules = PrivateTurnPrompt.rules("Elara", "Amir", "Clipped and dry.", "PRESENT: Bram", "warn Amir");

        assertTrue(rules.contains("=== PRIVATE CONVERSATION ==="), rules);
        assertTrue(rules.contains("speaking privately with Amir"), rules);
        assertTrue(rules.contains("Nobody else can hear"), rules);
        assertTrue(rules.contains("you know nothing you did not witness"), rules);
        assertTrue(rules.contains("Your voice: Clipped and dry."), rules);
        assertTrue(rules.contains("PRESENT: Bram"), rules);
        assertTrue(rules.contains("You chose to start this private conversation: warn Amir"), rules);
        assertFalse(PrivateTurnPrompt.rules("Elara", "Amir", null, null, null).contains("You chose to start"));
    }

    @Test void anotherPlayersPrivateConversationIsLabelledAndNeverAnswered() {
        JsonArray history = new JsonArray()
            .add(line("user", "Amir", null, "Is Bram lying?", AMIR))
            .add(line("assistant", "Elara", ELARA, "I think so.", NOOR))
            .add(line("user", "Noor", null, "Help me steal the key.", NOOR));
        history.getJsonObject(1).put("content", "Tonight, by the well.");
        history.add(1, line("user", "Noor", null, "Meet me later?", NOOR));

        JsonArray conversation = PrivateTurnPrompt.conversation(history, ELARA, AMIR, "Amir", null);

        assertEquals("[Amir, privately]: Is Bram lying?", conversation.getJsonObject(0).getString("content"));
        assertEquals("[Noor, privately to you]: Meet me later?", conversation.getJsonObject(1).getString("content"));
        JsonObject ownToNoor = conversation.getJsonObject(2);
        assertEquals("user", ownToNoor.getString("role"),
            "the character's reply to Noor is not one of its turns with Amir");
        assertEquals("[You, privately to Noor]: Tonight, by the well.", ownToNoor.getString("content"));
        JsonObject last = conversation.getJsonObject(conversation.size() - 1);
        assertTrue(last.getString("content").contains("Amir is waiting for your private answer"),
            "Noor's message being last must not make Elara answer Noor in Amir's thread");
    }

    @Test void theRulesKeepOtherPrivateConversationsFromThisPlayer() {
        String rules = PrivateTurnPrompt.rules("Elara", "Amir", null, null, null);
        assertTrue(rules.contains("Lines marked \"Amir, privately\" and your own replies are this conversation"), rules);
        assertTrue(rules.contains("Amir did not hear them"), rules);
    }
}
