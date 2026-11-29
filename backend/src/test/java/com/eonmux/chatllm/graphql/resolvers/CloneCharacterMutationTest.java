package com.eonmux.chatllm.graphql.resolvers;

import com.eonmux.chatllm.graphql.auth.GraphQLAuthContext;
import com.eonmux.chatllm.services.auth.AuthContext;
import io.vertx.core.Future;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** cloneCharacter only copies characters the caller may read. */
class CloneCharacterMutationTest {
    MutationResolver resolver;
    UUID caller = UUID.randomUUID();
    Pool pool;
    PreparedQuery<RowSet<Row>> prepared;

    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        resolver = new MutationResolver();
        resolver.graphQLAuthContext = mock(GraphQLAuthContext.class);
        var auth = mock(AuthContext.class);
        when(auth.getUserId()).thenReturn(caller);
        when(resolver.graphQLAuthContext.requireAuth()).thenReturn(auth);

        RowSet<Row> none = mock(RowSet.class);
        when(none.size()).thenReturn(0);
        prepared = mock(PreparedQuery.class);
        when(prepared.execute(any(Tuple.class))).thenReturn(Future.succeededFuture(none));
        pool = mock(Pool.class);
        when(pool.preparedQuery(anyString())).thenReturn(prepared);
        resolver.mysqlPool = pool;
    }

    private GraphQLException failure(String id) {
        ExecutionException error = assertThrows(ExecutionException.class,
                () -> resolver.cloneCharacter(id, "Copy").get(2, TimeUnit.SECONDS));
        return assertInstanceOf(GraphQLException.class, error.getCause());
    }

    @Test void lookupIsLimitedToOwnPublicOrDefaultCharacters() {
        String id = UUID.randomUUID().toString();
        assertEquals("Character not found", failure(id).getMessage());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(pool).preparedQuery(sql.capture());
        assertTrue(sql.getValue().contains("ownerId = ? OR isPublic = TRUE OR isDefault = TRUE"), sql.getValue());
        ArgumentCaptor<Tuple> params = ArgumentCaptor.forClass(Tuple.class);
        verify(prepared).execute(params.capture());
        assertEquals(id, params.getValue().getString(0));
        assertEquals(caller.toString(), params.getValue().getString(1));
    }

    @Test void malformedIdIsRejectedWithoutQuerying() {
        assertEquals("Invalid character id.", failure("not-a-uuid").getMessage());
        verifyNoInteractions(pool);
    }
}
