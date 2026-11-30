package com.eonmux.chatllm.services;

import com.eonmux.chatllm.agents.AgentContext;
import com.eonmux.chatllm.agents.AgentResult;
import com.eonmux.chatllm.agents.ConfidantAgent;
import com.eonmux.chatllm.config.AppConfig;
import com.eonmux.chatllm.utils.Base64Helper;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Lets characters start private conversations. After a group round settles,
 * and only when the cooldown since the last character-started conversation
 * has passed, the {@link ConfidantAgent} decides whether a present character
 * takes the player who last spoke aside. The chosen character then writes its
 * own opening line through the private reply path.
 */
@Slf4j
@ApplicationScoped
public class PrivateInitiativeService {

    /** Recent shared lines the decision reads. */
    static final int SCENE_LINES = 12;
    /** Shared lines fetched to find {@link #SCENE_LINES} that every present character witnessed. */
    static final int SCENE_WINDOW = 40;

    @Inject
    Pool pool;
    @Inject
    Vertx vertx;
    @Inject
    AppConfig config;
    @Inject
    AgentModelConfigService modelConfigService;
    @Inject
    PrivateMessageService privateMessageService;

    private final Set<String> considering = ConcurrentHashMap.newKeySet();
    private volatile ConfidantAgent agent;

    /** The player who last spoke to the group, and how many group rounds since a character last took them aside. */
    record Gate(String playerId, String playerName, long roundsSince) {
    }

    /** Fire-and-forget: consider a private opening after a settled group round. */
    public void considerAfterRound(String conversationId) {
        if (!config.isPrivateCharacterInitiative() || conversationId == null || !considering.add(conversationId)) {
            return;
        }
        gate(conversationId)
            .chain(gate -> gate == null || gate.roundsSince() < config.getPrivateInitiativeCooldownRounds()
                ? Uni.createFrom().<JsonObject>nullItem()
                : decide(conversationId, gate))
            .eventually(() -> considering.remove(conversationId))
            .subscribe().with(
                ignored -> { },
                error -> log.warn("[confidant] Private initiative check failed for {}: {}",
                    conversationId, error.getMessage()));
    }

    Uni<Gate> gate(String conversationId) {
        return pool.preparedQuery("""
                SELECT
                  (SELECT COUNT(*) FROM message m
                    WHERE m.conversationId = ? AND m.role = 'user' AND m.privateCharacterId IS NULL
                      AND m.isDeleted = FALSE
                      AND m.seq > COALESCE((SELECT MAX(o.seq) FROM message o
                            WHERE o.conversationId = ? AND o.privateCharacterId IS NOT NULL
                              AND JSON_UNQUOTE(JSON_EXTRACT(o.agentMetadata, '$.privateOpening')) = 'true'), 0)
                  ) AS roundsSince,
                  p.ownerId AS playerId, p.displayName AS playerName
                FROM (SELECT ownerId, displayName FROM message
                      WHERE conversationId = ? AND role = 'user' AND privateCharacterId IS NULL
                        AND isDeleted = FALSE AND ownerId IS NOT NULL
                      ORDER BY seq DESC LIMIT 1) p
                """)
            .execute(Tuple.of(conversationId, conversationId, conversationId))
            .map(rows -> {
                if (rows.size() == 0) return null;
                Row row = rows.iterator().next();
                Long rounds = row.getLong("roundsSince");
                return new Gate(row.getString("playerId"), row.getString("playerName"), rounds == null ? 0 : rounds);
            });
    }

    private Uni<JsonObject> decide(String conversationId, Gate gate) {
        return presentCast(conversationId)
            .chain(cast -> {
                // A private word only means something with others in the room.
                if (cast.size() < 2) return Uni.createFrom().<JsonObject>nullItem();
                List<String> ids = new ArrayList<>();
                JsonObject names = new JsonObject();
                JsonObject descriptions = new JsonObject();
                for (int i = 0; i < cast.size(); i++) {
                    JsonObject member = cast.getJsonObject(i);
                    ids.add(member.getString("id"));
                    names.put(member.getString("id"), member.getString("name"));
                    descriptions.put(member.getString("id"), member.getString("description"));
                }
                return recentScene(conversationId, ids).chain(scene -> {
                    AgentContext context = AgentContext.builder()
                        .conversationId(conversationId)
                        .userId(gate.playerId())
                        .playerName(gate.playerName())
                        .characterIdsInScene(ids)
                        .characterNames(names)
                        .characterDescriptions(descriptions)
                        .recentMessages(scene)
                        .build();
                    return agent().run(context).map(AgentResult::getStructuredOutput);
                });
            })
            .invoke(decision -> {
                if (decision == null || !Boolean.TRUE.equals(decision.getValue("whisper"))) return;
                log.info("[confidant] {} takes the player aside in {}", decision.getString("characterId"),
                    conversationId);
                privateMessageService.requestReply(conversationId, decision.getString("characterId"),
                    gate.playerId(), decision.getString("reason"));
            });
    }

    private Uni<JsonArray> presentCast(String conversationId) {
        return pool.preparedQuery("""
                SELECT ch.characterUUID AS id, ch.name, ch.description
                FROM conversation_character cc JOIN `character` ch ON ch.characterUUID = cc.characterId
                WHERE cc.conversationId = ? AND cc.isActive = TRUE
                  AND (cc.isIntroduced = TRUE OR cc.isIntroduced IS NULL)
                ORDER BY cc.turnOrder
                """)
            .execute(Tuple.of(conversationId))
            .map(rows -> {
                JsonArray cast = new JsonArray();
                for (Row row : rows) {
                    cast.add(new JsonObject().put("id", row.getString("id")).put("name", row.getString("name"))
                        .put("description", row.getString("description")));
                }
                return cast;
            });
    }

    /**
     * The latest shared lines that every present character witnessed. The
     * chosen character's reason is written from these lines, so it can never
     * carry something that character did not see.
     */
    private Uni<JsonArray> recentScene(String conversationId, List<String> cast) {
        return pool.preparedQuery("SELECT content, role, displayName, isBase64Encoded, audience FROM ("
                + "SELECT content, role, displayName, isBase64Encoded, audience, seq FROM message "
                + "WHERE conversationId = ? AND isDeleted = FALSE AND " + MessageVisibility.shared("")
                + " ORDER BY seq DESC LIMIT ?) recent ORDER BY seq ASC")
            .execute(Tuple.of(conversationId, SCENE_WINDOW))
            .map(rows -> {
                JsonArray lines = new JsonArray();
                for (Row row : rows) {
                    if (!witnessedByAll(row.getValue("audience"), cast)) continue;
                    String content = row.getString("content");
                    if (Boolean.TRUE.equals(row.getBoolean("isBase64Encoded"))) {
                        content = Base64Helper.decodeIfBase64(content);
                    }
                    lines.add(new JsonObject().put("content", content).put("role", row.getString("role"))
                        .put("displayName", row.getString("displayName")));
                }
                while (lines.size() > SCENE_LINES) lines.remove(0);
                return lines;
            });
    }

    /** A NULL audience is everyone; otherwise every cast member must be listed. */
    static boolean witnessedByAll(Object audience, List<String> cast) {
        if (audience == null) return true;
        JsonArray present;
        try {
            present = audience instanceof JsonArray array ? array : new JsonArray(audience.toString());
        } catch (RuntimeException malformed) {
            return false;
        }
        return present.getList().containsAll(cast);
    }

    private ConfidantAgent agent() {
        ConfidantAgent current = agent;
        if (current == null) {
            current = new ConfidantAgent(vertx, pool, config, modelConfigService);
            agent = current;
        }
        return current;
    }
}
