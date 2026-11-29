package com.eonmux.chatllm.services;

import jakarta.enterprise.context.ApplicationScoped;
import com.eonmux.chatllm.comfyui.PromptEnhancer;
import com.eonmux.chatllm.utils.Time4JHelper;
import jakarta.inject.Inject;
import com.eonmux.chatllm.models.GeneratedImage;
import com.eonmux.chatllm.utils.ServiceHelper;
import io.smallrye.mutiny.Uni;
import io.vertx.mutiny.core.Vertx;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.Tuple;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

@ApplicationScoped
@Slf4j
public class ImageGenerationService {
    @Inject
    Vertx vertx;
    @Inject
    Pool pool;
    @Inject
    PromptEnhancer promptEnhancer;
    @Inject
    com.eonmux.chatllm.config.AppConfig config;
    @Inject
    com.eonmux.chatllm.comfyui.ComfyUIQueueManager queueManager;
    @Inject
    com.eonmux.chatllm.comfyui.ComfyUIWorkflowBuilder workflowBuilder;
    @Inject
    com.eonmux.chatllm.comfyui.ComfyUIClient comfyuiClient;

    /** A reference image ready to upload to ComfyUI. */
    public static class RefImage {
        public final String filename;
        public final byte[] data;

        public RefImage(String filename, byte[] data) {
            this.filename = filename;
            this.data = data;
        }
    }

    /**
     * Result of preparing an image job: the final prompts, the resolved
     * template (or null for the legacy built-in txt2img graph), its default
     * params, the dimensions to use, the world state used for prompting, and
     * the character's reference images for reference-conditioned graphs.
     */
    public static class ImageJob {
        public final String prompt;
        public final String negativePrompt;
        public final String workflowId;
        public final JsonObject template;
        public final JsonObject defaultParams;
        public final Integer width;
        public final Integer height;
        public final List<RefImage> referenceImages;
        public final JsonObject worldState;

        public ImageJob(String prompt, String negativePrompt, String workflowId,
                         JsonObject template, JsonObject defaultParams,
                         Integer width, Integer height,
                         List<RefImage> referenceImages, JsonObject worldState) {
            this.prompt = prompt;
            this.negativePrompt = negativePrompt;
            this.workflowId = workflowId;
            this.template = template;
            this.defaultParams = defaultParams;
            this.width = width;
            this.height = height;
            this.referenceImages = referenceImages;
            this.worldState = worldState;
        }
    }

    /**
     * A stored workflow template. The graph is kept pure (node ids to node
     * objects only) so builder code can iterate top-level keys as nodes
     * without meeting metadata entries.
     */
    public static class WorkflowTemplate {
        public final JsonObject graph;
        public final String workflowId;
        public final JsonObject defaultParams;

        public WorkflowTemplate(JsonObject graph, String workflowId, JsonObject defaultParams) {
            this.graph = graph;
            this.workflowId = workflowId;
            this.defaultParams = defaultParams;
        }
    }

    /** Load a stored workflow template by id; null when absent. */
    public Uni<WorkflowTemplate> getWorkflowTemplate(String workflowId) {
        String query = "SELECT workflowId, workflowJson, defaultParams FROM comfyui_workflow WHERE workflowId = ?";
        return pool.preparedQuery(query)
            .execute(Tuple.of(workflowId))
            .map(rows -> rows.size() > 0 ? templateFromRow(rows.iterator().next()) : null)
            .onFailure().recoverWithItem(err -> {
                log.warn("Failed to load workflow template {}: {}", workflowId, err.getMessage());
                return null;
            });
    }

    /** Load the newest built-in template for a trigger type; null when absent. */
    public Uni<WorkflowTemplate> getBuiltInWorkflowByTrigger(String triggerType) {
        String query = "SELECT workflowId, workflowJson, defaultParams FROM comfyui_workflow "
            + "WHERE triggerType = ? AND isBuiltIn = TRUE ORDER BY updatedAt DESC, createdAt DESC LIMIT 1";
        return pool.preparedQuery(query)
            .execute(Tuple.of(triggerType))
            .map(rows -> rows.size() > 0 ? templateFromRow(rows.iterator().next()) : null)
            .onFailure().recoverWithItem(err -> {
                log.warn("Failed to load built-in workflow for trigger {}: {}", triggerType, err.getMessage());
                return null;
            });
    }

