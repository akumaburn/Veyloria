package com.eonmux.chatllm.messaging;

import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;

import java.util.HashMap;
import java.util.Map;

/**
 * Prompt pieces for private conversations between a player and one character
 * inside a group scene.
 *
 * <p>A character's history mixes shared lines (the ones it witnessed) with
 * all of its private conversations; private lines carry {@code private: true}
 * and the {@code privateUserId} of the player in that conversation. Each
 * private line is labelled with who it was between, so the character keeps
 * every conversation apart: from the group, and from the other players.
 */
final class PrivateTurnPrompt {

    private PrivateTurnPrompt() {}

    /** Added to a group turn whose history holds private lines. */
    static final String GROUP_TURN_RULE = """
            Lines marked "privately" were said between you and one person alone. Nobody else here heard them, \
            including your own private answers. In front of the group, do not repeat or hint at them unless \
            your character deliberately chooses to reveal them.""";

    /** True when any line of the history is private. */
    static boolean hasPrivateLines(JsonArray history) {
        if (history == null) return false;
        for (int i = 0; i < history.size(); i++) {
            if (history.getJsonObject(i).getBoolean("private", false)) return true;
        }
        return false;
    }

    /**
     * Relabels private lines for a group turn. They become labelled context
     * ("[Amir, privately to you]: ..."), never a player turn to answer and
     * never one of the character's own group turns.
     */
    static JsonArray forGroupTurn(JsonArray history) {
        Map<String, String> players = playerNames(history);
        JsonArray result = new JsonArray();
        for (int i = 0; i < history.size(); i++) {
            JsonObject line = history.getJsonObject(i);
            if (!line.getBoolean("private", false)) {
                result.add(line);
                continue;
            }
            result.add(line.copy().put("role", "system").put("displayName", privateLabel(line, players)));
        }
        return result;
    }

    /**
     * Shapes a private turn's conversation with one player. That player's
     * lines are marked, the character's own lines in this conversation stay
     * its own turns, and its other private conversations are labelled with
     * the other player's name. The last message is always addressed to the
     * character, so the model answers this player.
     *
     * @param userId  the player this private turn answers
     * @param opening the reason the character starts the conversation, or
     *                null when answering the player
     */
    static JsonArray conversation(JsonArray history, String characterId, String userId, String playerName,
                                  String opening) {
        Map<String, String> players = playerNames(history);
        JsonArray messages = new JsonArray();
        String player = nameOr(playerName, "The player");
        for (int i = 0; i < history.size(); i++) {
            JsonObject line = history.getJsonObject(i);
            String role = line.getString("role");
            String content = line.getString("content", "");
            boolean priv = line.getBoolean("private", false);
            boolean thisThread = priv && userId != null && userId.equals(line.getString("privateUserId"));
            boolean own = isOwn(line, characterId);
            if (own && (!priv || thisThread)) {
                messages.add(message("assistant", content));
                continue;
            }
            String speaker;
            if (priv && !thisThread) {
                speaker = privateLabel(line, players);
            } else if ("user".equals(role)) {
                speaker = nameOr(line.getString("displayName"), player) + (priv ? ", privately" : "");
            } else {
                speaker = nameOr(line.getString("displayName"), "system".equals(role) ? "Narrator" : "Someone");
            }
            messages.add(message("user", "[" + speaker + "]: " + content));
        }
        boolean answersPlayer = opening == null && !history.isEmpty()
                && lastLineIsFromPlayer(history.getJsonObject(history.size() - 1), userId);
        if (!answersPlayer) {
            messages.add(message("user", opening != null
                    ? "(You draw " + player + " aside, out of the others' hearing. Speak to them now.)"
                    : "(" + player + " is waiting for your private answer.)"));
        }
        return messages;
    }

    /** The private-conversation rules appended to the character's system prompt. */
    static String rules(String characterName, String playerName, String voice, String castPresence,
                        String opening) {
        String name = nameOr(characterName, "your character");
        String player = nameOr(playerName, "the player");
        StringBuilder rules = new StringBuilder("\n\n=== PRIVATE CONVERSATION ===\n")
                .append("You are ").append(name).append(", speaking privately with ").append(player)
                .append(". Nobody else can hear or see this exchange.\n")
                .append("""
                        This is not a turn in the group scene. Do not narrate the scene, do not speak or act for \
                        anyone else, and do not move anyone. Stay where you are.
                        """)
                .append("Lines marked \"").append(player).append(", privately\" and your own replies are this ")
                .append("conversation. Lines marked \"privately to you\" or \"privately to\" someone else are your ")
                .append("other private conversations: ").append(player)
                .append(" did not hear them, so keep them to yourself unless you choose to share them.\n")
                .append("""
                        Every other line happened in front of the people you were with at the time; you know \
                        nothing you did not witness or were not told.
                        Answer in character, the way this character speaks in confidence: guarded, candid, or \
                        conspiratorial as fits them. Keep it to one short paragraph.
                        You may keep secrets, ask for discretion, or say what you would never say in front of the \
                        group. Never write the word "player"; use their name or "you". Do not prefix the reply with \
                        your name.
                        """);
        if (voice != null && !voice.isBlank()) rules.append("Your voice: ").append(voice.strip()).append('\n');
        if (castPresence != null && !castPresence.isBlank()) rules.append(castPresence.strip()).append('\n');
        if (opening != null && !opening.isBlank()) {
            rules.append("You chose to start this private conversation: ").append(opening.strip())
                    .append("\nOpen it now: draw ").append(player)
                    .append(" aside in a way that fits the moment and say what you came to say.\n");
        }
        return rules.toString();
    }

    /** "Amir, privately to you" for the player's line, "You, privately to Amir" for the character's own. */
    private static String privateLabel(JsonObject line, Map<String, String> players) {
        boolean fromPlayer = "user".equals(line.getString("role"));
        if (fromPlayer) return nameOr(line.getString("displayName"), "Someone") + ", privately to you";
        String other = players.get(line.getString("privateUserId"));
        return other == null ? "You, privately" : "You, privately to " + other;
    }

    /** Each private conversation's player name, from that player's own lines. */
    private static Map<String, String> playerNames(JsonArray history) {
        Map<String, String> names = new HashMap<>();
        for (int i = 0; i < history.size(); i++) {
            JsonObject line = history.getJsonObject(i);
            String userId = line.getString("privateUserId");
            String name = line.getString("displayName");
            if (userId != null && "user".equals(line.getString("role")) && name != null && !name.isBlank()) {
                names.put(userId, name.strip());
            }
        }
        return names;
    }

    private static boolean lastLineIsFromPlayer(JsonObject last, String userId) {
        return last.getBoolean("private", false) && "user".equals(last.getString("role"))
                && userId != null && userId.equals(last.getString("privateUserId"));
    }

    private static boolean isOwn(JsonObject line, String characterId) {
        return "assistant".equals(line.getString("role"))
                && characterId != null && characterId.equals(line.getString("characterId"));
    }

    private static JsonObject message(String role, String content) {
        return new JsonObject().put("role", role).put("content", content);
    }

    private static String nameOr(String name, String fallback) {
        return name == null || name.isBlank() ? fallback : name.strip();
    }
}
