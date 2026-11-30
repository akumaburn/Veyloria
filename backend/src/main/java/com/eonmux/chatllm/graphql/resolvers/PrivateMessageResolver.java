package com.eonmux.chatllm.graphql.resolvers;

import com.eonmux.chatllm.graphql.auth.GraphQLAuthContext;
import com.eonmux.chatllm.models.Message;
import com.eonmux.chatllm.models.MessagePagination;
import com.eonmux.chatllm.models.PrivateThread;
import com.eonmux.chatllm.models.inputs.SendPrivateMessageInput;
import com.eonmux.chatllm.services.PrivateMessageService;
import com.eonmux.chatllm.services.auth.AuthContext;
import io.smallrye.mutiny.Uni;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.graphql.Description;
import org.eclipse.microprofile.graphql.GraphQLApi;
import org.eclipse.microprofile.graphql.GraphQLException;
import org.eclipse.microprofile.graphql.Mutation;
import org.eclipse.microprofile.graphql.Name;
import org.eclipse.microprofile.graphql.NonNull;
import org.eclipse.microprofile.graphql.Query;

import java.util.List;
import java.util.Map;

/**
 * Private conversations inside group chats and roleplays: the caller talks
 * to one character without the rest of the group knowing. The live replies
 * arrive through {@code privateMessageStream}.
 */
@GraphQLApi
@ApplicationScoped
public class PrivateMessageResolver {

    @Inject
    PrivateMessageService privateMessageService;
    @Inject
    GraphQLAuthContext graphQLAuthContext;
    @Inject
    jakarta.enterprise.inject.Instance<io.smallrye.graphql.api.Context> graphqlInputContext;

    @Mutation
    @Description("Send a private message to one character present in a group conversation")
    public Uni<@NonNull Message> sendPrivateMessage(@Name("input") @NonNull SendPrivateMessageInput inputObj) {
        AuthContext auth = graphQLAuthContext.requireAuth();
        Map<String, Object> input = com.eonmux.chatllm.graphql.GraphQLInputs.suppliedInput(inputObj, graphqlInputContext);
        return privateMessageService.send((String) input.get("conversationId"), (String) input.get("characterId"),
                auth.getUserId().toString(), auth.getEffectiveDisplayName(), (String) input.get("content"))
            .onFailure().transform(PrivateMessageResolver::toGraphQLError);
    }

    @Query
    @Description("The caller's private conversations in a group conversation, newest first")
    public Uni<@NonNull List<@NonNull PrivateThread>> privateThreads(@Name("conversationId") @NonNull String conversationId) {
        AuthContext auth = graphQLAuthContext.requireAuth();
        return privateMessageService.threads(conversationId, auth.getUserId().toString())
            .onFailure().transform(PrivateMessageResolver::toGraphQLError);
    }

    @Query
    @Description("One of the caller's private conversations, newest first")
    public Uni<@NonNull MessagePagination> privateMessages(@Name("conversationId") @NonNull String conversationId,
                                                           @Name("characterId") @NonNull String characterId,
                                                           @Name("limit") Integer limit,
                                                           @Name("before") String before) {
        AuthContext auth = graphQLAuthContext.requireAuth();
        return privateMessageService.messages(conversationId, characterId, auth.getUserId().toString(), limit, before)
            .onFailure().transform(PrivateMessageResolver::toGraphQLError);
    }

    /** Validation failures reach the client with their message; anything else stays generic. */
    private static Throwable toGraphQLError(Throwable err) {
        if (err instanceof GraphQLException) return err;
        if (err instanceof IllegalArgumentException || err instanceof IllegalStateException) {
            return new GraphQLException(err.getMessage());
        }
        return err;
    }
}
