package com.eonmux.chatllm.comfyui;

import com.eonmux.chatllm.config.AppConfig;
import com.eonmux.chatllm.config.RoleplayEventAddresses;
import com.eonmux.chatllm.services.SheetRefService;
import com.eonmux.chatllm.utils.Time4JHelper;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.core.http.WebSocket;
import io.vertx.mutiny.sqlclient.Tuple;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

@ApplicationScoped
@Slf4j
public class ComfyUIQueueManager {

    private final Vertx vertx;
    private final AppConfig config;
    private final ComfyUIClient client;
    // The manager owns job→row persistence end-to-end. The old design
    // published comfyui.job.complete/failed over the event bus to the
    // ImageResolver consumer, whose pool UPDATE Unis silently never
    // terminated (observed at boot: row stuck `pending` while ComfyUI had
    // already finished the render), so the row was never marked complete.
    private final Pool mysqlPool;
    private final SheetRefService sheetRefService;
    private final Queue<QueueItem> pendingQueue = new ConcurrentLinkedQueue<>();
    private final Map<String, QueueItem> activeJobs = new ConcurrentHashMap<>();
    private final Map<String, Integer> pollCounters = new ConcurrentHashMap<>();
    // Consecutive poll errors (timeouts, connection failures) per job. A
    // transiently unreachable ComfyUI must not kill a job on the first blip,
    // but a peer that is down for good must not be polled for 10 minutes
    // before the iteration cap notices.
    private final Map<String, Integer> pollErrors = new ConcurrentHashMap<>();
    // One sweep task on a dedicated daemon thread drives ALL completion
    // detection. Replaces the old per-job vertx.setPeriodic timers: a
    // periodic timer's handler that throws (or a request Uni that never
    // terminates) silently kills just that job's timer, and the failure was
    // invisible. A single sweep with per-job try/catch and hard
    // CompletableFuture.get(timeout) bounds keeps one wedged job from stalling
    // the others, and the timeout is armed at call time — it does not depend
    // on the request Uni emitting onSubscribe.
    private java.util.concurrent.ScheduledExecutorService sweepScheduler;

    // Limit concurrent jobs to 1 (serial processing). Previously processQueue
    // polled an item on every submit with no concurrency guard, so concurrent
    // submits could run multiple jobs at once against a single-GPU ComfyUI.
    private static final int MAX_CONCURRENT_JOBS = 1;
    // Hard cap on poll iterations so a job that never completes (ComfyUI crash,
    // eviction, network) doesn't poll forever. At 2s/sweep this is ~10 minutes.
    private static final int MAX_POLL_ITERATIONS = 300;
    private static final int TOTAL_STEPS = 20;
    // Hard bound for a single /history (or output) request. The Vert.x mutiny
    // WebClient request Uni can wedge without any terminal event (observed:
    // no onSubscribe, so Uni-level timeout guards never arm); Future.get is
    // the only bound that is armed at call time.
    private static final long POLL_TIMEOUT_SECONDS = 10;
    // Hard bound for the row-persistence queries run on the sweep thread at
    // completion/failure. await().atMost() arms its deadline at call time, so
    // a wedged pool Uni (no onSubscribe, no terminal event) still resolves
    // as a TimeoutException instead of stalling the sweep forever.
    private static final long DB_TIMEOUT_SECONDS = 10;
    /**
     * Value stored in `character.avatar` when the face image was rendered by
     * this pipeline. A marker, not a URL: the raw /view link points at the
     * internal render host and is useless (and leaky) in the edit form, so the
     * frontend shows a read-only "generated on server" badge for this value.
     * Must stay in sync with SERVER_GENERATED_AVATAR in frontend/src/lib/avatar.ts.
     */
    public static final String GENERATED_AVATAR = "server-generated";
    // Consecutive sweep errors tolerated before a job is failed.
    private static final int MAX_CONSECUTIVE_POLL_ERRORS = 5;
    private static final long SWEEP_INTERVAL_MS = 2000;
    // Reconnect delay for the ComfyUI progress socket. The peer restarts
    // ComfyUI occasionally; a flat 5s delay is cheap and self-heals.
    private static final long WS_RECONNECT_DELAY_MS = 5000;
    // Last real step fraction seen on the ComfyUI /ws progress stream, keyed
    // by ComfyUI prompt_id. The HTTP /prompt/{id}/progress endpoint is not
    // implemented on this peer's ComfyUI build (404 while running), so the
    // WebSocket is the only source of true per-step progress. The sweep uses
    // this as a floor when its own step probe comes back empty.
    private final Map<String, Double> lastWsProgress = new ConcurrentHashMap<>();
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

