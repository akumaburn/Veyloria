package com.eonmux.chatllm.services;

import com.eonmux.chatllm.config.AppConfig;
import io.smallrye.graphql.api.ErrorCode;
import io.vertx.core.Future;
import io.vertx.redis.client.Command;
import io.vertx.redis.client.Redis;
import io.vertx.redis.client.Request;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import lombok.extern.slf4j.Slf4j;

import java.util.concurrent.TimeUnit;

/**
 * Per-user limit on messages that start a generation: group and single chat
 * messages, edits, regenerations and private messages share one budget.
 */
@Slf4j
@ApplicationScoped
public class MessageRateLimiter {

    @Inject
    Redis redisClient;
    @Inject
    AppConfig config;

    /**
     * Check message rate limit for a user using Redis sliding window algorithm.
     * Returns a Future with the remaining request count, or fails if rate limit exceeded.
     *
     * Transaction order:
     * 0. ZREMRANGEBYSCORE - Remove old entries outside the 1-minute window
     * 1. ZADD - Add current request timestamp
     * 2. ZCARD - Count total requests in window (including current)
     * 3. EXPIRE - Set key expiration
     */
    public Future<Integer> check(String userId) {
        String key = "message_rate_limit:" + userId;
        long currentTime = System.currentTimeMillis();
        long windowStart = currentTime - TimeUnit.MINUTES.toMillis(1); // 1-minute window
        int maxRequests = config.getMessageRateLimitMaxRequests() != null ? config.getMessageRateLimitMaxRequests() : 10;

        // MULTI/EXEC must run on a single connection — pooled .send() calls can
        // land on different connections, which causes queued commands to execute
        // outside the transaction.
        return redisClient.connect()
            .compose(connection -> connection.send(Request.cmd(Command.MULTI))
                .compose(v -> connection.send(Request.cmd(Command.ZREMRANGEBYSCORE)
                    .arg(key)
                    .arg("0")
                    .arg(String.valueOf(windowStart))))
                .compose(v -> connection.send(Request.cmd(Command.ZADD)
                    .arg(key)
                    .arg(String.valueOf(currentTime))
                    .arg(String.valueOf(currentTime))))
                .compose(v -> connection.send(Request.cmd(Command.ZCARD)
                    .arg(key)))
                .compose(v -> connection.send(Request.cmd(Command.EXPIRE)
                    .arg(key)
                    .arg("120")))
                .compose(v -> connection.send(Request.cmd(Command.EXEC)))
                .onComplete(ar -> connection.close()))
            .compose(response -> {
                try {
                    // Check the count from ZCARD result (3rd command in transaction, index 2)
                    if (response != null && response.size() > 2 && response.get(2) != null) {
                        Long count = response.get(2).toLong();

                        if (count != null && count > maxRequests) {
                            // Rate limit exceeded - count > maxRequests because we already added the current request
                            log.warn("Message rate limit exceeded for user: {}, count: {}, max: {}", userId, count, maxRequests);
                            return Future.failedFuture(new RateLimitExceededException(
                                "Message rate limit exceeded. Maximum " + maxRequests + " messages per minute allowed.",
                                60, // Retry-After in seconds
                                maxRequests,
                                0 // No remaining
                            ));
                        }

                        int remaining = Math.max(0, maxRequests - count.intValue());
                        log.debug("Message rate limit check passed for user: {}, count: {}, remaining: {}", userId, count, remaining);
                        return Future.succeededFuture(remaining);
                    } else {
                        // If Redis response is unexpected, allow request but log warning
                        log.warn("Unexpected Redis response format for message rate limiting (size: {}), allowing request",
                            response != null ? response.size() : "null");
                        return Future.succeededFuture(maxRequests);
                    }
                } catch (Exception e) {
                    log.error("Error processing message rate limit response: {}", e.getMessage());
                    return Future.succeededFuture(maxRequests);
                }
            })
            .recover(error -> {
                // If it's our rate limit exception, propagate it (don't recover)
                if (error instanceof RateLimitExceededException) {
                    return Future.failedFuture(error);
                }
                // If Redis fails, allow request but log error (fail-open for availability)
                log.error("Message rate limiting check failed, allowing request", error);
                return Future.succeededFuture(maxRequests);
            });
    }

    /**
     * Custom exception for rate limit exceeded.
     */
    @ErrorCode("RATE_LIMITED")
    public static class RateLimitExceededException extends RuntimeException {
        private final int retryAfterSeconds;
        private final int limit;
        private final int remaining;

        public RateLimitExceededException(String message, int retryAfterSeconds, int limit, int remaining) {
            super(message);
            this.retryAfterSeconds = retryAfterSeconds;
            this.limit = limit;
            this.remaining = remaining;
        }

        public int getRetryAfterSeconds() { return retryAfterSeconds; }
        public int getLimit() { return limit; }
        public int getRemaining() { return remaining; }
    }
}
