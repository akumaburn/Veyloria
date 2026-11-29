package com.eonmux.chatllm.graphql.resolvers;

import com.eonmux.chatllm.utils.ServiceHelper;
import com.eonmux.chatllm.config.RoleplayEventAddresses;
import com.eonmux.chatllm.utils.Time4JHelper;
import com.eonmux.chatllm.comfyui.ComfyUIQueueManager;
import com.eonmux.chatllm.config.AppConfig;
import com.eonmux.chatllm.models.ComfyUIStatus;
import com.eonmux.chatllm.models.ComfyUIWorkflow;
import com.eonmux.chatllm.models.GeneratedImage;
import com.eonmux.chatllm.models.inputs.*;
import com.eonmux.chatllm.services.ImageGenerationService;
import com.eonmux.chatllm.services.auth.AuthContext;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.Tuple;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import com.eonmux.chatllm.graphql.auth.GraphQLAuthContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.graphql.GraphQLApi;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.eclipse.microprofile.graphql.Query;
import org.eclipse.microprofile.graphql.Mutation;
import org.eclipse.microprofile.graphql.Name;

/**
 * GraphQL resolver for ComfyUI/image generation operations.
 */
@Slf4j
@GraphQLApi
@ApplicationScoped
public class ImageResolver {

    @Inject
    Vertx vertx;
    @Inject
    Pool mysqlPool;

    @Inject
    GraphQLAuthContext graphQLAuthContext;

    @Inject
    jakarta.enterprise.inject.Instance<io.smallrye.graphql.api.Context> graphqlInputContext;

    @Inject
    ComfyUIQueueManager queueManager;

    @Inject
    ImageGenerationService imageGenerationService;

    @Inject
    AppConfig config;

    @Inject
    com.eonmux.chatllm.utils.ServiceHelper serviceHelper;

    /**
     * Verify the caller owns or actively participates in the conversation
     * before reading/creating/cancelling image-generation rows.
     */
    private Uni<Boolean> verifyConversationAccess(String conversationId, String userId) {
        return serviceHelper.verifyConversationAccess(conversationId, userId);
    }

    /**
     * Get generated images for a conversation, optionally narrowed to one
     * character (e.g. portrait lookups from a character card).
     * Schema: generatedImages(conversationId: ID!, characterId: ID, limit: Int): [GeneratedImage!]! @auth
     */
    @Query
    public CompletableFuture<List<GeneratedImage>> generatedImages(@Name("conversationId") String conversationId,
                                                                    @Name("characterId") String characterId,
                                                                    @Name("limit") Integer limit) {
        AuthContext auth = graphQLAuthContext.requireAuth();
        String userId = auth.getUserId().toString();

        final int effectiveLimit = limit != null ? limit : 50;

        CompletableFuture<List<GeneratedImage>> future = new CompletableFuture<>();

        verifyConversationAccess(conversationId, userId)
            .subscribe().with(hasAccess -> {
                if (!hasAccess) {
                    future.completeExceptionally(new RuntimeException("Conversation not found or access denied"));
                    return;
                }
                doGeneratedImages(conversationId, characterId, effectiveLimit, future);
            }, err -> {
                log.error("Failed to verify access for generatedImages conversation {}", conversationId, err);
                future.completeExceptionally(err);
            });

        return future;
    }