    /**
     * Force this bean to instantiate at application startup. The peer's
     * ComfyUI fork only streams {@code progress} frames to WebSocket clients
     * that were connected before the render started: a socket opened after the
     * prompt is submitted (this bean used to be lazy, so init ran after the
     * first submit) receives the initial status frame and then nothing.
     * Observing StartupEvent makes CDI create the bean at boot, so the socket
     * is open before any render can start.
     */
    void onStartup(@Observes io.quarkus.runtime.StartupEvent event) {
        log.info("ComfyUIQueueManager: startup event observed (progress socket opened eagerly)");
    }

    @PostConstruct
    void init() {
        sweepScheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "comfyui-sweep");
            t.setDaemon(true);
            return t;
        });
        sweepScheduler.scheduleAtFixedRate(this::sweepActiveJobs, SWEEP_INTERVAL_MS, SWEEP_INTERVAL_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        if (config.isComfyuiEnabled()) {
            startProgressSocket();
        }
        log.info("ComfyUIQueueManager initialized (maxQueueSize={}, sweepIntervalMs={})",
            config.getComfyuiMaxQueueSize(), SWEEP_INTERVAL_MS);
    }

    /**
     * Keep an open WebSocket to ComfyUI's /ws endpoint and turn its
     * {@code progress} events into {@code $.progress} writes. ComfyUI pushes
     * {@code {type:"progress", data:{value, max, prompt_id}}} per sampling
     * step; this is the only per-step source on the peer's build (the HTTP
     * /prompt/{id}/progress endpoint 404s while a render runs). Frames arrive
     * on an event-loop thread, so the blocking DB write is offloaded to the
     * sweep thread. Connect failures and drops are retried after a flat
     * delay; a dead socket only costs us the percentage, never the render.
     */
    private void startProgressSocket() {
        if (wsStopped) return;
        if (progressSocket != null) return; // already connected
        int port = config.getComfyuiPort();
        String host = config.getComfyuiHost();
        // Core (non-mutiny) Vert.x WebSocket: plain handler callbacks, no
        // stream plumbing. Delivery parity with the mutiny wrapper was
        // verified frame-for-frame against this server (standalone core
        // client and in-app client both receive every frame the server
        // emits); when progress frames are missing it is the server not
        // broadcasting, not this socket.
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

    private final java.util.concurrent.atomic.AtomicLong wsFrameCount = new java.util.concurrent.atomic.AtomicLong();
    // Prompt ids we already warned about as "not an app job", so external
    // renders do not produce one log line per sampling step.
    private final java.util.Set<String> warnedUnknownPrompts =
        java.util.Collections.newSetFromMap(new java.util.LinkedHashMap<>());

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
            lastWsProgress.put(promptId, fraction);
            QueueItem item = findActiveByPromptId(promptId);
            if (item == null) {
                // External render (peer's own UI, other client). Warn once per
                // prompt id; a 20-step render would otherwise spam 20 WARNs.
                if (warnedUnknownPrompts.size() > 32) warnedUnknownPrompts.clear();
                if (warnedUnknownPrompts.add(promptId)) {
                    log.info("ComfyUI WS progress for non-app prompt {} (active jobs: {})",
                        promptId, activeJobs.keySet());
                }
                return; // unknown prompt (evicted, other client)
            }
            if (n % 5 == 0 || value == max) {
                log.info("ComfyUI WS progress for job {}: step {}/{}", item.getJobId(), value, max);
            }
            sweepScheduler.execute(() -> persistRenderProgress(item, fraction));
        } catch (Throwable t) {
            // Non-JSON frames (heartbeats, protocol noise) are expected noise.
            log.warn("Ignoring frame from ComfyUI socket: {}", t.toString());
        }
    }

    private QueueItem findActiveByPromptId(String promptId) {
        for (QueueItem item : activeJobs.values()) {
            if (promptId.equals(item.getPromptId())) return item;
        }
        return null;
    }

    @Data
    public static class QueueItem {
        private String jobId;
        private String promptId;
        private String conversationId;
        private String characterId;
        private JsonObject workflow;
        // Noise seed captured from the submitted graph at submit time;
        // carried on the completion event so the consumer's
        // COALESCE(?, seed) preserves the row's seed even when it is 0.
        private Long seed;
        private String status; // "pending", "queued", "processing", "complete", "error"
        private Float progress;
        private String resultUrl;
        private LocalDateTime createdAt;
        private LocalDateTime completedAt;
        // Optional callback fired with the ComfyUI prompt id as soon as
        // /prompt accepts the job. Callers persist it on their DB row so a
        // backend restart can reconcile the in-flight job from ComfyUI's
        // /history. Never invoked from the sweep thread's completion path.
        private transient java.util.function.Consumer<String> onPromptId;
    }

    public Uni<String> submit(String conversationId, String characterId, JsonObject workflow) {
        // Mint a job ID; callers that need to correlate with a DB row should use
        // the overload below so the completion event carries their own ID.
        return submitWithId(java.util.UUID.randomUUID().toString(), conversationId, characterId, workflow);
    }

    /**
     * Submit using a caller-supplied job ID. Use this when the caller already
     * has a primary key (e.g. the generated_image.imageId) so the completion
     * persistence ({@code UPDATE ... WHERE imageId = ?}) matches that row.
     */
    public Uni<String> submitWithId(String jobId, String conversationId, String characterId, JsonObject workflow) {
        return submitWithId(jobId, conversationId, characterId, workflow, null);
    }

    /**
     * Same as {@link #submitWithId(String, String, String, JsonObject)} plus a
     * callback receiving the ComfyUI prompt id once /prompt accepts the job,
     * so the caller can persist it for post-restart reconciliation.
     */
    public Uni<String> submitWithId(String jobId, String conversationId, String characterId,
                                     JsonObject workflow, java.util.function.Consumer<String> onPromptId) {
        if (pendingQueue.size() + activeJobs.size() >= config.getComfyuiMaxQueueSize()) {
            return Uni.createFrom().failure(new RuntimeException("Image generation queue is full (max " + config.getComfyuiMaxQueueSize() + ")"));
        }

        QueueItem item = new QueueItem();
        item.setJobId(jobId);
        item.setConversationId(conversationId);
        item.setCharacterId(characterId);
        item.setWorkflow(workflow);
        item.setSeed(extractSeed(workflow));
        item.setStatus("pending");
        item.setProgress(0f);
        item.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        item.setOnPromptId(onPromptId);

        pendingQueue.add(item);
        processQueue();
        return Uni.createFrom().item(item.getJobId());
    }

    /**
     * Re-adopt a job whose ComfyUI prompt id is already known (startup
     * reconciliation of rows left `pending` by a backend restart). The sweep
     * picks it up on its next cycle and completes it from ComfyUI's /history
     * when the render is done.
     */
    public void adoptInFlightJob(String jobId, String promptId, String conversationId, String characterId) {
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
        item.setProgress(0f);
        item.setCreatedAt(LocalDateTime.now(ZoneOffset.UTC));
        activeJobs.put(jobId, item);
        log.info("Adopted in-flight ComfyUI job {} (prompt {}) for reconciliation", jobId, promptId);
    }

    public Uni<QueueItem> getStatus(String jobId) {
        // Check active jobs
        QueueItem active = activeJobs.get(jobId);
        if (active != null) return Uni.createFrom().item(active);

        // Check pending queue
        for (QueueItem item : pendingQueue) {
            if (item.getJobId().equals(jobId)) return Uni.createFrom().item(item);
        }

        return Uni.createFrom().failure(new RuntimeException("Job not found: " + jobId));
    }

    public int getQueueSize() {
        return pendingQueue.size() + activeJobs.size();
    }

    private void processQueue() {
        if (pendingQueue.isEmpty()) return;
        // Enforce a concurrency cap so a single-GPU ComfyUI isn't overwhelmed.
        // Previously there was no limit, so concurrent submits ran in parallel.
        if (activeJobs.size() >= MAX_CONCURRENT_JOBS) return;

        QueueItem item = pendingQueue.poll();
        if (item == null) return;

        item.setStatus("queued");
        activeJobs.put(item.getJobId(), item);
        logQueuePayload(item);

        client.queuePrompt(item.getWorkflow())
            .subscribe().with(
                promptId -> {
                    item.setPromptId(promptId);
                    item.setStatus("processing");
                    log.info("ComfyUI job {} queued as prompt {}", item.getJobId(), promptId);
                    publishProgress(item.getConversationId(), item.getJobId(), 0.0, 0, TOTAL_STEPS, "processing");
                    // The shared sweep (sweepScheduler) drives completion
                    // detection; no per-job timer is started here.
                    java.util.function.Consumer<String> cb = item.getOnPromptId();
                    if (cb != null) {
                        try {
                            cb.accept(promptId);
                        } catch (RuntimeException e) {
                            log.warn("promptId callback for job {} failed: {}", item.getJobId(), e.getMessage());
                        }
                    }
                },
                err -> {
                    // Centralized cleanup: frees the slot, drains the queue,
                    // and marks the row `failed` (an inline cleanup here
                    // predated failJob and leaked pollCounters + the event).
                    failJob(item, err.getMessage());
                });
    }

    /**
     * One sweep over all active jobs, driven by the shared scheduler thread.
     * Runs even when ComfyUI is briefly unreachable: each job is isolated in
     * its own try/catch, so one wedged peer can never stall the others.
     */
    private void sweepActiveJobs() {
        for (QueueItem item : new ArrayList<>(activeJobs.values())) {
            try {
                sweepOne(item);
            } catch (Throwable t) {
                // Belt and braces: sweepOne catches its own I/O, this guards
                // against anything unexpected (NPE on a half-initialized item,
                // ...) so the scheduled task itself can never die.
                log.error("ComfyUI sweep failed for job {}: {}", item.getJobId(), t.toString(), t);
            }
        }
    }

    /**
     * Poll one job with a hard {@code Future.get} bound. Completion detection is
     * identical to the old per-timer poll: a /history entry with
     * {@code status.completed} or an {@code outputs} section means the render
     * is done.
     */
    private void sweepOne(QueueItem item) {
        if (item.getPromptId() == null) return;

        int count = pollCounters.merge(item.getJobId(), 1, Integer::sum);
        if (count >= MAX_POLL_ITERATIONS) {
            failJob(item, "ComfyUI generation timed out after " + (MAX_POLL_ITERATIONS * SWEEP_INTERVAL_MS / 1000) + "s");
            return;
        }

        JsonObject progress;
        try {
            // Bounded blocking poll on the sweep thread: await().atMost() arms
            // its deadline at call time, so it fires even when the request Uni
            // wedges without emitting (the old Uni-level timeout guards armed
            // in onSubscribe and never ran — root cause of the 14:41 stall).
            // atMost throws TimeoutException without declaring it, so the
            // catch below is a plain Exception with an instanceof check.
            progress = client.getProgress(item.getPromptId())
                .await().atMost(java.time.Duration.ofSeconds(POLL_TIMEOUT_SECONDS));
        } catch (Exception e) {
            String reason = (e instanceof java.util.concurrent.TimeoutException)
                ? "progress poll timed out after " + POLL_TIMEOUT_SECONDS + "s"
                : "progress poll failed: " + e.getMessage();
            handlePollError(item, reason);
            return;
        }
        pollErrors.remove(item.getJobId());

        JsonObject status = progress.getJsonObject("status", new JsonObject());
        boolean completed = status.getBoolean("completed", false) || progress.containsKey("outputs");
        log.debug("ComfyUI job {} poll: completed={} statusStr={}",
            item.getJobId(), completed, status.getString("status_str", "<none>"));

        if (!completed) {
            // Real per-step progress from ComfyUI's /prompt/{id}/progress:
            // the /history endpoint carries no step counter. null means no
            // data (prompt still in ComfyUI's queue, evicted, transport
            // error) — fall back to the old poll-count estimate so the
            // conversation progress channel keeps moving.
            JsonObject step = null;
            try {
                step = client.getStepProgress(item.getPromptId())
                    .await().atMost(java.time.Duration.ofSeconds(POLL_TIMEOUT_SECONDS));
            } catch (Throwable t) {
                // Progress is an enrichment; a failure here must not touch
                // the job's poll-error accounting.
            }
            Double realProgress = null;
            int realStep = 0;
            int realTotal = 0;
            if (step != null) {
                realTotal = step.getInteger("value_full", 0);
                realStep = step.getInteger("value", 0);
                if (realTotal > 0) {
                    realProgress = (double) realStep / realTotal;
                    persistRenderProgress(item, realProgress);
                }
            }
            double progressValue;
            int currentStep;
            int totalSteps;
            if (realProgress != null) {
                progressValue = realProgress;
                currentStep = realStep;
                totalSteps = realTotal;
            } else {
                currentStep = Math.min(count, TOTAL_STEPS);
                progressValue = Math.min((double) currentStep / TOTAL_STEPS, 0.95);
                totalSteps = TOTAL_STEPS;
                // The HTTP step probe is absent on this peer's build, so the
                // WebSocket's last true fraction is the best data we have:
                // use it as a floor so the published percentage tracks the
                // real step count instead of the poll-count guess.
                Double ws = lastWsProgress.get(item.getPromptId());
                if (ws != null && ws > progressValue) {
                    progressValue = Math.min(ws, 0.95);
                    currentStep = (int) Math.round(ws * totalSteps);
                }
            }
            publishProgress(item.getConversationId(), item.getJobId(), progressValue, currentStep, totalSteps, "running");
            return;
        }

        item.setStatus("complete");
        item.setProgress(1.0f);
        item.setCompletedAt(LocalDateTime.now(ZoneOffset.UTC));
        pollCounters.remove(item.getJobId());
        lastWsProgress.remove(item.getPromptId());
        publishProgress(item.getConversationId(), item.getJobId(), 1.0, TOTAL_STEPS, TOTAL_STEPS, "complete");

        List<String> images;
        try {
            images = client.getOutputImages(item.getPromptId())
                .await().atMost(java.time.Duration.ofSeconds(POLL_TIMEOUT_SECONDS));
        } catch (Exception e) {
            // The render exists in ComfyUI's output directory; failing the row
            // with the exact reason keeps it actionable instead of pending
            // forever (the old silent-stall mode).
            failJob(item, "output image retrieval failed: " + e.getMessage());
            return;
        }
        if (!images.isEmpty()) {
            item.setResultUrl(images.get(0));
        }
        activeJobs.remove(item.getJobId());
        log.info("ComfyUI job {} complete: resultUrl={}", item.getJobId(), item.getResultUrl());

        // Persist the completion directly. jobId is the caller-correlated ID
        // (imageId) when submitWithId was used. seed carries the noise seed
        // captured at submit time for reproducibility; null when the graph had
        // no recognizable seed node, in which case the COALESCE keeps the
        // row's seed. Runs on the sweep thread with hard query bounds — the
        // event-bus consumer that used to do this had pool Unis that
        // silently never terminated, leaving rows `pending` forever.
        completeJob(item);

        processQueue();
    }

    /**
     * Mark the row complete and run the post-completion work (conversation
     * topic publish, avatar + sheet-crop derivation for 1024x1024 character
     * sheets). Called on the sweep thread right after the job leaves
     * {@code activeJobs}, so a failure here must not stall the queue: every
     * step is bounded and everything is wrapped in try/catch.
     */
    private void completeJob(QueueItem item) {
        try {
            String updateQuery = "UPDATE generated_image SET filePath = ?, seed = COALESCE(?, seed), metadata = JSON_SET(COALESCE(metadata, '{}'), '$.status', 'complete', '$.progress', 100) WHERE imageId = ?";
            mysqlPool.preparedQuery(updateQuery)
                .execute(Tuple.of(item.getResultUrl(), item.getSeed(), item.getJobId()))
                .await().atMost(java.time.Duration.ofSeconds(DB_TIMEOUT_SECONDS));
            log.info("ComfyUI job {} row marked complete", item.getJobId());

            String selectQuery = "SELECT imageId, conversationId, characterId, prompt, negativePrompt, width, height, seed, filePath, thumbnailPath, sceneContext, createdAt FROM generated_image WHERE imageId = ?";
            var rows = mysqlPool.preparedQuery(selectQuery)
                .execute(Tuple.of(item.getJobId()))
                .await().atMost(java.time.Duration.ofSeconds(DB_TIMEOUT_SECONDS));
            if (rows.size() == 0) {
                log.warn("ComfyUI job {} complete but no generated_image row found", item.getJobId());
                return;
            }
            var row = rows.iterator().next();
            String rowConversationId = row.getString("conversationId");
            if (rowConversationId != null) {
                // Conversation rows publish IMAGE_GENERATED so the chat UI
                // refreshes; conversation-less rows (auto-queued initial
                // portraits) skip the topic and keep the avatar work below.
                JsonObject event = new JsonObject()
                    .put("imageId", row.getString("imageId"))
                    .put("conversationId", rowConversationId)
                    .put("characterId", row.getString("characterId"))
                    .put("prompt", row.getString("prompt"))
                    .put("negativePrompt", row.getString("negativePrompt"))
                    .put("filePath", row.getString("filePath"))
                    .put("thumbnailPath", row.getString("thumbnailPath"))
                    .put("width", row.getInteger("width"))
                    .put("height", row.getInteger("height"))
                    .put("seed", row.getLong("seed"))
                    .put("sceneContext", row.getString("sceneContext"))
                    .put("createdAt", row.getLocalDateTime("createdAt") != null ? Time4JHelper.localDateTimeToString(row.getLocalDateTime("createdAt")) : null);
                vertx.eventBus().publish(RoleplayEventAddresses.IMAGE_GENERATED + rowConversationId, event);
            }

            // A finished character-bound image owns the character's face:
            // mark the avatar as server-generated. The stored value is the
            // GENERATED_AVATAR marker, not the raw /view URL — the URL is
            // internal to the pipeline (it points at the render host), and the
            // edit form shows a "generated on server" badge for the marker
            // instead of a URL. The eight reference crops are derived only
            // from the 1024x1024 sheet; an 832x1216 in-card re-render sets
            // the marker alone, so a character whose only face is a portrait
            // render still ends up avatar-consistent.
            Integer w = row.getInteger("width");
            Integer h = row.getInteger("height");
            String refCharacterId = row.getString("characterId");
            if (refCharacterId != null && !refCharacterId.isEmpty()) {
                String avatarQuery = "UPDATE `character` SET avatar = ? WHERE characterUUID = ?";
                mysqlPool.preparedQuery(avatarQuery)
                    .execute(Tuple.of(GENERATED_AVATAR, refCharacterId))
                    .await().atMost(java.time.Duration.ofSeconds(DB_TIMEOUT_SECONDS));
                log.info("Marked character {} avatar server-generated from image {}", refCharacterId, item.getJobId());
                if (w != null && h != null && w == 1024 && h == 1024) {
                    sheetRefService.deriveReferences(refCharacterId, item.getResultUrl())
                        .await().atMost(java.time.Duration.ofSeconds(DB_TIMEOUT_SECONDS * 3));
                    log.info("Derived sheet reference crops for character {} from image {}", refCharacterId, item.getJobId());
                }
            }
        } catch (Throwable t) {
            // The render exists in ComfyUI's output; the row (and the queue)
            // must not die with it. The startup reconciliation marks a
            // leftover `pending` row failed on the next boot, so a wedged
            // persistence step degrades to a visible log + stale row, never
            // a stuck queue.
            log.error("Failed to persist completion for ComfyUI job {}: {}", item.getJobId(), t.toString(), t);
        }
    }

    /**
     * Count a transient poll error; fail the job only after a run of
     * consecutive failures so a brief peer hiccup doesn't kill a render.
     */
    private void handlePollError(QueueItem item, String reason) {
        int errors = pollErrors.merge(item.getJobId(), 1, Integer::sum);
        if (errors >= MAX_CONSECUTIVE_POLL_ERRORS) {
            pollErrors.remove(item.getJobId());
            failJob(item, "repeated ComfyUI poll failures, last: " + reason);
        } else {
            log.warn("ComfyUI job {} poll error ({}/{}): {}",
                item.getJobId(), errors, MAX_CONSECUTIVE_POLL_ERRORS, reason);
        }
    }

    /**
     * Read the noise seed from a submitted workflow graph — a JsonObject
     * keyed by node ID, the shape the builder emits and {@code queuePrompt}
     * sends. Handles both KSampler's `seed` and custom samplers'
     * `noise_seed` (MiniMax H3 RandomNoise).
     *
     * <p>ComfyUI's {@code /history/{id}} entries do NOT record the submitted
     * graph (their {@code "prompt"} field is
     * {@code [queueNum, promptId, extraData, meta, outputNodeIds]}), so the
     * seed is captured from the in-hand graph at submit time and carried on
     * the completion event. This method is total: malformed input yields 0
     * instead of throwing, because a throw in the submit path would lose the
     * whole job.
     */
    static long extractSeed(JsonObject graph) {
        if (graph == null) return 0L;
        try {
            for (String nodeId : graph.fieldNames()) {
                JsonObject node = graph.getJsonObject(nodeId);
                if (node == null) continue;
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
     * Forensics log of the exact graph about to be POSTed: the H3 prompt head,
     * noise seed, length, and reference image names. ComfyUI's {@code /history}
     * entries strip the submitted prompt, so without this line the only ground
     * truth for "what did we actually send" lives on the peer's machine. It
     * exists because of the poisoned-render incident, where the raw template
     * was serialized unfilled and the problem was invisible from our side.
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
                JsonObject node = graph.getJsonObject(nodeId);
                if (node == null) continue;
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
     * Mark a job as failed, publish a failed progress event, free its slot, and
     * advance the queue. Centralizes cleanup so every failure path (enqueue
     * failure, poll error, poll timeout) leaves the manager in a consistent
     * state instead of leaking a timer or stalling the queue.
     */
    private void failJob(QueueItem item, String reason) {
        item.setStatus("error");
        activeJobs.remove(item.getJobId());
        pollCounters.remove(item.getJobId());
        lastWsProgress.remove(item.getPromptId());
        publishProgress(item.getConversationId(), item.getJobId(), 0.0, 0, TOTAL_STEPS, "failed");
        log.warn("ComfyUI job {} failed: {}", item.getJobId(), reason);
        // The DB row was inserted `pending` by the caller; without this update
        // a queuePrompt rejection (peer 400, node missing, ...) leaves it
        // `pending` forever. failJob also runs from event-loop threads
        // (processQueue), so this stays a non-blocking subscribe; the
        // timeout guard makes a wedged pool Uni visible instead of silent.
        String failQuery = "UPDATE generated_image SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.status', 'failed', '$.failReason', ?) WHERE imageId = ?";
        mysqlPool.preparedQuery(failQuery)
            .execute(Tuple.of(reason, item.getJobId()))
            .ifNoItem().after(java.time.Duration.ofSeconds(DB_TIMEOUT_SECONDS))
            .failWith(() -> new java.util.concurrent.TimeoutException("row-failed UPDATE for job " + item.getJobId() + " took longer than " + DB_TIMEOUT_SECONDS + "s"))
            .subscribe().with(
                ignored -> log.info("ComfyUI job {} row marked failed", item.getJobId()),
                err -> log.error("Failed to mark image row {} failed: {}", item.getJobId(), err.getMessage()));
        processQueue();
    }

    /**
     * Persist the in-flight render progress into the row's metadata
     * ({@code $.progress}, 0-100) so the character list can show it while
     * the portrait is queued. Runs on the sweep thread; a failure is logged
     * and dropped — progress display must never block or fail the render.
     */
    private void persistRenderProgress(QueueItem item, double progressFraction) {
        if (item.getJobId() == null) return;
        int percent = (int) Math.round(progressFraction * 100);
        try {
            mysqlPool.preparedQuery(
                    "UPDATE generated_image SET metadata = JSON_SET(COALESCE(metadata, '{}'), '$.progress', ?) WHERE imageId = ?")
                .execute(Tuple.of(percent, item.getJobId()))
                .await().atMost(java.time.Duration.ofSeconds(DB_TIMEOUT_SECONDS));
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
        vertx.eventBus().publish("rp.image.progress." + conversationId, event);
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
