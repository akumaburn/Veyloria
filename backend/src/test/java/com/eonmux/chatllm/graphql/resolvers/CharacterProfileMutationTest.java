package com.eonmux.chatllm.graphql.resolvers;

import com.eonmux.chatllm.graphql.auth.GraphQLAuthContext;
import com.eonmux.chatllm.models.Character;
import com.eonmux.chatllm.models.inputs.CreateCharacterInput;
import com.eonmux.chatllm.models.inputs.UpdateCharacterInput;
import com.eonmux.chatllm.services.auth.AuthContext;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.sqlclient.Pool;
import io.vertx.sqlclient.PreparedQuery;
import io.vertx.sqlclient.Row;
import io.vertx.sqlclient.RowSet;
import io.vertx.sqlclient.Tuple;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * createCharacter / updateCharacter: profile text wider than its column and
 * scores outside 1-20 are rejected as GraphQL errors before any SQL runs,
 * and an AI-generated save reports the portrait status its queue attempt
 * produced without ever failing the save.
 */
class CharacterProfileMutationTest {
    MutationResolver resolver;
    UUID owner = UUID.randomUUID();

    @BeforeEach @SuppressWarnings("unchecked") void setup() {
        resolver = new MutationResolver();
        resolver.graphQLAuthContext = mock(GraphQLAuthContext.class);
        var auth = mock(AuthContext.class);
        when(auth.getUserId()).thenReturn(owner);
        when(resolver.graphQLAuthContext.requireAuth()).thenReturn(auth);
        resolver.vertx = mock(Vertx.class, RETURNS_DEEP_STUBS);
        resolver.imageGenerationService = mock(com.eonmux.chatllm.services.ImageGenerationService.class);
        when(resolver.imageGenerationService.queueInitialPortrait(anyString()))
                .thenReturn(Uni.createFrom().item(true));

        PreparedQuery<RowSet<Row>> prepared = mock(PreparedQuery.class);
        when(prepared.execute(any(Tuple.class))).thenReturn(Future.succeededFuture(mock(RowSet.class)));
        resolver.mysqlPool = mock(Pool.class);
        when(resolver.mysqlPool.preparedQuery(anyString())).thenReturn(prepared);
    }

    private static CreateCharacterInput named(String name) {
        CreateCharacterInput input = new CreateCharacterInput();
        input.setName(name);
        input.setSystemPrompt("You are " + name + ".");
        return input;
    }

    private static GraphQLException rejection(CompletableFuture<Character> result) {
        ExecutionException error = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
        return assertInstanceOf(GraphQLException.class, error.getCause());
    }

    @Test void createRejectsProfileTextWiderThanItsColumn() {
        CreateCharacterInput input = named("Aria");
        input.setNationality("N".repeat(81));

        assertEquals("Nationality must be 80 characters or fewer.",
                rejection(resolver.createCharacter(input)).getMessage());
        verifyNoInteractions(resolver.mysqlPool);
    }

    @Test void createRejectsAttributesOutsideTheSharedRange() {
        CreateCharacterInput input = named("Aria");
        input.setStrength(21);

        assertEquals("Strength must be between 1 and 20.",
                rejection(resolver.createCharacter(input)).getMessage());
        verifyNoInteractions(resolver.mysqlPool);
    }

    @Test void createAcceptsValuesAtTheLimits() throws Exception {
        CreateCharacterInput input = named("Aria");
        input.setNationality("N".repeat(80));
        input.setPronouns("p".repeat(40));
        input.setStrength(1);
        input.setCharisma(20);

        Character saved = resolver.createCharacter(input).get(2, TimeUnit.SECONDS);

        assertEquals("N".repeat(80), saved.getNationality());
        assertEquals(1, saved.getStrength());
        assertEquals(20, saved.getCharisma());
    }

    @Test void updateRejectsProfileTextWiderThanItsColumn() {
        UpdateCharacterInput input = new UpdateCharacterInput();
        input.setHair("H".repeat(121));

        assertEquals("Hair must be 120 characters or fewer.",
                rejection(resolver.updateCharacter(UUID.randomUUID().toString(), input)).getMessage());
        verifyNoInteractions(resolver.mysqlPool);
    }

    @Test void updateRejectsAttributesOutsideTheSharedRange() {
        UpdateCharacterInput input = new UpdateCharacterInput();
        input.setWisdom(0);

        assertEquals("Wisdom must be between 1 and 20.",
                rejection(resolver.updateCharacter(UUID.randomUUID().toString(), input)).getMessage());
        verifyNoInteractions(resolver.mysqlPool);
    }

    @Test void aGeneratedCharacterWithoutAnAvatarComesBackQueued() throws Exception {
        CreateCharacterInput input = named("Aria");
        input.setCategory("generated");

        Character saved = resolver.createCharacter(input).get(2, TimeUnit.SECONDS);

        assertEquals("queued", saved.getPortraitStatus());
        verify(resolver.imageGenerationService).queueInitialPortrait(saved.getId().toString());
    }

    @Test void aGeneratedCharacterWhosePortraitWasNotQueuedReportsNone() throws Exception {
        when(resolver.imageGenerationService.queueInitialPortrait(anyString()))
                .thenReturn(Uni.createFrom().item(false));
        CreateCharacterInput input = named("Aria");
        input.setCategory("generated");

        assertEquals("none", resolver.createCharacter(input).get(2, TimeUnit.SECONDS).getPortraitStatus());
    }

    @Test void aPortraitQueueFailureDoesNotFailTheSave() throws Exception {
        when(resolver.imageGenerationService.queueInitialPortrait(anyString()))
                .thenReturn(Uni.createFrom().failure(new IllegalStateException("ComfyUI down")));
        CreateCharacterInput input = named("Aria");
        input.setCategory("generated");

        Character saved = resolver.createCharacter(input).get(2, TimeUnit.SECONDS);

        assertEquals("Aria", saved.getName());
        assertEquals("none", saved.getPortraitStatus());
    }

    @Test void aHandMadeOrIllustratedCharacterQueuesNothing() throws Exception {
        Character handMade = resolver.createCharacter(named("Aria")).get(2, TimeUnit.SECONDS);
        CreateCharacterInput illustrated = named("Bram");
        illustrated.setCategory("generated");
        illustrated.setAvatar("https://example.test/bram.png");
        Character drawn = resolver.createCharacter(illustrated).get(2, TimeUnit.SECONDS);

        assertEquals("none", handMade.getPortraitStatus());
        assertEquals("none", drawn.getPortraitStatus());
        verify(resolver.imageGenerationService, never()).queueInitialPortrait(anyString());
    }
}
