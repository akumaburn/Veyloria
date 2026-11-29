package com.eonmux.chatllm.graphql.resolvers;

import io.smallrye.mutiny.Uni;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PortraitStatusTest {

    @Test void onlyExplicitInFlightStatusesAreQueued() {
        assertEquals("queued", PortraitStatus.fromImageStatus("pending"));
        assertEquals("queued", PortraitStatus.fromImageStatus("running"));
        assertEquals("complete", PortraitStatus.fromImageStatus("complete"));
        assertEquals("failed", PortraitStatus.fromImageStatus("failed"));
        assertEquals("none", PortraitStatus.fromImageStatus(null));
        assertEquals("none", PortraitStatus.fromImageStatus("mystery"));
    }

    @Test void aQueueAttemptResolvesToQueuedOrNoneAndNeverFails() {
        assertEquals("queued", await(PortraitStatus.fromQueueAttempt(() -> Uni.createFrom().item(true), "c")));
        assertEquals("none", await(PortraitStatus.fromQueueAttempt(() -> Uni.createFrom().item(false), "c")));
        assertEquals("none", await(PortraitStatus.fromQueueAttempt(
                () -> Uni.createFrom().failure(new IllegalStateException("down")), "c")));
        assertEquals("none", await(PortraitStatus.fromQueueAttempt(() -> {
            throw new IllegalStateException("thrown before a Uni existed");
        }, "c")));
    }

    private static String await(Uni<String> status) {
        return status.await().atMost(java.time.Duration.ofSeconds(2));
    }
}
