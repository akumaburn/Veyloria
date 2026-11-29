package com.eonmux.chatllm.messaging;

import com.eonmux.chatllm.models.Character;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CharacterProfileNormalizationTest {

    @Test void generatedProfileTextFitsItsColumnsAndKeepsNationality() {
        JsonObject generated = new JsonObject()
                .put("gender", "g".repeat(220)).put("pronouns", "  she/her  ")
                .put("hair", "h".repeat(220)).put("eyes", " ")
                .put("nationality", "Elvish (Silvermoon) " + "x".repeat(200));

        LLMBridge.normalizeProfileFields(generated);

        assertEquals(60, generated.getString("gender").length());
        assertEquals("she/her", generated.getString("pronouns"));
        assertEquals(120, generated.getString("hair").length());
        assertFalse(generated.containsKey("eyes"));
        assertEquals(80, generated.getString("nationality").length());
        assertTrue(generated.getString("nationality").startsWith("Elvish (Silvermoon)"));
    }

    @Test void generatedScoresAreClampedAndMissingScoresAreAverage() {
        JsonObject generated = new JsonObject().put("strength", 25).put("dexterity", "0").put("wisdom", 14);

        LLMBridge.normalizeProfileFields(generated);

        assertEquals(20, generated.getInteger("strength"));
        assertEquals(1, generated.getInteger("dexterity"));
        assertEquals(14, generated.getInteger("wisdom"));
        assertEquals(10, generated.getInteger("charisma"));
    }

    @Test void theTurnHandOffCarriesTheSpeakersRenderedAvatar() {
        Character speaker = Character.builder().id(UUID.randomUUID()).name("Aria")
                .avatar("http://render-host:8188/view?filename=chatllm_1.png").build();

        assertEquals("http://render-host:8188/view?filename=chatllm_1.png",
                LLMBridge.characterToJson(speaker).getString("avatar"));
    }
}
