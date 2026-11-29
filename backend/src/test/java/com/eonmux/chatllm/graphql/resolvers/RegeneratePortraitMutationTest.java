package com.eonmux.chatllm.graphql.resolvers;

import com.eonmux.chatllm.graphql.auth.GraphQLAuthContext;
import com.eonmux.chatllm.models.Character;
import com.eonmux.chatllm.services.auth.AuthContext;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowIterator;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.graphql.GraphQLException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * regeneratePortrait: the owner re-renders a character's avatar on top of
 * the existing one and gets the character back as "queued"; non-owners,
 * missing characters, and malformed ids are rejected before anything is
 * queued; a refusal from the image service surfaces as a GraphQL error.
 */
class RegeneratePortraitMutationTest {
    MutationResolver resolver;
    UUID owner = UUID.randomUUID();
    UUID stranger = UUID.randomUUID();
    UUID characterId = UUID.randomUUID();
    String characterUuid;

    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        characterUuid = characterId.toString();
        resolver = new MutationResolver();
        resolver.graphQLAuthContext = mock(GraphQLAuthContext.class);
        var auth = mock(AuthContext.class);
        when(auth.getUserId()).thenReturn(owner);
        when(resolver.graphQLAuthContext.requireAuth()).thenReturn(auth);
        resolver.imageGenerationService = mock(com.eonmux.chatllm.services.ImageGenerationService.class);
        when(resolver.imageGenerationService.regeneratePortrait(anyString()))
                .thenReturn(Uni.createFrom().voidItem());

        Row row = mock(Row.class);
        when(row.getString("characterUUID")).thenReturn(characterUuid);
        when(row.getString("ownerId")).thenReturn(owner.toString());
        when(row.getString("name")).thenReturn("Aria");
        when(row.getLocalDateTime(anyString())).thenReturn(LocalDateTime.now());

        RowIterator<Row> iterator = mock(RowIterator.class);
        when(iterator.next()).thenReturn(row);
        RowSet<Row> rows = mock(RowSet.class);
        when(rows.size()).thenReturn(1);
        when(rows.iterator()).thenReturn(iterator);

        PreparedQuery<RowSet<Row>> prepared = mock(PreparedQuery.class);
        when(prepared.execute(any(Tuple.class))).thenReturn(Future.succeededFuture(rows));
        Pool pool = mock(Pool.class);
        when(pool.preparedQuery(anyString())).thenReturn(prepared);
        resolver.mysqlPool = pool;
    }

    private Character regenerate(UUID caller) throws Exception {
        var auth = mock(AuthContext.class);
        when(auth.getUserId()).thenReturn(caller);
        when(resolver.graphQLAuthContext.requireAuth()).thenReturn(auth);
        return resolver.regeneratePortrait(characterUuid).get(2, TimeUnit.SECONDS);
    }

    private GraphQLException failure(UUID caller) {
        ExecutionException error = assertThrows(ExecutionException.class, () -> regenerate(caller));
        return assertInstanceOf(GraphQLException.class, error.getCause());
    }

    @Test void ownerRegeneratesAndGetsTheCharacterBackQueued() throws Exception {
        Character result = regenerate(owner);

        assertEquals("Aria", result.getName());
        assertEquals("queued", result.getPortraitStatus());
        verify(resolver.imageGenerationService, times(1))
                .regeneratePortrait(characterUuid);
    }

    @Test void nonOwnerIsRejectedBeforeQueuing() {
        failure(stranger);
        verify(resolver.imageGenerationService, never()).regeneratePortrait(anyString());
    }

    @Test void missingCharacterIsRejectedBeforeQueuing() throws Exception {
        @SuppressWarnings("unchecked")
        RowSet<Row> empty = mock(RowSet.class);
        when(empty.size()).thenReturn(0);
        @SuppressWarnings("unchecked")
        PreparedQuery<RowSet<Row>> prepared = mock(PreparedQuery.class);
        when(prepared.execute(any(Tuple.class))).thenReturn(Future.succeededFuture(empty));
        when(resolver.mysqlPool.preparedQuery(anyString())).thenReturn(prepared);

        assertThrows(Exception.class, () -> regenerate(owner));
        verify(resolver.imageGenerationService, never()).regeneratePortrait(anyString());
    }

    @Test void malformedIdIsAGraphQLErrorNotAnException() {
        ExecutionException error = assertThrows(ExecutionException.class,
                () -> resolver.regeneratePortrait("not-a-uuid").get(2, TimeUnit.SECONDS));
        assertInstanceOf(GraphQLException.class, error.getCause());
        assertEquals("Invalid character id.", error.getCause().getMessage());
        verifyNoInteractions(resolver.imageGenerationService);
    }

    @Test void aServiceRefusalSurfacesWithItsMessage() {
        when(resolver.imageGenerationService.regeneratePortrait(anyString()))
                .thenReturn(Uni.createFrom().failure(new IllegalStateException("A portrait is already rendering.")));
        assertEquals("A portrait is already rendering.", failure(owner).getMessage());

        when(resolver.imageGenerationService.regeneratePortrait(anyString()))
                .thenReturn(Uni.createFrom().failure(new IllegalArgumentException("Character not found.")));
        assertEquals("Character not found.", failure(owner).getMessage());
    }

    @Test void anUnexpectedQueueFailureIsReportedGenerically() {
        when(resolver.imageGenerationService.regeneratePortrait(anyString()))
                .thenReturn(Uni.createFrom().failure(new RuntimeException("socket reset")));
        assertEquals("The portrait could not be queued. Please try again.", failure(owner).getMessage());
    }
}
