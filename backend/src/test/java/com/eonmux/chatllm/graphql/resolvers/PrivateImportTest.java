package com.eonmux.chatllm.graphql.resolvers;

import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PrivateImportTest {

    @Test void importRecognisesExportedPrivateMessages() {
        assertTrue(MutationResolver.isPrivateExport(new JsonObject().put("privateCharacterId", "elara")));
        assertFalse(MutationResolver.isPrivateExport(new JsonObject().putNull("privateCharacterId")));
        assertFalse(MutationResolver.isPrivateExport(new JsonObject().put("content", "shared")));
        assertFalse(MutationResolver.isPrivateExport(new JsonObject().put("privateCharacterId", " ")));
    }
}