    private void doGeneratedImages(String conversationId, String characterId, Integer limit, CompletableFuture<List<GeneratedImage>> future) {
        String query = characterId != null && !characterId.isBlank()
            ? "SELECT * FROM generated_image WHERE conversationId = ? AND characterId = ? ORDER BY createdAt DESC LIMIT ?"
            : "SELECT * FROM generated_image WHERE conversationId = ? ORDER BY createdAt DESC LIMIT ?";
        mysqlPool.preparedQuery(query)
            .execute(characterId != null && !characterId.isBlank()
                ? Tuple.of(conversationId, characterId, limit)
                : Tuple.of(conversationId, limit))
            .invoke(rows -> {
                List<GeneratedImage> images = new ArrayList<>();
                rows.forEach(row -> {
                    String imageIdStr = row.getString("imageId");
                    String convIdStr = row.getString("conversationId");
                    String messageIdStr = row.getString("messageId");
                    String characterIdStr = row.getString("characterId");

                    // Extract metadata JSON if present
                    JsonObject metadata = null;
                    try {
                        String metadataStr = ServiceHelper.safeGetJsonText(row, "metadata");
                        if (metadataStr != null && !metadataStr.isEmpty()) {
                            metadata = new JsonObject(metadataStr);
                        }
                    } catch (Exception e) {
                        log.debug("Failed to parse metadata for image {}", imageIdStr);
                    }

                    GeneratedImage image = GeneratedImage.builder()
                        .imageId(imageIdStr != null ? UUID.fromString(imageIdStr) : null)
                        .conversationId(convIdStr != null ? UUID.fromString(convIdStr) : null)
                        .messageId(messageIdStr != null ? UUID.fromString(messageIdStr) : null)
                        .characterId(characterIdStr != null ? UUID.fromString(characterIdStr) : null)
                        .prompt(row.getString("prompt"))
                        .negativePrompt(row.getString("negativePrompt"))
                        .workflowId(row.getString("workflowId"))
                        .width(row.getInteger("width"))
                        .height(row.getInteger("height"))
                        .seed(row.getLong("seed"))
                        .filePath(row.getString("filePath"))
                        .thumbnailPath(row.getString("thumbnailPath"))
                        .metadata(metadata)
                        .createdAt(Time4JHelper.localDateTimeToString(row.getLocalDateTime("createdAt")))
                        .build();

                    images.add(image);
                });
                future.complete(images);
            })
            .onFailure().invoke(err -> {
                log.error("Failed to fetch generated images for conversation {}", conversationId, err);
                future.completeExceptionally(err);
            }).subscribe().with(ignored -> {}, future::completeExceptionally);
    }

    /**
     * Get ComfyUI connection status by querying the actual ComfyUI server.
     * Schema: comfyuiStatus: ComfyUIStatus! @auth
     */
    @Query
    public CompletableFuture<ComfyUIStatus> comfyuiStatus() {
        AuthContext auth = graphQLAuthContext.requireAuth();

        CompletableFuture<ComfyUIStatus> future = new CompletableFuture<>();

        if (config == null || !config.isComfyuiEnabled()) {
            future.complete(ComfyUIStatus.builder()
                .connected(false)
                .queueSize(0)
                .availableModels(List.of())
                .availableLoras(List.of())
                .build());
            return future;
        }

        String host = config.getComfyuiHost();
        int port = config.getComfyuiPort();

        // One client per call, closed only when the whole probe chain
        // (queue + both /object_info lookups) finishes, so a status poll
        // never leaks connections.
        var client = vertx.createHttpClient();
        client
            .request(io.vertx.core.http.HttpMethod.GET, port, host, "/queue")
            .compose(req -> req.send())
            .compose(resp -> resp.body())
            .compose(body -> {
                int queueSize;
                try {
                    JsonObject json = new JsonObject(body.toString());
                    io.vertx.core.json.JsonArray running = json.getJsonArray("queue_running", new io.vertx.core.json.JsonArray());
                    io.vertx.core.json.JsonArray pending = json.getJsonArray("queue_pending", new io.vertx.core.json.JsonArray());
                    queueSize = running.size() + pending.size();
                } catch (Exception e) {
                    queueSize = 0;
                }
                final int qSize = queueSize;
                var models = probeModelNames(client, host, port, "CheckpointLoaderSimple", "ckpt_name");
                var loras = probeModelNames(client, host, port, "LoraLoader", "lora_name");
                return models.compose(ms -> loras.map(ls -> ComfyUIStatus.builder()
                    .connected(true)
                    .queueSize(qSize)
                    .availableModels(ms)
                    .availableLoras(ls)
                    .build()));
            })
            .onSuccess(future::complete)
            .onFailure(err -> {
                log.warn("comfyuiStatus: probe to {}:{} failed: {}", host, port, err.getMessage());
                future.complete(ComfyUIStatus.builder()
                    .connected(false)
                    .queueSize(0)
                    .availableModels(List.of())
                    .availableLoras(List.of())
                    .build());
            })
            .eventually(() -> client.close());

        return future;
    }

