package com.ledgerly.risk;

/**
 * Thrown when an admin attempts to requeue an outbox event that is not in FAILED status.
 */
public class OutboxRequeueConflictException extends RuntimeException {

    public OutboxRequeueConflictException(long eventId, String currentStatus) {
        super("Outbox event " + eventId + " cannot be requeued from status " + currentStatus);
    }
}
