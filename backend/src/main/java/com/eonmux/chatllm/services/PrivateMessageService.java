package com.eonmux.chatllm.services;

import com.eonmux.chatllm.models.Message;
import com.eonmux.chatllm.models.MessagePagination;
import com.eonmux.chatllm.models.PrivateThread;
import com.eonmux.chatllm.utils.ServiceHelper;
import com.eonmux.chatllm.utils.ValidationHelper;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Private conversations between one player and one character inside a group
 * conversation. Only that player and that character know them; see
 * {@link MessageVisibility}.
 */
@Slf4j
@ApplicationScoped
public class PrivateMessageService {

    static final String NOT_FOUND = "Conversation not found or access denied";
    static final String NOT_PRESENT = "That character isn't here to talk to privately.";
    static final String STARTING = "The story is still starting. Try again in a moment.";
    static final int MAX_PAGE = 100;

    @Inject
    Pool pool;
    @Inject
    Vertx vertx;
    @Inject
    ServiceHelper serviceHelper;
    @Inject
    MessageService messageService;
    @Inject
    MessageRateLimiter rateLimiter;

    /**
     * Save the player's private message to a present character and ask the
     * character for a private reply. Fails when the caller has no access to
     * the conversation, the conversation is not a group or roleplay, or the
     * character is not present in it.
     */
    public Uni<Message> send(String conversationId, String characterId, String userId, String displayName,
                             String content) {
        String text = content == null ? "" : content.strip();
        if (text.isEmpty()) return Uni.createFrom().failure(new IllegalArgumentException("Message content cannot be empty"));
        if (text.length() > ValidationHelper.MAX_MESSAGE_LENGTH) {
            return Uni.createFrom().failure(new IllegalArgumentException(
                "Message exceeds maximum length of " + ValidationHelper.MAX_MESSAGE_LENGTH + " characters"));
        }
        if (!isUuid(conversationId) || !isUuid(characterId)) {
            return Uni.createFrom().failure(new IllegalArgumentException(NOT_FOUND));
        }
        String messageId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        // Each private message asks for a reply, so it shares the message budget.
        return Uni.createFrom().completionStage(() -> rateLimiter.check(userId).toCompletionStage())
            .chain(remaining -> pool.preparedQuery("""
                SELECT c.groupState,
                       (SELECT COUNT(*) FROM conversation_character cc
                         WHERE cc.conversationId = c.conversationGUID AND cc.characterId = ?
                           AND cc.isActive = TRUE AND (cc.isIntroduced = TRUE OR cc.isIntroduced IS NULL)) AS present
                FROM conversation c
                LEFT JOIN conversation_participant cp
                    ON c.conversationGUID = cp.conversation_id AND cp.user_id = ? AND cp.is_active = TRUE
                WHERE c.conversationGUID = ? AND (c.isGroupChat = TRUE OR c.isRoleplay = TRUE)
                  AND (c.ownerId = ? OR cp.user_id = ?)
                """)
            .execute(Tuple.of(characterId, userId, conversationId, userId, userId)))
            .chain(rows -> {
                if (rows.size() == 0) return Uni.createFrom().failure(new IllegalArgumentException(NOT_FOUND));
                Row row = rows.iterator().next();
                if ("INITIALIZING".equals(row.getString("groupState"))) {
                    return Uni.createFrom().failure(new IllegalStateException(STARTING));
                }
                Long present = row.getLong("present");
                if (present == null || present == 0) {
                    return Uni.createFrom().failure(new IllegalArgumentException(NOT_PRESENT));
                }
                return pool.preparedQuery("""
                        INSERT INTO message (messageUUID, conversationId, ownerId, content, role, displayName,
                                             privateCharacterId, privateUserId, createdAt)
                        VALUES (?, ?, ?, ?, 'user', ?, ?, ?, ?)
                        """)
                    .execute(Tuple.tuple().addValue(messageId).addValue(conversationId).addValue(userId)
                        .addValue(text).addValue(displayName).addValue(characterId).addValue(userId).addValue(now));
            })
            .chain(ignored -> pool.preparedQuery("SELECT * FROM message WHERE messageUUID = ?")
                .execute(Tuple.of(messageId)))
            .map(rows -> messageService.mapRowToMessage(rows.iterator().next()))
            .invoke(message -> requestReply(conversationId, characterId, userId, null));
    }