    /** Load the conversation's world_state row as a tag source; null when absent. */
    public Uni<JsonObject> getWorldState(String conversationId) {
        String query = "SELECT currentScene, currentLocation, currentArea, timeOfDay, weather, mood "
            + "FROM world_state WHERE conversationId = ?";
        return pool.preparedQuery(query)
            .execute(Tuple.of(conversationId))
            .map(rows -> {
                if (rows.size() == 0) return null;
                Row row = rows.iterator().next();
                return new JsonObject()
                    .put("currentScene", row.getString("currentScene"))
                    .put("currentLocation", row.getString("currentLocation"))
                    .put("currentArea", row.getString("currentArea"))
                    .put("timeOfDay", row.getString("timeOfDay"))
                    .put("weather", row.getString("weather"))
                    .put("mood", row.getString("mood"));
            })
            .onFailure().recoverWithItem(err -> {
                log.warn("Failed to load world state for conversation {}: {}", conversationId, err.getMessage());
                return null;
            });
    }

    /**
     * Resolve everything a generation needs before touching ComfyUI: the
     * workflow template (explicit id wins, then built-in by trigger type),
     * the prompts (enhanced from narrative + world state when the caller
     * supplied no prompt), and the effective dimensions (caller wins, then
     * template defaults, then 512).
     */
    public Uni<ImageJob> prepareGeneration(String conversationId, String characterId,
                                           String prompt, String negativePrompt,
                                           Integer width, Integer height,
                                           String triggerType, String workflowId) {
        // Reference images are loaded before template selection: a
        // reference-conditioned built-in (MiniMax H3 Ref2VA) can only serve a
        // character that actually has loadable references, so a fresh
        // character with none must fall back to a plain template instead of
        // hitting the no-refs fail-fast in the submit path.
        return loadReferenceImages(characterId).chain(referenceImages -> {
            Uni<WorkflowTemplate> templateUni = (workflowId != null && !workflowId.isEmpty())
                ? getWorkflowTemplate(workflowId)
                : (triggerType != null && !triggerType.isEmpty())
                    ? getBuiltInWorkflowByTrigger(triggerType).chain(template ->
                        needsReferences(template) && referenceImages.isEmpty()
                            ? getNonRef2VABuiltInWorkflow(triggerType)
                            : Uni.createFrom().item(template))
                      : Uni.createFrom().item((WorkflowTemplate) null);

            Uni<JsonObject> worldUni = (conversationId != null && !conversationId.isEmpty())
                ? getWorldState(conversationId)
                : Uni.createFrom().item((JsonObject) null);

            return worldUni.chain(worldState -> templateUni.chain(template -> {
                JsonObject params = template != null && template.defaultParams != null
                    ? template.defaultParams : new JsonObject();
                int resolvedWidth = width != null ? width
                    : params.getInteger("width", 512);
                int resolvedHeight = height != null ? height
                    : params.getInteger("height", 512);
                String resolvedWorkflowId = template != null ? template.workflowId : workflowId;
                JsonObject graph = template != null ? template.graph : null;

                Uni<ImageJob> jobUni;
                if (prompt == null || prompt.isBlank()) {
                    String narrative = composeNarrative(worldState);
                    jobUni = promptEnhancer.enhance(narrative, characterId,
                            triggerType != null ? triggerType : "scene_change", worldState)
                        .map(imagePrompt -> finishJob(imagePrompt.positive,
                            joinNegative(negativePrompt, imagePrompt.negative),
                            resolvedWorkflowId, graph, params,
                            resolvedWidth, resolvedHeight, referenceImages, worldState));
                } else {
                    jobUni = Uni.createFrom().item(finishJob(prompt, negativePrompt,
                        resolvedWorkflowId, graph, params,
                        resolvedWidth, resolvedHeight, referenceImages, worldState));
                }

                return jobUni;
            }));
        });
    }