    /**
     * Fetch the selectable names of a node class' combo input from
     * /object_info/{nodeClass}; the first entry of the field spec holds the
     * name list. Any failure degrades to an empty list so a slow
     * /object_info can never break the status probe.
     */
    private io.vertx.core.Future<List<String>> probeModelNames(
            io.vertx.core.http.HttpClient client, String host, int port, String nodeClass, String fieldName) {
        return client
            .request(io.vertx.core.http.HttpMethod.GET, port, host, "/object_info/" + nodeClass)
            .compose(req -> req.send())
            .compose(resp -> resp.body())
            .map(body -> {
                JsonObject json = new JsonObject(body.toString());
                JsonObject node = json.getJsonObject(nodeClass);
                if (node == null) {
                    return List.<String>of();
                }
                JsonObject input = node.getJsonObject("input");
                JsonObject required = input == null ? null : input.getJsonObject("required");
                io.vertx.core.json.JsonArray field = required == null ? null : required.getJsonArray(fieldName);
                if (field == null || field.isEmpty()) {
                    return List.<String>of();
                }
                io.vertx.core.json.JsonArray names = field.getJsonArray(0);
                java.util.List<String> out = new java.util.ArrayList<>(names.size());
                for (int i = 0; i < names.size(); i++) {
                    out.add(names.getString(i));
                }
                return out;
            })
            .recover(err -> {
                log.warn("comfyuiStatus: /object_info/{} failed: {}", nodeClass, err.getMessage());
                // This Vert.x build's recover() expects the mapper to yield a
                // Future, so wrap the degraded empty list.
                return io.vertx.core.Future.succeededFuture(java.util.List.<String>of());
            });
    }

    /**
     * Get active ComfyUI workflows.
     * Schema: comfyuiWorkflows: [ComfyUIWorkflow!]! @auth
     */
    @Query
    public CompletableFuture<List<ComfyUIWorkflow>> comfyuiWorkflows() {
        AuthContext auth = graphQLAuthContext.requireAuth();

        CompletableFuture<List<ComfyUIWorkflow>> future = new CompletableFuture<>();

        String query = "SELECT * FROM comfyui_workflow WHERE isBuiltIn = TRUE OR ownerId IS NOT NULL ORDER BY name";
        mysqlPool.preparedQuery(query)
            .execute(Tuple.tuple())
            .invoke(rows -> {
                List<ComfyUIWorkflow> workflows = new ArrayList<>();
                rows.forEach(row -> {
                    String workflowIdStr = row.getString("workflowId");
                    String ownerIdStr = row.getString("ownerId");

                    JsonObject workflowJson = null;
                    try {
                        String workflowJsonStr = ServiceHelper.safeGetJsonText(row, "workflowJson");
                        if (workflowJsonStr != null && !workflowJsonStr.isEmpty()) {
                            workflowJson = new JsonObject(workflowJsonStr);
                        }
                    } catch (Exception e) {
                        log.warn("Failed to parse workflowJson for workflow {}", workflowIdStr, e);
                    }

                    JsonObject defaultParams = null;
                    try {
                        String defaultParamsStr = ServiceHelper.safeGetJsonText(row, "defaultParams");
                        if (defaultParamsStr != null && !defaultParamsStr.isEmpty()) {
                            defaultParams = new JsonObject(defaultParamsStr);
                        }
                    } catch (Exception e) {
                        log.warn("Failed to parse defaultParams for workflow {}", workflowIdStr, e);
                    }

                    ComfyUIWorkflow workflow = ComfyUIWorkflow.builder()
                        .workflowId(workflowIdStr != null ? UUID.fromString(workflowIdStr) : null)
                        .name(row.getString("name"))
                        .description(row.getString("description"))
                        .workflowJson(workflowJson)
                        .triggerType(row.getString("triggerType"))
                        .defaultParams(defaultParams)
                        .isBuiltIn(row.getBoolean("isBuiltIn"))
                        .ownerId(ownerIdStr != null ? UUID.fromString(ownerIdStr) : null)
                        .createdAt(Time4JHelper.localDateTimeToString(row.getLocalDateTime("createdAt")))
                        .updatedAt(Time4JHelper.localDateTimeToString(row.getLocalDateTime("updatedAt")))
                        .build();

                    workflows.add(workflow);
                });
                future.complete(workflows);
            })
            .onFailure().invoke(err -> {
                log.error("Failed to fetch ComfyUI workflows", err);
                future.completeExceptionally(err);
            }).subscribe().with(ignored -> {}, future::completeExceptionally);

        return future;
    }

