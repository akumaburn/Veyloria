package com.eonmux.chatllm.comfyui;

import com.eonmux.chatllm.config.AppConfig;
import com.eonmux.chatllm.services.SheetRefService;
import io.smallrye.mutiny.Uni;
import io.smallrye.mutiny.subscription.UniEmitter;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.core.Vertx;
import io.vertx.mutiny.core.eventbus.EventBus;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.PreparedQuery;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.RowIterator;
import io.vertx.mutiny.sqlclient.RowSet;
import io.vertx.mutiny.sqlclient.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Queue manager lifecycle: failure cleanup, ComfyUI error/empty-output
 * handling, portrait-only avatar updates, cancellation, the concurrency cap,
 * and the H3 cache-bust length alternation. The pool, client and event bus
 * are mocks; the sweep thread and progress socket are never started.
 */
class ComfyUIQueueManagerTest {

    /** One executed statement: its SQL and bound parameters. */
    record Executed(String sql, Tuple params) {
    }

    AppConfig config;
    ComfyUIClient client;
    Pool pool;
    SheetRefService sheetRefService;
    EventBus eventBus;
    ComfyUIQueueManager manager;

    final List<Executed> executed = new CopyOnWriteArrayList<>();
    int completeRowCount = 1;
    JsonObject rowMetadata = new JsonObject();
    int rowWidth = 1024;
    int rowHeight = 1024;
    final List<JsonObject> published = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        config = mock(AppConfig.class);
        when(config.isComfyuiEnabled()).thenReturn(true);
        when(config.getComfyuiMaxQueueSize()).thenReturn(50);

        client = mock(ComfyUIClient.class);
        when(client.getBaseUrl()).thenReturn("http://render:8188");
        when(client.queuePrompt(any())).thenReturn(Uni.createFrom().item("prompt-1"));
        when(client.getStepProgress(anyString())).thenReturn(Uni.createFrom().nullItem());
        when(client.cancelPrompt(anyString())).thenReturn(Uni.createFrom().voidItem());

        sheetRefService = mock(SheetRefService.class);
        when(sheetRefService.deriveReferences(anyString(), anyString()))
            .thenReturn(Uni.createFrom().item(List.of()));

        Vertx vertx = mock(Vertx.class);
        eventBus = mock(EventBus.class);
        when(vertx.eventBus()).thenReturn(eventBus);
        when(eventBus.publish(anyString(), any())).thenAnswer(inv -> {
            published.add(inv.getArgument(1));
            return eventBus;
        });

