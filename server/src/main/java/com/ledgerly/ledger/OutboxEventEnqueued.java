package com.ledgerly.ledger;

/**
 * Spring domain event published inside {@link OutboxService#enqueue} so after-commit
 * listeners can trigger asynchronous outbox consumption without coupling the ledger to consumers.
 */
public record OutboxEventEnqueued(
    long eventId,
    String aggregateType,
    String aggregateId,
    String eventType
) {
}
