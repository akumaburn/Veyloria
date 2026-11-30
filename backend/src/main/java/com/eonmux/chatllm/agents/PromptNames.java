package com.eonmux.chatllm.agents;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Character names for prompts whose output is read by the player.
 *
 * Character sheets, inventories, and committed actions are keyed by database
 * ids. A model that writes prose copies whatever labels its prompt uses, so a
 * prose prompt receives these records keyed by name, with id fields that point
 * at a known person replaced by that person's name and every other internal id
 * removed. Agents that must emit ids (the Accountant) keep the raw records.
 */
final class PromptNames {
    /** Shown when a character's name could not be loaded; never the raw id. */
    static final String UNNAMED = "Unnamed character";
    private static final String USER_PREFIX = "user:";

    private PromptNames() {}

    /** The character's name, or {@link #UNNAMED} when it is not known. */
    static String nameOf(AgentContext context, String characterId) {
        String name = context.getCharacterNames() == null || characterId == null
            ? null : context.getCharacterNames().getString(characterId);
        return name == null || name.isBlank() ? UNNAMED : name.strip();
    }

    /** Every id this prompt may meet, mapped to the name the player knows. */
    static Map<String, String> labels(AgentContext context) {
        Map<String, String> labels = new HashMap<>();
        if (context.getCharacterNames() != null) {
            context.getCharacterNames().forEach(entry -> {
                if (entry.getValue() instanceof String name && !name.isBlank()) {
                    labels.put(entry.getKey(), name.strip());
                }
            });
        }
        String player = playerLabel(context);
        if (context.getUserId() != null) {
            labels.put(context.getUserId(), player);
            labels.put(USER_PREFIX + context.getUserId(), player);
        }
        return labels;
    }

    /** Sheets keyed by owner name, with internal ids removed or resolved to names. */
    static JsonObject readableSheets(AgentContext context, JsonObject sheets) {
        Map<String, String> labels = labels(context);
        JsonObject readable = new JsonObject();
        Set<String> used = new HashSet<>();
        sheets.forEach(entry -> {
            String owner = ownerLabel(context, labels, entry.getKey());
            String key = owner;
            for (int suffix = 2; !used.add(key.toLowerCase(Locale.ROOT)); suffix++) {
                key = owner + " (" + suffix + ")";
            }
            readable.put(key, readableValue(entry.getValue(), labels));
        });
        return readable;
    }

    /** Committed actions with their ids resolved to names or removed. */
    static JsonArray readableActions(AgentContext context, JsonArray actions) {
        return (JsonArray) readableValue(actions, labels(context));
    }

    private static String playerLabel(AgentContext context) {
        String player = context.getPlayerName();
        return player == null || player.isBlank() ? "The player" : player.strip() + " (the player)";
    }

    private static String ownerLabel(AgentContext context, Map<String, String> labels, String key) {
        if (key.startsWith(USER_PREFIX)) return labels.getOrDefault(key, playerLabel(context));
        return labels.getOrDefault(key, UNNAMED);
    }

    private static Object readableValue(Object value, Map<String, String> labels) {
        if (value instanceof JsonObject object) {
            JsonObject readable = new JsonObject();
            object.forEach(entry -> {
                String field = entry.getKey();
                Object fieldValue = entry.getValue();
                if (fieldValue == null) return;
                if (isIdField(field)) {
                    String name = fieldValue instanceof String id ? labels.get(id) : null;
                    if (name != null) readable.put(withoutIdSuffix(field), name);
                    return;
                }
                readable.put(field, readableValue(fieldValue, labels));
            });
            return readable;
        }
        if (value instanceof JsonArray array) {
            JsonArray readable = new JsonArray();
            array.forEach(item -> readable.add(readableValue(item, labels)));
            return readable;
        }
        if (value instanceof String text && labels.containsKey(text)) {
            return labels.get(text);
        }
        return value;
    }

    private static boolean isIdField(String field) {
        return field.endsWith("Id") || field.endsWith("ID") || field.endsWith("UUID") || field.equals("id");
    }

    /** "targetCharacterId" becomes "targetCharacter"; a bare "id" becomes "name". */
    private static String withoutIdSuffix(String field) {
        if (field.equals("id")) return "name";
        if (field.endsWith("UUID")) return field.substring(0, field.length() - 4);
        return field.substring(0, field.length() - 2);
    }
}
