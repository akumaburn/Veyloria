package com.eonmux.chatllm.comfyui;

import com.eonmux.chatllm.config.AppConfig;
import com.eonmux.chatllm.config.RoleplayEventAddresses;
import com.eonmux.chatllm.services.SheetRefService;
import com.eonmux.chatllm.utils.ServiceHelper;
import com.eonmux.chatllm.utils.Time4JHelper;
import io.quarkus.runtime.StartupEvent;
import io.smallrye.mutiny.Uni;
import io.vertx.core.http.WebSocket;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.RowSet;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Serial ComfyUI job queue. Owns the lifecycle of every render from submit to
 * a terminal generated_image row: dispatch to ComfyUI, completion detection on
 * a dedicated sweep thread, image persistence, avatar/reference-crop
 * derivation for portrait jobs, failure marking, and cancellation.
 *
 * <p>Queue state ({@code pendingQueue} and membership of {@code activeJobs})
 * only changes under {@code stateLock}, so the capacity check, the
 * concurrency cap, and dispatch are atomic. {@code activeJobs} is a
 * concurrent map so the sweep and the progress socket can read it without
 * taking the lock.
 */
@ApplicationScoped
@Slf4j
public class ComfyUIQueueManager {

    /** Metadata statuses after which a generated_image row never changes again. */
    public static final List<String> TERMINAL_STATUSES = List.of("complete", "failed", "cancelled");

    // Limit concurrent jobs to 1: the peer runs a single GPU.
    private static final int MAX_CONCURRENT_JOBS = 1;
    // Hard cap on poll iterations so a job that never completes (ComfyUI crash,
    // eviction, network) doesn't poll forever. At 2s/sweep this is ~10 minutes.
    private static final int MAX_POLL_ITERATIONS = 300;
    private static final int TOTAL_STEPS = 20;
    // Bound for a single /history or step-progress request on the sweep
    // thread. await().atMost() arms its deadline at call time, so it fires
    // even when the request Uni never emits.
    private static final long POLL_TIMEOUT_SECONDS = 10;
    // Bound for each row-persistence query run on the sweep thread.
    private static final long DB_TIMEOUT_SECONDS = 10;
    // Consecutive sweep errors tolerated before a job is failed.
    private static final int MAX_CONSECUTIVE_POLL_ERRORS = 5;
    private static final long SWEEP_INTERVAL_MS = 2000;
    // Reconnect delay for the ComfyUI progress socket.
    private static final long WS_RECONNECT_DELAY_MS = 5000;
    // Excludes rows that reached a terminal state, so a cancelled or failed
    // row is never overwritten by a late completion or failure.
    private static final String NOT_TERMINAL_SQL =
        "COALESCE(JSON_UNQUOTE(JSON_EXTRACT(COALESCE(metadata, '{}'), '$.status')), 'pending') "
            + "NOT IN ('complete', 'failed', 'cancelled')";

    private final Vertx vertx;
    private final AppConfig config;
    private final ComfyUIClient client;
    private final Pool mysqlPool;
    private final SheetRefService sheetRefService;

    private final Object stateLock = new Object();
    private final Deque<QueueItem> pendingQueue = new ArrayDeque<>();
    private final Map<String, QueueItem> activeJobs = new ConcurrentHashMap<>();
    // H3 clip length of the most recently dispatched H3 graph; guarded by stateLock.
    private int lastH3Length = ComfyUIWorkflowBuilder.H3_LENGTH_LONG;

    private final Map<String, Integer> pollCounters = new ConcurrentHashMap<>();
    // Consecutive poll errors (timeouts, connection failures) per job. A
    // briefly unreachable ComfyUI must not kill a job on the first blip, but
    // a peer that is down for good must not be polled until the iteration cap.
    private final Map<String, Integer> pollErrors = new ConcurrentHashMap<>();
    // Last step fraction seen on the ComfyUI /ws progress stream, keyed by
    // prompt id. The peer's build does not implement the HTTP step-progress
    // endpoint, so the socket is the only source of true per-step progress;
    // the sweep uses it as a floor when its own step probe comes back empty.
    private final Map<String, Double> lastWsProgress = new ConcurrentHashMap<>();
    private final AtomicLong wsFrameCount = new AtomicLong();
    // Prompt ids already logged as "not an app job", so external renders do
    // not produce one log line per sampling step.
    private final Set<String> warnedUnknownPrompts =
        Collections.synchronizedSet(Collections.newSetFromMap(new LinkedHashMap<>()));