        pool = mock(Pool.class);
        when(pool.preparedQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedQuery<RowSet<Row>> query = mock(PreparedQuery.class);
            when(query.execute(any(Tuple.class))).thenAnswer(exec -> {
                executed.add(new Executed(sql, exec.getArgument(0)));
                return Uni.createFrom().item(rowSetFor(sql));
            });
            return query;
        });

        manager = new ComfyUIQueueManager(vertx, config, client, pool, sheetRefService);
    }

    @SuppressWarnings("unchecked")
    private RowSet<Row> rowSetFor(String sql) {
        RowSet<Row> rows = mock(RowSet.class);
        if (sql.startsWith("UPDATE generated_image SET filePath")) {
            when(rows.rowCount()).thenReturn(completeRowCount);
            return rows;
        }
        if (sql.startsWith("SELECT imageId")) {
            Row row = mock(Row.class);
            when(row.getString("imageId")).thenReturn("img-1");
            when(row.getString("characterId")).thenReturn("char-1");
            when(row.getInteger("width")).thenReturn(rowWidth);
            when(row.getInteger("height")).thenReturn(rowHeight);
            when(row.getValue("metadata")).thenReturn(rowMetadata.encode());
            RowIterator<Row> iterator = mock(RowIterator.class);
            when(iterator.next()).thenReturn(row);
            when(rows.size()).thenReturn(1);
            when(rows.iterator()).thenReturn(iterator);
            return rows;
        }
        when(rows.rowCount()).thenReturn(1);
        return rows;
    }

    private ComfyUIQueueManager.QueueItem submit(String jobId, String conversationId) {
        manager.submitWithId(jobId, conversationId, "char-1", new JsonObject(), null)
            .await().indefinitely();
        return activeItem(jobId);
    }

    @SuppressWarnings("unchecked")
    private ComfyUIQueueManager.QueueItem activeItem(String jobId) {
        try {
            var field = ComfyUIQueueManager.class.getDeclaredField("activeJobs");
            field.setAccessible(true);
            return ((java.util.Map<String, ComfyUIQueueManager.QueueItem>) field.get(manager)).get(jobId);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    private static JsonObject successEntry(String filename) {
        JsonObject images = new JsonObject().put("22", new JsonObject().put("images", new JsonArray()
            .add(new JsonObject().put("filename", filename).put("subfolder", "").put("type", "output"))));
        return new JsonObject()
            .put("status", new JsonObject().put("status_str", "success").put("completed", true))
            .put("outputs", images);
    }

    private boolean ran(String sqlPrefix) {
        return executed.stream().anyMatch(e -> e.sql().startsWith(sqlPrefix));
    }

    private List<String> publishedStatuses() {
        return published.stream().map(e -> e.getString("status")).filter(s -> s != null).toList();
    }

    @Test
    void submitFailureWithoutPromptIdIsCleanedUpAndQueueDrains() {
        AtomicReference<UniEmitter<? super String>> firstSubmit = new AtomicReference<>();
        when(client.queuePrompt(any()))
            .thenReturn(Uni.createFrom().<String>emitter(emitter -> firstSubmit.set(emitter)))
            .thenReturn(Uni.createFrom().item("prompt-2"));

        manager.submitWithId("job-a", "conv-1", null, new JsonObject(), null).await().indefinitely();
        manager.submitWithId("job-b", "conv-1", null, new JsonObject(), null).await().indefinitely();
        verify(client, times(1)).queuePrompt(any());

        firstSubmit.get().fail(new RuntimeException("peer 400"));

        // job-a failed before a prompt id existed: row marked failed, failed
        // event published, and job-b dispatched in its place.
        Executed fail = executed.stream()
            .filter(e -> e.sql().contains("'$.status', 'failed'")).findFirst().orElseThrow();
        assertEquals("job-a", fail.params().getString(1));
        assertTrue(publishedStatuses().contains("failed"));
        assertEquals("prompt-2", activeItem("job-b").getPromptId());
        verify(client, times(2)).queuePrompt(any());
    }

    @Test
    void historyErrorStatusFailsJobWithComfyMessage() {
        ComfyUIQueueManager.QueueItem item = submit("job-a", "conv-1");
        JsonObject entry = new JsonObject()
            .put("status", new JsonObject().put("status_str", "error").put("completed", false)
                .put("messages", new JsonArray()
                    .add(new JsonArray().add("execution_start").add(new JsonObject()))
                    .add(new JsonArray().add("execution_error").add(new JsonObject()
                        .put("exception_message", "CUDA out of memory").put("node_type", "VAEDecode")))))
            .put("outputs", new JsonObject());
        when(client.getProgress("prompt-1")).thenReturn(Uni.createFrom().item(entry));

        manager.sweepOne(item);

        assertFalse(ran("UPDATE generated_image SET filePath"), "an errored render must not be persisted as complete");
        Executed fail = executed.stream()
            .filter(e -> e.sql().contains("'$.status', 'failed'")).findFirst().orElseThrow();
        assertTrue(fail.params().getString(0).contains("CUDA out of memory (node VAEDecode)"));
        assertTrue(publishedStatuses().contains("failed"));
        assertFalse(publishedStatuses().contains("complete"));
        assertEquals(null, activeItem("job-a"));
    }

    @Test
    void completionWithoutImagesFails() {
        ComfyUIQueueManager.QueueItem item = submit("job-a", "conv-1");
        when(client.getProgress("prompt-1")).thenReturn(Uni.createFrom().item(new JsonObject()
            .put("status", new JsonObject().put("status_str", "success").put("completed", true))
            .put("outputs", new JsonObject())));

        manager.sweepOne(item);

        assertFalse(ran("UPDATE generated_image SET filePath"));
        assertTrue(executed.stream().anyMatch(e -> e.sql().contains("'$.status', 'failed'")
            && e.params().getString(0).contains("without producing an image")));
    }

    @Test
    void referenceSheetSetsAvatarAndDerivesCropsAfterRowIsComplete() {
        rowMetadata = new JsonObject().put("status", "pending").put("setAvatar", true).put("referenceSheet", true);
        ComfyUIQueueManager.QueueItem item = submit("job-a", "conv-1");
        when(client.getProgress("prompt-1")).thenReturn(Uni.createFrom().item(successEntry("sheet.png")));

        manager.sweepOne(item);

        String url = "http://render:8188/view?filename=sheet.png&subfolder=&type=output";
        Executed complete = executed.stream()
            .filter(e -> e.sql().startsWith("UPDATE generated_image SET filePath")).findFirst().orElseThrow();
        assertEquals(url, complete.params().getString(0));
        assertTrue(ran("UPDATE `character` SET avatar"));
        verify(sheetRefService).deriveReferences("char-1", url);
        assertTrue(publishedStatuses().contains("complete"));
    }

    @Test
    void nonPortraitImageLeavesAvatarAlone() {
        rowMetadata = new JsonObject().put("status", "pending");
        ComfyUIQueueManager.QueueItem item = submit("job-a", "conv-1");
        when(client.getProgress("prompt-1")).thenReturn(Uni.createFrom().item(successEntry("scene.png")));

        manager.sweepOne(item);

        assertTrue(ran("UPDATE generated_image SET filePath"));
        assertFalse(ran("UPDATE `character` SET avatar"));
        verify(sheetRefService, never()).deriveReferences(anyString(), anyString());
    }

    @Test
    void singlePortraitAtSheetSizeSetsAvatarWithoutCrops() {
        // A 1024x1024 SDXL portrait is one face, not an eight-panel sheet.
        rowMetadata = new JsonObject().put("status", "pending").put("setAvatar", true);
        ComfyUIQueueManager.QueueItem item = submit("job-a", "conv-1");
        when(client.getProgress("prompt-1")).thenReturn(Uni.createFrom().item(successEntry("p.png")));

        manager.sweepOne(item);

        assertTrue(ran("UPDATE `character` SET avatar"));
        verify(sheetRefService, never()).deriveReferences(anyString(), anyString());
    }

    @Test
    void completionOfCancelledRowRunsNoSideEffects() {
        rowMetadata = new JsonObject().put("status", "cancelled").put("setAvatar", true);
        completeRowCount = 0;
        ComfyUIQueueManager.QueueItem item = submit("job-a", "conv-1");
        when(client.getProgress("prompt-1")).thenReturn(Uni.createFrom().item(successEntry("x.png")));

        manager.sweepOne(item);

        assertFalse(ran("UPDATE `character` SET avatar"));
        assertFalse(publishedStatuses().contains("complete"));
    }

    @Test
    void cancelPendingJobDropsItBeforeDispatch() {
        submit("job-a", "conv-1");
        manager.submitWithId("job-b", "conv-1", null, new JsonObject(), null).await().indefinitely();

        assertTrue(manager.cancel("job-b"));

        // Finishing job-a must not dispatch the cancelled job-b.
        manager.failJob(activeItem("job-a"), "boom");
        verify(client, times(1)).queuePrompt(any());
    }

    @Test
    void cancelActiveJobAbortsPromptAndIgnoresCompletion() {
        rowMetadata = new JsonObject().put("status", "pending").put("setAvatar", true);
        ComfyUIQueueManager.QueueItem item = submit("job-a", "conv-1");
        when(client.getProgress("prompt-1")).thenReturn(Uni.createFrom().item(successEntry("x.png")));

        assertTrue(manager.cancel("job-a"));
        verify(client).cancelPrompt("prompt-1");
        assertEquals(null, activeItem("job-a"));

        manager.sweepOne(item);
        assertFalse(ran("UPDATE generated_image SET filePath"));
        assertFalse(ran("UPDATE `character` SET avatar"));
        assertFalse(manager.cancel("job-a"), "a job is only cancelled once");
    }

    @Test
    void onlyOneJobIsActiveAtATime() {
        when(client.queuePrompt(any()))
            .thenReturn(Uni.createFrom().item("prompt-1"))
            .thenReturn(Uni.createFrom().item("prompt-2"));
        submit("job-a", "conv-1");
        manager.submitWithId("job-b", "conv-1", null, new JsonObject(), null).await().indefinitely();
        manager.submitWithId("job-c", "conv-1", null, new JsonObject(), null).await().indefinitely();

        verify(client, times(1)).queuePrompt(any());
        assertEquals(null, activeItem("job-b"));

        manager.failJob(activeItem("job-a"), "boom");
        verify(client, times(2)).queuePrompt(any());
        assertEquals("prompt-2", activeItem("job-b").getPromptId());
    }

    @Test
    void queueFullRejectsSubmit() {
        when(config.getComfyuiMaxQueueSize()).thenReturn(1);
        submit("job-a", "conv-1");

        Throwable error = assertThrows(IllegalStateException.class, () ->
            manager.submitWithId("job-b", "conv-1", null, new JsonObject(), null).await().indefinitely());
        assertTrue(error.getMessage().contains("queue is full"));
    }

    @Test
    void disabledManagerRejectsSubmitAndAdoption() {
        when(config.isComfyuiEnabled()).thenReturn(false);

        Throwable error = assertThrows(IllegalStateException.class, () ->
            manager.submitWithId("job-a", "conv-1", null, new JsonObject(), null).await().indefinitely());
        assertEquals("Image generation is disabled", error.getMessage());
        manager.adoptInFlightJob("job-b", "prompt-b", null, null);
        assertEquals(null, activeItem("job-b"));
        verify(client, never()).queuePrompt(any());
    }

    @Test
    void consecutiveH3DispatchesAlternateClipLength() {
        ArgumentCaptor<JsonObject> graphs = ArgumentCaptor.forClass(JsonObject.class);
        for (String jobId : List.of("job-a", "job-b", "job-c")) {
            JsonObject h3 = new JsonObject().put("14", new JsonObject()
                .put("class_type", "MiniMaxH3ReferenceToVideo")
                .put("inputs", new JsonObject().put("length", 5)));
            manager.submitWithId(jobId, "conv-1", null, h3, null).await().indefinitely();
            manager.failJob(activeItem(jobId), "done");
        }
        verify(client, times(3)).queuePrompt(graphs.capture());
        List<Integer> lengths = graphs.getAllValues().stream()
            .map(g -> g.getJsonObject("14").getJsonObject("inputs").getInteger("length")).toList();
        assertEquals(List.of(5, 22, 5), lengths);
    }

    @Test
    void portraitIntentIsReadFromExplicitMetadataFlags() {
        assertTrue(ComfyUIQueueManager.isPortraitJob(new JsonObject().put("setAvatar", true)));
        assertTrue(ComfyUIQueueManager.isPortraitJob(new JsonObject().put("autoPortrait", true)));
        assertFalse(ComfyUIQueueManager.isPortraitJob(new JsonObject().put("status", "pending")));
        assertFalse(ComfyUIQueueManager.isPortraitJob(null));
    }

    @Test
    void historyErrorDescriptionCoversInterruption() {
        JsonObject status = new JsonObject().put("messages", new JsonArray()
            .add(new JsonArray().add("execution_interrupted").add(new JsonObject())));
        assertEquals("execution interrupted", ComfyUIQueueManager.describeHistoryError(status));
        assertEquals("no error detail recorded", ComfyUIQueueManager.describeHistoryError(new JsonObject()));
    }
}
