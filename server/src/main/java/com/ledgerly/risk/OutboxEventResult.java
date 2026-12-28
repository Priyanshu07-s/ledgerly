package com.ledgerly.risk;

import java.time.Instant;

/**
 * Administrative view of a transactional outbox event.
 */
public record OutboxEventResult(
    long id,
    String aggregateType,
    String aggregateId,
    String eventType,
    String status,
    int attempts,
    Instant nextAttemptAt,
    String lastError,
    Instant createdAt,
    Instant processedAt
) {
}