    // Single sweep task on a dedicated daemon thread drives all completion
    // detection. Each job is isolated in its own try/catch with bounded
    // blocking calls, so one wedged job cannot stall the others.
    private ScheduledExecutorService sweepScheduler;
    private volatile WebSocket progressSocket;
    private volatile boolean wsStopped;

    @Inject
    public ComfyUIQueueManager(Vertx vertx, AppConfig config, ComfyUIClient client,
                                Pool mysqlPool, SheetRefService sheetRefService) {
        this.vertx = vertx;
        this.config = config;
        this.client = client;
        this.mysqlPool = mysqlPool;
        this.sheetRefService = sheetRefService;
    }

    // Default constructor for CDI proxying.
    protected ComfyUIQueueManager() {
        this.vertx = null;
        this.config = null;
        this.client = null;
        this.mysqlPool = null;
        this.sheetRefService = null;
    }

    @Data
    public static class QueueItem {
        private String jobId;
        private String promptId;
        private String conversationId;
        private String characterId;
        private JsonObject workflow;
        // Noise seed captured from the submitted graph; the completion
        // update's COALESCE(?, seed) keeps the row's seed when this is null.
        private Long seed;
        private String status; // "pending", "queued", "processing", "complete", "error"
        private String resultUrl;
        private LocalDateTime createdAt;
        // Set once the job is cancelled; completion and failure handling
        // ignore a cancelled item.
        private volatile boolean cancelled;
        // Receives the ComfyUI prompt id as soon as /prompt accepts the job,
        // so the caller can persist it for post-restart reconciliation.
        private transient Consumer<String> onPromptId;
    }

    /**
     * The peer's ComfyUI only streams {@code progress} frames to WebSocket
     * clients that connected before the render started, so this bean is
     * created at boot (observing StartupEvent) and the socket opens before
     * any render can be submitted.
     */
    void onStartup(@Observes StartupEvent event) {
        log.info("ComfyUIQueueManager: startup (enabled={})", config.isComfyuiEnabled());
    }

