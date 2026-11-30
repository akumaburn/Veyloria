package com.eonmux.chatllm.services;

/**
 * SQL rules for who may see a message in a group conversation.
 *
 * <p>A message is either shared or private. A shared message
 * ({@code privateCharacterId IS NULL}) belongs to the group timeline; its
 * {@code audience} records the characters who were present when it was sent
 * (NULL means everyone). A private message is one turn of a direct
 * conversation between one human player ({@code privateUserId}) and one
 * character ({@code privateCharacterId}).
 *
 * <ul>
 *   <li>A player sees every shared message and their own private threads.</li>
 *   <li>A character knows the shared messages it was present for, its own
 *       lines, and its private threads.</li>
 *   <li>Group machinery (turn taking, narration, knowledge extraction, the
 *       group timeline) uses shared messages only.</li>
 * </ul>
 *
 * <p>Each fragment takes a table alias and documents its positional
 * parameters, which the caller binds in order.
 */
public final class MessageVisibility {

    private MessageVisibility() {}

    /**
     * Scalar subquery yielding the ids of the characters present in a
     * conversation as a JSON array, or NULL when none are. Binds one
     * parameter: the conversation id. Use as the {@code audience} value of a
     * shared message insert.
     */
    public static final String AUDIENCE_SNAPSHOT =
        "(SELECT JSON_ARRAYAGG(cc.characterId) FROM conversation_character cc "
            + "WHERE cc.conversationId = ? AND cc.isActive = TRUE "
            + "AND (cc.isIntroduced = TRUE OR cc.isIntroduced IS NULL))";

    /** Shared messages only. No parameters. */
    public static String shared(String alias) {
        return prefix(alias) + "privateCharacterId IS NULL";
    }

    /** Shared messages plus the viewer's own private threads. Binds one parameter: the user id. */
    public static String visibleToUser(String alias) {
        String a = prefix(alias);
        return "(" + a + "privateUserId IS NULL OR " + a + "privateUserId = ?)";
    }

    /**
     * What one character knows: its private threads, its own lines, and the
     * shared messages it was present for. Binds three parameters, all the
     * character id.
     */
    public static String knownByCharacter(String alias) {
        String a = prefix(alias);
        return "(" + a + "privateCharacterId = ? OR (" + a + "privateCharacterId IS NULL AND ("
            + a + "audience IS NULL OR " + a + "characterId = ? OR JSON_CONTAINS("
            + a + "audience, JSON_QUOTE(?)))))";
    }

    /**
     * Copy the private-thread columns of a message row onto the model.
     * Rows from queries that do not select them are left untouched.
     */
    public static void applyPrivateFields(io.vertx.mutiny.sqlclient.Row row,
                                          com.eonmux.chatllm.models.Message message) {
        applyPrivateFields(row.getDelegate(), message);
    }

    /** {@link #applyPrivateFields(io.vertx.mutiny.sqlclient.Row, com.eonmux.chatllm.models.Message)} for core rows. */
    public static void applyPrivateFields(io.vertx.sqlclient.Row row, com.eonmux.chatllm.models.Message message) {
        message.setPrivateCharacterId(uuidColumn(row, "privateCharacterId"));
        message.setPrivateUserId(uuidColumn(row, "privateUserId"));
    }

    private static java.util.UUID uuidColumn(io.vertx.sqlclient.Row row, String column) {
        if (row.getColumnIndex(column) < 0) return null;
        String value = row.getString(column);
        return value == null || value.isBlank() ? null : java.util.UUID.fromString(value);
    }

    private static String prefix(String alias) {
        return alias == null || alias.isEmpty() ? "" : alias + ".";
    }
}