    /** True when a template is a reference-conditioned H3 graph with LoadImage slots. */
    private static boolean needsReferences(WorkflowTemplate template) {
        return template != null
            && containsNodeClass(template.graph, "MiniMaxH3ReferenceToVideo")
            && containsNodeClass(template.graph, "LoadImage");
    }

    /**
     * Load the newest built-in template for a trigger type whose graph is not
     * reference-conditioned; null when absent. The fallback for a character
     * that has no reference images yet.
     */
    public Uni<WorkflowTemplate> getNonRef2VABuiltInWorkflow(String triggerType) {
        String query = "SELECT workflowId, workflowJson, defaultParams FROM comfyui_workflow "
            + "WHERE triggerType = ? AND isBuiltIn = TRUE "
            + "AND workflowJson NOT LIKE '%MiniMaxH3ReferenceToVideo%' "
            + "ORDER BY updatedAt DESC, createdAt DESC LIMIT 1";
        return pool.preparedQuery(query)
            .execute(Tuple.of(triggerType))
            .map(rows -> rows.size() > 0 ? templateFromRow(rows.iterator().next()) : null)
            .onFailure().recoverWithItem(err -> {
                log.warn("Failed to load non-ref2VA built-in workflow for trigger {}: {}", triggerType, err.getMessage());
                return null;
            });
    }

    /** Load the character's reference images from disk for reference-conditioned graphs. */
    private Uni<List<RefImage>> loadReferenceImages(String characterId) {
        if (characterId == null || characterId.isEmpty()) {
            return Uni.createFrom().item(new ArrayList<RefImage>());
        }
        String query = "SELECT referencePath FROM character_visual_ref "
            + "WHERE characterId = ? AND isActive = TRUE AND referencePath IS NOT NULL AND referencePath <> '' "
            + "ORDER BY weight DESC LIMIT 5";
        return pool.preparedQuery(query)
            .execute(Tuple.of(characterId))
            .map(rows -> {
                List<RefImage> refs = new ArrayList<>();
                for (Row row : rows) {
                    String path = row.getString("referencePath");
                    byte[] data = readReferenceFile(path);
                    if (data == null) continue;
                    String name = path.substring(path.lastIndexOf('/') + 1);
                    refs.add(new RefImage(name, data));
                }
                return refs;
            })
            .onFailure().recoverWithItem(err -> {
                log.warn("Failed to load reference images for character {}: {}", characterId, err.getMessage());
                return new ArrayList<RefImage>();
            });
    }

    /** Read a reference image; absolute paths are used as-is, relative ones resolve under the uploads directory. */
    private byte[] readReferenceFile(String referencePath) {
        try {
            java.nio.file.Path path = java.nio.file.Paths.get(referencePath);
            if (!path.isAbsolute()) {
                path = java.nio.file.Paths.get(config.getUploadsDirectory()).resolve(referencePath);
            }
            if (!java.nio.file.Files.isRegularFile(path)) {
                log.warn("Reference image not found: {}", path);
                return null;
            }
            return java.nio.file.Files.readAllBytes(path);
        } catch (Exception e) {
            log.warn("Failed to read reference image {}: {}", referencePath, e.getMessage());
            return null;
        }
    }

    private ImageJob finishJob(String resolvedPrompt, String resolvedNegative,
                                String resolvedWorkflowId, JsonObject template,
                                JsonObject params, int resolvedWidth, int resolvedHeight,
                                List<RefImage> referenceImages, JsonObject worldState) {
        return new ImageJob(resolvedPrompt, resolvedNegative, resolvedWorkflowId,
            template, params, resolvedWidth, resolvedHeight, referenceImages, worldState);
    }

