package com.eonmux.chatllm.agents;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ConfidantAgentTest {

    private static final String ELARA = "11111111-1111-1111-1111-111111111111";
    private static final String BRAM = "22222222-2222-2222-2222-222222222222";

    private static AgentContext context() {
        return AgentContext.builder()
            .playerName("Amir")
            .characterIdsInScene(List.of(ELARA, BRAM))
            .characterNames(new JsonObject().put(ELARA, "Elara").put(BRAM, "Bram"))
            .characterDescriptions(new JsonObject().put(ELARA, "A wary spy."))
            .recentMessages(new JsonArray()
                .add(new JsonObject().put("role", "user").put("displayName", "Amir").put("content", "Who poisoned him?"))
                .add(new JsonObject().put("role", "system").put("content", "The candles gutter.")))
            .build();
    }

    @Test void aWhisperMustNameAPresentCharacterAndAReason() {
        assertTrue(ConfidantAgent.validDecision(new JsonObject().put("whisper", true)
            .put("characterId", ELARA).put("reason", "She saw Bram near the cup."), context()));
        assertTrue(ConfidantAgent.validDecision(new JsonObject().put("whisper", false), context()));

        assertFalse(ConfidantAgent.validDecision(new JsonObject().put("whisper", true)
            .put("characterId", "33333333-3333-3333-3333-333333333333").put("reason", "x"), context()),
            "a character who is not present cannot whisper");
        assertFalse(ConfidantAgent.validDecision(new JsonObject().put("whisper", true)
            .put("characterId", ELARA).put("reason", " "), context()), "a whisper needs a reason");
        assertFalse(ConfidantAgent.validDecision(new JsonObject().put("whisper", "true")
            .put("characterId", ELARA).put("reason", "x"), context()), "only a boolean counts");
        assertFalse(ConfidantAgent.validDecision(new JsonObject().put("whisper", false)
            .put("characterId", ELARA), context()), "a refusal carries no whisper payload");
        assertFalse(ConfidantAgent.validDecision(new JsonObject().put("whisper", true)
            .put("characterId", ELARA).put("reason", "x").put("message", "hi"), context()),
            "no fields beyond the schema");
    }

    @Test void theDecisionKeepsOnlyTheSchemaFieldsAndAClippedReason() {
        JsonObject whisper = ConfidantAgent.decision(new JsonObject().put("whisper", true)
            .put("characterId", ELARA).put("reason", "  " + "r".repeat(300) + " "));
        assertEquals(ELARA, whisper.getString("characterId"));
        assertTrue(whisper.getString("reason").length() <= ConfidantAgent.MAX_DESCRIPTION_CHARS + 1);
        assertEquals(new JsonObject().put("whisper", false),
            ConfidantAgent.decision(new JsonObject().put("whisper", false)));
    }

    @Test void thePromptListsThePresentCastAndTheRecentScene() {
        String prompt = ConfidantAgent.userPrompt(context());
        assertTrue(prompt.contains(ELARA + " | Elara: A wary spy."), prompt);
        assertTrue(prompt.contains(BRAM + " | Bram\n"), prompt);
        assertTrue(prompt.contains("[Amir]: Who poisoned him?"), prompt);
        assertTrue(prompt.contains("[Narrator]: The candles gutter."), prompt);
    }
}
