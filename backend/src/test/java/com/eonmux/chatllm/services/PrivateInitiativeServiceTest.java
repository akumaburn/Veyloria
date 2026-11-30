package com.eonmux.chatllm.services;

import io.vertx.core.json.JsonArray;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PrivateInitiativeServiceTest {

    private static final List<String> CAST = List.of("elara", "bram");

    @Test void theSceneHoldsOnlyLinesEveryPresentCharacterWitnessed() {
        assertTrue(PrivateInitiativeService.witnessedByAll(null, CAST), "legacy lines are known to everyone");
        assertTrue(PrivateInitiativeService.witnessedByAll("[\"elara\",\"bram\",\"cass\"]", CAST));
        assertTrue(PrivateInitiativeService.witnessedByAll(new JsonArray().add("bram").add("elara"), CAST));
        assertFalse(PrivateInitiativeService.witnessedByAll("[\"elara\"]", CAST),
            "Bram arrived later and must not be handed a reason built from it");
        assertFalse(PrivateInitiativeService.witnessedByAll("not json", CAST));
    }
}