    private static WorkflowTemplate templateFromRow(Row row) {
        String json = ServiceHelper.safeGetJsonText(row, "workflowJson");
        if (json == null || json.isEmpty()) return null;
        String paramsJson = ServiceHelper.safeGetJsonText(row, "defaultParams");
        return new WorkflowTemplate(new JsonObject(json), row.getString("workflowId"),
            new JsonObject(paramsJson != null ? paramsJson : "{}"));
    }

    private static String composeNarrative(JsonObject worldState) {
        if (worldState == null) return "";
        List<String> parts = new ArrayList<>();
        for (String key : new String[]{"currentScene", "currentLocation", "currentArea"}) {
            String value = worldState.getString(key);
            if (value != null && !value.isBlank()) parts.add(value.trim());
        }
        return String.join(", ", parts);
    }

    private static String joinNegative(String... fragments) {
        List<String> parts = new ArrayList<>();
        for (String fragment : fragments) {
            if (fragment != null && !fragment.isBlank()) parts.add(fragment.trim());
        }
        return String.join(", ", parts);
    }

    /**
     * Queue the one-off initial portrait for a freshly saved character that
     * has no avatar yet. Nonblocking by contract: callers subscribe and
     * forget, so every step degrades to a logged error instead of failing the
     * character save. Skips when ComfyUI is disabled, the character already
     * has an avatar, or an in-flight portrait row (filePath pending/) already
     * exists for the character. The row is conversation-less, so the
     * completion consumer must tolerate a null conversationId.
     */
    public Uni<Void> queueInitialPortrait(String characterId) {
        if (characterId == null || characterId.isEmpty()) {
            return Uni.createFrom().voidItem();
        }
        if (!config.isComfyuiEnabled()) {
            log.debug("ComfyUI disabled; not queueing initial portrait for character {}", characterId);
            return Uni.createFrom().voidItem();
        }
        return needsInitialPortrait(characterId)
            .chain(needed -> {
                if (!needed) {
                    log.info("Character {} already has an avatar or in-flight portrait; skipping auto portrait", characterId);
                    return Uni.createFrom().<Void>voidItem();
                }
                return submitInitialPortrait(characterId);
            })
            .onFailure().invoke(err ->
                log.error("Failed to queue initial portrait for character {}: {}", characterId, err.getMessage()));
    }

    /**
     * Re-render a character's portrait on top of the existing avatar.
     * Unlike {@link #queueInitialPortrait} it does not require the character
     * to be avatar-less: when the job completes, the completion consumer
     * points character.avatar at the new 1024x1024 sheet and re-derives the
     * reference crops, so the old file is simply superseded. Fails (does not
     * skip) when the character row is gone so the GraphQL caller can surface
     * the error. Skips when ComfyUI is disabled. The row is
     * conversation-less, so the completion consumer must tolerate a null
     * conversationId.
     */
    public Uni<Void> regeneratePortrait(String characterId) {
        if (characterId == null || characterId.isEmpty()) {
            return Uni.createFrom().voidItem();
        }
        if (!config.isComfyuiEnabled()) {
            log.debug("ComfyUI disabled; not regenerating portrait for character {}", characterId);
            return Uni.createFrom().voidItem();
        }
        return characterExists(characterId)
            .chain(exists -> {
                if (!exists) {
                    return Uni.createFrom().<Void>failure(
                        new IllegalArgumentException("Character not found: " + characterId));
                }
                return submitInitialPortrait(characterId);
            })
            .onFailure().invoke(err ->
                log.error("Failed to regenerate portrait for character {}: {}", characterId, err.getMessage()));
    }

    /**
     * Shared submit path for portrait jobs. 1024x1024 on purpose: the
     * completion consumer treats a finished 1024x1024 sheet as the character's
     * face and derives the eight reference crops from it.
     */
    private Uni<Void> submitInitialPortrait(String characterId) {
        return prepareGeneration(null, characterId, null, null,
                1024, 1024, "character_portrait", null)
            .chain(job -> buildAndSubmitInitialPortrait(job, characterId));
    }

