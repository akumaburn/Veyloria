package com.eonmux.chatllm.services;

import com.eonmux.chatllm.comfyui.PromptEnhancer;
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
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A portrait is rendered the same way from every entry point: the first
 * portrait (no story) and a regeneration from inside a story get the same
 * size and the same prompt, and the story's world state is never read.
 */
class ImageGenerationServicePortraitFramingTest {

    private static final String CHARACTER = "1736588d-91c2-45e1-87c3-d385ef5311a2";
    private static final String STORY = "83646d2a-d8b5-4a1f-81d7-2711a49220d7";

    ImageGenerationService service;
    PromptEnhancer promptEnhancer;
    final List<String> sqls = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        service = new ImageGenerationService();
        Pool pool = mock(Pool.class);
        promptEnhancer = mock(PromptEnhancer.class);
        service.pool = pool;
        service.promptEnhancer = promptEnhancer;
        when(pool.preparedQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedQuery<RowSet<Row>> query = mock(PreparedQuery.class);
            when(query.execute(any(Tuple.class))).thenAnswer(exec -> {
                sqls.add(sql);
                return Uni.createFrom().item(emptyRows());
            });
            return query;
        });
        when(promptEnhancer.enhance(anyString(), eq(CHARACTER), eq("character_portrait"), any()))
            .thenReturn(Uni.createFrom().item(new PromptEnhancer.ImagePrompt(
                "an 18-year-old woman, head and shoulders portrait", "full body", List.of(), "an 18-year-old woman")));
    }

    @SuppressWarnings("unchecked")
    private static RowSet<Row> emptyRows() {
        RowSet<Row> set = mock(RowSet.class);
        when(set.size()).thenReturn(0);
        RowIterator<Row> iterator = mock(RowIterator.class);
        when(iterator.hasNext()).thenReturn(false);
        when(set.iterator()).thenReturn(iterator);
        return set;
    }

    private ImageGenerationService.ImageJob prepare(String conversationId) {
        return service.prepareGeneration(conversationId, CHARACTER, null, null, null, null,
                "character_portrait", null)
            .await().indefinitely();
    }

    @Test
    void regeneratingInAStoryMatchesTheFirstPortrait() {
        ImageGenerationService.ImageJob first = prepare(null);
        ImageGenerationService.ImageJob again = prepare(STORY);

        assertEquals(ImageGenerationService.PORTRAIT_SIZE, again.width);
        assertEquals(ImageGenerationService.PORTRAIT_SIZE, again.height);
        assertEquals(first.width, again.width);
        assertEquals(first.height, again.height);
        assertEquals(first.prompt, again.prompt);
        assertEquals(first.negativePrompt, again.negativePrompt);
        assertNull(again.worldState);
    }

    @Test
    void aPortraitNeverReadsTheStoryWorldState() {
        prepare(STORY);
        assertFalse(sqls.stream().anyMatch(sql -> sql.contains("world_state")), String.join("\n", sqls));
        verify(promptEnhancer).enhance(anyString(), eq(CHARACTER), eq("character_portrait"), isNull());
    }

    @Test
    void referenceGraphTakesTheModePromptForItsSize() {
        JsonObject params = new JsonObject().put("modes", new JsonObject()
            .put("avatar", new JsonObject().put("prompt", "AVATAR FRAMING"))
            .put("portrait", new JsonObject().put("prompt", "PORTRAIT FRAMING")));
        ImageGenerationService.ImageJob job = new ImageGenerationService.ImageJob(
            "an 18-year-old woman", null, "w", new JsonObject(), params, 768, 768, Collections.emptyList(), null);

        assertEquals("AVATAR FRAMING an 18-year-old woman", service.resolveRef2VAPrompt(job));
    }
}