    /**
     * Ask a character for a private turn with a player: a reply, or, with an
     * {@code opening} reason, a conversation the character starts.
     */
    public void requestReply(String conversationId, String characterId, String userId, String opening) {
        JsonObject request = new JsonObject()
            .put("conversationId", conversationId)
            .put("characterId", characterId)
            .put("userId", userId);
        if (opening != null) request.put("opening", opening);
        vertx.eventBus().send(PrivateMessageChannels.RESPOND, request);
    }

    /** The caller's private threads in a conversation, newest activity first. */
    public Uni<List<PrivateThread>> threads(String conversationId, String userId) {
        return requireAccess(conversationId, userId)
            .chain(ignored -> pool.preparedQuery("""
                    SELECT m.*, t.messageCount FROM message m
                    JOIN (SELECT privateCharacterId, MAX(seq) AS lastSeq, COUNT(*) AS messageCount
                          FROM message
                          WHERE conversationId = ? AND privateUserId = ? AND isDeleted = FALSE
                          GROUP BY privateCharacterId) t ON m.seq = t.lastSeq
                    ORDER BY m.seq DESC
                    """)
                .execute(Tuple.of(conversationId, userId)))
            .map(rows -> {
                List<PrivateThread> threads = new ArrayList<>();
                for (Row row : rows) {
                    Message last = messageService.mapRowToMessage(row);
                    threads.add(PrivateThread.builder()
                        .characterId(row.getString("privateCharacterId"))
                        .lastMessage(last)
                        .messageCount(row.getLong("messageCount").intValue())
                        .lastSeq(last.getSeq())
                        .build());
                }
                return threads;
            });
    }

    /** One private thread of the caller, newest first, paged by the seq cursor of the oldest item. */
    public Uni<MessagePagination> messages(String conversationId, String characterId, String userId,
                                           Integer limitArg, String before) {
        int limit = Math.max(1, Math.min(limitArg == null ? 50 : limitArg, MAX_PAGE));
        Long beforeSeq;
        try {
            beforeSeq = parseCursor(before);
        } catch (IllegalArgumentException e) {
            return Uni.createFrom().failure(e);
        }
        String sql = "SELECT * FROM message WHERE conversationId = ? AND privateUserId = ? AND privateCharacterId = ? "
            + "AND isDeleted = FALSE" + (beforeSeq != null ? " AND seq < ?" : "") + " ORDER BY seq DESC LIMIT ?";
        Tuple params = Tuple.tuple().addValue(conversationId).addValue(userId).addValue(characterId);
        if (beforeSeq != null) params.addValue(beforeSeq);
        params.addValue(limit + 1);
        return requireAccess(conversationId, userId)
            .chain(ignored -> pool.preparedQuery(sql).execute(params))
            .map(rows -> {
                List<Message> items = new ArrayList<>();
                for (Row row : rows) items.add(messageService.mapRowToMessage(row));
                boolean hasMore = items.size() > limit;
                List<Message> page = hasMore ? new ArrayList<>(items.subList(0, limit)) : items;
                String cursor = page.isEmpty() || page.get(page.size() - 1).getSeq() == null
                    ? null : String.valueOf(page.get(page.size() - 1).getSeq());
                return MessagePagination.builder().items(page).hasMore(hasMore).cursor(cursor).build();
            });
    }

    private Uni<Void> requireAccess(String conversationId, String userId) {
        if (!isUuid(conversationId)) return Uni.createFrom().failure(new IllegalArgumentException(NOT_FOUND));
        return serviceHelper.verifyConversationAccess(conversationId, userId)
            .chain(allowed -> allowed ? Uni.createFrom().voidItem()
                : Uni.createFrom().failure(new IllegalArgumentException(NOT_FOUND)));
    }

    private static Long parseCursor(String before) {
        if (before == null || before.isBlank()) return null;
        try {
            return Long.parseLong(before.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Invalid cursor");
        }
    }

    private static boolean isUuid(String value) {
        if (value == null) return false;
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