    /** True when the character row exists. */
    private Uni<Boolean> characterExists(String characterId) {
        return pool.preparedQuery("SELECT 1 FROM `character` WHERE characterUUID = ?")
            .execute(Tuple.of(characterId))
            .map(rows -> rows.size() > 0)
            .onFailure().recoverWithItem(err -> {
                log.warn("Failed to check portrait state for character {}: {}", characterId, err.getMessage());
                return false;
            });
    }

    /** True when the character has no avatar and no in-flight portrait row. */
    private Uni<Boolean> needsInitialPortrait(String characterId) {
        String query = "SELECT c.avatar AS avatar, "
            + "(SELECT COUNT(*) FROM generated_image gi WHERE gi.characterId = ? "
            + "AND gi.filePath LIKE 'pending/%') AS inFlight "
            + "FROM `character` c WHERE c.characterUUID = ?";
        return pool.preparedQuery(query)
            .execute(Tuple.of(characterId, characterId))
            .map(rows -> {
                if (rows.size() == 0) return false;
                Row row = rows.iterator().next();
                String avatar = row.getString("avatar");
                long inFlight = row.getLong("inFlight");
                return (avatar == null || avatar.isBlank()) && inFlight == 0;
            })
            .onFailure().recoverWithItem(err -> {
                log.warn("Failed to check initial portrait state for character {}: {}", characterId, err.getMessage());
                return false;
            });
    }

    private Uni<Void> buildAndSubmitInitialPortrait(ImageJob job, String characterId) {
        int effectiveSteps = job.defaultParams.getInteger("steps", 20);
        double effectiveCfg = job.defaultParams.getDouble("cfg", 7.0);
        long seed = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        String imageId = UUID.randomUUID().toString();

        boolean ref2VA = job.template != null && containsNodeClass(job.template, "MiniMaxH3ReferenceToVideo");
        boolean needsRefs = ref2VA && containsNodeClass(job.template, "LoadImage");
        if (ref2VA && needsRefs && job.referenceImages.isEmpty()) {
            // Unreachable while prepareGeneration falls back to a plain
            // template, but a submit without refs would render a generic sheet.
            return Uni.createFrom().<Void>failure(new IllegalStateException(
                "The reference-conditioned portrait workflow needs at least one reference image, "
                + "but character " + characterId + " has none loadable."));
        }

        Uni<List<String>> uploadsUni = needsRefs
            ? uploadReferenceImages(job.referenceImages)
            : Uni.createFrom().item(new ArrayList<String>());

        return uploadsUni.chain(names -> {
            boolean useRef2VA = ref2VA && (!needsRefs || !names.isEmpty());
            JsonObject workflow;
            if (useRef2VA) {
                workflow = workflowBuilder.buildRef2VAWorkflow(
                    job.template, resolveRef2VAPrompt(job), seed, job.width, job.height, names);
            } else if (job.template != null) {
                JsonObject overrides = new JsonObject()
                    .put("positive_prompt", job.prompt != null ? job.prompt : "")
                    .put("negative_prompt", job.negativePrompt)
                    .put("width", job.width)
                    .put("height", job.height)
                    .put("steps", effectiveSteps)
                    .put("cfg", effectiveCfg)
                    .put("checkpoint", config.getComfyuiDefaultCheckpoint())
                    .put("sampler_name", config.getComfyuiDefaultSampler())
                    .put("seed", seed);
                String lora = config.getComfyuiDefaultLora();
                if (!lora.isEmpty()) overrides.put("lora", lora);
                workflow = workflowBuilder.buildFromTemplate(job.template, overrides);
            } else {
                workflow = workflowBuilder.buildTxt2ImgWorkflow(
                    job.prompt != null ? job.prompt : "", job.negativePrompt,
                    job.width, job.height, seed,
                    config.getComfyuiDefaultCheckpoint(), effectiveSteps);
            }
            return insertInitialPortraitRow(imageId, characterId, job,
                    seed, effectiveSteps, effectiveCfg)
                .chain(ignored -> queueManager.submitWithId(imageId, null, characterId, workflow,
                        promptId -> persistPortraitPromptId(imageId, promptId))
                    .invoke(jobId -> log.info("Submitted ComfyUI job {} for auto portrait {}", jobId, imageId))
                    .replaceWithVoid()
                    .onFailure().invoke(err -> {
                        log.error("Failed to submit ComfyUI job for auto portrait {}: {}", imageId, err.getMessage());
                        // The fail-mark Uni must be subscribed here: .invoke()
                        // discards its return value, and a never-subscribed
                        // pool UPDATE executes silently zero times, leaving the
                        // row `pending` forever (observed: 7 of 12 roster
                        // portraits stuck after a queue-full rejection).
                        markInitialPortraitFailed(imageId, err.getMessage())
                            .subscribe().with(
                                done -> {},
                                f -> log.error("Failed to mark auto portrait {} as failed: {}", imageId, f.getMessage()));
                    }));
        });
    }