    @PostConstruct
    void init() {
        if (!config.isComfyuiEnabled()) {
            log.info("ComfyUI disabled; queue manager idle (no sweep, no progress socket)");
            return;
        }
        sweepScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "comfyui-sweep");
            t.setDaemon(true);
            return t;
        });
        sweepScheduler.scheduleAtFixedRate(this::sweepActiveJobs, SWEEP_INTERVAL_MS, SWEEP_INTERVAL_MS, TimeUnit.MILLISECONDS);
        startProgressSocket();
        log.info("ComfyUIQueueManager initialized (maxQueueSize={}, sweepIntervalMs={})",
            config.getComfyuiMaxQueueSize(), SWEEP_INTERVAL_MS);
    }

    /**
     * Keep an open WebSocket to ComfyUI's /ws endpoint and turn its
     * {@code progress} events ({@code {type:"progress", data:{value, max,
     * prompt_id}}}, one per sampling step) into {@code $.progress} writes.
     * Frames arrive on an event-loop thread, so the blocking DB write is
     * offloaded to the sweep thread. Connect failures and drops are retried
     * after a flat delay; a dead socket only costs the percentage display.
     */
    private void startProgressSocket() {
        if (wsStopped) return;
        if (progressSocket != null) return;
        int port = config.getComfyuiPort();
        String host = config.getComfyuiHost();
        vertx.getDelegate().createWebSocketClient().connect(port, host, "/ws")
            .onSuccess(ws -> {
                this.progressSocket = ws;
                log.info("ComfyUI progress socket connected (ws://{}:{}/ws)", host, port);
                ws.textMessageHandler(this::handleSocketFrame);
                ws.closeHandler(v -> {
                    this.progressSocket = null;
                    log.info("ComfyUI progress socket closed; reconnecting in {}ms", WS_RECONNECT_DELAY_MS);
                    scheduleSocketReconnect();
                });
                ws.exceptionHandler(err ->
                    log.warn("ComfyUI progress socket error: {}", err.getMessage()));
            })
            .onFailure(err -> {
                log.warn("ComfyUI progress socket connect failed: {}; retrying in {}ms",
                    err.getMessage(), WS_RECONNECT_DELAY_MS);
                scheduleSocketReconnect();
            });
    }

    private void scheduleSocketReconnect() {
        if (wsStopped) return;
        vertx.setTimer(WS_RECONNECT_DELAY_MS, id -> startProgressSocket());
    }

    private void handleSocketFrame(String text) {
        try {
            long n = wsFrameCount.incrementAndGet();
            if (n == 1) {
                log.info("ComfyUI WS first frame received: {}", text.length() > 200 ? text.substring(0, 200) : text);
            }
            JsonObject msg = new JsonObject(text);
            if (!"progress".equals(msg.getString("type"))) return;
            JsonObject data = msg.getJsonObject("data");
            if (data == null) return;
            String promptId = data.getString("prompt_id");
            int value = data.getInteger("value", 0);
            int max = data.getInteger("max", 0);
            if (promptId == null || max <= 0) return;
            double fraction = Math.min((double) value / max, 1.0);
            QueueItem item = findActiveByPromptId(promptId);
            if (item == null) {
                // External render (peer's own UI, other client): log once per prompt.
                if (warnedUnknownPrompts.size() > 32) warnedUnknownPrompts.clear();
                if (warnedUnknownPrompts.add(promptId)) {
                    log.info("ComfyUI WS progress for non-app prompt {} (active jobs: {})",
                        promptId, activeJobs.keySet());
                }
                return;
            }
            lastWsProgress.put(promptId, fraction);
            if (n % 5 == 0 || value == max) {
                log.info("ComfyUI WS progress for job {}: step {}/{}", item.getJobId(), value, max);
            }
            sweepScheduler.execute(() -> persistRenderProgress(item, fraction));
        } catch (Throwable t) {
            // Non-JSON frames (heartbeats, protocol noise) are expected.
            log.warn("Ignoring frame from ComfyUI socket: {}", t.toString());
        }
    }

    private QueueItem findActiveByPromptId(String promptId) {
        for (QueueItem item : activeJobs.values()) {
            if (promptId.equals(item.getPromptId())) return item;
        }
        return null;
    }

    /**
     * Queue a workflow under a caller-supplied job id (the generated_image
     * imageId, so completion persistence updates that row). The callback
     * receives the ComfyUI prompt id once /prompt accepts the job. Fails when
     * ComfyUI is disabled or the queue is full; the job is never enqueued in
     * that case.
     */
    public Uni<String> submitWithId(String jobId, String conversationId, String characterId,
                                     JsonObject workflow, Consumer<String> onPromptId) {
        if (!config.isComfyuiEnabled()) {
            return Uni.createFrom().failure(new IllegalStateException("Image generation is disabled"));
        }
        QueueItem item = new QueueItem();
        item.setJobId(jobId);
        item.setConversationId(conversationId);
        item.setCharacterId(characterId);
        item.setWorkflow(workflow);
        item.setSeed(extractSeed(workflow));
        item.setStatus("pending");
        item.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        item.setOnPromptId(onPromptId);

        int maxQueueSize = config.getComfyuiMaxQueueSize();
        synchronized (stateLock) {
            if (pendingQueue.size() + activeJobs.size() >= maxQueueSize) {
                return Uni.createFrom().failure(new IllegalStateException(
                    "Image generation queue is full (max " + maxQueueSize + ")"));
            }
            pendingQueue.add(item);
        }
        processQueue();
        return Uni.createFrom().item(jobId);
    }

    /**
     * Re-adopt a job whose ComfyUI prompt id is already known (startup
     * reconciliation of rows a previous process left pending). The sweep
     * completes it from ComfyUI's /history when the render is done.
     */
    public void adoptInFlightJob(String jobId, String promptId, String conversationId, String characterId) {
        if (!config.isComfyuiEnabled()) return;
        synchronized (stateLock) {
            QueueItem existing = activeJobs.get(jobId);
            if (existing != null) {
                existing.setPromptId(promptId);
                return;
            }
            QueueItem item = new QueueItem();
            item.setJobId(jobId);
            item.setPromptId(promptId);
            item.setConversationId(conversationId);
            item.setCharacterId(characterId);
            item.setStatus("processing");
            item.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
            activeJobs.put(jobId, item);
        }
        log.info("Adopted in-flight ComfyUI job {} (prompt {}) for reconciliation", jobId, promptId);
    }

    /**
     * Cancel a job. A pending job is dropped before it reaches ComfyUI. An
     * active job leaves the active set immediately (freeing the slot), is
     * flagged so a completion already in progress is ignored, and is
     * interrupted or removed from ComfyUI's own queue. Returns false when the
     * manager does not hold the job (already finished or unknown).
     */
    public boolean cancel(String jobId) {
        if (jobId == null) return false;
        QueueItem active;
        synchronized (stateLock) {
            for (QueueItem pending : pendingQueue) {
                if (jobId.equals(pending.getJobId())) {
                    pending.setCancelled(true);
                    pendingQueue.remove(pending);
                    log.info("ComfyUI job {} cancelled before dispatch", jobId);
                    return true;
                }
            }
            active = activeJobs.remove(jobId);
            if (active == null) return false;
            active.setCancelled(true);
        }
        clearJobTracking(active);
        log.info("ComfyUI job {} cancelled while active (prompt {})", jobId, active.getPromptId());
        // A null prompt id means /prompt has not answered yet; the dispatch
        // callback sees the cancelled flag and aborts the prompt itself.
        if (active.getPromptId() != null) {
            abortInComfyUI(active);
        }
        processQueue();
        return true;
    }

    private void abortInComfyUI(QueueItem item) {
        client.cancelPrompt(item.getPromptId())
            .subscribe().with(
                ignored -> log.info("Aborted ComfyUI prompt {} for cancelled job {}", item.getPromptId(), item.getJobId()),
                err -> log.warn("Failed to abort ComfyUI prompt {} for cancelled job {}: {}",
                    item.getPromptId(), item.getJobId(), err.getMessage()));
    }

    /** Dispatch the next pending job when a slot is free. */
    void processQueue() {
        QueueItem item;
        synchronized (stateLock) {
            if (activeJobs.size() >= MAX_CONCURRENT_JOBS) return;
            item = pendingQueue.poll();
            if (item == null) return;
            item.setStatus("queued");
            activeJobs.put(item.getJobId(), item);
            int length = ComfyUIWorkflowBuilder.nextH3Length(lastH3Length);
            if (ComfyUIWorkflowBuilder.setH3Length(item.getWorkflow(), length)) {
                lastH3Length = length;
            }
        }
        logQueuePayload(item);

        client.queuePrompt(item.getWorkflow())
            .subscribe().with(
                promptId -> onDispatched(item, promptId),
                err -> {
                    if (item.isCancelled()) {
                        log.info("ComfyUI submit for cancelled job {} failed: {}", item.getJobId(), err.getMessage());
                        return;
                    }
                    failJob(item, "ComfyUI submit failed: " + err.getMessage());
                });
    }

    private void onDispatched(QueueItem item, String promptId) {
        item.setPromptId(promptId);
        if (item.isCancelled()) {
            log.info("ComfyUI job {} was cancelled during submit; aborting prompt {}", item.getJobId(), promptId);
            abortInComfyUI(item);
            return;
        }
        item.setStatus("processing");
        log.info("ComfyUI job {} queued as prompt {}", item.getJobId(), promptId);
        publishProgress(item.getConversationId(), item.getJobId(), 0.0, 0, TOTAL_STEPS, "processing");
        Consumer<String> callback = item.getOnPromptId();
        if (callback != null) {
            try {
                callback.accept(promptId);
            } catch (RuntimeException e) {
                log.warn("promptId callback for job {} failed: {}", item.getJobId(), e.getMessage());
            }
        }
    }

    /**
     * One sweep over all active jobs, driven by the shared scheduler thread.
     * Each job is isolated in its own try/catch, so one wedged peer can never
     * stall the others or kill the scheduled task.
     */
    private void sweepActiveJobs() {
        for (QueueItem item : new ArrayList<>(activeJobs.values())) {
            try {
                sweepOne(item);
            } catch (Throwable t) {
                log.error("ComfyUI sweep failed for job {}: {}", item.getJobId(), t.toString(), t);
            }
        }
    }

    /**
     * Poll one job's /history entry with a hard bound. An entry whose status
     * is {@code error} fails the job with ComfyUI's message; a finished entry
     * completes it once its output image is known; anything else publishes
     * running progress.
     */
    void sweepOne(QueueItem item) {
        if (item.getPromptId() == null || item.isCancelled()) return;

        int count = pollCounters.merge(item.getJobId(), 1, Integer::sum);
        if (count >= MAX_POLL_ITERATIONS) {
            failJob(item, "ComfyUI generation timed out after " + (MAX_POLL_ITERATIONS * SWEEP_INTERVAL_MS / 1000) + "s");
            return;
        }

        JsonObject entry;
        try {
            // atMost throws TimeoutException without declaring it, so the
            // catch is a plain Exception with an instanceof check.
            entry = client.getProgress(item.getPromptId())
                .await().atMost(Duration.ofSeconds(POLL_TIMEOUT_SECONDS));
        } catch (Exception e) {
            String reason = (e instanceof TimeoutException)
                ? "progress poll timed out after " + POLL_TIMEOUT_SECONDS + "s"
                : "progress poll failed: " + e.getMessage();
            handlePollError(item, reason);
            return;
        }
        pollErrors.remove(item.getJobId());
        if (entry == null) entry = new JsonObject();

        JsonObject status = entry.getJsonObject("status", new JsonObject());
        String statusStr = status.getString("status_str");
        if ("error".equals(statusStr)) {
            failJob(item, "ComfyUI reported an error: " + describeHistoryError(status));
            return;
        }
        boolean finished = status.getBoolean("completed", false)
            || "success".equals(statusStr)
            || entry.containsKey("outputs");
        log.debug("ComfyUI job {} poll: finished={} statusStr={}", item.getJobId(), finished, statusStr);

        if (!finished) {
            publishRunningProgress(item, count);
            return;
        }

        List<String> images = ComfyUIClient.outputImageUrls(client.getBaseUrl(), entry);
        if (images.isEmpty()) {
            failJob(item, "ComfyUI finished without producing an image");
            return;
        }
        item.setResultUrl(images.get(0));
        finishJob(item);
    }

    /**
     * Publish in-flight progress. Real per-step data comes from ComfyUI's
     * step-progress endpoint when the build supports it; otherwise the
     * socket's last fraction is used as a floor over a poll-count estimate.
     */
    private void publishRunningProgress(QueueItem item, int pollCount) {
        JsonObject step = null;
        try {
            step = client.getStepProgress(item.getPromptId())
                .await().atMost(Duration.ofSeconds(POLL_TIMEOUT_SECONDS));
        } catch (Throwable t) {
            // Progress is an enrichment; a failure here must not touch the
            // job's poll-error accounting.
        }
        int realTotal = step != null ? step.getInteger("value_full", 0) : 0;
        double progressValue;
        int currentStep;
        int totalSteps;
        if (realTotal > 0) {
            currentStep = step.getInteger("value", 0);
            totalSteps = realTotal;
            progressValue = (double) currentStep / realTotal;
            persistRenderProgress(item, progressValue);
        } else {
            currentStep = Math.min(pollCount, TOTAL_STEPS);
            progressValue = Math.min((double) currentStep / TOTAL_STEPS, 0.95);
            totalSteps = TOTAL_STEPS;
            Double ws = lastWsProgress.get(item.getPromptId());
            if (ws != null && ws > progressValue) {
                progressValue = Math.min(ws, 0.95);
                currentStep = (int) Math.round(ws * totalSteps);
            }
        }
        publishProgress(item.getConversationId(), item.getJobId(), progressValue, currentStep, totalSteps, "running");
    }

    /**
     * The most useful line from a failed /history entry's status messages:
     * the {@code execution_error} exception message (with the failing node
     * type) or an interruption notice.
     */
    static String describeHistoryError(JsonObject status) {
        JsonArray messages = status.getJsonArray("messages", new JsonArray());
        for (int i = 0; i < messages.size(); i++) {
            if (!(messages.getValue(i) instanceof JsonArray message) || message.size() < 2) continue;
            String type = message.getString(0);
            JsonObject data = message.getValue(1) instanceof JsonObject d ? d : new JsonObject();
            if ("execution_error".equals(type)) {
                String text = data.getString("exception_message", "unknown error").trim();
                String nodeType = data.getString("node_type");
                return nodeType != null ? text + " (node " + nodeType + ")" : text;
            }
            if ("execution_interrupted".equals(type)) {
                return "execution interrupted";
            }
        }
        return "no error detail recorded";
    }

    /**
     * Release a finished job's slot, persist its result, publish the outcome,
     * and dispatch the next job.
     */
    private void finishJob(QueueItem item) {
        synchronized (stateLock) {
            if (!activeJobs.remove(item.getJobId(), item)) {
                // Cancelled (or failed) concurrently; the result is discarded.
                return;
            }
        }
        clearJobTracking(item);
        try {
            CompletionOutcome outcome = completeJob(item);
            if (outcome == CompletionOutcome.COMPLETED) {
                item.setStatus("complete");
                publishProgress(item.getConversationId(), item.getJobId(), 1.0, TOTAL_STEPS, TOTAL_STEPS, "complete");
            } else if (outcome == CompletionOutcome.PERSIST_FAILED) {
                item.setStatus("error");
                publishProgress(item.getConversationId(), item.getJobId(), 0.0, 0, TOTAL_STEPS, "failed");
            }
        } finally {
            processQueue();
        }
    }

    enum CompletionOutcome { COMPLETED, SKIPPED, PERSIST_FAILED }

    /**
     * Mark the row complete with the output image, then run the
     * post-completion work: the conversation image topic and, for portrait
     * jobs only ({@code $.setAvatar} or {@code $.autoPortrait} in the row
     * metadata), the character's avatar and, for an H3 reference sheet, its
     * reference crops. A row that is already cancelled or failed is left
     * untouched and nothing else runs. Every query is bounded.
     */
    CompletionOutcome completeJob(QueueItem item) {
        try {
            String updateQuery = "UPDATE generated_image SET filePath = ?, seed = COALESCE(?, seed), "
                + "metadata = JSON_SET(COALESCE(metadata, '{}'), '$.status', 'complete', '$.progress', 100) "
                + "WHERE imageId = ? AND " + NOT_TERMINAL_SQL;
            RowSet<Row> updated = mysqlPool.preparedQuery(updateQuery)
                .execute(Tuple.of(item.getResultUrl(), item.getSeed(), item.getJobId()))
                .await().atMost(Duration.ofSeconds(DB_TIMEOUT_SECONDS));
            if (updated.rowCount() == 0) {
                log.info("ComfyUI job {} finished but its row is cancelled, failed, or gone; result discarded",
                    item.getJobId());
                return CompletionOutcome.SKIPPED;
            }
            log.info("ComfyUI job {} row marked complete: {}", item.getJobId(), item.getResultUrl());
        } catch (Throwable t) {
            // The row stays pending with its prompt id recorded, so startup
            // reconciliation re-adopts and completes it from /history.
            log.error("Failed to persist completion for ComfyUI job {}: {}", item.getJobId(), t.toString(), t);
            return CompletionOutcome.PERSIST_FAILED;
        }

        try {
            String selectQuery = "SELECT imageId, conversationId, characterId, prompt, negativePrompt, width, height, "
                + "seed, filePath, thumbnailPath, sceneContext, metadata, createdAt FROM generated_image WHERE imageId = ?";
            RowSet<Row> rows = mysqlPool.preparedQuery(selectQuery)
                .execute(Tuple.of(item.getJobId()))
                .await().atMost(Duration.ofSeconds(DB_TIMEOUT_SECONDS));
            if (rows.size() == 0) {
                log.warn("ComfyUI job {} complete but no generated_image row found", item.getJobId());
                return CompletionOutcome.COMPLETED;
            }
            Row row = rows.iterator().next();
            publishImageGenerated(row);
            JsonObject metadata = ServiceHelper.safeGetJsonObject(row, "metadata");
            if (isPortraitJob(metadata)) {
                applyPortrait(item, row, isReferenceSheet(metadata));
            }
        } catch (Throwable t) {
            log.error("Post-completion work failed for ComfyUI job {}: {}", item.getJobId(), t.toString(), t);
        }
        return CompletionOutcome.COMPLETED;
    }

    /** True when the row records the intent to make its image the character's avatar. */
    static boolean isPortraitJob(JsonObject metadata) {
        if (metadata == null) return false;
        return Boolean.TRUE.equals(metadata.getValue("setAvatar"))
            || Boolean.TRUE.equals(metadata.getValue("autoPortrait"));
    }

    private void publishImageGenerated(Row row) {
        String conversationId = row.getString("conversationId");
        if (conversationId == null) return;
        JsonObject event = new JsonObject()
            .put("imageId", row.getString("imageId"))
            .put("conversationId", conversationId)
            .put("characterId", row.getString("characterId"))
            .put("prompt", row.getString("prompt"))
            .put("negativePrompt", row.getString("negativePrompt"))
            .put("filePath", row.getString("filePath"))
            .put("thumbnailPath", row.getString("thumbnailPath"))
            .put("width", row.getInteger("width"))
            .put("height", row.getInteger("height"))
            .put("seed", row.getLong("seed"))
            .put("sceneContext", row.getString("sceneContext"))
            .put("createdAt", row.getLocalDateTime("createdAt") != null
                ? Time4JHelper.localDateTimeToString(row.getLocalDateTime("createdAt")) : null);
        vertx.eventBus().publish(RoleplayEventAddresses.IMAGE_GENERATED + conversationId, event);
    }

    /** True when the row is an H3 eight-panel sheet whose panels become reference crops. */
    static boolean isReferenceSheet(JsonObject metadata) {
        return metadata != null && Boolean.TRUE.equals(metadata.getValue("referenceSheet"));
    }

    /**
     * Make a finished portrait the character's face. The stored avatar is the
     * render URL itself (the edit form masks pipeline /view links). The eight
     * reference crops are derived only from an H3 reference sheet: a single
     * SDXL portrait cut into panels would give the reference graph slices of
     * one face labelled as back, arm and leg views.
     */
    private void applyPortrait(QueueItem item, Row row, boolean referenceSheet) {
        String characterId = row.getString("characterId");
        if (characterId == null || characterId.isEmpty()) return;
        mysqlPool.preparedQuery("UPDATE `character` SET avatar = ? WHERE characterUUID = ?")
            .execute(Tuple.of(item.getResultUrl(), characterId))
            .await().atMost(Duration.ofSeconds(DB_TIMEOUT_SECONDS));
        log.info("Set character {} avatar from image {}", characterId, item.getJobId());
        if (referenceSheet) {
            sheetRefService.deriveReferences(characterId, item.getResultUrl())
                .await().atMost(Duration.ofSeconds(DB_TIMEOUT_SECONDS * 3));
            log.info("Derived sheet reference crops for character {} from image {}", characterId, item.getJobId());
        }
    }

    /**
     * Count a transient poll error; fail the job only after a run of
     * consecutive failures so a brief peer hiccup doesn't kill a render.
     */
    private void handlePollError(QueueItem item, String reason) {
        int errors = pollErrors.merge(item.getJobId(), 1, Integer::sum);
        if (errors >= MAX_CONSECUTIVE_POLL_ERRORS) {
            failJob(item, "repeated ComfyUI poll failures, last: " + reason);
        } else {
            log.warn("ComfyUI job {} poll error ({}/{}): {}",
                item.getJobId(), errors, MAX_CONSECUTIVE_POLL_ERRORS, reason);
        }
    }

    /**
     * Read the noise seed from a submitted workflow graph (node id to node
     * object). Handles both KSampler's {@code seed} and custom samplers'
     * {@code noise_seed}. ComfyUI's /history entries do not record the
     * submitted graph, so the seed is captured here at submit time. Total:
     * malformed input yields 0 instead of throwing.
     */
    static long extractSeed(JsonObject graph) {
        if (graph == null) return 0L;
        try {
            for (String nodeId : graph.fieldNames()) {
                if (!(graph.getValue(nodeId) instanceof JsonObject node)) continue;
                JsonObject inputs = node.getJsonObject("inputs");
                if (inputs == null) continue;
                if (inputs.containsKey("noise_seed")) return inputs.getLong("noise_seed", 0L);
                if ("KSampler".equals(node.getString("class_type", "")) && inputs.containsKey("seed")) {
                    return inputs.getLong("seed", 0L);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Seed extraction failed on workflow graph: {}", e.getMessage());
        }
        return 0L;
    }

    /**
     * Log the exact graph about to be POSTed: the H3 prompt head, noise seed,
     * clip length, and reference image names. ComfyUI's /history entries
     * strip the submitted prompt, so this line is the only local record of
     * what was sent.
     */
    static void logQueuePayload(QueueItem item) {
        JsonObject graph = item.getWorkflow();
        if (graph == null) return;
        String promptHead = null;
        Long seed = null;
        Object length = null;
        List<String> refs = new ArrayList<>();
        try {
            for (String nodeId : graph.fieldNames()) {
                if (!(graph.getValue(nodeId) instanceof JsonObject node)) continue;
                JsonObject inputs = node.getJsonObject("inputs");
                if (inputs == null) continue;
                if ("MiniMaxH3ReferenceToVideo".equals(node.getString("class_type", ""))) {
                    promptHead = inputs.getString("prompt", "");
                    length = inputs.getValue("length");
                }
                if (inputs.containsKey("noise_seed")) seed = inputs.getLong("noise_seed");
                if ("LoadImage".equals(node.getString("class_type", ""))) {
                    refs.add(inputs.getString("image", ""));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Queue payload logging failed for job {}: {}", item.getJobId(), e.getMessage());
            return;
        }
        log.info("ComfyUI queue payload for job {}: h3_prompt_head='{}' seed={} length={} refs=[{}]",
            item.getJobId(),
            promptHead == null ? "<no H3 node>"
                : (promptHead.length() > 90 ? promptHead.substring(0, 90) + "..." : promptHead),
            seed, length, String.join(", ", refs));
    }

    /**
     * Fail a job: free its slot, mark its row failed, publish a failed
     * progress event, and dispatch the next job. Every step is isolated so a
     * failure in one never skips the others, and the queue always drains. A
     * cancelled job only frees its slot. Runs on event-loop threads too
     * (dispatch failure), so the row update is a non-blocking subscribe.
     */
    void failJob(QueueItem item, String reason) {
        try {
            item.setStatus("error");
            synchronized (stateLock) {
                activeJobs.remove(item.getJobId(), item);
            }
            clearJobTracking(item);
            log.warn("ComfyUI job {} failed: {}", item.getJobId(), reason);
            if (!item.isCancelled()) {
                markRowFailed(item.getJobId(), reason);
                publishProgress(item.getConversationId(), item.getJobId(), 0.0, 0, TOTAL_STEPS, "failed");
            }
        } catch (RuntimeException e) {
            log.error("Failure cleanup for ComfyUI job {} hit an error: {}", item.getJobId(), e.toString(), e);
        } finally {
            processQueue();
        }
    }

    private void markRowFailed(String jobId, String reason) {
        try {
            String failQuery = "UPDATE generated_image SET metadata = JSON_SET(COALESCE(metadata, '{}'), "
                + "'$.status', 'failed', '$.failReason', ?) WHERE imageId = ? AND " + NOT_TERMINAL_SQL;
            mysqlPool.preparedQuery(failQuery)
                .execute(Tuple.of(reason, jobId))
                .ifNoItem().after(Duration.ofSeconds(DB_TIMEOUT_SECONDS))
                .failWith(() -> new TimeoutException("row-failed UPDATE for job " + jobId
                    + " took longer than " + DB_TIMEOUT_SECONDS + "s"))
                .subscribe().with(
                    ignored -> log.info("ComfyUI job {} row marked failed", jobId),
                    err -> log.error("Failed to mark image row {} failed: {}", jobId, err.getMessage()));
        } catch (RuntimeException e) {
            log.error("Failed to mark image row {} failed: {}", jobId, e.getMessage());
        }
    }

    /** Drop the per-job poll and progress bookkeeping. Tolerates a null prompt id. */
    private void clearJobTracking(QueueItem item) {
        pollCounters.remove(item.getJobId());
        pollErrors.remove(item.getJobId());
        if (item.getPromptId() != null) {
            lastWsProgress.remove(item.getPromptId());
        }
    }

    /**
     * Persist the in-flight render progress into the row's metadata
     * ({@code $.progress}, 0-100) so the character list can show it while
     * the portrait renders. Runs on the sweep thread; a failure is logged and
     * dropped.
     */
    private void persistRenderProgress(QueueItem item, double progressFraction) {
        if (item.getJobId() == null || item.isCancelled()) return;
        int percent = (int) Math.round(progressFraction * 100);
        try {
            mysqlPool.preparedQuery(
                    "UPDATE generated_image SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.progress', ?) "
                        + "WHERE imageId = ? AND " + NOT_TERMINAL_SQL)
                .execute(Tuple.of(percent, item.getJobId()))
                .await().atMost(Duration.ofSeconds(DB_TIMEOUT_SECONDS));
        } catch (Throwable t) {
            log.warn("Failed to persist render progress for image {}: {}", item.getJobId(), t.toString());
        }
    }

    private void publishProgress(String conversationId, String jobId, double progress, int currentStep, int totalSteps, String status) {
        if (conversationId == null) return;
        JsonObject event = new JsonObject()
            .put("promptId", jobId)
            .put("conversationId", conversationId)
            .put("progress", progress)
            .put("currentStep", currentStep)
            .put("totalSteps", totalSteps)
            .put("status", status);
        vertx.eventBus().publish(RoleplayEventAddresses.IMAGE_PROGRESS + conversationId, event);
    }

    @PreDestroy
    public void stop() {
        wsStopped = true;
        if (progressSocket != null) {
            progressSocket.close();
        }
        if (sweepScheduler != null) {
            sweepScheduler.shutdownNow();
        }
    }
}
