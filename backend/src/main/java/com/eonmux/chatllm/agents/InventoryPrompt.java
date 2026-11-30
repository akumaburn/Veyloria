package com.eonmux.chatllm.agents;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

/**
 * Current inventories and the inventory actions already applied this story.
 * The Accountant reads them keyed by id, because it answers with ids; prose
 * agents read them keyed by name, because they write for the player.
 */
final class InventoryPrompt {
    private InventoryPrompt() {}

    /** Inventories and actions keyed by id, for agents that emit ids. */
    static void appendCommittedActions(StringBuilder prompt, AgentContext context) {
        append(prompt, inventories(context.getCharacterSheet()), context.getInventoryActions());
    }

    /** Inventories and actions keyed by name, for agents that write prose. */
    static void appendReadable(StringBuilder prompt, AgentContext context) {
        JsonObject inventories = inventories(context.getCharacterSheet());
        JsonArray actions = context.getInventoryActions();
        append(prompt,
            inventories == null ? null : PromptNames.readableSheets(context, inventories),
            actions == null ? null : PromptNames.readableActions(context, actions));
    }

    private static JsonObject inventories(JsonObject sheets) {
        if (sheets == null) return null;
        JsonObject inventory = new JsonObject();
        sheets.forEach(entry -> {
            if (entry.getValue() instanceof JsonObject sheet)
                inventory.put(entry.getKey(), sheet.getJsonArray("inventory", new JsonArray()));
        });
        return inventory;
    }

    private static void append(StringBuilder prompt, JsonObject inventories, JsonArray actions) {
        if (inventories != null) {
            prompt.append("=== CURRENT INVENTORIES (authoritative) ===\n").append(inventories.encodePrettily()).append("\n\n");
        }
        if (actions == null || actions.isEmpty()) return;
        prompt.append("=== RECENT COMMITTED INVENTORY ACTIONS (newest first) ===\n")
            .append("These actions and their effects have ALREADY been applied. Do not repeat additions, consumption, transfers or stat effects. ")
            .append("They are historical facts, not requests for a new action. Current inventory sheets are authoritative.\n")
            .append(actions.encodePrettily()).append("\n\n");
    }
}