    private Uni<Void> insertInitialPortraitRow(String imageId, String characterId, ImageJob job,
                                               long seed, int effectiveSteps, double effectiveCfg) {
        JsonObject metadata = new JsonObject()
            .put("steps", effectiveSteps)
            .put("cfg", effectiveCfg)
            .put("status", "pending")
            .put("autoPortrait", true);
        String insertQuery = """
            INSERT INTO generated_image (imageId, conversationId, characterId, prompt, negativePrompt, workflowId, width, height, seed, metadata, filePath)
            VALUES (?, NULL, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        return pool.preparedQuery(insertQuery)
            .execute(Tuple.tuple()
                .addValue(imageId).addValue(characterId)
                .addValue(job.prompt).addValue(job.negativePrompt)
                .addValue(job.workflowId).addValue(job.width).addValue(job.height)
                .addValue(seed).addValue(metadata.encode())
                .addValue("pending/" + imageId))
            .replaceWithVoid()
            .invoke(ignored -> log.info("Queued auto portrait {} for character {}", imageId, characterId));
    }

    /**
     * Persist the ComfyUI prompt id on the portrait row's metadata the moment
     * /prompt accepts the job. This is the key that lets
     * {@link #reconcileStalePortraits()} re-adopt the in-flight render after a
     * backend restart. Fire-and-forget: a failed persist degrades to a row the
     * reconcile pass cannot adopt, never to a failed character save.
     */
    private void persistPortraitPromptId(String imageId, String promptId) {
        String updateQuery = """
            UPDATE generated_image
            SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.promptId', ?)
            WHERE imageId = ?
            """;
        pool.preparedQuery(updateQuery)
            .execute(Tuple.tuple()
                .addValue(promptId).addValue(imageId))
            .subscribe().with(
                ignored -> log.info("Persisted ComfyUI promptId {} for auto portrait {}", promptId, imageId),
                err -> log.warn("Failed to persist ComfyUI promptId for auto portrait {}: {}", imageId, err.getMessage()));
    }

    private Uni<Void> markInitialPortraitFailed(String imageId, String reason) {
        String updateQuery = """
            UPDATE generated_image
            SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.status', 'failed', '$.failReason', ?)
            WHERE imageId = ?
            """;
        return pool.preparedQuery(updateQuery)
            .execute(Tuple.tuple()
                .addValue(reason != null ? reason : "queue rejection")
                .addValue(imageId))
            .replaceWithVoid()
            .invoke(ignored -> log.info("Marked auto portrait {} as failed: {}", imageId, reason))
            .onFailure().invoke(err -> log.error("Failed to mark auto portrait {} as failed: {}", imageId, err.getMessage()));
    }

    /**
     * Startup reconciliation of portrait rows a previous process left
     * `pending`: a row whose metadata records a ComfyUI prompt id is
     * re-adopted by the queue manager, so the sweep completes it from
     * ComfyUI's /history (ComfyUI itself keeps running across backend
     * restarts). A row with no prompt id was lost between the row insert and
     * the /prompt callback and is failed with an explicit reason instead of
     * sitting `pending` forever.
     */
    public Uni<Void> reconcileStalePortraits() {
        if (!config.isComfyuiEnabled()) {
            return Uni.createFrom().voidItem();
        }
        String query = """
            SELECT imageId, characterId, metadata FROM generated_image
            WHERE filePath LIKE 'pending/%'
            AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(COALESCE(metadata, '{}'), '$.status')), 'pending')
                NOT IN ('complete', 'failed')
            """;
        return pool.preparedQuery(query)
            .execute(Tuple.tuple())
            .chain(rows -> {
                if (rows.size() == 0) {
                    return Uni.createFrom().<Void>voidItem();
                }
                log.info("Reconciling {} stale pending portrait row(s) after restart", rows.size());
                List<Uni<Void>> updates = new ArrayList<>();
                for (Row row : rows) {
                    String imageId = row.getString("imageId");
                    String characterId = row.getString("characterId");
                    JsonObject metadata = ServiceHelper.safeGetJsonObject(row, "metadata");
                    String promptId = metadata != null ? metadata.getString("promptId") : null;
                    try {
                        if (promptId != null && !promptId.isBlank()) {
                            queueManager.adoptInFlightJob(imageId, promptId, null, characterId);
                            log.info("Re-adopted in-flight auto portrait {} (prompt {})", imageId, promptId);
                        } else {
                            log.info("Marking stale auto portrait {} failed (no prompt id recorded)", imageId);
                            // Collected and chained below — NOT fire-and-forget:
                            // a swallowed subscribe here would leave the row
                            // pending with no trace (observed in the 15:01
                            // startup, where four mark-failed subscribes
                            // completed silently without logging anything).
                            updates.add(markInitialPortraitFailed(imageId,
                                "lost in backend restart: ComfyUI prompt id was never recorded"));
                        }
                    } catch (RuntimeException e) {
                        log.warn("Stale portrait reconciliation skipped row {}: {}", imageId, e.getMessage());
                    }
                }
                // Sequential so the reactive pool is not flooded and every
                // update's success/failure is visible on the returned Uni.
                return updates.stream()
                    .reduce(Uni.createFrom().<Void>voidItem(),
                        (acc, update) -> acc.chain(ignored -> update),
                        (a, b) -> a);
            })
            .onFailure().invoke(err ->
                log.error("Stale portrait reconciliation failed: {}", err.getMessage()));
    }

    /** Upload reference images sequentially; returns the ComfyUI file names in order. */
    public Uni<List<String>> uploadReferenceImages(List<RefImage> refs) {
        if (refs == null || refs.isEmpty()) {
            return Uni.createFrom().item(new ArrayList<String>());
        }
        return refs.stream()
            .reduce(
                Uni.createFrom().item(new ArrayList<String>()),
                (acc, ref) -> acc.chain(names ->
                    comfyuiClient.uploadImage(ref.filename, ref.data, "")
                        .map(name -> {
                            names.add(name);
                            return names;
                        })),
                (a, b) -> a);
    }

    /**
     * Compose the H3 prompt: the mode text (avatar/portrait/sheet from the
     * template's defaultParams; the sheet text already lives in the graph),
     * world-state slots filled, then the enhanced prompt appended as
     * additional guidance.
     */
    public String resolveRef2VAPrompt(ImageJob job) {
        String base = null;
        JsonObject modes = job.defaultParams.getJsonObject("modes", new JsonObject());
        String mode = modeNameFor(job.width, job.height);
        if (mode != null) base = modes.getString(mode + "Prompt");
        if (base == null) base = templatePromptText(job.template);
        String text = com.eonmux.chatllm.comfyui.ComfyUIWorkflowBuilder.fillPromptSlots(base, job.worldState);
        if (job.prompt != null && !job.prompt.isBlank() && !text.contains(job.prompt.trim())) {
            text = text + " " + job.prompt.trim();
        }
        return text;
    }

    private static String modeNameFor(int width, int height) {
        if (width == 1024 && height == 1024) return "sheet";
        if (width == 768 && height == 768) return "avatar";
        if (width == 832 && height == 1216) return "portrait";
        return null;
    }

    private static String templatePromptText(JsonObject template) {
        if (template == null) return "";
        for (String nodeId : template.fieldNames()) {
            if (template.getValue(nodeId) instanceof JsonObject node
                    && "CLIPTextEncode".equals(node.getString("class_type", ""))) {
                return node.getJsonObject("inputs").getString("text", "");
            }
        }
        return "";
    }

    /** True when any top-level node in the graph has the given class_type. */
    public static boolean containsNodeClass(JsonObject workflow, String classType) {
        if (workflow == null) return false;
        for (String nodeId : workflow.fieldNames()) {
            if (workflow.getValue(nodeId) instanceof JsonObject node
                    && classType.equals(node.getString("class_type", ""))) return true;
        }
        return false;
    }

    public Uni<List<GeneratedImage>> getImages(String conversationId, Integer limit) {
        String query = "SELECT * FROM generated_image WHERE conversationId = ? ORDER BY createdAt DESC LIMIT ?";
        return pool.preparedQuery(query)
            .execute(Tuple.of(conversationId, limit != null ? limit : 50))
            .map(rows -> {
                List<GeneratedImage> images = new ArrayList<>();
                for (Row row : rows) images.add(mapRowToImage(row));
                return images;
            });
    }

    public Uni<GeneratedImage> saveImage(String conversationId, String messageId, String characterId,
                                             String prompt, String negativePrompt, String workflowId,
                                             String filePath, Integer width, Integer height, Long seed,
                                             String sceneContext) {
        String id = UUID.randomUUID().toString();
        String insert = """
            INSERT INTO generated_image (imageId, conversationId, messageId, characterId, prompt, negativePrompt, workflowId, filePath, width, height, seed, sceneContext)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        return pool.preparedQuery(insert)
            .execute(Tuple.tuple()
                .addValue(id).addValue(conversationId).addValue(messageId).addValue(characterId)
                .addValue(prompt).addValue(negativePrompt).addValue(workflowId).addValue(filePath)
                .addValue(width).addValue(height).addValue(seed).addValue(sceneContext))
            .map(v -> GeneratedImage.builder()
                .imageId(UUID.fromString(id))
                // Conversation-less rows (auto-queued initial portraits) exist.
                .conversationId(conversationId != null ? UUID.fromString(conversationId) : null)
                .prompt(prompt)
                .filePath(filePath)
                .width(width)
                .height(height)
                .seed(seed)
                .sceneContext(sceneContext)
                .build());
    }

    private GeneratedImage mapRowToImage(Row row) {
        GeneratedImage img = new GeneratedImage();
        img.setImageId(UUID.fromString(row.getString("imageId")));
        if (row.getString("conversationId") != null) img.setConversationId(UUID.fromString(row.getString("conversationId")));
        if (row.getString("messageId") != null) img.setMessageId(UUID.fromString(row.getString("messageId")));
        if (row.getString("characterId") != null) img.setCharacterId(UUID.fromString(row.getString("characterId")));
        img.setPrompt(row.getString("prompt"));
        img.setNegativePrompt(row.getString("negativePrompt"));
        img.setWorkflowId(row.getString("workflowId"));
        img.setFilePath(row.getString("filePath"));
        img.setThumbnailPath(row.getString("thumbnailPath"));
        img.setWidth(row.getInteger("width"));
        img.setHeight(row.getInteger("height"));
        img.setSeed(row.getLong("seed"));
        img.setMetadata(ServiceHelper.safeGetJsonObject(row, "metadata"));
        img.setSceneContext(row.getString("sceneContext"));
        img.setCreatedAt(Time4JHelper.localDateTimeToString(row.getLocalDateTime("createdAt")));
        return img;
    }
}
