package com.eonmux.chatllm.services;

import com.eonmux.chatllm.comfyui.ComfyUIQueueManager;
import com.eonmux.chatllm.config.AppConfig;
import io.smallrye.mutiny.Uni;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.PreparedQuery;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.RowIterator;
import io.vertx.mutiny.sqlclient.RowSet;
import io.vertx.mutiny.sqlclient.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Portrait queueing contract (queueInitialPortrait / regeneratePortrait),
 * the in-flight check, and restart reconciliation. Generation preparation
 * is not exercised here: every test stops before a job would be built.
 */
class ImageGenerationServicePortraitTest {

    ImageGenerationService service;
    AppConfig config;
    Pool pool;
    ComfyUIQueueManager queueManager;
    final List<String> sqls = new ArrayList<>();
    Function<String, RowSet<Row>> rowsFor;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new ImageGenerationService();
        config = mock(AppConfig.class);
        when(config.isComfyuiEnabled()).thenReturn(true);
        pool = mock(Pool.class);
        queueManager = mock(ComfyUIQueueManager.class);
        service.config = config;
        service.pool = pool;
        service.queueManager = queueManager;
        when(pool.preparedQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedQuery<RowSet<Row>> query = mock(PreparedQuery.class);
            when(query.execute(any(Tuple.class))).thenAnswer(exec -> {
                sqls.add(sql);
                return Uni.createFrom().item(() -> rowsFor.apply(sql));
            });
            return query;
        });
    }

    @SuppressWarnings("unchecked")
    private static RowSet<Row> rows(Row... rows) {
        RowSet<Row> set = mock(RowSet.class);
        when(set.size()).thenReturn(rows.length);
        when(set.rowCount()).thenReturn(rows.length);
        RowIterator<Row> iterator = mock(RowIterator.class);
        Iterator<Row> source = List.of(rows).iterator();
        when(iterator.hasNext()).thenAnswer(inv -> source.hasNext());
        when(iterator.next()).thenAnswer(inv -> source.next());
        when(set.iterator()).thenReturn(iterator);
        return set;
    }

    private static Row portraitRow(String avatar, long inFlight) {
        Row row = mock(Row.class);
        when(row.getString("avatar")).thenReturn(avatar);
        when(row.getLong("inFlight")).thenReturn(inFlight);
        return row;
    }

    @Test
    void regenerateFailsWhenComfyDisabled() {
        when(config.isComfyuiEnabled()).thenReturn(false);
        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> service.regeneratePortrait("char-1").await().indefinitely());
        assertEquals("Image generation is disabled", error.getMessage());
        verifyNoInteractions(pool);
    }

    @Test
    void regenerateFailsForMissingCharacter() {
        rowsFor = sql -> rows();
        assertThrows(IllegalArgumentException.class,
            () -> service.regeneratePortrait("char-1").await().indefinitely());
    }

    @Test
    void regenerateFailsWhilePortraitInFlightAndReleasesItsClaim() {
        rowsFor = sql -> rows(portraitRow("http://avatar", 1));
        IllegalStateException error = assertThrows(IllegalStateException.class,
            () -> service.regeneratePortrait("char-1").await().indefinitely());
        assertEquals("A portrait is already rendering for this character", error.getMessage());

        // The claim is released, so a later request reaches the DB check again.
        assertThrows(IllegalStateException.class,
            () -> service.regeneratePortrait("char-1").await().indefinitely());
        assertEquals(2, sqls.size());
    }

    @Test
    void inFlightCheckCountsOnlyNonTerminalPortraitRows() {
        rowsFor = sql -> rows(portraitRow(null, 1));
        assertFalse(service.queueInitialPortrait("char-1").await().indefinitely());
        String sql = sqls.get(0);
        assertTrue(sql.contains("NOT IN ('complete', 'failed', 'cancelled')"));
        assertTrue(sql.contains("$.setAvatar") && sql.contains("$.autoPortrait"));
    }

    @Test
    void initialPortraitSkipsWithFalse() {
        when(config.isComfyuiEnabled()).thenReturn(false);
        assertFalse(service.queueInitialPortrait("char-1").await().indefinitely());

        when(config.isComfyuiEnabled()).thenReturn(true);
        rowsFor = sql -> rows(portraitRow("http://avatar", 0));
        assertFalse(service.queueInitialPortrait("char-1").await().indefinitely());

        rowsFor = sql -> rows();
        assertFalse(service.queueInitialPortrait("char-1").await().indefinitely());
        verify(queueManager, never()).submitWithId(anyString(), any(), any(), any(), any());
    }

    @Test
    void initialPortraitCheckFailurePropagates() {
        rowsFor = sql -> {
            throw new IllegalStateException("db down");
        };
        assertThrows(IllegalStateException.class,
            () -> service.queueInitialPortrait("char-1").await().indefinitely());
    }

    @Test
    void submitGenerationRejectedWhenComfyDisabled() {
        when(config.isComfyuiEnabled()).thenReturn(false);
        ImageGenerationService.ImageJob job = new ImageGenerationService.ImageJob("p", null, null,
            null, new JsonObject(), 512, 512, List.of(), null);
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> service.submitGeneration(job,
            new ImageGenerationService.GenerationOptions("conv", null, null, null, false, false))
            .await().indefinitely());
        assertEquals("Image generation is disabled", error.getMessage());
        verifyNoInteractions(pool);
    }

    @Test
    void reconciliationReadoptsChatImagesAndSkipsTerminalRows() {
        Row chat = mock(Row.class);
        when(chat.getString("imageId")).thenReturn("img-chat");
        when(chat.getString("conversationId")).thenReturn("conv-1");
        when(chat.getString("characterId")).thenReturn(null);
        when(chat.getValue("metadata")).thenReturn("{\"status\":\"pending\",\"promptId\":\"p-9\"}");
        Row lost = mock(Row.class);
        when(lost.getString("imageId")).thenReturn("img-lost");
        when(lost.getValue("metadata")).thenReturn("{\"status\":\"pending\"}");
        rowsFor = sql -> sql.contains("SELECT imageId") ? rows(chat, lost) : rows();

        service.reconcileStalePortraits().await().indefinitely();

        assertTrue(sqls.get(0).contains("NOT IN ('complete', 'failed', 'cancelled')"));
        verify(queueManager).adoptInFlightJob("img-chat", "p-9", "conv-1", null);
        assertTrue(sqls.stream().anyMatch(sql -> sql.contains("'$.status', 'failed'")));
    }
}