    /**
     * Generate an image via ComfyUI.
     * Schema: generateImage(input: GenerateImageInput!): GeneratedImage! @auth
     *
     * <p>The caller must have access to the conversation. A supplied
     * character must be owned by the caller or be a member of that
     * conversation. A {@code character_portrait} request by the character's
     * owner is recorded as a portrait job, so its finished image becomes the
     * character's avatar; every other image leaves the avatar alone.
     */
    @Mutation
    public CompletableFuture<GeneratedImage> generateImage(@Name("input") GenerateImageInput inputObj) {
        AuthContext auth = graphQLAuthContext.requireAuth();
        String userId = auth.getUserId().toString();

        Map<String, Object> input = com.eonmux.chatllm.graphql.GraphQLInputs.suppliedInput(inputObj, graphqlInputContext);
        String conversationId = (String) input.get("conversationId");
        String characterId = blankToNull((String) input.get("characterId"));
        String prompt = (String) input.get("prompt");
        String negativePrompt = (String) input.get("negativePrompt");
        // GraphQL Int variables deserialize to BigDecimal, so widen through
        // Number before narrowing.
        Integer width = input.get("width") != null ? ((Number) input.get("width")).intValue() : null;
        Integer height = input.get("height") != null ? ((Number) input.get("height")).intValue() : null;
        Integer steps = input.get("steps") != null ? ((Number) input.get("steps")).intValue() : null;
        Double cfg = input.get("cfg") != null ? ((Number) input.get("cfg")).doubleValue() : null;
        String triggerType = (String) input.get("triggerType");
        String workflowId = (String) input.get("workflowId");

        CompletableFuture<GeneratedImage> future = new CompletableFuture<>();

        verifyConversationAccess(conversationId, userId)
            .chain(hasAccess -> {
                if (!hasAccess) {
                    return Uni.createFrom().<Boolean>failure(
                        new GraphQLException("Conversation not found or access denied"));
                }
                return resolveCharacterOwnership(characterId, conversationId, userId);
            })
            .chain(callerOwnsCharacter -> imageGenerationService.prepareGeneration(conversationId, characterId,
                    prompt, negativePrompt, width, height, triggerType, workflowId)
                .chain(job -> imageGenerationService.submitGeneration(job,
                    new ImageGenerationService.GenerationOptions(conversationId, characterId, steps, cfg,
                        PORTRAIT_TRIGGER.equals(triggerType) && callerOwnsCharacter, false))))
            .subscribe().with(image -> {
                publishProgress(conversationId, image.getImageId().toString(), 0, "pending");
                future.complete(image);
            }, err -> {
                log.error("Failed to generate image for conversation {}: {}", conversationId, err.getMessage());
                future.completeExceptionally(toGraphQLError(err));
            });

        return future;
    }

