package com.ledgerly.audit;

import java.util.Map;

/**
 * Command to append an immutable audit log entry inside the caller's transaction.
 */
public record AuditRecordCommand(
    String actor,
    String action,
    String entityType,
    String entityId,
    String requestId,
    Map<String, Object> details
) {
    public AuditRecordCommand {
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("Audit actor must not be blank");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("Audit action must not be blank");
        }
        if (entityType == null || entityType.isBlank()) {
            throw new IllegalArgumentException("Audit entityType must not be blank");
        }
        if (entityId == null || entityId.isBlank()) {
            throw new IllegalArgumentException("Audit entityId must not be blank");
        }
        details = details == null ? Map.of() : Map.copyOf(details);
    }
}
