package com.eonmux.chatllm.graphql.resolvers;

import io.smallrye.mutiny.Uni;
import lombok.extern.slf4j.Slf4j;

import java.util.function.Supplier;

/**
 * The auto-portrait status a {@link com.eonmux.chatllm.models.Character}
 * reports to the client, and the mappings into it.
 */
@Slf4j
final class PortraitStatus {

    static final String NONE = "none";
    static final String QUEUED = "queued";
    static final String COMPLETE = "complete";
    static final String FAILED = "failed";

    private PortraitStatus() {
    }

    /**
     * Map a generated_image {@code $.status} value. Only explicit in-flight
     * states count as queued; a missing or unrecognised value maps to none
     * so a malformed row can never pin the client's spinner on.
     */
    static String fromImageStatus(String raw) {
        if (raw == null) return NONE;
        return switch (raw) {
            case "pending", "queued", "running", "processing" -> QUEUED;
            case "complete" -> COMPLETE;
            case "failed" -> FAILED;
            default -> NONE;
        };
    }

    /**
     * Resolve an initial-portrait queue attempt: queued when a job was
     * queued, otherwise none. A queueing failure is logged and reported as
     * none so it never fails the character save that triggered it.
     */
    static Uni<String> fromQueueAttempt(Supplier<Uni<Boolean>> attempt, String characterId) {
        return Uni.createFrom().<Boolean>deferred(attempt::get)
            .map(queued -> Boolean.TRUE.equals(queued) ? QUEUED : NONE)
            .onFailure().recoverWithItem(error -> {
                log.warn("Auto portrait for character {} could not be queued: {}", characterId, error.getMessage());
                return NONE;
            });
    }
}