    /**
     * Check that the caller may depict the character in this conversation:
     * the caller owns it, or it is a member of the conversation. Emits
     * whether the caller owns it (false when no character was supplied);
     * fails with a GraphQL error otherwise.
     */
    private Uni<Boolean> resolveCharacterOwnership(String characterId, String conversationId, String userId) {
        if (characterId == null) {
            return Uni.createFrom().item(false);
        }
        String query = """
            SELECT c.ownerId AS ownerId,
                   (SELECT COUNT(*) FROM conversation_character cc
                     WHERE cc.conversationId = ? AND cc.characterId = c.characterUUID) AS memberCount
            FROM `character` c WHERE c.characterUUID = ?
            """;
        return mysqlPool.preparedQuery(query)
            .execute(Tuple.of(conversationId, characterId))
            .chain(rows -> {
                if (rows.size() > 0) {
                    Row row = rows.iterator().next();
                    boolean owner = userId.equals(row.getString("ownerId"));
                    Long members = row.getLong("memberCount");
                    if (owner || (members != null && members > 0)) {
                        return Uni.createFrom().item(owner);
                    }
                }
                return Uni.createFrom().<Boolean>failure(new GraphQLException(
                    "Character not found or not part of this conversation"));
            });
    }

    /** User-facing generation failures become GraphQL errors whose message reaches the client. */
    private static Throwable toGraphQLError(Throwable err) {
        if (err instanceof GraphQLException) return err;
        if (err instanceof IllegalStateException || err instanceof IllegalArgumentException) {
            return new GraphQLException(err.getMessage());
        }
        return err;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private void publishProgress(String conversationId, String imageId, int totalSteps, String status) {
        if (conversationId == null) return;
        JsonObject eventData = new JsonObject()
            .put("promptId", imageId)
            .put("conversationId", conversationId)
            .put("progress", 0.0)
            .put("currentStep", 0)
            .put("totalSteps", totalSteps)
            .put("status", status);
        vertx.eventBus().publish(RoleplayEventAddresses.IMAGE_PROGRESS + conversationId, eventData);
    }

    /**
     * Cancel an in-progress image generation. Only an in-flight row can be
     * cancelled; the queue manager drops or aborts the job so it never
     * completes, and the row is excluded from restart reconciliation.
     * Schema: cancelImageGeneration(promptId: ID!): Boolean! @auth
     */
    @Mutation
    public CompletableFuture<Boolean> cancelImageGeneration(@Name("promptId") String promptId) {
        AuthContext auth = graphQLAuthContext.requireAuth();
        String userId = auth.getUserId().toString();

        CompletableFuture<Boolean> future = new CompletableFuture<>();

        // Only the owner/participants of the image's conversation may cancel it.
        mysqlPool.preparedQuery("SELECT conversationId FROM generated_image WHERE imageId = ?")
            .execute(Tuple.of(promptId))
            .chain(rows -> {
                if (rows.size() == 0) {
                    return Uni.createFrom().<String>failure(new GraphQLException("Image not found"));
                }
                String conversationId = rows.iterator().next().getString("conversationId");
                return verifyConversationAccess(conversationId, userId)
                    .chain(hasAccess -> hasAccess
                        ? Uni.createFrom().item(conversationId)
                        : Uni.createFrom().<String>failure(new GraphQLException("Access denied")));
            })
            .chain(conversationId -> mysqlPool.preparedQuery(CANCEL_QUERY)
                .execute(Tuple.of(promptId))
                .map(result -> {
                    boolean cancelled = result.rowCount() > 0;
                    if (cancelled) {
                        queueManager.cancel(promptId);
                        publishProgress(conversationId, promptId, 0, "cancelled");
                    }
                    return cancelled;
                }))
            .subscribe().with(future::complete, err -> {
                log.warn("Failed to cancel image generation {}: {}", promptId, err.getMessage());
                future.completeExceptionally(err);
            });

        return future;
    }

    private static final String CANCEL_QUERY = """
        UPDATE generated_image
        SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.status', 'cancelled')
        WHERE imageId = ?
          AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(COALESCE(metadata, '{}'), '$.status')), 'pending')
              NOT IN ('complete', 'failed', 'cancelled')
        """;

    private static final String PORTRAIT_TRIGGER = "character_portrait";
}
