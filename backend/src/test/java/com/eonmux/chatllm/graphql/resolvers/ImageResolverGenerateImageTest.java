package com.eonmux.chatllm.graphql.resolvers;

import com.eonmux.chatllm.comfyui.ComfyUIQueueManager;
import com.eonmux.chatllm.graphql.auth.GraphQLAuthContext;
import com.eonmux.chatllm.models.GeneratedImage;
import com.eonmux.chatllm.models.inputs.GenerateImageInput;
import com.eonmux.chatllm.services.ImageGenerationService;
import com.eonmux.chatllm.services.auth.AuthContext;
import com.eonmux.chatllm.utils.ServiceHelper;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.EventBus;
import io.vertx.core.json.JsonObject;
import io.vertx.mutiny.sqlclient.Pool;
import io.vertx.mutiny.sqlclient.PreparedQuery;
import io.vertx.mutiny.sqlclient.Row;
import io.vertx.mutiny.sqlclient.RowIterator;
import io.vertx.mutiny.sqlclient.RowSet;
import io.vertx.mutiny.sqlclient.Tuple;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * generateImage character gating and portrait intent, and cancellation
 * reaching the queue manager.
 */
class ImageResolverGenerateImageTest {

    final UUID user = UUID.randomUUID();
    final String conversationId = UUID.randomUUID().toString();
    final String characterId = UUID.randomUUID().toString();

    ImageResolver resolver;
    String characterOwner;
    long memberCount;
    int cancelRowCount = 1;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        resolver = new ImageResolver();
        resolver.graphQLAuthContext = mock(GraphQLAuthContext.class);
        AuthContext auth = mock(AuthContext.class);
        when(auth.getUserId()).thenReturn(user);
        when(resolver.graphQLAuthContext.requireAuth()).thenReturn(auth);

        resolver.serviceHelper = mock(ServiceHelper.class);
        when(resolver.serviceHelper.verifyConversationAccess(anyString(), anyString()))
            .thenReturn(Uni.createFrom().item(true));

        resolver.vertx = mock(Vertx.class);
        when(resolver.vertx.eventBus()).thenReturn(mock(EventBus.class));
        resolver.queueManager = mock(ComfyUIQueueManager.class);

        resolver.imageGenerationService = mock(ImageGenerationService.class);
        ImageGenerationService.ImageJob job = new ImageGenerationService.ImageJob("p", null, null,
            null, new JsonObject(), 512, 512, List.of(), null);
        when(resolver.imageGenerationService.prepareGeneration(any(), any(), any(), any(), any(), any(), any(), any()))
            .thenReturn(Uni.createFrom().item(job));
        when(resolver.imageGenerationService.submitGeneration(any(), any()))
            .thenReturn(Uni.createFrom().item(GeneratedImage.builder().imageId(UUID.randomUUID()).build()));

        resolver.mysqlPool = mock(Pool.class);
        when(resolver.mysqlPool.preparedQuery(anyString())).thenAnswer(inv -> {
            String sql = inv.getArgument(0);
            PreparedQuery<RowSet<Row>> query = mock(PreparedQuery.class);
            when(query.execute(any(Tuple.class))).thenAnswer(exec -> Uni.createFrom().item(() -> rowsFor(sql)));
            return query;
        });
    }

    @SuppressWarnings("unchecked")
    private RowSet<Row> rowsFor(String sql) {
        RowSet<Row> rows = mock(RowSet.class);
        Row row = mock(Row.class);
        if (sql.contains("memberCount")) {
            if (characterOwner == null && memberCount == 0) {
                when(rows.size()).thenReturn(0);
                return rows;
            }
            when(row.getString("ownerId")).thenReturn(characterOwner);
            when(row.getLong("memberCount")).thenReturn(memberCount);
        } else if (sql.startsWith("SELECT conversationId")) {
            when(row.getString("conversationId")).thenReturn(conversationId);
        } else {
            when(rows.rowCount()).thenReturn(cancelRowCount);
            return rows;
        }
        RowIterator<Row> iterator = mock(RowIterator.class);
        when(iterator.next()).thenReturn(row);
        when(rows.size()).thenReturn(1);
        when(rows.iterator()).thenReturn(iterator);
        return rows;
    }

    private GeneratedImage generate(String triggerType) throws Exception {
        GenerateImageInput input = new GenerateImageInput();
        input.setConversationId(conversationId);
        input.setCharacterId(characterId);
        input.setTriggerType(triggerType);
        return resolver.generateImage(input).get(2, TimeUnit.SECONDS);
    }

    private ImageGenerationService.GenerationOptions submittedOptions() {
        ArgumentCaptor<ImageGenerationService.GenerationOptions> options =
            ArgumentCaptor.forClass(ImageGenerationService.GenerationOptions.class);
        verify(resolver.imageGenerationService).submitGeneration(any(), options.capture());
        return options.getValue();
    }

    @Test
    void foreignCharacterOutsideConversationIsRejected() {
        characterOwner = UUID.randomUUID().toString();
        memberCount = 0;

        ExecutionException error = assertThrows(ExecutionException.class, () -> generate("character_portrait"));
        assertInstanceOf(GraphQLException.class, error.getCause());
        assertEquals("Character not found or not part of this conversation", error.getCause().getMessage());
        verify(resolver.imageGenerationService, never())
            .prepareGeneration(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void ownerPortraitRequestSetsAvatar() throws Exception {
        characterOwner = user.toString();
        generate("character_portrait");
        ImageGenerationService.GenerationOptions options = submittedOptions();
        assertTrue(options.setAvatar());
        assertFalse(options.autoPortrait());
        assertEquals(conversationId, options.conversationId());
    }

    @Test
    void memberCharacterPortraitByNonOwnerLeavesAvatarAlone() throws Exception {
        characterOwner = UUID.randomUUID().toString();
        memberCount = 1;
        generate("character_portrait");
        assertFalse(submittedOptions().setAvatar());
    }

    @Test
    void sceneImageNeverSetsAvatar() throws Exception {
        characterOwner = user.toString();
        generate("scene_change");
        assertFalse(submittedOptions().setAvatar());
    }

    @Test
    void disabledGenerationSurfacesAsGraphQLError() {
        characterOwner = user.toString();
        when(resolver.imageGenerationService.submitGeneration(any(), any()))
            .thenReturn(Uni.createFrom().failure(new IllegalStateException("Image generation is disabled")));

        ExecutionException error = assertThrows(ExecutionException.class, () -> generate("scene_change"));
        assertInstanceOf(GraphQLException.class, error.getCause());
        assertEquals("Image generation is disabled", error.getCause().getMessage());
    }

    @Test
    void cancelRemovesJobFromQueueManager() throws Exception {
        assertTrue(resolver.cancelImageGeneration("img-1").get(2, TimeUnit.SECONDS));
        verify(resolver.queueManager).cancel("img-1");
    }

    @Test
    void cancelOfFinishedImageLeavesQueueAlone() throws Exception {
        cancelRowCount = 0;
        assertFalse(resolver.cancelImageGeneration("img-1").get(2, TimeUnit.SECONDS));
        verify(resolver.queueManager, never()).cancel(anyString());
    }
}
