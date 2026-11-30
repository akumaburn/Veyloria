package com.eonmux.chatllm.services;

import jakarta.enterprise.context.ApplicationScoped;
import com.eonmux.chatllm.comfyui.ComfyUIClient;
import com.eonmux.chatllm.comfyui.ComfyUIQueueManager;
import com.eonmux.chatllm.comfyui.ComfyUIWorkflowBuilder;
import com.eonmux.chatllm.comfyui.PromptEnhancer;
import com.eonmux.chatllm.config.AppConfig;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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
    AppConfig config;
    @Inject
    ComfyUIQueueManager queueManager;
    @Inject
    ComfyUIWorkflowBuilder workflowBuilder;
    @Inject
    ComfyUIClient comfyuiClient;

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

    static final String PORTRAIT_TRIGGER = "character_portrait";
    /**
     * Every character portrait renders at this size, whichever surface asks
     * for it (first portrait, character page, story card, image gallery), so
     * the framing never depends on the entry point. 1024x1024 is a native
     * SDXL resolution and matches the square and round avatar crops; for the
     * reference-conditioned H3 graph it selects the sheet mode.
     */
    static final int PORTRAIT_SIZE = 1024;

    /**
     * Resolve everything a generation needs before touching ComfyUI: the
     * workflow template (explicit id wins, then built-in by trigger type),
     * the prompts (enhanced from narrative + world state when the caller
     * supplied no prompt), and the effective dimensions (caller wins, then
     * the fixed portrait size for portraits, then template defaults, then 512).
     *
     * <p>A portrait is the character's identity image, so it never reads the
     * conversation's world state: regenerating it from inside a story yields
     * the same prompt and framing as the first portrait.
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

            boolean portrait = PORTRAIT_TRIGGER.equals(triggerType);
            Uni<JsonObject> worldUni = !portrait && conversationId != null && !conversationId.isEmpty()
                ? getWorldState(conversationId)
                : Uni.createFrom().item((JsonObject) null);

            return worldUni.chain(worldState -> templateUni.chain(template -> {
                JsonObject params = template != null && template.defaultParams != null
                    ? template.defaultParams : new JsonObject();
                int resolvedWidth = width != null ? width
                    : portrait ? PORTRAIT_SIZE : params.getInteger("width", 512);
                int resolvedHeight = height != null ? height
                    : portrait ? PORTRAIT_SIZE : params.getInteger("height", 512);
                String resolvedWorkflowId = template != null ? template.workflowId : workflowId;
                JsonObject graph = template != null ? template.graph : null;

                Uni<ImageJob> jobUni;
                if (prompt == null || prompt.isBlank()) {
                    String narrative = composeNarrative(worldState);
                    jobUni = promptEnhancer.enhance(narrative, characterId,
                            triggerType != null ? triggerType : "scene_change", worldState)
                        .map(imagePrompt -> finishJob(promptFor(imagePrompt, graph),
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

    /**
     * The text a generated prompt contributes to the graph. A
     * reference-conditioned graph brings its own framing text, so it takes
     * only who is pictured; a standard SDXL graph takes the full prompt.
     */
    private static String promptFor(PromptEnhancer.ImagePrompt imagePrompt, JsonObject graph) {
        boolean ref2VA = containsNodeClass(graph, "MiniMaxH3ReferenceToVideo");
        return ref2VA && !imagePrompt.subject.isEmpty() ? imagePrompt.subject : imagePrompt.positive;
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
            Path path = Paths.get(referencePath);
            if (!path.isAbsolute()) {
                path = Paths.get(config.getUploadsDirectory()).resolve(referencePath);
            }
            if (!Files.isRegularFile(path)) {
                log.warn("Reference image not found: {}", path);
                return null;
            }
            return Files.readAllBytes(path);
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

    /** Message carried by the failure when ComfyUI is disabled. */
    public static final String IMAGE_GENERATION_DISABLED = "Image generation is disabled";
    /** Message carried by the failure when a portrait for the character is already in flight. */
    public static final String PORTRAIT_ALREADY_RENDERING = "A portrait is already rendering for this character";

    // A row is a portrait job when its metadata records the avatar intent;
    // it is in flight until its status reaches a terminal value.
    private static final String PORTRAIT_IN_FLIGHT_SQL = """
        SELECT COUNT(*) FROM generated_image gi
        WHERE gi.characterId = c.characterUUID
          AND gi.filePath LIKE 'pending/%'
          AND (JSON_UNQUOTE(JSON_EXTRACT(COALESCE(gi.metadata, '{}'), '$.setAvatar')) = 'true'
               OR JSON_UNQUOTE(JSON_EXTRACT(COALESCE(gi.metadata, '{}'), '$.autoPortrait')) = 'true')
          AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(COALESCE(gi.metadata, '{}'), '$.status')), 'pending')
              NOT IN ('complete', 'failed', 'cancelled')
        """;

    // Characters whose portrait is between the in-flight check and the row
    // insert, so two concurrent requests cannot both pass the check.
    private final Set<String> portraitClaims = ConcurrentHashMap.newKeySet();

    /**
     * Per-request options for {@link #submitGeneration}: the owning
     * conversation (null for character-level portraits), the character the
     * image depicts, optional sampler overrides, and the completion intent.
     * {@code setAvatar} makes the finished image the character's avatar
     * (and, for an H3 reference sheet, the source of its reference crops);
     * {@code autoPortrait} marks a service-queued portrait whose status the
     * character list reports.
     */
    public record GenerationOptions(String conversationId, String characterId,
                                    Integer steps, Double cfg,
                                    boolean setAvatar, boolean autoPortrait) {
    }

    /**
     * Queue the one-off initial portrait for a character that has no avatar
     * yet. Emits true when a portrait job was queued, false when it was
     * skipped: ComfyUI disabled, the character missing or already having an
     * avatar, or a portrait for it already in flight. Errors while checking,
     * preparing, or queueing fail the Uni.
     */
    public Uni<Boolean> queueInitialPortrait(String characterId) {
        if (characterId == null || characterId.isEmpty()) {
            return Uni.createFrom().item(false);
        }
        if (!config.isComfyuiEnabled()) {
            log.debug("ComfyUI disabled; not queueing initial portrait for character {}", characterId);
            return Uni.createFrom().item(false);
        }
        if (!portraitClaims.add(characterId)) {
            log.info("Portrait for character {} is already being queued; skipping auto portrait", characterId);
            return Uni.createFrom().item(false);
        }
        return portraitState(characterId)
            .chain(state -> {
                if (!state.exists || state.hasAvatar || state.inFlight) {
                    log.info("Character {} skipped for auto portrait (exists={}, hasAvatar={}, inFlight={})",
                        characterId, state.exists, state.hasAvatar, state.inFlight);
                    return Uni.createFrom().item(false);
                }
                return queuePortrait(characterId).replaceWith(true);
            })
            .eventually(() -> portraitClaims.remove(characterId))
            .onFailure().invoke(err ->
                log.error("Failed to queue initial portrait for character {}: {}", characterId, err.getMessage()));
    }

    /**
     * Re-render a character's portrait on top of the existing avatar. The
     * Uni completes once the job is queued; the avatar and reference crops
     * are replaced when it finishes. Fails with {@link IllegalStateException}
     * when ComfyUI is disabled or a portrait for the character is already in
     * flight, and with {@link IllegalArgumentException} when the character
     * does not exist.
     */
    public Uni<Void> regeneratePortrait(String characterId) {
        if (characterId == null || characterId.isEmpty()) {
            return Uni.createFrom().failure(new IllegalArgumentException("Character not found: " + characterId));
        }
        if (!config.isComfyuiEnabled()) {
            return Uni.createFrom().failure(new IllegalStateException(IMAGE_GENERATION_DISABLED));
        }
        if (!portraitClaims.add(characterId)) {
            return Uni.createFrom().failure(new IllegalStateException(PORTRAIT_ALREADY_RENDERING));
        }
        return portraitState(characterId)
            .chain(state -> {
                if (!state.exists) {
                    return Uni.createFrom().<Void>failure(
                        new IllegalArgumentException("Character not found: " + characterId));
                }
                if (state.inFlight) {
                    return Uni.createFrom().<Void>failure(new IllegalStateException(PORTRAIT_ALREADY_RENDERING));
                }
                return queuePortrait(characterId).replaceWithVoid();
            })
            .eventually(() -> portraitClaims.remove(characterId))
            .onFailure().invoke(err ->
                log.warn("Portrait regeneration for character {} not queued: {}", characterId, err.getMessage()));
    }

    /**
     * Prepare and queue the character's portrait. The row is
     * conversation-less and records the avatar intent, so completion sets
     * the avatar (and, for an H3 reference sheet, derives the eight
     * reference crops).
     */
    private Uni<GeneratedImage> queuePortrait(String characterId) {
        return prepareGeneration(null, characterId, null, null,
                null, null, PORTRAIT_TRIGGER, null)
            .chain(job -> submitGeneration(job,
                new GenerationOptions(null, characterId, null, null, true, true)));
    }

    /** Whether the character exists, already has an avatar, and has a portrait in flight. */
    record PortraitState(boolean exists, boolean hasAvatar, boolean inFlight) {
    }

    Uni<PortraitState> portraitState(String characterId) {
        String query = "SELECT c.avatar AS avatar, (" + PORTRAIT_IN_FLIGHT_SQL + ") AS inFlight "
            + "FROM `character` c WHERE c.characterUUID = ?";
        return pool.preparedQuery(query)
            .execute(Tuple.of(characterId))
            .map(rows -> {
                if (rows.size() == 0) return new PortraitState(false, false, false);
                Row row = rows.iterator().next();
                String avatar = row.getString("avatar");
                Long inFlight = row.getLong("inFlight");
                return new PortraitState(true,
                    avatar != null && !avatar.isBlank(),
                    inFlight != null && inFlight > 0);
            });
    }

    /**
     * Build the ComfyUI graph for a prepared job, insert its pending
     * generated_image row, and hand it to the queue manager. The prompt id
     * is persisted on the row as soon as ComfyUI accepts the job so startup
     * reconciliation can re-adopt it. Emits the inserted image. Fails when
     * ComfyUI is disabled, when a reference-conditioned graph has no
     * loadable references, or when the queue rejects the job (the row is
     * then marked failed before the failure propagates).
     */
    public Uni<GeneratedImage> submitGeneration(ImageJob job, GenerationOptions options) {
        if (!config.isComfyuiEnabled()) {
            return Uni.createFrom().failure(new IllegalStateException(IMAGE_GENERATION_DISABLED));
        }
        int steps = options.steps() != null ? options.steps() : job.defaultParams.getInteger("steps", 20);
        double cfg = options.cfg() != null ? options.cfg() : job.defaultParams.getDouble("cfg", 7.0);
        // Chosen here so the row, the submitted graph, and the completion
        // update all agree on it.
        long seed = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
        String imageId = UUID.randomUUID().toString();

        boolean ref2VA = job.template != null && containsNodeClass(job.template, "MiniMaxH3ReferenceToVideo");
        boolean needsRefs = ref2VA && containsNodeClass(job.template, "LoadImage");
        Uni<List<String>> uploadsUni = needsRefs
            ? uploadReferenceImages(job.referenceImages)
            : Uni.createFrom().item(new ArrayList<String>());

        return uploadsUni.chain(names -> {
            // An H3 graph without references would render a generic sheet,
            // so it is never submitted unfilled.
            if (needsRefs && names.isEmpty()) {
                return Uni.createFrom().<GeneratedImage>failure(new IllegalStateException(
                    "The reference-conditioned portrait workflow needs at least one reference image, but character "
                        + options.characterId() + " has none loadable. Upload reference images for the character "
                        + "before generating."));
            }
            JsonObject workflow = buildWorkflow(job, names, ref2VA, seed, steps, cfg);
            boolean referenceSheet = ref2VA && "sheet".equals(modeNameFor(job.width, job.height));
            return insertPendingRow(imageId, job, options, seed, steps, cfg, referenceSheet)
                .chain(image -> queueManager.submitWithId(imageId, options.conversationId(),
                        options.characterId(), workflow, promptId -> persistPromptId(imageId, promptId))
                    .invoke(jobId -> log.info("Submitted ComfyUI job {} (setAvatar={})", jobId, options.setAvatar()))
                    .onFailure().call(err -> markGenerationFailed(imageId, err.getMessage())
                        .onFailure().recoverWithNull())
                    .replaceWith(image));
        });
    }

    private JsonObject buildWorkflow(ImageJob job, List<String> refNames, boolean ref2VA,
                                     long seed, int steps, double cfg) {
        if (ref2VA) {
            return workflowBuilder.buildRef2VAWorkflow(
                job.template, resolveRef2VAPrompt(job), seed, job.width, job.height, refNames);
        }
        String positive = job.prompt != null ? job.prompt : "";
        if (job.template != null) {
            // A null negative lets the template's own negative node stand.
            JsonObject overrides = new JsonObject()
                .put("positive_prompt", positive)
                .put("negative_prompt", job.negativePrompt)
                .put("width", job.width)
                .put("height", job.height)
                .put("steps", steps)
                .put("cfg", cfg)
                .put("checkpoint", config.getComfyuiDefaultCheckpoint())
                .put("sampler_name", config.getComfyuiDefaultSampler())
                .put("seed", seed);
            String lora = config.getComfyuiDefaultLora();
            if (!lora.isEmpty()) overrides.put("lora", lora);
            return workflowBuilder.buildFromTemplate(job.template, overrides);
        }
        return workflowBuilder.buildTxt2ImgWorkflow(positive, job.negativePrompt,
            job.width, job.height, seed, config.getComfyuiDefaultCheckpoint(), steps);
    }

    private Uni<GeneratedImage> insertPendingRow(String imageId, ImageJob job, GenerationOptions options,
                                                 long seed, int steps, double cfg, boolean referenceSheet) {
        JsonObject metadata = new JsonObject()
            .put("steps", steps)
            .put("cfg", cfg)
            .put("status", "pending");
        if (options.setAvatar()) metadata.put("setAvatar", true);
        if (options.autoPortrait()) metadata.put("autoPortrait", true);
        // Only an H3 eight-panel sheet may be cut into reference crops; a
        // single SDXL portrait of the same size must not be.
        if (referenceSheet) metadata.put("referenceSheet", true);
        String pendingFilePath = "pending/" + imageId;
        String insertQuery = """
            INSERT INTO generated_image (imageId, conversationId, characterId, prompt, negativePrompt, workflowId, width, height, seed, metadata, filePath)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """;
        return pool.preparedQuery(insertQuery)
            .execute(Tuple.tuple()
                .addValue(imageId).addValue(options.conversationId()).addValue(options.characterId())
                .addValue(job.prompt).addValue(job.negativePrompt)
                .addValue(job.workflowId).addValue(job.width).addValue(job.height)
                .addValue(seed).addValue(metadata.encode())
                .addValue(pendingFilePath))
            .map(ignored -> GeneratedImage.builder()
                .imageId(UUID.fromString(imageId))
                .conversationId(options.conversationId() != null ? UUID.fromString(options.conversationId()) : null)
                .characterId(options.characterId() != null ? UUID.fromString(options.characterId()) : null)
                .prompt(job.prompt)
                .negativePrompt(job.negativePrompt)
                .workflowId(job.workflowId)
                .width(job.width)
                .height(job.height)
                .seed(seed)
                .filePath(pendingFilePath)
                .metadata(metadata)
                .createdAt(Time4JHelper.localDateTimeToString(LocalDateTime.now(ZoneOffset.UTC)))
                .build())
            .invoke(ignored -> log.info("Inserted pending image {} (character {}, conversation {})",
                imageId, options.characterId(), options.conversationId()));
    }

    /**
     * Persist the ComfyUI prompt id on the row's metadata the moment /prompt
     * accepts the job; it is the key {@link #reconcileStalePortraits()} uses
     * to re-adopt the render after a backend restart. Runs from the queue
     * manager's dispatch callback, so it subscribes itself; a failed persist
     * only means the row cannot be re-adopted after a restart.
     */
    private void persistPromptId(String imageId, String promptId) {
        String updateQuery = """
            UPDATE generated_image
            SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.promptId', ?)
            WHERE imageId = ?
            """;
        pool.preparedQuery(updateQuery)
            .execute(Tuple.tuple()
                .addValue(promptId).addValue(imageId))
            .subscribe().with(
                ignored -> log.info("Persisted ComfyUI promptId {} for image {}", promptId, imageId),
                err -> log.warn("Failed to persist ComfyUI promptId for image {}: {}", imageId, err.getMessage()));
    }

    private Uni<Void> markGenerationFailed(String imageId, String reason) {
        String updateQuery = """
            UPDATE generated_image
            SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.status', 'failed', '$.failReason', ?)
            WHERE imageId = ?
              AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(COALESCE(metadata, '{}'), '$.status')), 'pending')
                  NOT IN ('complete', 'failed', 'cancelled')
            """;
        return pool.preparedQuery(updateQuery)
            .execute(Tuple.tuple()
                .addValue(reason != null ? reason : "queue rejection")
                .addValue(imageId))
            .replaceWithVoid()
            .invoke(ignored -> log.info("Marked image {} as failed: {}", imageId, reason))
            .onFailure().invoke(err -> log.error("Failed to mark image {} as failed: {}", imageId, err.getMessage()));
    }

    /**
     * Startup reconciliation of image rows a previous process left in
     * flight (chat images and portraits alike). A row whose metadata records
     * a ComfyUI prompt id is re-adopted by the queue manager, so the sweep
     * completes it from ComfyUI's /history (ComfyUI keeps running across
     * backend restarts). A row with no prompt id never reached ComfyUI and is
     * failed with an explicit reason. Cancelled, failed, and complete rows are
     * left alone.
     */
    public Uni<Void> reconcileStalePortraits() {
        if (!config.isComfyuiEnabled()) {
            return Uni.createFrom().voidItem();
        }
        String query = """
            SELECT imageId, conversationId, characterId, metadata FROM generated_image
            WHERE filePath LIKE 'pending/%'
            AND COALESCE(JSON_UNQUOTE(JSON_EXTRACT(COALESCE(metadata, '{}'), '$.status')), 'pending')
                NOT IN ('complete', 'failed', 'cancelled')
            """;
        return pool.preparedQuery(query)
            .execute(Tuple.tuple())
            .chain(rows -> {
                if (rows.size() == 0) {
                    return Uni.createFrom().<Void>voidItem();
                }
                log.info("Reconciling {} in-flight image row(s) after restart", rows.size());
                List<Uni<Void>> updates = new ArrayList<>();
                for (Row row : rows) {
                    String imageId = row.getString("imageId");
                    JsonObject metadata = ServiceHelper.safeGetJsonObject(row, "metadata");
                    String promptId = metadata != null ? metadata.getString("promptId") : null;
                    try {
                        if (promptId != null && !promptId.isBlank()) {
                            queueManager.adoptInFlightJob(imageId, promptId,
                                row.getString("conversationId"), row.getString("characterId"));
                        } else {
                            log.info("Marking stale image {} failed (no prompt id recorded)", imageId);
                            updates.add(markGenerationFailed(imageId,
                                "lost in backend restart: ComfyUI prompt id was never recorded"));
                        }
                    } catch (RuntimeException e) {
                        log.warn("Stale image reconciliation skipped row {}: {}", imageId, e.getMessage());
                    }
                }
                // Sequential so the pool is not flooded and every update's
                // outcome surfaces on the returned Uni.
                return updates.stream()
                    .reduce(Uni.createFrom().<Void>voidItem(),
                        (acc, update) -> acc.chain(ignored -> update),
                        (a, b) -> a);
            })
            .onFailure().invoke(err ->
                log.error("Stale image reconciliation failed: {}", err.getMessage()));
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
        if (mode != null && modes.getValue(mode) instanceof JsonObject modeParams) {
            base = modeParams.getString("prompt");
        }
        if (base == null) base = templatePromptText(job.template);
        String text = ComfyUIWorkflowBuilder.fillPromptSlots(base, job.worldState);
        if (job.prompt != null && !job.prompt.isBlank() && !text.contains(job.prompt.trim())) {
            text = text + " " + job.prompt.trim();
        }
        return text;
    }

    static String modeNameFor(int width, int height) {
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
