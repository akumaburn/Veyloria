package com.eonmux.chatllm.agents;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PromptNamesTest {
    private static final String ELARA = "1736588d-91c2-45e1-87c3-d385ef5311a2";
    private static final String SILAS = "ad345c43-93ae-4078-9bfa-75197964b769";
    private static final String PLAYER = "30a4b21a-4613-4b1d-b132-0455f81b46bd";

    private static AgentContext openingScene() {
        JsonObject journal = new JsonObject()
                .put("inventoryId", "0b7c9f6e-1111-4b1d-b132-0455f81b46bd")
                .put("conversationId", "83646d2a-d8b5-4a1f-81d7-2711a49220d7")
                .put("characterId", ELARA)
                .put("itemName", "Ink-stained journal")
                .put("quantity", 1)
                .put("isEquipped", false);
        return AgentContext.builder()
                .userId(PLAYER)
                .playerName("Amir")
                .characterIdsInScene(List.of(ELARA, SILAS))
                .characterNames(new JsonObject().put(ELARA, "Elara Vane").put(SILAS, "Professor Silas Vane"))
                .characterSheet(new JsonObject()
                        .put(ELARA, new JsonObject().put("inventory", new JsonArray().add(journal)))
                        .put(SILAS, new JsonObject().put("inventory", new JsonArray()))
                        .put("user:" + PLAYER, new JsonObject().put("inventory", new JsonArray())))
                .inventoryActions(new JsonArray().add(new JsonObject()
                        .put("actionId", "a1")
                        .put("action", "transfer")
                        .put("details", new JsonObject()
                                .put("fromCharacterId", SILAS)
                                .put("toCharacterId", ELARA)
                                .put("itemName", "Staff"))))
                .build();
    }

    @Test void theNarratorSeesInventoriesByNameAndNeverAnId() {
        StringBuilder prompt = new StringBuilder();
        InventoryPrompt.appendReadable(prompt, openingScene());
        String text = prompt.toString();

        assertTrue(text.contains("\"Elara Vane\""), text);
        assertTrue(text.contains("\"Professor Silas Vane\""), text);
        assertTrue(text.contains("\"Amir (the player)\""), text);
        assertTrue(text.contains("Ink-stained journal"), text);
        assertTrue(text.contains("\"fromCharacter\" : \"Professor Silas Vane\""), text);
        assertTrue(text.contains("\"toCharacter\" : \"Elara Vane\""), text);
        assertFalse(text.matches("(?s).*[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}.*"), text);
        assertFalse(text.contains("inventoryId"), text);
    }

    @Test void theAccountantKeepsTheIdsItMustAnswerWith() {
        StringBuilder prompt = new StringBuilder();
        InventoryPrompt.appendCommittedActions(prompt, openingScene());

        assertTrue(prompt.toString().contains(ELARA), prompt.toString());
        assertTrue(prompt.toString().contains("user:" + PLAYER), prompt.toString());
    }

    @Test void theNarratorPromptNamesEveryoneInTheOpening() {
        StringBuilder prompt = new StringBuilder();
        AgentContext context = openingScene();
        InventoryPrompt.appendReadable(prompt, context);
        NarratorAgent.appendCharactersInScene(prompt, context);

        assertFalse(prompt.toString().contains(ELARA), prompt.toString());
        assertFalse(prompt.toString().contains(SILAS), prompt.toString());
        assertTrue(prompt.toString().contains("- Elara Vane"), prompt.toString());
    }

    @Test void aMissingNameIsLabelledWithoutExposingTheId() {
        AgentContext context = AgentContext.builder()
                .characterIdsInScene(List.of(ELARA))
                .characterNames(new JsonObject())
                .build();
        StringBuilder prompt = new StringBuilder();
        NarratorAgent.appendCharactersInScene(prompt, context);

        assertEquals(PromptNames.UNNAMED, PromptNames.nameOf(context, ELARA));
        assertTrue(prompt.toString().contains("- " + PromptNames.UNNAMED), prompt.toString());
        assertFalse(prompt.toString().contains(ELARA), prompt.toString());
    }

    @Test void ownersWithTheSameNameStayDistinct() {
        AgentContext context = AgentContext.builder()
                .characterNames(new JsonObject().put("a", "Guard").put("b", "Guard"))
                .build();
        JsonObject sheets = new JsonObject()
                .put("a", new JsonArray().add("Spear"))
                .put("b", new JsonArray().add("Shield"));

        JsonObject readable = PromptNames.readableSheets(context, sheets);

        assertEquals(2, readable.size());
        assertTrue(readable.containsKey("Guard"), readable.encode());
        assertTrue(readable.containsKey("Guard (2)"), readable.encode());
    }
}
